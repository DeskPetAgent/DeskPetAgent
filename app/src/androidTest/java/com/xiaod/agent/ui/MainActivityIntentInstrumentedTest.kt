package com.xiaod.agent.ui

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xiaod.agent.core.AppGraph
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * C 类仪器测试（仅编译验证，待用户授权真机执行）。
 */
@RunWith(AndroidJUnit4::class)
class MainActivityIntentInstrumentedTest {

    @Test
    fun wrongTypeTaskExtraDoesNotCrashActivity() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        AppGraph.init(context)
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
            putExtra(MainActivity.EXTRA_TASK_ID, 12345)
        }
        val activity = instrumentation.startActivitySync(intent)
        assertNotNull(activity)
        instrumentation.runOnMainSync { activity.finish() }
    }

    @Test
    fun nonexistentTaskIdDoesNotChangeCurrentTask() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        AppGraph.init(context)
        runBlocking { AppGraph.repository.awaitReady() }
        val before = AppGraph.repository.snapshot.value.taskId
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
            data = android.net.Uri.parse("xiaod://task/not-exist-task-id")
        }
        val activity = instrumentation.startActivitySync(intent)
        assertNotNull(activity)
        Thread.sleep(500L)
        assertEquals(before, AppGraph.repository.snapshot.value.taskId)
        instrumentation.runOnMainSync { activity.finish() }
    }
}
