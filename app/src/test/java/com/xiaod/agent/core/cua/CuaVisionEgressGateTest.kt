package com.xiaod.agent.core.cua

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §3.7 隐私与外发双闸门。
 *
 * 黑图永不外发：决策为 Reject 时 Android 侧不得再调用 renderForModel / maskBitmap。
 */
class CuaVisionEgressGateTest {

    private fun screen(
        nodes: List<UiNodeItem>,
        isSecureWindow: Boolean = false,
        windowTitle: String = "首页",
    ) = UiScreenSnapshot(
        packageName = "com.demo.shop",
        screenRevision = ScreenRevision(1L),
        nodes = nodes,
        windowTitle = windowTitle,
        isSecureWindow = isSecureWindow,
        screenWidth = 1080,
        screenHeight = 2400,
    )

    private val validTransform = AndroidSecureMask.ScreenToBitmapTransform(
        sourceWidth = 1080,
        sourceHeight = 2400,
        bitmapWidth = 540,
        bitmapHeight = 1200,
    )

    private val invalidTransform = AndroidSecureMask.ScreenToBitmapTransform(
        sourceWidth = 0,
        sourceHeight = 0,
        bitmapWidth = 0,
        bitmapHeight = 0,
    )

    private fun benignNode(id: Int, text: String) = UiNodeItem(
        id = id,
        text = text,
        packageName = "com.demo.shop",
        bounds = IntBounds(0, id * 10, 200, id * 10 + 8),
    )

    /** 真实密码输入框在无障碍树里会带 isPassword=true（由 AccessibilityNodeInfo 上报）。 */
    private fun passwordNode(id: Int, text: String) = UiNodeItem(
        id = id,
        text = text,
        packageName = "com.demo.shop",
        bounds = IntBounds(0, id * 10, 200, id * 10 + 8),
        editable = true,
        isPassword = true,
    )

    @Test
    fun `benign screen with valid transform and confirmed non-secure flag is allowed`() {
        val plan = AndroidSecureMask.sanitizeScreen(screen(listOf(benignNode(1, "查看详情"))))
        val decision = CuaVisionEgressGate.decide(
            plan,
            validTransform,
            frameAvailable = true,
            frameAllBlack = false,
            flagSecureConfirmed = true,
        )
        assertTrue(decision is CuaVisionEgressGate.EgressDecision.Allow)
    }

    @Test
    fun `unconfirmed flag secure defaults to fail closed reject`() {
        val plan = AndroidSecureMask.sanitizeScreen(screen(listOf(benignNode(1, "查看详情"))))
        val decision = CuaVisionEgressGate.decide(plan, validTransform, frameAvailable = true, frameAllBlack = false)
        assertTrue(decision is CuaVisionEgressGate.EgressDecision.Reject)
        assertEquals("flag_secure_unconfirmed", (decision as CuaVisionEgressGate.EgressDecision.Reject).reason)
    }

    @Test
    fun `capture not allowed is rejected`() {
        val plan = AndroidSecureMask.sanitizeScreen(
            screen(listOf(benignNode(1, "收银台"), benignNode(2, "确认支付"))),
        )
        assertFalse(plan.captureAllowed)
        val decision = CuaVisionEgressGate.decide(plan, validTransform, frameAvailable = true, frameAllBlack = false)
        assertTrue(decision is CuaVisionEgressGate.EgressDecision.Reject)
    }

    @Test
    fun `blackout required is rejected`() {
        val plan = AndroidSecureMask.sanitizeScreen(
            screen(listOf(benignNode(1, "请输入密码"))),
        )
        assertTrue(plan.blackoutRequired)
        val decision = CuaVisionEgressGate.decide(plan, validTransform, frameAvailable = true, frameAllBlack = false)
        assertTrue(decision is CuaVisionEgressGate.EgressDecision.Reject)
    }

    @Test
    fun `invalid transform is rejected`() {
        val plan = AndroidSecureMask.sanitizeScreen(screen(listOf(benignNode(1, "查看详情"))))
        val decision = CuaVisionEgressGate.decide(
            plan,
            invalidTransform,
            frameAvailable = true,
            frameAllBlack = false,
            flagSecureConfirmed = true,
        )
        assertTrue(decision is CuaVisionEgressGate.EgressDecision.Reject)
        assertEquals("transform_invalid", (decision as CuaVisionEgressGate.EgressDecision.Reject).reason)
    }

