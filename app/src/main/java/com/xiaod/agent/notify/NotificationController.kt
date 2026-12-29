package com.xiaod.agent.notify

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.xiaod.agent.R
import com.xiaod.agent.core.AppPreferences
import com.xiaod.agent.core.model.TaskAction
import com.xiaod.agent.core.model.TaskPhase
import com.xiaod.agent.core.model.TaskSnapshot
import com.xiaod.agent.core.voice.VoiceSnapshot
import com.xiaod.agent.core.voice.VoiceStandbyState
import com.xiaod.agent.service.VoiceStandbyService
import com.xiaod.agent.service.VoiceStopReceiver
import com.xiaod.agent.ui.MainActivity
import com.xiaod.agent.ui.VoiceReopenNonce
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * 轨 A：标准通知栏 + Android 16/17 Live Update（promoted ongoing）+ 小米焦点通知实验参数。
 *
 * 所有文本都来自同一个 [TaskSnapshot]。通知正文点开后带 taskId 回到 MainActivity，
 * 由 Activity 高亮对应任务；通知 Action 交给 [TaskActionReceiver] 做幂等校验。
 */
class NotificationController(
    private val context: Context,
    private val prefs: AppPreferences,
) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    @Volatile
    private var lastAlertTaskId: String? = null
    @Volatile
    private var lastAlertSnapshot: TaskSnapshot? = null
    @Volatile
    private var lastRenderedSnapshot: TaskSnapshot? = null
    private val sequenceGenerator = MonotonicSequence()
    private val lockScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val lockStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(receiverContext: Context?, intent: Intent?) {
            val pendingResult = goAsync()
            lockScope.launch {
                try {
                    withTimeoutOrNull(LOCK_REDRAW_TIMEOUT_MS) {
                        // SCREEN_OFF 广播瞬间 keyguard 标志可能尚未刷新，稍等后再读锁屏态重绘。
                        delay(LOCK_REDRAW_DELAY_MS)
                        val snapshot = lastRenderedSnapshot
                        if (snapshot == null) {
                            val alertSnapshot = lastAlertSnapshot
                            if (alertSnapshot != null && lastAlertTaskId == alertSnapshot.taskId) {
                                // 1002 标准失败提醒不随锁屏切换消失；解锁后按同一快照刷新为明文版，重新上锁则回到公开版。
                                refreshFailedAlert(alertSnapshot)
                            } else {
                                manager?.cancel(TASK_NOTIFICATION_ID)
                            }
                        } else {
                            render(snapshot, promoteTerminal = false)
                        }
                    }
                } finally {
                    pendingResult.finish()
                }
            }
        }
    }

    init {
        registerLockStateReceiver()
    }

    private fun registerLockStateReceiver() {
        if (lockReceiverRegistered) return
        lockReceiverRegistered = true
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching {
            ContextCompat.registerReceiver(
                context.applicationContext,
                lockStateReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }.onFailure { error ->
            lockReceiverRegistered = false
            Log.w(TAG, "register lock state receiver failed", error)
        }
    }

    fun render(
        snapshot: TaskSnapshot,
        promoteTerminal: Boolean = false,
    ) {
        val notificationManager = manager ?: return
        val alertFromDifferentTask = lastAlertTaskId != null && lastAlertTaskId != snapshot.taskId
        // 新任务开始、切换任务、在听或回到 IDLE 时清掉上一次失败遗留的标准提醒。
        if (snapshot.isIdle || snapshot.phase.isActive || snapshot.listening || alertFromDifferentTask) {
            notificationManager.cancel(TASK_ALERT_NOTIFICATION_ID)
            lastAlertTaskId = null
            lastAlertSnapshot = null
        }
        // 终态（完成/失败/拒绝/取消）保留一条可点回任务的通知；只有真正回到 IDLE 才清掉。
        val shouldShow = snapshot.listening || snapshot.phase != TaskPhase.IDLE
        if (!shouldShow) {
            lastRenderedSnapshot = null
            notificationManager.cancel(TASK_NOTIFICATION_ID)
            return
        }
        lastRenderedSnapshot = snapshot
        try {
            notificationManager.notify(
                TASK_NOTIFICATION_ID,
                build(snapshot, promoteTerminal),
            )
        } catch (e: Exception) {
            // 通知权限被撤回 / OEM 限制时不应把前台服务或 UI 一起拖崩。
            Log.w(TAG, "notify failed", e)
        }
    }

    /**
     * 终态单点收口：取消 1001；FAILED 再发独立 ID 的标准提醒 1002。
     * 同一任务重复调用幂等（由 demoteFailedToStandardAlert 的 lastAlertTaskId 守卫兜底）。
     */
    fun closeoutTerminal(snapshot: TaskSnapshot) {
        if (!snapshot.phase.isTerminal) return
        cancelTaskNotification()
        if (snapshot.phase == TaskPhase.FAILED) {
            demoteFailedToStandardAlert(snapshot)
        }
    }

    /**
     * 方案 C：FAILED 在原生超级岛展示 6 秒后，清掉超级岛占位并以独立 ID 发送一条
     * 标准系统浅色磨砂通知（不带 PROMOTED_ONGOING 与 miui.focus 参数），避免被 FGS 摘除连带消掉。
     */
    fun demoteFailedToStandardAlert(snapshot: TaskSnapshot) {
        if (lastAlertTaskId == snapshot.taskId) return
        lastRenderedSnapshot = null
        postFailedAlert(snapshot)
    }

    private fun refreshFailedAlert(snapshot: TaskSnapshot) {
        if (lastAlertTaskId != snapshot.taskId) return
        val stillPosted = manager?.activeNotifications
            ?.any { it.id == TASK_ALERT_NOTIFICATION_ID } == true
        if (!stillPosted) {
            // 用户已划掉或点开 1002：丢弃刷新源，绝不在下一次锁屏/解锁广播时复活旧失败通知。
            lastAlertSnapshot = null
            return
        }
        postFailedAlert(snapshot)
    }

    private fun postFailedAlert(snapshot: TaskSnapshot) {
        val notificationManager = manager ?: return
        try {
            notificationManager.cancel(TASK_NOTIFICATION_ID)
            lastRenderedSnapshot = null
            val publicAlert = buildPublicVersion(snapshot)
            val alert = Notification.Builder(context, NotificationChannels.TASK_PROGRESS)
                .setSmallIcon(R.drawable.ic_xiao_d_notification)
                .setContentTitle(titleFor(snapshot))
                .setContentText(textFor(snapshot))
                .setContentIntent(contentIntent(snapshot.taskId))
                .setCategory(Notification.CATEGORY_STATUS)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setPublicVersion(publicAlert)
                .setShowWhen(true)
                .setWhen(System.currentTimeMillis())
                .setOnlyAlertOnce(true)
                .setOngoing(false)
                .setAutoCancel(true)
                .setStyle(Notification.BigTextStyle().bigText(textFor(snapshot)))
                .apply {
                    badgeColorFor(snapshot)?.let { setColor(it) }
                }
                .build()
            lastAlertTaskId = snapshot.taskId
            lastAlertSnapshot = snapshot
            notificationManager.notify(TASK_ALERT_NOTIFICATION_ID, alert)
        } catch (e: Exception) {
            Log.w(TAG, "demoteFailedToStandardAlert failed", e)
        }
    }

    fun cancelTaskNotification() {
        lastRenderedSnapshot = null
        manager?.cancel(TASK_NOTIFICATION_ID)
    }

    /** 新建空白对话时丢弃旧任务的失败提醒及其刷新源。 */
    fun cancelTaskAlert() {
        lastAlertTaskId = null
        lastAlertSnapshot = null
        manager?.cancel(TASK_ALERT_NOTIFICATION_ID)
    }

    /** 独立的语音待命前台服务通知，避免覆盖任务进度/确认通知。 */
    fun renderVoice(snapshot: VoiceSnapshot, islandAvailable: Boolean = false) {
        val notificationManager = manager ?: return
        if (snapshot.state == VoiceStandbyState.OFF) {
            notificationManager.cancel(VOICE_NOTIFICATION_ID)
            return
        }
        try {
            notificationManager.notify(VOICE_NOTIFICATION_ID, buildVoice(snapshot, islandAvailable))
        } catch (e: Exception) {
            Log.w(TAG, "voice notify failed", e)
        }
    }

    fun buildVoice(snapshot: VoiceSnapshot, islandAvailable: Boolean = false): Notification {
        val title = "小 D · 语音待命"
        val text = voiceTextFor(snapshot)
        val publicNotification = Notification.Builder(context, NotificationChannels.VOICE_STANDBY)
            .setSmallIcon(R.drawable.ic_xiao_d_notification)
            .setContentTitle(title)
            .setContentText("语音服务运行中，解锁查看")
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .build()
        val builder = Notification.Builder(context, NotificationChannels.VOICE_STANDBY)
            .setSmallIcon(R.drawable.ic_xiao_d_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(voiceOpenIntent())
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotification)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setOngoing(!snapshot.state.isTerminalStop)
            .setAutoCancel(false)
            .setColor(voiceColorFor(snapshot.state))
            .setStyle(Notification.BigTextStyle().bigText(text))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        val islandLabel = FocusParamJson.voiceLabel(snapshot, islandAvailable && !isDeviceLocked())
        val promote = Build.VERSION.SDK_INT >= 36 && prefs.promotedLiveUpdate
        if (Build.VERSION.SDK_INT >= 36 && promote && islandLabel != null) {
            builder.setShortCriticalText(islandLabel)
        }
        if (snapshot.state == VoiceStandbyState.PAUSED_LOCKED ||
            snapshot.state == VoiceStandbyState.STOPPED_PERMISSION_REVOKED ||
            snapshot.state == VoiceStandbyState.STOPPED_UNAVAILABLE ||
            snapshot.state == VoiceStandbyState.STOPPED_BACKGROUND_RESTRICTED ||
            snapshot.state == VoiceStandbyState.ERROR
        ) {
            builder.addAction(
                action(
                    iconRes = R.drawable.ic_check_24,
                    title = "重开待命",
                    pendingIntent = voiceReopenIntent(),
                ),
            )
        }
        builder.addAction(
            action(
                iconRes = R.drawable.ic_close_24,
                title = "停止待命",
                pendingIntent = voiceStopIntent(),
            ),
        )
        val notification = builder.build()
        if (islandLabel != null) {
            if (promote) notification.extras.putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
            if (prefs.focusNotificationExperiment) {
                val json = FocusParamJson.voice(islandLabel, PIC_KEY_LOGO, sequenceGenerator.next())
                attachFocus(notification, json)
            }
        }
        return notification
    }

    fun cancelVoiceNotification() {
        manager?.cancel(VOICE_NOTIFICATION_ID)
    }

    fun build(
        snapshot: TaskSnapshot,
        promoteTerminal: Boolean = false,
    ): Notification {
        val needsConfirm = snapshot.needsConfirmation
        val terminalOnIsland = snapshot.phase.isTerminal && promoteTerminal
        val channelId = if (needsConfirm) {
            NotificationChannels.TASK_CONFIRM
        } else {
            NotificationChannels.TASK_PROGRESS
        }
        val ongoing = snapshot.phase.isActive || snapshot.listening || terminalOnIsland
        val title = titleFor(snapshot)
        val text = textFor(snapshot)
        val bigText = bigTextFor(snapshot)
        val publicNotification = buildPublicVersion(snapshot)

        val builder = Notification.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_xiao_d_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentIntent(snapshot.taskId))
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotification)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)

        // 统一将 5 种状态语义色映射至系统通知与展开焦点卡，保证蓝/紫/黄/绿/红一致。
        badgeColorFor(snapshot)?.let { builder.setColor(it) }

        if (needsConfirm && !isDeviceLocked()) {
            builder.setStyle(Notification.BigTextStyle().bigText(bigText))
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }

        if (Build.VERSION.SDK_INT >= 36 &&
            (needsConfirm || snapshot.phase.isActive || snapshot.listening || terminalOnIsland)
        ) {
            builder.setShortCriticalText(snapshot.shortCriticalText())
        }

        if (needsConfirm) {
            val confirmation = snapshot.confirmation ?: return builder.build()
            val taskId = snapshot.taskId.orEmpty()
            val locked = isDeviceLocked()
            // P0-5 + P2-6：统一关闭通知栏内联确认（折叠单行会省略原文），所有确认卡固定只画「看详情 / 拒绝 / 取消」三键。
            val inlineConfirmAllowed = isNotificationInlineConfirmSafe(confirmation, text, locked)
            if (inlineConfirmAllowed && shouldShowInlineConfirm(locked, TaskAction.CONFIRM)) {
                builder.addAction(
                    action(
                        iconRes = R.drawable.ic_check_24,
                        title = context.getString(R.string.notification_action_confirm),
                        pendingIntent = actionIntent(
                            taskId = taskId,
                            confirmationId = confirmation.id,
                            action = TaskAction.CONFIRM,
                            fingerprint = confirmation.actionFingerprint,
                        ),
                        actionType = TaskAction.CONFIRM,
                    ),
                )
            } else {
                builder.addAction(
                    action(
                        iconRes = R.drawable.ic_check_24,
                        title = "看详情",
                        pendingIntent = contentIntent(taskId),
                    ),
                )
            }
            builder
                .addAction(
                    action(
                        iconRes = R.drawable.ic_block_24,
                        title = context.getString(R.string.notification_action_reject),
                        pendingIntent = actionIntent(
                            taskId = taskId,
                            confirmationId = confirmation.id,
                            action = TaskAction.REJECT,
                            fingerprint = confirmation.actionFingerprint,
                        ),
                    ),
                )
                .addAction(
                    action(
                        iconRes = R.drawable.ic_close_24,
                        title = context.getString(R.string.notification_action_cancel),
                        pendingIntent = actionIntent(
                            taskId = taskId,
                            confirmationId = confirmation.id,
                            action = TaskAction.CANCEL,
                            fingerprint = confirmation.actionFingerprint,
                        ),
                    ),
                )
        } else if (snapshot.phase.isBusy && !snapshot.taskId.isNullOrBlank()) {
            builder.addAction(
                action(
                    iconRes = R.drawable.ic_close_24,
                    title = context.getString(R.string.notification_action_cancel),
                    pendingIntent = actionIntent(
                        taskId = snapshot.taskId,
                        confirmationId = "",
                        action = TaskAction.CANCEL,
                        fingerprint = "",
                    ),
                ),
            )
        }

        val notification = builder.build()

        if (Build.VERSION.SDK_INT >= 36 && prefs.promotedLiveUpdate &&
            (snapshot.phase.isActive || snapshot.listening || terminalOnIsland)
        ) {
            // 系统据此判断是否把常驻通知提升为 Live Update；终态保留短暂上岛窗口后自动降回普通通知。
            notification.extras.putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
        }

        if (prefs.focusNotificationExperiment &&
            (snapshot.phase.isActive || snapshot.listening || terminalOnIsland)
        ) {
            buildFocusParam(snapshot, terminalOnIsland)?.let { json ->
                attachFocus(notification, json)
            }
        }

        return notification
    }

    private fun titleFor(snapshot: TaskSnapshot): String = when {
        snapshot.listening -> "小 D · 正在聆听"
        snapshot.needsConfirmation -> "小 D · 等待你的确认"
        snapshot.phase == TaskPhase.CREATED -> "小 D · 任务已创建"
        snapshot.phase == TaskPhase.PLANNING -> "小 D · 规划任务中"
        snapshot.phase == TaskPhase.RUNNING_BACKGROUND -> "小 D · 执行中 ${snapshot.progress}%"
        snapshot.phase == TaskPhase.INTERRUPTED_VERIFYING -> "小 D · 核对中断"
        snapshot.phase == TaskPhase.COMPLETED -> "小 D · 任务已完成"
        snapshot.phase == TaskPhase.FAILED -> "小 D · 执行中断"
        snapshot.phase == TaskPhase.REJECTED -> "小 D · 已暂缓执行"
        snapshot.phase == TaskPhase.CANCELLED -> "小 D · 已取消"
        else -> "小 D"
    }

    private fun textFor(snapshot: TaskSnapshot): String {
        val locked = isDeviceLocked()
        if (locked) return publicTextFor(snapshot)
        return when {
            snapshot.listening -> "说出你的指令，例如「帮我整理今天的会议纪要」"
            snapshot.needsConfirmation -> snapshot.confirmation?.let { conf ->
                collapsedNotificationTextForConfirm(conf)
            }.orEmpty()
            snapshot.phase == TaskPhase.CREATED -> "已收到指令，准备拆解步骤"
            snapshot.phase == TaskPhase.PLANNING -> "正在拆解任务步骤"
            snapshot.phase == TaskPhase.RUNNING_BACKGROUND -> "${snapshot.headline}｜${snapshot.progress}%"
            snapshot.phase == TaskPhase.INTERRUPTED_VERIFYING ->
                "正在核对真实执行台账，不会自动重放外部动作"
            snapshot.phase == TaskPhase.COMPLETED -> snapshot.detail
            snapshot.phase == TaskPhase.FAILED -> snapshot.detail
            snapshot.phase == TaskPhase.REJECTED -> "该外发步骤未执行，已安全停止"
            snapshot.phase == TaskPhase.CANCELLED -> "任务已撤销，未执行的动作不会重放"
            else -> "后台待命中，点按返回小 D"
        }
    }

    /** 锁屏对外版：仅露出最必要状态，不含收件人、消息正文、任务标题或账号信息。 */
    private fun publicTextFor(snapshot: TaskSnapshot): String = when {
        snapshot.listening -> "正在聆听指令"
        snapshot.needsConfirmation -> "有一项敏感操作等待确认，解锁查看详情"
        snapshot.phase == TaskPhase.INTERRUPTED_VERIFYING -> "正在核对任务状态，解锁查看"
        snapshot.phase.isBusy -> "后台处理中 ${snapshot.progress}%，解锁查看"
        snapshot.phase == TaskPhase.COMPLETED -> "任务已完成，解锁查看结果"
        snapshot.phase == TaskPhase.FAILED -> "任务执行异常，解锁查看详情"
        snapshot.phase == TaskPhase.REJECTED -> "已暂缓操作，解锁查看"
        snapshot.phase == TaskPhase.CANCELLED -> "任务已取消"
        else -> "解锁后查看小 D"
    }

    private fun buildPublicVersion(snapshot: TaskSnapshot): Notification =
        Notification.Builder(context, if (snapshot.needsConfirmation) NotificationChannels.TASK_CONFIRM else NotificationChannels.TASK_PROGRESS)
            .setSmallIcon(R.drawable.ic_xiao_d_notification)
            .setContentTitle(titleFor(snapshot))
            .setContentText(publicTextFor(snapshot))
            .setCategory(Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .apply { badgeColorFor(snapshot)?.let { setColor(it) } }
            .build()

    private fun isDeviceLocked(): Boolean =
        runCatching {
            val keyguardShowing = context.getSystemService(KeyguardManager::class.java)
                ?.let { it.isKeyguardLocked || it.isDeviceLocked } == true
            val interactive = context.getSystemService(PowerManager::class.java)?.isInteractive ?: true
            // 熄屏后 keyguard 标志可能延迟出现：非交互也按锁屏处理，绝不露出正文/内联确认。
            keyguardShowing || !interactive
        }.getOrDefault(true)

    private fun bigTextFor(snapshot: TaskSnapshot): String = buildString {
        append(snapshot.detail)
        snapshot.confirmation?.let { confirmation ->
            append("\n\n")
            append(confirmation.actionSummary)
            append("\n")
            append(confirmation.detail)
        }
    }

    private fun badgeColorFor(snapshot: TaskSnapshot): Int? = when {
        snapshot.listening -> 0xFF818CF8.toInt()
        snapshot.needsConfirmation || snapshot.phase == TaskPhase.INTERRUPTED_VERIFYING -> 0xFFF59E0B.toInt()
        snapshot.phase == TaskPhase.COMPLETED -> 0xFF10B981.toInt()
        snapshot.phase == TaskPhase.FAILED ||
            snapshot.phase == TaskPhase.REJECTED ||
            snapshot.phase == TaskPhase.CANCELLED -> 0xFFEF4444.toInt()
        snapshot.phase.isBusy -> 0xFF38BDF8.toInt()
        else -> null
    }

    private fun voiceTextFor(snapshot: VoiceSnapshot): String = when (snapshot.state) {
        VoiceStandbyState.OFF -> "语音待命已关闭"
        VoiceStandbyState.STARTING -> "正在启动端侧语音待命"
        VoiceStandbyState.STANDBY -> "说「小 D 小 D」唤醒；解锁状态才会采集"
        VoiceStandbyState.WAKE_ACK -> "在呢，请说指令"
        VoiceStandbyState.LISTENING_COMMAND -> "正在听你的指令"
        VoiceStandbyState.PROCESSING -> "正在处理语音指令"
        VoiceStandbyState.AWAITING_CONFIRM_SPEAKING -> "正在播报待确认动作；请手动点击确认"
        VoiceStandbyState.PAUSED_LOCKED -> "锁屏已暂停采集；解锁后可尝试恢复"
        VoiceStandbyState.STOPPED_PERMISSION_REVOKED -> "麦克风权限已撤回，已停止采集"
        VoiceStandbyState.STOPPED_UNAVAILABLE -> "本机未提供端侧识别，未启用云端"
        VoiceStandbyState.STOPPED_BACKGROUND_RESTRICTED -> "系统限制后台麦克风，请点重开"
        VoiceStandbyState.ERROR -> "语音待命异常，请打开应用重试"
    }

    private fun voiceColorFor(state: VoiceStandbyState): Int = when (state) {
        VoiceStandbyState.WAKE_ACK,
        VoiceStandbyState.LISTENING_COMMAND,
        VoiceStandbyState.STANDBY,
        -> 0xFF818CF8.toInt()

        VoiceStandbyState.AWAITING_CONFIRM_SPEAKING,
        VoiceStandbyState.PAUSED_LOCKED,
        VoiceStandbyState.STOPPED_BACKGROUND_RESTRICTED,
        -> 0xFFF59E0B.toInt()

        VoiceStandbyState.STOPPED_PERMISSION_REVOKED,
        VoiceStandbyState.STOPPED_UNAVAILABLE,
        VoiceStandbyState.ERROR,
        -> 0xFFEF4444.toInt()

        else -> 0xFF38BDF8.toInt()
    }

    private fun voiceOpenIntent(): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
            data = "xiaod://voice/current".toUri()
        }
        return PendingIntent.getActivity(
            context,
            VOICE_OPEN_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun voiceStopIntent(): PendingIntent {
        val intent = Intent(context, VoiceStopReceiver::class.java).apply {
            action = VoiceStandbyService.ACTION_STOP
        }
        return PendingIntent.getBroadcast(
            context,
            VOICE_STOP_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun voiceReopenIntent(): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
            action = ACTION_VOICE_REOPEN
            data = "xiaod://voice/reopen".toUri()
            putExtra(VoiceReopenNonce.EXTRA, VoiceReopenNonce.issue())
        }
        return PendingIntent.getActivity(
            context,
            VOICE_REOPEN_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun contentIntent(taskId: String?): PendingIntent {
        val target = taskId ?: "current"
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
            data = "xiaod://task/$target".toUri()
            putExtra(MainActivity.EXTRA_TASK_ID, taskId)
        }
        val requestCode = target.hashCode() and 0x7FFFFFFF
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun actionIntent(
        taskId: String,
        confirmationId: String,
        action: TaskAction,
        fingerprint: String = "",
    ): PendingIntent {
        val intent = TaskActionReceiver.newIntent(context, taskId, confirmationId, action, fingerprint)
        val requestCode = ((taskId.hashCode() * 31 + confirmationId.hashCode()) * 10 + action.ordinal) and 0x7FFFFFFF
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun action(
        iconRes: Int,
        title: String,
        pendingIntent: PendingIntent,
        actionType: TaskAction? = null,
    ): Notification.Action {
        val builder = Notification.Action.Builder(
            Icon.createWithResource(context, iconRes),
            title,
            pendingIntent,
        )
        if (actionType == TaskAction.CONFIRM && Build.VERSION.SDK_INT >= 31) {
            // API 31+ 要求确认动作先通过设备认证（锁屏/未认证不可静默确认）。
            builder.setAuthenticationRequired(true)
        }
        return builder.build()
    }

    /**
     * 适配小米澎湃 OS 原生超级岛（param_v2 + param_island + miui.focus.pics）。
     * 实机验证在支持动态岛的 HyperOS 4 上会直接在系统原生超级岛与焦点通知卡片渲染。
     */
    private fun buildFocusParam(
        snapshot: TaskSnapshot,
        terminalOnIsland: Boolean,
    ): String? = runCatching {
        val locked = isDeviceLocked()
        val highlightColor = when {
            snapshot.listening -> "#818CF8"
            snapshot.needsConfirmation -> "#F59E0B"
            snapshot.phase == TaskPhase.INTERRUPTED_VERIFYING -> "#F59E0B"
            snapshot.phase == TaskPhase.COMPLETED -> "#10B981"
            snapshot.phase == TaskPhase.FAILED ||
                snapshot.phase == TaskPhase.REJECTED ||
                snapshot.phase == TaskPhase.CANCELLED -> "#EF4444"
            else -> "#38BDF8"
        }
        val rightTitle = snapshot.shortCriticalText()
        val isFailHighlight = snapshot.phase == TaskPhase.FAILED || snapshot.phase == TaskPhase.REJECTED
        val leftContent = when {
            snapshot.listening -> "正在收音"
            snapshot.needsConfirmation -> "等待确认"
            snapshot.phase == TaskPhase.CREATED -> "已创建"
            snapshot.phase == TaskPhase.PLANNING -> "规划步骤"
            snapshot.phase == TaskPhase.RUNNING_BACKGROUND -> if (locked) "后台执行" else snapshot.headline
            snapshot.phase == TaskPhase.INTERRUPTED_VERIFYING -> "核对台账"
            else -> snapshot.statusLabel()
        }

        val picInfo = JSONObject()
            .put("type", 1)
            .put("pic", PIC_KEY_LOGO)

        val baseInfo = JSONObject()
            .put("type", 2)
            .put("title", titleFor(snapshot))
            .put("content", textFor(snapshot))
            .put("showDivider", false)

        val imageTextInfoLeft = JSONObject()
            .put("type", 1)
            .put("picInfo", JSONObject(picInfo.toString()))
            .put(
                "textInfo",
                JSONObject()
                    .put("title", "小 D")
                    .put("content", leftContent),
            )

        val bigIslandArea = JSONObject()
            .put("imageTextInfoLeft", imageTextInfoLeft)
            .put(
                "textInfo",
                JSONObject()
                    .put("showHighlightColor", isFailHighlight)
                    .put("color", if (isFailHighlight) "#EF4444" else "#F8FAFC")
                    .put("title", rightTitle),
            )

        val smallIslandArea = JSONObject()
            .put(
                "combinePicInfo",
                JSONObject()
                    .put("picInfo", JSONObject(picInfo.toString()))
                    .put(
                        "progressInfo",
                        FocusParamJson.progressInfo(
                            progress = when {
                                snapshot.phase.isBusy -> snapshot.progress.coerceIn(5, 100)
                                else -> 100
                            },
                            colorReach = highlightColor,
                            colorUnReach = "#22FFFFFF",
                        ),
                    ),
            )
            .put("picInfo", JSONObject(picInfo.toString()))
            .put(
                "textInfo",
                JSONObject()
                    .put("title", rightTitle)
                    .put("showHighlightColor", isFailHighlight)
                    .put("color", if (isFailHighlight) "#EF4444" else "#F8FAFC"),
            )

        val paramIsland = JSONObject()
            .put("islandProperty", 1)
            .put("islandTimeout", if (snapshot.phase.isActive || snapshot.listening) 300 else 15)
            .put("highlightColor", highlightColor)
            .put("bigIslandArea", bigIslandArea)
            .put("smallIslandArea", smallIslandArea)

        val v2 = JSONObject()
            .put("protocol", 1)
            .put("enableFloat", snapshot.needsConfirmation || snapshot.listening || snapshot.phase.isActive || terminalOnIsland)
            .put("updatable", true)
            .put("ticker", "小 D · $rightTitle")
            .put("tickerPic", PIC_KEY_LOGO)
            .put("notifyId", "xiaod_${snapshot.taskId ?: "main"}")
            .put("sequence", sequenceGenerator.next())
            .put("timeout", if (snapshot.phase.isActive || snapshot.listening) 300 else 10)
            .put("aodTitle", "小 D · $rightTitle")
            .put("aodPic", PIC_KEY_LOGO)
            .put("picInfo", picInfo)
            .put("baseInfo", baseInfo)
            .put("param_island", paramIsland)

        if (snapshot.phase.isBusy) {
            v2.put(
                "progressInfo",
                FocusParamJson.progressInfo(
                    progress = snapshot.progress.coerceIn(0, 100),
                    colorReach = highlightColor,
                    colorUnReach = "#33FFFFFF",
                ),
            )
        }

        JSONObject().put("param_v2", v2).toString()
    }.getOrNull()

    private fun attachFocus(notification: Notification, json: String) {
        notification.extras.putString(EXTRA_MIUI_FOCUS_PARAM, json)
        notification.extras.putBoolean(EXTRA_MIUI_FOCUS_SHOW, true)
        notification.extras.putBundle(EXTRA_MIUI_FOCUS_PICS, buildFocusPicsBundle())
    }

    private fun buildFocusPicsBundle(): Bundle = Bundle().apply {
        putParcelable(PIC_KEY_LOGO, Icon.createWithResource(context, R.drawable.xiao_d_avatar))
        putParcelable(PIC_KEY_APP, Icon.createWithResource(context, R.drawable.xiao_d_launcher))
    }

    companion object {
        const val TASK_NOTIFICATION_ID = 1001
        private const val TASK_ALERT_NOTIFICATION_ID = 1002
        const val VOICE_NOTIFICATION_ID = 1003
        const val ACTION_VOICE_REOPEN = "com.xiaod.agent.action.VOICE_REOPEN"
        private const val VOICE_OPEN_REQUEST_CODE = 1003
        private const val VOICE_STOP_REQUEST_CODE = 1004
        private const val VOICE_REOPEN_REQUEST_CODE = 41027
        private const val LOCK_REDRAW_DELAY_MS = 300L
        private const val LOCK_REDRAW_TIMEOUT_MS = 2_000L

        @Volatile
        private var lockReceiverRegistered = false

        private const val TAG = "XiaoDNotify"
        private const val EXTRA_MIUI_FOCUS_PARAM = "miui.focus.param"
        private const val EXTRA_MIUI_FOCUS_SHOW = "miui.focus.show"
        private const val EXTRA_MIUI_FOCUS_PICS = "miui.focus.pics"
        private const val PIC_KEY_LOGO = "miui.focus.pic_logo"
        private const val PIC_KEY_APP = "miui.focus.pic_app"

        // 平台常量在 compileSdk 36 的公开 SDK 中尚未暴露，按 AOSP 约定直接写字符串；
        // 该键只对 Android 16+ 生效，系统忽略时不影响普通通知。
        private const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"
    }
}
