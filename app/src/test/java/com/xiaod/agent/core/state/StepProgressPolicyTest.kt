package com.xiaod.agent.core.state

import com.xiaod.agent.core.model.ConfirmationActionType
import com.xiaod.agent.core.model.StepStatus
import com.xiaod.agent.core.model.TaskStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StepProgressPolicyTest {

    @Test
    fun `autoCompleteWhenAllDone false keeps task running even when all steps done`() {
        val steps = listOf(
            step("s1", 0, StepStatus.DONE),
            step("s2", 1, StepStatus.DONE),
            step("s3", 2, StepStatus.RUNNING),
        )
        val plan = StepProgressPolicy.decideCompletion(steps, "s3", autoCompleteWhenAllDone = false)
        assertTrue(plan.apply)
        assertEquals(3, plan.doneCount)
        assertEquals(3, plan.totalCount)
        assertEquals(100, plan.progress)
        assertFalse(plan.taskCompleted)
        assertEquals(null, plan.nextPendingIndex)
    }

    @Test
    fun `autoCompleteWhenAllDone true completes task when all steps done`() {
        val steps = listOf(
            step("s1", 0, StepStatus.DONE),
            step("s2", 1, StepStatus.RUNNING),
        )
        val plan = StepProgressPolicy.decideCompletion(steps, "s2", autoCompleteWhenAllDone = true)
        assertTrue(plan.apply)
        assertTrue(plan.taskCompleted)
        assertEquals(100, plan.progress)
    }

    @Test
    fun `done and skipped steps are never reversed to done or waiting`() {
        val steps = listOf(
            step("s1", 0, StepStatus.DONE),
            step("s2", 1, StepStatus.SKIPPED),
            step("s3", 2, StepStatus.PENDING),
        )
        assertFalse(StepProgressPolicy.decideCompletion(steps, "s1", true).apply)
        assertFalse(StepProgressPolicy.decideCompletion(steps, "s2", true).apply)
        val pendingPlan = StepProgressPolicy.decideCompletion(steps, "s3", true)
        assertTrue(pendingPlan.apply)
        assertEquals(2, pendingPlan.doneCount)
        assertEquals(3, pendingPlan.totalCount)
        assertFalse(pendingPlan.taskCompleted)
        assertEquals(66, pendingPlan.progress)

        assertEquals(StepStatus.DONE, StepProgressPolicy.statusAfterConfirmationRequest(StepStatus.DONE))
        assertEquals(StepStatus.SKIPPED, StepProgressPolicy.statusAfterConfirmationRequest(StepStatus.SKIPPED))
        assertEquals(StepStatus.WAITING_CONFIRMATION, StepProgressPolicy.statusAfterConfirmationRequest(StepStatus.PENDING))
        assertEquals(StepStatus.WAITING_CONFIRMATION, StepProgressPolicy.statusAfterConfirmationRequest(StepStatus.RUNNING))
        assertEquals(StepStatus.WAITING_CONFIRMATION, StepProgressPolicy.statusAfterConfirmationRequest(StepStatus.FAILED))
    }

    private fun step(id: String, index: Int, status: StepStatus): TaskStep = TaskStep(
        id = id,
        taskId = "T1",
        index = index,
        title = "步骤$index",
        detail = "详情",
        status = status,
        externalAction = false,
        actionType = ConfirmationActionType.EXTERNAL_ACTION,
    )
}
