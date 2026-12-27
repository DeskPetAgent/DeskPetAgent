package com.xiaod.agent.core.llm

import org.junit.Assert.assertEquals
import org.junit.Test

class CountToolRoundsTest {

    @Test
    fun `follow up turn only counts tool rounds after the last user message`() {
        val toolCalls = """[{"id":"call","type":"function","function":{"name":"inspect_workspace_context","arguments":"{}"}}]"""
        val history = buildList {
            // 之前回合累计 10 个 assistant 轮次
            (1..10).forEach { round ->
                add(msg(round * 3 - 2, "user", null))
                add(msg(round * 3 - 1, "assistant", toolCalls))
                add(msg(round * 3, "tool", null))
            }
            // 最近一次用户追问后只有 2 轮工具调用
            add(msg(100, "user", null))
            add(msg(101, "assistant", toolCalls))
            add(msg(102, "tool", null))
            add(msg(103, "assistant", toolCalls))
            add(msg(104, "tool", null))
        }
        assertEquals(2, countToolRoundsSinceLastUser(history))
    }

    @Test
    fun `eight tool rounds after last user hits the limit`() {
        val toolCalls = """[{"id":"call","type":"function","function":{"name":"inspect_workspace_context","arguments":"{}"}}]"""
        val messages = buildList {
            add(msg(1, "user", null))
            (1..8).forEach { round ->
                add(msg(round * 2, "assistant", toolCalls))
                add(msg(round * 2 + 1, "tool", null))
            }
        }
        assertEquals(8, countToolRoundsSinceLastUser(messages))
    }

    @Test
    fun `no user message counts all tool rounds and plain assistant text is ignored`() {
        val toolCalls = """[{"id":"call","type":"function","function":{"name":"inspect_workspace_context","arguments":"{}"}}]"""
        val messages = listOf(
            msg(1, "assistant", toolCalls),
            msg(2, "tool", null),
            msg(3, "assistant", null),
            msg(4, "assistant", toolCalls),
            msg(5, "tool", null),
        )
        assertEquals(2, countToolRoundsSinceLastUser(messages))
        assertEquals(0, countToolRoundsSinceLastUser(emptyList()))
    }

    private fun msg(seq: Int, role: String, toolCallsJson: String?): LlmMessage = LlmMessage(
        id = seq.toLong(),
        taskId = "T1",
        seq = seq,
        role = role,
        content = if (role == "tool") "{}" else "内容 $seq",
        toolCallsJson = toolCallsJson,
        toolCallId = if (role == "tool") "call" else null,
        name = if (role == "tool") DeepSeekToolPolicy.INSPECT_CONTEXT else null,
        compacted = false,
        createdAt = seq.toLong(),
    )
}
