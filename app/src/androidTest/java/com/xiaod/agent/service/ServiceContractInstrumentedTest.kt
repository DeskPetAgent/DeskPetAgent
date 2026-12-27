package com.xiaod.agent.service

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xiaod.agent.core.AppGraph
import com.xiaod.agent.core.AppPreferences
import com.xiaod.agent.core.model.ConfirmationActionType
import com.xiaod.agent.core.model.ConfirmationRequest
import com.xiaod.agent.core.model.ConfirmationStatus
import com.xiaod.agent.core.model.PlannedStep
import com.xiaod.agent.core.model.TaskAction
import com.xiaod.agent.core.model.TaskPhase
import com.xiaod.agent.core.model.TaskSnapshot
import com.xiaod.agent.notify.NotificationChannels
import com.xiaod.agent.notify.NotificationController
import com.xiaod.agent.notify.TaskActionReceiver
import com.xiaod.agent.ui.MainActivity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ServiceContractInstrumentedTest {

    @Test
    fun voiceStopReceiverIsNotExported() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val info = context.packageManager.getReceiverInfo(
            ComponentName(context, VoiceStopReceiver::class.java),
            PackageManager.GET_META_DATA,
        )
        assertFalse(info.exported)
    }

    @Test
    fun taskActionIntentsForDifferentActionsAreNotFilterEqual() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val confirm = TaskActionReceiver.newIntent(context, "TASK-1", "CFM-1", TaskAction.CONFIRM, "fp")
        val reject = TaskActionReceiver.newIntent(context, "TASK-1", "CFM-1", TaskAction.REJECT, "fp")
        assertFalse(confirm.filterEquals(reject))
        assertNotNull(confirm.data)
        assertTrue(confirm.data.toString().contains("TASK-1"))
        assertEquals(TaskActionReceiver.ACTION_CONFIRM, confirm.action)
        assertEquals("fp", confirm.getStringExtra(TaskActionReceiver.EXTRA_ACTION_FINGERPRINT))
    }

    @Test
    fun notificationControllerBuildsConfirmationNotificationWithActions() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        AppGraph.init(context)
        NotificationChannels.ensure(context)
        val controller = NotificationController(context, AppPreferences(context))
        val snapshot = TaskSnapshot(
            taskId = "TASK-NOTIFY",
            title = "测试",
            phase = TaskPhase.WAITING_CONFIRMATION,
            confirmation = ConfirmationRequest(
                id = "CFM-NOTIFY",
                taskId = "TASK-NOTIFY",
                stepId = "step-1",
                actionId = "act-1",
                title = "确认发送",
                actionSummary = "向「妈妈」发送「吃过了」",
                detail = "目标：妈妈\n正文：吃过了",
                actionType = ConfirmationActionType.SEND_MESSAGE,
                actionTarget = "妈妈",
                actionContent = "吃过了",
                actionFingerprint = "fp-notify",
                status = ConfirmationStatus.PENDING,
                createdAt = 1_000L,
            ),
            updatedAt = 1_000L,
        )
        val notification = controller.build(snapshot)
        assertNotNull(notification)
        assertTrue((notification.actions?.size ?: 0) >= 2)
    }

    @Test
    fun quickReopenForegroundServiceTwentyTimesDoesNotCrash() {
        // C 类仪器测试：仅本轮编译验证，待用户明确授权后在真机执行。
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        AppGraph.init(context)
        val activity = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        // 先造一条真实活跃任务并置为后台执行态，避免 AgentTaskService 因 isIdle 且无活跃任务立即 stopSelf。
        val taskId: String = runBlocking {
            AppGraph.repository.start()
            AppGraph.repository.awaitReady()
            val t = AppGraph.repository.createTask(
                prompt = "FGS 契约测试任务",
                title = "FGS 契约测试",
                plannedSteps = listOf(
                    PlannedStep(
                        title = "保持后台活跃",
                        detail = "供 FGS 快关快开契约测试驻留；外部动作仅用于让模拟执行器停在等待确认，不自动跑完。",
                        externalAction = true,
                        actionSummary = "FGS 契约测试占位动作（不执行真实外发）",
                        actionDetail = "目标：无\n正文：无\n仅用于让测试任务停留在 WAITING_CONFIRMATION，避免 1.2s 自动完成触发终态自停。",
                    ),
                ),
                isTestTask = true,
            )
            AppGraph.repository.markBackgroundRunning(
                taskId = t.id,
                headline = "FGS 契约测试中",
                detail = "保持活跃以防服务空停",
            )
            t.id
        }
        var completed = 0
        try {
            repeat(20) { round ->
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, AgentTaskService::class.java),
                )
                val deadline = System.currentTimeMillis() + 5_000L
                var foregroundSeen = false
                while (System.currentTimeMillis() < deadline) {
                    val running = am.getRunningServices(50).firstOrNull {
                        it.service.className == AgentTaskService::class.java.name
                    }
                    if (running != null && running.foreground) {
                        foregroundSeen = true
                        break
                    }
                    Thread.sleep(50L)
                }
                assertTrue("第 ${round + 1} 轮 AgentTaskService 未在 5s 内进入前台态", foregroundSeen)
                completed++
                context.stopService(Intent(context, AgentTaskService::class.java))
                // 等待上一轮服务真正退出运行列表，消除 AMS destroy 排程与下一轮 start 交错。
                val stopDeadline = System.currentTimeMillis() + 2_000L
                while (System.currentTimeMillis() < stopDeadline) {
                    val stillRunning = am.getRunningServices(50).any {
                        it.service.className == AgentTaskService::class.java.name
                    }
                    if (!stillRunning) break
                    Thread.sleep(40L)
                }
            }
        } finally {
            context.stopService(Intent(context, AgentTaskService::class.java))
            runBlocking {
                AppGraph.repository.cancelTask(taskId, "FGS 测试结束清理", "应用内")
            }
            instrumentation.runOnMainSync { activity.finish() }
        }
        assertEquals(20, completed)
    }
}
