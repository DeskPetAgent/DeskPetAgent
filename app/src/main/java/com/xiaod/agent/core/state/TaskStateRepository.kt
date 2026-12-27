package com.xiaod.agent.core.state

import androidx.room.withTransaction
import com.xiaod.agent.core.data.AgentDao
import com.xiaod.agent.core.data.ChatMessageEntity
import com.xiaod.agent.core.data.ConfirmationEntity
import com.xiaod.agent.core.data.ExecutionLedgerEntity
import com.xiaod.agent.core.data.LlmDao
import com.xiaod.agent.core.data.TaskEntity
import com.xiaod.agent.core.data.TaskEventEntity
import com.xiaod.agent.core.data.TaskStepEntity
import com.xiaod.agent.core.data.parseLedgerStatus
import com.xiaod.agent.core.data.parseTaskPhaseOrFailed
import com.xiaod.agent.core.data.XiaoDDatabase
import com.xiaod.agent.core.data.toDomain
import com.xiaod.agent.core.data.toEntity
import com.xiaod.agent.core.data.toSnapshot
import com.xiaod.agent.core.data.toTimeline
import com.xiaod.agent.core.engine.AgentStateMachine
import com.xiaod.agent.core.engine.ConfirmationDecision
import com.xiaod.agent.core.engine.InterruptionVerifier
import com.xiaod.agent.core.engine.RecoveryDecision
import com.xiaod.agent.core.llm.LlmRepository
import com.xiaod.agent.core.model.ActionIdentity
import com.xiaod.agent.core.model.ActionSource
import com.xiaod.agent.core.model.ChatMessage
import com.xiaod.agent.core.model.ChatRole
import com.xiaod.agent.core.model.ConfirmationActionType
import com.xiaod.agent.core.model.ConfirmationRequest
import com.xiaod.agent.core.model.ConfirmationStatus
import com.xiaod.agent.core.model.ExecutionLedger
import com.xiaod.agent.core.model.LedgerStatus
import com.xiaod.agent.core.model.PlannedStep
import com.xiaod.agent.core.model.StepStatus
import com.xiaod.agent.core.model.TaskAction
import com.xiaod.agent.core.model.TaskEventKind
import com.xiaod.agent.core.model.TaskPhase
import com.xiaod.agent.core.model.TaskRecord
import com.xiaod.agent.core.model.TaskSnapshot
import com.xiaod.agent.core.model.TaskStep
import com.xiaod.agent.core.model.TimelineEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale
import java.util.UUID

data class RecoveryOutcome(
    val taskId: String?,
    val shouldResume: Boolean,
    val reason: String,
)

data class ResolutionResult(
    val applied: Boolean,
    val decision: ConfirmationDecision,
    val confirmation: ConfirmationRequest? = null,
)

data class LedgerReservation(
    val created: Boolean,
    val ledger: ExecutionLedger?,
)

/**
 * Room 持久化的唯一任务状态源。
 *
 * 所有写操作串行化到 [mutex]，关键确认/台账写入使用 Room 事务；进程重启后
 * [initialize] 会先把未完成任务标记为 INTERRUPTED_VERIFYING，再按台账核对，
 * 绝不自动重放结果未知的外部动作。
 */
