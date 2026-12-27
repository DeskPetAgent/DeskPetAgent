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

class VoiceLogicTest {

    @Test
    fun `wake word needs two local hits in one transcript`() {
        assertTrue(VoiceCommandParser.hasWakeWord("小D小D"))
        assertTrue(VoiceCommandParser.hasWakeWord("小 d，小 d，帮我回妈妈"))
        assertTrue(VoiceCommandParser.hasWakeWord("小滴小滴"))
        assertTrue(VoiceCommandParser.hasWakeWord("小弟小弟"))
        assertFalse(VoiceCommandParser.hasWakeWord("小D"))
        assertFalse(VoiceCommandParser.hasWakeWord("视频里说了小D，但没有第二遍"))
        assertFalse(VoiceCommandParser.hasWakeWord("今天天气不错"))
    }

    @Test
    fun `wake prefix is stripped but a wake-only utterance creates no command`() {
        assertEquals(
            "帮我回妈妈，说吃过了",
            VoiceCommandParser.cleanCommand("小D小D，帮我回妈妈，说吃过了"),
        )
        assertEquals(
            "帮我回妈妈，说吃过了",
            VoiceCommandParser.cleanCommand("小弟小弟，帮我回妈妈，说吃过了"),
        )
        assertEquals(
            "给小弟发消息",
            VoiceCommandParser.cleanCommand("给小弟发消息"),
        )
        assertNull(VoiceCommandParser.cleanCommand("小D小D"))
        assertNull(VoiceCommandParser.cleanCommand("小弟小弟"))
        assertNull(VoiceCommandParser.cleanCommand("小D小D，。！"))
    }

    @Test
    fun `explicit negations always take precedence over confirmation phrases`() {
        assertEquals(
            VoiceConfirmationIntent.REJECT,
            VoiceCommandParser.parseConfirmation("不要确认发送"),
        )
        assertEquals(
            VoiceConfirmationIntent.REJECT,
            VoiceCommandParser.parseConfirmation("先别确认执行"),
        )
        assertEquals(
            VoiceConfirmationIntent.REJECT,
            VoiceCommandParser.parseConfirmation("不用确认发送"),
        )
        assertEquals(
            VoiceConfirmationIntent.REJECT,
            VoiceCommandParser.parseConfirmation("别确认执行了"),
        )
        assertEquals(
            VoiceConfirmationIntent.REJECT,
            VoiceCommandParser.parseConfirmation("暂不发送"),
        )
        assertEquals(
            VoiceConfirmationIntent.REJECT,
            VoiceCommandParser.parseConfirmation("不发了"),
        )
        assertEquals(
            VoiceConfirmationIntent.REJECT,
            VoiceCommandParser.parseConfirmation("算了，别发了"),
        )
        assertEquals(
            VoiceConfirmationIntent.CANCEL,
            VoiceCommandParser.parseConfirmation("取消"),
        )
        assertEquals(
            VoiceConfirmationIntent.NONE,
            VoiceCommandParser.parseConfirmation("确认"),
        )
        assertEquals(
            VoiceConfirmationIntent.NONE,
            VoiceCommandParser.parseConfirmation("今天视频挺好看"),
        )
        assertEquals(
            VoiceConfirmationIntent.CONFIRM,
            VoiceCommandParser.parseConfirmation("发吧"),
        )
    }

