package com.xiaod.agent.notify

import com.xiaod.agent.core.model.TaskAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class NotifyT3Test {

    @Test
    fun `monotonic sequence is strictly increasing without duplicates under concurrency`() {
        val sequence = MonotonicSequence(initial = 1_000L) { 1_000L }
        val threads = 8
        val perThread = 1_250
        val total = threads * perThread
        val pool = Executors.newFixedThreadPool(threads)
        val startGate = CountDownLatch(1)
        val results = java.util.concurrent.ConcurrentLinkedQueue<Long>()
        val futures = (0 until threads).map {
            pool.submit {
                startGate.await()
                repeat(perThread) {
                    results.add(sequence.next())
                }
            }
        }
        startGate.countDown()
        futures.forEach { it.get(10, TimeUnit.SECONDS) }
        pool.shutdownNow()

        val sorted = results.toList().sorted()
        assertEquals(total, sorted.size)
        assertEquals(total, sorted.toSet().size)
        assertEquals(1_001L, sorted.first())
        assertEquals(1_001L + total - 1, sorted.last())
        for (i in 1 until sorted.size) {
            assertEquals(sorted[i - 1] + 1L, sorted[i])
        }
    }

    @Test
    fun `focus param progress info uses identical colorUnReach key and progressMax 100`() {
        val small = FocusParamJson.progressInfo(progress = 42, colorReach = "#111111", colorUnReach = "#22FFFFFF")
        val top = FocusParamJson.progressInfo(progress = 80, colorReach = "#222222", colorUnReach = "#33FFFFFF")

        for (json in listOf(small, top)) {
            assertEquals(100, json.getInt(FocusParamJson.KEY_PROGRESS_MAX))
            assertTrue(json.has(FocusParamJson.KEY_COLOR_UNREACH))
            assertTrue(json.has(FocusParamJson.KEY_COLOR_REACH))
            assertTrue(json.has(FocusParamJson.KEY_PROGRESS))
            assertFalse(json.has("colorUnreach"))
        }
        assertEquals("#22FFFFFF", small.getString(FocusParamJson.KEY_COLOR_UNREACH))
        assertEquals("#33FFFFFF", top.getString(FocusParamJson.KEY_COLOR_UNREACH))
        assertEquals(
            small.keys().asSequence().toSet(),
            top.keys().asSequence().toSet(),
        )
    }

    @Test
    fun `inline confirm and receiver reject follow truth table`() {
        for (action in TaskAction.entries) {
            for (locked in listOf(false, true)) {
                assertEquals(
                    "inline action=$action locked=$locked",
                    action == TaskAction.CONFIRM && !locked,
                    shouldShowInlineConfirm(locked, action),
                )
                assertEquals(
                    "reject action=$action locked=$locked",
                    action == TaskAction.CONFIRM && locked,
                    shouldRejectNotificationConfirm(action, locked),
                )
            }
        }
        assertTrue(shouldShowInlineConfirm(false, TaskAction.CONFIRM))
        assertFalse(shouldShowInlineConfirm(true, TaskAction.CONFIRM))
        assertTrue(shouldRejectNotificationConfirm(TaskAction.CONFIRM, true))
        assertFalse(shouldRejectNotificationConfirm(TaskAction.REJECT, true))
        assertFalse(shouldRejectNotificationConfirm(TaskAction.CANCEL, true))
    }
}
