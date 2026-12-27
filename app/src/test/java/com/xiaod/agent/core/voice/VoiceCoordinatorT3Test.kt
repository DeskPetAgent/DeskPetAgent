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

class VoiceCoordinatorT3Test {

    @Test
    fun `bound task timeout keeps standby then wake ack reaches confirmation speaking and returns to standby`() {
        var now = 1_000L
        val coordinator = VoiceSessionCoordinator { now }
        coordinator.standbyPreferred = true
        coordinator.transition(VoiceEvent.START, "starting")
        coordinator.transition(VoiceEvent.READY, "standby")
        coordinator.transition(VoiceEvent.DIRECT_LISTEN, "listening")
        val sub = coordinator.beginCommandSubmission()
        assertTrue(coordinator.onTaskBound(sub, "TASK-1"))
        assertEquals(VoiceStandbyState.PROCESSING, coordinator.snapshot.state)

        // 8s 超时回 STANDBY 且保留 voiceTaskId。
        val timeoutMessage = coordinator.shouldBindOnTaskTimeout()
        assertTrue(timeoutMessage.contains("仍在后台处理"))
        assertEquals("TASK-1", coordinator.voiceTaskId)
        coordinator.transition(VoiceEvent.READY, timeoutMessage)
        assertEquals(VoiceStandbyState.STANDBY, coordinator.snapshot.state)
        assertEquals("TASK-1", coordinator.snapshot.taskId)

        // WAKE -> WAKE_ACK -> CONFIRMATION_PENDING -> AWAITING_CONFIRM_SPEAKING。
        coordinator.transition(VoiceEvent.WAKE, "在呢，请说指令")
        assertEquals(VoiceStandbyState.WAKE_ACK, coordinator.snapshot.state)
        coordinator.transition(
            VoiceEvent.CONFIRMATION_PENDING,
            "请手动点击屏幕或通知栏确认卡完成发送",
            taskId = "TASK-1",
            confirmationId = "CFM-1",
        )
        assertEquals(VoiceStandbyState.AWAITING_CONFIRM_SPEAKING, coordinator.snapshot.state)
        assertEquals("CFM-1", coordinator.snapshot.confirmationId)

        // 播报完成 CONFIRM_ANNOUNCED 回 STANDBY 且无残留 inFlight。
        coordinator.markConfirmationAnnounced("CFM-1")
        coordinator.transition(VoiceEvent.CONFIRM_ANNOUNCED, "manual tap")
        assertEquals(VoiceStandbyState.STANDBY, coordinator.snapshot.state)
        assertNull(coordinator.inFlightConfirmationId)
        assertEquals("TASK-1", coordinator.voiceTaskId)
    }

    @Test
    fun `locked screen does not consume confirmation id and unlock replay announces exactly once`() {
        var now = 5_000L
        val coordinator = VoiceSessionCoordinator { now }
        coordinator.standbyPreferred = true
        coordinator.transition(VoiceEvent.START, "starting")
        coordinator.transition(VoiceEvent.READY, "standby")
        val sub = coordinator.beginCommandSubmission()
        coordinator.onTaskBound(sub, "TASK-1")
        coordinator.transition(VoiceEvent.READY, "standby")

        val pending = snapshot("TASK-1", "CFM-1")
        // 锁屏：谓词拦截，不消费确认 ID。
        assertFalse(canSpeakConfirmationAloud(coordinator.snapshot.state, true, true))
        assertNull(coordinator.inFlightConfirmationId)
        assertNull(coordinator.lastAnnouncedConfirmationId)
        assertEquals("CFM-1", coordinator.canAnnounceConfirmation(pending)?.id)

        // 解锁重放：可外放 -> 只起播一次 -> 成功完成才记账。
        assertTrue(canSpeakConfirmationAloud(coordinator.snapshot.state, false, true))
        assertEquals("CFM-1", coordinator.canAnnounceConfirmation(pending)?.id)
        assertTrue(coordinator.beginAnnouncement("CFM-1"))
        assertFalse(coordinator.beginAnnouncement("CFM-1"))
        coordinator.completeAnnouncement("CFM-1", success = true)
        assertNull(coordinator.inFlightConfirmationId)
        assertEquals("CFM-1", coordinator.lastAnnouncedConfirmationId)
        assertNull(coordinator.canAnnounceConfirmation(pending))

        // 失败不记账，允许重试。
        val next = snapshot("TASK-1", "CFM-2")
        assertEquals("CFM-2", coordinator.canAnnounceConfirmation(next)?.id)
        assertTrue(coordinator.beginAnnouncement("CFM-2"))
        coordinator.completeAnnouncement("CFM-2", success = false)
        assertNull(coordinator.inFlightConfirmationId)
        assertEquals("CFM-2", coordinator.canAnnounceConfirmation(next)?.id)
    }

    @Test
    fun `reset task binding and finished task clear snapshot taskId in sync with voiceTaskId`() {
        var now = 9_000L
        val coordinator = VoiceSessionCoordinator { now }
        coordinator.transition(VoiceEvent.START, "starting")
        coordinator.transition(VoiceEvent.READY, "standby")
        val sub = coordinator.beginCommandSubmission()
        coordinator.onTaskBound(sub, "TASK-SYNC")
        assertEquals("TASK-SYNC", coordinator.snapshot.taskId)

        coordinator.resetTaskBinding()
        assertNull(coordinator.voiceTaskId)
        assertNull(coordinator.snapshot.taskId)

        val sub2 = coordinator.beginCommandSubmission()
        coordinator.onTaskBound(sub2, "TASK-SYNC-2")
        assertEquals("TASK-SYNC-2", coordinator.snapshot.taskId)
        assertTrue(coordinator.clearBoundTaskIfFinished(snapshot("TASK-SYNC-2", "CFM-9", TaskPhase.COMPLETED)))
        assertNull(coordinator.voiceTaskId)
        assertNull(coordinator.snapshot.taskId)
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
