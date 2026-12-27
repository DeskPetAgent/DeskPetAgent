package com.xiaod.agent.core.llm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WarmPrefixTrackerTest {

    @Test
    fun `failed or cancelled request does not mark prefix warm`() {
        val tracker = WarmPrefixTracker()
        assertFalse(tracker.isWarmPrefix("prefix-a"))
        // 未调用 onPrefixRequestSucceeded 前始终为冷
        assertFalse(tracker.isWarmPrefix("prefix-a"))
    }

    @Test
    fun `succeeded request marks only that prefix warm`() {
        val tracker = WarmPrefixTracker()
        tracker.onPrefixRequestSucceeded("prefix-a")
        assertTrue(tracker.isWarmPrefix("prefix-a"))
        assertFalse(tracker.isWarmPrefix("prefix-b"))
    }

    @Test
    fun `blank prefix is never warm and cannot be marked`() {
        val tracker = WarmPrefixTracker()
        tracker.onPrefixRequestSucceeded("")
        tracker.onPrefixRequestSucceeded("   ")
        assertFalse(tracker.isWarmPrefix(""))
        assertFalse(tracker.isWarmPrefix("   "))
    }

    @Test
    fun `in-memory tracker starts cold for a new instance regardless of previous session`() {
        val first = WarmPrefixTracker()
        first.onPrefixRequestSucceeded("prefix-a")
        assertTrue(first.isWarmPrefix("prefix-a"))

        val nextProcess = WarmPrefixTracker()
        assertFalse(nextProcess.isWarmPrefix("prefix-a"))
    }
}
