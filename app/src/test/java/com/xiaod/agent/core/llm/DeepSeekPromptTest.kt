package com.xiaod.agent.core.llm

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepSeekPromptTest {

    @Test
    fun `static prefix is stable and contains no dynamic task or time data`() {
        val first = DeepSeekPrompt.staticPrefix()
        val second = DeepSeekPrompt.staticPrefix()

        assertEquals(first, second)
        assertFalse(first.contains("2026"))
        assertFalse(first.contains("XD-"))
        assertFalse(first.contains("taskId"))
        assertFalse(first.contains("当前时间"))
        assertTrue(first.contains(DeepSeekPrompt.SYSTEM_PROMPT))
        assertTrue(first.contains(DeepSeekPrompt.TOOLS_JSON))
    }

    @Test
    fun `tool schema order is fixed as context then external action`() {
        val array = JSONArray(DeepSeekPrompt.TOOLS_JSON)
        assertEquals(2, array.length())
        val firstName = array.getJSONObject(0).getJSONObject("function").getString("name")
        val secondName = array.getJSONObject(1).getJSONObject("function").getString("name")
        assertEquals(DeepSeekToolPolicy.INSPECT_CONTEXT, firstName)
        assertEquals(DeepSeekToolPolicy.EXTERNAL_ACTION, secondName)
    }

    @Test
    fun `request keeps system message first and fixed tools`() {
        val messages = DeepSeekPrompt.buildMessages(
            history = listOf(DeepSeekMessage("user", "帮我整理会议纪要")),
            contextSummary = null,
        )
        val json = DeepSeekRequest(model = "deepseek-chat", messages = messages).toJson()
        val sentMessages = json.getJSONArray("messages")
        val sentTools = json.getJSONArray("tools")

        assertEquals("system", sentMessages.getJSONObject(0).getString("role"))
        assertEquals(DeepSeekPrompt.SYSTEM_PROMPT, sentMessages.getJSONObject(0).getString("content"))
        assertEquals("user", sentMessages.getJSONObject(1).getString("role"))
        assertEquals(2, sentTools.length())
        assertEquals(
            DeepSeekToolPolicy.INSPECT_CONTEXT,
            sentTools.getJSONObject(0).getJSONObject("function").getString("name"),
        )
        assertEquals(
            DeepSeekToolPolicy.EXTERNAL_ACTION,
            sentTools.getJSONObject(1).getJSONObject("function").getString("name"),
        )
    }
}
