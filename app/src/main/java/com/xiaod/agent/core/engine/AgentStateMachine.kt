package com.xiaod.agent.core.engine

import com.xiaod.agent.core.model.ActionSource
import com.xiaod.agent.core.model.ConfirmationRequest
import com.xiaod.agent.core.model.ConfirmationStatus
import com.xiaod.agent.core.model.ExecutionLedger
import com.xiaod.agent.core.model.LedgerStatus
import com.xiaod.agent.core.model.StepStatus
import com.xiaod.agent.core.model.TaskAction
import com.xiaod.agent.core.model.TaskPhase
import com.xiaod.agent.core.model.TaskRecord
import com.xiaod.agent.core.model.TaskStep

/**
 * 纯 Kotlin 的状态机判定，不依赖 Android / Room，方便做幂等与中断恢复单测。
 *
 * 真正的唯一性还由 Room 的 execution_ledger.idempotencyKey 唯一索引兜底。
 */
enum class ConfirmationDecision {
    ALLOW,
    TASK_MISMATCH,
    CONFIRMATION_MISMATCH,
    ACTION_FINGERPRINT_MISMATCH,
    ALREADY_RESOLVED,
    WRONG_PHASE,
    LEDGER_ALREADY_EXISTS,
    UNCERTAIN_LEDGER_BLOCKED,
    VOICE_CONFIRM_FORBIDDEN,
}

object AgentStateMachine {

    fun decideConfirmation(
        task: TaskRecord,
        confirmation: ConfirmationRequest?,
        action: TaskAction,
        ledger: ExecutionLedger?,
        expectedFingerprint: String? = null,
        source: ActionSource,
    ): ConfirmationDecision {
        if (action == TaskAction.CONFIRM && !source.allowsConfirmation) {
            return ConfirmationDecision.VOICE_CONFIRM_FORBIDDEN
        }
        if (confirmation == null) return ConfirmationDecision.CONFIRMATION_MISMATCH
        if (confirmation.taskId != task.id) return ConfirmationDecision.TASK_MISMATCH
        if (task.activeConfirmationId != confirmation.id) return ConfirmationDecision.CONFIRMATION_MISMATCH
        if (confirmation.status != ConfirmationStatus.PENDING) return ConfirmationDecision.ALREADY_RESOLVED
        if (task.phase != TaskPhase.WAITING_CONFIRMATION) return ConfirmationDecision.WRONG_PHASE
        // 纵深防御：中断核对卡（uncertainRecovery）与旧版 legacy 指纹卡无论台账是否为空都不允许普通 CONFIRM；
        // 只能走人工核实/中止路径。REJECT / CANCEL 不拦截。
        if (action == TaskAction.CONFIRM &&
            (confirmation.uncertainRecovery || confirmation.actionFingerprint.startsWith("legacy:"))
        ) {
            return ConfirmationDecision.UNCERTAIN_LEDGER_BLOCKED
        }
        if (action == TaskAction.CONFIRM && ledger != null) {
            return if (ledger.status.isUncertain) {
                ConfirmationDecision.UNCERTAIN_LEDGER_BLOCKED
            } else {
                ConfirmationDecision.LEDGER_ALREADY_EXISTS
            }
        }
        if (action == TaskAction.CONFIRM) {
            if (confirmation.actionFingerprint.isBlank() ||
                expectedFingerprint.isNullOrBlank() ||
                expectedFingerprint != confirmation.actionFingerprint
            ) {
                return ConfirmationDecision.ACTION_FINGERPRINT_MISMATCH
            }
        } else if (!expectedFingerprint.isNullOrBlank() &&
            confirmation.actionFingerprint.isNotBlank() &&
            expectedFingerprint != confirmation.actionFingerprint
        ) {
            return ConfirmationDecision.ACTION_FINGERPRINT_MISMATCH
        }
        return ConfirmationDecision.ALLOW
    }

    fun phaseAfter(action: TaskAction): TaskPhase = when (action) {
        TaskAction.CONFIRM -> TaskPhase.RUNNING_BACKGROUND
        TaskAction.REJECT -> TaskPhase.REJECTED
        TaskAction.CANCEL -> TaskPhase.CANCELLED
    }

