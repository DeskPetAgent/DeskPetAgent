package com.xiaod.agent.core.cua

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** §3.7 生命周期硬停状态机：零残留、零泄露，不得遗留卡死的运行状态。 */
class CuaLifecycleGuardTest {

    private class FakeGuide : CuaGuideRenderer {
        var highlightCount = 0
        var clearCount = 0

        override fun showHighlight(bounds: IntBounds, label: String) {
            highlightCount++
        }

        override fun clearImmediately() {
            clearCount++
        }
    }

    private fun guard(
        guide: FakeGuide,
        buffer: CuaTurnBuffer = CuaTurnBuffer(),
        onCancel: () -> Unit = {},
    ) = CuaLifecycleGuard(guide = guide, turnBuffer = buffer, loopCanceller = onCancel)

    @Test
    fun `hard stop cancels loop clears queue clears guide and closes state`() {
        val guide = FakeGuide()
        var cancelCount = 0
        val buffer = CuaTurnBuffer()
        buffer.feed("«tap#14»\n")
        val guard = guard(guide, buffer) { cancelCount++ }

        guard.start()
        guard.enqueue(RilAction.TapNode(1))
        guard.enqueue(RilAction.Back)
        assertEquals(2, guard.pendingCount())

        val report = guard.hardStop(CuaLifecycleGuard.Trigger.ON_UNBIND)

        assertTrue(report.loopCancelled)
        assertEquals(2, report.clearedPendingCount)
        assertTrue(report.guideCleared)
        assertFalse(report.runningAfter)
        assertFalse(guard.running)
        assertEquals(1, cancelCount)
        assertEquals("clearImmediately 调用计数 +1", 1, guide.clearCount)
        assertEquals(0, guard.pendingCount())
    }

    @Test
    fun `every trigger produces a safe closed state`() {
        CuaLifecycleGuard.Trigger.entries.forEach { trigger ->
            val guide = FakeGuide()
            var cancelCount = 0
            val guard = guard(guide) { cancelCount++ }
            guard.start()
            guard.enqueue(RilAction.TapNode(1))

            val report = guard.hardStop(trigger)

            assertTrue("trigger=$trigger", report.loopCancelled)
            assertEquals("trigger=$trigger", 1, cancelCount)
            assertEquals("trigger=$trigger", 1, guide.clearCount)
            assertFalse("trigger=$trigger", report.runningAfter)
        }
    }

    @Test
    fun `hard stop is idempotent and does not cancel twice`() {
        val guide = FakeGuide()
        var cancelCount = 0
        val guard = guard(guide) { cancelCount++ }
        guard.start()

        guard.hardStop(CuaLifecycleGuard.Trigger.ON_INTERRUPT)
        val second = guard.hardStop(CuaLifecycleGuard.Trigger.SCREEN_OFF)

        assertFalse("已停止后不得重复取消", second.loopCancelled)
        assertEquals(1, cancelCount)
        assertEquals(2, guide.clearCount)
        assertFalse(guard.running)
    }

    @Test
    fun `hard stop resets ril buffer so no stale action survives`() {
        val guide = FakeGuide()
        val buffer = CuaTurnBuffer()
        buffer.feed("«tap#14»\n")
        val guard = guard(guide, buffer)
        guard.start()

        guard.hardStop(CuaLifecycleGuard.Trigger.EMERGENCY_STOP)

        // 缓冲被重置：重新 feed 不应带上旧回合内容
        buffer.feed("«back»\n")
        val result = buffer.finish()
        assertEquals(1, result.actions.size)
        assertEquals(RilAction.Back, result.actions[0])
    }

    @Test
    fun `hard stop without start does not cancel loop but still clears guide`() {
        val guide = FakeGuide()
        var cancelCount = 0
        val guard = guard(guide) { cancelCount++ }

        val report = guard.hardStop(CuaLifecycleGuard.Trigger.TASK_CANCELLED)

        assertFalse(report.loopCancelled)
        assertEquals(0, cancelCount)
        assertEquals(1, guide.clearCount)
        assertFalse(guard.running)
    }
}
