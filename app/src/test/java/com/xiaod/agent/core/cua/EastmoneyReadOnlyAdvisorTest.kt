package com.xiaod.agent.core.cua

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** §3.6 东方财富只读提取与 D3 四类停机交还：零编造、零绕过脱敏。 */
class EastmoneyReadOnlyAdvisorTest {

    private val pkg = EastmoneyReadOnlyAdvisor.TARGET_PACKAGE

    private fun node(
        id: Int,
        text: String = "",
        viewId: String = "",
        className: String = "android.widget.TextView",
    ) = UiNodeItem(
        id = id,
        text = text,
        viewId = viewId,
        className = className,
        packageName = pkg,
        bounds = IntBounds(0, id * 10, 200, id * 10 + 8),
    )

    private fun snapshot(
        nodes: List<UiNodeItem>,
        revision: Long = 1L,
        packageName: String = pkg,
    ) = UiScreenSnapshot(
        packageName = packageName,
        screenRevision = ScreenRevision(revision),
        nodes = nodes,
        windowTitle = "持仓",
        screenWidth = 1080,
        screenHeight = 2400,
    )

    @Test
    fun `logged in holdings page returns raw metric and signed value without conversion`() {
        val screen = snapshot(
            listOf(
                node(1, "当日参考盈亏"),
                node(2, "+1,284.50"),
                node(3, "今日盈亏"),
                node(4, "-56.78"),
            ),
        )
        val advice = EastmoneyReadOnlyAdvisor.advise(screen, screen.screenRevision, truncated = false)
        assertTrue(advice is EastmoneyReadOnlyAdvisor.Advice.Readout)
        val entries = (advice as EastmoneyReadOnlyAdvisor.Advice.Readout).entries
        assertEquals(2, entries.size)
        assertEquals("当日参考盈亏", entries[0].metric)
        assertEquals("原样数值不得换算", "+1,284.50", entries[0].rawValue)
        assertEquals("今日盈亏", entries[1].metric)
        assertEquals("-56.78", entries[1].rawValue)
    }

    @Test
    fun `login dialog hands back immediately`() {
        val screen = snapshot(
            listOf(
                node(1, "立即登录"),
                node(2, "当日参考盈亏"),
                node(3, "+1,284.50"),
            ),
        )
        val advice = EastmoneyReadOnlyAdvisor.advise(screen, screen.screenRevision, truncated = false)
        assertTrue(advice is EastmoneyReadOnlyAdvisor.Advice.HandBack)
        assertEquals(
            EastmoneyReadOnlyAdvisor.HandBackReason.NOT_LOGGED_IN_OR_PASSWORD,
            (advice as EastmoneyReadOnlyAdvisor.Advice.HandBack).reason,
        )
    }

    @Test
    fun `page jump by package hands back`() {
        val screen = snapshot(listOf(node(1, "当日参考盈亏"), node(2, "+1.00")), packageName = "com.other.app")
        val advice = EastmoneyReadOnlyAdvisor.advise(screen, screen.screenRevision, truncated = false)
        assertTrue(advice is EastmoneyReadOnlyAdvisor.Advice.HandBack)
        assertEquals(
            EastmoneyReadOnlyAdvisor.HandBackReason.PAGE_JUMPED,
            (advice as EastmoneyReadOnlyAdvisor.Advice.HandBack).reason,
        )
    }

    @Test
    fun `revision jump hands back`() {
        val screen = snapshot(listOf(node(1, "当日参考盈亏"), node(2, "+1.00")), revision = 5L)
        val advice = EastmoneyReadOnlyAdvisor.advise(screen, ScreenRevision(4L), truncated = false)
        assertTrue(advice is EastmoneyReadOnlyAdvisor.Advice.HandBack)
        assertEquals(
            EastmoneyReadOnlyAdvisor.HandBackReason.PAGE_JUMPED,
            (advice as EastmoneyReadOnlyAdvisor.Advice.HandBack).reason,
        )
    }