    @Test
    fun `secure window is rejected`() {
        val plan = AndroidSecureMask.sanitizeScreen(
            screen(listOf(benignNode(1, "查看详情")), isSecureWindow = true),
        )
        val decision = CuaVisionEgressGate.decide(plan, validTransform, frameAvailable = true, frameAllBlack = false)
        assertTrue(decision is CuaVisionEgressGate.EgressDecision.Reject)
    }

    @Test
    fun `black frame is rejected and never sent`() {
        val plan = AndroidSecureMask.sanitizeScreen(screen(listOf(benignNode(1, "查看详情"))))
        val decision = CuaVisionEgressGate.decide(plan, validTransform, frameAvailable = true, frameAllBlack = true)
        assertTrue(decision is CuaVisionEgressGate.EgressDecision.Reject)
        assertEquals("black_frame", (decision as CuaVisionEgressGate.EgressDecision.Reject).reason)
    }

    @Test
    fun `unavailable frame is rejected`() {
        val plan = AndroidSecureMask.sanitizeScreen(screen(listOf(benignNode(1, "查看详情"))))
        val decision = CuaVisionEgressGate.decide(plan, validTransform, frameAvailable = false, frameAllBlack = false)
        assertTrue(decision is CuaVisionEgressGate.EgressDecision.Reject)
        assertEquals("frame_unavailable", (decision as CuaVisionEgressGate.EgressDecision.Reject).reason)
    }

    @Test
    fun `tree handed to model contains only masked secret and never raw password or code`() {
        val raw = screen(
            listOf(
                benignNode(1, "登录密码"),
                passwordNode(2, "hunter2secret"),
                benignNode(3, "验证码"),
                benignNode(4, "482910"),
                benignNode(5, "银行卡号"),
                benignNode(6, "6222021234567890123"),
            ),
        )
        val plan = AndroidSecureMask.sanitizeScreen(raw)
        val joined = plan.maskedScreen.nodes.joinToString(" ") { it.text + " " + it.contentDescription }
        assertTrue(joined.contains(AndroidSecureMask.MASKED_SECRET))
        assertFalse("原始密码不得进入脱敏树", joined.contains("hunter2secret"))
        assertFalse("原始验证码不得进入脱敏树", joined.contains("482910"))
        assertFalse("原始卡号不得进入脱敏树", joined.contains("6222021234567890123"))

        // 纵深兜底：自定义控件漏标 isPassword/viewId 时，紧邻「登录密码」标签的 editable 节点同样被脱敏
        val unmarkedPasswordField = UiNodeItem(
            id = 2,
            text = "plainCustomPwd99",
            packageName = "com.demo.shop",
            bounds = IntBounds(0, 20, 200, 50),
            editable = true,
            isPassword = false,
        )
        val adjacentPlan = AndroidSecureMask.sanitizeScreen(screen(listOf(benignNode(1, "登录密码"), unmarkedPasswordField)))
        val adjacentJoined = adjacentPlan.maskedScreen.nodes.joinToString(" ") { it.text }
        assertFalse("漏标 isPassword 的邻接密码框也不得泄露原文", adjacentJoined.contains("plainCustomPwd99"))
        assertTrue(2 in adjacentPlan.maskedNodeIds)
    }

    @Test
    fun `capture fail closed marks secure window on any uncertainty`() {
        assertTrue(CuaCaptureFailClosed.resolveIsSecureWindow(blackFrame = true, captureFailed = false, flagSecureConfirmed = true, flagSecure = false))
        assertTrue(CuaCaptureFailClosed.resolveIsSecureWindow(blackFrame = false, captureFailed = true, flagSecureConfirmed = true, flagSecure = false))
        assertTrue(CuaCaptureFailClosed.resolveIsSecureWindow(blackFrame = false, captureFailed = false, flagSecureConfirmed = false, flagSecure = false))
        assertTrue(CuaCaptureFailClosed.resolveIsSecureWindow(blackFrame = false, captureFailed = false, flagSecureConfirmed = true, flagSecure = true))
        assertFalse(CuaCaptureFailClosed.resolveIsSecureWindow(blackFrame = false, captureFailed = false, flagSecureConfirmed = true, flagSecure = false))
    }
}
