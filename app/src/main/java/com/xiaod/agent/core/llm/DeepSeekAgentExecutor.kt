package com.xiaod.agent.core.llm

import com.xiaod.agent.core.model.ActionIdentity
import com.xiaod.agent.core.model.ConfirmationActionType
import com.xiaod.agent.core.model.ConfirmationStatus
import com.xiaod.agent.core.model.LedgerStatus
import com.xiaod.agent.core.model.StepStatus
import com.xiaod.agent.core.model.TaskPhase
import com.xiaod.agent.core.model.TaskStep
import com.xiaod.agent.core.state.TaskStateRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * DeepSeek Agent Loop。
 *
 * 固定 System Prompt + 固定 Tool Schema 作为稳定前缀；消息只追加在尾部。
 * 两个工具：
 *  - inspect_workspace_context：内部只读，自动执行并把结果回传模型；
 *  - execute_external_action：必须走 TaskStateRepository.requestConfirmation，
 *    确认后才写 execution_ledger 并模拟执行一次，再把 tool 结果回传模型。
 */
class DeepSeekAgentExecutor(
    private val repository: TaskStateRepository,
    private val llm: LlmRepository,
    private val client: DeepSeekClient,
    private val configProvider: () -> DeepSeekConfig,
    private val scope: CoroutineScope,
    private val externalDelayMs: Long = 1_600,
    private val allowCrossTaskContextProvider: () -> Boolean = { false },
    private val warmPrefixTracker: WarmPrefixTracker = WarmPrefixTracker(),
    private val installedAppsProvider: () -> List<com.xiaod.agent.core.cua.AppTarget> = { emptyList() },
    private val accessibilityReadyProvider: () -> Boolean = { false },
    private val phoneControlDispatcher: (suspend (PhoneControlToolRequest) -> PhoneControlDispatchResult)? = null,
) {
    private var job: Job? = null
    private var confirmJob: Job? = null
    private var compactJob: Job? = null
    private var runningTaskId: String? = null
    @Volatile
    private var loopGeneration: Long = 0
    private val actionMutex = Mutex()
    private val toolRoundBudgetTracker = ToolRoundBudgetTracker()

    @Synchronized
    fun start(taskId: String) {
        if (runningTaskId == taskId && (job?.isActive == true || confirmJob?.isActive == true)) return
        loopGeneration += 1
        job?.cancel()
        confirmJob?.cancel()
        runningTaskId = taskId
        launchLoop(taskId)
    }

    @Synchronized
    fun stop() {
        loopGeneration += 1
        job?.cancel()
        job = null
        confirmJob?.cancel()
        confirmJob = null
        compactJob?.cancel()
        compactJob = null
        runningTaskId = null
    }

    @Synchronized
    fun isRunning(taskId: String): Boolean =
        runningTaskId == taskId && (job?.isActive == true || confirmJob?.isActive == true)

    /** 调用方需持有本对象锁。 */
    private fun launchLoop(taskId: String) {
        val launched = scope.launch(start = CoroutineStart.LAZY) {
            try {
                runLoop(taskId)
            } finally {
                clearLoopIfSame(taskId)
            }
        }
        job = launched
        launched.start()
    }

    /** 按 Job 引用身份清理，避免旧协程 finally 误清掉新 job 引用。 */
    private suspend fun clearLoopIfSame(taskId: String) {
        val myJob = currentCoroutineContext()[Job]
        synchronized(this) {
            if (job === myJob) {
                job = null
                if (confirmJob?.isActive != true && runningTaskId == taskId) runningTaskId = null
            }
        }
    }

    private suspend fun clearConfirmIfSame(taskId: String) {
        val myJob = currentCoroutineContext()[Job]
        synchronized(this) {
            if (confirmJob === myJob) {
                confirmJob = null
                if (job?.isActive != true && runningTaskId == taskId) runningTaskId = null
            }
        }
    }

    /** 压缩完成后按代次恢复 loop：不调用公共 start()，避免 cancel/join 自杀或误杀新任务。 */
    @Synchronized
    private fun launchLoopIfCurrent(taskId: String, expectedGeneration: Long) {
        if (loopGeneration != expectedGeneration) return
        if (runningTaskId != null && runningTaskId != taskId) return
        if (job?.isActive == true || confirmJob?.isActive == true) return
        runningTaskId = taskId
        launchLoop(taskId)
    }

    @Synchronized
    fun launchConfirmedTool(
        taskId: String,
        confirmation: com.xiaod.agent.core.model.ConfirmationRequest,
    ): Job {
        // 进入确认执行也开启新执行代次：并发中的 compactNow 持有的旧 generation 必须失效，
        // 否则它随后暂停 loop 时会 cancel 掉正在跑 confirmPendingTool 的 confirmJob。
        loopGeneration += 1
        job?.cancel()
        job = null
        confirmJob?.cancel()
        runningTaskId = taskId
        val launched = scope.launch(start = CoroutineStart.LAZY) {
            try {
                confirmPendingTool(taskId, confirmation)
            } finally {
                clearConfirmIfSame(taskId)
            }
        }
        confirmJob = launched
        launched.start()
        return launched
    }

    @Synchronized
    private fun startAfterConfirm(taskId: String) {
        confirmJob = null
        if (runningTaskId == taskId && job?.isActive == true) return
        job?.cancel()
        runningTaskId = taskId
        launchLoop(taskId)
    }

    /** 显式压缩：调试控制台触发，不受阈值限制；压缩后下一次请求标记 POST_COMPACTION。 */
    @Synchronized
    fun compactNow(taskId: String) {
        val previous = compactJob
        val newly = scope.launch(start = CoroutineStart.LAZY) {
            previous?.cancelAndJoin()
            val currentJob = currentCoroutineContext()[Job]
            val stillCurrent = synchronized(this@DeepSeekAgentExecutor) { compactJob === currentJob }
            if (!stillCurrent) return@launch
            try {
                runCompactNow(taskId)
            } finally {
                synchronized(this@DeepSeekAgentExecutor) {
                    if (compactJob === currentJob) compactJob = null
                }
            }
        }
        // 先在锁内登记 LAZY 新 job 再启动：与 stop()/并发 compactNow 的取消目标一致，不会出现「已开始执行却未登记」窗口。
        compactJob = newly
        newly.start()
    }

    private data class CompactPlan(
        val generation: Long,
        val session: LlmSession,
        val old: List<LlmMessage>,
        val cutoffSeq: Int,
    )

    private suspend fun runCompactNow(taskId: String) {
        // 1) 锁内只做预检与摘要输入准备；任一不满足直接 return，绝不动当前运行 loop。
        val plan: CompactPlan = actionMutex.withLock {
            val session = llm.session(taskId) ?: return@withLock null
            if (session.pendingToolCallsJson != null) {
                repository.logSystem("当前有待处理工具调用，暂不压缩上下文")
                return@withLock null
            }
            when (val decision = CompactPrecheck.decide(llm.activeMessages(taskId))) {
                is CompactPrecheckDecision.SkipTooShort -> {
                    repository.logSystem("当前对话过短，暂不压缩（${decision.count} 条）")
                    return@withLock null
                }
                is CompactPrecheckDecision.SkipAllActiveToolPairs -> {
                    repository.logSystem("当前消息均为活跃工具对，暂不拆分压缩")
                    return@withLock null
                }
                is CompactPrecheckDecision.Proceed -> CompactPlan(
                    generation = synchronized(this@DeepSeekAgentExecutor) { loopGeneration },
                    session = session,
                    old = decision.old,
                    cutoffSeq = decision.cutoffSeq,
                )
            }
        } ?: return
        // 真正开始压缩前才暂停当前 loop（只 cancel，不 join，避免阻塞）。
        // 预检释放 actionMutex 后 loopGeneration 可能已被新 start()/stop() 推进，绝不能误杀新循环。
        val stillCurrent = synchronized(this@DeepSeekAgentExecutor) {
            if (loopGeneration != plan.generation) {
                false
            } else {
                job?.cancel()
                job = null
                confirmJob?.cancel()
                confirmJob = null
                true
            }
        }
        if (!stillCurrent) return
        // 2) 锁外执行远程摘要（最长 45s 总超时）。一旦上面已取消 loop，任何结局都必须在 finally 按代次尝试恢复。
        try {
            val summary = summarizeWithOptionalModel(taskId, plan.session, plan.old)
            // 3) 重新进锁落库：核对代次与任务状态，落库压缩结果。
            actionMutex.withLock {
                val latest = repository.getTask(taskId)
                val stillCurrent = CompactPrecheck.shouldResumeLoop(
                    currentGeneration = synchronized(this@DeepSeekAgentExecutor) { loopGeneration },
                    expectedGeneration = plan.generation,
                    phase = latest?.phase ?: TaskPhase.FAILED,
                    hasPendingTools = llm.session(taskId)?.pendingToolCallsJson != null,
                )
                if (!stillCurrent) return@withLock
                if (llm.compact(taskId, plan.cutoffSeq, summary)) {
                    repository.logSystem("手动压缩上下文：${plan.old.size} 条旧消息已折叠为摘要")
                    repository.appendChat(
                        taskId,
                        com.xiaod.agent.core.model.ChatRole.ASSISTANT,
                        "已把较早的 ${plan.old.size} 条对话折叠为结构化摘要；静态 System Prompt 与工具 Schema 保持不变。",
                    )
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            try {
                repository.logSystem("手动压缩异常，已尝试恢复原执行循环：${redactSecrets(e.message.orEmpty()).take(120)}")
            } catch (ignore: Exception) {
                // 日志写入失败不阻断 finally 恢复 loop
            }
        } finally {
            launchLoopIfCurrent(taskId, plan.generation)
        }
    }

    suspend fun summarizeWithOptionalModel(
        taskId: String,
        session: LlmSession,
        old: List<LlmMessage>,
    ): String {
        val config = try {
            configProvider()
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            null
        }
        if (config != null && config.enabled && !isProviderMismatch(session, config)) {
            val startedAt = System.currentTimeMillis()
            val response = CompactPrecheck.withFallback(
                onFailure = { null },
            ) {
                client.summarizeCompaction(config, old.map { it.toDeepSeekMessage() })
            }
            if (response != null && !response.content.isNullOrBlank()) {
                val latency = System.currentTimeMillis() - startedAt
                llm.recordUsage(
                    taskId = taskId,
                    model = session.model,
                    roundIndex = session.roundIndex,
                    stage = UsageStage.COMPACTION_CALL,
                    usage = response.usage,
                    latencyMs = latency,
                    finishReason = response.finishReason,
                    note = "compaction_call(${old.size} msgs)",
                )
                return response.content.trim()
            }
        }
        return ContextCompactor.summarize(old)
    }

    suspend fun confirmPendingTool(taskId: String, confirmation: com.xiaod.agent.core.model.ConfirmationRequest) {
        actionMutex.withLock {
            val task = repository.getTask(taskId) ?: return@withLock
            if (task.phase.isTerminal) {
                repository.logSystem("任务已结束（${task.phase.shortLabel}），拒绝执行外部工具")
                return@withLock
            }
            val session = llm.session(taskId)
            if (session == null) {
                failTask(taskId, "DeepSeek 会话不存在，无法继续执行已确认的工具。")
                return@withLock
            }
            val config = runCatching { configProvider() }.getOrNull()
            if (config != null && isProviderMismatch(session, config)) {
                failProviderMismatch(taskId)
                return@withLock
            }
            val calls = parseToolCalls(session.pendingToolCallsJson)
            if (calls == null) {
                failTask(taskId, "工具调用游标数据异常，无法继续执行。")
                return@withLock
            }
            val index = session.pendingToolIndex
            val call = calls.getOrNull(index)
            if (call == null) {
                failTask(taskId, "工具调用游标越界，无法继续执行。")
                return@withLock
            }
            if (!DeepSeekToolPolicy.isExternal(call.name)) {
                failTask(taskId, "待确认工具不是外部动作（${call.name}），已终止任务。")
                return@withLock
            }
            if (confirmation.toolCallId != null && confirmation.toolCallId != call.id ||
                confirmation.actionId.isNotBlank() && confirmation.actionId != call.id
            ) {
                failTask(taskId, "确认卡片动作身份（${confirmation.resolvedActionId}）与当前工具（${call.id}）不一致，已终止任务。")
                return@withLock
            }
            // P0-1：确认后恢复执行入口同样严格按工具类型解码（拒绝未知键/双字段混用），指纹与生卡时同源。
            val rawResumeArgs = runCatching { JSONObject(call.argumentsJson) }.getOrNull()
            val decodedPhone: DeepSeekToolPolicy.OperatePhoneArgs?
            val args: JSONObject
            val expectedFingerprint: String
            if (DeepSeekToolPolicy.isPhoneControl(call.name)) {
                decodedPhone = DeepSeekToolPolicy.decodeOperatePhoneArgs(rawResumeArgs)
                if (decodedPhone == null) {
                    failTask(taskId, "手机操控工具参数含未知键或混用字段，已严格拒绝执行。")
                    return@withLock
                }
                args = decodedPhone.canonicalJson()
                expectedFingerprint = DeepSeekToolPolicy.fingerprintForOperatePhone(taskId, call.id, decodedPhone)
            } else {
                val decodedExt = DeepSeekToolPolicy.decodeExternalActionArgs(rawResumeArgs)
                if (decodedExt == null) {
                    failTask(taskId, "外部工具参数含未知键或混用字段，已严格拒绝执行。")
                    return@withLock
                }
                decodedPhone = null
                args = decodedExt.canonicalJson()
                expectedFingerprint = DeepSeekToolPolicy.fingerprintForExternalAction(taskId, call.id, decodedExt)
            }
            if (confirmation.actionFingerprint.isNotBlank() &&
                confirmation.actionFingerprint != expectedFingerprint
            ) {
                failTask(taskId, "确认卡片内容指纹与当前工具参数不一致（目标或正文已改变），已终止任务。")
                return@withLock
            }
            val existingByAction = repository.latestLedgerForAction(taskId, call.id)
            val hasResult = llm.hasToolResult(taskId, call.id)
            when (DeepSeekToolDecision.classifyLedgerForTool(
                ledgerStatus = existingByAction?.status,
                ledgerFingerprint = existingByAction?.actionFingerprint.orEmpty(),
                expectedFingerprint = expectedFingerprint,
                hasToolResult = hasResult,
            )) {
                LedgerToolAction.ProceedAppendResult -> {
                    // hasResult=false 而台账已 SUCCEEDED：例如用户「已核实完成·继续」的中断核对路径。
                    // 这里只是被分类为可继续，并不代表 tool 结果已经落库；必须补写结果再推进游标，
                    // 否则会带着没有 tool 结果的 assistant(tool_calls) 请求模型并触发 HTTP 400。
                    if (!hasResult) {
                        appendExternalToolResult(taskId, call, args)
                    }
                    advance(taskId, index, calls.size)
                    val remaining = processPendingToolsLocked(taskId)
                    if (remaining == PendingOutcome.DONE && repository.getTask(taskId)?.phase?.isTerminal != true) {
                        startAfterConfirm(taskId)
                    }
                    return@withLock
                }

                LedgerToolAction.BlockAsUncertainForReview -> {
                    val step = repository.externalStep(taskId)
                    if (step != null && ensureUncertainConfirmation(taskId, call, args, step)) {
                        repository.logSystem("动作 ${call.id} 已有未知结果台账，已转入人工核对")
                        return@withLock
                    }
                    failTask(taskId, "动作 ${call.id} 台账结果未知且无法生成核对卡，已终止任务。")
                    return@withLock
                }

                LedgerToolAction.FailTask -> {
                    val reason = if (existingByAction?.status == LedgerStatus.FAILED) {
                        "动作 ${call.id} 上次执行失败，未重复执行。"
                    } else {
                        "动作参数与台账指纹不一致，拒绝复用旧台账结果。"
                    }
                    failTask(taskId, reason)
                    return@withLock
                }

                LedgerToolAction.RequestConfirmation -> Unit
            }
            if (confirmation.status != ConfirmationStatus.CONFIRMED) {
                failTask(taskId, "确认状态异常（${confirmation.status}），无法执行外部工具。")
                return@withLock
            }
            if (DeepSeekToolPolicy.isPhoneControl(call.name)) {
                val phoneArgs = decodedPhone ?: run {
                    failTask(taskId, "手机操控工具参数解码缺失，已拒绝执行。")
                    return@withLock
                }
                when (executeOperatePhoneConfirmed(taskId, call, phoneArgs, confirmation, index, calls.size)) {
                    PendingOutcome.DELEGATED -> return@withLock
                    PendingOutcome.PAUSED -> return@withLock
                    PendingOutcome.FAILED -> {
                        failTask(taskId, "手机操控派发未完成，已终止任务（未假写成功）。")
                        return@withLock
                    }

                    PendingOutcome.DONE -> {
                        val remaining = processPendingToolsLocked(taskId)
                        when (remaining) {
                            PendingOutcome.DONE -> {
                                if (repository.getTask(taskId)?.phase?.isTerminal != true) {
                                    startAfterConfirm(taskId)
                                }
                            }

                            PendingOutcome.DELEGATED -> Unit
                            PendingOutcome.PAUSED -> {
                                val p = repository.getTask(taskId)?.phase
                                if (p == null || !DeepSeekToolDecision.isConfirmPausePhase(p)) {
                                    failTask(taskId, "工具暂停后未进入待确认/核对态，已终止任务防假死。")
                                }
                            }

                            PendingOutcome.FAILED ->
                                failTask(taskId, "外部动作 ${call.id} 后续执行未完成，已终止任务。")
                        }
                        return@withLock
                    }
                }
            }
            val outcome = executeExternalAndAppend(taskId, call, confirmation)
            val phaseAfterExec = repository.getTask(taskId)?.phase
            val disposition = DeepSeekToolDecision.decidePostToolDisposition(
                taskIsTerminal = phaseAfterExec?.isTerminal != false,
                isUncertainLedger = outcome == ExternalExecOutcome.UNCERTAIN,
                failed = outcome == ExternalExecOutcome.FAILED,
                executed = outcome == ExternalExecOutcome.SUCCEEDED,
                hasPendingConfirmation = phaseAfterExec == TaskPhase.WAITING_CONFIRMATION,
            )
            when (disposition) {
                PostToolDisposition.StopTerminal -> Unit

                PostToolDisposition.EnterUncertainVerification -> {
                    val step = repository.externalStep(taskId)
                    if (step == null || !ensureUncertainConfirmation(taskId, call, args, step)) {
                        failTask(taskId, "外部动作结果未知且无法生成核对卡，已终止任务。")
                    }
                }

                PostToolDisposition.ContinueNextTool -> {
                    advance(taskId, index, calls.size)
                    val remaining = processPendingToolsLocked(taskId)
                    if (remaining == PendingOutcome.DONE) {
                        startAfterConfirm(taskId)
                    } else if (remaining == PendingOutcome.PAUSED) {
                        val p = repository.getTask(taskId)?.phase
                        if (p == null || !DeepSeekToolDecision.isConfirmPausePhase(p)) {
                            failTask(taskId, "工具暂停后未进入待确认/核对态，已终止任务防假死。")
                        }
                    }
                }

                PostToolDisposition.EnterWaitingConfirmation -> {
                    val current = repository.getTask(taskId)
                    val ok = current != null &&
                        DeepSeekToolDecision.isConfirmPausePhase(current.phase) &&
                        current.activeConfirmationId != null
                    if (!ok) {
                        failTask(taskId, "工具执行后确认状态不一致，已终止任务。")
                    }
                }

                PostToolDisposition.FailTask ->
                    failTask(taskId, "外部动作 ${call.id} 执行未完成，已终止任务。")
            }
        }
    }

    private suspend fun ensureUncertainConfirmation(
        taskId: String,
        call: DeepSeekToolCall,
        args: JSONObject,
        step: TaskStep,
    ): Boolean {
        val existing = repository.pendingConfirmation(taskId)
        if (existing != null && existing.resolvedActionId == call.id && existing.uncertainRecovery) {
            if (!repository.ensureTaskWaitingForConfirmation(taskId, existing.id)) return false
            llm.setPendingConfirmation(taskId, existing.id)
            return true
        }
        val request = repository.requestConfirmation(
            taskId = taskId,
            stepId = step.id,
            actionId = call.id,
            toolCallId = call.id,
            title = "中断核对：动作结果未知",
            actionSummary = DeepSeekToolPolicy.confirmationSummary(args),
            detail = DeepSeekToolPolicy.confirmationDetail(args),
            actionType = DeepSeekToolPolicy.actionType(args),
            actionTarget = DeepSeekToolPolicy.targetOf(args),
            actionContent = DeepSeekToolPolicy.contentOf(args),
            actionFingerprint = DeepSeekToolPolicy.fingerprintForToolCall(taskId, call.id, args),
            uncertainRecovery = true,
        ) ?: return false
        llm.setPendingConfirmation(taskId, request.id)
        return true
    }

    private suspend fun runLoop(taskId: String) {
        while (currentCoroutineContext().isActive) {
            val task = repository.getTask(taskId) ?: return
            if (task.phase.isTerminal) return
            var session: LlmSession = llm.session(taskId) ?: run {
                failTask(taskId, "DeepSeek 会话不存在，无法继续执行。")
                return
            }
            if (session.mode != LlmMode.DEEPSEEK) {
                failTask(taskId, "DeepSeek 会话模式不匹配，已终止任务。")
                return
            }

            // 若终态回答在崩溃前已落库，直接恢复终态，不重调模型。
            val currentActive = llm.activeMessages(taskId)
            val tail = currentActive.lastOrNull()
            if (!session.hasPendingToolCalls &&
                tail != null &&
                tail.role == "assistant" &&
                tail.toolCallsJson.isNullOrBlank() &&
                !tail.content.isNullOrBlank()
            ) {
                val fullContent = tail.content.trim()
                val alreadyInChat = repository.chatMessages.value.any {
                    it.taskId == taskId && it.role == com.xiaod.agent.core.model.ChatRole.ASSISTANT &&
                        it.content.contains(fullContent.take(60))
                }
                if (!alreadyInChat) {
                    repository.appendChat(taskId, com.xiaod.agent.core.model.ChatRole.ASSISTANT, fullContent)
                }
                skipUnusedExternalStep(taskId)
                repository.completeTask(taskId, fullContent.take(800), appendChatMessage = false)
                return
            }

            if (session.hasPendingToolCalls) {
                when (processPendingTools(taskId)) {
                    PendingOutcome.DONE -> continue
                    PendingOutcome.PAUSED -> {
                        val phaseNow = repository.getTask(taskId)?.phase
                        if (phaseNow == null || !DeepSeekToolDecision.isConfirmPausePhase(phaseNow)) {
                            failTask(taskId, "工具暂停但未进入待确认/核对态，已终止任务防假死。")
                        }
                        return
                    }
                    PendingOutcome.DELEGATED -> {
                        // 已移交 CuaTurnOrchestrator 受管 Job：DeepSeek 循环退出且不改动任务终态或确认卡。
                        return
                    }
                    PendingOutcome.FAILED -> {
                        failTask(taskId, "工具执行未完成，任务已终止。")
                        return
                    }
                }
            }

            when (task.phase) {
                TaskPhase.CREATED -> {
                    repository.markPlanning(taskId)
                    delay(180)
                    continue
                }

                TaskPhase.PLANNING -> {
                    repository.markBackgroundRunning(
                        taskId = taskId,
                        headline = "正在调用 DeepSeek",
                        detail = "模型正在规划任务并决定是否调用工具。",
                    )
                    continue
                }

                TaskPhase.WAITING_CONFIRMATION,
                TaskPhase.INTERRUPTED_VERIFYING,
                -> return

                TaskPhase.RUNNING_BACKGROUND -> Unit
                else -> return
            }

            // P1-2：任务级单调计数——上下文压缩折叠旧消息后 activeMessages 重算会倒退，故用单调预算计数器兜底。
            val activeWindow = llm.activeMessages(taskId)
            val activeWindowToolRounds = countToolRoundsSinceLastUser(activeWindow)
            val newestUserSeq = activeWindow.lastOrNull { it.role == "user" }?.seq?.toLong() ?: -1L
            val toolRoundsThisTurn = toolRoundBudgetTracker.countForTaskTurn(taskId, newestUserSeq, activeWindowToolRounds)
            if (toolRoundsThisTurn >= MAX_ROUNDS) {
                failTask(taskId, "模型工具循环超过上限（单回合 $MAX_ROUNDS 轮），已停止并保留对话。")
                return
            }

            val config = runCatching { configProvider() }.getOrElse {
                failTask(taskId, "读取 DeepSeek 配置失败，请重新填写 API Key。")
                return
            }
            if (isProviderMismatch(session, config)) {
                failProviderMismatch(taskId)
                return
            }
            if (!config.enabled) {
                failTask(taskId, "DeepSeek 配置不可用（缺少 Key 或已切换离线模式），请检查设置。")
                return
            }

            maybeCompact(taskId, session)
            session = llm.session(taskId) ?: run {
                failTask(taskId, "DeepSeek 会话在压缩后不存在，无法继续。")
                return
            }
            val messages = llm.activeMessages(taskId)
            if (messages.isEmpty()) {
                failTask(taskId, "DeepSeek 会话上下文为空，无法继续。")
                return
            }

            val prefixHash = ActionIdentity.sha256Hex(
                "${DeepSeekPrompt.agentStaticPrefix()}|${session.baseUrl}|${session.model}",
            ).take(16)
            val prefixAlreadyWarm = warmPrefixTracker.isWarmPrefix(prefixHash)
            val hasPriorAssistant = messages.any { it.role == "assistant" }
            val lastRole = messages.lastOrNull()?.role
            val stage = when {
                session.postCompactionPending -> UsageStage.POST_COMPACTION
                !prefixAlreadyWarm -> UsageStage.SERVER_COLD_START
                session.roundIndex == 0 -> UsageStage.TASK_FIRST_TURN
                hasPriorAssistant && lastRole == "user" -> UsageStage.FOLLOW_UP_TURN
                else -> UsageStage.TOOL_LOOP_TURN
            }
            val requestMessages = DeepSeekPrompt.buildMessages(
                history = messages.map { it.toDeepSeekMessage() },
                contextSummary = session.contextSummary,
            )
            val request = DeepSeekRequest(
                model = session.model,
                messages = requestMessages,
                toolsJson = DeepSeekPrompt.AGENT_TOOLS_JSON,
            )
            val startedAt = System.currentTimeMillis()
            val response = try {
                client.chat(config, request)
            } catch (e: CancellationException) {
                throw e
            } catch (e: DeepSeekApiException) {
                if (repository.getTask(taskId)?.phase?.isTerminal != true) {
                    failTask(taskId, e.userMessage)
                }
                return
            } catch (e: DeepSeekNetworkException) {
                if (repository.getTask(taskId)?.phase?.isTerminal != true) {
                    failTask(taskId, e.userMessage)
                }
                return
            } catch (e: Exception) {
                if (repository.getTask(taskId)?.phase?.isTerminal != true) {
                    failTask(taskId, "DeepSeek 调用异常：${redactSecrets(e.message.orEmpty())}")
                }
                return
            }
            val latency = System.currentTimeMillis() - startedAt
            // 请求已成功返回才标记该前缀为热，失败/取消不标热。
            warmPrefixTracker.onPrefixRequestSucceeded(prefixHash)
            // 迟到写防护：被取消/被新任务替换后，旧 job 不得继续写回复甚至误完结任务。
            currentCoroutineContext().ensureActive()
            if (synchronized(this@DeepSeekAgentExecutor) { runningTaskId } != taskId) {
                repository.logSystem("任务已切换，已丢弃旧执行器迟到的模型返回")
                return
            }
            val taskAfterChat = repository.getTask(taskId)
            val isTerminalAfterChat = taskAfterChat == null || taskAfterChat.phase.isTerminal
            llm.recordUsage(
                taskId = taskId,
                model = session.model,
                roundIndex = session.roundIndex,
                stage = stage,
                usage = response.usage,
                latencyMs = latency,
                finishReason = response.finishReason,
                note = if (isTerminalAfterChat) "late_after_terminal" else "round=${session.roundIndex}",
            )
            if (isTerminalAfterChat) {
                repository.logSystem("任务已终态，已丢弃迟到的模型返回（未恢复执行）")
                return
            }

            if (response.toolCalls.isEmpty()) {
                val content = response.content?.trim().orEmpty()
                if (content.isEmpty()) {
                    failTask(taskId, "DeepSeek 返回了空响应，已保留现场对话。")
                    return
                }
                llm.appendAssistantFinal(taskId, content)
                repository.appendChat(taskId, com.xiaod.agent.core.model.ChatRole.ASSISTANT, content)
                skipUnusedExternalStep(taskId)
                repository.completeTask(taskId, content.take(800), appendChatMessage = false)
                return
            }

            val toolCallsJson = serializeToolCalls(response.toolCalls)
            llm.saveAssistantToolCalls(taskId, response.content, toolCallsJson)
            repository.logSystem(
                "DeepSeek 提议工具调用：" + response.toolCalls.joinToString { it.name },
            )
            // 回到循环顶部处理 pendingToolCalls。
        }
    }

    private suspend fun processPendingTools(taskId: String): PendingOutcome =
        actionMutex.withLock { processPendingToolsLocked(taskId) }

    private suspend fun processPendingToolsLocked(taskId: String): PendingOutcome {
        while (true) {
            val session = llm.session(taskId) ?: return PendingOutcome.DONE
            val calls = parseToolCalls(session.pendingToolCallsJson) ?: run {
                llm.clearPendingTools(taskId)
                return PendingOutcome.DONE
            }
            val index = session.pendingToolIndex
            if (index >= calls.size) {
                llm.clearPendingTools(taskId)
                return PendingOutcome.DONE
            }
            val call = calls[index]

            if (llm.hasToolResult(taskId, call.id)) {
                advance(taskId, index, calls.size)
                continue
            }

            when {
                DeepSeekToolPolicy.isPhoneControl(call.name) -> {
                    when (handleOperatePhoneProposalLocked(taskId, call, index, calls.size)) {
                        PendingOutcome.DONE -> continue
                        PendingOutcome.PAUSED -> return PendingOutcome.PAUSED
                        PendingOutcome.DELEGATED -> return PendingOutcome.DELEGATED
                        PendingOutcome.FAILED -> return PendingOutcome.FAILED
                    }
                }

                DeepSeekToolPolicy.isInternal(call.name) -> {
                    val result = if (call.name == DeepSeekToolPolicy.LIST_INSTALLED_APPS) {
                        executeListInstalledApps(taskId, call)
                    } else {
                        executeInspectContext(taskId, call)
                    }
                    llm.appendToolResult(taskId, call.id, call.name, result)
                    advance(taskId, index, calls.size)
                }

                DeepSeekToolPolicy.isExternal(call.name) -> {
                    val step = repository.externalStep(taskId)
                    if (step == null) {
                        llm.appendToolResult(
                            taskId,
                            call.id,
                            call.name,
                            """{"status":"error","message":"任务缺少外部动作步骤"}""",
                        )
                        advance(taskId, index, calls.size)
                        continue
                    }

                    // P0-1：execute_external_action 严格只接受 {action, target, content, reason} 四个字符串键，
                    // 拒绝 JSON 解析失败兜底执行原文、拒绝未知键、拒绝混入 goal/app 造成卡与执行错位。
                    val decodedExternal = DeepSeekToolPolicy.decodeExternalActionArgs(
                        runCatching { JSONObject(call.argumentsJson) }.getOrNull(),
                    )
                    if (decodedExternal == null) {
                        llm.appendToolResult(
                            taskId,
                            call.id,
                            call.name,
                            DeepSeekToolPolicy.invalidExternalArgumentsToolJson(),
                        )
                        repository.logSystem("外部工具（${call.id}）参数含未知键/混用键或格式非法，已严格拒绝（0 确认卡 0 执行）。")
                        advance(taskId, index, calls.size)
                        continue
                    }
                    val args = decodedExternal.canonicalJson()
                    val target = DeepSeekToolPolicy.targetOf(args)
                    val content = DeepSeekToolPolicy.contentOf(args)
                    val actionType = DeepSeekToolPolicy.actionType(args)
                    val fingerprint = DeepSeekToolPolicy.fingerprintForToolCall(taskId, call.id, args)

                    val existingLedger = repository.latestLedgerForAction(taskId, call.id)
                    when (DeepSeekToolDecision.classifyLedgerForTool(
                        ledgerStatus = existingLedger?.status,
                        ledgerFingerprint = existingLedger?.actionFingerprint.orEmpty(),
                        expectedFingerprint = fingerprint,
                        hasToolResult = false,
                    )) {
                        LedgerToolAction.ProceedAppendResult -> {
                            appendExternalToolResult(taskId, call, args)
                            advance(taskId, index, calls.size)
                            continue
                        }

                        LedgerToolAction.BlockAsUncertainForReview -> {
                            if (!ensureUncertainConfirmation(taskId, call, args, step)) {
                                failTask(taskId, "动作 ${call.id} 结果未知且无法生成核对卡，已终止任务。")
                                return PendingOutcome.FAILED
                            }
                            return PendingOutcome.PAUSED
                        }

                        LedgerToolAction.FailTask -> {
                            val reason = if (existingLedger?.status == LedgerStatus.FAILED) {
                                "原外部动作（${call.id}）执行失败，未重复执行。"
                            } else {
                                "动作参数与台账指纹不一致，拒绝复用旧台账结果。"
                            }
                            failTask(taskId, reason)
                            return PendingOutcome.FAILED
                        }

                        LedgerToolAction.RequestConfirmation -> Unit
                    }

                    val pending = repository.pendingConfirmation(taskId)
                    if (pending != null &&
                        pending.resolvedActionId == call.id &&
                        pending.actionFingerprint == fingerprint
                    ) {
                        if (!repository.ensureTaskWaitingForConfirmation(taskId, pending.id)) {
                            failTask(taskId, "复用确认卡状态已失效，已终止任务。")
                            return PendingOutcome.FAILED
                        }
                        llm.setPendingConfirmation(taskId, pending.id)
                        return PendingOutcome.PAUSED
                    }

                    // 严格的动作身份匹配：只能复用当前 toolCallId 与参数指纹完全一致的确认，
                    // 绝不允许把前一次动作或同步骤旧确认的结果套用到新的工具调用。
                    val actionConf = repository.latestConfirmationForAction(taskId, call.id)
                    val confirmed = actionConf?.takeIf {
                        it.status == ConfirmationStatus.CONFIRMED &&
                            it.actionFingerprint == fingerprint
                    }
                    if (confirmed != null) {
                        when (executeExternalAndAppend(taskId, call, confirmed)) {
                            ExternalExecOutcome.SUCCEEDED -> {
                                advance(taskId, index, calls.size)
                                continue
                            }

                            ExternalExecOutcome.UNCERTAIN -> {
                                if (!ensureUncertainConfirmation(taskId, call, args, step)) {
                                    failTask(taskId, "动作 ${call.id} 结果未知且无法生成核对卡，已终止任务。")
                                    return PendingOutcome.FAILED
                                }
                                return PendingOutcome.PAUSED
                            }

                            ExternalExecOutcome.FAILED -> {
                                failTask(taskId, "外部动作 ${call.id} 执行未完成，已终止任务。")
                                return PendingOutcome.FAILED
                            }
                        }
                    }

                    val request = repository.requestConfirmation(
                        taskId = taskId,
                        stepId = step.id,
                        actionId = call.id,
                        toolCallId = call.id,
                        title = "DeepSeek 请求执行外部动作",
                        actionSummary = DeepSeekToolPolicy.confirmationSummary(args),
                        detail = DeepSeekToolPolicy.confirmationDetail(args),
                        actionType = actionType,
                        actionTarget = target,
                        actionContent = content,
                        actionFingerprint = fingerprint,
                    )
                    if (request == null) {
                        failTask(taskId, "无法为外部动作 ${call.id} 生成确认卡，已终止任务。")
                        return PendingOutcome.FAILED
                    }
                    llm.setPendingConfirmation(taskId, request.id)
                    repository.logSystem("DeepSeek 外部工具（${call.id}）已暂停，等待用户确认：${request.actionSummary}")
                    return PendingOutcome.PAUSED
                }

                else -> {
                    llm.appendToolResult(
                        taskId,
                        call.id,
                        call.name,
                        """{"status":"error","message":"未知工具：${call.name}"}""",
                    )
                    advance(taskId, index, calls.size)
                }
            }
        }
    }

    private suspend fun executeInspectContext(
        taskId: String,
        call: DeepSeekToolCall,
    ): String {
        val currentTask = repository.getTask(taskId)
        val currentSteps = repository.stepsForTask(taskId)
        val stepArray = JSONArray()
        currentSteps.forEach { s ->
            stepArray.put(
                JSONObject()
                    .put("index", s.index)
                    .put("title", s.title)
                    .put("status", s.status.name),
            )
        }
        val currentTaskJson = JSONObject()
            .put("id", taskId)
            .put("title", currentTask?.title.orEmpty())
            .put("phase", currentTask?.phase?.name.orEmpty())
            .put("progress", currentTask?.progress ?: 0)
            .put("steps", stepArray)

        val allowCrossTask = allowCrossTaskContextProvider()
        val recentArray = JSONArray()
        val currentSession = llm.session(taskId)
        val crossTasks = if (allowCrossTask && currentSession != null) {
            runCatching {
                llm.nonOfflineDeepSeekTasks(
                    limit = 6,
                    baseUrl = currentSession.baseUrl,
                    credentialFingerprint = currentSession.credentialFingerprint,
                )
            }
                .getOrDefault(emptyList())
                .filter { it.id != taskId && !it.isTestTask }
        } else {
            emptyList()
        }
        crossTasks.forEach { task ->
            recentArray.put(
                JSONObject()
                    .put("id", task.id)
                    .put("title", task.title)
                    .put("phase", task.phase.name)
                    .put("progress", task.progress)
                    .put("updatedAt", task.updatedAt),
            )
        }
        val result = JSONObject()
            .put("status", "ok")
            .put("scope", if (allowCrossTask) "current_task_and_non_offline_summaries" else "current_task_only")
            .put("crossTaskHistoryAllowed", allowCrossTask)
            .put("currentTask", currentTaskJson)
            .put("count", crossTasks.size)
            .put("recentTasks", recentArray)
            .put(
                "note",
                if (allowCrossTask) {
                    "已读取当前任务及用户允许的非离线 DeepSeek 任务摘要（不含原文与离线任务）。"
                } else {
                    "默认仅读取当前任务与步骤状态；跨任务历史与离线任务内容已隔离。"
                },
            )
            .toString()

        val step = repository.stepAt(taskId, 0)
        if (step != null && step.status != StepStatus.DONE && step.status != StepStatus.SKIPPED) {
            repository.markStepRunning(taskId, step.id)
            repository.completeStep(
                taskId = taskId,
                stepId = step.id,
                headline = "已检查任务上下文",
                detail = if (allowCrossTask) {
                    "DeepSeek 读取当前任务与 ${crossTasks.size} 条已授权非离线摘要。"
                } else {
                    "DeepSeek 仅读取当前任务范围上下文（已隔离其他任务与离线内容）。"
                },
                autoCompleteWhenAllDone = false,
            )
        }
        repository.logSystem(
            if (allowCrossTask) {
                "工具调用：inspect_workspace_context（当前任务 + ${crossTasks.size} 条非离线摘要）"
            } else {
                "工具调用：inspect_workspace_context（仅当前任务范围）"
            },
        )
        repository.appendChat(
            taskId,
            com.xiaod.agent.core.model.ChatRole.ASSISTANT,
            if (allowCrossTask) {
                "已检查当前任务与已授权的非离线摘要，继续规划。"
            } else {
                "已检查当前任务上下文（跨任务内容默认隔离），继续规划。"
            },
        )
        return result
    }

    private suspend fun executeExternalAndAppend(
        taskId: String,
        call: DeepSeekToolCall,
        confirmation: com.xiaod.agent.core.model.ConfirmationRequest,
    ): ExternalExecOutcome {
        val step = repository.externalStep(taskId) ?: run {
            failTask(taskId, "任务缺少外部动作步骤，无法执行工具。")
            return ExternalExecOutcome.FAILED
        }
        // P0-1：确认后执行同样从唯一严格解码对象取参，未知键/混用键一律拒绝执行。
        val decodedArgs = DeepSeekToolPolicy.decodeExternalActionArgs(
            runCatching { JSONObject(call.argumentsJson) }.getOrNull(),
        ) ?: run {
            repository.logSystem("外部动作（${call.id}）确认后参数校验未通过，拒绝执行。")
            return ExternalExecOutcome.FAILED
        }
        val args = decodedArgs.canonicalJson()
        val target = DeepSeekToolPolicy.targetOf(args)
        val content = DeepSeekToolPolicy.contentOf(args)
        val fingerprint = DeepSeekToolPolicy.fingerprintForExternalAction(taskId, call.id, decodedArgs)

        // 严格按「动作身份（call.id）+ 参数指纹」检查台账，不借用旧确认或前一次工具调用的成果。
        val existingByAction = repository.latestLedgerForAction(taskId, call.id)
        when (DeepSeekToolDecision.classifyLedgerForTool(
            ledgerStatus = existingByAction?.status,
            ledgerFingerprint = existingByAction?.actionFingerprint.orEmpty(),
            expectedFingerprint = fingerprint,
            hasToolResult = false,
        )) {
            LedgerToolAction.ProceedAppendResult -> {
                repository.completeStep(
                    taskId = taskId,
                    stepId = step.id,
                    headline = "外部动作已完成",
                    detail = "原台账显示动作 ${call.id} 已执行，直接回传原结果，跳过重复执行。",
                    autoCompleteWhenAllDone = false,
                )
                appendExternalToolResult(taskId, call, args)
                return ExternalExecOutcome.SUCCEEDED
            }

            LedgerToolAction.BlockAsUncertainForReview -> {
                repository.logSystem("动作 ${call.id} 台账结果未知，拒绝自动或借确认重放")
                return ExternalExecOutcome.UNCERTAIN
            }

            LedgerToolAction.FailTask -> {
                if (existingByAction?.status == LedgerStatus.FAILED) {
                    failTask(taskId, "动作 ${call.id} 上次执行失败，未重复执行。")
                } else {
                    repository.logSystem("动作参数与台账指纹不一致，拒绝复用旧台账结果")
                }
                return ExternalExecOutcome.FAILED
            }

            LedgerToolAction.RequestConfirmation -> Unit
        }

        val actionType = DeepSeekToolPolicy.actionType(args).name
        val reservation = try {
            repository.reserveExternalAction(
                taskId = taskId,
                stepId = step.id,
                confirmationId = confirmation.id,
                actionType = "DEEPSEEK_$actionType",
                actionId = call.id,
                toolCallId = call.id,
                actionTarget = target,
                actionContent = content,
                actionFingerprint = fingerprint,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            failTask(taskId, "写入 DeepSeek 执行台账失败：${redactSecrets(e.message.orEmpty())}")
            return ExternalExecOutcome.FAILED
        }
        val ledger = reservation.ledger ?: return ExternalExecOutcome.FAILED
        if (!reservation.created) {
            return when (ledger.status) {
                LedgerStatus.SUCCEEDED -> {
                    if (ledger.actionFingerprint.isNotBlank() && ledger.actionFingerprint != fingerprint) {
                        repository.logSystem("动作参数与台账指纹不一致，拒绝复用旧台账结果")
                        ExternalExecOutcome.FAILED
                    } else {
                        repository.completeStep(
                            taskId = taskId,
                            stepId = step.id,
                            headline = "外部动作已完成",
                            detail = "台账显示动作 ${call.id} 已执行，跳过重复回放。",
                            autoCompleteWhenAllDone = false,
                        )
                        appendExternalToolResult(taskId, call, args)
                        ExternalExecOutcome.SUCCEEDED
                    }
                }

                LedgerStatus.STARTED, LedgerStatus.UNKNOWN -> {
                    repository.logSystem("DeepSeek 外部工具 ${call.id} 结果未知，拒绝自动重放")
                    ExternalExecOutcome.UNCERTAIN
                }

                LedgerStatus.FAILED -> {
                    failTask(taskId, "DeepSeek 外部工具 ${call.id} 上次执行失败，未重复执行。")
                    ExternalExecOutcome.FAILED
                }
            }
        }

        return try {
            delay(externalDelayMs)
            val latest = repository.getTask(taskId)
            if (latest == null || latest.phase.isTerminal) {
                repository.markLedgerUnknown(ledger.id, "任务已结束，DeepSeek 外部动作结果未确认")
                return ExternalExecOutcome.FAILED
            }
            repository.markLedgerSucceeded(
                ledgerId = ledger.id,
                summary = "DeepSeek 外部工具已模拟执行：${call.name}",
            )
            // 注意：从这里开始外部动作已经算成功，后续收口失败也不能回写 FAILED。
            repository.completeStep(
                taskId = taskId,
                stepId = step.id,
                headline = "外部动作执行完成",
                detail = "DeepSeek 工具 ${call.name} 已执行一次，结果即将回传模型。",
                autoCompleteWhenAllDone = false,
            )
            appendExternalToolResult(taskId, call, args)
            repository.appendChat(
                taskId,
                com.xiaod.agent.core.model.ChatRole.ASSISTANT,
                "外部动作已执行一次（模拟），正在把结果交回 DeepSeek 生成总结。",
            )
            ExternalExecOutcome.SUCCEEDED
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                val ledgerNow = runCatching {
                    repository.latestLedgerForConfirmation(confirmation.id)
                }.getOrNull()
                if (ledgerNow?.status != LedgerStatus.SUCCEEDED) {
                    repository.markLedgerUnknown(
                        ledgerId = ledger.id,
                        summary = "执行器被取消，DeepSeek 外部动作结果未知",
                    )
                }
            }
            throw e
        } catch (e: Exception) {
            val ledgerNow = runCatching { repository.latestLedgerForConfirmation(confirmation.id) }.getOrNull()
            if (ledgerNow?.status == LedgerStatus.SUCCEEDED) {
                // 外部动作已成功，只差工具结果/步骤收口；保留现场，重启恢复会按 SUCCEEDED 安全续跑。
                repository.logSystem(
                    "外部动作已成功，但收口中断：${redactSecrets(e.message.orEmpty())}",
                )
            } else {
                repository.markLedgerFailed(
                    ledgerId = ledger.id,
                    summary = redactSecrets(e.message.orEmpty()),
                )
                failTask(taskId, "DeepSeek 外部工具执行失败：${redactSecrets(e.message.orEmpty())}")
            }
            ExternalExecOutcome.FAILED
        }
    }

    private suspend fun appendExternalToolResult(
        taskId: String,
        call: DeepSeekToolCall,
        args: JSONObject,
    ) {
        if (DeepSeekToolPolicy.isPhoneControl(call.name)) {
            // 手机操控工具永不生成 simulated=true 的结果，也绝不借用旧台账声称界面已操作。
            llm.appendToolResult(taskId, call.id, call.name, PhoneControlDispatchPolicy.nonReplayToolResultJson())
            return
        }
        val result = JSONObject()
            .put("status", "ok")
            .put("executed", true)
            .put("simulated", true)
            .put("action", args.optNonNullString("action"))
            .put("target", args.optNonNullString("target"))
            .put("content", args.optNonNullString("content"))
            .put("note", "外部动作已由本机模拟执行一次；不要重复调用。")
            .toString()
        llm.appendToolResult(taskId, call.id, call.name, result)
    }

    private fun isAccessibilityReady(): Boolean =
        runCatching { accessibilityReadyProvider() }.getOrDefault(false)

    /** 只读工具 `list_installed_apps`：按需查询动态目录并在消息尾部以 tool 结果回传，绝不污染静态前缀。 */
    private suspend fun executeListInstalledApps(
        taskId: String,
        call: DeepSeekToolCall,
    ): String {
        val query = runCatching { JSONObject(call.argumentsJson).optNonNullString("query").trim() }
            .getOrDefault("")
        val all = runCatching { installedAppsProvider() }.getOrDefault(emptyList())
        val resultJson = DeepSeekToolPolicy.listInstalledAppsResultJson(
            apps = all,
            query = query,
            maxItems = MAX_LIST_APPS_RESULT,
        )
        repository.logSystem(
            "工具调用：list_installed_apps（只读回传 ${JSONObject(resultJson).optInt("returned")} 个应用）",
        )
        return resultJson
    }

    /**
     * `operate_phone` 提议阶段：参数校验与无障碍前置检查 → 复用指纹/台账/一次性手动确认卡。
     * 无障碍未连接时不发确认卡、不预留台账，直接把开启指引以 tool 结果回传模型如实告知用户。
     */
    private suspend fun handleOperatePhoneProposalLocked(
        taskId: String,
        call: DeepSeekToolCall,
        index: Int,
        totalCalls: Int,
    ): PendingOutcome {
        val args = runCatching { JSONObject(call.argumentsJson) }.getOrNull()
        // P0-1：严格只解码 goal/app（拒绝 target/content 双字段错位与任何未知键），生卡/指纹/派发全部只用 decoded。
        val decoded = DeepSeekToolPolicy.decodeOperatePhoneArgs(args)
        val goal = decoded?.goal.orEmpty()
        val accessibilityReady = isAccessibilityReady()
        val proposalPre = PhoneControlDispatchPolicy.checkProposalPreconditions(
            accessibilityReady = accessibilityReady,
            goal = goal,
            parseError = decoded == null,
        )
        if (!proposalPre.proceedToConfirmationCard || decoded == null) {
            val early = proposalPre.earlyDecision ?: PhoneControlDecision(
                outcome = PhoneToolDecisionOutcome.DONE,
                cursorAction = PhoneControlCursorAction.ADVANCE,
                ledgerAction = PhoneControlLedgerAction.NONE,
                toolResultJson = PhoneControlDispatchPolicy.invalidArgumentsToolJson(),
            )
            early.toolResultJson?.let { llm.appendToolResult(taskId, call.id, call.name, it) }
            advance(taskId, index, totalCalls)
            if (!accessibilityReady && early.toolResultJson != PhoneControlDispatchPolicy.invalidArgumentsToolJson()) {
                repository.logSystem("主对话手机操控提议已拦截：无障碍未开启，0 确认卡 0 手势，已回传开启指引。")
            }
            return PendingOutcome.DONE
        }

        val step = repository.externalStep(taskId)
        if (step == null) {
            failTask(taskId, "任务缺少外部动作步骤，无法发起手机操控确认。")
            return PendingOutcome.FAILED
        }
        val canonicalArgs = decoded.canonicalJson()
        val target = decoded.target
        val content = decoded.content
        val fingerprint = DeepSeekToolPolicy.fingerprintForOperatePhone(taskId, call.id, decoded)

        val existingLedger = repository.latestLedgerForAction(taskId, call.id)
        when (DeepSeekToolDecision.classifyLedgerForTool(
            ledgerStatus = existingLedger?.status,
            ledgerFingerprint = existingLedger?.actionFingerprint.orEmpty(),
            expectedFingerprint = fingerprint,
            hasToolResult = false,
        )) {
            LedgerToolAction.ProceedAppendResult -> {
                appendExternalToolResult(taskId, call, canonicalArgs)
                advance(taskId, index, totalCalls)
                return PendingOutcome.DONE
            }

            LedgerToolAction.BlockAsUncertainForReview -> {
                if (!ensureUncertainConfirmation(taskId, call, canonicalArgs, step)) {
                    failTask(taskId, "手机操控动作 ${call.id} 结果未知且无法生成核对卡，已终止任务。")
                    return PendingOutcome.FAILED
                }
                return PendingOutcome.PAUSED
            }

            LedgerToolAction.FailTask -> {
                failTask(taskId, "手机操控动作（${call.id}）参数指纹或原台账状态不允许重放。")
                return PendingOutcome.FAILED
            }

            LedgerToolAction.RequestConfirmation -> Unit
        }

        val pending = repository.pendingConfirmation(taskId)
        if (pending != null &&
            pending.resolvedActionId == call.id &&
            pending.actionFingerprint == fingerprint
        ) {
            if (!repository.ensureTaskWaitingForConfirmation(taskId, pending.id)) {
                failTask(taskId, "复用手机操控确认卡状态已失效，已终止任务。")
                return PendingOutcome.FAILED
            }
            llm.setPendingConfirmation(taskId, pending.id)
            return PendingOutcome.PAUSED
        }

        val actionConf = repository.latestConfirmationForAction(taskId, call.id)
        val confirmed = actionConf?.takeIf {
            it.status == ConfirmationStatus.CONFIRMED && it.actionFingerprint == fingerprint
        }
        if (confirmed != null) {
            return executeOperatePhoneConfirmed(taskId, call, decoded, confirmed, index, totalCalls)
        }

        val request = repository.requestConfirmation(
            taskId = taskId,
            stepId = step.id,
            actionId = call.id,
            toolCallId = call.id,
            title = "手机操控 · 待手动确认",
            actionSummary = DeepSeekToolPolicy.confirmationSummary(canonicalArgs),
            detail = DeepSeekToolPolicy.confirmationDetail(canonicalArgs) +
                "\n说明：确认后移交真实无障碍手机操控流水线；页面内点击/输入/跨 App 仍会逐项按风险规则确认，敏感界面立即交还；干跑模式仅高亮预览不真点。",
            actionType = ConfirmationActionType.EXTERNAL_ACTION,
            actionTarget = target,
            actionContent = content,
            actionFingerprint = fingerprint,
        )
        if (request == null) {
            failTask(taskId, "无法为手机操控 ${call.id} 生成确认卡，已终止任务。")
            return PendingOutcome.FAILED
        }
        llm.setPendingConfirmation(taskId, request.id)
        repository.logSystem("DeepSeek 手机操控工具（${call.id}）已暂停，等待用户手动确认")
        return PendingOutcome.PAUSED
    }

    /**
     * `operate_phone` 手动确认后的真实派发：预留台账 → 调用真实编排器受管派发 → 据实写 SUCCEEDED（仅表示移交成功）或 FAILED。
     * 派发成功后立即补齐 tool 结果并清理剩余未执行游标（保持 LLM 历史工具对完整），DeepSeek 不再接管该任务的界面执行。
     */
    private suspend fun executeOperatePhoneConfirmed(
        taskId: String,
        call: DeepSeekToolCall,
        decoded: DeepSeekToolPolicy.OperatePhoneArgs,
        confirmation: com.xiaod.agent.core.model.ConfirmationRequest,
        index: Int,
        totalCalls: Int,
    ): PendingOutcome {
        // 纯决策门禁 1：无障碍不可用或 dispatcher 未装配时绝不预留台账、绝不调 dispatcher。
        val preCheck = PhoneControlDispatchPolicy.preCheckDispatch(
            accessibilityReady = isAccessibilityReady(),
            dispatcherAvailable = phoneControlDispatcher != null,
        )
        if (!preCheck.canReserveAndDispatch) {
            val early = preCheck.earlyDecision!!
            applyPhoneControlDecision(taskId, call, early, ledgerId = null, index = index, totalCalls = totalCalls)
            return toPendingOutcome(early.outcome)
        }

        // P0-1：唯一解码对象贯穿确认指纹、台账预留与真实派发，绝不读取另一组平行字段。
        val goal = decoded.goal
        val appQuery = decoded.appQuery
        val target = decoded.target
        val content = decoded.content
        val fingerprint = DeepSeekToolPolicy.fingerprintForOperatePhone(taskId, call.id, decoded)
        if (confirmation.actionFingerprint != fingerprint) {
            failTask(taskId, "确认卡指纹与当前解码参数不一致，已拒绝派发。")
            return PendingOutcome.FAILED
        }
        val stepId = confirmation.stepId ?: repository.externalStep(taskId)?.id.orEmpty()
        val reservation = try {
            repository.reserveExternalAction(
                taskId = taskId,
                stepId = stepId,
                confirmationId = confirmation.id,
                actionType = "DEEPSEEK_${ConfirmationActionType.EXTERNAL_ACTION.name}",
                actionId = call.id,
                toolCallId = call.id,
                actionTarget = target,
                actionContent = content,
                actionFingerprint = fingerprint,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            failTask(taskId, "写入手机操控执行台账失败：${redactSecrets(e.message.orEmpty())}")
            return PendingOutcome.FAILED
        }
        val ledger = reservation.ledger ?: run {
            failTask(taskId, "手机操控台账预留失败，已终止且未派发。")
            return PendingOutcome.FAILED
        }

        // 纯决策门禁 2：reservation.created == false 时 shouldInvokeDispatcher=false，绝不二次调用 dispatcher。
        val postReserve = PhoneControlDispatchPolicy.afterReservation(reservation.created)
        if (!postReserve.shouldInvokeDispatcher) {
            val early = postReserve.earlyDecision!!
            applyPhoneControlDecision(taskId, call, early, ledgerId = null, index = index, totalCalls = totalCalls)
            return toPendingOutcome(early.outcome)
        }

        val dispatcher = phoneControlDispatcher ?: return PendingOutcome.FAILED
        val dispatchResult: PhoneControlDispatchResult? = try {
            dispatcher(
                PhoneControlToolRequest(
                    taskId = taskId,
                    toolCallId = call.id,
                    goal = goal,
                    appQuery = appQuery,
                ),
            )
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                runCatching { repository.markLedgerUnknown(ledger.id, "phone_dispatch_cancelled") }
            }
            throw ce
        } catch (e: Exception) {
            val failDecision = PhoneControlDispatchPolicy.afterDispatch(
                result = null,
                failureLedgerSummary = "phone_dispatch_exception:${e.javaClass.simpleName}",
            )
            applyPhoneControlDecision(taskId, call, failDecision, ledger.id, index, totalCalls)
            return toPendingOutcome(failDecision.outcome)
        }

        val decision = PhoneControlDispatchPolicy.afterDispatch(dispatchResult)
        applyPhoneControlDecision(taskId, call, decision, ledger.id, index, totalCalls)
        return toPendingOutcome(decision.outcome)
    }

    /**
     * `PhoneControlDecision` 统一薄壳解释器（严格顺序）：
     * 先按 `ledgerAction` 落一次台账（若有 `ledgerId`）→ 再写 `toolResultJson` → 最后执行游标动作。
     * 因此 `CLEAR_PENDING` 必然排在 `appendToolResult(dispatched_to_cua)` 之后，配对完整且 DeepSeek 直接退出。
     */
    private suspend fun applyPhoneControlDecision(
        taskId: String,
        call: DeepSeekToolCall,
        decision: PhoneControlDecision,
        ledgerId: String?,
        index: Int,
        totalCalls: Int,
    ) {
        if (ledgerId != null) {
            when (decision.ledgerAction) {
                PhoneControlLedgerAction.NONE -> Unit
                PhoneControlLedgerAction.MARK_SUCCEEDED_HANDOFF ->
                    repository.markLedgerSucceeded(ledgerId, decision.ledgerSummary)
                PhoneControlLedgerAction.MARK_FAILED ->
                    repository.markLedgerFailed(ledgerId, decision.ledgerSummary)
            }
        }
        decision.toolResultJson?.let { llm.appendToolResult(taskId, call.id, call.name, it) }
        when (decision.cursorAction) {
            PhoneControlCursorAction.ADVANCE -> advance(taskId, index, totalCalls)
            PhoneControlCursorAction.CLEAR_PENDING -> llm.clearPendingTools(taskId)
            PhoneControlCursorAction.NONE -> Unit
        }
    }

    private fun toPendingOutcome(outcome: PhoneToolDecisionOutcome): PendingOutcome = when (outcome) {
        PhoneToolDecisionOutcome.DONE -> PendingOutcome.DONE
        PhoneToolDecisionOutcome.DELEGATED -> PendingOutcome.DELEGATED
        PhoneToolDecisionOutcome.FAILED -> PendingOutcome.FAILED
    }

    private suspend fun skipUnusedExternalStep(taskId: String) {
        val external = repository.externalStep(taskId) ?: return
        if (external.status == StepStatus.DONE || external.status == StepStatus.SKIPPED) return
        val ledger = repository.latestLedgerForStep(external.id)
        if (ledger?.status != LedgerStatus.SUCCEEDED) {
            repository.skipStep(taskId, external.id)
        }
    }

    private suspend fun maybeCompact(taskId: String, session: LlmSession) {
        val messages = llm.activeMessages(taskId)
        val plan = ContextCompactor.plan(messages) ?: return
        val old = messages.takeWhile { it.seq <= plan.cutoffSeq }
        val summary = if (old.isNotEmpty()) {
            summarizeWithOptionalModel(taskId, session, old)
        } else {
            plan.summary
        }
        if (llm.compact(taskId, plan.cutoffSeq, summary)) {
            repository.logSystem(
                "上下文压缩：${plan.compactedCount} 条旧消息折叠，保留 ${plan.retainedCount} 条近期消息",
            )
            repository.appendChat(
                taskId,
                com.xiaod.agent.core.model.ChatRole.ASSISTANT,
                "较早的 ${plan.compactedCount} 条对话已折叠为摘要；下一次请求标记为压缩后首轮。",
            )
        }
    }

    private fun isProviderMismatch(session: LlmSession, config: DeepSeekConfig): Boolean {
        if (session.baseUrl.trim().trimEnd('/') != config.normalizedBaseUrl) return true
        if (session.credentialFingerprint.isBlank()) return true
        return session.credentialFingerprint != config.credentialFingerprint
    }

    private suspend fun failProviderMismatch(taskId: String) {
        llm.clearPendingTools(taskId)
        failTask(
            taskId,
            "当前模型服务地址或 API 凭据已切换，为避免旧会话与原凭据被送往错误服务，已锁定并终止旧会话；请新建对话任务。",
        )
    }

    private suspend fun advance(taskId: String, index: Int, total: Int) {
        llm.setPendingToolIndex(taskId, index + 1, total)
    }

    private fun parseToolCalls(raw: String?): List<DeepSeekToolCall>? {
        if (raw.isNullOrBlank()) return null
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return null
        return buildList {
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val function = obj.optJSONObject("function") ?: continue
                val id = obj.optNonNullString("id")
                val name = function.optNonNullString("name")
                if (id.isBlank() || name.isBlank()) continue
                val rawArgs = function.optNonNullString("arguments", "{}")
                val validArgs = runCatching {
                    JSONObject(rawArgs)
                    rawArgs
                }.getOrElse {
                    """{"_parse_error":"invalid_arguments","raw":${JSONObject.quote(rawArgs.take(200))}}"""
                }
                add(
                    DeepSeekToolCall(
                        id = id,
                        name = name,
                        argumentsJson = validArgs,
                    ),
                )
            }
        }
    }

    private fun serializeToolCalls(calls: List<DeepSeekToolCall>): String {
        val array = JSONArray()
        calls.forEach { call ->
            array.put(
                JSONObject()
                    .put("id", call.id)
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", call.name)
                            .put("arguments", call.argumentsJson),
                    ),
            )
        }
        return array.toString()
    }

    private suspend fun failTask(taskId: String, message: String) {
        if (repository.getTask(taskId)?.phase?.isTerminal == true) return
        val safe = redactSecrets(message).take(300)
        repository.failTask(taskId, safe)
        repository.appendChat(
            taskId,
            com.xiaod.agent.core.model.ChatRole.ASSISTANT,
            "DeepSeek 调用失败：$safe",
        )
        repository.logSystem("DeepSeek 任务失败：$safe")
    }

    private enum class PendingOutcome { DONE, PAUSED, DELEGATED, FAILED }

    private enum class ExternalExecOutcome { SUCCEEDED, UNCERTAIN, FAILED }

    private companion object {
        const val MAX_ROUNDS = 8
        const val MAX_LIST_APPS_RESULT = 120
    }
}