    @Test
    fun `missing numeric value hands back`() {
        val screen = snapshot(
            listOf(
                node(1, "当日参考盈亏"),
                node(2, "暂无数据"),
            ),
        )
        val advice = EastmoneyReadOnlyAdvisor.advise(screen, screen.screenRevision, truncated = false)
        assertTrue(advice is EastmoneyReadOnlyAdvisor.Advice.HandBack)
        assertEquals(
            EastmoneyReadOnlyAdvisor.HandBackReason.VALUE_UNREADABLE,
            (advice as EastmoneyReadOnlyAdvisor.Advice.HandBack).reason,
        )
    }

    @Test
    fun `truncated tree hands back`() {
        val screen = snapshot(listOf(node(1, "当日参考盈亏"), node(2, "+1,284.50")))
        val advice = EastmoneyReadOnlyAdvisor.advise(screen, screen.screenRevision, truncated = true)
        assertTrue(advice is EastmoneyReadOnlyAdvisor.Advice.HandBack)
        assertEquals(
            EastmoneyReadOnlyAdvisor.HandBackReason.VALUE_UNREADABLE,
            (advice as EastmoneyReadOnlyAdvisor.Advice.HandBack).reason,
        )
    }

    @Test
    fun `chart canvas without readable value hands back`() {
        val screen = snapshot(
            listOf(
                node(1, "当日参考盈亏"),
                node(2, "", className = "android.graphics.Canvas"),
            ),
        )
        val advice = EastmoneyReadOnlyAdvisor.advise(screen, screen.screenRevision, truncated = false)
        assertTrue(advice is EastmoneyReadOnlyAdvisor.Advice.HandBack)
        assertEquals(
            EastmoneyReadOnlyAdvisor.HandBackReason.VALUE_UNREADABLE,
            (advice as EastmoneyReadOnlyAdvisor.Advice.HandBack).reason,
        )
    }

    @Test
    fun `masked value node hands back without bypassing masking`() {
        // 19 位卡号会被 AndroidSecureMask 识别为敏感并脱敏
        val screen = snapshot(
            listOf(
                node(1, "当日参考盈亏"),
                node(2, "6222021234567890123"),
            ),
        )
        val plan = AndroidSecureMask.sanitizeScreen(screen)
        assertTrue("前置条件：数值节点应被脱敏", plan.maskedNodeIds.isNotEmpty())

        val advice = EastmoneyReadOnlyAdvisor.advise(screen, screen.screenRevision, truncated = false)
        assertTrue(advice is EastmoneyReadOnlyAdvisor.Advice.HandBack)
        assertEquals(
            EastmoneyReadOnlyAdvisor.HandBackReason.MASKED_PRIVACY,
            (advice as EastmoneyReadOnlyAdvisor.Advice.HandBack).reason,
        )
    }

    @Test
    fun `no profit metric on page hands back`() {
        val screen = snapshot(listOf(node(1, "自选股"), node(2, "贵州茅台")))
        val advice = EastmoneyReadOnlyAdvisor.advise(screen, screen.screenRevision, truncated = false)
        assertTrue(advice is EastmoneyReadOnlyAdvisor.Advice.HandBack)
        assertEquals(
            EastmoneyReadOnlyAdvisor.HandBackReason.VALUE_UNREADABLE,
            (advice as EastmoneyReadOnlyAdvisor.Advice.HandBack).reason,
        )
    }

    @Test
    fun `secure window hands back as sensitive screen`() {
        val screen = UiScreenSnapshot(
            packageName = pkg,
            screenRevision = ScreenRevision(1L),
            nodes = listOf(node(1, "当日参考盈亏"), node(2, "+1.00")),
            windowTitle = "持仓",
            isSecureWindow = true,
            screenWidth = 1080,
            screenHeight = 2400,
        )
        val advice = EastmoneyReadOnlyAdvisor.advise(screen, screen.screenRevision, truncated = false)
        assertTrue(advice is EastmoneyReadOnlyAdvisor.Advice.HandBack)
        assertEquals(
            EastmoneyReadOnlyAdvisor.HandBackReason.NOT_LOGGED_IN_OR_PASSWORD,
            (advice as EastmoneyReadOnlyAdvisor.Advice.HandBack).reason,
        )
    }
}
