package com.xiaod.agent.core.llm

import org.json.JSONObject

/** 纯决策输出的执行器收口结果（名称与 `DeepSeekAgentExecutor.PendingOutcome` 对应项一致）。 */
enum class PhoneToolDecisionOutcome { DONE, DELEGATED, FAILED }

/** 游标动作：推进单条游标 / 清空剩余待执行工具游标（移交退出） / 不动。 */
enum class PhoneControlCursorAction { ADVANCE, CLEAR_PENDING, NONE }

/** 台账动作：不写台账（未预留或拒绝预留）/ 写一次移交成功 / 写失败。 */
enum class PhoneControlLedgerAction { NONE, MARK_SUCCEEDED_HANDOFF, MARK_FAILED }

/** 薄壳统一解释执行的单条纯决策（纯数据 + JSON 字符串，无 Room/Android Context 依赖，可 JVM 单测）。 */
data class PhoneControlDecision(
    val outcome: PhoneToolDecisionOutcome,
    val cursorAction: PhoneControlCursorAction,
    val ledgerAction: PhoneControlLedgerAction,
    val toolResultJson: String? = null,
    val ledgerSummary: String = "",
)

data class PhoneProposalPreDecision(
    val proceedToConfirmationCard: Boolean,
    val earlyDecision: PhoneControlDecision? = null,
)

data class PhoneDispatchPreCheck(
    val canReserveAndDispatch: Boolean,
    val earlyDecision: PhoneControlDecision? = null,
)

data class PhonePostReservePlan(
    val shouldInvokeDispatcher: Boolean,
    val earlyDecision: PhoneControlDecision? = null,
)

/**
 * `operate_phone` 提议与确认派发状态机的纯决策核心（B3 微修）：
 *
 * `DeepSeekAgentExecutor` 只做 Room 台账 IO、tool 消息写入与游标推进薄壳；所有「是否挂确认卡、
 * 是否预留/写台账、是否允许调 dispatcher、写哪份 tool JSON、advance 还是 clearPendingTools、
 * 返回 DONE 还是 DELEGATED」均由本纯函数决定，可在无 Android Room 的 JVM 单测中直接验证。
 *
 * 不变量：
 * - 无障碍未开启（提议或派发任一时刻）：绝不挂确认卡、绝不预留台账、绝不调 dispatcher、绝不写 simulated=true；
 * - 已有同动作台账（`reservation.created == false`）：`shouldInvokeDispatcher=false`，绝不二次派发；
 * - 派发成功（`Dispatched`）：台账仅记一次「移交成功（非界面结果）」，工具结果 `executed=false, simulated=false`，
 *   游标 `CLEAR_PENDING`（先写本工具结果再清理同批未应答调用），结果 `DELEGATED` 让 DeepSeek 直接退出不 `startAfterConfirm`；
 * - 派发被拒或异常（`Rejected` / 异常）：台账写 `FAILED`，工具结果 `simulated=false`，游标 `ADVANCE`，结果 `DONE`（非 `DELEGATED`）。
 */
object PhoneControlDispatchPolicy {
    const val MAX_GOAL_CHARS = 2_000
    const val STATUS_DISPATCHED_TO_CUA = "dispatched_to_cua"

    fun accessibilityGuidanceMessage(): String =
        "无障碍服务尚未开启或未连接。请前往「空间与工具 → 手机操控」开启无障碍权限后再发起手机操控；本次未执行任何手机手势。"

    fun accessibilityGuidanceToolJson(): String = JSONObject()
        .put("status", "accessibility_not_enabled")
        .put("executed", false)
        .put("simulated", false)
        .put("message", accessibilityGuidanceMessage())
        .put("instruction", "请直接告知用户前往「空间与工具 → 手机操控」开启无障碍权限，不要改用模拟工具假写成功。")
        .toString()

    fun invalidArgumentsToolJson(): String =
        """{"status":"invalid_arguments","simulated":false,"message":"operate_phone 需要非空 goal（不超过 2000 字）与字符串 app（可空）。"}"""

    fun nonReplayToolResultJson(): String = JSONObject()
        .put("status", "not_replayed")
        .put("executed", false)
        .put("simulated", false)
        .put("note", "该手机操控请求已有台账或历史派发记录，未重复派发；具体结果以手机操控流水线实际汇报为准。")
        .toString()

    /** 提议阶段前置门禁：决定能否进入指纹/台账比对与确认卡创建。 */
    fun checkProposalPreconditions(
        accessibilityReady: Boolean,
        goal: String,
        parseError: Boolean = false,
    ): PhoneProposalPreDecision {
        if (parseError || goal.isBlank() || goal.trim().length > MAX_GOAL_CHARS) {
            return PhoneProposalPreDecision(
                proceedToConfirmationCard = false,
                earlyDecision = PhoneControlDecision(
                    outcome = PhoneToolDecisionOutcome.DONE,
                    cursorAction = PhoneControlCursorAction.ADVANCE,
                    ledgerAction = PhoneControlLedgerAction.NONE,
                    toolResultJson = invalidArgumentsToolJson(),
                ),
            )
        }
        if (!accessibilityReady) {
            return PhoneProposalPreDecision(
                proceedToConfirmationCard = false,
                earlyDecision = PhoneControlDecision(
                    outcome = PhoneToolDecisionOutcome.DONE,
                    cursorAction = PhoneControlCursorAction.ADVANCE,
                    ledgerAction = PhoneControlLedgerAction.NONE,
                    toolResultJson = accessibilityGuidanceToolJson(),
                ),
            )
        }
        return PhoneProposalPreDecision(proceedToConfirmationCard = true, earlyDecision = null)
    }

