package com.xiaod.agent.core.cua

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B1：确认目标锚点纯逻辑单测（不依赖 Android）。
 */
class CuaTargetAnchorTest {

    private fun node(
        id: Int = 1,
        text: String = "发送",
        desc: String = "",
        viewId: String = "btn_send",
        bounds: IntBounds = IntBounds(0, 0, 200, 100),
    ) = UiNodeItem(
        id = id,
        text = text,
        contentDescription = desc,
        viewId = viewId,
        bounds = bounds,
        clickable = true,
    )

    @Test
    fun `anchor matches same target within eight pixel tolerance`() {
        val anchor = node().toAnchor()
        assertTrue(anchor.matches(node(bounds = IntBounds(8, 0, 208, 100))))
        assertTrue(anchor.matches(node(bounds = IntBounds(0, 0, 200, 108))))
        assertFalse("超过 8px 容差视为目标已移动", anchor.matches(node(bounds = IntBounds(9, 0, 209, 100))))
        assertFalse(anchor.matches(node(bounds = IntBounds(0, 0, 200, 109))))
    }

    @Test
    fun `anchor rejects changed label view id or content description`() {
        val anchor = node(desc = "发送按钮").toAnchor()
        assertFalse(anchor.matches(node(text = "查看详情", desc = "发送按钮")))
        assertFalse(anchor.matches(node(text = "发送", desc = "别的描述")))
        assertFalse(anchor.matches(node(text = "发送", desc = "发送按钮", viewId = "btn_other")))
        // viewId 为空时不强求一致
        val noViewId = node(viewId = "").toAnchor()
        assertTrue(noViewId.matches(node(viewId = "anything")))
    }

    @Test
    fun `find anchor match prefers closest bounds and returns null when missing`() {
        val anchor = node(bounds = IntBounds(100, 100, 300, 200)).toAnchor()
        val far = node(id = 2, bounds = IntBounds(106, 100, 306, 200))
        val near = node(id = 3, bounds = IntBounds(102, 100, 302, 200))
        val found = findAnchorMatch(listOf(far, near), anchor)
        assertEquals(3, found?.id)
        assertNull(findAnchorMatch(listOf(node(text = "别的")), anchor))
    }

    @Test
    fun `anchor toString hides label text`() {
        val anchor = node(text = "银行卡 6222 0202 1234 5678").toAnchor()
        assertFalse(anchor.toString().contains("6222"))
        assertTrue(anchor.toString().contains("***"))
    }
}
