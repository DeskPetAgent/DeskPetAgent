package com.xiaod.agent.core.engine

import com.xiaod.agent.core.model.ConfirmationRequest
import com.xiaod.agent.core.model.LedgerStatus
import com.xiaod.agent.core.model.TaskPhase
import com.xiaod.agent.core.state.TaskStateRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 模拟 Agent 后台执行器。
 *
 * 每一步都先落库再推进；外部动作执行前先写 execution_ledger（STARTED），
 * 成功后才写 SUCCEEDED。进程若在中间被杀，重启恢复会看到 STARTED 并
 * 交回用户二次确认，而不是自动重放。
 */
class SimulatedAgentExecutor(
    private val repository: TaskStateRepository,
    private val scope: CoroutineScope,
    private val stepDelayMs: Long = 1_200,
    private val externalDelayMs: Long = 2_600,
) {
    private var job: Job? = null
    private var externalJob: Job? = null
    private var runningTaskId: String? = null

    @Synchronized
    fun start(taskId: String) {
        if (runningTaskId == taskId && (job?.isActive == true || externalJob?.isActive == true)) return
        job?.cancel()
        externalJob?.cancel()
        runningTaskId = taskId
        launchLoop(taskId)
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
        externalJob?.cancel()
        externalJob = null
        runningTaskId = null
    }

    @Synchronized
    fun isRunning(taskId: String): Boolean =
        runningTaskId == taskId && (job?.isActive == true || externalJob?.isActive == true)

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

    private suspend fun clearLoopIfSame(taskId: String) {
        val myJob = currentCoroutineContext()[Job]
        synchronized(this) {
            if (job === myJob) {
                job = null
                if (externalJob?.isActive != true && runningTaskId == taskId) runningTaskId = null
            }
        }
    }

    private suspend fun clearExternalIfSame(taskId: String) {
        val myJob = currentCoroutineContext()[Job]
        synchronized(this) {
            if (externalJob === myJob) {
                externalJob = null
                if (job?.isActive != true && runningTaskId == taskId) runningTaskId = null
            }
        }
    }

    /**
     * 启动一次已确认的外部动作。同步占住 runningTaskId 与 externalJob，
     * 防止 FGS 启动回调（ensureExecution -> start）在动作执行途中并行起另一个 runLoop。
     */
    @Synchronized
    fun launchConfirmedAction(taskId: String, confirmation: ConfirmationRequest): Job {
        job?.cancel()
        job = null
        externalJob?.cancel()
        runningTaskId = taskId
        val launched = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val ok = executeConfirmedAction(taskId, confirmation)
                val task = repository.getTask(taskId)
                if (ok) {
                    if (task != null && (task.phase.isBusy || task.phase == TaskPhase.RUNNING_BACKGROUND)) {
                        startAfterExternal(taskId)
                    }
                } else if (task != null && !task.phase.isTerminal) {
                    // 收敛：确认动作未成功且任务非终态时绝不静默退出。
                    val ledger = repository.latestLedgerForConfirmation(confirmation.id)
                        ?: repository.latestLedgerForAction(taskId, confirmation.resolvedActionId)
                    if (ledger?.status?.isUncertain == true) {
                        val step = confirmation.stepId?.let { repository.getStep(it) }
                        repository.requestConfirmation(
                            taskId = taskId,
                            stepId = step?.id,
                            actionId = confirmation.resolvedActionId,
                            toolCallId = confirmation.toolCallId,
                            title = "中断核对：动作结果未知",
                            actionSummary = confirmation.actionSummary,
                            detail = confirmation.detail +
                                "\n原动作身份（${confirmation.resolvedActionId}）已写入防重台账，请先手工核实或取消。",
                            actionType = confirmation.actionType,
                            actionTarget = confirmation.actionTarget,
                            actionContent = confirmation.actionContent,
                            actionFingerprint = confirmation.actionFingerprint,
                            uncertainRecovery = true,
                        )
                    } else if (task.phase != TaskPhase.WAITING_CONFIRMATION) {
                        repository.failTask(taskId, "外部动作未完成，任务已终止。")
                    }
                }
            } finally {
                clearExternalIfSame(taskId)
            }
        }
        externalJob = launched
        launched.start()
        return launched
    }

    @Synchronized
    private fun startAfterExternal(taskId: String) {
        externalJob = null
        if (runningTaskId == taskId && job?.isActive == true) return
        job?.cancel()
        runningTaskId = taskId
        launchLoop(taskId)
    }

    suspend fun executeConfirmedAction(
        taskId: String,
        confirmation: ConfirmationRequest,
    ): Boolean {
        val step = confirmation.stepId?.let { repository.getStep(it) } ?: run {
            repository.logSystem("确认缺少步骤信息，已停止外部动作")
            return false
        }
        val taskBefore = repository.getTask(taskId)
        if (taskBefore == null || taskBefore.phase.isTerminal) {
            repository.logSystem("任务已结束，拒绝执行外部动作")
            return false
        }
        val reservation = try {
            repository.reserveExternalAction(
                taskId = taskId,
                stepId = step.id,
                confirmationId = confirmation.id,
                actionType = step.actionType.name,
                actionId = confirmation.resolvedActionId,
                toolCallId = confirmation.toolCallId,
                actionTarget = confirmation.actionTarget,
                actionContent = confirmation.actionContent,
                actionFingerprint = confirmation.actionFingerprint,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            repository.failTask(taskId, "写入执行台账失败，已停止外部动作：${e.message}")
            return false
        }
        val ledger = reservation.ledger ?: return false
        if (!reservation.created) {
            return when (ledger.status) {
                LedgerStatus.SUCCEEDED -> {
                    repository.completeStep(
                        taskId = taskId,
                        stepId = step.id,
                        headline = "外部动作已完成",
                        detail = "台账显示该动作已执行，安全跳过重复执行。",
                    )
                    true
                }

                LedgerStatus.STARTED, LedgerStatus.UNKNOWN -> {
                    repository.logSystem("幂等台账显示外部动作结果未知，拒绝自动重放")
                    false
                }

                LedgerStatus.FAILED -> {
                    repository.failTask(taskId, "台账显示该外部动作曾失败，未重复执行。")
                    false
                }
            }
        }

        return try {
            delay(externalDelayMs)
            val latest = repository.getTask(taskId)
            if (latest == null || latest.phase.isTerminal) {
                repository.markLedgerUnknown(
                    ledgerId = ledger.id,
                    summary = "任务已结束，外部动作结果未确认",
                )
                return false
            }
            repository.markLedgerSucceeded(
                ledgerId = ledger.id,
                summary = "已模拟完成：${step.actionSummary ?: step.detail}",
            )
            repository.completeStep(
                taskId = taskId,
                stepId = step.id,
                headline = "外部动作完成",
                detail = "「${step.title}」已完成，继续后续步骤。",
            )
            true
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                val ledgerNow = runCatching { repository.latestLedgerForConfirmation(confirmation.id) }.getOrNull()
                if (ledgerNow?.status != LedgerStatus.SUCCEEDED) {
                    repository.markLedgerUnknown(
                        ledgerId = ledger.id,
                        summary = "执行器被取消，外部动作结果未知",
                    )
                }
            }
            throw e
        } catch (e: Exception) {
            val ledgerNow = runCatching { repository.latestLedgerForConfirmation(confirmation.id) }.getOrNull()
            if (ledgerNow?.status == LedgerStatus.SUCCEEDED) {
                repository.logSystem("外部动作已成功，但收口中断：${e.message ?: e.javaClass.simpleName}")
            } else {
                repository.markLedgerFailed(
                    ledgerId = ledger.id,
                    summary = e.message ?: e.javaClass.simpleName,
                )
                repository.failTask(taskId, "外部动作失败：${e.message ?: e.javaClass.simpleName}")
            }
            false
        }
    }

    private suspend fun runLoop(taskId: String) {
        while (currentCoroutineContext().isActive) {
            val task = repository.getTask(taskId) ?: return
            when (task.phase) {
                TaskPhase.CREATED -> {
                    repository.markPlanning(taskId)
                    delay(450)
                }

                TaskPhase.PLANNING -> {
                    delay(stepDelayMs)
                    repository.markBackgroundRunning(
                        taskId = taskId,
                        headline = "开始后台执行",
                        detail = "小 D 会在后台逐步完成可在本机处理的步骤。",
                    )
                }

                TaskPhase.RUNNING_BACKGROUND -> {
                    val next = repository.nextActionableStep(taskId)
                    if (next == null) {
                        repository.completeTask(
                            taskId = taskId,
                            detail = "全部步骤已完成，结果已整理并持久化。",
                        )
                        return
                    }
                    if (next.externalAction) {
                        val existingLedger = repository.latestLedgerForAction(taskId, next.id)
                        if (existingLedger != null) {
                            when (existingLedger.status) {
                                LedgerStatus.SUCCEEDED -> {
                                    repository.completeStep(
                                        taskId = taskId,
                                        stepId = next.id,
                                        headline = "外部动作已完成",
                                        detail = "原台账已完成，直接补齐步骤，不重放。",
                                    )
                                    continue
                                }

                                LedgerStatus.STARTED, LedgerStatus.UNKNOWN -> {
                                    val (target, content) = extractTargetAndContent(next.actionDetail, next.actionSummary)
                                    repository.requestConfirmation(
                                        taskId = taskId,
                                        stepId = next.id,
                                        actionId = next.id,
                                        title = "中断核对：动作结果未知",
                                        actionSummary = next.actionSummary ?: next.detail,
                                        detail = next.actionDetail ?: next.detail,
                                        actionType = next.actionType,
                                        actionTarget = target,
                                        actionContent = content,
                                        uncertainRecovery = true,
                                    )
                                    return
                                }

                                LedgerStatus.FAILED -> {
                                    repository.failTask(taskId, "原外部动作曾执行失败，未重复执行。")
                                    return
                                }
                            }
                        }
                        val confirmed = repository.latestConfirmationForAction(taskId, next.id)
                            ?: repository.latestConfirmationForStep(next.id)
                        if (confirmed?.status == com.xiaod.agent.core.model.ConfirmationStatus.CONFIRMED &&
                            confirmed.resolvedActionId == next.id
                        ) {
                            // 进程在确认后、台账写入前中断：用户已确认，可安全执行一次。
                            if (executeConfirmedAction(taskId, confirmed)) {
                                continue
                            } else {
                                return
                            }
                        } else {
                            val (target, content) = extractTargetAndContent(next.actionDetail, next.actionSummary)
                            repository.requestConfirmation(
                                taskId = taskId,
                                stepId = next.id,
                                actionId = next.id,
                                title = "外部动作需要确认",
                                actionSummary = next.actionSummary ?: next.detail,
                                detail = next.actionDetail ?: next.detail,
                                actionType = next.actionType,
                                actionTarget = target,
                                actionContent = content,
                            )
                        }
                        return
                    }
                    repository.markStepRunning(taskId, next.id)
                    delay(stepDelayMs)
                    repository.completeStep(
                        taskId = taskId,
                        stepId = next.id,
                        headline = "正在执行：${next.title}",
                        detail = "步骤 ${next.index + 1}/${task.stepCount} 完成，继续下一步。",
                    )
                }

                TaskPhase.WAITING_CONFIRMATION,
                TaskPhase.INTERRUPTED_VERIFYING,
                -> return

                else -> return
            }
        }
    }

    private fun extractTargetAndContent(detail: String?, summary: String?): Pair<String, String> {
        val lines = detail.orEmpty().lines()
        val target = lines.firstOrNull { it.startsWith("目标：") }
            ?.removePrefix("目标：")?.trim().orEmpty()
            .ifBlank { summary.orEmpty() }
        val content = lines.firstOrNull { it.startsWith("正文：") }
            ?.removePrefix("正文：")?.trim().orEmpty()
        return target to content
    }
}
