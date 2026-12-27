package com.xiaod.agent.core.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepSeekResponseParserTest {

    @Test
    fun `parses tool calls and cache usage`() {
        val body = """
            {
              "choices": [{
                "message": {
                  "role": "assistant",
                  "content": null,
                  "tool_calls": [{
                    "id": "call_1",
                    "type": "function",
                    "function": {
                      "name": "execute_external_action",
                      "arguments": "{\"action\":\"send_message\",\"target\":\"妈妈\",\"content\":\"今晚回家吃饭\",\"reason\":\"用户要求\"}"
                    }
                  }]
                },
                "finish_reason": "tool_calls"
              }],
              "usage": {
                "prompt_tokens": 100,
                "completion_tokens": 20,
                "prompt_cache_hit_tokens": 64,
                "prompt_cache_miss_tokens": 36
              }
            }
        """.trimIndent()

        val response = DeepSeekResponseParser.parse(body)

        assertNull(response.content)
        assertEquals(1, response.toolCalls.size)
        assertEquals("call_1", response.toolCalls[0].id)
        assertEquals(DeepSeekToolPolicy.EXTERNAL_ACTION, response.toolCalls[0].name)
        assertTrue(response.toolCalls[0].argumentsJson.contains("send_message"))
        assertEquals(64, response.usage.cacheHitTokens)
        assertEquals(36, response.usage.cacheMissTokens)
        assertEquals(0.64, response.usage.hitRate, 0.0001)
        assertEquals("tool_calls", response.finishReason)
    }

    @Test
    fun `missing cache fields fall back to prompt minus hit`() {
        val body = """
            {
              "choices": [{"message": {"role": "assistant", "content": "done"}, "finish_reason": "stop"}],
              "usage": {"prompt_tokens": 80, "completion_tokens": 10, "prompt_cache_hit_tokens": 30}
            }
        """.trimIndent()

        val response = DeepSeekResponseParser.parse(body)

        assertEquals("done", response.content)
        assertEquals(30, response.usage.cacheHitTokens)
        assertEquals(50, response.usage.cacheMissTokens)
    }

    @Test
    fun `error message is extracted and secrets are redacted`() {
        val body = """{"error":{"message":"invalid key sk-abcdef1234567890","type":"invalid_request_error"}}"""
        val message = DeepSeekResponseParser.errorMessage(body)

        assertTrue(message!!.contains("invalid key"))
        assertFalse(message.contains("abcdef1234567890"))
    }
}
