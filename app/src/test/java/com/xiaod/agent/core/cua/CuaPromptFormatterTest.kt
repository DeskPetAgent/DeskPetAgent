package com.xiaod.agent.core.cua

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F5：脱敏树 Prompt 按整行预算拼装并如实标 truncated / listed，不半行截断、不虚报 truncated=no。
 */
class CuaPromptFormatterTest {

    private fun screen(nodes: List<UiNodeItem>) = UiScreenSnapshot(
        packageName = "com.demo.shop",
        screenRevision = ScreenRevision(3L),
        nodes = nodes,
        screenWidth = 1080,
        screenHeight = 2400,
    )

    @Test
    fun `build prompt keeps whole lines within budget and marks truncated honestly`() {
        val longText = "行内容".repeat(30)
        val nodes = (1..200).map { id ->
            UiNodeItem(
                id = id,
                text = "$longText#$id",
                clickable = id % 3 == 0,
                bounds = IntBounds(0, id * 10, 500, id * 10 + 8),
            )
        }
        val plan = AndroidSecureMask.sanitizeScreen(screen(nodes))
        val result = CuaPromptFormatter.buildPrompt(
            plan = plan,
            truncated = false,
            goal = "查看当前页面",
            historyTrace = listOf("step-1"),
            maxChars = CuaPromptFormatter.MAX_PROMPT_CHARS,
        )

        assertTrue("总长必须 ≤ 预算", result.text.length <= CuaPromptFormatter.MAX_PROMPT_CHARS)
        assertTrue("promptTruncated 必须如实为 true", result.promptTruncated)
        assertTrue("头部必须如实标 truncated=yes", result.text.contains("truncated=yes"))
        assertFalse("不得再出现 truncated=no", result.text.contains("truncated=no"))
        assertTrue("必须标注 listed=已列/总数", Regex("""listed=\d+/200""").containsMatchIn(result.text))
        assertTrue("第一行保留目标原文", result.text.lineSequence().first().contains("目标：查看当前页面"))
        assertTrue("文本必须以换行结束（不半行截断）", result.text.endsWith("\n"))
        val nodeLines = result.text.lines().filter { it.startsWith("#") }
        assertTrue("必须包含部分节点行", nodeLines.isNotEmpty())
        assertTrue("预算内必须省略了部分节点行", nodeLines.size < 200)
        nodeLines.forEach { line ->
            assertTrue("每行必须是完整节点行（以 ] 结尾）: $line", line.endsWith("]"))
        }
    }

    @Test
    fun `small screen prompt fits fully and reports not truncated`() {
        val nodes = (1..3).map { id ->
            UiNodeItem(id = id, text = "节点$id", bounds = IntBounds(0, id * 10, 100, id * 10 + 8))
        }
        val plan = AndroidSecureMask.sanitizeScreen(screen(nodes))
        val result = CuaPromptFormatter.buildPrompt(
            plan = plan,
            truncated = false,
            goal = "查看",
            historyTrace = emptyList(),
        )

        assertFalse(result.promptTruncated)
        assertTrue(result.text.contains("truncated=no"))
        assertTrue(result.text.contains("listed=3/3"))
        assertEquals(result.text, CuaPromptFormatter.formatMaskedScreen(plan, false, "查看", emptyList()))
    }

    @Test
    fun `compressor truncated flag is preserved even when all node lines fit`() {
        val nodes = listOf(UiNodeItem(id = 1, text = "节点", bounds = IntBounds(0, 0, 100, 100)))
        val plan = AndroidSecureMask.sanitizeScreen(screen(nodes))
        val result = CuaPromptFormatter.buildPrompt(
            plan = plan,
            truncated = true,
            goal = "查看",
            historyTrace = emptyList(),
        )

        assertTrue(result.promptTruncated)
        assertTrue(result.text.contains("truncated=yes"))
        assertTrue(result.text.contains("listed=1/1"))
    }
}
