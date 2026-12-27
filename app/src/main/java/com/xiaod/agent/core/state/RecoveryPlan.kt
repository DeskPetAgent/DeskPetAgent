package com.xiaod.agent.core.state

import com.xiaod.agent.core.model.ConfirmationRequest
import com.xiaod.agent.core.model.ConfirmationStatus
import com.xiaod.agent.core.model.ExecutionLedger
import com.xiaod.agent.core.model.LedgerStatus
import com.xiaod.agent.core.model.StepStatus
import com.xiaod.agent.core.model.TaskPhase

/**
 * 进程重启恢复的纯规划函数：
 * - 台账归属严格按「确认/动作身份」匹配，只有无确认归属的遗留场景才允许按 stepId 兜底；
 * - 终态捷径中未执行过的步骤标 SKIPPED 而非 DONE；
 * - 终态回复气泡写入前先判重，避免恢复后出现双气泡。
 */
object RecoveryPlan {

    /**
     * R2 P2-1：中断核对人工处置的纯分支裁决结果（生产 `TaskStateRepository.resolveUncertainAction` 直接消费，
     * 状态映射属性供纯 JVM 测试直接核验卡片/任务目标状态与返回值）。
     */
    enum class UncertainResolutionBranch(
        val appliedResult: Boolean,
        val targetCardStatus: ConfirmationStatus? = null,
        val targetTaskPhase: TaskPhase? = null,
        val markLedgerSucceeded: Boolean = false,
    ) {
        REJECT_SOURCE(false),
        REJECT_TASK_PHASE(false),
        REJECT_CARD_STATE(false),
        REJECT_NO_LEDGER(false),
        REJECT_NON_UNCERTAIN_LEDGER(false),
        APPLY_VERIFIED_SUCCEEDED(
            appliedResult = true,
            targetCardStatus = ConfirmationStatus.CONFIRMED,
            targetTaskPhase = TaskPhase.RUNNING_BACKGROUND,
            markLedgerSucceeded = true,
        ),
        APPLY_ABORT_CANCEL(
            appliedResult = true,
            targetCardStatus = ConfirmationStatus.REJECTED,
            targetTaskPhase = TaskPhase.REJECTED,
            markLedgerSucceeded = false,
        ),
    }

    data class UncertainResolutionInput(
        val verifiedSucceeded: Boolean,
        val sourceAllowsConfirmation: Boolean,
        val taskPhase: TaskPhase?,
        val confirmationExists: Boolean,
        val confirmationIsPending: Boolean,
        val confirmationIsActiveForTask: Boolean,
        val ledgerStatus: LedgerStatus?,
    )

    /**
     * 统一决定中断核对处置分支（纯 Kotlin，可 JVM 完整单测）：
     * - 「我已核实完成」（`verifiedSucceeded=true`）：要求手动来源、任务在等待确认/核对中、卡为当前 PENDING 卡，
     *   且关联台账存在且为 `STARTED/UNKNOWN` 未决态（台账已非未决或缺失一律拒绝返回 false）；
     * - 「中止并取消」（`verifiedSucceeded=false`）：只要求任务在核对相位且卡为当前 PENDING 卡——
     *   **即便关联台账已变为 `SUCCEEDED/FAILED` 非未决态（或台账缺失），也正常落入中止分支（卡 `REJECTED`、任务 `REJECTED`、
     *   不改写原台账、返回 `true`）**，消除让用户点「中止并取消」却提示「请点『中止并取消』」的自指死循环。
     */
    fun decideUncertainResolution(input: UncertainResolutionInput): UncertainResolutionBranch {
        if (input.verifiedSucceeded && !input.sourceAllowsConfirmation) {
            return UncertainResolutionBranch.REJECT_SOURCE
        }
        val phase = input.taskPhase ?: return UncertainResolutionBranch.REJECT_TASK_PHASE
        if (phase != TaskPhase.WAITING_CONFIRMATION && phase != TaskPhase.INTERRUPTED_VERIFYING) {
            return UncertainResolutionBranch.REJECT_TASK_PHASE
        }
        if (!input.confirmationExists || !input.confirmationIsPending || !input.confirmationIsActiveForTask) {
            return UncertainResolutionBranch.REJECT_CARD_STATE
        }
        val status = input.ledgerStatus
        if (status == null) {
            return if (input.verifiedSucceeded) {
                UncertainResolutionBranch.REJECT_NO_LEDGER
            } else {
                UncertainResolutionBranch.APPLY_ABORT_CANCEL
            }
        }
        if (input.verifiedSucceeded && !status.isUncertain) {
            return UncertainResolutionBranch.REJECT_NON_UNCERTAIN_LEDGER
        }
        return if (input.verifiedSucceeded) {
            UncertainResolutionBranch.APPLY_VERIFIED_SUCCEEDED
        } else {
            UncertainResolutionBranch.APPLY_ABORT_CANCEL
        }
    }

    fun selectLedgerForRecovery(
        ledgers: List<ExecutionLedger>,
        verificationConfirmation: ConfirmationRequest?,
        relevantStepId: String?,
    ): ExecutionLedger? {
        if (verificationConfirmation != null) {
            val actionId = verificationConfirmation.resolvedActionId
            return ledgers
                .filter { ledger ->
                    ledger.actionId == actionId ||
                        ledger.confirmationId == verificationConfirmation.id ||
                        (ledger.actionId.isBlank() && relevantStepId != null && ledger.stepId == relevantStepId)
                }
                .maxByOrNull { it.startedAt }
        }
        if (relevantStepId == null) return null
        return ledgers.filter { it.stepId == relevantStepId }.maxByOrNull { it.startedAt }
    }

    /**
     * P0-3：按任务直接扫描全部 `STARTED` / `UNKNOWN` 未决台账（与是否存在 PENDING 确认卡、步骤 `externalAction`
     * 是否为 true 完全无关）。直达 CUA 任务无 PENDING 卡且步骤 `externalAction=false` 时也能命中未决台账，
     * 交给 `InterruptionVerifier` 判 `RequireReconfirmation` 交回人工核对，绝不误判「动作尚未开始」自动续跑重放。
     */
    fun selectPendingLedgerForTask(ledgers: List<ExecutionLedger>): ExecutionLedger? =
        ledgers.filter { it.status.isUncertain }.maxByOrNull { it.startedAt }

    fun terminalStepStatus(current: StepStatus): StepStatus = when (current) {
        StepStatus.DONE, StepStatus.SKIPPED, StepStatus.FAILED -> current
        else -> StepStatus.SKIPPED
    }

    fun shouldAppendAssistantBubble(existingAssistantContents: List<String>, reply: String): Boolean {
        val normalized = reply.trim()
        if (normalized.isEmpty()) return false
        return existingAssistantContents.none { existing ->
            val text = existing.trim()
            text == normalized || (normalized.length >= 20 && text.contains(normalized.take(60)))
        }
    }
}
