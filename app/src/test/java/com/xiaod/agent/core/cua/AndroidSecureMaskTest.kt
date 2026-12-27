package com.xiaod.agent.core.cua

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidSecureMaskTest {

    private fun node(
        id: Int,
        text: String = "",
        desc: String = "",
        viewId: String = "",
        password: Boolean = false,
        bounds: IntBounds = IntBounds(0, id * 100, 500, id * 100 + 80),
    ) = UiNodeItem(
        id = id,
        text = text,
        contentDescription = desc,
        viewId = viewId,
        bounds = bounds,
        isPassword = password,
    )

    private fun screen(
        nodes: List<UiNodeItem>,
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

    @Test
    fun `masks password nodes and forbids capture on password screens`() {
        val password = node(1, text = "hunter2", desc = "密码输入框", viewId = "et_password", password = true)
        assertTrue(AndroidSecureMask.isSensitiveNode(password))
        val plan = AndroidSecureMask.sanitizeScreen(screen(listOf(password)))
        val masked = plan.maskedScreen.nodes.single()
        assertEquals(AndroidSecureMask.MASKED_SECRET, masked.text)
        assertEquals(AndroidSecureMask.MASKED_SECRET, masked.contentDescription)
        assertEquals(setOf(1), plan.maskedNodeIds)
        assertEquals(1, plan.maskedNodeCount)
        assertEquals("hunter2", password.text)
        assertFalse(plan.captureAllowed)
        assertTrue(plan.requiresHumanTakeover)
        assertTrue(plan.blackoutRequired)
        assertTrue(plan.maskBounds.isEmpty())
        assertEquals(AndroidSecureMask.SensitiveKind.PASSWORD_KEYBOARD, plan.sensitiveKind)
    }

    @Test
    fun `masks sms codes dynamic passcodes id cards and bank cards but keeps normal text`() {
        val sms = node(1, text = "您的验证码是 482913，5分钟内有效")
        val smsReversed = node(2, text = "778899 是您的校验码")
        val smsByViewId = node(3, text = "123456", viewId = "et_verify_code")
        val dynamicPasscode = node(4, text = "您的动态口令是 883412")
        val dynamicPasscode2 = node(5, text = "动态口令：552199")
        val englishPasscode = node(6, text = "One-time passcode: 482910")
        val id18 = node(7, text = "110101199003071234")
        val id18x = node(8, text = "11010119900307123X")
        val id15 = node(9, text = "110101900307123")
        val bankSingle = node(10, text = "6222 0202 1234 5678")
        val bankDash = node(11, text = "6222-0202-1234-5678")
        val bankDoubleSpace = node(12, text = "6222  0202  1234  5678")
        val bankTripleSpace = node(13, text = "6222   0202   1234   5678")
        val bankFullWidth = node(14, text = "６２２２ ０２０２ １２３４ ５６７８")
        val normal = node(15, text = "今日持仓盈亏 +1,284.50 元")
        val phone = node(16, text = "13800138000")

        listOf(
            sms, smsReversed, smsByViewId, dynamicPasscode, dynamicPasscode2, englishPasscode,
            id18, id18x, id15, bankSingle, bankDash, bankDoubleSpace, bankTripleSpace, bankFullWidth,
        ).forEach { assertTrue("node ${it.id} should be masked", AndroidSecureMask.isSensitiveNode(it)) }
        assertFalse(AndroidSecureMask.isSensitiveNode(normal))
        assertFalse(AndroidSecureMask.isSensitiveNode(phone))

        val plan = AndroidSecureMask.sanitizeScreen(
            screen(listOf(sms, dynamicPasscode, id15, bankDoubleSpace, normal, phone)),
        )
        assertEquals(setOf(1, 4, 9, 12), plan.maskedNodeIds)
        assertEquals(AndroidSecureMask.MASKED_SECRET, plan.maskedScreen.nodes[0].text)
        assertEquals(AndroidSecureMask.MASKED_SECRET, plan.maskedScreen.nodes[1].text)
        assertEquals(AndroidSecureMask.MASKED_SECRET, plan.maskedScreen.nodes[2].text)
        assertEquals(AndroidSecureMask.MASKED_SECRET, plan.maskedScreen.nodes[3].text)
        assertEquals("今日持仓盈亏 +1,284.50 元", plan.maskedScreen.nodes[4].text)
        assertEquals("13800138000", plan.maskedScreen.nodes[5].text)
        assertEquals(4, plan.maskBounds.size)
        assertTrue(plan.captureAllowed)
        assertFalse(plan.requiresHumanTakeover)
        assertFalse(plan.blackoutRequired)
    }

    @Test
    fun `masks sensitive contentDescription windowTitle and adjacent otp nodes`() {
        val node = node(1, text = "消息", desc = "短信验证码 778899")
        assertTrue(AndroidSecureMask.isSensitiveNode(node))
        val plan = AndroidSecureMask.sanitizeScreen(screen(listOf(node)))
        assertEquals(AndroidSecureMask.MASKED_SECRET, plan.maskedScreen.nodes.single().contentDescription)

        val splitOtp = screen(
            listOf(
                node(1, text = "请输入验证码"),
                node(2, text = "482910", viewId = "tv_digits"),
                node(3, text = "正常内容"),
            ),
            title = "【银行】验证码 882910",
        )
        val splitPlan = AndroidSecureMask.sanitizeScreen(splitOtp)
        assertEquals(AndroidSecureMask.MASKED_SECRET, splitPlan.maskedScreen.windowTitle)
        assertEquals(setOf(1, 2), splitPlan.maskedNodeIds)
        assertEquals(AndroidSecureMask.MASKED_SECRET, splitPlan.maskedScreen.nodes[0].text)
        assertEquals(AndroidSecureMask.MASKED_SECRET, splitPlan.maskedScreen.nodes[1].text)
        assertEquals("正常内容", splitPlan.maskedScreen.nodes[2].text)
        assertFalse(splitPlan.captureAllowed)
        assertTrue(splitPlan.blackoutRequired)
    }

    @Test
    fun `adjacent otp digits carried in contentDescription are masked while normal neighbor is kept`() {
        val plan = AndroidSecureMask.sanitizeScreen(
            screen(
                listOf(
                    node(1, text = "请输入验证码"),
                    node(2, text = "", desc = "482910"),
                    node(3, text = "正常内容"),
                ),
            ),
        )
        assertEquals(setOf(1, 2), plan.maskedNodeIds)
        assertEquals(AndroidSecureMask.MASKED_SECRET, plan.maskedScreen.nodes[0].text)
        assertEquals(AndroidSecureMask.MASKED_SECRET, plan.maskedScreen.nodes[1].contentDescription)
        assertEquals("正常内容", plan.maskedScreen.nodes[2].text)
    }

    @Test
    fun `detects payment screens password screens biometric secure windows and bank packages`() {
        val cashier = AndroidSecureMask.detectSensitiveScreen(
            screen(listOf(node(1, text = "收银台"), node(2, text = "订单金额 ¥99.00"))),
        )
        assertTrue(cashier.sensitive)
        assertEquals(AndroidSecureMask.SensitiveKind.PAYMENT_PAGE, cashier.kind)

        val payPassword = AndroidSecureMask.detectSensitiveScreen(screen(listOf(node(1, text = "请输入支付密码"))))
        assertEquals(AndroidSecureMask.SensitiveKind.PAYMENT_PAGE, payPassword.kind)

        val checkout = AndroidSecureMask.detectSensitiveScreen(
            screen(listOf(node(1, text = "Payment summary"), node(2, text = "Pay now")), title = "Checkout"),
        )
        assertEquals(AndroidSecureMask.SensitiveKind.PAYMENT_PAGE, checkout.kind)

        val paymentTitle = AndroidSecureMask.detectSensitiveScreen(screen(listOf(node(1, text = "x")), title = "Payment"))
        assertEquals(AndroidSecureMask.SensitiveKind.PAYMENT_PAGE, paymentTitle.kind)

        val enterPassword = AndroidSecureMask.detectSensitiveScreen(screen(listOf(node(1, text = "Enter password"))))
        assertTrue(enterPassword.sensitive)
        assertEquals(AndroidSecureMask.SensitiveKind.PASSWORD_KEYBOARD, enterPassword.kind)
        val enterPlan = AndroidSecureMask.sanitizeScreen(screen(listOf(node(1, text = "Enter password"))))
        assertFalse(enterPlan.captureAllowed)
        assertEquals(AndroidSecureMask.MASKED_SECRET, enterPlan.maskedScreen.nodes.single().text)

        val keyboard = AndroidSecureMask.detectSensitiveScreen(screen(listOf(node(1, text = "1")), keyboardPassword = true))
        assertEquals(AndroidSecureMask.SensitiveKind.PASSWORD_KEYBOARD, keyboard.kind)

        val biometric = AndroidSecureMask.detectSensitiveScreen(screen(listOf(node(1, text = "请验证指纹以继续"))))
        assertEquals(AndroidSecureMask.SensitiveKind.BIOMETRIC, biometric.kind)

        val secure = AndroidSecureMask.detectSensitiveScreen(screen(listOf(node(1, text = "正常页面")), secure = true))
        assertEquals(AndroidSecureMask.SensitiveKind.SECURE_WINDOW, secure.kind)

        val bankPackage = AndroidSecureMask.detectSensitiveScreen(screen(listOf(node(1, text = "首页")), pkg = "com.cmb.pb"))
        assertTrue(bankPackage.sensitive)
        assertEquals(AndroidSecureMask.SensitiveKind.PAYMENT_PAGE, bankPackage.kind)

        val normal = AndroidSecureMask.detectSensitiveScreen(screen(listOf(node(1, text = "今日持仓盈亏 +1,284.50 元"))))
        assertFalse(normal.sensitive)

        // 泛词不再锁整屏：待支付 / 微信支付 / 确认支付按钮所在页面本身不判敏感，只由按钮级词表升级。
        listOf("待支付", "微信支付", "确认支付", "Confirm payment", "Pay now").forEach { label ->
            val s = screen(listOf(node(1, text = label)))
            assertFalse("$label must not lock whole screen", AndroidSecureMask.detectSensitiveScreen(s).sensitive)
        }
    }

    @Test
    fun `sensitive screen forbids capture and requires blackout instead of node union`() {
        val nodes = listOf(
            node(1, text = "收银台", bounds = IntBounds(0, 0, 500, 100)),
            node(2, text = "订单金额 ¥99.00", bounds = IntBounds(0, 100, 500, 200)),
        )
        val plan = AndroidSecureMask.sanitizeScreen(screen(nodes))
        assertTrue(plan.requiresHumanTakeover)
        assertFalse(plan.captureAllowed)
        assertTrue(plan.blackoutRequired)
        assertTrue(plan.maskBounds.isEmpty())
        assertEquals(AndroidSecureMask.SensitiveKind.PAYMENT_PAGE, plan.sensitiveKind)
    }

    @Test
    fun `identifies sensitive inputs and layered action labels`() {
        assertTrue(AndroidSecureMask.isSensitiveInputNode(node(1, text = "x", password = true)))
        assertTrue(AndroidSecureMask.isSensitiveInputNode(node(1, text = "123456", viewId = "et_otp")))
        assertTrue(AndroidSecureMask.isSensitiveInputNode(node(1, text = "请输入支付密码")))
        assertFalse(AndroidSecureMask.isSensitiveInputNode(node(1, text = "搜索")))
        assertFalse(AndroidSecureMask.isSensitiveInputNode(node(1, text = "忘记密码")))
        assertFalse(AndroidSecureMask.isSensitiveInputNode(null))

        listOf("确认支付", "立即支付", "去支付", "立即付款", "确认付款", "支付订单", "支付", "付款", "Pay now", "Confirm payment", "Checkout", "Pay")
            .forEach { assertTrue("$it should be payment action", AndroidSecureMask.isPaymentActionLabel(it)) }
        listOf("今日持仓盈亏", "待支付", "微信支付", "返回").forEach {
            assertFalse("$it must not be payment action", AndroidSecureMask.isPaymentActionLabel(it))
        }

        listOf("发送", "提交", "确认", "确定", "确认订单", "提交订单", "下单", "购买", "转账", "删除", "待支付", "微信支付", "Send", "Submit", "Confirm", "OK")
            .forEach { assertTrue("$it should be external write", AndroidSecureMask.isExternalWriteLabel(it)) }
        listOf("返回", "今日持仓盈亏", "Pay now").forEach {
            assertFalse("$it must not be external write", AndroidSecureMask.isExternalWriteLabel(it))
        }
    }

    @Test
    fun `maps screen bounds to bitmap pixels across downscale crop and clamping`() {
        val half = AndroidSecureMask.ScreenToBitmapTransform(1080, 2400, 540, 1200)
        assertTrue(half.valid)
        assertEquals(IntBounds(50, 900, 490, 950), AndroidSecureMask.mapScreenBoundsToBitmap(IntBounds(100, 1800, 980, 1900), half))

        val cropped = AndroidSecureMask.ScreenToBitmapTransform(
            sourceWidth = 1080,
            sourceHeight = 2400,
            bitmapWidth = 1080,
            bitmapHeight = 2280,
            captureTop = 120,
        )
        assertTrue(cropped.valid)
        assertEquals(IntBounds(100, 1680, 980, 1780), AndroidSecureMask.mapScreenBoundsToBitmap(IntBounds(100, 1800, 980, 1900), cropped))

        val croppedHalf = AndroidSecureMask.ScreenToBitmapTransform(
            sourceWidth = 1080,
            sourceHeight = 2400,
            bitmapWidth = 540,
            bitmapHeight = 1140,
            captureTop = 120,
        )
        assertEquals(IntBounds(50, 840, 490, 890), AndroidSecureMask.mapScreenBoundsToBitmap(IntBounds(100, 1800, 980, 1900), croppedHalf))

        // 落在截图区域外 → null；部分越界 → 裁剪到画布内。
        assertNull(AndroidSecureMask.mapScreenBoundsToBitmap(IntBounds(0, 0, 1080, 100), cropped))
        assertEquals(IntBounds(0, 10, 100, 40), AndroidSecureMask.mapScreenBoundsToBitmap(IntBounds(-100, 20, 200, 80), half))
        assertEquals(IntBounds(500, 900, 540, 950), AndroidSecureMask.mapScreenBoundsToBitmap(IntBounds(1000, 1800, 1200, 1900), half))

        // 非法变换 fail-closed。
        val invalid = AndroidSecureMask.ScreenToBitmapTransform(0, 2400, 540, 1200)
        assertFalse(invalid.valid)
        assertNull(AndroidSecureMask.mapScreenBoundsToBitmap(IntBounds(0, 0, 10, 10), invalid))
        val badCrop = AndroidSecureMask.ScreenToBitmapTransform(1080, 2400, 540, 1200, captureTop = 2400)
        assertFalse(badCrop.valid)
    }

    @Test
    fun `model output gate blocks sensitive plans and invalid transforms but allows masked normal pages`() {
        val valid = AndroidSecureMask.ScreenToBitmapTransform(1080, 2400, 540, 1200)
        val invalid = AndroidSecureMask.ScreenToBitmapTransform(0, 2400, 540, 1200)

        val normalPlan = AndroidSecureMask.sanitizeScreen(
            screen(listOf(node(1, text = "今日持仓盈亏 +1,284.50 元"), node(2, text = "验证码 482913"))),
        )
        assertTrue(normalPlan.captureAllowed)
        assertFalse(normalPlan.blackoutRequired)
        assertTrue(AndroidSecureMask.canSendToModel(normalPlan, valid))
        assertFalse(AndroidSecureMask.canSendToModel(normalPlan, invalid))

        val sensitivePlan = AndroidSecureMask.sanitizeScreen(screen(listOf(node(1, text = "收银台"))))
        assertFalse(AndroidSecureMask.canSendToModel(sensitivePlan, valid))

        val titlePlan = AndroidSecureMask.sanitizeScreen(
            screen(listOf(node(1, text = "普通内容")), title = "【银行】验证码 882910"),
        )
        assertTrue(titlePlan.blackoutRequired)
        assertFalse(AndroidSecureMask.canSendToModel(titlePlan, valid))
    }

    @Test
    fun `models hide raw text in toString and bounds union is safe`() {
        val secretNode = node(1, text = "482913 验证码", desc = "验证码 482913", viewId = "et_verify_code")
        val snapshot = screen(listOf(secretNode), title = "【银行】验证码 882910")
        val plan = AndroidSecureMask.sanitizeScreen(snapshot)
        assertEquals("482913 验证码", snapshot.nodes[0].text)
        assertFalse(plan.maskedScreen.toString().contains("482913"))
        assertFalse(plan.maskedScreen.toString().contains("882910"))
        assertFalse(secretNode.toString().contains("482913"))
        assertFalse(snapshot.toString().contains("882910"))
        assertEquals("et_verify_code", plan.maskedScreen.nodes[0].viewId)

        assertEquals(IntBounds(0, 0, 500, 200), IntBounds.union(
            listOf(IntBounds(0, 0, 500, 100), IntBounds(0, 100, 500, 200)),
        ))
        assertEquals(IntBounds(10, 20, 100, 80), IntBounds(10, 20, 200, 120).clampTo(100, 80))
        assertNull(IntBounds(200, 200, 300, 300).clampTo(100, 100))
    }

    @Test
    fun `password label masks editable across three decorative nodes on same row`() {
        // P2-B：标签与输入框之间隔着 3 个图标节点，按几何同行右侧判断仍必须脱敏。
        val label = node(1, text = "登录密码", bounds = IntBounds(40, 100, 300, 150))
        val icon1 = node(2, text = "", bounds = IntBounds(305, 110, 320, 140))
        val icon2 = node(3, text = "", bounds = IntBounds(322, 110, 337, 140))
        val icon3 = node(4, text = "", bounds = IntBounds(339, 110, 354, 140))
        val input = node(5, text = "", viewId = "et_custom", bounds = IntBounds(370, 105, 900, 145))
            .copy(editable = true)
        val plan = AndroidSecureMask.sanitizeScreen(screen(listOf(label, icon1, icon2, icon3, input)))
        assertTrue("隔 3 个图标节点仍必须脱敏", 5 in plan.maskedNodeIds)
    }

    @Test
    fun `six digit numeric password separated by decorative nodes never appears in masked text`() {
        val label = node(1, text = "登录密码", bounds = IntBounds(40, 100, 300, 150))
        val deco1 = node(2, text = "", bounds = IntBounds(40, 160, 80, 190))
        val deco2 = node(3, text = "", bounds = IntBounds(90, 160, 130, 190))
        val deco3 = node(4, text = "", bounds = IntBounds(140, 160, 180, 190))
        val input = node(5, text = "482910", viewId = "et_custom", bounds = IntBounds(40, 200, 800, 260))
            .copy(editable = true)
        val plan = AndroidSecureMask.sanitizeScreen(screen(listOf(label, deco1, deco2, deco3, input)))
        assertTrue(5 in plan.maskedNodeIds)
        assertEquals(AndroidSecureMask.MASKED_SECRET, plan.maskedScreen.nodes[4].text)
        val visible = plan.maskedScreen.nodes.joinToString(" ") { it.text + " " + it.contentDescription }
        assertFalse("隔 3 个装饰节点的 6 位纯数字密码不得出现在 maskedScreen 文本里", visible.contains("482910"))
    }

    @Test
    fun `password label in previous card does not mask amount input in next card`() {
        val label = node(1, text = "登录密码", bounds = IntBounds(40, 100, 300, 150))
        val gapFiller = node(2, text = "其他内容", bounds = IntBounds(40, 300, 500, 340))
        val amountInput = node(3, text = "1000", viewId = "et_amount", bounds = IntBounds(40, 420, 800, 480))
            .copy(editable = true)
        val plan = AndroidSecureMask.sanitizeScreen(screen(listOf(label, gapFiller, amountInput)))
        assertFalse("上一卡片密码标签不得误遮下一卡片金额输入框", 3 in plan.maskedNodeIds)
        assertEquals("1000", plan.maskedScreen.nodes[2].text)
    }
}
