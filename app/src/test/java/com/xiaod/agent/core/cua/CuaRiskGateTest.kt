package com.xiaod.agent.core.cua

import com.xiaod.agent.core.model.ActionSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CuaRiskGateTest {

    private fun node(
        id: Int,
        text: String = "",
        desc: String = "",
        viewId: String = "",
        password: Boolean = false,
        editable: Boolean = false,
        clickable: Boolean = true,
        bounds: IntBounds = IntBounds(0, id * 100, 1000, id * 100 + 80),
    ) = UiNodeItem(
        id = id,
        text = text,
        contentDescription = desc,
        viewId = viewId,
        bounds = bounds,
        clickable = clickable,
        editable = editable,
        isPassword = password,
    )

    private fun screen(
        nodes: List<UiNodeItem> = emptyList(),
        revision: Long = 1,
        secure: Boolean = false,
        keyboardPassword: Boolean = false,
        title: String = "",
        pkg: String = "com.example.app",
        width: Int = 1080,
        height: Int = 2400,
    ) = UiScreenSnapshot(
        packageName = pkg,
        screenRevision = ScreenRevision(revision),
        nodes = nodes,
        windowTitle = title,
        isSecureWindow = secure,
        keyboardIsPassword = keyboardPassword,
        screenWidth = width,
        screenHeight = height,
    )

    private fun context(
        screen: UiScreenSnapshot,
        revision: Long = screen.screenRevision.value,
        pkg: String = screen.normalizedPackage,
        targetNode: UiNodeItem? = null,
        switchesApp: Boolean = false,
        mode: ExecutionMode = ExecutionMode.LIVE,
    ) = RiskContext(
        screen = screen,
        expectedRevision = ScreenRevision(revision),
        expectedPackageName = pkg,
        targetNode = targetNode,
        switchesApp = switchesApp,
        mode = mode,
    )

    @Test
    fun `r0 read scroll back and mapped plain taps stay page local`() {
        val plain = node(1, text = "今日持仓盈亏 +1,284.50 元", bounds = IntBounds(0, 100, 1000, 300))
        val snapshot = screen(listOf(plain))
        val ctx = context(snapshot)

        listOf(
            RilAction.Read("今日持仓盈亏 +1,284.50 元"),
            RilAction.Scroll(ScrollDirection.DOWN, 0.5f),
            RilAction.Back,
            RilAction.TapNode(1),
            // (500,80) -> 像素 (540,192) 命中 plain 节点
            RilAction.TapPoint(500, 80),
        ).forEach { action ->
            val assessment = CuaRiskGate.assess(action, ctx)
            assertEquals("action=$action", ActionRisk.R0, assessment.risk)
            assertTrue("action=$action", assessment.autoExecutable)
            assertTrue("action=$action", assessment.allowsPipelinePrefetch)
            assertFalse("action=$action", assessment.requiresManualConfirmation)
            assertFalse("action=$action", assessment.requiresHumanTakeover)
            assertTrue("action=$action", assessment.revisionValid)
            assertTrue("action=$action", assessment.packageValid)
            assertFalse("action=$action", assessment.blocked)
            assertTrue("action=$action", CuaRiskGate.allowsUnattendedGesture(assessment, ExecutionMode.LIVE))
        }
    }

    @Test
    fun `tap point is mapped to node and cannot bypass send button`() {
        val sendButton = node(1, text = "发送", bounds = IntBounds(100, 2100, 980, 2200))
        val snapshot = screen(listOf(sendButton))
        val ctx = context(snapshot)

        val byId = CuaRiskGate.assess(RilAction.TapNode(1), ctx)
        assertEquals(ActionRisk.R1, byId.risk)
        assertTrue(byId.requiresManualConfirmation)
        assertFalse(byId.autoExecutable)
        assertEquals(CuaRiskGate.REASON_R1_EXTERNAL_WRITE, byId.reason)

        // (500,900) -> 像素 (540,2160) 命中「发送」按钮
        val byPoint = CuaRiskGate.assess(RilAction.TapPoint(500, 900), ctx)
        assertEquals(ActionRisk.R1, byPoint.risk)
        assertTrue(byPoint.requiresManualConfirmation)
        assertFalse(byPoint.autoExecutable)
        assertFalse(byPoint.allowsPipelinePrefetch)
        assertEquals(CuaRiskGate.REASON_R1_EXTERNAL_WRITE, byPoint.reason)

        // 屏幕尺寸未知：盲坐标点击 fail-closed 为 R1 手动确认，不再 R0 自动。
        val unknownSize = CuaRiskGate.assess(
            RilAction.TapPoint(500, 900),
            context(screen(listOf(sendButton), width = 0, height = 0)),
        )
        assertEquals(ActionRisk.R1, unknownSize.risk)
        assertTrue(unknownSize.requiresManualConfirmation)
        assertFalse(unknownSize.autoExecutable)
        assertFalse(unknownSize.allowsPipelinePrefetch)
        assertEquals(CuaRiskGate.REASON_R1_BLIND_TAP, unknownSize.reason)

        // 坐标落在空白区域同样 fail-closed 为 R1 手动确认。
        val blank = CuaRiskGate.assess(
            RilAction.TapPoint(10, 10),
            context(screen(listOf(sendButton))),
        )
        assertEquals(ActionRisk.R1, blank.risk)
        assertTrue(blank.requiresManualConfirmation)
        assertFalse(blank.autoExecutable)
        assertEquals(CuaRiskGate.REASON_R1_BLIND_TAP, blank.reason)
    }

    @Test
    fun `tap point overlapping parent picks highest risk and checks target against hit`() {
        val parent = node(1, text = "", bounds = IntBounds(100, 2100, 980, 2200))
        val sendChild = node(2, text = "发送", bounds = IntBounds(100, 2100, 980, 2200))
        val payChild = node(3, text = "确认支付", bounds = IntBounds(600, 2100, 980, 2200))
        val elsewhere = node(4, text = "普通", bounds = IntBounds(100, 100, 900, 200))

        val parentAndSend = screen(listOf(parent, sendChild, elsewhere))
        assertEquals(2, parentAndSend.nodesAt(540, 2160).size)
        val r1 = CuaRiskGate.assess(RilAction.TapPoint(500, 900), context(parentAndSend))
        assertEquals(ActionRisk.R1, r1.risk)
        assertTrue(r1.requiresManualConfirmation)
        assertFalse(r1.autoExecutable)
        assertFalse(r1.allowsPipelinePrefetch)

        val withPay = screen(listOf(parent, sendChild, payChild))
        // (700,900) -> 像素 (756,2160) 同时覆盖父容器、发送子按钮与确认支付子按钮
        val r2 = CuaRiskGate.assess(RilAction.TapPoint(700, 900), context(withPay))
        assertEquals(ActionRisk.R2, r2.risk)
        assertTrue(r2.requiresHumanTakeover)
        assertFalse(r2.autoExecutable)

        // 传入的 targetNode 必须确实位于落点候选集合内。
        val wrongTarget = CuaRiskGate.assess(
            RilAction.TapPoint(500, 900),
            context(parentAndSend, targetNode = elsewhere),
        )
        assertTrue(wrongTarget.blocked)
        assertFalse(wrongTarget.autoExecutable)
        assertEquals(CuaRiskGate.REASON_TARGET_NODE_MISMATCH, wrongTarget.reason)

        val parentTarget = CuaRiskGate.assess(
            RilAction.TapPoint(500, 900),
            context(parentAndSend, targetNode = parent),
        )
        assertEquals("max risk across candidates must still apply", ActionRisk.R1, parentTarget.risk)
        assertTrue(parentTarget.requiresManualConfirmation)

        // TapNode 传入的 targetNode 必须与动作 nodeId 一致。
        val idMismatch = CuaRiskGate.assess(
            RilAction.TapNode(1),
            context(parentAndSend, targetNode = sendChild),
        )
        assertTrue(idMismatch.blocked)
        assertEquals(CuaRiskGate.REASON_TARGET_NODE_MISMATCH, idMismatch.reason)
    }

    @Test
    fun `tap point sees non clickable text labels inside clickable parent`() {
        // 真实 Android 常见结构：可点击父容器自身无文字，内部普通 TextView 不可点击但文字是「发送」。
        val parent = node(1, text = "", bounds = IntBounds(100, 2100, 980, 2200))
        val sendLabel = node(2, text = "发送", clickable = false, bounds = IntBounds(100, 2100, 980, 2200))
        val snapshot = screen(listOf(parent, sendLabel))

        assertEquals(setOf(1, 2), snapshot.nodesAt(540, 2160).map { it.id }.toSet())
        val send = CuaRiskGate.assess(RilAction.TapPoint(500, 900), context(snapshot))
        assertEquals(ActionRisk.R1, send.risk)
        assertTrue(send.requiresManualConfirmation)
        assertFalse(send.autoExecutable)
        assertFalse(CuaRiskGate.allowsUnattendedGesture(send, ExecutionMode.LIVE))

        // 非交互标签作为 targetNode 传入时仍应与落点一致且不 blocked，但风险按最高候选（R1）判定。
        val withLabelTarget = CuaRiskGate.assess(
            RilAction.TapPoint(500, 900),
            context(snapshot, targetNode = sendLabel),
        )
        assertFalse(withLabelTarget.blocked)
        assertEquals(ActionRisk.R1, withLabelTarget.risk)
        assertTrue(withLabelTarget.requiresManualConfirmation)
        assertFalse(withLabelTarget.autoExecutable)
    }

    @Test
    fun `non clickable payment label inside parent forces r2 while benign label stays r0`() {
        val parent = node(1, text = "", bounds = IntBounds(100, 2100, 980, 2200))
        val payLabel = node(2, text = "确认支付", clickable = false, bounds = IntBounds(100, 2100, 980, 2200))
        val paySnapshot = screen(listOf(parent, payLabel))
        val pay = CuaRiskGate.assess(RilAction.TapPoint(500, 900), context(paySnapshot))
        assertEquals(ActionRisk.R2, pay.risk)
        assertTrue(pay.requiresHumanTakeover)
        assertFalse(pay.autoExecutable)
        assertTrue(pay.blocked)

        // 良性非交互文字标签不误升风险。
        val benignLabel = node(2, text = "首页", clickable = false, bounds = IntBounds(100, 2100, 980, 2200))
        val benignSnapshot = screen(listOf(parent, benignLabel))
        val benign = CuaRiskGate.assess(RilAction.TapPoint(500, 900), context(benignSnapshot))
        assertEquals(ActionRisk.R0, benign.risk)
        assertTrue(benign.autoExecutable)
        assertFalse(benign.blocked)
    }

    @Test
    fun `tap node checks overlapping candidates at center and keeps target as fallback`() {
        // 空 label 可点击父容器覆盖「确认支付」子节点：TapNode(父) 不能只按父自身空 label 判 R0。
        val parent = node(1, text = "", bounds = IntBounds(100, 2100, 980, 2200))
        val payLabel = node(2, text = "确认支付", clickable = false, bounds = IntBounds(100, 2100, 980, 2200))
        val snapshot = screen(listOf(parent, payLabel))
        val tapParent = CuaRiskGate.assess(RilAction.TapNode(1), context(snapshot))
        assertEquals(ActionRisk.R2, tapParent.risk)
        assertTrue(tapParent.requiresHumanTakeover)
        assertFalse(tapParent.autoExecutable)

        // 普通子按钮仅在边缘轻微重叠时不误升风险：中心点只覆盖目标自身。
        val normalButton = node(3, text = "详情", bounds = IntBounds(100, 100, 500, 200))
        val edgeNeighbor = node(4, text = "确认支付", bounds = IntBounds(480, 100, 980, 200))
        val edgeSnapshot = screen(listOf(normalButton, edgeNeighbor))
        val tapNormal = CuaRiskGate.assess(RilAction.TapNode(3), context(edgeSnapshot))
        assertEquals(ActionRisk.R0, tapNormal.risk)
        assertTrue(tapNormal.autoExecutable)

        // 空 bounds 目标保底按自身判定。
        val emptyBounds = node(5, text = "普通按钮", bounds = IntBounds(0, 0, 0, 0))
        assertEquals(
            ActionRisk.R0,
            CuaRiskGate.assess(RilAction.TapNode(5), context(screen(listOf(emptyBounds)))).risk,
        )
    }

    @Test
    fun `window title password prompt forces r2 for gestures and capture`() {
        val snapshot = screen(listOf(node(1, text = "普通内容")), title = "Enter password")
        val detection = AndroidSecureMask.detectSensitiveScreen(snapshot)
        assertTrue(detection.sensitive)
        assertEquals(AndroidSecureMask.SensitiveKind.PASSWORD_KEYBOARD, detection.kind)
        val plan = AndroidSecureMask.sanitizeScreen(snapshot)
        assertFalse(plan.captureAllowed)
        assertTrue(plan.blackoutRequired)
        assertTrue(plan.requiresHumanTakeover)

        val read = CuaRiskGate.assess(RilAction.Read("普通内容"), context(snapshot))
        assertEquals(ActionRisk.R2, read.risk)
        assertTrue(read.requiresHumanTakeover)
        assertFalse(read.autoExecutable)
        assertTrue(read.blocked)

        // OTP 标题保持「禁截图 + 标题打码」，不额外升级为整屏 R2（保留只读/返回能力）。
        val otpTitle = screen(listOf(node(1, text = "普通内容")), title = "【银行】验证码 882910")
        val otpPlan = AndroidSecureMask.sanitizeScreen(otpTitle)
        assertFalse(otpPlan.captureAllowed)
        assertTrue(otpPlan.blackoutRequired)
        assertFalse(otpPlan.requiresHumanTakeover)
        assertEquals(ActionRisk.R0, CuaRiskGate.assess(RilAction.Read("普通内容"), context(otpTitle)).risk)
    }

    @Test
    fun `grant issuance recomputes assessment instead of trusting passed one`() {
        val normal = screen(listOf(node(1, text = "普通按钮")), revision = 1)
        val actionA = RilAction.ConfirmSend("妈妈", "吃过了")
        val assessmentA = CuaRiskGate.assess(actionA, context(normal))
        assertEquals(ActionRisk.R1, assessmentA.risk)
        assertTrue(CuaRiskGate.isConfirmationUiAllowed(assessmentA, ActionSource.IN_APP))

        // 拿 A 的 R1 评估给 R0 动作 B 签发 → 重算后拒绝。
        assertNull(CuaRiskGate.issueConfirmationGrant(assessmentA, RilAction.TapNode(1), context(normal), ActionSource.IN_APP))
        assertNull(CuaRiskGate.issueConfirmationGrant(assessmentA, RilAction.Read("x"), context(normal), ActionSource.IN_APP))

        // 拿普通页 R1 评估给敏感屏上的同动作签发 → 重算为 R2 后拒绝。
        val payment = screen(listOf(node(1, text = "收银台")), revision = 1)
        assertNull(CuaRiskGate.issueConfirmationGrant(assessmentA, actionA, context(payment), ActionSource.IN_APP))

        // 正常匹配的 R1 仍可签发。
        assertNotNull(CuaRiskGate.issueConfirmationGrant(assessmentA, actionA, context(normal), ActionSource.IN_APP))
    }

    @Test
    fun `send message and cross app switch always require manual r1 confirmation`() {
        val snapshot = screen(listOf(node(1, text = "返回")))
        val ctx = context(snapshot)
        val send = CuaRiskGate.assess(RilAction.ConfirmSend("妈妈", "吃过了"), ctx)
        assertEquals(ActionRisk.R1, send.risk)
        assertTrue(send.requiresManualConfirmation)
        assertFalse(send.autoExecutable)
        assertFalse(send.allowsPipelinePrefetch)
        assertFalse(send.requiresHumanTakeover)
        assertEquals(CuaRiskGate.REASON_R1_SEND, send.reason)

        val open = CuaRiskGate.assess(RilAction.OpenApp("com.sankuai.meituan"), ctx)
        assertEquals(ActionRisk.R1, open.risk)
        assertTrue(open.requiresManualConfirmation)
        assertFalse(open.autoExecutable)
        assertEquals(CuaRiskGate.REASON_R1_CROSS_APP, open.reason)

        val switchTap = CuaRiskGate.assess(
            RilAction.TapNode(1),
            context(snapshot, switchesApp = true),
        )
        assertEquals(ActionRisk.R1, switchTap.risk)
        assertTrue(switchTap.requiresManualConfirmation)
        assertFalse(switchTap.autoExecutable)

        assertTrue(CuaRiskGate.isConfirmationUiAllowed(send, ActionSource.IN_APP))
        assertTrue(CuaRiskGate.isConfirmationUiAllowed(send, ActionSource.NOTIFICATION))
        assertTrue(CuaRiskGate.isConfirmationUiAllowed(send, ActionSource.ISLAND))
        assertTrue(CuaRiskGate.isConfirmationUiAllowed(send, ActionSource.DIALOG_RECOVERY))
        assertFalse(ActionSource.VOICE.allowsConfirmation)
        assertFalse(CuaRiskGate.isConfirmationUiAllowed(send, ActionSource.VOICE))
    }

    @Test
    fun `button level labels escalate without locking whole screen`() {
        val r1Labels = listOf("发送", "提交", "确认", "确定", "确认订单", "提交订单", "下单", "购买", "待支付", "微信支付", "Send", "Submit", "Confirm", "OK")
        r1Labels.forEach { label ->
            val s = screen(listOf(node(1, text = label)))
            assertFalse("$label must not lock screen", AndroidSecureMask.detectSensitiveScreen(s).sensitive)
            val a = CuaRiskGate.assess(RilAction.TapNode(1), context(s))
            assertEquals("label=$label", ActionRisk.R1, a.risk)
            assertTrue("label=$label", a.requiresManualConfirmation)
            assertFalse("label=$label", a.autoExecutable)
        }

        val r2Labels = listOf("确认支付", "立即支付", "去支付", "立即付款", "确认付款", "支付订单", "支付", "付款", "Pay now", "Confirm payment", "Pay")
        r2Labels.forEach { label ->
            val s = screen(listOf(node(1, text = label)))
            assertFalse("$label must not lock screen", AndroidSecureMask.detectSensitiveScreen(s).sensitive)
            val a = CuaRiskGate.assess(RilAction.TapNode(1), context(s))
            assertEquals("label=$label", ActionRisk.R2, a.risk)
            assertTrue("label=$label", a.requiresHumanTakeover)
            assertFalse("label=$label", a.autoExecutable)
            assertTrue("label=$label", a.blocked)
        }

        // Checkout 是整屏级收银台标题/特征词：命中即 R2 且禁止截屏。
        val checkoutScreen = screen(listOf(node(1, text = "Checkout")))
        assertTrue(AndroidSecureMask.detectSensitiveScreen(checkoutScreen).sensitive)
        assertEquals(ActionRisk.R2, CuaRiskGate.assess(RilAction.TapNode(1), context(checkoutScreen)).risk)

        // 泛词页面只影响命中按钮，不影响页面上的只读/返回导航。
        listOf("待支付", "微信支付").forEach { label ->
            val s = screen(listOf(node(1, text = label)))
            assertEquals(ActionRisk.R0, CuaRiskGate.assess(RilAction.Read("列表"), context(s)).risk)
            assertEquals(ActionRisk.R0, CuaRiskGate.assess(RilAction.Back, context(s)).risk)
        }
    }

    @Test
    fun `typing into password or otp field is r2 and invalid targets fail closed`() {
        val snapshot = screen(
            listOf(
                node(1, text = "", viewId = "et_password", password = true, editable = true, clickable = false),
                node(2, text = "123456", viewId = "et_verify_code", editable = true, clickable = false),
                node(3, text = "", viewId = "et_search", editable = true, clickable = false),
                node(4, text = "发送", editable = false, clickable = true),
            ),
        )
        val ctx = context(snapshot)

        val password = CuaRiskGate.assess(RilAction.TypeText(1, "hunter2"), ctx)
        assertEquals(ActionRisk.R2, password.risk)
        assertTrue(password.requiresHumanTakeover)
        assertFalse(password.autoExecutable)
        assertFalse(password.requiresManualConfirmation)
        assertTrue(password.blocked)

        val otp = CuaRiskGate.assess(RilAction.TypeText(2, "123456"), ctx)
        assertEquals(ActionRisk.R2, otp.risk)
        assertTrue(otp.requiresHumanTakeover)

        // 密码页整屏 R2；普通输入页单独验证。
        val normalScreen = screen(
            listOf(
                node(3, text = "", viewId = "et_search", editable = true, clickable = false),
                node(4, text = "发送", editable = false, clickable = true),
            ),
        )
        val normalCtx = context(normalScreen)
        val normal = CuaRiskGate.assess(RilAction.TypeText(3, "东方财富"), normalCtx)
        assertEquals(ActionRisk.R0, normal.risk)
        assertTrue(normal.autoExecutable)

        val nonEditable = CuaRiskGate.assess(RilAction.TypeText(4, "x"), normalCtx)
        assertEquals(ActionRisk.R1, nonEditable.risk)
        assertTrue(nonEditable.blocked)
        assertFalse(nonEditable.autoExecutable)
        assertFalse(nonEditable.requiresManualConfirmation)
        assertEquals(CuaRiskGate.REASON_TARGET_NOT_EDITABLE, nonEditable.reason)

        val missing = CuaRiskGate.assess(RilAction.TypeText(99, "x"), normalCtx)
        assertTrue(missing.blocked)
        assertFalse(missing.autoExecutable)
        assertEquals(CuaRiskGate.REASON_TARGET_NODE_MISSING, missing.reason)

        val withNewline = CuaRiskGate.assess(RilAction.TypeText(3, "第一行\n第二行"), normalCtx)
        assertEquals(ActionRisk.R1, withNewline.risk)
        assertTrue(withNewline.requiresManualConfirmation)
        assertFalse(withNewline.autoExecutable)
        assertFalse(withNewline.allowsPipelinePrefetch)
        assertEquals(CuaRiskGate.REASON_R1_CONTROL_CHAR, withNewline.reason)
    }

    @Test
    fun `payment screen forces r2 for any action`() {
        val snapshot = screen(
            listOf(
                node(1, text = "收银台", clickable = true),
                node(2, text = "订单金额 ¥99.00", clickable = false),
            ),
        )
        val ctx = context(snapshot)

        listOf(
            RilAction.TapNode(1),
            RilAction.Read("订单金额 ¥99.00"),
            RilAction.Back,
            RilAction.ConfirmSend("妈妈", "吃过了"),
        ).forEach { action ->
            val assessment = CuaRiskGate.assess(action, ctx)
            assertEquals("action=$action", ActionRisk.R2, assessment.risk)
            assertTrue("action=$action", assessment.requiresHumanTakeover)
            assertFalse("action=$action", assessment.autoExecutable)
            assertFalse("action=$action", assessment.requiresManualConfirmation)
            assertFalse("action=$action", assessment.allowsPipelinePrefetch)
            assertTrue("action=$action", assessment.blocked)
            assertTrue("action=$action", assessment.reason.contains(CuaRiskGate.REASON_R2_SENSITIVE_SCREEN))
        }

        val handoff = CuaRiskGate.assess(RilAction.Handoff("payment_page"), ctx)
        assertEquals(ActionRisk.R2, handoff.risk)
        assertTrue(handoff.requiresHumanTakeover)
        assertTrue(handoff.reason.contains(CuaRiskGate.REASON_R2_HANDOFF))
    }

    @Test
    fun `password keyboard secure window biometric english prompt and bank package force r2`() {
        val cases = listOf(
            screen(listOf(node(1, text = "1")), keyboardPassword = true),
            screen(listOf(node(1, text = "账户")), secure = true),
            screen(listOf(node(1, text = "请验证指纹以继续"))),
            screen(listOf(node(1, text = "Enter password"))),
            screen(listOf(node(1, text = "首页")), pkg = "com.cmb.pb"),
            screen(listOf(node(1, text = "x")), title = "Checkout"),
            screen(listOf(node(1, text = "请输入支付密码"))),
        )
        cases.forEach { snapshot ->
            val assessment = CuaRiskGate.assess(RilAction.Read("页面内容"), context(snapshot))
            assertEquals("screen=${snapshot.windowTitle}/${snapshot.packageName}", ActionRisk.R2, assessment.risk)
            assertTrue(assessment.requiresHumanTakeover)
            assertFalse(assessment.autoExecutable)
            assertTrue(assessment.blocked)
        }
    }

    @Test
    fun `stale revision blocks r0 r1 r2 and clears confirmation flags`() {
        val snapshot = screen(listOf(node(1, text = "首页")), revision = 2)
        val staleCtx = context(snapshot, revision = 1)

        val r0 = CuaRiskGate.assess(RilAction.Read("页面内容"), staleCtx)
        assertEquals(ActionRisk.R0, r0.risk)
        assertFalse(r0.autoExecutable)
        assertFalse(r0.allowsPipelinePrefetch)
        assertFalse(r0.revisionValid)
        assertTrue(r0.blocked)
        assertTrue(r0.reason.startsWith(CuaRiskGate.REASON_STALE_REVISION))

        val r1 = CuaRiskGate.assess(RilAction.ConfirmSend("妈妈", "吃过了"), staleCtx)
        assertEquals(ActionRisk.R1, r1.risk)
        assertFalse(r1.autoExecutable)
        assertFalse(r1.revisionValid)
        assertTrue(r1.blocked)
        assertFalse("stale R1 must not advertise manual confirmation", r1.requiresManualConfirmation)
        assertFalse(CuaRiskGate.isConfirmationUiAllowed(r1, ActionSource.IN_APP))
        assertNull(CuaRiskGate.issueConfirmationGrant(r1, RilAction.ConfirmSend("妈妈", "吃过了"), staleCtx, ActionSource.IN_APP))

        val r2 = CuaRiskGate.assess(RilAction.Handoff("payment_page"), staleCtx)
        assertEquals(ActionRisk.R2, r2.risk)
        assertTrue(r2.requiresHumanTakeover)
        assertFalse(r2.requiresManualConfirmation)
        assertTrue(r2.blocked)

        val freshCtx = context(snapshot, revision = 2)
        val fresh = CuaRiskGate.assess(RilAction.ConfirmSend("妈妈", "吃过了"), freshCtx)
        assertTrue(fresh.revisionValid)
        assertFalse(fresh.blocked)
        assertTrue(fresh.requiresManualConfirmation)
        assertTrue(CuaRiskGate.isConfirmationUiAllowed(fresh, ActionSource.IN_APP))
    }

    @Test
    fun `package mismatch and target node mismatch fail closed`() {
        val snapshot = screen(listOf(node(1, text = "首页")), pkg = "com.example.app")

        val mismatch = CuaRiskGate.assess(RilAction.Read("页面内容"), context(snapshot, pkg = "com.other.app"))
        assertFalse(mismatch.packageValid)
        assertTrue(mismatch.blocked)
        assertFalse(mismatch.autoExecutable)
        assertFalse(mismatch.allowsPipelinePrefetch)
        assertEquals(CuaRiskGate.REASON_PACKAGE_MISMATCH, mismatch.reason)

        val r1Mismatch = CuaRiskGate.assess(
            RilAction.ConfirmSend("妈妈", "吃过了"),
            context(snapshot, pkg = "com.other.app"),
        )
        assertTrue(r1Mismatch.blocked)
        assertFalse(r1Mismatch.requiresManualConfirmation)
        assertFalse(CuaRiskGate.isConfirmationUiAllowed(r1Mismatch, ActionSource.IN_APP))

        val forgedNode = node(1, text = "伪造节点")
        val nodeMismatch = CuaRiskGate.assess(
            RilAction.TapNode(1),
            context(snapshot, targetNode = forgedNode),
        )
        assertTrue(nodeMismatch.blocked)
        assertFalse(nodeMismatch.autoExecutable)
        assertEquals(CuaRiskGate.REASON_TARGET_NODE_MISMATCH, nodeMismatch.reason)

        val actualNode = snapshot.nodeById(1)!!
        val matched = CuaRiskGate.assess(
            RilAction.TapNode(1),
            context(snapshot, targetNode = actualNode),
        )
        assertEquals(ActionRisk.R0, matched.risk)
        assertTrue(matched.autoExecutable)

        val missing = CuaRiskGate.assess(RilAction.TapNode(99), context(snapshot))
        assertTrue(missing.blocked)
        assertFalse(missing.autoExecutable)
        assertFalse(missing.allowsPipelinePrefetch)
        assertEquals(CuaRiskGate.REASON_TARGET_NODE_MISSING, missing.reason)
    }

    @Test
    fun `dry run never produces auto gesture permission`() {
        val snapshot = screen(listOf(node(1, text = "今日持仓盈亏")))
        val live = CuaRiskGate.assess(RilAction.Read("x"), context(snapshot, mode = ExecutionMode.LIVE))
        assertTrue(live.autoExecutable)
        assertTrue(live.allowsPipelinePrefetch)
        assertTrue(CuaRiskGate.allowsUnattendedGesture(live, ExecutionMode.LIVE))

        val dry = CuaRiskGate.assess(RilAction.Read("x"), context(snapshot, mode = ExecutionMode.DRY_RUN))
        assertEquals(ActionRisk.R0, dry.risk)
        assertFalse(dry.autoExecutable)
        assertFalse(dry.allowsPipelinePrefetch)
        assertTrue(dry.dryRun)
        assertFalse(dry.blocked)
        assertFalse(CuaRiskGate.allowsUnattendedGesture(dry, ExecutionMode.LIVE))
        assertFalse(CuaRiskGate.allowsUnattendedGesture(dry, ExecutionMode.DRY_RUN))

        val dryR1 = CuaRiskGate.assess(
            RilAction.ConfirmSend("妈妈", "吃过了"),
            context(snapshot, mode = ExecutionMode.DRY_RUN),
        )
        assertFalse(dryR1.autoExecutable)
        assertFalse(CuaRiskGate.allowsUnattendedGesture(dryR1, ExecutionMode.LIVE))
        assertFalse(CuaRiskGate.isConfirmationUiAllowed(dryR1, ActionSource.IN_APP))
        assertNull(CuaRiskGate.issueConfirmationGrant(dryR1, RilAction.ConfirmSend("妈妈", "吃过了"), context(snapshot, mode = ExecutionMode.DRY_RUN), ActionSource.IN_APP))

        val dryR2 = CuaRiskGate.assess(RilAction.Handoff("payment_page"), context(snapshot, mode = ExecutionMode.DRY_RUN))
        assertTrue(dryR2.blocked)
        assertTrue(dryR2.requiresHumanTakeover)
    }

    @Test
    fun `confirmation grant binds payload package revision and is single use`() {
        val snapshot = screen(revision = 3)
        val ctx = context(snapshot, revision = 3)
        val action = RilAction.ConfirmSend("妈妈", "吃过了")
        val assessment = CuaRiskGate.assess(action, ctx)
        assertTrue(CuaRiskGate.isConfirmationUiAllowed(assessment, ActionSource.IN_APP))

        val grant = CuaRiskGate.issueConfirmationGrant(assessment, action, ctx, ActionSource.IN_APP)
        assertNotNull(grant)
        grant!!
        assertEquals(snapshot.normalizedPackage, grant.packageName)
        assertEquals(snapshot.screenRevision, grant.screenRevision)
        assertFalse(grant.isConsumed)
        assertTrue(grant.consume(action, snapshot.normalizedPackage, snapshot.screenRevision))
        assertTrue(grant.isConsumed)
        assertFalse("grant must be single use", grant.consume(action, snapshot.normalizedPackage, snapshot.screenRevision))

        val other = CuaRiskGate.issueConfirmationGrant(assessment, action, ctx, ActionSource.IN_APP)!!
        assertFalse(other.consume(RilAction.ConfirmSend("妈妈", "改过了"), snapshot.normalizedPackage, snapshot.screenRevision))
        assertFalse(other.consume(RilAction.ConfirmSend("爸爸", "吃过了"), snapshot.normalizedPackage, snapshot.screenRevision))
        assertFalse(other.consume(action, "com.other.app", snapshot.screenRevision))
        assertFalse(other.consume(action, snapshot.normalizedPackage, ScreenRevision(4)))
        assertTrue(other.consume(action, snapshot.normalizedPackage, snapshot.screenRevision))

        assertNull(CuaRiskGate.issueConfirmationGrant(assessment, action, ctx, ActionSource.VOICE))

        val fingerprint = CuaRiskGate.actionFingerprint(action, snapshot.normalizedPackage, snapshot.screenRevision)
        assertEquals(fingerprint, CuaRiskGate.actionFingerprint(RilAction.ConfirmSend("妈妈", "吃过了"), snapshot.normalizedPackage, snapshot.screenRevision))
        assertFalse(fingerprint == CuaRiskGate.actionFingerprint(RilAction.ConfirmSend("妈妈", "改过了"), snapshot.normalizedPackage, snapshot.screenRevision))
        assertFalse(fingerprint == CuaRiskGate.actionFingerprint(action, "com.other.app", snapshot.screenRevision))
        assertFalse(fingerprint == CuaRiskGate.actionFingerprint(action, snapshot.normalizedPackage, ScreenRevision(4)))
    }

    @Test
    fun `r2 is never confirmable and grants are never issued for r2`() {
        val snapshot = screen(listOf(node(1, text = "收银台")))
        val ctx = context(snapshot)
        val r2 = CuaRiskGate.assess(RilAction.TapNode(1), ctx)
        listOf(
            ActionSource.IN_APP,
            ActionSource.NOTIFICATION,
            ActionSource.ISLAND,
            ActionSource.DIALOG_RECOVERY,
            ActionSource.VOICE,
        ).forEach { source ->
            assertFalse(CuaRiskGate.isConfirmationUiAllowed(r2, source))
            assertNull(CuaRiskGate.issueConfirmationGrant(r2, RilAction.TapNode(1), ctx, source))
        }
        assertFalse(CuaRiskGate.allowsUnattendedGesture(r2, ExecutionMode.LIVE))
        assertFalse(CuaRiskGate.allowsUnattendedGesture(r2, ExecutionMode.DRY_RUN))
    }
}
