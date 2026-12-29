package com.xiaod.agent.core.cua

import android.content.Intent
import com.xiaod.agent.service.MediaProjectionTokenHandoff
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class StreamStartupRegressionTest {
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
        box.clockElapsedMs = { 10L }
        registry.setTokenHandoffClearer { box.clearAllExplicitUserStop() }
    }

    @After fun teardown() {
        box.clearAllExplicitUserStop()
        box.clockElapsedMs = { android.os.SystemClock.elapsedRealtime() }
        registry.resetForTests()
    }

    @Test fun initialResizeSurvivesSlowDisplayCreationAndOnlyLastSizeIsReplayed() {
        val guard = ScreenVisionStreamSessionGuard()
        assertTrue(guard.onForegroundEntered())
        assertTrue(guard.consumeTokenForProjection())
        assertTrue(guard.deferInitialResize(480, 640))
        assertTrue(guard.onCallbackRegistered())
        assertTrue(guard.deferInitialResize(600, 800))
        assertNull(guard.takeInitialResize())
        assertTrue(guard.onVirtualDisplayReady())
        assertEquals(600 to 800, guard.takeInitialResize())
        assertNull(guard.takeInitialResize())
        assertFalse(guard.deferInitialResize(800, 600))
        assertTrue(guard.onContentVisibilityChanged(false))
        assertFalse(guard.deferInitialResize(640, 480))
        assertFalse(guard.canDeliverFrames())
    }

    @Test fun stoppingBeforePublicationDropsAllDeferredSizes() {
        val guard = ScreenVisionStreamSessionGuard()
        assertTrue(guard.onForegroundEntered())
        assertTrue(guard.consumeTokenForProjection())
        assertTrue(guard.deferInitialResize(480, 640))
        assertTrue(guard.stop())
        assertFalse(guard.onVirtualDisplayReady())
        assertNull(guard.takeInitialResize())
        assertNull(ScreenVisionStreamSessionGuard().takeInitialResize())
    }

    @Test fun rejectedReplacementWithdrawsOnlyOwnOfferAndStopsPreviousSessionOnce() {
        val old = Session()
        registry.registerActive(old, 200L, "previous")
        registry.unblockImageEgressByExplicitUserOptIn()
        val entry = box.offerEntry(-1, Intent())
        assertTrue(box.reportDispatchFailure(entry, "dispatch failed"))
        assertFalse(box.reportDispatchFailure(entry, "duplicate"))
        assertEquals(1, old.stops)
        assertNull(box.takeEntry())
        assertFalse(registry.uiStatus.value.sessionActive)
        assertEquals("dispatch failed", registry.uiStatus.value.message)
    }

    @Test fun supersededOrAlreadyConsumedOfferCannotClearCurrentSession() {
        val first = box.offerEntry(-1, Intent())
        val next = box.offerEntry(-1, Intent())
        assertFalse(box.reportDispatchFailure(first, "obsolete"))
        assertSame(next, box.takeEntry())
        val live = Session()
        registry.registerActive(live, 200L, "ready")
        assertFalse(box.reportDispatchFailure(next, "consumed"))
        assertFalse(registry.reportStartFailureIfCurrent(
            "late", next.offeredAtEmergencyStopGen, next.offeredAtEgressEpoch,
        ))
        assertEquals(0, live.stops)
        assertEquals("ready", registry.uiStatus.value.message)
    }

    @Test fun asyncInitFailureMustBeVisibleButCannotOverwriteStopOrSubsequentOptIn() {
        val gen = registry.emergencyStopGeneration()
        val epoch = registry.imageEgressEpoch()
        fun report() = registry.reportStartFailureIfCurrent("init failed", gen, epoch)
        assertTrue(report())
        assertEquals("init failed", registry.uiStatus.value.message)
        assertFalse(registry.uiStatus.value.sessionActive)
        registry.blockImageEgressForUserRevocation("user stop")
        assertFalse(report())
        assertEquals("user stop", registry.uiStatus.value.message)
        registry.unblockImageEgressByExplicitUserOptIn("new")
        assertFalse(report())
        assertEquals("new", registry.uiStatus.value.message)
        val fresh = registry.imageEgressEpoch()
        registry.emergencyStopStreamAndRevokePendingTokens("emergency stop")
        assertFalse(registry.reportStartFailureIfCurrent("stale", gen, fresh))
    }
}
