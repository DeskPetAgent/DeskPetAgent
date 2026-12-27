package com.xiaod.agent.notify

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.RingtoneManager
import com.xiaod.agent.R

object NotificationChannels {
    // 旧渠道曾以 VISIBILITY_PUBLIC 创建且系统不会更新已存在渠道的 lockscreenVisibility，
    // 因此升 ID 建新渠道并删除旧渠道，保证覆盖安装后同样落到 PRIVATE。
    const val TASK_PROGRESS = "Channel_Task_Progress_v3"
    const val TASK_CONFIRM = "Channel_Task_Confirm_v2"
    const val VOICE_STANDBY = "Channel_Voice_Standby"
    private val LEGACY_TASK_CHANNELS = listOf(
        "Channel_Task_Progress",
        "Channel_Task_Progress_v2",
        "Channel_Task_Confirm",
    )

    fun ensure(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return

        val progress = NotificationChannel(
            TASK_PROGRESS,
            context.getString(R.string.channel_task_progress_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.channel_task_progress_desc)
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
        }

        val confirm = NotificationChannel(
            TASK_CONFIRM,
            context.getString(R.string.channel_task_confirm_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.channel_task_confirm_desc)
            setShowBadge(true)
            enableVibration(true)
            setSound(
                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
        }

        manager.createNotificationChannel(progress)
        manager.createNotificationChannel(confirm)
        LEGACY_TASK_CHANNELS.forEach { manager.deleteNotificationChannel(it) }

        val voice = NotificationChannel(
            VOICE_STANDBY,
            "小 D 语音待命",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "亮屏解锁时的端侧语音待命与麦克风前台服务"
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
        }
        manager.createNotificationChannel(voice)
    }
}
