package com.xiaod.agent.core.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextCompactorTest {

    @Test
    fun `compaction folds old messages and keeps recent history`() {
        val messages = (1..20).map { seq ->
            message(
                seq = seq,
                role = if (seq % 2 == 0) "assistant" else "user",
                content = "消息 $seq " + "上下文".repeat(20),
            )
        }

        assertTrue(ContextCompactor.shouldCompact(messages))
        val plan = ContextCompactor.plan(messages)
        assertNotNull(plan)
        plan!!
        assertEquals(14, plan.compactedCount)
        assertEquals(6, plan.retainedCount)
        assertEquals(14, plan.cutoffSeq)
        assertTrue(plan.summary.contains("历史摘要"))
        assertTrue(plan.summary.contains("用户"))
        assertFalse(plan.summary.contains("消息 18"))
    }

    @Test
    fun `short conversation does not compact`() {
        val messages = (1..5).map { seq ->
            message(seq = seq, role = "user", content = "短消息 $seq")
        }
        assertFalse(ContextCompactor.shouldCompact(messages))
        assertNull(ContextCompactor.plan(messages))
    }

    @Test
    fun `static prefix remains identical before and after compaction`() {
        val before = DeepSeekPrompt.staticPrefix()
        val messages = (1..20).map { seq ->
            message(seq = seq, role = "assistant", content = "内容 $seq")
        }
        ContextCompactor.plan(messages)
        val after = DeepSeekPrompt.staticPrefix()

        assertEquals(before, after)
    }

    @Test
    fun `tool results are summarized without secret material`() {
        val messages = (1..18).map { seq ->
            if (seq == 3) {
                message(
                    seq = seq,
                    role = "tool",
                    content = """{"status":"ok","target":"妈妈"}""",
                    name = DeepSeekToolPolicy.INSPECT_CONTEXT,
                    toolCallId = "call_3",
                )
            } else {
                message(seq = seq, role = "user", content = "普通上下文 $seq")
            }
        }

        val plan = ContextCompactor.plan(messages)!!
        assertTrue(plan.summary.contains("工具结果"))
        assertTrue(plan.summary.contains("妈妈"))
        assertFalse(plan.summary.contains("sk-"))
    }

    @Test
    fun `compaction boundary never orphans a tool result message`() {
        val messages = (1..16).map { seq ->
            when (seq) {
                10 -> message(
                    seq = seq,
                    role = "assistant",
                    content = null,
                ).copy(toolCallsJson = """[{"id":"call_10","type":"function","function":{"name":"inspect_workspace_context","arguments":"{}"}}]""")
                11 -> message(
                    seq = seq,
                    role = "tool",
                    content = """{"status":"ok"}""",
                    name = DeepSeekToolPolicy.INSPECT_CONTEXT,
                    toolCallId = "call_10",
                )
                else -> message(seq = seq, role = "user", content = "对话 $seq")
            }
        }
        // preferred compactCount = 16 - 6 = 10 -> index 10 恰好是 seq 11 的 tool 消息，必须回退到包含 assistant(seq 10)
        val plan = ContextCompactor.plan(messages)!!
        val retainedFirst = messages.drop(messages.size - plan.retainedCount).first()
        assertEquals("assistant", retainedFirst.role)
        assertEquals(10, retainedFirst.seq)
    }

    @Test
    fun `safe compact count handles empty and single message lists`() {
        assertEquals(0, ContextCompactor.safeCompactCount(emptyList(), 5))
        val single = listOf(message(1, "user", "hi"))
        assertEquals(0, ContextCompactor.safeCompactCount(single, 3))
        assertEquals(0, ContextCompactor.safeCompactCount(single, 0))
        assertEquals(0, ContextCompactor.safeCompactCount(single, -2))
    }

    @Test
    fun `compaction seed trims trailing half tool group and keeps complete groups intact`() {
        val toolCall = """[{"id":"call_a","type":"function","function":{"name":"inspect_workspace_context","arguments":"{}"}}]"""
        val twoCalls = """[{"id":"call_a","type":"function","function":{"name":"inspect_workspace_context","arguments":"{}"}},{"id":"call_b","type":"function","function":{"name":"execute_external_action","arguments":"{}"}}]"""
        val messages = listOf(
            message(1, "user", "早"),
            message(2, "assistant", null).copy(toolCallsJson = toolCall),
            message(3, "tool", "ok", name = "inspect_workspace_context", toolCallId = "call_a"),
            message(4, "assistant", "done"),
            message(5, "user", "再来"),
            message(6, "assistant", null).copy(toolCallsJson = twoCalls),
            message(7, "tool", "ok", name = "inspect_workspace_context", toolCallId = "call_a"),
        )
        val seed = ContextCompactor.buildCompactionSeed(messages, keepRecent = 6)
        // 切口在 seq=1；尾部半截工具组（seq 6 有两个 call 只答了一个）必须整组裁掉。
        assertTrue(seed.none { it.seq == 6 })
        assertTrue(seed.none { it.seq == 7 })
        assertEquals(listOf(1, 2, 3, 4, 5), seed.map { it.seq })

        // 完整工具组不误删。
        val complete = listOf(
            message(1, "user", "开始"),
            message(2, "assistant", null).copy(toolCallsJson = twoCalls),
            message(3, "tool", "ok", name = "inspect_workspace_context", toolCallId = "call_a"),
            message(4, "tool", "ok", name = "execute_external_action", toolCallId = "call_b"),
            message(5, "assistant", "完成"),
        )
        val completeSeed = ContextCompactor.buildCompactionSeed(complete, keepRecent = 5)
        assertEquals(listOf(1, 2, 3, 4, 5), completeSeed.map { it.seq })
        // 不变量：seed 中每个 assistant(tool_calls) 的全部 id 都有紧随的 tool 结果。
        completeSeed.forEachIndexed { index, msg ->
            if (msg.role == "assistant" && !msg.toolCallsJson.isNullOrBlank()) {
                assertTrue(msg.toolCallsJson.contains("call_a"))
                assertEquals("tool", completeSeed[index + 1].role)
                assertEquals("tool", completeSeed[index + 2].role)
            }
        }
    }

    @Test
    fun `compaction seed drops orphan tool messages and empty window stays safe`() {
        val orphan = listOf(
            message(1, "tool", "orphan", name = "inspect_workspace_context", toolCallId = "call_x"),
            message(2, "user", "hi"),
        )
        val seed = ContextCompactor.buildCompactionSeed(orphan, keepRecent = 2)
        assertTrue(seed.none { it.role == "tool" })
        assertEquals(listOf(2), seed.map { it.seq })
        assertTrue(ContextCompactor.buildCompactionSeed(emptyList()).isEmpty())
    }

    private fun message(
        seq: Int,
        role: String,
        content: String?,
        name: String? = null,
        toolCallId: String? = null,
    ): LlmMessage = LlmMessage(
        id = seq.toLong(),
        taskId = "T1",
        seq = seq,
        role = role,
        content = content,
        toolCallsJson = null,
        toolCallId = toolCallId,
        name = name,
        compacted = false,
        createdAt = seq.toLong(),
    )
}
