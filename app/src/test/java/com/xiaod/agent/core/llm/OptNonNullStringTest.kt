package com.xiaod.agent.core.llm

import com.xiaod.agent.core.model.ConfirmationActionType
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OptNonNullStringTest {

    @Test
    fun `json null missing empty and plain string are distinguished`() {
        val obj = JSONObject()
            .put("nullValue", JSONObject.NULL)
            .put("empty", "")
            .put("plain", "text")

        assertEquals("fb", obj.optNonNullString("nullValue", "fb"))
        assertEquals("", obj.optNonNullString("nullValue"))
        assertEquals("fb", obj.optNonNullString("missing", "fb"))
        assertEquals("", obj.optNonNullString("missing"))
        assertEquals("", obj.optNonNullString("empty", "fb"))
        assertEquals("text", obj.optNonNullString("plain", "fb"))
    }

    @Test
    fun `tool policy treats null args as blank instead of literal null`() {
        val args = JSONObject()
            .put("action", JSONObject.NULL)
            .put("target", JSONObject.NULL)
            .put("content", JSONObject.NULL)
            .put("reason", JSONObject.NULL)

        assertEquals(ConfirmationActionType.EXTERNAL_ACTION, DeepSeekToolPolicy.actionType(args))
        assertEquals("未指定", DeepSeekToolPolicy.targetOf(args))
        assertEquals("", DeepSeekToolPolicy.contentOf(args))
        val detail = DeepSeekToolPolicy.confirmationDetail(args)
        assertFalse(detail.contains("null"))
        assertTrue(detail.contains("未指定"))
    }

    @Test
    fun `parser skips null id tool call and null finish reason`() {
        val body = """
            {
              "choices": [{
                "message": {
                  "role": "assistant",
                  "content": null,
                  "tool_calls": [
                    {"id": null, "type": "function", "function": {"name": "execute_external_action", "arguments": "{}"}},
                    {"id": "call_ok", "type": "function", "function": {"name": "inspect_workspace_context", "arguments": null}}
                  ]
                },
                "finish_reason": null
              }],
              "usage": {}
            }
        """.trimIndent()
        val response = DeepSeekResponseParser.parse(body)
        assertNull(response.content)
        assertNull(response.finishReason)
        assertEquals(1, response.toolCalls.size)
        assertEquals("call_ok", response.toolCalls[0].id)
        assertEquals("{}", response.toolCalls[0].argumentsJson)
    }

    @Test
    fun `prompt cache miss null falls back to prompt minus hit`() {
        val usage = JSONObject()
            .put("prompt_tokens", 100)
            .put("completion_tokens", 5)
            .put("prompt_cache_hit_tokens", 40)
            .put("prompt_cache_miss_tokens", JSONObject.NULL)
        val parsed = DeepSeekResponseParser.parseUsage(usage)
        assertEquals(40, parsed.cacheHitTokens)
        assertEquals(60, parsed.cacheMissTokens)
    }
}
