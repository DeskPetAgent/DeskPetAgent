package com.xiaod.agent.core.state

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xiaod.agent.core.data.XiaoDDatabase
import com.xiaod.agent.core.model.ConfirmationActionType
import com.xiaod.agent.core.model.PlannedStep
import com.xiaod.agent.core.model.TaskPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * C 类 Room 集成断言：代码已实现并通过编译验证，待用户授权设备执行（本轮未上机运行）。
 * 覆盖 M4：复用已有 PENDING 确认卡时必须回写任务 activeConfirmationId 与 WAITING_CONFIRMATION。
 */
@RunWith(AndroidJUnit4::class)
class TaskStateRepositoryInstrumentedTest {

    @Test
    fun reusePendingConfirmationRestoresTaskPhaseAndActiveConfirmationId() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, XiaoDDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val repo = TaskStateRepository(db, CoroutineScope(SupervisorJob() + Dispatchers.IO))
        try {
            val task = repo.createTask(
                prompt = "帮我给妈妈发消息说吃过了",
                title = "给妈妈发消息",
                plannedSteps = listOf(
                    PlannedStep(
                        title = "发送消息",
                        detail = "向妈妈发送吃过了",
                        externalAction = true,
                        actionSummary = "向「妈妈」发送「吃过了」",
                        actionDetail = "目标：妈妈\n正文：吃过了",
                        actionType = ConfirmationActionType.SEND_MESSAGE,
                    ),
                ),
            )
            val first = repo.requestConfirmation(
                taskId = task.id,
                stepId = null,
                actionId = "call-m4",
                title = "DeepSeek 请求执行外部动作",
                actionSummary = "向「妈妈」发送「吃过了」",
                detail = "目标：妈妈\n正文：吃过了",
                actionType = ConfirmationActionType.SEND_MESSAGE,
                actionTarget = "妈妈",
                actionContent = "吃过了",
            )
            assertNotNull(first)
            first!!

            // 模拟复用前任务被其他路径改成运行态且 activeConfirmationId 丢失。
            val dao = db.agentDao()
            val entity = dao.task(task.id)!!
            dao.updateTask(
                entity.copy(
                    phase = TaskPhase.RUNNING_BACKGROUND.name,
                    activeConfirmationId = null,
                ),
            )
            assertEquals(TaskPhase.RUNNING_BACKGROUND, repo.getTask(task.id)?.phase)

            // 同动作同指纹再次请求 → 复用同一张卡，并回写 phase / activeConfirmationId。
            val second = repo.requestConfirmation(
                taskId = task.id,
                stepId = null,
                actionId = "call-m4",
                title = "DeepSeek 请求执行外部动作",
                actionSummary = "向「妈妈」发送「吃过了」",
                detail = "目标：妈妈\n正文：吃过了",
                actionType = ConfirmationActionType.SEND_MESSAGE,
                actionTarget = "妈妈",
                actionContent = "吃过了",
            )
            assertEquals(first.id, second?.id)
            val after = repo.getTask(task.id)!!
            assertEquals(TaskPhase.WAITING_CONFIRMATION, after.phase)
            assertEquals(first.id, after.activeConfirmationId)

            // 终态任务不允许被拉回待确认态。
            repo.cancelTask(task.id, "测试结束", "应用内")
            assertTrue(!repo.ensureTaskWaitingForConfirmation(task.id, first.id))
            assertEquals(TaskPhase.CANCELLED, repo.getTask(task.id)?.phase)
        } finally {
            db.close()
        }
    }
}
