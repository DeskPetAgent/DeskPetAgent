package com.xiaod.agent.core.llm

import com.xiaod.agent.core.model.TaskPhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CompactPolicyTest {

    @Test
    fun `precheck skips too short conversations`() {
        val messages = (1..3).map { msg(it, if (it % 2 == 0) "assistant" else "user") }
        val decision = CompactPrecheck.decide(messages)
        assertTrue(decision is CompactPrecheckDecision.SkipTooShort)
    }

    @Test
    fun `precheck skips when all messages are active tool pairs`() {
        val toolCalls = """[{"id":"call_1","type":"function","function":{"name":"inspect_workspace_context","arguments":"{}"}}]"""
        val messages = listOf(
            msg(1, "assistant", toolCallsJson = toolCalls),
            msg(2, "tool"),
            msg(3, "assistant", toolCallsJson = toolCalls),
            msg(4, "tool"),
        )
        // safeCompactCount 把切口退到 0，没有可折叠旧消息。
        val decision = CompactPrecheck.decide(messages, keepRecent = 4)
        assertTrue(decision is CompactPrecheckDecision.SkipAllActiveToolPairs)
    }

    @Test
    fun `precheck proceeds with old prefix and cutoff seq`() {
        val messages = (1..10).map { msg(it, if (it % 2 == 0) "assistant" else "user") }
        val decision = CompactPrecheck.decide(messages)
        assertTrue(decision is CompactPrecheckDecision.Proceed)
        decision as CompactPrecheckDecision.Proceed
        assertEquals(8, decision.old.size)
        assertEquals(8, decision.cutoffSeq)
        assertEquals(2, decision.retainedCount)
    }

    @Test
    fun `resume loop requires same generation non terminal and no pending tools`() {
        assertTrue(CompactPrecheck.shouldResumeLoop(2, 2, TaskPhase.RUNNING_BACKGROUND, false))
        assertTrue(CompactPrecheck.shouldResumeLoop(2, 2, TaskPhase.CREATED, false))
        assertTrue(CompactPrecheck.shouldResumeLoop(2, 2, TaskPhase.PLANNING, false))
        assertFalse(CompactPrecheck.shouldResumeLoop(3, 2, TaskPhase.RUNNING_BACKGROUND, false))
        assertFalse(CompactPrecheck.shouldResumeLoop(2, 2, TaskPhase.RUNNING_BACKGROUND, true))
        assertFalse(CompactPrecheck.shouldResumeLoop(2, 2, TaskPhase.COMPLETED, false))
        assertFalse(CompactPrecheck.shouldResumeLoop(2, 2, TaskPhase.WAITING_CONFIRMATION, false))
        assertFalse(CompactPrecheck.shouldResumeLoop(2, 2, TaskPhase.CANCELLED, false))
        assertFalse(CompactPrecheck.shouldResumeLoop(2, 2, TaskPhase.FAILED, false))
    }

    @Test
    fun `cancellation exception is rethrown without running failure callback`() = runBlocking {
        var failCallbackRan = false
        try {
            CompactPrecheck.withFallback(
                onFailure = {
                    failCallbackRan = true
                    "fallback"
                },
            ) {
                throw CancellationException("cancelled")
            }
            fail("expected CancellationException")
        } catch (ce: CancellationException) {
            assertEquals("cancelled", ce.message)
        }
        assertFalse(failCallbackRan)
    }

    @Test
    fun `non cancellation exception invokes production fallback callback`() = runBlocking {
        val out = CompactPrecheck.withFallback(
            onFailure = { e -> "handled:${e.message}" },
        ) {
            throw IllegalStateException("boom")
        }
        assertEquals("handled:boom", out)
    }

    private fun msg(
        seq: Int,
        role: String,
        toolCallsJson: String? = null,
    ): LlmMessage = LlmMessage(
        id = seq.toLong(),
        taskId = "T1",
        seq = seq,
        role = role,
        content = if (role == "tool") "{}" else "内容 $seq",
        toolCallsJson = toolCallsJson,
        toolCallId = if (role == "tool") "call_1" else null,
        name = if (role == "tool") DeepSeekToolPolicy.INSPECT_CONTEXT else null,
        compacted = false,
        createdAt = seq.toLong(),
    )
}