class TaskStateRepository(
    private val database: XiaoDDatabase,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val dao: AgentDao = database.agentDao(),
    private val llmDao: LlmDao = database.llmDao(),
) {
    private val _snapshot = MutableStateFlow(TaskSnapshot(updatedAt = clock()))
    val snapshot: StateFlow<TaskSnapshot> = _snapshot.asStateFlow()

    private val _events = MutableStateFlow<List<TimelineEvent>>(emptyList())
    val events: StateFlow<List<TimelineEvent>> = _events.asStateFlow()

    private val _steps = MutableStateFlow<List<TaskStep>>(emptyList())
    val steps: StateFlow<List<TaskStep>> = _steps.asStateFlow()

    private val _history = MutableStateFlow<List<TaskRecord>>(emptyList())
    val history: StateFlow<List<TaskRecord>> = _history.asStateFlow()

    private val _chatMessages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val chatMessages: StateFlow<List<ChatMessage>> = _chatMessages.asStateFlow()

    private val _recovery = MutableStateFlow<RecoveryOutcome?>(null)
    val recovery: StateFlow<RecoveryOutcome?> = _recovery.asStateFlow()

    private val _activeTasks = MutableStateFlow<List<TaskRecord>>(emptyList())

    /** 当前全部非终态活跃任务（与 UI 浏览的 currentTaskId 无关，FGS/通知/取消以它为准）。 */
    val activeTasks: StateFlow<List<TaskRecord>> = _activeTasks.asStateFlow()

    private val mutex = Mutex()
    private val ready = CompletableDeferred<Unit>()
    private var started = false
    private var currentTaskId: String? = null
    private var listening = false
    private var sequence = 0L
    private var eventWriteCount = 0

    private val _initError = MutableStateFlow<String?>(null)

    /** 数据库初始化/迁移失败时的中文错误；非 null 表示仓库不可用（ready 也会异常完成）。 */
    val initError: StateFlow<String?> = _initError.asStateFlow()

    fun start() {
        if (started) return
        started = true
        scope.launch { observeGlobalFlows() }
        scope.launch {
            try {
                mutex.withLock { initializeLocked() }
                ready.complete(Unit)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                android.util.Log.e("XiaoDState", "initialize Room state failed", e)
                _initError.value = "数据库初始化失败，请重启应用或清理后重试"
                ready.completeExceptionally(e)
            }
        }
    }

    suspend fun awaitReady() {
        ready.await()
    }

    /** 不抛异常的等待入口：初始化失败时返回 false，由调用方给出提示或优雅退出。 */
    suspend fun awaitReadySafely(): Boolean = try {
        ready.await()
        true
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Exception) {
        false
    }

    fun current(): TaskSnapshot = _snapshot.value

    suspend fun latestActiveTask(): TaskRecord? = dao.latestActiveTask()?.toDomain()

    /** 按任务 ID 构造快照（不改 currentTaskId，不影响 UI 当前浏览任务）。 */
    suspend fun snapshotForTask(taskId: String): TaskSnapshot? {
        val entity = dao.task(taskId) ?: return null
        val steps = dao.steps(taskId).map { it.toDomain() }
        val confirmation = dao.pendingConfirmation(taskId)?.toDomain()
        return entity.toDomain().toSnapshot(
            confirmation = confirmation,
            steps = steps,
            listening = false,
            sequence = 0L,
        )
    }

    suspend fun getTask(taskId: String): TaskRecord? = dao.task(taskId)?.toDomain()

    suspend fun currentTaskRecord(): TaskRecord? =
        currentTaskId?.let { dao.task(it)?.toDomain() }

    suspend fun getStep(stepId: String): TaskStep? = dao.step(stepId)?.toDomain()

    suspend fun nextPendingStep(taskId: String): TaskStep? = dao.nextPendingStep(taskId)?.toDomain()

    /** 按目标任务直查步骤，不受 UI 当前浏览任务（currentTaskId）影响。 */
    suspend fun stepsForTask(taskId: String): List<TaskStep> =
        dao.steps(taskId).map { it.toDomain() }

    suspend fun nextActionableStep(taskId: String): TaskStep? =
        dao.nextActionableStep(taskId)?.toDomain()

    suspend fun latestConfirmationForStep(stepId: String): ConfirmationRequest? =
        dao.latestConfirmationForStep(stepId)?.toDomain()

    suspend fun pendingConfirmation(taskId: String): ConfirmationRequest? =
        dao.pendingConfirmation(taskId)?.toDomain()

    suspend fun externalStep(taskId: String): TaskStep? =
        dao.steps(taskId).firstOrNull { it.externalAction }?.toDomain()

    suspend fun stepAt(taskId: String, index: Int): TaskStep? =
        dao.steps(taskId).firstOrNull { it.stepIndex == index }?.toDomain()

    suspend fun latestLedgerForStep(stepId: String): ExecutionLedger? =
        dao.latestLedgerForStep(stepId)?.toDomain()

    suspend fun latestConfirmationForAction(taskId: String, actionId: String): ConfirmationRequest? =
        dao.latestConfirmationForAction(taskId, actionId)?.toDomain()

    suspend fun getConfirmation(confirmationId: String): ConfirmationRequest? =
        dao.confirmation(confirmationId)?.toDomain()

    suspend fun latestLedgerForConfirmation(confirmationId: String): ExecutionLedger? =
        dao.ledgerByConfirmation(confirmationId)?.toDomain()

    suspend fun latestLedgerForAction(taskId: String, actionId: String): ExecutionLedger? =
        dao.ledgerByAction(taskId, actionId)?.toDomain()

    // ---------------------------------------------------------------------
    // 任务生命周期
    // ---------------------------------------------------------------------

    suspend fun createTask(
        prompt: String,
        title: String,
        plannedSteps: List<PlannedStep>,
        isTestTask: Boolean = false,
    ): TaskRecord = mutex.withLock {
        val now = clock()
        val taskId = "XD-" + shortId()
        val active = dao.activeTasks()
        active.forEach { old ->
            cancelLocked(
                task = old.toDomain(),
                reason = "新任务开始，旧任务已自动取消",
                source = "system",
            )
        }

        val task = TaskRecord(
            id = taskId,
            title = title,
            prompt = prompt,
            phase = TaskPhase.CREATED,
            headline = "已创建任务",
            detail = "小 D 已收到指令，正在拆解步骤。",
            stepCount = plannedSteps.size,
            createdAt = now,
            updatedAt = now,
            isTestTask = isTestTask,
        )
        database.withTransaction {
            dao.insertTask(task.toEntity())
            dao.insertSteps(
                plannedSteps.mapIndexed { index, planned ->
                    TaskStepEntity(
                        id = "$taskId-S${index + 1}",
                        taskId = taskId,
                        stepIndex = index,
                        title = planned.title,
                        detail = planned.detail,
                        status = StepStatus.PENDING.name,
                        externalAction = planned.externalAction,
                        actionSummary = planned.actionSummary,
                        actionDetail = planned.actionDetail,
                        actionType = planned.actionType.name,
                        startedAt = null,
                        finishedAt = null,
                    )
                },
            )
            dao.insertEvent(
                eventEntity(taskId, TaskPhase.CREATED, TaskEventKind.STATE, "任务已创建：$title"),
            )
            dao.upsertChatMessage(
                chatEntity(taskId, ChatRole.USER, prompt),
            )
            dao.upsertChatMessage(
                chatEntity(
                    taskId,
                    ChatRole.ASSISTANT,
                    "收到。我已把「$title」拆成 ${plannedSteps.size} 个步骤，会在后台逐步推进；遇到外部动作会先请你确认。",
                ),
            )
        }
        currentTaskId = taskId
        refreshLocked()
        task
    }

    suspend fun markPlanning(taskId: String) = mutex.withLock {
        val task = dao.task(taskId)?.toDomain() ?: return@withLock
        if (task.phase.isTerminal) return@withLock
        val next = task.copy(
            phase = TaskPhase.PLANNING,
            headline = "正在规划步骤",
            detail = "小 D 正在确认目标与执行顺序。",
            updatedAt = clock(),
        )
        dao.updateTask(next.toEntity())
        logEvent(taskId, TaskPhase.PLANNING, TaskEventKind.STATE, "开始规划任务步骤")
        refreshLocked()
    }

    suspend fun markBackgroundRunning(
        taskId: String,
        headline: String,
        detail: String,
    ) = mutex.withLock {
        val task = dao.task(taskId)?.toDomain() ?: return@withLock
        if (task.phase.isTerminal) return@withLock
        val next = task.copy(
            phase = TaskPhase.RUNNING_BACKGROUND,
            headline = headline,
            detail = detail,
            updatedAt = clock(),
        )
        dao.updateTask(next.toEntity())
        logEvent(taskId, TaskPhase.RUNNING_BACKGROUND, TaskEventKind.STATE, headline)
        refreshLocked()
    }

    suspend fun markStepRunning(taskId: String, stepId: String) = mutex.withLock {
        val taskBefore = dao.task(taskId)?.toDomain() ?: return@withLock
        if (taskBefore.phase.isTerminal) return@withLock
        val step = dao.step(stepId) ?: return@withLock
        if (step.status == StepStatus.DONE.name || step.status == StepStatus.SKIPPED.name) return@withLock
        val now = clock()
        dao.updateStep(step.copy(status = StepStatus.RUNNING.name, startedAt = step.startedAt ?: now))
        val task = dao.task(taskId)?.toDomain() ?: return@withLock
        if (task.phase.isTerminal) return@withLock
        dao.updateTask(
            task.copy(
                phase = TaskPhase.RUNNING_BACKGROUND,
                currentStepIndex = step.stepIndex,
                headline = "正在执行：${step.title}",
                detail = step.detail,
                updatedAt = now,
            ).toEntity(),
        )
        logEvent(taskId, TaskPhase.RUNNING_BACKGROUND, TaskEventKind.STEP, "开始步骤：${step.title}")
        refreshLocked()
    }

    suspend fun completeStep(
        taskId: String,
        stepId: String,
        headline: String,
        detail: String,
        autoCompleteWhenAllDone: Boolean = true,
    ) = mutex.withLock {
        val taskBefore = dao.task(taskId)?.toDomain() ?: return@withLock
        if (taskBefore.phase.isTerminal) return@withLock
        val stepEntity = dao.step(stepId) ?: return@withLock
        val stepsBefore = dao.steps(taskId).map { it.toDomain() }
        val plan = StepProgressPolicy.decideCompletion(
            steps = stepsBefore,
            targetStepId = stepId,
            autoCompleteWhenAllDone = autoCompleteWhenAllDone,
        )
        // 已 DONE / SKIPPED 的步骤幂等不逆转。
        if (!plan.apply) return@withLock
        val now = clock()
        dao.updateStep(
            stepEntity.copy(
                status = StepStatus.DONE.name,
                finishedAt = now,
                startedAt = stepEntity.startedAt ?: now,
            ),
        )
        val task = dao.task(taskId)?.toDomain() ?: return@withLock
        val allDone = plan.doneCount == plan.totalCount
        val completed = plan.taskCompleted
        val next = if (completed) {
            task.copy(
                phase = TaskPhase.COMPLETED,
                progress = 100,
                completedStepCount = plan.doneCount,
                currentStepIndex = plan.nextPendingIndex ?: task.currentStepIndex,
                headline = "任务完成",
                detail = "全部步骤已完成，结果已持久化。",
                finishedAt = now,
                updatedAt = now,
            )
        } else {
            task.copy(
                phase = TaskPhase.RUNNING_BACKGROUND,
                progress = plan.progress,
                completedStepCount = plan.doneCount,
                currentStepIndex = plan.nextPendingIndex ?: task.currentStepIndex,
                headline = headline,
                detail = detail,
                updatedAt = now,
            )
        }
        dao.updateTask(next.toEntity())
        logEvent(
            taskId,
            next.phase,
            TaskEventKind.STEP,
            if (completed) "全部步骤完成（${plan.doneCount}/${plan.totalCount}）"
            else if (allDone) "步骤完成：${stepEntity.title}（${plan.doneCount}/${plan.totalCount}，等待模型终答收口）"
            else "步骤完成：${stepEntity.title}（${plan.doneCount}/${plan.totalCount}）",
        )
        if (completed) {
            appendChatLocked(taskId, ChatRole.ASSISTANT, "任务完成：${next.detail}")
        }
        refreshLocked()
    }

    /** 追问续跑时在同一任务下重新激活并追加用户消息，不新建历史任务碎片；仅允许 COMPLETED 任务。 */
    suspend fun reopenForFollowUp(
        taskId: String,
        followUpPrompt: String,
        headline: String = "正在继续对话",
        detail: String = "带着当前上下文继续请求模型。",
    ): TaskRecord? = mutex.withLock {
        reopenLocked(taskId, followUpPrompt, headline, detail)
    }

    private suspend fun reopenLocked(
        taskId: String,
        followUpPrompt: String,
        headline: String,
        detail: String,
    ): TaskRecord? {
        val task = dao.task(taskId)?.toDomain() ?: return null
        if (task.phase != TaskPhase.COMPLETED) return null
        val now = clock()
        val activeOthers = dao.activeTasks().filter { it.id != taskId }
        activeOthers.forEach { old ->
            cancelLocked(
                task = old.toDomain(),
                reason = "切换到已有会话继续追问，旧任务已自动取消",
                source = "system",
            )
        }
        val plan = FollowUpResetPlanBuilder.build(dao.steps(taskId).map { it.toDomain() })
        val next = task.copy(
            phase = TaskPhase.RUNNING_BACKGROUND,
            progress = plan.progress,
            completedStepCount = plan.completedStepCount,
            currentStepIndex = plan.currentStepIndex,
            stepCount = plan.steps.size,
            headline = headline,
            detail = detail,
            activeConfirmationId = null,
            interruptionReason = null,
            finishedAt = null,
            updatedAt = now,
        )
        database.withTransaction {
            dao.updateTask(next.toEntity())
            dao.deleteSteps(taskId)
            dao.insertSteps(
                plan.steps.map { seed ->
                    TaskStepEntity(
                        id = "$taskId-S${seed.index + 1}",
                        taskId = taskId,
                        stepIndex = seed.index,
                        title = seed.title,
                        detail = seed.detail,
                        status = FollowUpResetPlanBuilder.resetStatus(StepStatus.PENDING).name,
                        externalAction = seed.externalAction,
                        actionSummary = seed.actionSummary,
                        actionDetail = seed.actionDetail,
                        actionType = seed.actionType.name,
                        startedAt = null,
                        finishedAt = null,
                    )
                },
            )
            logEvent(taskId, TaskPhase.RUNNING_BACKGROUND, TaskEventKind.STATE, "同会话追问：$followUpPrompt")
            appendChatLocked(taskId, ChatRole.USER, followUpPrompt)
        }
        currentTaskId = taskId
        refreshLocked()
        return next
    }

    /**
     * 追问原子重开：同一 Room 事务内完成「任务重开 + 步骤重置 + 聊天气泡 + LLM user 消息 + 游标清理」。
     * 锁顺序固定为 repo.mutex → llm.lock（事务外获取，finally 逆序释放）；中途异常整个事务回滚。
     */
    suspend fun reopenAndAppendFollowUp(
        taskId: String,
        followUpPrompt: String,
        llm: LlmRepository,
        headline: String = "正在继续对话",
        detail: String = "带着当前上下文继续请求模型。",
    ): Boolean {
        mutex.lock()
        try {
            llm.lock.lock()
            try {
                val task = dao.task(taskId)?.toDomain() ?: return false
                if (task.phase != TaskPhase.COMPLETED) return false
                if (llm.session(taskId) == null) return false
                val now = clock()
                database.withTransaction {
                    val activeOthers = dao.activeTasks().filter { it.id != taskId }
                    activeOthers.forEach { old ->
                        cancelLocked(
                            task = old.toDomain(),
                            reason = "切换到已有会话继续追问，旧任务已自动取消",
                            source = "system",
                        )
                    }
                    val plan = FollowUpResetPlanBuilder.build(dao.steps(taskId).map { it.toDomain() })
                    val next = task.copy(
                        phase = TaskPhase.RUNNING_BACKGROUND,
                        progress = plan.progress,
                        completedStepCount = plan.completedStepCount,
                        currentStepIndex = plan.currentStepIndex,
                        stepCount = plan.steps.size,
                        headline = headline,
                        detail = detail,
                        activeConfirmationId = null,
                        interruptionReason = null,
                        finishedAt = null,
                        updatedAt = now,
                    )
                    dao.updateTask(next.toEntity())
                    dao.deleteSteps(taskId)
                    dao.insertSteps(
                        plan.steps.map { seed ->
                            TaskStepEntity(
                                id = "$taskId-S${seed.index + 1}",
                                taskId = taskId,
                                stepIndex = seed.index,
                                title = seed.title,
                                detail = seed.detail,
                                status = FollowUpResetPlanBuilder.resetStatus(StepStatus.PENDING).name,
                                externalAction = seed.externalAction,
                                actionSummary = seed.actionSummary,
                                actionDetail = seed.actionDetail,
                                actionType = seed.actionType.name,
                                startedAt = null,
                                finishedAt = null,
                            )
                        },
                    )
                    logEvent(taskId, TaskPhase.RUNNING_BACKGROUND, TaskEventKind.STATE, "同会话追问：$followUpPrompt")
                    appendChatLocked(taskId, ChatRole.USER, followUpPrompt)
                    val appended = llm.appendUserFollowUpLocked(taskId, followUpPrompt, now)
                    if (!appended) throw IllegalStateException("LLM 会话缺失，追问事务回滚")
                }
                currentTaskId = taskId
                refreshLocked()
                return true
            } finally {
                llm.lock.unlock()
            }
        } finally {
            mutex.unlock()
        }
    }

    suspend fun skipStep(taskId: String, stepId: String) = mutex.withLock {
        val taskBefore = dao.task(taskId)?.toDomain() ?: return@withLock
        if (taskBefore.phase.isTerminal) return@withLock
        val step = dao.step(stepId) ?: return@withLock
        if (step.status == StepStatus.DONE.name || step.status == StepStatus.SKIPPED.name) {
            return@withLock
        }
        val now = clock()
        dao.updateStep(
            step.copy(
                status = StepStatus.SKIPPED.name,
                finishedAt = now,
            ),
        )
        logEvent(taskId, TaskPhase.RUNNING_BACKGROUND, TaskEventKind.STEP, "步骤跳过：${step.title}")
        refreshLocked()
    }

    suspend fun completeTask(
        taskId: String,
        detail: String,
        appendChatMessage: Boolean = true,
    ) = mutex.withLock {
        val task = dao.task(taskId)?.toDomain() ?: return@withLock
        if (task.phase.isTerminal) return@withLock
        val now = clock()
        database.withTransaction {
            dao.closePendingConfirmations(taskId, ConfirmationStatus.CANCELLED.name, now)
            dao.steps(taskId).forEach { step ->
                if (step.status == StepStatus.PENDING.name || step.status == StepStatus.RUNNING.name ||
                    step.status == StepStatus.WAITING_CONFIRMATION.name
                ) {
                    dao.updateStep(step.copy(status = StepStatus.DONE.name, finishedAt = now))
                }
            }
            dao.updateTask(
                task.copy(
                    phase = TaskPhase.COMPLETED,
                    progress = 100,
                    completedStepCount = task.stepCount,
                    headline = "任务完成",
                    detail = detail,
                    activeConfirmationId = null,
                    finishedAt = now,
                    updatedAt = now,
                ).toEntity(),
            )
            logEvent(taskId, TaskPhase.COMPLETED, TaskEventKind.STATE, detail)
            if (appendChatMessage) {
                appendChatLocked(taskId, ChatRole.ASSISTANT, "任务完成：$detail")
            }
        }
        refreshLocked()
    }

    suspend fun failTask(taskId: String, reason: String) = mutex.withLock {
        val task = dao.task(taskId)?.toDomain() ?: return@withLock
        if (task.phase.isTerminal) return@withLock
        val now = clock()
        database.withTransaction {
            dao.closePendingConfirmations(taskId, ConfirmationStatus.CANCELLED.name, now)
            dao.steps(taskId).forEach { step ->
                when (step.status) {
                    StepStatus.RUNNING.name -> dao.updateStep(
                        step.copy(status = StepStatus.FAILED.name, finishedAt = now),
                    )

                    StepStatus.PENDING.name, StepStatus.WAITING_CONFIRMATION.name -> dao.updateStep(
                        step.copy(status = StepStatus.SKIPPED.name, finishedAt = now),
                    )

                    else -> Unit
                }
            }
            dao.updateTask(
                task.copy(
                    phase = TaskPhase.FAILED,
                    headline = "执行失败",
                    detail = reason,
                    activeConfirmationId = null,
                    finishedAt = now,
                    updatedAt = now,
                ).toEntity(),
            )
            logEvent(taskId, TaskPhase.FAILED, TaskEventKind.STATE, reason)
            appendChatLocked(taskId, ChatRole.ASSISTANT, "执行失败：$reason")
        }
        refreshLocked()
    }

    suspend fun cancelTask(
        taskId: String,
        reason: String,
        source: String,
    ) = mutex.withLock {
        val task = dao.task(taskId)?.toDomain() ?: return@withLock
        if (task.phase.isTerminal) return@withLock
        cancelLocked(task, reason, source)
        refreshLocked()
    }

    private suspend fun cancelLocked(task: TaskRecord, reason: String, source: String) {
        val now = clock()
        database.withTransaction {
            dao.closePendingConfirmations(task.id, ConfirmationStatus.CANCELLED.name, now)
            dao.steps(task.id).forEach { step ->
                when (step.status) {
                    StepStatus.RUNNING.name, StepStatus.WAITING_CONFIRMATION.name,
                    StepStatus.PENDING.name,
                    -> dao.updateStep(step.copy(status = StepStatus.SKIPPED.name, finishedAt = now))

                    else -> Unit
                }
            }
            dao.updateTask(
                task.copy(
                    phase = TaskPhase.CANCELLED,
                    activeConfirmationId = null,
                    headline = "任务已取消",
                    detail = reason,
                    finishedAt = now,
                    updatedAt = now,
                ).toEntity(),
            )
            logEvent(task.id, TaskPhase.CANCELLED, TaskEventKind.STATE, "来自$source 的取消：$reason")
            appendChatLocked(task.id, ChatRole.ASSISTANT, "已取消任务：$reason")
        }
    }

    // ---------------------------------------------------------------------
    // 确认与幂等台账
    // ---------------------------------------------------------------------

    suspend fun requestConfirmation(
        taskId: String,
        stepId: String?,
        actionId: String = "",
        toolCallId: String? = null,
        title: String,
        actionSummary: String,
        detail: String,
        actionType: ConfirmationActionType,
        actionTarget: String = "",
        actionContent: String = "",
        actionFingerprint: String = "",
        uncertainRecovery: Boolean = false,
    ): ConfirmationRequest? = mutex.withLock {
        val task = dao.task(taskId)?.toDomain() ?: return@withLock null
        if (task.phase.isTerminal) return@withLock null
        val resolvedActionId = actionId.ifBlank { stepId ?: "ACT-" + shortId() }
        // P3-07：保留原始首尾空白（与内存登记原样执行文本逐字一致，不 trim 造成卡面与执行文本缝隙）。
        val resolvedTarget = actionTarget
        val resolvedContent = actionContent
        val resolvedFingerprint = actionFingerprint.ifBlank {
            ActionIdentity.fingerprint(
                taskId = taskId,
                actionId = resolvedActionId,
                actionType = actionType.name,
                target = resolvedTarget.ifBlank { actionSummary },
                content = resolvedContent,
            )
        }
        val existing = dao.pendingConfirmation(taskId)
        if (existing != null &&
            existing.actionId == resolvedActionId &&
            existing.actionFingerprint == resolvedFingerprint
        ) {
            if (!ensureTaskWaitingForConfirmationLocked(taskId, existing.id)) return@withLock null
            refreshLocked()
            return@withLock existing.toDomain()
        }

        val now = clock()
        val step = stepId?.let { dao.step(it) }
        val request = ConfirmationRequest(
            id = "CFM-" + shortId(),
            taskId = taskId,
            stepId = stepId,
            actionId = resolvedActionId,
            toolCallId = toolCallId,
            title = title,
            actionSummary = actionSummary,
            detail = detail,
            actionType = actionType,
            actionTarget = resolvedTarget,
            actionContent = resolvedContent,
            actionFingerprint = resolvedFingerprint,
            uncertainRecovery = uncertainRecovery,
            status = ConfirmationStatus.PENDING,
            createdAt = now,
        )
        database.withTransaction {
            if (existing != null) {
                dao.updateConfirmation(
                    existing.copy(
                        status = ConfirmationStatus.SUPERSEDED.name,
                        resolvedAt = now,
                        supersededBy = request.id,
                    ),
                )
            }
            // 同任务其余历史 PENDING 一并关闭，保证任何时刻至多一张待确认卡。
            dao.closeOtherPendingConfirmations(
                taskId = taskId,
                keepId = existing?.id.orEmpty(),
                targetStatus = ConfirmationStatus.SUPERSEDED.name,
                now = now,
            )
            dao.insertConfirmation(request.toEntity())
            if (step != null) {
                val currentStatus = runCatching { StepStatus.valueOf(step.status) }
                    .getOrDefault(StepStatus.PENDING)
                val nextStatus = StepProgressPolicy.statusAfterConfirmationRequest(currentStatus)
                if (nextStatus.name != step.status) {
                    dao.updateStep(step.copy(status = nextStatus.name))
                }
            }
            dao.updateTask(
                task.copy(
                    phase = TaskPhase.WAITING_CONFIRMATION,
                    activeConfirmationId = request.id,
                    headline = "等待你确认外部动作",
                    detail = actionSummary,
                    updatedAt = now,
                ).toEntity(),
            )
            logEvent(
                taskId,
                TaskPhase.WAITING_CONFIRMATION,
                TaskEventKind.CONFIRMATION,
                "等待确认：$actionSummary",
            )
            appendChatLocked(taskId, ChatRole.ASSISTANT, "需要你确认：$actionSummary")
        }
        refreshLocked()
        request
    }

    /** 确保指定 PENDING 确认卡绑定到任务的 activeConfirmationId 且任务进入待确认态；任务终态或卡失效返回 false。 */
    suspend fun ensureTaskWaitingForConfirmation(taskId: String, confirmationId: String): Boolean = mutex.withLock {
        val ok = ensureTaskWaitingForConfirmationLocked(taskId, confirmationId)
        if (ok) refreshLocked()
        ok
    }

    /** 调用方必须已持有本仓库 mutex。锁内只调 DAO 与私有 *Locked，不调 llm 公开抢锁方法。 */
    private suspend fun ensureTaskWaitingForConfirmationLocked(
        taskId: String,
        confirmationId: String,
    ): Boolean {
        val task = dao.task(taskId)?.toDomain() ?: return false
        if (task.phase.isTerminal) return false
        val card = dao.confirmation(confirmationId) ?: return false
        if (card.taskId != taskId || card.status != ConfirmationStatus.PENDING.name) return false
        val now = clock()
        database.withTransaction {
            dao.closeOtherPendingConfirmations(
                taskId = taskId,
                keepId = confirmationId,
                targetStatus = ConfirmationStatus.SUPERSEDED.name,
                now = now,
            )
            dao.updateTask(
                task.copy(
                    phase = TaskPhase.WAITING_CONFIRMATION,
                    activeConfirmationId = confirmationId,
                    updatedAt = now,
                ).toEntity(),
            )
        }
        return true
    }

    suspend fun resolveConfirmation(
        taskId: String?,
        confirmationId: String?,
        action: TaskAction,
        expectedFingerprint: String? = null,
        source: ActionSource,
    ): ResolutionResult = mutex.withLock {
        if (action == TaskAction.CONFIRM && !source.allowsConfirmation) {
            logEvent(
                taskId,
                dao.task(taskId ?: "")?.let { parseTaskPhaseOrFailed(it.phase) } ?: TaskPhase.IDLE,
                TaskEventKind.CONFIRMATION,
                "安全拦截：确认动作仅支持手动点击，已拒绝来自${source.label}的确认",
            )
            return@withLock ResolutionResult(false, ConfirmationDecision.VOICE_CONFIRM_FORBIDDEN)
        }
        if (taskId == null || confirmationId == null) {
            logEvent(
                taskId,
                TaskPhase.IDLE,
                TaskEventKind.CONFIRMATION,
                "忽略无效操作：缺少任务或确认编号",
            )
            return@withLock ResolutionResult(false, ConfirmationDecision.CONFIRMATION_MISMATCH)
        }
        val task = dao.task(taskId)?.toDomain()
            ?: return@withLock ResolutionResult(false, ConfirmationDecision.TASK_MISMATCH)
        val confirmation = dao.confirmation(confirmationId)?.toDomain()
        val ledger = confirmation?.resolvedActionId
            ?.let { dao.ledgerByAction(taskId, it)?.toDomain() }
            ?: dao.ledgerByConfirmation(confirmationId)?.toDomain()
        val decision = AgentStateMachine.decideConfirmation(
            task = task,
            confirmation = confirmation,
            action = action,
            ledger = ledger,
            expectedFingerprint = expectedFingerprint,
            source = source,
        )
        if (decision != ConfirmationDecision.ALLOW) {
            val message = when (decision) {
                ConfirmationDecision.VOICE_CONFIRM_FORBIDDEN ->
                    "安全拦截：确认动作仅支持手动点击，已拒绝来自${source.label}的确认。"

                ConfirmationDecision.UNCERTAIN_LEDGER_BLOCKED ->
                    "核对拦截：动作「${confirmation?.actionSummary.orEmpty()}」(${confirmation?.resolvedActionId.orEmpty()}) 中断前已提交且结果未知，不能通过再次确认或重启重跑；请手动核实后交回处理。"

                ConfirmationDecision.ACTION_FINGERPRINT_MISMATCH ->
                    "安全拦截：确认卡片内容与当前待执行参数不一致（目标或正文已变更），已作废本次确认。"

                ConfirmationDecision.LEDGER_ALREADY_EXISTS ->
                    "幂等拦截：该动作（${confirmation?.resolvedActionId.orEmpty()}）已存在台账记录，拒绝重复执行。"

                else -> "忽略重复或过期操作（${action.name} / $confirmationId）：$decision"
            }
            logEvent(taskId, task.phase, TaskEventKind.CONFIRMATION, message)
            if (decision == ConfirmationDecision.UNCERTAIN_LEDGER_BLOCKED ||
                decision == ConfirmationDecision.ACTION_FINGERPRINT_MISMATCH ||
                decision == ConfirmationDecision.VOICE_CONFIRM_FORBIDDEN
            ) {
                appendChatLocked(taskId, ChatRole.ASSISTANT, message)
                refreshLocked()
            }
            return@withLock ResolutionResult(false, decision, confirmation)
        }

        val now = clock()
        val request = confirmation ?: return@withLock ResolutionResult(false, ConfirmationDecision.CONFIRMATION_MISMATCH)
        val updatedStatus = when (action) {
            TaskAction.CONFIRM -> ConfirmationStatus.CONFIRMED
            TaskAction.REJECT -> ConfirmationStatus.REJECTED
            TaskAction.CANCEL -> ConfirmationStatus.CANCELLED
        }
        val updatedRequest = request.copy(
            status = updatedStatus,
            resolvedAt = now,
        )
        val step = request.stepId?.let { dao.step(it) }
        database.withTransaction {
            dao.updateConfirmation(updatedRequest.toEntity())
            when (action) {
                TaskAction.CONFIRM -> {
                    step?.let {
                        dao.updateStep(
                            it.copy(
                                status = StepStatus.RUNNING.name,
                                startedAt = it.startedAt ?: now,
                            ),
                        )
                    }
                    dao.updateTask(
                        task.copy(
                            phase = TaskPhase.RUNNING_BACKGROUND,
                            activeConfirmationId = null,
                            headline = "已确认，开始执行外部动作",
                            detail = updatedRequest.actionSummary,
                            updatedAt = now,
                        ).toEntity(),
                    )
                    logEvent(
                        taskId,
                        TaskPhase.RUNNING_BACKGROUND,
                        TaskEventKind.CONFIRMATION,
                        "确认生效：${updatedRequest.actionSummary}",
                    )
                    appendChatLocked(taskId, ChatRole.ASSISTANT, "已确认，开始执行：${updatedRequest.actionSummary}")
                }

                TaskAction.REJECT -> {
                    step?.let { dao.updateStep(it.copy(status = StepStatus.SKIPPED.name, finishedAt = now)) }
                    dao.updateTask(
                        task.copy(
                            phase = TaskPhase.REJECTED,
                            activeConfirmationId = null,
                            headline = "你拒绝了这一步",
                            detail = "已停止「${updatedRequest.actionSummary}」，不会继续执行。",
                            finishedAt = now,
                            updatedAt = now,
                        ).toEntity(),
                    )
                    logEvent(taskId, TaskPhase.REJECTED, TaskEventKind.CONFIRMATION, "拒绝：${updatedRequest.actionSummary}")
                    appendChatLocked(taskId, ChatRole.ASSISTANT, "已拒绝并停止：${updatedRequest.actionSummary}")
                }

                TaskAction.CANCEL -> {
                    step?.let { dao.updateStep(it.copy(status = StepStatus.SKIPPED.name, finishedAt = now)) }
                    dao.updateTask(
                        task.copy(
                            phase = TaskPhase.CANCELLED,
                            activeConfirmationId = null,
                            headline = "任务已取消",
                            detail = "已撤销当前任务，未执行的动作不会重放。",
                            finishedAt = now,
                            updatedAt = now,
                        ).toEntity(),
                    )
                    logEvent(taskId, TaskPhase.CANCELLED, TaskEventKind.CONFIRMATION, "取消：${updatedRequest.actionSummary}")
                    appendChatLocked(taskId, ChatRole.ASSISTANT, "已取消任务，未执行的动作不会重放。")
                }
            }
        }
        refreshLocked()
        ResolutionResult(true, decision, updatedRequest)
    }

    /**
     * 针对中断前已提交、结果未知（STARTED/UNKNOWN）的动作，由用户手动核实后的显式处置：
     * - verifiedSucceeded=true：把原台账置为 SUCCEEDED 并继续后续步骤，绝不重新触发外部副作用；
     * - verifiedSucceeded=false：保留 UNKNOWN 台账并终止任务，绝不重跑。
     */
    suspend fun resolveUncertainAction(
        taskId: String?,
        confirmationId: String?,
        verifiedSucceeded: Boolean,
        source: ActionSource,
    ): Boolean = mutex.withLock {
        if (taskId == null || confirmationId == null) return@withLock false
        val taskEntity = dao.task(taskId)
        val task = taskEntity?.toDomain()
        val taskPhase = taskEntity?.let { parseTaskPhaseOrFailed(it.phase) }
        val confirmation = dao.confirmation(confirmationId)?.toDomain()
        val ledgerEntity = confirmation?.let { dao.ledgerByAction(taskId, it.resolvedActionId) ?: dao.ledgerByConfirmation(it.id) }
        val ledgerStatus = ledgerEntity?.let { parseLedgerStatus(it.status) }

        val branch = RecoveryPlan.decideUncertainResolution(
            RecoveryPlan.UncertainResolutionInput(
                verifiedSucceeded = verifiedSucceeded,
                sourceAllowsConfirmation = source.allowsConfirmation,
                taskPhase = taskPhase,
                confirmationExists = confirmation != null,
                confirmationIsPending = confirmation?.isPending == true,
                confirmationIsActiveForTask = confirmation != null && task?.activeConfirmationId == confirmation.id,
                ledgerStatus = ledgerStatus,
            ),
        )

        when (branch) {
            RecoveryPlan.UncertainResolutionBranch.REJECT_SOURCE -> {
                logEvent(
                    taskId,
                    taskPhase ?: TaskPhase.IDLE,
                    TaskEventKind.CONFIRMATION,
                    "安全拦截：核实完成仅支持手动来源，已拒绝来自${source.label}的核实",
                )
                // R3 P3-03：拒绝分支补简短中文原因气泡（此前仅 logEvent，UI 只有一闪而过的 Toast）。
                appendChatLocked(
                    taskId,
                    ChatRole.ASSISTANT,
                    "本次核实未生效：为保护你的操作安全，「已核实完成」仅支持在小 D 卡片上手动点击，已拒绝来自${source.label}的请求，未执行任何动作。",
                )
                refreshLocked()
                return@withLock false
            }

            RecoveryPlan.UncertainResolutionBranch.REJECT_NO_LEDGER -> {
                val t = task ?: return@withLock false
                logEvent(
                    taskId,
                    t.phase,
                    TaskEventKind.CONFIRMATION,
                    "未发现原执行台账，已拒绝直接核实完成；请中止并重新发起任务",
                )
                appendChatLocked(
                    taskId,
                    ChatRole.ASSISTANT,
                    "未找到该历史待确认动作的执行记录（升级前尚未执行或缺少完整参数指纹），无法直接标记完成；请点击「中止并取消」后重新发起。",
                )
                refreshLocked()
                return@withLock false
            }

            RecoveryPlan.UncertainResolutionBranch.REJECT_NON_UNCERTAIN_LEDGER -> {
                val t = task ?: return@withLock false
                // 仅「核实完成」在台账已非未决态时拒绝；「中止并取消」不会进入此分支，会直接走下方 APPLY_ABORT_CANCEL。
                logEvent(
                    taskId,
                    t.phase,
                    TaskEventKind.CONFIRMATION,
                    "核对未生效：该卡关联台账已非未决状态（${ledgerEntity?.status}），未执行任何变更",
                )
                appendChatLocked(
                    taskId,
                    ChatRole.ASSISTANT,
                    "本次核实完成未生效：关联的执行台账已处于 ${ledgerEntity?.status} 状态（非结果未知未决项），没有重放或修改任何动作。若需结束残留核对卡，可点「中止并取消」。",
                )
                refreshLocked()
                return@withLock false
            }

            RecoveryPlan.UncertainResolutionBranch.REJECT_TASK_PHASE -> {
                // R3 P3-03：任务相位已变化/任务不存在时补原因事件与中文气泡，不再裸 return false 只剩 Toast。
                logEvent(
                    taskId,
                    taskPhase ?: TaskPhase.IDLE,
                    TaskEventKind.CONFIRMATION,
                    "核对未生效：任务已不在等待核对相位（${taskPhase?.label ?: "任务不存在"}），未执行任何变更",
                )
                appendChatLocked(
                    taskId,
                    ChatRole.ASSISTANT,
                    "本次核对未生效：任务已不在等待核对状态（可能已完成、已取消或状态已变化），未执行任何动作，也未重放原动作。",
                )
                refreshLocked()
                return@withLock false
            }

            RecoveryPlan.UncertainResolutionBranch.REJECT_CARD_STATE -> {
                logEvent(
                    taskId,
                    taskPhase ?: TaskPhase.IDLE,
                    TaskEventKind.CONFIRMATION,
                    "核对未生效：核对卡不存在、已处理或已不是当前待确认卡，未执行任何变更",
                )
                appendChatLocked(
                    taskId,
                    ChatRole.ASSISTANT,
                    "本次核对未生效：核对卡已处理、已失效或不是当前待确认卡，未执行任何动作。",
                )
                refreshLocked()
                return@withLock false
            }

            RecoveryPlan.UncertainResolutionBranch.APPLY_VERIFIED_SUCCEEDED,
            RecoveryPlan.UncertainResolutionBranch.APPLY_ABORT_CANCEL,
            -> {
                val t = task ?: return@withLock false
                val conf = confirmation ?: return@withLock false
                val now = clock()
                val step = conf.stepId?.let { dao.step(it) }
                database.withTransaction {
                    if (branch == RecoveryPlan.UncertainResolutionBranch.APPLY_VERIFIED_SUCCEEDED) {
                        val activeLedger = requireNotNull(ledgerEntity)
                        dao.updateConfirmation(
                            conf.copy(
                                status = ConfirmationStatus.CONFIRMED,
                                resolvedAt = now,
                            ).toEntity(),
                        )
                        dao.updateLedger(
                            activeLedger.copy(
                                status = LedgerStatus.SUCCEEDED.name,
                                summary = "经${source.label}手动核实已生效（未重放）：${conf.actionSummary}",
                                finishedAt = now,
                            ),
                        )
                        step?.let {
                            dao.updateStep(
                                it.copy(
                                    status = StepStatus.DONE.name,
                                    startedAt = it.startedAt ?: now,
                                    finishedAt = now,
                                ),
                            )
                        }
                        val updatedSteps = dao.steps(taskId)
                        val done = updatedSteps.count { it.status == StepStatus.DONE.name }
                        dao.updateTask(
                            t.copy(
                                phase = TaskPhase.RUNNING_BACKGROUND,
                                activeConfirmationId = null,
                                completedStepCount = done,
                                progress = AgentStateMachine.progressForSteps(updatedSteps.size, done),
                                headline = "已核实原动作完成，继续收尾",
                                detail = conf.actionSummary,
                                updatedAt = now,
                            ).toEntity(),
                        )
                        logEvent(
                            taskId,
                            TaskPhase.RUNNING_BACKGROUND,
                            TaskEventKind.EXECUTION,
                            "用户人工核实原动作已执行：${conf.resolvedActionId}（未重放）",
                        )
                        appendChatLocked(taskId, ChatRole.ASSISTANT, "已按你的核实记为完成并继续，未重放原动作。")
                    } else {
                        // R2 P2-1：中止分支只改卡/步骤/任务状态，绝不修改原台账（无论原台账是 STARTED/UNKNOWN 还是 SUCCEEDED/FAILED）。
                        dao.updateConfirmation(
                            conf.copy(
                                status = ConfirmationStatus.REJECTED,
                                resolvedAt = now,
                            ).toEntity(),
                        )
                        step?.let { dao.updateStep(it.copy(status = StepStatus.SKIPPED.name, finishedAt = now)) }
                        dao.updateTask(
                            t.copy(
                                phase = TaskPhase.REJECTED,
                                activeConfirmationId = null,
                                headline = "已中止未知动作任务",
                                detail = "保留原台账记录，未重放「${conf.actionSummary}」。",
                                finishedAt = now,
                                updatedAt = now,
                            ).toEntity(),
                        )
                        logEvent(
                            taskId,
                            TaskPhase.REJECTED,
                            TaskEventKind.CONFIRMATION,
                            "人工核实阶段选择中止：保留原台账，未重放",
                        )
                        appendChatLocked(taskId, ChatRole.ASSISTANT, "已停止任务并保留原执行台账，不会自动重放。")
                    }
                }
                refreshLocked()
                branch.appliedResult
            }
        }
    }

    suspend fun reserveExternalAction(
        taskId: String,
        stepId: String,
        confirmationId: String,
        actionType: String,
        actionId: String = "",
        toolCallId: String? = null,
        actionTarget: String = "",
        actionContent: String = "",
        actionFingerprint: String = "",
    ): LedgerReservation = mutex.withLock {
        val taskBefore = dao.task(taskId)?.toDomain()
        if (taskBefore == null || taskBefore.phase.isTerminal) {
            return@withLock LedgerReservation(false, null)
        }
        val resolvedActionId = actionId.ifBlank { stepId }
        val resolvedFingerprint = actionFingerprint.ifBlank {
            ActionIdentity.fingerprint(
                taskId = taskId,
                actionId = resolvedActionId,
                actionType = actionType,
                target = actionTarget,
                content = actionContent,
            )
        }
        dao.ledgerByAction(taskId, resolvedActionId)?.let { existingByAction ->
            logEvent(
                taskId,
                TaskPhase.RUNNING_BACKGROUND,
                TaskEventKind.EXECUTION,
                "动作身份台账已存在，拦截重复执行：$resolvedActionId",
            )
            return@withLock LedgerReservation(false, existingByAction.toDomain())
        }
        val idempotencyKey = ledgerKeyForAction(taskId, resolvedActionId, resolvedFingerprint)
        dao.ledgerByKey(idempotencyKey)?.let {
            logEvent(
                taskId,
                TaskPhase.RUNNING_BACKGROUND,
                TaskEventKind.EXECUTION,
                "幂等台账已存在，跳过重复执行：$idempotencyKey",
            )
            return@withLock LedgerReservation(false, it.toDomain())
        }
        val now = clock()
        val ledger = ExecutionLedger(
            id = UUID.randomUUID().toString(),
            idempotencyKey = idempotencyKey,
            taskId = taskId,
            stepId = stepId,
            confirmationId = confirmationId,
            actionId = resolvedActionId,
            toolCallId = toolCallId,
            actionFingerprint = resolvedFingerprint,
            actionType = actionType,
            status = LedgerStatus.STARTED,
            summary = "外部动作已受理，结果待确认",
            startedAt = now,
        )
        val created = try {
            database.withTransaction {
                dao.insertLedger(ledger.toEntity())
                dao.updateTask(
                    (dao.task(taskId)?.toDomain() ?: return@withTransaction).copy(
                        phase = TaskPhase.RUNNING_BACKGROUND,
                        headline = "正在执行外部动作",
                        detail = "已写入幂等台账，开始执行；中断后不会盲目重放。",
                        updatedAt = now,
                    ).toEntity(),
                )
                logEvent(
                    taskId,
                    TaskPhase.RUNNING_BACKGROUND,
                    TaskEventKind.EXECUTION,
                    "开始外部动作（幂等键 $idempotencyKey）",
                )
            }
            true
        } catch (e: Exception) {
            val existing = dao.ledgerByKey(idempotencyKey)
            if (existing != null) {
                logEvent(
                    taskId,
                    TaskPhase.RUNNING_BACKGROUND,
                    TaskEventKind.EXECUTION,
                    "唯一索引拦截重复执行：$idempotencyKey",
                )
                false
            } else {
                throw e
            }
        }
        refreshLocked()
        LedgerReservation(created, dao.ledgerByKey(idempotencyKey)?.toDomain() ?: ledger)
    }

    suspend fun markLedgerSucceeded(ledgerId: String, summary: String) = mutex.withLock {
        val ledger = dao.ledger(ledgerId)?.toDomain() ?: return@withLock
        if (!ledger.status.canTransitionTo(LedgerStatus.SUCCEEDED)) return@withLock
        val now = clock()
        database.withTransaction {
            val updated = dao.updateLedgerStatusIfInProgress(
                id = ledgerId,
                targetStatus = LedgerStatus.SUCCEEDED.name,
                summary = summary,
                finishedAt = now,
            )
            if (updated == 1) {
                logEvent(
                    ledger.taskId,
                    TaskPhase.RUNNING_BACKGROUND,
                    TaskEventKind.EXECUTION,
                    "外部动作完成：$summary",
                )
            }
        }
    }

    suspend fun markLedgerUnknown(ledgerId: String, summary: String) = mutex.withLock {
        val ledger = dao.ledger(ledgerId)?.toDomain() ?: return@withLock
        if (!ledger.status.canTransitionTo(LedgerStatus.UNKNOWN)) return@withLock
        val now = clock()
        database.withTransaction {
            val updated = dao.updateLedgerStatusIfInProgress(
                id = ledgerId,
                targetStatus = LedgerStatus.UNKNOWN.name,
                summary = summary,
                finishedAt = now,
            )
            if (updated == 1) {
                logEvent(
                    ledger.taskId,
                    TaskPhase.INTERRUPTED_VERIFYING,
                    TaskEventKind.EXECUTION,
                    "外部动作结果未知，等待核对：$summary",
                )
            }
        }
    }

    suspend fun markLedgerFailed(ledgerId: String, summary: String) = mutex.withLock {
        val ledger = dao.ledger(ledgerId)?.toDomain() ?: return@withLock
        if (!ledger.status.canTransitionTo(LedgerStatus.FAILED)) return@withLock
        val now = clock()
        database.withTransaction {
            val updated = dao.updateLedgerStatusIfInProgress(
                id = ledgerId,
                targetStatus = LedgerStatus.FAILED.name,
                summary = summary,
                finishedAt = now,
            )
            if (updated == 1) {
                logEvent(
                    ledger.taskId,
                    TaskPhase.FAILED,
                    TaskEventKind.EXECUTION,
                    "外部动作失败：$summary",
                )
            }
        }
    }

    // ---------------------------------------------------------------------
    // 进程重启恢复
    // ---------------------------------------------------------------------

    private suspend fun initializeLocked() {
        val latest = dao.latestTask()
        currentTaskId = latest?.id

        // 保证单任务：除最新任务外的残留 active 任务全部安全取消，旧确认立即失效。
        dao.activeTasks()
            .filter { latest == null || it.id != latest.id }
            .forEach {
                cancelLocked(
                    task = it.toDomain(),
                    reason = "恢复时发现残留旧任务，已自动取消",
                    source = "system",
                )
            }

        _recovery.value = if (latest != null && !latest.toDomain().phase.isTerminal) {
            recoverTask(latest)
        } else {
            RecoveryOutcome(latest?.id, false, "没有需要恢复的未完成任务")
        }
        refreshLocked()
    }

    /** P2-7：台账 `actionType`（如 `SEND_MESSAGE` / `OPEN_APP` / `DEEPSEEK_EXTERNAL_ACTION`）安全映射回确认卡类型。 */
    private fun parseLedgerConfirmationType(raw: String?): ConfirmationActionType? {
        val normalized = raw?.trim()?.uppercase()?.removePrefix("DEEPSEEK_") ?: return null
        return runCatching { ConfirmationActionType.valueOf(normalized) }.getOrNull()
    }

    private suspend fun recoverTask(entity: TaskEntity): RecoveryOutcome {
        val original = entity.toDomain()
        val steps = dao.steps(original.id)
        val stepDomains = steps.map { it.toDomain() }
        val activeConfirmation = dao.pendingConfirmation(original.id)?.toDomain()
        val ledgers = dao.ledgerForTask(original.id).map { it.toDomain() }
        val relevantStep = stepDomains
            .filter { it.externalAction && it.status != StepStatus.DONE && it.status != StepStatus.SKIPPED }
            .minByOrNull { it.index }
        // 只核对「当前这个外部步骤」对应的确认与台账，避免把上一步的 SUCCEEDED
        // 误当成当前步骤已完成，从而绕过等待确认。
        val stepConfirmation = relevantStep
            ?.let { dao.latestConfirmationForStep(it.id)?.toDomain() }
        val activeForRelevant = activeConfirmation?.takeIf {
            relevantStep == null || it.stepId == relevantStep.id
        }
        val verificationConfirmation = activeForRelevant ?: stepConfirmation
        // 严格按确认/动作身份归属匹配台账；只有无确认归属的遗留场景才允许按 stepId 兜底，
        // 避免同 step 下 call_1 的旧台账被借给 call_2。
        val selectedByStep = RecoveryPlan.selectLedgerForRecovery(
            ledgers = ledgers,
            verificationConfirmation = verificationConfirmation,
            relevantStepId = relevantStep?.id,
        )
        // P0-3：优先使用按任务直接扫描到的 STARTED/UNKNOWN 未决台账（直达 CUA 无卡/非 externalAction 步骤同样覆盖）。
        val relevantLedger = RecoveryPlan.selectPendingLedgerForTask(ledgers) ?: selectedByStep

        // 铁律：先落库 INTERRUPTED_VERIFYING，再核对台账与已落盘终态回复。
        dao.updateTask(
            original.copy(
                phase = TaskPhase.INTERRUPTED_VERIFYING,
                headline = "正在核对中断现场",
                detail = "进程曾中断，小 D 正在核对持久化台账，不会自动重放外部动作。",
                interruptionReason = "进程重启，先核对执行台账",
                updatedAt = clock(),
            ).toEntity(),
        )
        logEvent(
            original.id,
            TaskPhase.INTERRUPTED_VERIFYING,
            TaskEventKind.SYSTEM,
            "进程重启恢复：进入 INTERRUPTED_VERIFYING，开始核对台账",
        )

        // 若中断前 DeepSeek 已把最终回答落库，直接从持久化记录恢复为 COMPLETED，不重叫模型。
        val session = llmDao.session(original.id)
        val latestLlmMsg = llmDao.latestActiveMessage(original.id)
        if (session != null &&
            session.pendingToolCallsJson.isNullOrBlank() &&
            latestLlmMsg != null &&
            latestLlmMsg.role == "assistant" &&
            latestLlmMsg.toolCallsJson.isNullOrBlank() &&
            !latestLlmMsg.content.isNullOrBlank()
        ) {
            val now = clock()
            val fullReply = latestLlmMsg.content.trim()
            val savedReply = fullReply.take(800)
            val shouldAppendBubble = RecoveryPlan.shouldAppendAssistantBubble(
                existingAssistantContents = dao.assistantChatContents(original.id),
                reply = fullReply,
            )
            database.withTransaction {
                dao.closePendingConfirmations(original.id, ConfirmationStatus.CANCELLED.name, now)
                dao.steps(original.id).forEach { step ->
                    val current = runCatching { StepStatus.valueOf(step.status) }
                        .getOrDefault(StepStatus.PENDING)
                    val nextStatus = RecoveryPlan.terminalStepStatus(current)
                    if (nextStatus.name != step.status) {
                        dao.updateStep(
                            step.copy(
                                status = nextStatus.name,
                                finishedAt = step.finishedAt ?: now,
                            ),
                        )
                    }
                }
                val doneCount = dao.steps(original.id).count { it.status == StepStatus.DONE.name }
                dao.updateTask(
                    original.copy(
                        phase = TaskPhase.COMPLETED,
                        progress = 100,
                        completedStepCount = doneCount,
                        headline = "任务完成",
                        detail = savedReply,
                        activeConfirmationId = null,
                        interruptionReason = "已从本地保存的最终回答直接恢复",
                        finishedAt = now,
                        updatedAt = now,
                    ).toEntity(),
                )
                if (shouldAppendBubble) {
                    appendChatLocked(original.id, ChatRole.ASSISTANT, fullReply)
                }
                logEvent(
                    original.id,
                    TaskPhase.COMPLETED,
                    TaskEventKind.STATE,
                    "中断恢复命中已落盘最终回答，直接恢复完成态（未重调模型或动作）",
                )
            }
            refreshLocked()
            return RecoveryOutcome(original.id, false, "已从本地记录直接恢复最终回答")
        }

        val decision = InterruptionVerifier.verify(
            task = original,
            steps = stepDomains,
            activeConfirmation = verificationConfirmation,
            ledger = relevantLedger,
        )
        return when (decision) {
            is RecoveryDecision.Resume -> {
                dao.closePendingConfirmations(original.id, ConfirmationStatus.SUPERSEDED.name, clock())
                // 恢复续跑前，把失去确认的等待步骤退回 PENDING，避免 nextActionableStep 跳过外部动作。
                dao.steps(original.id).forEach { step ->
                    if (step.status == StepStatus.WAITING_CONFIRMATION.name) {
                        dao.updateStep(step.copy(status = StepStatus.PENDING.name))
                    }
                }
                var next = original.copy(
                    phase = TaskPhase.RUNNING_BACKGROUND,
                    headline = "核对完成，继续执行",
                    detail = decision.reason,
                    interruptionReason = decision.reason,
                    activeConfirmationId = null,
                    updatedAt = clock(),
                )
                if (relevantLedger?.status == LedgerStatus.SUCCEEDED && relevantStep != null) {
                    val stepEntity = dao.step(relevantStep.id)
                    if (stepEntity != null && stepEntity.status != StepStatus.DONE.name) {
                        dao.updateStep(
                            stepEntity.copy(
                                status = StepStatus.DONE.name,
                                finishedAt = clock(),
                            ),
                        )
                        val refreshedSteps = dao.steps(original.id)
                        val done = refreshedSteps.count { it.status == StepStatus.DONE.name }
                        next = next.copy(
                            completedStepCount = done,
                            progress = AgentStateMachine.progressForSteps(refreshedSteps.size, done),
                        )
                    }
                }
                dao.updateTask(next.toEntity())
                logEvent(original.id, TaskPhase.RUNNING_BACKGROUND, TaskEventKind.SYSTEM, decision.reason)
                appendChatLocked(original.id, ChatRole.ASSISTANT, decision.reason)
                refreshLocked()
                RecoveryOutcome(original.id, true, decision.reason)
            }

            is RecoveryDecision.KeepWaiting -> {
                val now = clock()
                val keep = verificationConfirmation
                database.withTransaction {
                    if (keep != null) {
                        // 保留卡之外的旧 PENDING 全部关闭，并显式回写 activeConfirmationId，
                        // 保证 UI 渲染出的卡三元组一定通过 resolveConfirmation 校验。
                        dao.closeOtherPendingConfirmations(
                            taskId = original.id,
                            keepId = keep.id,
                            targetStatus = ConfirmationStatus.SUPERSEDED.name,
                            now = now,
                        )
                    } else {
                        dao.closePendingConfirmations(
                            original.id,
                            ConfirmationStatus.SUPERSEDED.name,
                            now,
                        )
                    }
                    dao.updateTask(
                        original.copy(
                            phase = TaskPhase.WAITING_CONFIRMATION,
                            headline = "等待你确认",
                            detail = decision.reason,
                            interruptionReason = decision.reason,
                            activeConfirmationId = keep?.id,
                            updatedAt = now,
                        ).toEntity(),
                    )
                    logEvent(original.id, TaskPhase.WAITING_CONFIRMATION, TaskEventKind.SYSTEM, decision.reason)
                }
                refreshLocked()
                RecoveryOutcome(original.id, false, decision.reason)
            }

            is RecoveryDecision.RequireReconfirmation -> {
                val baseConf = verificationConfirmation
                val ledger = relevantLedger
                val step = ledger?.stepId?.let { lid -> stepDomains.firstOrNull { it.id == lid } }
                    ?: relevantStep
                    ?: stepDomains.firstOrNull { it.externalAction }
                val isUncertain = ledger?.status?.isUncertain == true
                val uncertainLedgers = ledgers.filter { it.status.isUncertain }

                // P2-7：存在未决台账时，卡片动作身份（actionId/fingerprint/type/toolCallId）一律以台账为准；
                // target/content 仅在确认卡与本台账动作身份一致（或按台账原 confirmationId 找到对应原卡）时补展示，绝不串旧卡字段。
                val baseConfMatchesLedger = baseConf != null && ledger != null &&
                    (baseConf.resolvedActionId == ledger.actionId ||
                        (ledger.actionFingerprint.isNotBlank() && baseConf.actionFingerprint == ledger.actionFingerprint))
                val ledgerConf = ledger?.confirmationId?.takeIf { it.isNotBlank() }
                    ?.let { cid -> dao.confirmation(cid)?.toDomain() }
                val ledgerConfMatches = ledger?.let { l ->
                    ledgerConf != null && (
                        ledgerConf.resolvedActionId == l.actionId ||
                            (l.actionFingerprint.isNotBlank() && ledgerConf.actionFingerprint == l.actionFingerprint)
                        )
                } == true

                val stableActionId: String
                val stableType: ConfirmationActionType
                val stableTarget: String
                val stableContent: String
                val stableSummary: String
                val stableFingerprint: String
                val stableToolCallId: String?
                val cardStepId: String?
                val ledgerMismatchNote: String?

                if (ledger != null) {
                    stableActionId = ledger.actionId.takeIf { it.isNotBlank() }
                        ?: (if (ledgerConfMatches) ledgerConf!!.resolvedActionId else null)
                        ?: step?.id
                        ?: "ACT-" + shortId()
                    stableType = parseLedgerConfirmationType(ledger.actionType)
                        ?: (if (ledgerConfMatches) ledgerConf!!.actionType else null)
                        ?: (if (baseConfMatchesLedger) baseConf?.actionType else null)
                        ?: ConfirmationActionType.EXTERNAL_ACTION
                    stableTarget = when {
                        ledgerConfMatches -> ledgerConf!!.actionTarget
                        baseConfMatchesLedger -> baseConf?.actionTarget.orEmpty()
                        else -> ""
                    }
                    stableContent = when {
                        ledgerConfMatches -> ledgerConf!!.actionContent
                        baseConfMatchesLedger -> baseConf?.actionContent.orEmpty()
                        else -> ""
                    }
                    stableSummary = when {
                        ledgerConfMatches && ledgerConf!!.actionSummary.isNotBlank() -> ledgerConf.actionSummary
                        baseConfMatchesLedger && !baseConf?.actionSummary.isNullOrBlank() -> baseConf!!.actionSummary
                        else -> "核对未决台账动作：${ledger.actionType}（${stableActionId.take(16)}）"
                    }
                    stableFingerprint = ledger.actionFingerprint.takeIf { it.isNotBlank() }
                        ?: (if (ledgerConfMatches) ledgerConf!!.actionFingerprint.takeIf { it.isNotBlank() } else null)
                        ?: (if (baseConfMatchesLedger) baseConf?.actionFingerprint?.takeIf { it.isNotBlank() } else null)
                        ?: ActionIdentity.fingerprint(
                            taskId = original.id,
                            actionId = stableActionId,
                            actionType = stableType.name,
                            target = stableTarget.ifBlank { stableSummary },
                            content = stableContent,
                        )
                    stableToolCallId = ledger.toolCallId
                        ?: (if (ledgerConfMatches) ledgerConf!!.toolCallId else null)
                        ?: (if (baseConfMatchesLedger) baseConf?.toolCallId else null)
                    cardStepId = ledger.stepId?.takeIf { it.isNotBlank() } ?: step?.id
                    ledgerMismatchNote = when {
                        !baseConfMatchesLedger && baseConf != null ->
                            "提示：任务内另有历史确认卡（动作 ${baseConf.resolvedActionId}），与本次未决台账非同一动作；本卡不展示旧卡的目标与正文以免误导核对。"
                        stableTarget.isBlank() && stableContent.isBlank() ->
                            "说明：原确认卡字段未直接关联本台账，已按台账身份重建。台账记录：${ledger.summary.orEmpty().ifBlank { "外部动作结果未知" }}（动作类型 ${ledger.actionType}）。"
                        else -> null
                    }
                } else {
                    stableActionId = baseConf?.resolvedActionId ?: step?.id ?: "ACT-" + shortId()
                    stableType = baseConf?.actionType ?: step?.actionType ?: ConfirmationActionType.EXTERNAL_ACTION
                    stableTarget = baseConf?.actionTarget.orEmpty()
                    stableContent = baseConf?.actionContent.orEmpty()
                    stableSummary = baseConf?.actionSummary
                        ?.takeIf { it.isNotBlank() }
                        ?: step?.actionSummary
                        ?: step?.detail
                        ?: "上次外部动作结果未知"
                    stableFingerprint = baseConf?.actionFingerprint
                        ?.takeIf { it.isNotBlank() }
                        ?: ActionIdentity.fingerprint(
                            taskId = original.id,
                            actionId = stableActionId,
                            actionType = stableType.name,
                            target = stableTarget.ifBlank { stableSummary },
                            content = stableContent,
                        )
                    stableToolCallId = baseConf?.toolCallId
                    cardStepId = step?.id
                    ledgerMismatchNote = null
                }

                val request = ConfirmationRequest(
                    id = "CFM-" + shortId(),
                    taskId = original.id,
                    stepId = cardStepId,
                    actionId = stableActionId,
                    toolCallId = stableToolCallId,
                    title = if (isUncertain) "中断核对：动作结果未知" else "中断后需要重新确认",
                    actionSummary = stableSummary,
                    detail = buildString {
                        if (stableTarget.isNotBlank()) append("目标：$stableTarget\n")
                        if (stableContent.isNotBlank()) append("正文：$stableContent\n")
                        append(decision.reason)
                        if (ledgerMismatchNote != null) append("\n").append(ledgerMismatchNote)
                        if (uncertainLedgers.size > 1) {
                            append(
                                "\n多未决台账提示：本任务共有 ${uncertainLedgers.size} 条未决台账，本卡对应最新 1 条；" +
                                    "其余 ${uncertainLedgers.size - 1} 条仍锁定防重绝不自动重放。可先点「中止并取消」一次性终止本任务，或处理本条后重新核对。",
                            )
                        }
                        if (isUncertain) {
                            append("\n原动作身份（$stableActionId）已写入防重台账，再次点「确认执行」也会拦截，请先手工核实或取消。")
                        }
                    },
                    actionType = stableType,
                    actionTarget = stableTarget,
                    actionContent = stableContent,
                    actionFingerprint = stableFingerprint,
                    uncertainRecovery = isUncertain,
                    status = ConfirmationStatus.PENDING,
                    createdAt = clock(),
                )
                database.withTransaction {
                    // 插入新核对卡前批量关闭同任务全部旧 PENDING，保证待确认卡唯一。
                    dao.closePendingConfirmations(
                        original.id,
                        ConfirmationStatus.SUPERSEDED.name,
                        clock(),
                    )
                    dao.insertConfirmation(request.toEntity())
                    if (cardStepId != null) {
                        val current = dao.step(cardStepId)
                        if (current != null) {
                            val currentStatus = runCatching { StepStatus.valueOf(current.status) }
                                .getOrDefault(StepStatus.PENDING)
                            val nextStatus = StepProgressPolicy.statusAfterConfirmationRequest(currentStatus)
                            if (nextStatus.name != current.status) {
                                dao.updateStep(current.copy(status = nextStatus.name))
                            }
                        }
                    }
                    dao.updateTask(
                        original.copy(
                            phase = TaskPhase.WAITING_CONFIRMATION,
                            activeConfirmationId = request.id,
                            headline = if (isUncertain) "核对中断：交回人工处理" else "中断核对：需要重新确认",
                            detail = decision.reason,
                            interruptionReason = decision.reason,
                            updatedAt = clock(),
                        ).toEntity(),
                    )
                    logEvent(
                        original.id,
                        TaskPhase.WAITING_CONFIRMATION,
                        TaskEventKind.CONFIRMATION,
                        if (uncertainLedgers.size > 1) {
                            "${decision.reason}（未决台账共 ${uncertainLedgers.size} 条，已逐条锁定防重，当前核对最新 1 条）"
                        } else {
                            decision.reason
                        },
                    )
                    appendChatLocked(
                        original.id,
                        ChatRole.ASSISTANT,
                        if (uncertainLedgers.size > 1) {
                            "${decision.reason}（本任务另有 ${uncertainLedgers.size - 1} 条未决台账已锁定防重，详见核对卡说明）"
                        } else {
                            decision.reason
                        },
                    )
                }
                refreshLocked()
                RecoveryOutcome(original.id, false, decision.reason)
            }

            is RecoveryDecision.Fail -> {
                val now = clock()
                database.withTransaction {
                    dao.closePendingConfirmations(original.id, ConfirmationStatus.CANCELLED.name, now)
                    dao.steps(original.id).forEach { step ->
                        when (step.status) {
                            StepStatus.RUNNING.name -> dao.updateStep(
                                step.copy(status = StepStatus.FAILED.name, finishedAt = now),
                            )

                            StepStatus.PENDING.name, StepStatus.WAITING_CONFIRMATION.name -> dao.updateStep(
                                step.copy(status = StepStatus.SKIPPED.name, finishedAt = now),
                            )

                            else -> Unit
                        }
                    }
                    dao.updateTask(
                        original.copy(
                            phase = TaskPhase.FAILED,
                            headline = "核对失败，任务停止",
                            detail = decision.reason,
                            interruptionReason = decision.reason,
                            finishedAt = now,
                            updatedAt = now,
                        ).toEntity(),
                    )
                    logEvent(original.id, TaskPhase.FAILED, TaskEventKind.SYSTEM, decision.reason)
                    appendChatLocked(original.id, ChatRole.ASSISTANT, decision.reason)
                }
                refreshLocked()
                RecoveryOutcome(original.id, false, decision.reason)
            }

            RecoveryDecision.NoTask -> {
                refreshLocked()
                RecoveryOutcome(original.id, false, "任务已结束，无需恢复")
            }
        }
    }

    // ---------------------------------------------------------------------
    // UI 投影 / 事件 / 对话
    // ---------------------------------------------------------------------

    suspend fun setListening(value: Boolean) = mutex.withLock {
        if (listening == value) return@withLock
        listening = value
        sequence += 1
        _snapshot.value = _snapshot.value.copy(
            listening = value,
            updatedAt = clock(),
            sequence = sequence,
        )
        logEvent(
            currentTaskId,
            _snapshot.value.phase,
            TaskEventKind.SYSTEM,
            if (value) "检测到唤醒词「小 D 小 D」，正在收音…" else "收音结束，等待下一条指令",
        )
    }

    suspend fun resetView() = mutex.withLock {
        currentTaskId = null
        listening = false
        sequence += 1
        _snapshot.value = TaskSnapshot(updatedAt = clock(), sequence = sequence)
        _steps.value = emptyList()
        logEvent(null, TaskPhase.IDLE, TaskEventKind.SYSTEM, "已新建空白对话，历史仍保留在 Room")
    }

    suspend fun selectTask(taskId: String): Boolean = mutex.withLock {
        if (dao.task(taskId) == null) return@withLock false
        currentTaskId = taskId
        refreshLocked()
        true
    }

    suspend fun appendChat(taskId: String?, role: ChatRole, content: String) = mutex.withLock {
        appendChatLocked(taskId, role, content)
    }

    suspend fun logSystem(message: String) = mutex.withLock {
        logEvent(currentTaskId, _snapshot.value.phase, TaskEventKind.SYSTEM, message)
    }

    private suspend fun refreshLocked() {
        val taskEntity = currentTaskId?.let { dao.task(it) }
        if (taskEntity == null) {
            sequence += 1
            _snapshot.value = TaskSnapshot(
                listening = listening,
                updatedAt = clock(),
                sequence = sequence,
            )
            _steps.value = emptyList()
            return
        }
        val steps = dao.steps(taskEntity.id).map { it.toDomain() }
        val confirmation = dao.pendingConfirmation(taskEntity.id)?.toDomain()
        sequence += 1
        _snapshot.value = taskEntity.toDomain().toSnapshot(
            confirmation = confirmation,
            steps = steps,
            listening = listening,
            sequence = sequence,
        )
        _steps.value = steps
    }

    private fun observeGlobalFlows() {
        scope.launch {
            dao.observeTasks().collect { tasks ->
                _history.value = tasks.map { it.toDomain() }
            }
        }
        scope.launch {
            dao.observeActiveTasks().collect { tasks ->
                _activeTasks.value = tasks.map { it.toDomain() }
            }
        }
        scope.launch {
            dao.observeEvents().collect { events ->
                _events.value = events.map { it.toDomain().toTimeline() }
            }
        }
        scope.launch {
            dao.observeChatMessages().collect { messages ->
                _chatMessages.value = messages.map { it.toDomain() }
            }
        }
    }

    private suspend fun logEvent(
        taskId: String?,
        phase: TaskPhase,
        kind: TaskEventKind,
        message: String,
    ) {
        dao.insertEvent(eventEntity(taskId, phase, kind, message))
        eventWriteCount += 1
        if (eventWriteCount >= EVENT_PRUNE_EVERY) {
            eventWriteCount = 0
            try {
                dao.pruneEvents(EVENT_KEEP_ROWS)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                android.util.Log.w("XiaoDState", "prune task_events failed", e)
            }
        }
    }

    private suspend fun appendChatLocked(taskId: String?, role: ChatRole, content: String) {
        dao.upsertChatMessage(chatEntity(taskId, role, content))
    }

    private fun eventEntity(
        taskId: String?,
        phase: TaskPhase,
        kind: TaskEventKind,
        message: String,
    ): TaskEventEntity = TaskEventEntity(
        taskId = taskId,
        at = clock(),
        phase = phase.name,
        kind = kind.name,
        message = message,
    )

    private fun chatEntity(taskId: String?, role: ChatRole, content: String): ChatMessageEntity =
        ChatMessageEntity(
            id = UUID.randomUUID().toString(),
            taskId = taskId,
            role = role.name,
            content = content,
            createdAt = clock(),
        )

    private fun ledgerKeyForAction(
        taskId: String,
        actionId: String,
        actionFingerprint: String,
    ): String = "action:$taskId:$actionId:$actionFingerprint"

    private fun shortId(): String = UUID.randomUUID().toString()
        .replace("-", "")
        .take(10)
        .uppercase(Locale.ROOT)

    private companion object {
        const val EVENT_PRUNE_EVERY = 50
        const val EVENT_KEEP_ROWS = 2000
    }
}

