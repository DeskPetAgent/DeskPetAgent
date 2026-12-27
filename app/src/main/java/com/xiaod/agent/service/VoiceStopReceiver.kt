package com.xiaod.agent.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.xiaod.agent.core.AppGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 语音待命通知「停止待命」按钮的非导出接收器。
 *
 * 只做用户主动停止：不调用 startService/startForegroundService 拉起麦克风前台服务，
 * 服务若仍在运行会因状态迁移到 OFF 自行 stopSelf。
 */
class VoiceStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        AppGraph.init(context)
        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            try {
                withTimeoutOrNull(STOP_TIMEOUT_MS) {
                    AppGraph.voice.stopStandby("通知栏停止语音待命")
                    AppGraph.notifications.cancelVoiceNotification()
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 8_000L
    }
}
