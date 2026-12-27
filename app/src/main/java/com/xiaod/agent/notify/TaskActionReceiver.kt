package com.xiaod.agent.notify

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.net.toUri
import com.xiaod.agent.core.AppGraph
import com.xiaod.agent.core.model.ActionSource
import com.xiaod.agent.core.model.ConfirmationRequest
import com.xiaod.agent.core.model.TaskAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 通知栏 Action 的唯一入口。
 *
 * 用显式 Intent + 不可变 PendingIntent，避免被第三方 App 伪造；
 * 真正的幂等校验在 TaskStateRepository.resolveConfirmation 里完成。
 */
class TaskActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.getStringExtra(EXTRA_ACTION)
            ?.let { raw -> runCatching { TaskAction.valueOf(raw) }.getOrNull() }
            ?: return
        // 锁屏纵深：通知栏 CONFIRM 一律拒收（不 failTask、不弹 Toast、不执行确认）；REJECT/CANCEL 不受限。
        val keyguardLocked = runCatching {
            context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        }.getOrDefault(false)
        if (shouldRejectNotificationConfirm(action, keyguardLocked)) {
            Log.i(TAG, "reject notification CONFIRM while device locked")
            return
        }
        val taskId = intent.getStringExtra(EXTRA_TASK_ID)
        val confirmationId = intent.getStringExtra(EXTRA_CONFIRMATION_ID)
        val fingerprint = intent.getStringExtra(EXTRA_ACTION_FINGERPRINT)
        if (action == TaskAction.CONFIRM && fingerprint.isNullOrBlank()) {
            return
        }

        AppGraph.init(context)
        // 用 goAsync 保住广播进程，直到 Room 事务落库完成；8s 超时只释放广播，不强杀落库协程。
        val pendingResult = goAsync()
        try {
            CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
                try {
                    withTimeoutOrNull(BROADCAST_TIMEOUT_MS) {
                        if (action == TaskAction.CONFIRM) {
                            // P0-5 + P2-6 纵深第二闸：共享纯策略 `decideNotificationActionGate`（与仪器测试直调同一函数）；
                            // 内联确认已统一关闭，任何通知 CONFIRM 广播（含旧卡残留按钮）均拒收，不 failTask、不执行、不碰台账。
                            val pending = runCatching {
                                AppGraph.repository.pendingConfirmation(taskId.orEmpty())
                            }.getOrNull()
                            val decision = decideNotificationActionGate(
                                action = action,
                                keyguardLocked = keyguardLocked,
                                taskId = taskId,
                                confirmationId = confirmationId,
                                fingerprint = fingerprint,
                                pending = pending,
                            )
                            if (!decision.allowed) {
                                Log.i(
                                    TAG,
                                    "reject notification CONFIRM: full content not shown in notification (${decision.reasonCode})",
                                )
                                // R2 P3-08：只在「当前已无对应 PENDING 卡或卡 ID 不匹配」时取消残留旧通知；
                                // 若当前 PENDING 卡仍有效（仅内联策略拒绝），保留现有「看详情/拒绝/取消」三键通知不误删。
                                if (pending == null || pending.id != confirmationId) {
                                    runCatching { AppGraph.notifications.cancelTaskNotification() }
                                }
                                return@withTimeoutOrNull
                            }
                        }
                        val job = AppGraph.engine.resolveTaskAction(
                            action = action,
                            taskId = taskId,
                            confirmationId = confirmationId,
                            source = ActionSource.NOTIFICATION,
                            expectedFingerprint = fingerprint,
                        )
                        job.join()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "resolve notification action failed", e)
                } finally {
                    pendingResult.finish()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "resolve notification action failed", e)
            pendingResult.finish()
        }
    }

    companion object {
        private const val TAG = "TaskActionReceiver"
        private const val BROADCAST_TIMEOUT_MS = 8_000L

        const val EXTRA_ACTION = "com.xiaod.agent.extra.ACTION"
        const val EXTRA_TASK_ID = "com.xiaod.agent.extra.TASK_ID"
        const val EXTRA_CONFIRMATION_ID = "com.xiaod.agent.extra.CONFIRMATION_ID"
        const val EXTRA_ACTION_FINGERPRINT = "com.xiaod.agent.extra.ACTION_FINGERPRINT"

        const val ACTION_CONFIRM = "com.xiaod.agent.action.CONFIRM"
        const val ACTION_REJECT = "com.xiaod.agent.action.REJECT"
        const val ACTION_CANCEL = "com.xiaod.agent.action.CANCEL"

        data class NotificationGateDecision(
            val allowed: Boolean,
            val reasonCode: String,
        )

        /**
         * 纯同步策略闸（`onReceive` 第二道闸与仪器测试直接共用同一函数，0 Android 框架依赖）：
         * - 锁屏时 `CONFIRM` 一律拒收（`keyguard_locked`）；
         * - 非 `CONFIRM` 动作（`REJECT` / `CANCEL`）不受内联确认关闭影响，放行（`non_confirm_action`，可作仪器正控）；
         * - `CONFIRM` 要求指纹非空、`pending` 与 `confirmationId` 匹配且 `isNotificationInlineConfirmSafe` 为 true。
         */
        fun decideNotificationActionGate(
            action: TaskAction,
            keyguardLocked: Boolean,
            taskId: String?,
            confirmationId: String?,
            fingerprint: String?,
            pending: ConfirmationRequest?,
        ): NotificationGateDecision {
            if (shouldRejectNotificationConfirm(action, keyguardLocked)) {
                return NotificationGateDecision(false, "keyguard_locked")
            }
            if (action != TaskAction.CONFIRM) {
                return NotificationGateDecision(true, "non_confirm_action")
            }
            if (fingerprint.isNullOrBlank()) {
                return NotificationGateDecision(false, "missing_fingerprint")
            }
            if (taskId.isNullOrBlank() || pending == null || pending.id != confirmationId) {
                return NotificationGateDecision(false, "pending_card_missing_or_mismatch")
            }
            val collapsedText = collapsedNotificationTextForConfirm(pending)
            if (!isNotificationInlineConfirmSafe(pending, collapsedText, keyguardLocked)) {
                return NotificationGateDecision(false, "inline_confirm_disabled_or_incomplete")
            }
            return NotificationGateDecision(true, "allowed_inline_confirm")
        }

        fun actionOf(action: TaskAction): String = when (action) {
            TaskAction.CONFIRM -> ACTION_CONFIRM
            TaskAction.REJECT -> ACTION_REJECT
            TaskAction.CANCEL -> ACTION_CANCEL
        }

        fun newIntent(
            context: Context,
            taskId: String,
            confirmationId: String,
            action: TaskAction,
            fingerprint: String = "",
        ): Intent = Intent(context, TaskActionReceiver::class.java).apply {
            this.action = actionOf(action)
            // 唯一 data：让不同任务/确认/动作的 PendingIntent 不被 filterEquals 误复用。
            data = "xiaod://notify-action/$taskId/$confirmationId/${action.name}".toUri()
            putExtra(EXTRA_ACTION, action.name)
            putExtra(EXTRA_TASK_ID, taskId)
            putExtra(EXTRA_CONFIRMATION_ID, confirmationId)
            if (fingerprint.isNotBlank()) {
                putExtra(EXTRA_ACTION_FINGERPRINT, fingerprint)
            }
        }
    }
}