    fun progressForSteps(total: Int, completed: Int): Int {
        if (total <= 0) return 0
        return ((completed.toFloat() / total.toFloat()) * 100f).toInt().coerceIn(0, 100)
    }
}

/** 重启恢复时的核对结论；只描述决策，不在这里执行任何动作。 */
sealed interface RecoveryDecision {
    data class Resume(val reason: String) : RecoveryDecision

    /** 外部动作可能已发生，必须交回用户二次确认，绝不能自动重放。 */
    data class RequireReconfirmation(
        val reason: String,
        val uncertainLedger: ExecutionLedger?,
    ) : RecoveryDecision

    /** 用户在中断前本来就在等待确认，且台账证明外部动作尚未开始。 */
    data class KeepWaiting(val reason: String) : RecoveryDecision

    data class Fail(val reason: String) : RecoveryDecision

    data object NoTask : RecoveryDecision
}

object InterruptionVerifier {

    /**
     * 进程被杀后先进入 INTERRUPTED_VERIFYING，再用本方法核对：
     * - 台账 STARTED/UNKNOWN：结果未知，要求用户重新确认（新 confirmationId）；
     * - 台账 SUCCEEDED：外部动作已完成，可安全续跑；
     * - 台账 FAILED：停止任务，避免假装成功；
     * - 没有台账：外部动作尚未开始，可安全续跑/继续等待。
     */
    fun verify(
        task: TaskRecord,
        steps: List<TaskStep>,
        activeConfirmation: ConfirmationRequest?,
        ledger: ExecutionLedger?,
    ): RecoveryDecision {
        if (task.phase.isTerminal) return RecoveryDecision.NoTask

        if (ledger != null) {
            return when (ledger.status) {
                LedgerStatus.SUCCEEDED -> RecoveryDecision.Resume("核对台账：外部动作已完成，安全续跑后续步骤")
                LedgerStatus.STARTED,
                LedgerStatus.UNKNOWN,
                -> RecoveryDecision.RequireReconfirmation(
                    reason = "核对台账：上次外部动作结果未知，已交回你二次确认；小 D 不会自动重放。",
                    uncertainLedger = ledger,
                )

                LedgerStatus.FAILED -> RecoveryDecision.Fail("核对台账：外部动作执行失败，任务已停止。")
            }
        }

        val hasExternalStep = steps.any {
            it.externalAction && it.status != StepStatus.DONE && it.status != StepStatus.SKIPPED
        }
        val hasWaitingExternalStep = steps.any {
            it.externalAction && it.status == StepStatus.WAITING_CONFIRMATION
        }

        if (task.phase == TaskPhase.WAITING_CONFIRMATION ||
            task.phase == TaskPhase.INTERRUPTED_VERIFYING
        ) {
            if (activeConfirmation?.isPending == true) {
                return RecoveryDecision.KeepWaiting("核对台账：外部动作尚未开始，保留原确认等待你处理")
            }
            if (hasWaitingExternalStep) {
                return RecoveryDecision.RequireReconfirmation(
                    reason = "核对台账：确认记录缺失，已重新请求你确认，不会自动执行。",
                    uncertainLedger = null,
                )
            }
        }

        return if (hasExternalStep) {
            RecoveryDecision.Resume("核对台账：外部动作尚未开始，可安全续跑")
        } else {
            RecoveryDecision.Resume("核对台账：无外部动作待执行，可安全续跑")
        }
    }
}

/** 单测与内存兜底使用的幂等闸门；生产环境由 Room 唯一索引保证。 */
class IdempotencyLedgerGate(initialKeys: Set<String> = emptySet()) {
    private val keys = initialKeys.toMutableSet()

    @Synchronized
    fun tryReserve(idempotencyKey: String): Boolean = keys.add(idempotencyKey)

    @Synchronized
    fun contains(idempotencyKey: String): Boolean = idempotencyKey in keys

    @Synchronized
    fun snapshot(): Set<String> = keys.toSet()
}
