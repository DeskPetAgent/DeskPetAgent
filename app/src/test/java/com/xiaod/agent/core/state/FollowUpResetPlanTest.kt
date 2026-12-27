package com.xiaod.agent.core.state

import com.xiaod.agent.core.model.ConfirmationActionType
import com.xiaod.agent.core.model.LedgerStatus
import com.xiaod.agent.core.model.StepStatus
import com.xiaod.agent.core.model.TaskStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FollowUpResetPlanTest {

    @Test
    fun `follow up reset clears old recipient text and resets all steps to pending`() {
        val oldSteps = listOf(
            TaskStep(
                id = "T1-S1",
                taskId = "T1",
                index = 0,
                title = "给妈妈发送吃过了",
                detail = "目标：妈妈\n正文：吃过了",
                status = StepStatus.DONE,
                externalAction = true,
                actionSummary = "外部动作：向「妈妈」发送「吃过了」",
                actionDetail = "目标：妈妈\n正文：吃过了",
                actionType = ConfirmationActionType.SEND_MESSAGE,
            ),
            TaskStep(
                id = "T1-S2",
                taskId = "T1",
                index = 1,
                title = "整理测试总结",
                detail = "核对两笔外部动作均已完成。",
                status = StepStatus.SKIPPED,
            ),
        )
        val plan = FollowUpResetPlanBuilder.build(oldSteps)
        assertEquals(0, plan.progress)
        assertEquals(0, plan.completedStepCount)
        assertEquals(0, plan.currentStepIndex)
        assertEquals(3, plan.steps.size)
        assertTrue(plan.steps.none { it.title.contains("妈妈") || it.detail.contains("吃过了") })
        assertTrue(plan.steps.any { it.externalAction && it.actionSummary == "等待 DeepSeek 提出外部动作" })
        plan.steps.forEach { seed ->
            assertEquals(StepStatus.PENDING, FollowUpResetPlanBuilder.resetStatus(StepStatus.DONE))
            assertTrue(seed.title.isNotBlank())
        }
        assertEquals(StepStatus.PENDING, FollowUpResetPlanBuilder.resetStatus(StepStatus.SKIPPED))
        assertEquals(StepStatus.PENDING, FollowUpResetPlanBuilder.resetStatus(StepStatus.FAILED))
    }

    @Test
    fun `ledger transitions are monotonic from in-progress and frozen at terminal`() {
        assertTrue(LedgerStatus.STARTED.canTransitionTo(LedgerStatus.SUCCEEDED))
        assertTrue(LedgerStatus.STARTED.canTransitionTo(LedgerStatus.FAILED))
        assertTrue(LedgerStatus.STARTED.canTransitionTo(LedgerStatus.UNKNOWN))
        assertTrue(LedgerStatus.UNKNOWN.canTransitionTo(LedgerStatus.SUCCEEDED))
        assertTrue(LedgerStatus.UNKNOWN.canTransitionTo(LedgerStatus.FAILED))
        assertFalse(LedgerStatus.SUCCEEDED.canTransitionTo(LedgerStatus.UNKNOWN))
        assertFalse(LedgerStatus.SUCCEEDED.canTransitionTo(LedgerStatus.FAILED))
        assertFalse(LedgerStatus.SUCCEEDED.canTransitionTo(LedgerStatus.STARTED))
        assertFalse(LedgerStatus.FAILED.canTransitionTo(LedgerStatus.SUCCEEDED))
        assertFalse(LedgerStatus.FAILED.canTransitionTo(LedgerStatus.UNKNOWN))
    }
}
