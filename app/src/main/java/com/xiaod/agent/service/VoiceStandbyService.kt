package com.xiaod.agent.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.xiaod.agent.core.AppGraph
import com.xiaod.agent.core.voice.VoiceStandbyState
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * microphone 类型前台服务宿主。
 *
 * 只能由 MainActivity 的可见用户手势启动；服务本身不会在后台自行拉起。
 * 锁屏/熄屏时控制器停止识别引擎，但保留前台服务以便更新「暂停」通知；
 * 解锁后控制器尝试恢复，若系统 while-in-use 限制拒绝，则降级为「点重开」。
 */
class VoiceStandbyService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observeJob: Job? = null
    private var startFailed = false

    /** 每个服务实例唯一代次 token，用于忽略快关快开时旧实例迟到的 onDestroy。 */
    private val instanceToken: Long = nextInstanceToken.incrementAndGet()

    override fun onCreate() {
        super.onCreate()
        AppGraph.init(this)
        if (!ensureForeground()) return

        observeJob = scope.launch {
            AppGraph.voice.snapshot.collectLatest { latest ->
                when {
                    latest.state == VoiceStandbyState.OFF -> {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        AppGraph.notifications.cancelVoiceNotification()
                        stopSelf()
                    }

                    latest.state.isTerminalStop -> {
                        // STOPPED_*/ERROR：立即停掉麦克风 FGS，但用同一通知 ID 改发普通通知（保留红/琥珀状态），
                        // serviceState 保持不变，绝不因 SCREEN_OFF/USER_PRESENT 自动复采。
                        AppGraph.notifications.renderVoice(latest)
                        stopForeground(STOP_FOREGROUND_DETACH)
                        stopSelf()
                    }

                    else -> AppGraph.notifications.renderVoice(latest)
                }
            }
        }
    }

    /**
     * 前台化门卫：任何启动/复用路径都必须先成功进入前台。
     * 失败时记录 startFailed 并 stopSelf，绝不带着未前台化的服务继续跑采集。
     */
    private fun ensureForeground(): Boolean {
        val snapshot = AppGraph.voice.snapshot.value.let { current ->
            if (current.state == VoiceStandbyState.OFF) {
                current.copy(
                    state = VoiceStandbyState.STARTING,
                    enabled = true,
                    message = "正在启动端侧语音待命…",
                )
            } else {
                current
            }
        }
        return try {
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(
                    NOTIFICATION_ID,
                    AppGraph.notifications.buildVoice(snapshot),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            } else {
                // microphone FGS type was added in Android 11; Android 10 keeps a plain FGS.
                startForeground(NOTIFICATION_ID, AppGraph.notifications.buildVoice(snapshot))
            }
            true
        } catch (e: Exception) {
            startFailed = true
            AppGraph.voice.onServiceStartFailed(
                "麦克风前台服务启动被系统拒绝：${e.javaClass.simpleName}；请保持应用可见后重试",
            )
            stopSelf()
            false
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (startFailed) {
            stopSelf()
            return START_NOT_STICKY
        }
        val currentVoice = AppGraph.voice.snapshot.value
        if (currentVoice.state.isTerminalStop) {
            // 防御性：终态下不得重新拉起麦克风 FGS，只保持普通通知并停服。
            AppGraph.notifications.renderVoice(currentVoice)
            stopSelf()
            return START_NOT_STICKY
        }
        // 覆盖「collectLatest 已 stopForeground(REMOVE) 但实例尚未销毁又收到 start」的窗口。
        if (!ensureForeground()) return START_NOT_STICKY
        if (intent?.action == ACTION_STOP) {
            AppGraph.voice.stopStandby("通知栏停止语音待命")
            stopSelf()
            return START_NOT_STICKY
        }
        AppGraph.voice.onServiceStarted(instanceToken)
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        observeJob?.cancel()
        val wasCurrentInstance = AppGraph.voice.onServiceStopped(instanceToken)
        val keepTerminalNotification = wasCurrentInstance &&
            AppGraph.voice.snapshot.value.state.isTerminalStop
        if (wasCurrentInstance && !keepTerminalNotification) {
            AppGraph.notifications.cancelVoiceNotification()
        }
        scope.cancel()
        if (!keepTerminalNotification) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.xiaod.agent.voice.STOP"
        private const val NOTIFICATION_ID = com.xiaod.agent.notify.NotificationController.VOICE_NOTIFICATION_ID
        private val nextInstanceToken = AtomicLong(0L)

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, VoiceStandbyService::class.java),
            )
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, VoiceStandbyService::class.java))
        }
    }
}
