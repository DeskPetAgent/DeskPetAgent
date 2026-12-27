package com.xiaod.agent.service

import com.xiaod.agent.core.model.TaskPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalFgsPolicyTest {

    @Test
    fun `failed closeout removes foreground and task notification before demoting standard alert`() {
        assertEquals(
            listOf(
                TerminalFgsStep.REMOVE_FOREGROUND,
                TerminalFgsStep.CANCEL_TASK_NOTIFICATION,
                TerminalFgsStep.DEMOTE_FAILED_ALERT,
                TerminalFgsStep.STOP_SELF,
            ),
            TerminalFgsPolicy.closeoutSteps(TaskPhase.FAILED),
        )
    }

    @Test
    fun `non failed terminal closeout only removes foreground and notification then stops`() {
        for (phase in listOf(TaskPhase.COMPLETED, TaskPhase.REJECTED, TaskPhase.CANCELLED)) {
            assertEquals(
                "phase=$phase",
                listOf(
                    TerminalFgsStep.REMOVE_FOREGROUND,
                    TerminalFgsStep.CANCEL_TASK_NOTIFICATION,
                    TerminalFgsStep.STOP_SELF,
                ),
                TerminalFgsPolicy.closeoutSteps(phase),
            )
        }
        for (phase in listOf(TaskPhase.IDLE, TaskPhase.RUNNING_BACKGROUND, TaskPhase.WAITING_CONFIRMATION)) {
            assertTrue(TerminalFgsPolicy.closeoutSteps(phase).isEmpty())
        }
    }

    @Test
    fun `closeout only runs when no other active task exists`() {
        assertTrue(TerminalFgsPolicy.canCloseoutNow("TASK-A", TaskPhase.COMPLETED, null))
        assertTrue(TerminalFgsPolicy.canCloseoutNow("TASK-A", TaskPhase.FAILED, "TASK-A"))
        assertFalse(TerminalFgsPolicy.canCloseoutNow("TASK-A", TaskPhase.COMPLETED, "TASK-B"))
        assertFalse(TerminalFgsPolicy.canCloseoutNow("TASK-A", TaskPhase.RUNNING_BACKGROUND, null))
    }
}
