package com.xiaod.agent.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.content.ContextCompat
import com.xiaod.agent.core.AppGraph
import com.xiaod.agent.core.model.TaskPhase
import com.xiaod.agent.core.model.TaskSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * 后台模拟执行的前台服务宿主。
 *
 * 真正的步骤推进在 SimulatedAgentExecutor 中；这个服务负责：
 *  - 让进程在用户切到桌面/其它 App 后仍有前台优先级；
 *  - 复用 NotificationController 的原生澎湃超级岛通知；
 *  - 作为终态 FGS/通知收口的唯一执行侧：终态短留 6.5 秒后统一摘除 FGS、清理 1001，
 *    FAILED 再发标准提醒 1002，然后 stopSelf。
 */
class AgentTaskService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observeJob: Job? = null
    private var startFailed = false

    override fun onCreate() {
        super.onCreate()
        AppGraph.init(this)
        if (!ensureForeground()) return

        AppGraph.engine.ensureExecution()

        observeJob = scope.launch {
            if (!AppGraph.repository.awaitReadySafely()) {
                Log.e(TAG, "repository init failed; stop service gracefully")
                stopSelf()
                return@launch
            }
            // 只跟随与 UI 浏览（currentTaskId/_snapshot）无关的权威活跃任务流。
            // 用户翻历史记录不会再把 Service 的终态收口误判为历史任务而错发 1002。
            var lastActiveTaskId: String? = AppGraph.repository.latestActiveTask()?.id
            AppGraph.repository.activeTasks.collectLatest { activeTasks ->
                val active = activeTasks.firstOrNull()
                if (active != null) {
                    lastActiveTaskId = active.id
                    return@collectLatest
                }
                val finishedTaskId = lastActiveTaskId ?: run {
                    stopSelf()
                    return@collectLatest
                }
                lastActiveTaskId = null
                // 保留 6.5 秒给原生超级岛终态展示；期间新任务出现会被 activeTasks 新发射取消。
                delay(TERMINAL_CLOSEOUT_DELAY_MS)
                if (AppGraph.repository.latestActiveTask() != null) return@collectLatest
                val latestTask = AppGraph.repository.getTask(finishedTaskId) ?: run {
                    stopSelf()
                    return@collectLatest
                }
                if (!latestTask.phase.isTerminal) return@collectLatest
                val snapNow = AppGraph.repository.snapshotForTask(finishedTaskId) ?: return@collectLatest
                closeoutTerminal(latestTask.phase, snapNow)
            }
        }
    }

    /**
     * 前台化门卫：API ≥ 34 显式传 specialUse 类型；API 29–33 用两参 startForeground
     * （Manifest 已声明 specialUse + subtype，合法）。
     */
    private fun ensureForeground(): Boolean {
        // 不使用 UI 浏览态 repository.current()/snapshot：直接读取当前权威活跃任务快照。
        // 服务刚启动或任务已结束时给一条不含用户正文的占位前台通知，随后由权威流收口。
        val snapshot = runCatching {
            runBlocking {
                AppGraph.repository.latestActiveTask()?.let { active ->
                    AppGraph.repository.snapshotForTask(active.id)
                }
            }
        }.getOrNull() ?: TaskSnapshot(
            taskId = null,
            title = "小 D · 后台服务",
            phase = TaskPhase.RUNNING_BACKGROUND,
            headline = "后台服务正在恢复",
            detail = "正在读取权威任务状态",
            updatedAt = System.currentTimeMillis(),
        )
        return try {
            val notification = AppGraph.notifications.build(
                snapshot = snapshot,
                promoteTerminal = false,
            )
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "startForeground failed; stop service", e)
            startFailed = true
            stopSelf()
            false
        }
    }

    private fun closeoutTerminal(phase: TaskPhase, snapshot: TaskSnapshot) {
        for (step in TerminalFgsPolicy.closeoutSteps(phase)) {
            when (step) {
                TerminalFgsStep.REMOVE_FOREGROUND -> stopForeground(STOP_FOREGROUND_REMOVE)
                TerminalFgsStep.CANCEL_TASK_NOTIFICATION ->
                    AppGraph.notifications.cancelTaskNotification()

                TerminalFgsStep.DEMOTE_FAILED_ALERT ->
                    AppGraph.notifications.demoteFailedToStandardAlert(snapshot)

                TerminalFgsStep.STOP_SELF -> stopSelf()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (startFailed || !ensureForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        AppGraph.engine.ensureExecution()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        observeJob?.cancel()
        scope.cancel()
        // 不再 DETACH 留下孤儿 1001：FGS 摘除同时移除通知。
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AgentTaskService"
        private const val NOTIFICATION_ID = com.xiaod.agent.notify.NotificationController.TASK_NOTIFICATION_ID
        private const val TERMINAL_CLOSEOUT_DELAY_MS = 6_500L

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, AgentTaskService::class.java),
            )
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, AgentTaskService::class.java))
        }
    }
}
