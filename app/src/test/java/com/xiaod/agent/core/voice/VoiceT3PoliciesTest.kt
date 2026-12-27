package com.xiaod.agent.core.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceT3PoliciesTest {

    @Test
    fun `service generation gate ignores stale stopped callbacks across quick reopen`() {
        val gate = ServiceGenerationGate<Long>()
        assertTrue(gate.onStarted(1L))
        assertTrue(gate.onStopped(1L))
        assertNull(gate.activeToken())

        // 开新实例后，旧实例迟到的 stop 必须被忽略，不覆盖新代次。
        assertTrue(gate.onStarted(2L))
        assertFalse(gate.onStopped(1L))
        assertTrue(gate.isActive(2L))
        assertEquals(2L, gate.activeToken())

        // 同一 token 重复 onStarted 幂等，不重复初始化。
        assertFalse(gate.onStarted(2L))

        // 旧实例尚未销毁就来了新实例：新 token 接管，旧 stop 仍被忽略。
        assertTrue(gate.onStarted(3L))
        assertFalse(gate.onStopped(2L))
        assertTrue(gate.isActive(3L))
        assertTrue(gate.onStopped(3L))
        assertNull(gate.activeToken())
    }

    @Test
    fun `capture gate requires active service unlocked interactive and permission`() {
        var allowedCount = 0
        for (service in listOf(false, true)) {
            for (locked in listOf(false, true)) {
                for (interactive in listOf(false, true)) {
                    for (permission in listOf(false, true)) {
                        val decision = evaluateCaptureGate(service, locked, interactive, permission)
                        val expectedAllowed = service && !locked && interactive && permission
                        assertEquals(
                            "service=$service locked=$locked interactive=$interactive permission=$permission",
                            expectedAllowed,
                            canBeginStandbyCapture(service, locked, interactive, permission),
                        )
                        if (expectedAllowed) {
                            assertEquals(VoiceCaptureBlock.NONE, decision)
                            allowedCount++
                        }
                    }
                }
            }
        }
        assertEquals(1, allowedCount)
        assertEquals(
            VoiceCaptureBlock.SERVICE_INACTIVE,
            evaluateCaptureGate(false, true, false, false),
        )
        assertEquals(
            VoiceCaptureBlock.LOCKED,
            evaluateCaptureGate(true, true, false, false),
        )
        assertEquals(
            VoiceCaptureBlock.NOT_INTERACTIVE,
            evaluateCaptureGate(true, false, false, false),
        )
        assertEquals(
            VoiceCaptureBlock.NO_MIC_PERMISSION,
            evaluateCaptureGate(true, false, true, false),
        )
    }

    @Test
    fun `can speak confirmation aloud rejects locked non interactive and non speakable states`() {
        val blockedStates = setOf(
            VoiceStandbyState.OFF,
            VoiceStandbyState.PAUSED_LOCKED,
            VoiceStandbyState.STOPPED_PERMISSION_REVOKED,
            VoiceStandbyState.STOPPED_UNAVAILABLE,
            VoiceStandbyState.STOPPED_BACKGROUND_RESTRICTED,
            VoiceStandbyState.ERROR,
        )
        for (state in VoiceStandbyState.entries) {
            for (locked in listOf(false, true)) {
                for (interactive in listOf(false, true)) {
                    val expected = !locked && interactive && state !in blockedStates
                    assertEquals(
                        "state=$state locked=$locked interactive=$interactive",
                        expected,
                        canSpeakConfirmationAloud(state, locked, interactive),
                    )
                }
            }
        }
        // 锁屏 + 可播报状态也必须被拦截（P0-04 锁屏外放拦截）。
        assertFalse(canSpeakConfirmationAloud(VoiceStandbyState.STANDBY, true, true))
        assertFalse(canSpeakConfirmationAloud(VoiceStandbyState.PROCESSING, true, true))
        assertTrue(canSpeakConfirmationAloud(VoiceStandbyState.STANDBY, false, true))
    }

    @Test
    fun `voice state machine keeps red permission state and supports wake ack confirmation`() {
        assertEquals(
            VoiceStandbyState.STOPPED_PERMISSION_REVOKED,
            VoiceStateMachine.reduce(VoiceStandbyState.OFF, VoiceEvent.PERMISSION_REVOKED),
        )
        assertEquals(
            VoiceStandbyState.STARTING,
            VoiceStateMachine.reduce(VoiceStandbyState.STOPPED_PERMISSION_REVOKED, VoiceEvent.START),
        )
        assertEquals(
            VoiceStandbyState.STARTING,
            VoiceStateMachine.reduce(VoiceStandbyState.STOPPED_UNAVAILABLE, VoiceEvent.START),
        )
        assertEquals(
            VoiceStandbyState.STARTING,
            VoiceStateMachine.reduce(VoiceStandbyState.STOPPED_BACKGROUND_RESTRICTED, VoiceEvent.START),
        )
        assertEquals(
            VoiceStandbyState.LISTENING_COMMAND,
            VoiceStateMachine.reduce(VoiceStandbyState.PAUSED_LOCKED, VoiceEvent.DIRECT_LISTEN),
        )
        assertEquals(
            VoiceStandbyState.AWAITING_CONFIRM_SPEAKING,
            VoiceStateMachine.reduce(VoiceStandbyState.WAKE_ACK, VoiceEvent.CONFIRMATION_PENDING),
        )
        // PAUSED_LOCKED 绝不映射到播报中状态。
        assertEquals(
            VoiceStandbyState.PAUSED_LOCKED,
            VoiceStateMachine.reduce(VoiceStandbyState.PAUSED_LOCKED, VoiceEvent.CONFIRMATION_PENDING),
        )
    }

    @Test
    fun `terminal stop states ignore screen off and user present and never capture`() {
        val terminalStates = listOf(
            VoiceStandbyState.STOPPED_PERMISSION_REVOKED,
            VoiceStandbyState.STOPPED_UNAVAILABLE,
            VoiceStandbyState.STOPPED_BACKGROUND_RESTRICTED,
            VoiceStandbyState.ERROR,
        )
        for (state in terminalStates) {
            assertTrue(state.isTerminalStop)
            assertFalse(state.isCapturing)
            assertEquals(state, VoiceStateMachine.reduce(state, VoiceEvent.SCREEN_OFF))
            assertEquals(state, VoiceStateMachine.reduce(state, VoiceEvent.USER_PRESENT))
        }
        listOf(
            VoiceStandbyState.OFF,
            VoiceStandbyState.STARTING,
            VoiceStandbyState.STANDBY,
            VoiceStandbyState.WAKE_ACK,
            VoiceStandbyState.LISTENING_COMMAND,
            VoiceStandbyState.PROCESSING,
            VoiceStandbyState.AWAITING_CONFIRM_SPEAKING,
            VoiceStandbyState.PAUSED_LOCKED,
        ).forEach { assertFalse("$it must not be terminal stop", it.isTerminalStop) }
        assertEquals(
            VoiceStandbyState.PAUSED_LOCKED,
            VoiceStateMachine.reduce(VoiceStandbyState.STANDBY, VoiceEvent.SCREEN_OFF),
        )
        assertEquals(
            VoiceStandbyState.STARTING,
            VoiceStateMachine.reduce(VoiceStandbyState.PAUSED_LOCKED, VoiceEvent.USER_PRESENT),
        )
    }

    @Test
    fun `error state clears enabled flag in voice snapshot`() {
        val coordinator = VoiceSessionCoordinator { 9_000L }
        coordinator.standbyPreferred = true
        coordinator.transition(VoiceEvent.START, "starting", enabled = true)
        coordinator.transition(VoiceEvent.READY, "standby", enabled = true)
        coordinator.transition(VoiceEvent.ERROR, "error", enabled = true)
        assertEquals(VoiceStandbyState.ERROR, coordinator.snapshot.state)
        assertFalse(coordinator.snapshot.enabled)
        assertFalse(coordinator.standbyPreferred)
    }

    @Test
    fun `repeated same token start is ignored only while serviceActive is still true`() {
        assertTrue(shouldIgnoreRepeatedServiceStarted(gateAccepted = false, serviceActive = true))
        assertFalse(shouldIgnoreRepeatedServiceStarted(gateAccepted = false, serviceActive = false))
        assertFalse(shouldIgnoreRepeatedServiceStarted(gateAccepted = true, serviceActive = true))
        assertFalse(shouldIgnoreRepeatedServiceStarted(gateAccepted = true, serviceActive = false))

        val gate = ServiceGenerationGate<Long>()
        assertTrue(gate.onStarted(7L))
        // 同实例快关再开：门卫按幂等返回 false，但 serviceActive 已被 stopStandby 清成 false，
        // 因而调用方不能早退，必须继续完成 STARTING 状态初始化。
        assertFalse(gate.onStarted(7L))
        assertFalse(shouldIgnoreRepeatedServiceStarted(gateAccepted = false, serviceActive = false))
    }

    @Test
    fun `restart policy backs off and gives up after five consecutive failures`() {
        val policy = VoiceRestartPolicy()
        assertEquals(420L, policy.onFailure())
        assertEquals(1_000L, policy.onFailure())
        assertEquals(2_000L, policy.onFailure())
        assertEquals(4_000L, policy.onFailure())
        assertNull(policy.onFailure())
        assertTrue(policy.isExhausted)

        policy.onReadyOrValidPcm()
        assertEquals(0, policy.failCount)
        assertFalse(policy.isExhausted)
        assertEquals(420L, policy.onFailure())
    }

    @Test
    fun `zero read watchdog trips only after more than fifty consecutive zero reads`() {
        val watchdog = ZeroReadWatchdog()
        repeat(50) { index ->
            assertFalse("zero #${index + 1}", watchdog.onRead(0))
        }
        assertTrue(watchdog.onRead(0))
        assertEquals(51, watchdog.consecutiveZeros)

        assertFalse(watchdog.onRead(128))
        assertEquals(0, watchdog.consecutiveZeros)
        assertFalse(watchdog.onRead(0))
    }

    @Test
    fun `utterance tracker ignores null and stale ids and matches current`() {
        val tracker = UtteranceTracker()
        tracker.begin("utt-1")
        assertFalse(tracker.matches(null))
        assertFalse(tracker.matches("utt-old"))
        assertTrue(tracker.matches("utt-1"))
        tracker.begin("utt-2")
        assertFalse(tracker.matches("utt-1"))
        assertTrue(tracker.matches("utt-2"))
        tracker.clear()
        assertFalse(tracker.matches("utt-2"))
    }

    @Test
    fun `capture session registry isolates stale session callbacks and finish is idempotent`() {
        val registry = CaptureSessionRegistry()
        val a = registry.start()
        assertTrue(registry.isCollecting(a))
        assertTrue(registry.isListening)

        // A finish CAS 成功，幂等只允许一次。
        assertTrue(registry.tryFinish(a))
        assertFalse(registry.tryFinish(a))
        assertFalse(registry.isCollecting(a))
        assertFalse(registry.isListening)
        // A 仍是 active 且未 stopped：A 自身合法 Final 仍可送达 Main。
        assertTrue(registry.shouldDeliverToMain(a))

        // B 启动后，A 迟到的回调必须被丢弃，且 B 保持活跃。
        val b = registry.start()
        assertFalse(registry.shouldDeliverToMain(a))
        assertTrue(registry.isCollecting(b))
        assertTrue(registry.shouldDeliverToMain(b))
        assertFalse(registry.tryFinish(a))
        assertTrue(registry.tryFinish(b))
        assertFalse(registry.tryFinish(b))
        assertTrue(registry.shouldDeliverToMain(b))

        // 显式 stop 后不再投递也不再允许 finish。
        val c = registry.start()
        registry.stopActive()
        assertFalse(registry.isListening)
        assertFalse(registry.shouldDeliverToMain(c))
        assertFalse(registry.tryFinish(c))
        assertFalse(registry.isCollecting(c))
    }
}
