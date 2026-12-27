package com.xiaod.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingVoiceActionTest {

    @Test
    fun `persisted key round trips for every type`() {
        PendingVoiceActionType.entries.forEach { type ->
            val key = type.toPersistedKey()
            assertEquals(type, PendingVoiceActionType.fromPersistedKey(key))
        }
    }

    @Test
    fun `persisted keys are explicit stable strings`() {
        assertEquals("voice_standby", PendingVoiceActionType.VOICE_STANDBY.toPersistedKey())
        assertEquals("single_turn_voice", PendingVoiceActionType.SINGLE_TURN_VOICE.toPersistedKey())
        assertEquals("voice_reopen", PendingVoiceActionType.VOICE_REOPEN.toPersistedKey())
    }

    @Test
    fun `unknown or null persisted key falls back to null`() {
        assertNull(PendingVoiceActionType.fromPersistedKey(null))
        assertNull(PendingVoiceActionType.fromPersistedKey(""))
        assertNull(PendingVoiceActionType.fromPersistedKey("VOICE_STANDBY"))
        assertNull(PendingVoiceActionType.fromPersistedKey("unknown"))
    }

    @Test
    fun `voice reopen nonce accepts only the current process token`() {
        val issued = VoiceReopenNonce.issue()
        assertTrue(issued.length >= 32)
        assertTrue(VoiceReopenNonce.isValid(issued))
        assertFalse(VoiceReopenNonce.isValid(null))
        assertFalse(VoiceReopenNonce.isValid(""))
        assertFalse(VoiceReopenNonce.isValid(issued.dropLast(1)))
        assertFalse(VoiceReopenNonce.isValid("not-a-process-nonce"))
    }
}
