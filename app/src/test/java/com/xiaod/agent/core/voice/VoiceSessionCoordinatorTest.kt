package com.xiaod.agent.core.voice

import com.xiaod.agent.core.model.ConfirmationActionType
import com.xiaod.agent.core.model.ConfirmationRequest
import com.xiaod.agent.core.model.ConfirmationStatus
import com.xiaod.agent.core.model.TaskPhase
import com.xiaod.agent.core.model.TaskSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceSessionCoordinatorTest {

    @Test
    fun `command submission binds strictly by matching submissionId and rejects stale binding`() {
        var now = 1_000L
        val coordinator = VoiceSessionCoordinator { now }
        coordinator.standbyPreferred = true
        coordinator.transition(VoiceEvent.START, "starting")
        coordinator.transition(VoiceEvent.READY, "standby")
        coordinator.transition(VoiceEvent.DIRECT_LISTEN, "listening")

        val sub1 = coordinator.beginCommandSubmission()
        now += 100L
        val sub2 = coordinator.beginCommandSubmission()

        assertFalse(coordinator.onTaskBound(sub1, "TASK-OLD"))
        assertNull(coordinator.voiceTaskId)

        assertTrue(coordinator.onTaskBound(sub2, "TASK-NEW"))
        assertEquals("TASK-NEW", coordinator.voiceTaskId)
        assertFalse(coordinator.awaitingTaskBinding)
        assertEquals("TASK-NEW", coordinator.snapshot.taskId)
    }

    @Test
    fun `confirmation announcement fires once per confirmationId and respects manual-only end state`() {
        val coordinator = VoiceSessionCoordinator { 5_000L }
        coordinator.standbyPreferred = true
        coordinator.transition(VoiceEvent.START, "starting")
        coordinator.transition(VoiceEvent.READY, "standby")
        coordinator.transition(VoiceEvent.DIRECT_LISTEN, "listening")
        val sub = coordinator.beginCommandSubmission()
        assertTrue(coordinator.onTaskBound(sub, "TASK-1"))

        val pending = snapshot(taskId = "TASK-1", confId = "CFM-1")
        val found = coordinator.canAnnounceConfirmation(pending)
        assertEquals("CFM-1", found?.id)

        coordinator.markConfirmationAnnounced("CFM-1")
        assertNull(coordinator.canAnnounceConfirmation(pending))

        coordinator.transition(VoiceEvent.CONFIRMATION_PENDING, "announcing", confirmationId = "CFM-1")
        assertEquals(VoiceStandbyState.AWAITING_CONFIRM_SPEAKING, coordinator.snapshot.state)

        coordinator.transition(VoiceEvent.CONFIRM_ANNOUNCED, "manual tap")
        assertEquals(VoiceStandbyState.STANDBY, coordinator.snapshot.state)
    }

    @Test
    fun `timeout distinguishes bound active task from unbound creation timeout`() {
        val coordinator = VoiceSessionCoordinator { 1_000L }
        coordinator.transition(VoiceEvent.START, "starting")
        coordinator.transition(VoiceEvent.DIRECT_LISTEN, "listening")

        val unboundSub = coordinator.beginCommandSubmission()
        assertTrue(coordinator.shouldBindOnTaskTimeout().contains("没有取到新任务"))
        assertFalse(coordinator.onTaskBound(unboundSub, "TASK-LATE"))

        val boundSub = coordinator.beginCommandSubmission()
        assertTrue(coordinator.onTaskBound(boundSub, "TASK-ACTIVE"))
        assertTrue(coordinator.shouldBindOnTaskTimeout().contains("仍在后台处理"))
    }

    @Test
    fun `permission revoke and unavailable transition reset standby preference and clear enabled flag`() {
        val coordinator = VoiceSessionCoordinator { 2_000L }
        coordinator.standbyPreferred = true
        coordinator.transition(VoiceEvent.START, "starting", enabled = true)
        coordinator.transition(VoiceEvent.READY, "standby", enabled = true)
        assertTrue(coordinator.snapshot.enabled)

        coordinator.transition(VoiceEvent.PERMISSION_REVOKED, "revoked")
        assertEquals(VoiceStandbyState.STOPPED_PERMISSION_REVOKED, coordinator.snapshot.state)
        assertFalse(coordinator.snapshot.enabled)
        assertFalse(coordinator.standbyPreferred)
    }

    @Test
    fun `terminal task clears bound taskId cleanly`() {
        val coordinator = VoiceSessionCoordinator { 3_000L }
        coordinator.transition(VoiceEvent.START, "starting")
        coordinator.transition(VoiceEvent.DIRECT_LISTEN, "listening")
        val sub = coordinator.beginCommandSubmission()
        coordinator.onTaskBound(sub, "TASK-DONE")

        assertFalse(coordinator.clearBoundTaskIfFinished(snapshot("TASK-OTHER", "CFM-X", TaskPhase.COMPLETED)))
        assertEquals("TASK-DONE", coordinator.voiceTaskId)

        assertTrue(coordinator.clearBoundTaskIfFinished(snapshot("TASK-DONE", "CFM-1", TaskPhase.COMPLETED)))
        assertNull(coordinator.voiceTaskId)
    }

    private fun snapshot(
        taskId: String,
        confId: String,
        phase: TaskPhase = TaskPhase.WAITING_CONFIRMATION,
    ): TaskSnapshot = TaskSnapshot(
        taskId = taskId,
        title = "测试任务",
        phase = phase,
        confirmation = ConfirmationRequest(
            id = confId,
            taskId = taskId,
            stepId = "$taskId-S4",
            actionId = "$taskId-S4",
            title = "确认发送",
            actionSummary = "向「妈妈」发送「吃过了」",
            detail = "目标：妈妈\n正文：吃过了",
            actionType = ConfirmationActionType.SEND_MESSAGE,
            actionTarget = "妈妈",
            actionContent = "吃过了",
            actionFingerprint = "fp-$taskId",
            status = ConfirmationStatus.PENDING,
            createdAt = 1_000L,
        ),
        updatedAt = 1_000L,
        sequence = 1L,
    )
}
