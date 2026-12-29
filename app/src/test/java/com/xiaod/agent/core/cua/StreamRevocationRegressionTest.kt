package com.xiaod.agent.core.cua

import android.content.Intent
import com.xiaod.agent.core.llm.DeepSeekMessage
import com.xiaod.agent.core.llm.DeepSeekNetworkException
import com.xiaod.agent.core.llm.DeepSeekRequest
import com.xiaod.agent.core.llm.LlmContentPart
import com.xiaod.agent.core.llm.writeAuthorizedBody
import com.xiaod.agent.service.MediaProjectionTokenHandoff
import java.io.ByteArrayOutputStream
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class StreamRevocationRegressionTest {
    private val registry = VisionStreamRuntimeRegistry
    private val box = MediaProjectionTokenHandoff

    private class Session : CuaStreamRuntimeHandle {
        var stops = 0
        override fun isStreamSessionActive() = stops == 0
        override fun latestStreamFrameMeta(): StreamFrameMeta? = null
        override fun clearStreamFramesNow(reason: String) = Unit
        override fun stopStreamAndReleaseProjection(reason: String) { stops++ }
    }

    @Before fun setup() {
        registry.resetForTests()
        box.clearAllExplicitUserStop()
        registry.setTokenHandoffClearer { box.clearAllExplicitUserStop() }
        box.clockElapsedMs = { 100L }
    }

    @After fun teardown() {
        registry.resetForTests()
        box.clearAllExplicitUserStop()
        box.clockElapsedMs = { android.os.SystemClock.elapsedRealtime() }
    }

    @Test fun revocationBetweenReadyAndRegistrationNeverPublishesRunning() {
        box.offer(-1, Intent())
        val token = requireNotNull(box.takeEntry())
        fun register() = registry.registerActiveIfCurrent(
            Session(), 200L, "old", token.offeredAtEmergencyStopGen, token.offeredAtEgressEpoch,
        )
        registry.blockImageEgressForUserRevocation("revoked")
        assertFalse(register())
        assertFalse(registry.uiStatus.value.sessionActive)
        registry.unblockImageEgressByExplicitUserOptIn()
        assertFalse(register())
        assertFalse(registry.uiStatus.value.running)
    }

    @Test fun lateSystemStopCannotUndoNewConsentOrConsumeItsToken() {
        val oldEpoch = registry.imageEgressEpoch()
        registry.unblockImageEgressByExplicitUserOptIn()
        val current = Session()
        registry.registerActive(current, 200L, "new")
        val seq = box.offer(-1, Intent())
        registry.revokeImageEgress("old stop", oldEpoch)
        assertEquals(0, current.stops)
        assertEquals(seq, box.takeEntry()?.offerSeq)
        assertTrue(registry.uiStatus.value.running)
        registry.revokeImageEgress("current stop", registry.imageEgressEpoch())
        assertEquals(1, current.stops)
        assertTrue(registry.isImageEgressBlockedByUser())
    }

    @Test fun pausedRegistrationAndOldStatusDoNotAdvertiseSampling() {
        val old = Session()
        val current = Session()
        registry.registerActive(old, 200L, "old")
        assertTrue(registry.registerActiveIfCurrent(
            current, 200L, "paused", registry.emergencyStopGeneration(), running = false,
        ))
        registry.publishStatus("stale", running = true, owner = old)
        registry.unregister(old, "stale")
        assertFalse(registry.uiStatus.value.running)
        assertEquals("paused", registry.uiStatus.value.message)
        assertTrue(registry.uiStatus.value.sessionActive)
    }

    private fun request() = DeepSeekRequest(
        "test", listOf(DeepSeekMessage(role = "user", contentParts = listOf(
            LlmContentPart.Text("goal"),
            LlmContentPart.ImageDataUrl("image/jpeg", "QUJD"),
        ))), toolsJson = null,
    )

    @Test fun oldImageCannotStartWritingAfterStopEvenAfterReauthorization() {
        val out = ByteArrayOutputStream()
        val old = request()
        val bytes = old.toJsonString().toByteArray()
        assertFalse(bytes.decodeToString().contains("egressEpoch"))
        registry.blockImageEgressForUserRevocation("stop while opening output")
        assertThrows(DeepSeekNetworkException::class.java) { old.writeAuthorizedBody(out, bytes) }
        val whileBlocked = request()
        registry.unblockImageEgressByExplicitUserOptIn()
        assertThrows(DeepSeekNetworkException::class.java) { old.writeAuthorizedBody(out, bytes) }
        assertThrows(DeepSeekNetworkException::class.java) { whileBlocked.writeAuthorizedBody(out, bytes) }
        assertEquals(0, out.size())
        request().writeAuthorizedBody(out, bytes)
        assertArrayEquals(bytes, out.toByteArray())
    }

    @Test fun textOnlyDoesNotRequireScreenAuthorization() {
        registry.blockImageEgressForUserRevocation("private")
        val req = DeepSeekRequest("text", listOf(DeepSeekMessage("user", "hi")), toolsJson = null)
        val out = ByteArrayOutputStream()
        val bytes = req.toJsonString().toByteArray()
        req.writeAuthorizedBody(out, bytes)
        assertArrayEquals(bytes, out.toByteArray())
    }
}