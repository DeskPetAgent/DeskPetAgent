package com.xiaod.agent.notify

import com.xiaod.agent.core.voice.VoiceSnapshot
import com.xiaod.agent.core.voice.VoiceStandbyState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceIslandTest {
    private val standby = VoiceSnapshot(
        state = VoiceStandbyState.STANDBY, enabled = true, message = "私密口述", taskId = "private_task",
    )

    @Test
    fun standbyYieldsToTasksAndDoesNotPromoteSingleTurnDictation() {
        assertEquals("待命", FocusParamJson.voiceLabel(standby, true))
        assertNull(FocusParamJson.voiceLabel(standby, false))
        val listening = standby.copy(state = VoiceStandbyState.LISTENING_COMMAND)
        assertEquals("在听", FocusParamJson.voiceLabel(listening, true))
        assertNull(FocusParamJson.voiceLabel(listening.copy(enabled = false), true))
    }

    @Test
    fun lockedStoppedAndProcessingAreNotListening() {
        VoiceStandbyState.entries.filterNot {
            it == VoiceStandbyState.STANDBY || it == VoiceStandbyState.WAKE_ACK || it == VoiceStandbyState.LISTENING_COMMAND
        }.forEach { assertNull(it.name, FocusParamJson.voiceLabel(standby.copy(state = it), true)) }
    }

    @Test
    fun refreshUsesSameVoiceIdAndNewSequenceWithNoUserData() {
        for (sequence in 10L..11L) {
            val label = requireNotNull(FocusParamJson.voiceLabel(standby, true))
            val json = FocusParamJson.voice(label, "logo", sequence)
            assertTrue(json.toByteArray().size < 3072)
            assertFalse(json.contains(standby.message))
            assertFalse(json.contains("private_task"))
            val params = JSONObject(json).getJSONObject("param_v2")
            assertTrue(params.getBoolean("updatable"))
            assertEquals("xiaod_voice", params.getString("notifyId"))
            assertEquals(sequence, params.getLong("sequence"))
            val island = params.getJSONObject("param_island")
            assertTrue(island.getInt("islandTimeout") > 60)
            assertTrue(params.getInt("timeout") * 60 >= island.getInt("islandTimeout"))
            for (size in listOf("bigIslandArea", "smallIslandArea")) {
                assertEquals("待命", island.getJSONObject(size).getJSONObject("textInfo").getString("title"))
            }
        }
    }
}