    /** 确认后、预留台账前的门禁：只有 `canReserveAndDispatch == true` 时薄壳才允许预留台账并调用 dispatcher。 */
    fun preCheckDispatch(
        accessibilityReady: Boolean,
        dispatcherAvailable: Boolean,
    ): PhoneDispatchPreCheck {
        if (!accessibilityReady) {
            return PhoneDispatchPreCheck(
                canReserveAndDispatch = false,
                earlyDecision = PhoneControlDecision(
                    outcome = PhoneToolDecisionOutcome.DONE,
                    cursorAction = PhoneControlCursorAction.ADVANCE,
                    ledgerAction = PhoneControlLedgerAction.NONE,
                    toolResultJson = accessibilityGuidanceToolJson(),
                ),
            )
        }
        if (!dispatcherAvailable) {
            return PhoneDispatchPreCheck(
                canReserveAndDispatch = false,
                earlyDecision = PhoneControlDecision(
                    outcome = PhoneToolDecisionOutcome.DONE,
                    cursorAction = PhoneControlCursorAction.ADVANCE,
                    ledgerAction = PhoneControlLedgerAction.NONE,
                    toolResultJson = JSONObject()
                        .put("status", "dispatcher_unavailable")
                        .put("executed", false)
                        .put("simulated", false)
                        .put("message", "手机操控流水线未装配，未执行任何操作。")
                        .toString(),
                ),
            )
        }
        return PhoneDispatchPreCheck(canReserveAndDispatch = true, earlyDecision = null)
    }

    /** 预留结果判定：`ledgerCreated == false` 时绝不二次派发。 */
    fun afterReservation(ledgerCreated: Boolean): PhonePostReservePlan {
        if (!ledgerCreated) {
            return PhonePostReservePlan(
                shouldInvokeDispatcher = false,
                earlyDecision = PhoneControlDecision(
                    outcome = PhoneToolDecisionOutcome.DONE,
                    cursorAction = PhoneControlCursorAction.ADVANCE,
                    ledgerAction = PhoneControlLedgerAction.NONE,
                    toolResultJson = JSONObject()
                        .put("status", "ledger_already_exists")
                        .put("executed", false)
                        .put("simulated", false)
                        .put("note", "该手机操控已有台账记录，拒绝重复派发；请勿向用户宣称本次又重新执行。")
                        .toString(),
                ),
            )
        }
        return PhonePostReservePlan(shouldInvokeDispatcher = true)
    }

    /** dispatcher 返回结果或抛异常后的收口决策（纯函数，直接决定薄壳 IO 与游标动作）。 */
    fun afterDispatch(
        result: PhoneControlDispatchResult?,
        failureLedgerSummary: String? = null,
    ): PhoneControlDecision = when (result) {
        is PhoneControlDispatchResult.Dispatched -> PhoneControlDecision(
            outcome = PhoneToolDecisionOutcome.DELEGATED,
            cursorAction = PhoneControlCursorAction.CLEAR_PENDING,
            ledgerAction = PhoneControlLedgerAction.MARK_SUCCEEDED_HANDOFF,
            ledgerSummary = "手机操控移交台账（非界面结果）：${result.summary.take(200)}",
            toolResultJson = JSONObject()
                .put("status", STATUS_DISPATCHED_TO_CUA)
                .put("executed", false)
                .put("simulated", false)
                .put("handedOff", true)
                .put("message", result.summary)
                .put("note", "真实手机操控流水线已接管本任务；后续界面动作由其按 R1 手动确认/R2 交还执行并直接汇报，请勿宣称具体操作已完成。")
                .toString(),
        )

        is PhoneControlDispatchResult.Rejected -> {
            val safeMessage = if (result.code == "accessibility_not_enabled") {
                accessibilityGuidanceMessage()
            } else {
                result.userMessage.ifBlank { "手机操控未能启动，未执行任何手势。" }
            }
            PhoneControlDecision(
                outcome = PhoneToolDecisionOutcome.DONE,
                cursorAction = PhoneControlCursorAction.ADVANCE,
                ledgerAction = PhoneControlLedgerAction.MARK_FAILED,
                ledgerSummary = result.code.ifBlank { "dispatch_rejected" },
                toolResultJson = JSONObject()
                    .put("status", result.code.ifBlank { "dispatch_rejected" })
                    .put("executed", false)
                    .put("simulated", false)
                    .put("message", safeMessage)
                    .toString(),
            )
        }

        null -> PhoneControlDecision(
            outcome = PhoneToolDecisionOutcome.DONE,
            cursorAction = PhoneControlCursorAction.ADVANCE,
            ledgerAction = PhoneControlLedgerAction.MARK_FAILED,
            ledgerSummary = failureLedgerSummary ?: "phone_dispatch_exception",
            toolResultJson = JSONObject()
                .put("status", "dispatch_exception")
                .put("executed", false)
                .put("simulated", false)
                .put("message", "手机操控派发异常，未假写成功。")
                .toString(),
        )
    }
}
