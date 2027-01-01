package com.xiaod.agent.core

import android.content.Context
import android.os.Process
import com.xiaod.agent.core.cua.CuaConfirmationRegistry
import com.xiaod.agent.core.cua.CuaTaskRecoveryPolicy
import com.xiaod.agent.core.cua.UncertainRecoveryRouting
import com.xiaod.agent.core.engine.SimulatedAgentExecutor
import com.xiaod.agent.core.llm.DeepSeekAgentExecutor
import com.xiaod.agent.core.llm.DeepSeekTestResult
import com.xiaod.agent.core.llm.DeepSeekUsage
import com.xiaod.agent.core.llm.LlmMode
import com.xiaod.agent.core.llm.LlmRepository
import com.xiaod.agent.core.llm.UsageStage
import com.xiaod.agent.core.llm.redactSecrets
import com.xiaod.agent.core.model.ActionSource
import com.xiaod.agent.core.model.ConfirmationActionType
import com.xiaod.agent.core.model.PlannedStep
import com.xiaod.agent.core.model.TaskAction
import com.xiaod.agent.core.model.TaskPhase
import com.xiaod.agent.core.model.TaskRecord
import com.xiaod.agent.core.model.TaskStep
import com.xiaod.agent.core.state.TaskStateRepository
import com.xiaod.agent.core.state.TerminalObservationPolicy
import com.xiaod.agent.notify.NotificationController
import com.xiaod.agent.service.AgentTaskService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Agent 统一入口。
 *
 * App 内按钮、通知栏 Action、原生超级岛按钮都调用 [resolveTaskAction]；
 * 模拟任务走 SimulatedAgentExecutor，配置了 Key 且未离线时走 DeepSeekAgentExecutor。
 * 终态通知仍保留 Step 1 验收过的「原生超级岛展示 6 秒后收口/降级」策略。
 */
