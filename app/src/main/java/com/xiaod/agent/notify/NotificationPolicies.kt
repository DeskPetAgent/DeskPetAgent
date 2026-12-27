package com.xiaod.agent.notify

import com.xiaod.agent.core.model.ConfirmationRequest
import com.xiaod.agent.core.model.TaskAction
import com.xiaod.agent.ui.ConfirmationTextGuard

/** 锁屏通知防盲确纯策略（无 Android 依赖，可直接 JVM 单测）。 */

const val MAX_INLINE_CONFIRM_CONTENT_CHARS = 80
const val MAX_INLINE_CONFIRM_COLLAPSED_TEXT_CHARS = 80

/**
 * P2-6 总开关：统一关闭通知栏内联「确认」，所有确认卡通知固定只留「看详情 / 拒绝 / 取消（急停）」。
 * 原因：折叠通知主文本（`setContentText`）在 AOSP/MIUI/HyperOS 默认单行 ellipsize，即便字符串长度 ≤80 且 `contains`
 * 完整目标/正文，肉眼仍可能只看到前半段省略号配「确认」盲批；确认统一回到小 D 完整卡面（配合 P1-2 回目标 App 自动核对执行闭环）。
 */
const val ENABLE_NOTIFICATION_INLINE_CONFIRM = false

/** 锁屏时绝不显示内联 CONFIRM 按钮，仅非锁屏且动作为 CONFIRM 才允许内联确认。 */
fun shouldShowInlineConfirm(isDeviceLocked: Boolean, action: TaskAction): Boolean =
    action == TaskAction.CONFIRM && !isDeviceLocked

/** 锁屏态通知栏 CONFIRM 纵深拒收：REJECT/CANCEL 不受限，方便锁屏收口。 */
fun shouldRejectNotificationConfirm(action: TaskAction, isKeyguardLocked: Boolean): Boolean =
    action == TaskAction.CONFIRM && isKeyguardLocked

/**
 * 折叠态通知主文本（与 `NotificationController` `setContentText` 完全同一来源）：
 * 用户未展开通知时第一眼看到的就是这串文字——判断「通知是否 100% 展示完整原文」必须审它，而不能只审展开详情。
 */
fun collapsedNotificationTextForConfirm(conf: ConfirmationRequest): String = when {
    conf.uncertainRecovery -> "中断前动作结果未知，请打开小 D 核对后再处理"
    conf.actionContent.length > MAX_INLINE_CONFIRM_CONTENT_CHARS ->
        "${conf.actionSummary.take(64)}…（内容较长，点「看详情」查看完整正文后再确认）"
    else -> conf.actionSummary
}

/**
 * P0-5 + P2-6 通知栏直批安全判定（UI 是否画内联「确认」按钮 + `TaskActionReceiver` 是否受理通知 CONFIRM 共用同一纯函数）：
 * - 当前 `ENABLE_NOTIFICATION_INLINE_CONFIRM == false`：**一律返回 false**，所有通知统一走「看详情 / 拒绝 / 取消」；
 * - 若未来重新开启内联确认（须先解决折叠单行 ellipsize 并固定紧凑模板实测），仍须同时满足：非锁屏、非 `uncertainRecovery`、
 *   `target`/`content` 非空白且 ≤80 字、无 Bidi/控制字符、折叠文本逐字包含完整 `target`+`content` 且不超单行安全长度。
 */
fun isNotificationInlineConfirmSafe(
    confirmation: ConfirmationRequest,
    collapsedNotificationText: String,
    isDeviceLocked: Boolean,
): Boolean {
    if (!ENABLE_NOTIFICATION_INLINE_CONFIRM) return false
    if (isDeviceLocked || confirmation.uncertainRecovery) return false
    val target = confirmation.actionTarget
    val content = confirmation.actionContent
    if (target.isBlank() || content.isBlank()) return false
    if (content.length > MAX_INLINE_CONFIRM_CONTENT_CHARS) return false
    if (target.length + content.length > MAX_INLINE_CONFIRM_CONTENT_CHARS) return false
    if (collapsedNotificationText.length > MAX_INLINE_CONFIRM_COLLAPSED_TEXT_CHARS) return false
    if (!collapsedNotificationText.contains(target) || !collapsedNotificationText.contains(content)) {
        return false
    }
    if (ConfirmationTextGuard.inspect(target, content, collapsedNotificationText).isSuspicious) {
        return false
    }
    return true
}
