package com.xiaod.agent.core.llm

import com.xiaod.agent.core.model.LedgerStatus
import com.xiaod.agent.core.model.TaskPhase

enum class LedgerToolAction {
    ProceedAppendResult,
    RequestConfirmation,
    BlockAsUncertainForReview,
    FailTask,
}

enum class PostToolDisposition {
    StopTerminal,
    ContinueNextTool,
    EnterWaitingConfirmation,
    EnterUncertainVerification,
    FailTask,
}

/**
 * DeepSeek 工具/台账纯决策表：
 * - 已有 tool 结果 → 直接续跑（ProceedAppendResult）；
 * - 无台账 → 请求确认；
 * - SUCCEEDED 且指纹一致（或旧台账空指纹）→ 复用原结果；指纹冲突 → 拒绝重放并失败；
 * - STARTED/UNKNOWN → 交回人工核对（绝不抹掉防重保护）；
 * - FAILED → 终止任务不重放。
 */
object DeepSeekToolDecision {

    fun classifyLedgerForTool(
        ledgerStatus: LedgerStatus?,
        ledgerFingerprint: String,
        expectedFingerprint: String,
        hasToolResult: Boolean,
    ): LedgerToolAction {
        if (hasToolResult) return LedgerToolAction.ProceedAppendResult
        return when (ledgerStatus) {
            null -> LedgerToolAction.RequestConfirmation
            LedgerStatus.SUCCEEDED -> {
                if (ledgerFingerprint.isBlank() || ledgerFingerprint == expectedFingerprint) {
                    LedgerToolAction.ProceedAppendResult
                } else {
                    LedgerToolAction.FailTask
                }
            }

            LedgerStatus.STARTED, LedgerStatus.UNKNOWN -> LedgerToolAction.BlockAsUncertainForReview
            LedgerStatus.FAILED -> LedgerToolAction.FailTask
        }
    }

    /**
     * 非终态任务下任何组合都不能落到「无动作静默退出」：
     * 结果只可能是 续跑下一工具 / 待确认 / 待核对 / 失败。
     */
    fun decidePostToolDisposition(
        taskIsTerminal: Boolean,
        isUncertainLedger: Boolean,
        failed: Boolean,
        executed: Boolean,
        hasPendingConfirmation: Boolean,
    ): PostToolDisposition = when {
        taskIsTerminal -> PostToolDisposition.StopTerminal
        isUncertainLedger -> PostToolDisposition.EnterUncertainVerification
        failed -> PostToolDisposition.FailTask
        executed && hasPendingConfirmation -> PostToolDisposition.EnterWaitingConfirmation
        executed -> PostToolDisposition.ContinueNextTool
        hasPendingConfirmation -> PostToolDisposition.EnterWaitingConfirmation
        else -> PostToolDisposition.FailTask
    }

    /** 只有已进入待确认或待核对态，才允许 loop 以 PAUSED 合法停驻。 */
    fun isConfirmPausePhase(phase: TaskPhase): Boolean =
        phase == TaskPhase.WAITING_CONFIRMATION || phase == TaskPhase.INTERRUPTED_VERIFYING
}