class AgentEngine(
    private val context: Context,
    private val repository: TaskStateRepository,
    private val executor: SimulatedAgentExecutor,
    private val deepSeek: DeepSeekAgentExecutor,
    private val llm: LlmRepository,
    private val prefs: AppPreferences,
    private val notifications: NotificationController,
    private val scope: CoroutineScope,
) {
    private var observationJob: Job? = null
    private var listeningJob: Job? = null
    private var terminalDemoteJob: Job? = null
    private val engineMutex = Mutex()
    @Volatile
    private var suppressedTerminalTaskId: String? = null

    /**
     * Step 3.2 N-04：CUA 真实执行器。由 AppGraph 在装配阶段注入；
     * 为 null 时 CUA 确认不会误落到模拟执行器（见 [resolveTaskAction] 的 CUA 分支）。
     */
    @Volatile
    var cuaExecutor: com.xiaod.agent.core.cua.CuaPipelineExecutor? = null

    /** Step 3.2 生产回合编排器：负责 L0 打开 App、东方财富只读与 RIL 多步闭环。 */
    @Volatile
    var cuaOrchestrator: com.xiaod.agent.core.cua.CuaTurnOrchestrator? = null

    fun start() {
        if (observationJob?.isActive == true) return
        // 仅在单一 collect 协程内按连续两次活跃快照求差集，杜绝外部写入与 Flow 发射时序竞态。
        var previousActiveIds: Set<String> = emptySet()
        observationJob = scope.launch {
            // 通知/FGS 生命周期跟随「活跃执行任务」流，而非 UI 浏览的 currentTaskId。
            repository.activeTasks.collect { activeTasks ->
                val activeIds = activeTasks.map { it.id }.toSet()
                val (finishedIds, nextPreviousIds) =
                    TerminalObservationPolicy.advanceActiveTracking(previousActiveIds, activeIds)
                previousActiveIds = nextPreviousIds
                val suppressedId = suppressedTerminalTaskId
                val promotableFinishedIds = if (suppressedId != null && suppressedId in finishedIds) {
                    suppressedTerminalTaskId = null
                    finishedIds - suppressedId
                } else {
                    finishedIds
                }
                val active = activeTasks.firstOrNull()
                terminalDemoteJob?.cancel()
                if (active != null) {
                    val snap = repository.snapshotForTask(active.id)
                    if (snap != null) notifications.render(snap, promoteTerminal = false)
                    return@collect
                }
                // 无活跃执行任务：只处理本次「活跃→终态」差集，绝不捞历史残留 ID。
                val promotedId = promotableFinishedIds.maxByOrNull { id ->
                    repository.getTask(id)?.updatedAt ?: 0L
                } ?: return@collect
                val finishedTask = repository.getTask(promotedId) ?: return@collect
                val snap = repository.snapshotForTask(promotedId) ?: return@collect
                val decision = TerminalObservationPolicy.onSnapshot(
                    snapshotTaskId = promotedId,
                    snapshotPhase = finishedTask.phase,
                    knownActiveTaskIds = promotableFinishedIds,
                    hasActiveExecutionTask = false,
                )
                if (decision.renderTaskNotification) {
                    notifications.render(snap, promoteTerminal = decision.promoteTerminal)
                }
                if (decision.scheduleDemote) {
                    terminalDemoteJob = scope.launch {
                        // 方案 C：终态仅在原生超级岛短留 6 秒展示结果，随后只触发收口/降级意图；
                        // FGS 摘除收敛到 AgentTaskService 路径（含 stopService 触发的 onDestroy），
                        // 与 Service 6.5s 通知降级并存但经幂等守卫保护。
                        delay(6_000)
                        val activeNow = repository.latestActiveTask()?.id
                        val latest = repository.getTask(promotedId) ?: return@launch
                        if (!TerminalObservationPolicy.shouldDemoteAndStop(
                                finishedTaskId = promotedId,
                                finishedPhase = latest.phase,
                                activeTaskId = activeNow,
                            )
                        ) {
                            return@launch
                        }
                        val latestSnap = repository.snapshotForTask(promotedId) ?: snap
                        notifications.closeoutTerminal(latestSnap)
                        AgentTaskService.stop(context)
                    }
                }
            }
        }
        // activeTasks 只描述执行任务；纯 IDLE 下的「正在聆听」仍需由全局 listening 状态驱动通知/超级岛。
        // 只响应 listening 的变化，且不覆盖活跃任务/正在浏览的历史任务通知。
        scope.launch {
            var lastListening: Boolean? = null
            var renderedIdleListening = false
            repository.snapshot.collect { snapshot ->
                val listening = snapshot.listening
                if (lastListening == listening) return@collect
                lastListening = listening
                if (listening) {
                    if (repository.latestActiveTask() == null && snapshot.isIdle) {
                        notifications.render(snapshot, promoteTerminal = false)
                        renderedIdleListening = true
                    }
                } else if (renderedIdleListening) {
                    renderedIdleListening = false
                    // 聆听中途点开历史任务后 snapshot.isIdle 可能已为 false；只要 1001 曾被聆听状态渲染，
                    // 结束聆听时必须主动撤掉，不能让「正在聆听」常驻。
                    if (repository.latestActiveTask() == null) {
                        notifications.cancelTaskNotification()
                    }
                }
            }
        }
        scope.launch {
            if (!awaitRepositoryReady()) return@launch
            val recovery = repository.recovery.value
            val taskId = recovery?.taskId
            if (recovery?.shouldResume == true && taskId != null) {
                engineMutex.withLock { resumeExecutorForLocked(taskId) }
                ensureTaskService()
            } else if (repository.latestActiveTask() != null) {
                ensureTaskService()
            }
        }
    }

    /** 对话栏统一入口：若当前处于可续聊的已完成 DeepSeek 会话则原地追问，否则开启新任务。 */
    fun submitUserMessage(
        prompt: String,
        onTaskBound: ((String) -> Unit)? = null,
    ) {
        scope.launch {
            if (!awaitRepositoryReady()) return@launch
            val cleanPrompt = prompt.trim()
            if (cleanPrompt.isBlank()) return@launch
            engineMutex.withLock {
                // Step 3.2：优先路由显式手机操控 / L0 打开 App / 东方财富只读指令，不误抢普通聊天。
                val orchestrator = cuaOrchestrator
                val cuaIntent = orchestrator?.classifyIntent(cleanPrompt)
                    ?: com.xiaod.agent.core.cua.CuaUserIntent.NotCua
                if (orchestrator != null && cuaIntent !is com.xiaod.agent.core.cua.CuaUserIntent.NotCua) {
                    val cuaTaskId = startCuaTaskLocked(orchestrator, cleanPrompt, cuaIntent)
                    if (cuaTaskId != null) {
                        onTaskBound?.invoke(cuaTaskId)
                    }
                    return@withLock
                }

                val current = repository.currentTaskRecord()
                val session = current?.let { llm.session(it.id) }
                val config = prefs.deepSeekConfig()
                if (current != null &&
                    !current.isTestTask &&
                    current.phase == TaskPhase.COMPLETED &&
                    session?.mode == com.xiaod.agent.core.llm.LlmMode.DEEPSEEK &&
                    config.enabled
                ) {
                    val baseChanged = session.baseUrl.trim().trimEnd('/') != config.normalizedBaseUrl
                    val keyChanged = session.credentialFingerprint.isBlank() ||
                        session.credentialFingerprint != config.credentialFingerprint
                    if (baseChanged || keyChanged) {
                        repository.logSystem("模型服务地址或 API 凭据已切换，已隔离旧会话并为你开启新会话")
                    } else {
                        // 追问复开前必须先停掉活跃/托管中的 CUA 编排任务与待确认卡，再原子重开 LLM 会话。
                        val reopened = com.xiaod.agent.core.cua.FollowUpCuaIsolation.reopenAfterStoppingCua(
                            stopSimulated = { executor.stop() },
                            stopDeepSeek = { deepSeek.stop() },
                            stopActiveCua = { stopActiveCuaLocked() },
                            reopen = { repository.reopenAndAppendFollowUp(current.id, cleanPrompt, llm) },
                        )
                        if (reopened) {
                            onTaskBound?.invoke(current.id)
                            deepSeek.start(current.id)
                            ensureTaskService()
                            return@withLock
                        }
                        repository.logSystem("任务状态已变化，未能续接追问，将开启新会话")
                    }
                }
                val createdId = startDemoTaskInternal(cleanPrompt, isTestTask = false)
                if (createdId != null) {
                    onTaskBound?.invoke(createdId)
                }
            }
        }
    }

    private suspend fun startCuaTaskLocked(
        orchestrator: com.xiaod.agent.core.cua.CuaTurnOrchestrator,
        cleanPrompt: String,
        intent: com.xiaod.agent.core.cua.CuaUserIntent,
    ): String? {
        // F6-6：防御性早退——非 CUA 意图不得触发停止活跃 CUA 任务等副作用。
        if (intent is com.xiaod.agent.core.cua.CuaUserIntent.NotCua) return null
        executor.stop()
        deepSeek.stop()
        // P1：新 CUA 任务开始前先停掉旧的编排受管 Job 与待确认登记，避免旧 CUA 任务留下孤儿/并行跑。
        stopActiveCuaLocked()
        val (title, stepTitle, stepDetail) = when (intent) {
            is com.xiaod.agent.core.cua.CuaUserIntent.DirectOpenApp -> Triple(
                "${com.xiaod.agent.core.cua.CuaTaskMarker.TITLE_DIRECT_OPEN_PREFIX}${intent.target?.displayName ?: cleanPrompt}",
                com.xiaod.agent.core.cua.CuaTaskMarker.STEP_DIRECT_OPEN,
                "校验已安装并拉起目标应用，核对进入前台。",
            )

            is com.xiaod.agent.core.cua.CuaUserIntent.EastmoneyReadOnly -> Triple(
                com.xiaod.agent.core.cua.CuaTaskMarker.TITLE_EASTMONEY,
                com.xiaod.agent.core.cua.CuaTaskMarker.STEP_EASTMONEY_READ,
                "按脱敏无障碍树原样读出口径与数值，遇敏感/未登录/截断立即交还。",
            )

            is com.xiaod.agent.core.cua.CuaUserIntent.PhoneCuaTask -> Triple(
                "${com.xiaod.agent.core.cua.CuaTaskMarker.TITLE_PHONE_PREFIX}${intent.goal.take(18)}",
                com.xiaod.agent.core.cua.CuaTaskMarker.STEP_PHONE_TURN,
                "仅外发脱敏文本树；R1 外部写入/跨 App 需手动确认，R2 敏感界面立即交还。",
            )

            is com.xiaod.agent.core.cua.CuaUserIntent.OpenAppThenAct -> Triple(
                "${com.xiaod.agent.core.cua.CuaTaskMarker.TITLE_PHONE_PREFIX}${intent.target.displayName.take(12)}后续操作",
                com.xiaod.agent.core.cua.CuaTaskMarker.STEP_PHONE_TURN,
                "先 L0 拉起用户明确点名的应用并核对前台，随后进入脱敏 RIL 多步观察/执行循环。",
            )

            com.xiaod.agent.core.cua.CuaUserIntent.NotCua -> return null
        }
        val task = repository.createTask(
            prompt = cleanPrompt,
            title = title,
            plannedSteps = listOf(PlannedStep(title = stepTitle, detail = stepDetail)),
            isTestTask = false,
        )
        when (intent) {
            is com.xiaod.agent.core.cua.CuaUserIntent.DirectOpenApp ->
                orchestrator.startDirectAppOpen(task.id, intent.query)

            is com.xiaod.agent.core.cua.CuaUserIntent.EastmoneyReadOnly ->
                orchestrator.startEastmoneyReadOnly(task.id, intent.explicitLaunchAllowed)

            is com.xiaod.agent.core.cua.CuaUserIntent.PhoneCuaTask ->
                orchestrator.startTurnLoop(task.id, intent.goal)

            is com.xiaod.agent.core.cua.CuaUserIntent.OpenAppThenAct ->
                orchestrator.startTurnLoop(
                    taskId = task.id,
                    goal = intent.goal,
                    initialLaunchQuery = intent.appQuery,
                )

            com.xiaod.agent.core.cua.CuaUserIntent.NotCua -> Unit
        }
        ensureTaskService()
        return task.id
    }

    fun startDemoTask(prompt: String = "", isTestTask: Boolean = false) {
        scope.launch {
            if (!awaitRepositoryReady()) return@launch
            engineMutex.withLock {
                startDemoTaskInternal(prompt, isTestTask = isTestTask)
            }
        }
    }

    /** 实验室专用：创建隔离开来的模拟测试任务（支持单动作与双连续动作验证）。 */
    fun startTestScenario(twoActions: Boolean = false) {
        scope.launch {
            if (!awaitRepositoryReady()) return@launch
            engineMutex.withLock {
                executor.stop()
                deepSeek.stop()
                // P1：实验室任务开始前停掉活跃 CUA 编排任务，避免后台手机操控继续并行跑。
                stopActiveCuaLocked()
                val prompt = if (twoActions) {
                    "【测试任务】先给甲发送 A，再给乙发送 B"
                } else {
                    "【测试任务】帮我给妈妈发微信，说吃过了"
                }
                val title = if (twoActions) "测试：连续双动作（甲 / 乙）" else "测试：模拟回复妈妈"
                val steps = if (twoActions) {
                    listOf(
                        PlannedStep(
                            title = "动作一：给甲发送 A",
                            detail = "目标：甲\n正文：A\n原因：测试第一条独立确认与台账。",
                            externalAction = true,
                            actionSummary = "外部动作：向「甲」发送「A」",
                            actionDetail = "目标：甲\n正文：A\n原因：同一任务第 1 个独立确认动作，只可执行一次。",
                            actionType = ConfirmationActionType.SEND_MESSAGE,
                        ),
                        PlannedStep(
                            title = "动作二：给乙发送 B",
                            detail = "目标：乙\n正文：B\n原因：测试第二个提案必须独立确认且不可复用前一次成功结果。",
                            externalAction = true,
                            actionSummary = "外部动作：向「乙」发送「B」",
                            actionDetail = "目标：乙\n正文：B\n原因：同一任务第 2 个独立确认动作，不能复用动作一的确认或台账。",
                            actionType = ConfirmationActionType.SEND_MESSAGE,
                        ),
                        PlannedStep(
                            title = "整理测试总结",
                            detail = "核对两笔外部动作均已完成。",
                        ),
                    )
                } else {
                    listOf(
                        PlannedStep(
                            title = "准备回复内容",
                            detail = "确认收件人与发送正文，准备提交确认。",
                        ),
                        PlannedStep(
                            title = "发送模拟微信回复",
                            detail = "目标：妈妈\n正文：吃过了",
                            externalAction = true,
                            actionSummary = "外部动作：向「妈妈」发送「吃过了」",
                            actionDetail = "目标：妈妈\n正文：吃过了\n原因：模拟测试任务外发确认，确认后仅执行一次。",
                            actionType = ConfirmationActionType.SEND_MESSAGE,
                        ),
                        PlannedStep(
                            title = "总结执行结果",
                            detail = "记录完成状态与防重台账。",
                        ),
                    )
                }
                val task = repository.createTask(
                    prompt = prompt,
                    title = title,
                    plannedSteps = steps,
                    isTestTask = true,
                )
                executor.start(task.id)
                ensureTaskService()
            }
        }
    }

    private suspend fun startDemoTaskInternal(prompt: String, isTestTask: Boolean): String? {
        executor.stop()
        deepSeek.stop()
        // P1：普通对话/演示任务开始前停掉活跃 CUA 编排任务，避免后台手机操控继续并行跑。
        stopActiveCuaLocked()
        val cleanPrompt = prompt.trim().ifBlank { "整理今天的会议纪要与待办" }
        val title = titleFor(cleanPrompt)
        val config = prefs.deepSeekConfig()

        if (config.enabled && !isTestTask) {
            val task = repository.createTask(
                prompt = cleanPrompt,
                title = title,
                plannedSteps = buildDeepSeekPlan(),
                isTestTask = false,
            )
            val initialized = runCatching {
                llm.createSession(
                    taskId = task.id,
                    model = config.normalizedModel,
                    baseUrl = config.normalizedBaseUrl,
                    credentialFingerprint = config.credentialFingerprint,
                    initialPrompt = cleanPrompt,
                )
            }.onFailure {
                repository.failTask(
                    task.id,
                    "DeepSeek 会话初始化失败：${redactSecrets(it.message.orEmpty())}",
                )
            }.isSuccess
            if (!initialized) return task.id
            repository.logSystem(
                "DeepSeek 模式已启用（model=${config.normalizedModel}），" +
                    "动态任务信息只放在消息尾部，静态 System/Tool 前缀保持固定。",
            )
            deepSeek.start(task.id)
            ensureTaskService()
            return task.id
        } else {
            val task = repository.createTask(
                prompt = cleanPrompt,
                title = title,
                plannedSteps = buildPlan(cleanPrompt),
                isTestTask = isTestTask,
            )
            executor.start(task.id)
            if (!isTestTask && !config.hasKey && !config.offlineMode) {
                repository.appendChat(
                    task.id,
                    com.xiaod.agent.core.model.ChatRole.ASSISTANT,
                    "未配置 DeepSeek API Key，本次自动回落为离线模拟执行；配置后可重新发起真实模型任务。",
                )
            } else if (!isTestTask && config.offlineMode) {
                repository.appendChat(
                    task.id,
                    com.xiaod.agent.core.model.ChatRole.ASSISTANT,
                    "当前为离线模拟模式，不访问 DeepSeek；关闭离线开关并保存 Key 后可切换真实模型。",
                )
            } else if (!isTestTask && config.hasKey && (!config.urlValid || !config.bindingValid)) {
                repository.appendChat(
                    task.id,
                    com.xiaod.agent.core.model.ChatRole.ASSISTANT,
                    "当前 DeepSeek 配置无效（Base URL 不合法或 API Key 绑定失效），已回落离线模拟执行；" +
                        "请到设置中重新填写并保存有效的地址与 Key。",
                )
            }
            ensureTaskService()
            return task.id
        }
    }

    /** 调试用：仅操作测试任务（isTestTask=true）。 */
    fun advanceOneStep() {
        scope.launch {
            if (!awaitRepositoryReady()) return@launch
            val task = repository.currentTaskRecord() ?: return@launch
            if (!task.isTestTask) {
                repository.logSystem("联调推进仅允许作用于测试任务，已拦截")
                return@launch
            }
            if (task.phase.isTerminal) return@launch
            val session = llm.session(task.id)
            if (session?.mode == LlmMode.DEEPSEEK) {
                repository.logSystem("DeepSeek 模式由模型自动推进；如已在等待确认，请先处理确认卡。")
                deepSeek.start(task.id)
                return@launch
            }
            executor.stop()
            val next = repository.nextPendingStep(task.id)
            if (next == null) {
                repository.completeTask(task.id, "全部步骤已完成。")
                return@launch
            }
            if (next.externalAction) {
                requestConfirmationFor(task, next)
                return@launch
            }
            repository.markStepRunning(task.id, next.id)
            delay(220)
            repository.completeStep(
                taskId = task.id,
                stepId = next.id,
                headline = "正在执行：${next.title}",
                detail = "调试推进：步骤 ${next.index + 1}/${task.stepCount} 已完成。",
            )
            executor.start(task.id)
            ensureTaskService()
        }
    }

    /** 调试用：仅操作测试任务（isTestTask=true）。 */
    fun requestDemoConfirmation() {
        scope.launch {
            if (!awaitRepositoryReady()) return@launch
            val task = repository.currentTaskRecord() ?: return@launch
            if (!task.isTestTask) {
                repository.logSystem("联调待确认仅允许作用于测试任务，已拦截")
                return@launch
            }
            if (task.phase.isTerminal) return@launch
            if (llm.session(task.id)?.mode == LlmMode.DEEPSEEK) {
                repository.logSystem("DeepSeek 模式会在模型调用 execute_external_action 时自动请求确认。")
                return@launch
            }
            executor.stop()
            val external = repository.steps.value.firstOrNull {
                it.externalAction && it.status != com.xiaod.agent.core.model.StepStatus.DONE &&
                    it.status != com.xiaod.agent.core.model.StepStatus.SKIPPED
            }
            if (external == null) {
                repository.logSystem("当前测试任务没有外部动作步骤")
                executor.start(task.id)
                return@launch
            }
            requestConfirmationFor(task, external)
        }
    }

    fun simulateWakeWord() {
        scope.launch {
            if (!awaitRepositoryReady()) return@launch
            if (repository.current().listening) {
                repository.setListening(false)
                listeningJob?.cancel()
                return@launch
            }
            repository.setListening(true)
            listeningJob?.cancel()
            listeningJob = scope.launch {
                delay(4_000)
                repository.setListening(false)
            }
        }
    }

    fun completeDemo() {
        scope.launch {
            if (!awaitRepositoryReady()) return@launch
            val task = repository.currentTaskRecord() ?: return@launch
            if (!task.isTestTask) {
                repository.logSystem("手工强制完成仅允许作用于测试任务，已拦截")
                return@launch
            }
            if (task.phase.isTerminal) return@launch
            executor.stop()
            deepSeek.stop()
            repository.completeTask(task.id, "任务已在联调控制台标记完成。")
        }
    }

    fun failDemo() {
        scope.launch {
            if (!awaitRepositoryReady()) return@launch
            val task = repository.currentTaskRecord() ?: return@launch
            if (!task.isTestTask) {
                repository.logSystem("手工模拟失败仅允许作用于测试任务，已拦截")
                return@launch
            }
            if (task.phase.isTerminal) return@launch
            executor.stop()
            deepSeek.stop()
            repository.failTask(task.id, "模拟执行异常：目标页面 8 秒内没有响应，已停止并保留现场。")
        }
    }

    /** 正常对话/任务卡/输入栏共用的取消入口：取消真正的活跃执行任务，而非 UI 正在浏览的历史任务。 */
    fun cancelActiveTask(source: ActionSource = ActionSource.DIALOG_RECOVERY) {
        scope.launch {
            if (!awaitRepositoryReady()) return@launch
            engineMutex.withLock {
                val task = repository.latestActiveTask() ?: return@withLock
                executor.stop()
                deepSeek.stop()
                cuaOrchestrator?.stopTask(task.id)
                llm.clearPendingTools(task.id)
                repository.cancelTask(task.id, "用户取消执行", source.label)
            }
        }
    }

    fun cancelDemo() {
        cancelActiveTask(ActionSource.DIALOG_RECOVERY)
    }

    fun resetDemo() {
        scope.launch {
            if (!awaitRepositoryReady()) return@launch
            engineMutex.withLock {
                val active = repository.latestActiveTask()
                if (active != null) {
                    suppressedTerminalTaskId = active.id
                    executor.stop()
                    deepSeek.stop()
                    cuaOrchestrator?.stopTask(active.id)
                    llm.clearPendingTools(active.id)
                    repository.cancelTask(active.id, "开启新对话前自动取消未完成任务", "应用内")
                }
                terminalDemoteJob?.cancel()
                terminalDemoteJob = null
                notifications.cancelTaskNotification()
                notifications.cancelTaskAlert()
                repository.resetView()
                if (repository.latestActiveTask() == null) {
                    AgentTaskService.stop(context)
                }
            }
        }
    }

    /** 新建对话视图：若当前任务已结束直接切回空白首页；进行中先取消后再新建。 */
    fun startNewConversation() = resetDemo()

    suspend fun selectHistoryTaskAwait(taskId: String): Boolean {
        if (!awaitRepositoryReady()) return false
        return repository.selectTask(taskId)
    }

    fun selectHistoryTask(taskId: String) {
        scope.launch { selectHistoryTaskAwait(taskId) }
    }

    /** 显式触发上下文压缩；若当前 DeepSeek 任务已结束，则带着压缩摘要续开一轮以实测 POST_COMPACTION。 */
    fun compactContext() {
        scope.launch {
            if (!awaitRepositoryReady()) return@launch
            val task = repository.currentTaskRecord() ?: run {
                repository.logSystem("当前没有可压缩上下文的任务")
                return@launch
            }
            val session = llm.session(task.id)
            if (session?.mode != LlmMode.DEEPSEEK) {
                repository.logSystem("当前任务不是 DeepSeek 模式，压缩上下文仅对真实模型会话生效")
                return@launch
            }
            if (task.phase.isActive) {
                deepSeek.compactNow(task.id)
                return@launch
            }
            if (task.phase != TaskPhase.COMPLETED) {
                repository.logSystem("仅已完成（COMPLETED）任务支持压缩续跑，当前状态：${task.phase.label}")
                return@launch
            }
            if (session.hasPendingToolCalls) {
                repository.logSystem("当前会话仍有待处理工具调用，请先结清或取消后再压缩续跑")
                return@launch
            }
            val config = prefs.deepSeekConfig()
            if (!config.enabled) {
                repository.logSystem("DeepSeek 配置不可用，无法发起压缩后续轮请求")
                return@launch
            }
            val providerMismatch = session.baseUrl.trim().trimEnd('/') != config.normalizedBaseUrl ||
                session.credentialFingerprint.isBlank() ||
                session.credentialFingerprint != config.credentialFingerprint
            if (providerMismatch) {
                repository.logSystem("服务商或 API Key 已变更，请新建会话而不是压缩续跑")
                return@launch
            }
            val active = llm.activeMessages(task.id)
            if (active.size <= 3) {
                repository.logSystem("当前已结束任务对话过短（${active.size} 条），先走完一轮工具任务再压缩")
                return@launch
            }
            val retained = com.xiaod.agent.core.llm.ContextCompactor.buildCompactionSeed(active, keepRecent = 2)
            val retainedSeqs = retained.map { it.seq }.toSet()
            val old = active.filter { it.seq !in retainedSeqs }
            if (old.isEmpty()) {
                repository.logSystem("当前消息均为活跃工具对，暂不拆分压缩")
                return@launch
            }
            val summary = deepSeek.summarizeWithOptionalModel(task.id, session, old)
            val mergedSummary = if (session.contextSummary.isNullOrBlank()) {
                summary
            } else {
                "【此前压缩摘要】\n${session.contextSummary}\n\n【本轮新增压缩】\n$summary"
            }
            val followPrompt = "请基于以上压缩摘要，简短确认当前已完成事项与下一步建议。"
            engineMutex.withLock {
                executor.stop()
                deepSeek.stop()
                val followTask = repository.createTask(
                    prompt = followPrompt,
                    title = "压缩后上下文续跑",
                    plannedSteps = buildDeepSeekPlan(),
                )
                val initialized = try {
                    llm.createSession(
                        taskId = followTask.id,
                        model = config.normalizedModel,
                        baseUrl = config.normalizedBaseUrl,
                        credentialFingerprint = config.credentialFingerprint,
                        initialPrompt = followPrompt,
                        contextSummary = mergedSummary,
                        postCompactionPending = true,
                        retainedTail = retained,
                    )
                    true
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    repository.failTask(
                        followTask.id,
                        "压缩续跑会话初始化失败：${redactSecrets(e.message.orEmpty())}",
                    )
                    repository.logSystem("压缩续跑会话初始化失败，已终止续跑任务")
                    false
                }
                if (!initialized) return@withLock
                repository.logSystem("已从已完成任务折叠 ${old.size} 条消息，发起 POST_COMPACTION 压缩后首轮实测")
                deepSeek.start(followTask.id)
                ensureTaskService()
            }
        }
    }

    /**
     * 仅联调：在外部动作执行中途杀掉进程，严格限定只能操作测试任务（isTestTask=true）。
     */
    fun simulateExternalInterruption() {
        scope.launch {
            if (!awaitRepositoryReady()) return@launch
            val task = repository.currentTaskRecord() ?: return@launch
            if (!task.isTestTask) {
                repository.logSystem("「模拟中断」仅允许作用于实验室测试任务，已拦截")
                return@launch
            }
            val confirmation = task.activeConfirmationId
                ?.let { repository.getConfirmation(it) }
                ?: return@launch
            if (!confirmation.isPending) {
                repository.logSystem("当前测试任务没有待确认动作，无法模拟外发中断")
                return@launch
            }
            executor.stop()
            deepSeek.stop()
            val result = repository.resolveConfirmation(
                task.id,
                confirmation.id,
                TaskAction.CONFIRM,
                expectedFingerprint = confirmation.actionFingerprint,
                source = ActionSource.IN_APP,
            )
            if (!result.applied) return@launch
            val confirmed = result.confirmation ?: return@launch
            if (llm.session(task.id)?.mode == LlmMode.DEEPSEEK) {
                deepSeek.launchConfirmedTool(task.id, confirmed)
            } else {
                executor.launchConfirmedAction(task.id, confirmed)
            }
            // 等台账 STARTED 落库后再杀进程，确保恢复时能命中“结果未知”。
            delay(1_200)
            Process.killProcess(Process.myPid())
        }
    }

    /** 当用户在设置切换 Base URL 或清空凭据时，隔离不匹配的活跃会话，防止误发旧凭据/上下文。 */
    fun onProviderConfigChanged() {
        scope.launch {
            if (!awaitRepositoryReady()) return@launch
            engineMutex.withLock {
                val task = repository.latestActiveTask() ?: return@withLock
                // P1：CUA 任务没有 llm_session，但 DeepSeekCuaRilClient 每轮实时读取同一份配置；
                // 配置变更/清 Key 时必须同样隔离，停掉活跃编排任务，避免旧凭据继续被发往新服务。
                if (isCuaTask(task)) {
                    cuaOrchestrator?.stopTask(task.id)
                    repository.failTask(
                        task.id,
                        "模型配置已保存；为保护当前操控安全，已停止进行中的手机操控任务（原凭据不会继续发往新地址）。",
                    )
                    return@withLock
                }
                val session = llm.session(task.id) ?: return@withLock
                if (session.mode != LlmMode.DEEPSEEK) return@withLock
                val config = prefs.deepSeekConfig()
                val mismatch = session.baseUrl.trim().trimEnd('/') != config.normalizedBaseUrl ||
                    session.credentialFingerprint.isBlank() ||
                    session.credentialFingerprint != config.credentialFingerprint
                if (mismatch) {
                    executor.stop()
                    deepSeek.stop()
                    llm.clearPendingTools(task.id)
                    repository.failTask(
                        task.id,
                        "模型服务地址或 API 凭据已变更，为保护旧会话与原凭据不被发往新服务，已隔离并停止该任务。",
                    )
                }
            }
        }
    }

    /** 针对中断前未知状态（STARTED/UNKNOWN）动作的显式人工处置入口；[onResult] 回传是否实际生效供 UI 复位防连点锁。 */
    fun resolveUncertainRecovery(
        taskId: String?,
        confirmationId: String?,
        verifiedSucceeded: Boolean,
        source: ActionSource = ActionSource.DIALOG_RECOVERY,
        onResult: ((Boolean) -> Unit)? = null,
    ) {
        scope.launch {
            if (!awaitRepositoryReady()) {
                onResult?.invoke(false)
                return@launch
            }
            var appliedResult = false
            var callbackDelivered = false
            fun deliverResult(applied: Boolean) {
                if (callbackDelivered) return
                callbackDelivered = true
                onResult?.invoke(applied)
            }
            try {
                engineMutex.withLock {
                    try {
                        // R2 P2-1：仓库层在会拒绝的分支已写具体原因系统事件与中文气泡并 refresh；此处不再叠加第二条泛化失败气泡，
                        // 失败反馈统一由外层唯一一次 onResult(false) 触发 UI Toast。
                        // 必须在写卡片和台账之前读取移交记录。读失败时保留待核对状态，仍可手动中止。
                        val route = if (verifiedSucceeded && source.allowsConfirmation &&
                            taskId != null && confirmationId != null
                        ) {
                            prepareRecoveryRoute(taskId, confirmationId)
                        } else {
                            null
                        }
                        appliedResult = repository.resolveUncertainAction(
                            taskId = taskId,
                            confirmationId = confirmationId,
                            verifiedSucceeded = verifiedSucceeded,
                            source = source,
                        )
                        if (appliedResult && route != null && taskId != null) {
                            val task = repository.getTask(taskId)
                            if (task != null && !task.phase.isTerminal) {
                                when (route) {
                                    UncertainRecoveryRouting.Route.CUA_HONEST_CLOSE -> {
                                        cuaOrchestrator?.stopTask(taskId)
                                        repository.cancelTask(
                                            taskId,
                                            "已按你的核实记为完成；原手机操控执行上下文已随重启丢失，已为你结束旧任务，请重新发起剩余操作。",
                                            source.label,
                                        )
                                    }

                                    UncertainRecoveryRouting.Route.DEEPSEEK_CONFIRMED_TOOL -> {
                                        // 必须使用落库后的 CONFIRMED 卡，不能把预读的 PENDING 卡传给执行器。
                                        val confirmation = confirmationId?.let { repository.getConfirmation(it) }
                                        if (confirmation != null) {
                                            deepSeek.launchConfirmedTool(taskId, confirmation)
                                        } else {
                                            deepSeek.start(taskId)
                                        }
                                        ensureTaskService()
                                    }

                                    UncertainRecoveryRouting.Route.DEEPSEEK_START -> {
                                        deepSeek.start(taskId)
                                        ensureTaskService()
                                    }

                                    UncertainRecoveryRouting.Route.SIMULATED_START -> {
                                        executor.start(taskId)
                                        ensureTaskService()
                                    }
                                }
                            }
                        }
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        // R3 P2-3：仓库/路由任一非取消异常都必须收口并保证 onResult(false) 恰好回调一次，
                        // 否则 UI submitting 永久为 true、核对卡按钮假死。
                        appliedResult = false
                        android.util.Log.e("XiaoDAgent", "resolveUncertainRecovery failed", e)
                        try {
                            repository.logSystem("核对处置异常，本次未生效：${e.javaClass.simpleName}")
                        } catch (ce: kotlinx.coroutines.CancellationException) {
                            throw ce
                        } catch (_: Exception) {
                            // 仓库不可用时不再二次抛出，仍按失败收口回调 UI。
                        }
                    }
                }
                deliverResult(appliedResult)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                // Room 等依赖可独立取消。仅当本次提交协程仍存活时通知 UI 收口，不重跑核对。
                if (isActive) deliverResult(appliedResult)
                throw ce
            } catch (t: Throwable) {
                deliverResult(false)
                throw t
            }
        }
    }

    /** 只读预判。移交查询异常应传给外层，绝不能按没有移交记录放行普通执行器。 */
    private suspend fun prepareRecoveryRoute(taskId: String, confirmationId: String): UncertainRecoveryRouting.Route? {
        val task = repository.getTask(taskId) ?: return null
        if (task.phase != TaskPhase.WAITING_CONFIRMATION && task.phase != TaskPhase.INTERRUPTED_VERIFYING) return null
        if (task.activeConfirmationId != confirmationId) return null
        val card = repository.getConfirmation(confirmationId) ?: return null
        if (card.taskId != taskId || !card.isPending) return null
        val cuaStep = CuaConfirmationRegistry.isCuaStepId(card.stepId)
        val cuaTask = !cuaStep && isCuaTask(task)
        val handover = !cuaStep && !cuaTask &&
            CuaTaskRecoveryPolicy.hasDispatchedPhoneControlSinceLastUser(llm.activeMessages(taskId))
        return UncertainRecoveryRouting.decide(
            isCuaMarkerTask = cuaTask,
            cardStepIdIsCua = cuaStep,
            hasHandoverRecord = handover,
            deepSeekSession = !cuaStep && !cuaTask && !handover && llm.session(taskId)?.mode == LlmMode.DEEPSEEK,
            hasConfirmation = true,
        )
    }

    /**
     * 应用内 / 通知栏 / 原生超级岛共用的幂等状态解决入口。
     *
     * Step 3.2（B2/B3/F2）：CUA 确认卡在 `resolveConfirmation` 之前先校验凭证是否仍有效——
     * 硬停/重启丢登记表后的残留卡直接取消任务，绝不把 DB 置为 RUNNING 后落入普通执行分支；
     * `runConfirmedContinuation` 是纯协程注册函数（不挂起、不跨手势持锁），与 `startTurnLoop` 同理
     * 直接在 `engineMutex.withLock` 内同步注册，消除「先放锁后注册」被 `ensureExecution` 误杀的窗口。
     */
    fun resolveTaskAction(
        action: TaskAction,
        taskId: String?,
        confirmationId: String?,
        source: ActionSource,
        expectedFingerprint: String? = null,
        onResult: ((Boolean) -> Unit)? = null,
    ): Job {
        return scope.launch {
            if (!awaitRepositoryReady()) {
                onResult?.invoke(false)
                return@launch
            }
            if (action == TaskAction.CONFIRM && !source.allowsConfirmation) {
                try {
                    repository.logSystem("安全拦截：确认动作仅支持手动点击，已拒绝来自${source.label}的自动确认")
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    if (isActive) onResult?.invoke(false)
                    throw ce
                } catch (_: Exception) {
                    android.util.Log.w("XiaoDAgent", "Failed to record rejected non-manual confirmation")
                }
                onResult?.invoke(false)
                return@launch
            }
            var appliedResult = false
            var callbackDelivered = false
            fun deliverResult(applied: Boolean) {
                if (callbackDelivered) return
                callbackDelivered = true
                onResult?.invoke(applied)
            }
            try {
                engineMutex.withLock {
                    try {
                        val task = taskId?.let { repository.getTask(it) } ?: run {
                            repository.logSystem("忽略过期操作：任务 $taskId 不存在")
                            return@withLock
                        }
                        if (task.phase.isTerminal) {
                            repository.logSystem("忽略过期操作：任务已结束（${task.phase.label}）")
                            return@withLock
                        }
                        val session = llm.session(task.id)

                        // 任务级 CANCEL（含忙碌态通知传空 confirmationId）：不因 activeConfirmationId 非空而撞确认卡取消；
                        // 显式 REJECT（拒绝单张卡）保持原语义。
                        if (action == TaskAction.CANCEL && confirmationId.isNullOrBlank()) {
                            executor.stop()
                            deepSeek.stop()
                            cuaOrchestrator?.stopTask(task.id)
                            llm.clearPendingTools(task.id)
                            repository.cancelTask(task.id, "用户取消执行", source.label)
                            appliedResult = true
                            return@withLock
                        }

                        // B2 + 并发 P0-1：仅对「仍处于待确认状态、属于当前任务」的卡做 CUA 预检；
                        // 必须在 CuaConfirmationRegistry 原子取凭证与 Room 挂起 resolveConfirmation **之前**捕获硬停代次基线，
                        // 防止 DB 写入期间触发 SCREEN_OFF/急停 后仍按新代次复活真实手势。
                        // R3 P3-01：路由预判只读 `get`（不提前 `take`），等 `resolveConfirmation` 真正 applied 后才原子取出凭证；
                        // 否则指纹不符/台账已存在/相位不符等窄条件拒绝时 DB 卡仍 PENDING 而内存凭证已丢，下次点击会误走孤立卡取消整个任务。
                        if (action == TaskAction.CONFIRM && !confirmationId.isNullOrBlank()) {
                            val confirmation = repository.getConfirmation(confirmationId)
                            if (confirmation != null && confirmation.isPending && confirmation.taskId == task.id) {
                                val cuaGenBeforeResolve = cuaOrchestrator?.snapshotHardStopGeneration()
                                val cuaPending = com.xiaod.agent.core.cua.CuaConfirmationRegistry.get(confirmationId)
                                val route = com.xiaod.agent.core.cua.decideConfirmRoute(
                                    taskId = task.id,
                                    confirmationId = confirmationId,
                                    stepId = confirmation.stepId,
                                    pending = cuaPending,
                                    pipelineAvailable = cuaExecutor != null && cuaOrchestrator != null,
                                )
                                when (route) {
                                    is com.xiaod.agent.core.cua.CuaConfirmRoute.CancelOrphanCua -> {
                                        com.xiaod.agent.core.cua.CuaConfirmationRegistry.discard(confirmationId)
                                        cuaOrchestrator?.stopTask(task.id)
                                        repository.logSystem("CUA 确认凭证已失效（${route.reason}），已取消任务且不进入普通执行分支")
                                        repository.cancelTask(
                                            task.id,
                                            "手机操控确认凭证已失效（可能已息屏/急停或重启），请重新发起任务",
                                            source.label,
                                        )
                                        appliedResult = true
                                        return@withLock
                                    }

                                    is com.xiaod.agent.core.cua.CuaConfirmRoute.RunRealCua -> {
                                        val result = repository.resolveConfirmation(
                                            taskId = taskId,
                                            confirmationId = confirmationId,
                                            action = action,
                                            expectedFingerprint = expectedFingerprint,
                                            source = source,
                                        )
                                        if (!result.applied) {
                                            // R3 P3-01：DB 未生效（卡仍 PENDING）时保留内存凭证不销毁，用户可重试或显式拒绝/取消。
                                            repository.logSystem("来自${source.label}的${action.label}未生效：${result.decision}")
                                            return@withLock
                                        }
                                        // DB 已确认成功：engineMutex 内同步原子取出凭证（与路由预判之间无并发抢占）。
                                        val taken = com.xiaod.agent.core.cua.CuaConfirmationRegistry.take(confirmationId)
                                        if (taken == null || taken.taskId != task.id) {
                                            // 兜底：落库瞬间凭证被并发硬停清理时 fail-closed 取消，绝不回退普通执行分支。
                                            com.xiaod.agent.core.cua.CuaConfirmationRegistry.discard(confirmationId)
                                            cuaOrchestrator?.stopTask(task.id)
                                            repository.logSystem("CUA 确认凭证在落库后已失效（cua_confirmation_credential_lost），已取消任务且不进入普通执行分支")
                                            repository.cancelTask(
                                                task.id,
                                                "手机操控确认凭证已失效（可能已息屏/急停或重启），请重新发起任务",
                                                source.label,
                                            )
                                            appliedResult = true
                                            return@withLock
                                        }
                                        executor.stop()
                                        deepSeek.stop()
                                        // F2：续跑注册必须在 engineMutex 内同步完成——若放到锁外，ensureExecution 会看到
                                        // 「DB 已 RUNNING + 凭证已 take + isTaskActive=false」而误判 CANCEL_STALE_CUA 取消任务，
                                        // 随后续跑协程仍在已取消任务上执行手势。runConfirmedContinuation 非 suspend，不跨手势持锁。
                                        val orch = cuaOrchestrator
                                        if (orch != null) {
                                            orch.runConfirmedContinuation(
                                                taskId = task.id,
                                                confirmationId = confirmationId,
                                                pending = taken,
                                                source = source,
                                                expectedGen = cuaGenBeforeResolve,
                                            )
                                            ensureTaskService()
                                        } else {
                                            repository.cancelTask(task.id, "手机操控组件未就绪，已取消本次确认执行。", source.label)
                                        }
                                        appliedResult = true
                                        return@withLock
                                    }

                                    com.xiaod.agent.core.cua.CuaConfirmRoute.PassToNormalEngine -> Unit
                                }
                            }
                        }

                        val result = repository.resolveConfirmation(
                            taskId = taskId,
                            confirmationId = confirmationId,
                            action = action,
                            expectedFingerprint = expectedFingerprint,
                            source = source,
                        )
                        if (!result.applied) {
                            repository.logSystem("来自${source.label}的${action.label}未生效：${result.decision}")
                            return@withLock
                        }
                        appliedResult = true
                        val confirmation = result.confirmation
                        when (action) {
                            TaskAction.CONFIRM -> {
                                executor.stop()
                                deepSeek.stop()
                                if (confirmation == null) return@withLock
                                if (session?.mode == LlmMode.DEEPSEEK) {
                                    deepSeek.launchConfirmedTool(task.id, confirmation)
                                } else {
                                    executor.launchConfirmedAction(task.id, confirmation)
                                }
                                ensureTaskService()
                            }

                            TaskAction.REJECT, TaskAction.CANCEL -> {
                                executor.stop()
                                deepSeek.stop()
                                llm.clearPendingTools(task.id)
                                com.xiaod.agent.core.cua.CuaConfirmationRegistry.discard(confirmationId)
                                cuaOrchestrator?.stopTask(task.id)
                            }
                        }
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        appliedResult = false
                        android.util.Log.e("XiaoDAgent", "resolveTaskAction failed", e)
                        try {
                            repository.logSystem("确认操作处理异常，未生效：${e.javaClass.simpleName}")
                        } catch (ce: kotlinx.coroutines.CancellationException) {
                            throw ce
                        } catch (_: Exception) {
                            // 仓库不可用时仍按失败收口回调 UI 复位按钮。
                        }
                    }
                }
                deliverResult(appliedResult)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                // 依赖取消也要复位尚待处理的确认卡，已知生效的操作不得回报为失败。
                if (isActive) deliverResult(appliedResult)
                throw ce
            } catch (t: Throwable) {
                deliverResult(false)
                throw t
            }
        }
    }

    private suspend fun awaitRepositoryReady(): Boolean = try {
        repository.awaitReady()
        true
    } catch (ce: kotlinx.coroutines.CancellationException) {
        throw ce
    } catch (e: Exception) {
        android.util.Log.e("XiaoDAgent", "repository init failed", e)
        false
    }

    fun logSystem(message: String) {
        scope.launch {
            if (!awaitRepositoryReady()) return@launch
            repository.logSystem(message)
        }
    }

    /** AgentTaskService 创建/重建时调用：按活跃执行任务与任务模式恢复对应执行器。 */
    fun ensureExecution() {
        scope.launch {
            if (!awaitRepositoryReady()) return@launch
            engineMutex.withLock {
                val taskId = repository.latestActiveTask()?.id ?: return@withLock
                resumeExecutorForLocked(taskId)
            }
        }
    }

    /** Activity 回到前台时补启动 FGS，解决后台启动 FGS 被系统拒绝的问题。 */
    fun ensureBackgroundService() {
        scope.launch {
            if (!awaitRepositoryReady()) return@launch
            if (repository.latestActiveTask() != null) {
                ensureTaskService()
            }
        }
    }

    fun testDeepSeekConnection(onResult: (DeepSeekTestResult) -> Unit) {
        scope.launch {
            val config = prefs.deepSeekConfig()
            val problem = when {
                !config.urlValid -> "Base URL 不合法：必须是 https 地址，且不能包含账号、查询参数或片段"
                !config.hasKey -> "尚未保存 DeepSeek API Key"
                !config.bindingValid -> "已保存的 API Key 与当前 Base URL 绑定失效，请重新填写并保存 API Key"
                else -> null
            }
            if (problem != null) {
                onResult(
                    DeepSeekTestResult(
                        success = false,
                        latencyMs = 0,
                        model = config.normalizedModel,
                        message = problem,
                    ),
                )
                return@launch
            }
            val result = deepSeekClientTest(config)
            llm.recordUsage(
                taskId = null,
                model = config.normalizedModel,
                roundIndex = 0,
                stage = UsageStage.CONNECTIVITY_TEST,
                usage = result.usage ?: DeepSeekUsage(),
                latencyMs = result.latencyMs,
                finishReason = null,
                note = if (result.success) "连通性测试通过" else redactSecrets(result.message),
            )
            onResult(result)
        }
    }

    /**
     * 视觉 / 快脑模型连通性测试：仅使用已保存且与当前 Base URL 绑定一致的配置；
     * 不写入 DeepSeek 用量统计；仅验证文本接口，不代表图片输入能力。
     */
    fun testCuaVisionConnection(onResult: (DeepSeekTestResult) -> Unit) {
        scope.launch {
            val config = prefs.cuaVisionConfig()
            val problem = when {
                !config.urlValid -> "Base URL 不合法：必须是 https 地址，且不能包含账号、查询参数或片段"
                !config.hasModel -> "尚未填写视觉模型名称"
                !config.hasKey -> "尚未保存视觉模型 API Key"
                !config.bindingValid -> "Base URL 已变更或 Key 绑定失效，请重新填写并保存 API Key"
                else -> null
            }
            if (problem != null) {
                onResult(
                    DeepSeekTestResult(
                        success = false,
                        latencyMs = 0,
                        model = config.normalizedModel,
                        message = problem,
                    ),
                )
                return@launch
            }
            onResult(
                deepSeekClientTest(
                    config = config.toDeepSeekConfig().copy(offlineMode = false),
                    serviceLabel = "视觉模型",
                ),
            )
        }
    }

    private suspend fun deepSeekClientTest(
        config: com.xiaod.agent.core.llm.DeepSeekConfig,
        serviceLabel: String = "DeepSeek",
    ): DeepSeekTestResult {
        return com.xiaod.agent.core.llm.DeepSeekClient(serviceLabel = serviceLabel).testConnection(config)
    }

    /** 调用方需持有 engineMutex。 */
    private suspend fun resumeExecutorForLocked(taskId: String) {
        val task = repository.getTask(taskId) ?: return
        if (task.phase.isTerminal) return
        // R3 P2-1：中断恢复建出的人工核对卡（uncertainRecovery=true）按设计不写内存 CuaConfirmationRegistry，
        // 冷启动 ensureExecution/resumeExecutorForLocked 绝不能按阶段 A「无内存凭证 CUA 卡一律取消」把它当僵尸卡取消：
        // 由 decideResume 单独裁决为 KEEP_UNCERTAIN_VERIFICATION 原地保留，等待用户手动「已核实完成·继续 / 中止并取消」，也不往 Registry 塞 grant。
        val activeConfirmation = task.activeConfirmationId?.let { repository.getConfirmation(it) }
            ?: repository.pendingConfirmation(taskId)
        // P0：CUA 任务（含主对话 operate_phone 已移交任务）绝不能交给模拟执行器或重启后的 DeepSeek 假接管。
        val managedByOrchestrator = cuaOrchestrator?.managesTask(taskId) == true
        val activeCardStepId = activeConfirmation?.stepId
        val hasCuaCard = com.xiaod.agent.core.cua.CuaConfirmationRegistry.isCuaStepId(activeCardStepId)
        val decision = com.xiaod.agent.core.cua.CuaTaskRecoveryPolicy.decideResume(
            phase = task.phase,
            isCuaTask = managedByOrchestrator || hasCuaCard || isCuaTask(task),
            orchestratorActiveForTask = managedByOrchestrator || cuaOrchestrator?.isTaskActive(taskId) == true,
            hasLiveCuaPending = com.xiaod.agent.core.cua.CuaConfirmationRegistry.contains(task.activeConfirmationId),
            activeConfirmationUncertainRecovery = activeConfirmation?.uncertainRecovery == true,
        )
        when (decision) {
            com.xiaod.agent.core.cua.CuaTaskRecoveryPolicy.Action.OWNED_BY_ORCHESTRATOR,
            com.xiaod.agent.core.cua.CuaTaskRecoveryPolicy.Action.KEEP_WAITING_CONFIRMATION,
            com.xiaod.agent.core.cua.CuaTaskRecoveryPolicy.Action.KEEP_UNCERTAIN_VERIFICATION,
            -> return

            com.xiaod.agent.core.cua.CuaTaskRecoveryPolicy.Action.CANCEL_STALE_CUA -> {
                cuaOrchestrator?.stopTask(taskId)
                repository.cancelTask(
                    taskId,
                    "应用重启或手机操控执行上下文已丢失，任务已中止，请重新发起。",
                    "system",
                )
                return
            }

            com.xiaod.agent.core.cua.CuaTaskRecoveryPolicy.Action.FALLBACK_NORMAL -> Unit
        }
        val session = llm.session(taskId)
        if (session?.mode == LlmMode.DEEPSEEK) {
            if (task.phase == TaskPhase.WAITING_CONFIRMATION || task.phase == TaskPhase.INTERRUPTED_VERIFYING) {
                return
            }
            // B2：检查最后一条 user 之后的全部消息（不被同批尾随工具的 cancelled 消息绕过），命中即诚实取消。
            val activeMessages = llm.activeMessages(taskId)
            if (com.xiaod.agent.core.cua.CuaTaskRecoveryPolicy
                    .hasDispatchedPhoneControlSinceLastUser(activeMessages)
            ) {
                repository.cancelTask(
                    taskId,
                    "应用重启后手机操控上下文已丢失，已安全中止（未重放任何手势）；如需继续请重新发起。",
                    "system",
                )
                return
            }
            deepSeek.start(taskId)
        } else {
            executor.start(taskId)
        }
    }

    /** CUA 任务识别：编排器当前托管优先，其次创建时固定的标题 + 单步骤标题（不改 Room schema）。 */
    private suspend fun isCuaTask(task: TaskRecord): Boolean =
        cuaOrchestrator?.managesTask(task.id) == true ||
            com.xiaod.agent.core.cua.CuaTaskMarker.isCuaTask(
                title = task.title,
                stepTitles = repository.stepsForTask(task.id).map { it.title },
            )

    /** 停止当前活跃及编排器托管的 CUA 任务：取消受管 Job、清待确认登记与高亮。 */
    private suspend fun stopActiveCuaLocked() {
        val activeId = repository.latestActiveTask()?.id
        if (activeId != null) cuaOrchestrator?.stopTask(activeId)
        val managedId = cuaOrchestrator?.activeTask
        if (managedId != null && managedId != activeId) {
            cuaOrchestrator?.stopTask(managedId)
        }
    }

    private suspend fun requestConfirmationFor(task: TaskRecord, step: TaskStep) {
        val conf = repository.requestConfirmation(
            taskId = task.id,
            stepId = step.id,
            actionId = step.id,
            title = "外部动作需要确认",
            actionSummary = step.actionSummary ?: step.detail,
            detail = step.actionDetail ?: step.detail,
            actionType = step.actionType,
            actionTarget = extractTargetFromDetail(step.actionDetail, step.actionSummary),
            actionContent = extractContentFromDetail(step.actionDetail),
        )
        if (conf == null) {
            executor.start(task.id)
        }
        ensureTaskService()
    }

    private fun extractTargetFromDetail(detail: String?, summary: String?): String =
        detail.orEmpty().lines().firstOrNull { it.startsWith("目标：") }
            ?.removePrefix("目标：")?.trim().orEmpty()
            .ifBlank { summary.orEmpty() }

    private fun extractContentFromDetail(detail: String?): String =
        detail.orEmpty().lines().firstOrNull { it.startsWith("正文：") }
            ?.removePrefix("正文：")?.trim().orEmpty()

    private fun ensureTaskService() {
        runCatching { AgentTaskService.start(context) }
            .onFailure { error ->
                scope.launch {
                    repository.logSystem("后台执行服务启动失败：${error.javaClass.simpleName}")
                }
            }
    }

    private fun titleFor(prompt: String): String {
        val clean = prompt.replace("\n", " ").trim()
        return if (clean.length <= 18) clean else clean.take(18) + "…"
    }

    private fun buildDeepSeekPlan(): List<PlannedStep> = listOf(
        PlannedStep(
            title = "检查本地上下文",
            detail = "DeepSeek 可调用 inspect_workspace_context 或只读 list_installed_apps；只读工具无需确认。",
        ),
        PlannedStep(
            title = "执行外部动作",
            detail = "真实手机界面操控走 operate_phone（确认后移交 CUA 流水线），其他外部写入走 execute_external_action；均需手动确认。",
            externalAction = true,
            actionSummary = "等待 DeepSeek 提出外部动作",
            actionDetail = "模型调用 operate_phone 或 execute_external_action 后，小 D 会暂停并点亮原生超级岛确认卡。",
            actionType = ConfirmationActionType.EXTERNAL_ACTION,
        ),
        PlannedStep(
            title = "生成最终总结",
            detail = "把工具结果追加回 DeepSeek，生成最终答复并持久化用量。",
        ),
    )

    private fun buildPlan(prompt: String): List<PlannedStep> {
        val intent = com.xiaod.agent.core.engine.TaskIntentParser.parse(prompt)
        val target = intent.target
        val content = intent.content
        val summary = intent.summary
        return listOf(
            PlannedStep(
                title = "解析任务目标",
                detail = "确认你要的结果、对象和边界条件。",
            ),
            PlannedStep(
                title = "整理上下文",
                detail = "梳理已有信息，提取关键结论与约束。",
            ),
            PlannedStep(
                title = "生成执行草稿",
                detail = "把结果整理为可执行清单，准备进入外发步骤。",
            ),
            PlannedStep(
                title = "执行外部动作",
                detail = "目标：$target\n${if (content.isNotBlank()) "正文：$content\n" else ""}$summary",
                externalAction = true,
                actionSummary = summary,
                actionDetail = "目标：$target\n${if (content.isNotBlank()) "正文：$content\n" else ""}原因：这一步会离开小 D 的安全边界，执行前必须由你确认；拒绝或中断后不会重放。",
                actionType = intent.actionType,
                actionTarget = target,
                actionContent = content,
            ),
            PlannedStep(
                title = "汇总结果",
                detail = "生成最终结论、已完成事项与未完成提醒。",
            ),
        )
    }

    private val TaskAction.label: String
        get() = when (this) {
            TaskAction.CONFIRM -> "确认"
            TaskAction.REJECT -> "拒绝"
            TaskAction.CANCEL -> "取消"
        }
}