    @Test
    fun `strict confirmation rejects single wake hit and trailing wake chatter`() {
        assertEquals(
            VoiceConfirmationIntent.NONE,
            VoiceCommandParser.parseConfirmation(
                raw = "发吧",
                target = "妈妈",
                content = "吃过了",
                strictContext = true,
            ),
        )
        assertEquals(
            VoiceConfirmationIntent.NONE,
            VoiceCommandParser.parseConfirmation(
                raw = "小D，发吧",
                target = "妈妈",
                content = "吃过了",
                strictContext = true,
            ),
        )
        assertEquals(
            VoiceConfirmationIntent.NONE,
            VoiceCommandParser.parseConfirmation(
                raw = "发吧，小D",
                target = "妈妈",
                content = "吃过了",
                strictContext = true,
            ),
        )
        assertEquals(
            VoiceConfirmationIntent.NONE,
            VoiceCommandParser.parseConfirmation(
                raw = "发吧，小D小D",
                target = "妈妈",
                content = "吃过了",
                strictContext = true,
            ),
        )
        assertEquals(
            VoiceConfirmationIntent.CONFIRM,
            VoiceCommandParser.parseConfirmation(
                raw = "给妈妈发吧",
                target = "妈妈",
                content = "吃过了",
                strictContext = true,
            ),
        )
        assertEquals(
            VoiceConfirmationIntent.CONFIRM,
            VoiceCommandParser.parseConfirmation(
                raw = "给妈妈发把",
                target = "妈妈",
                content = "吃过了",
                strictContext = true,
            ),
        )
        assertEquals(
            VoiceConfirmationIntent.CONFIRM,
            VoiceCommandParser.parseConfirmation(
                raw = "小D小D，发吧",
                target = "妈妈",
                content = "吃过了",
                strictContext = true,
            ),
        )
    }

    @Test
    fun `manual tap only policy blocks all voice confirmations unconditionally`() {
        for (state in listOf(
            VoiceStandbyState.STANDBY,
            VoiceStandbyState.LISTENING_COMMAND,
            VoiceStandbyState.AWAITING_CONFIRM_SPEAKING,
        )) {
            val gate = VoiceConfirmationGate.check(
                snapshot = snapshot(),
                binding = binding(),
                state = state,
                now = 2_000L,
                echoGuardUntil = 1_500L,
            )
            assertFalse(gate.allowed)
            assertTrue(gate.reason.contains("手动点击"))
        }
    }

    @Test
    fun `echo guard blocks exactly through the post TTS window`() {
        val guard = VoiceEchoGuard.guardUntil(1_000L)
        assertEquals(1_450L, guard)
        assertFalse(VoiceEchoGuard.canListen(1_449L, guard))
        assertTrue(VoiceEchoGuard.canListen(1_450L, guard))
        assertEquals(0L, VoiceEchoGuard.guardUntil(0L))
    }

    @Test
    fun `uncertain recovery is never voice confirmable`() {
        val uncertain = snapshot().copy(
            confirmation = confirmation().copy(uncertainRecovery = true),
        )
        val result = VoiceConfirmationGate.check(
            snapshot = uncertain,
            binding = binding(),
            state = VoiceStandbyState.AWAITING_CONFIRM_SPEAKING,
            now = 2_000L,
            echoGuardUntil = 1_500L,
        )
        assertFalse(result.allowed)
        assertTrue(result.reason.contains("应用内核对"))
    }

    @Test
    fun `voice state machine covers standby, direct listen, manual confirm announce, and lifecycle`() {
        var state = VoiceStateMachine.reduce(VoiceStandbyState.OFF, VoiceEvent.START)
        assertEquals(VoiceStandbyState.STARTING, state)
        state = VoiceStateMachine.reduce(state, VoiceEvent.READY)
        assertEquals(VoiceStandbyState.STANDBY, state)
        state = VoiceStateMachine.reduce(state, VoiceEvent.WAKE)
        assertEquals(VoiceStandbyState.WAKE_ACK, state)
        state = VoiceStateMachine.reduce(state, VoiceEvent.ACK_DONE)
        assertEquals(VoiceStandbyState.LISTENING_COMMAND, state)
        state = VoiceStateMachine.reduce(state, VoiceEvent.COMMAND_SUBMITTED)
        assertEquals(VoiceStandbyState.PROCESSING, state)
        state = VoiceStateMachine.reduce(state, VoiceEvent.CONFIRMATION_PENDING)
        assertEquals(VoiceStandbyState.AWAITING_CONFIRM_SPEAKING, state)
        state = VoiceStateMachine.reduce(state, VoiceEvent.CONFIRM_ANNOUNCED)
        assertEquals(VoiceStandbyState.STANDBY, state)
        state = VoiceStateMachine.reduce(state, VoiceEvent.DIRECT_LISTEN)
        assertEquals(VoiceStandbyState.LISTENING_COMMAND, state)
        state = VoiceStateMachine.reduce(state, VoiceEvent.SCREEN_OFF)
        assertEquals(VoiceStandbyState.PAUSED_LOCKED, state)
        state = VoiceStateMachine.reduce(state, VoiceEvent.USER_PRESENT)
        assertEquals(VoiceStandbyState.STARTING, state)
        state = VoiceStateMachine.reduce(state, VoiceEvent.BACKGROUND_RESTRICTED)
        assertEquals(VoiceStandbyState.STOPPED_BACKGROUND_RESTRICTED, state)
        state = VoiceStateMachine.reduce(state, VoiceEvent.PERMISSION_REVOKED)
        assertEquals(VoiceStandbyState.STOPPED_PERMISSION_REVOKED, state)
        state = VoiceStateMachine.reduce(state, VoiceEvent.UNAVAILABLE)
        assertEquals(VoiceStandbyState.STOPPED_UNAVAILABLE, state)
        state = VoiceStateMachine.reduce(VoiceStandbyState.STANDBY, VoiceEvent.ERROR)
        assertEquals(VoiceStandbyState.ERROR, state)
        assertEquals(VoiceStandbyState.OFF, VoiceStateMachine.reduce(state, VoiceEvent.STOP))
    }

    @Test
    fun `TTS confirmation announces target, content, and manual tap requirement`() {
        val script = VoiceTtsScripts.confirmation(confirmation())
        assertTrue(script.contains("妈妈"))
        assertTrue(script.contains("吃过了"))
        assertTrue(script.contains("手动点击"))
        assertTrue(script.contains("不支持语音"))
    }

    @Test
    fun `embedded sherpa capability is usable without cloud fallback and no-comma asr binds properly`() {
        val embedded = VoiceCapability(
            apiSupported = true,
            recognitionAvailable = true,
            onDeviceAvailable = true,
            embeddedOfflineAvailable = true,
            systemOnDeviceAvailable = false,
        )
        assertTrue(embedded.usable)
        assertTrue(embedded.summary.contains("Sherpa"))

        val unavailable = VoiceCapability(
            apiSupported = false,
            recognitionAvailable = false,
            onDeviceAvailable = false,
            embeddedOfflineAvailable = false,
            systemOnDeviceAvailable = false,
        )
        assertFalse(unavailable.usable)
        assertTrue(unavailable.summary.contains("禁止云端回退"))

        val noComma = com.xiaod.agent.core.engine.TaskIntentParser.parse("帮我回妈妈说吃过了")
        assertEquals("妈妈", noComma.target)
        assertEquals("吃过了", noComma.content)
        assertEquals(ConfirmationActionType.SEND_MESSAGE, noComma.actionType)
    }

    private fun snapshot(): TaskSnapshot = TaskSnapshot(
        taskId = "XD-VOICE-1",
        title = "语音任务",
        phase = TaskPhase.WAITING_CONFIRMATION,
        confirmation = confirmation(),
        updatedAt = 1_000L,
        sequence = 1L,
    )

    private fun confirmation(): ConfirmationRequest = ConfirmationRequest(
        id = "CFM-VOICE-1",
        taskId = "XD-VOICE-1",
        stepId = "XD-VOICE-1-S2",
        actionId = "XD-VOICE-1-S2",
        title = "确认发送",
        actionSummary = "向「妈妈」发送「吃过了」",
        detail = "目标：妈妈\n正文：吃过了",
        actionType = ConfirmationActionType.SEND_MESSAGE,
        actionTarget = "妈妈",
        actionContent = "吃过了",
        actionFingerprint = "fp-voice-1",
        status = ConfirmationStatus.PENDING,
        createdAt = 1_000L,
    )

    private fun binding(): VoiceConfirmationBinding = VoiceConfirmationBinding(
        taskId = "XD-VOICE-1",
        confirmationId = "CFM-VOICE-1",
        actionFingerprint = "fp-voice-1",
        target = "妈妈",
        content = "吃过了",
    )
}
