package com.xiaod.agent.core.cua

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Skydive 阶段 B 交付一：视觉兜底触发策略、350ms 截屏节流（阶段 C 收紧）、8×8 dHash 静止帧判定、
 * 等比降采样、全黑帧网格采样与窗口坐标映射纯函数单测。
 */
class CuaVisionFallbackPolicyTest {

    private fun visionConfig(enabled: Boolean = true, bindingValid: Boolean = true): CuaVisionConfig {
        val draft = CuaVisionConfig(
            enabled = enabled,
            apiKey = "sk-vision-test-12345678",
            baseUrl = "https://vision.example.com/v1",
            model = "glm-4v-flash",
        )
        return draft.copy(
            boundCredentialFingerprint = if (bindingValid) draft.credentialFingerprint else "0000000000000000",
        )
    }

    private fun node(
        id: Int,
        text: String,
        clickable: Boolean = true,
        editable: Boolean = false,
        desc: String = "",
        bounds: IntBounds = IntBounds(0, id * 100, 500, id * 100 + 80),
    ) = UiNodeItem(
        id = id,
        text = text,
        contentDescription = desc,
        bounds = bounds,
        clickable = clickable,
        editable = editable,
    )

    private fun screen(
        nodes: List<UiNodeItem>,
        pkg: String = "com.demo.app",
        width: Int = 1080,
        height: Int = 2400,
        title: String = "首页",
    ) = UiScreenSnapshot(
        packageName = pkg,
        screenRevision = ScreenRevision(1L),
        nodes = nodes,
        windowTitle = title,
        screenWidth = width,
        screenHeight = height,
    )

    private fun plan(
        nodes: List<UiNodeItem>,
        pkg: String = "com.demo.app",
        width: Int = 1080,
        height: Int = 2400,
        title: String = "首页",
    ): AndroidSecureMask.MaskPlan =
        AndroidSecureMask.sanitizeScreen(screen(nodes, pkg, width, height, title))

    private fun sparseNodes() = listOf(node(1, "视频"))

    private fun denseNodes() = listOf(
        node(1, "推荐"),
        node(2, "关注"),
        node(3, "消息"),
        node(4, "我的"),
    )

    @Test
    fun `default off or invalid binding never requests vision even on sparse page with visual goal`() {
        val sparsePlan = plan(sparseNodes())
        assertEquals(
            null,
            CuaVisionFallbackPolicy.shouldRequestVision(sparsePlan, CuaVisionConfig(), "点击右上角广告叉号"),
        )
        assertEquals(
            null,
            CuaVisionFallbackPolicy.shouldRequestVision(
                sparsePlan,
                visionConfig(enabled = false),
                "点击右上角广告叉号",
            ),
        )
        assertEquals(
            null,
            CuaVisionFallbackPolicy.shouldRequestVision(
                sparsePlan,
                visionConfig(bindingValid = false),
                "点击右上角广告叉号",
            ),
        )
        // 有 Key 但未绑定指纹（跨 Base URL 错配）同样不可用。
        val unbound = CuaVisionConfig(
            enabled = true,
            apiKey = "sk-vision-test-12345678",
            baseUrl = "https://vision.example.com/v1",
            model = "glm-4v-flash",
        )
        assertFalse(unbound.usable)
        assertEquals(
            null,
            CuaVisionFallbackPolicy.shouldRequestVision(sparsePlan, unbound, "点击右上角广告叉号"),
        )
    }

    @Test
    fun `sparse tree triggers only with usable config and valid screen size`() {
        val config = visionConfig()
        val sparsePlan = plan(sparseNodes())
        assertEquals(
            VisionTriggerReason.SPARSE_TREE,
            CuaVisionFallbackPolicy.shouldRequestVision(sparsePlan, config, "播放视频"),
        )
        assertEquals(1, CuaVisionFallbackPolicy.countLabeledInteractiveNodes(sparsePlan))

        val densePlan = plan(denseNodes())
        assertEquals(4, CuaVisionFallbackPolicy.countLabeledInteractiveNodes(densePlan))
        assertNull(CuaVisionFallbackPolicy.shouldRequestVision(densePlan, config, "打开设置"))

        val invalidSizePlan = plan(sparseNodes(), width = 0, height = 0)
        assertFalse(CuaVisionFallbackPolicy.isSparseTree(invalidSizePlan))
        assertNull(CuaVisionFallbackPolicy.shouldRequestVision(invalidSizePlan, config, "播放视频"))
    }

    @Test
    fun `stalled progress triggers on same package same signature or prior stalled flag`() {
        val config = visionConfig()
        val densePlan = plan(denseNodes())
        val fresh = CuaVisionFallbackPolicy.progressAfterTurn(densePlan)
        assertEquals(
            VisionTriggerReason.STALLED_PROGRESS,
            CuaVisionFallbackPolicy.shouldRequestVision(densePlan, config, "打开设置", fresh),
        )
        assertNull(
            CuaVisionFallbackPolicy.shouldRequestVision(
                densePlan,
                config,
                "打开设置",
                fresh.copy(lastPackage = "com.other.app"),
            ),
        )
        assertNull(
            CuaVisionFallbackPolicy.shouldRequestVision(
                densePlan,
                config,
                "打开设置",
                fresh.copy(lastTreeSignature = "different-signature"),
            ),
        )
        assertEquals(
            VisionTriggerReason.STALLED_PROGRESS,
            CuaVisionFallbackPolicy.shouldRequestVision(
                densePlan,
                config,
                "打开设置",
                VisionProgressState(lastPackage = "com.demo.app", lastTurnStalled = true),
            ),
        )
        // 上一轮停滞标记与当前包名不同：不跨包误判。
        assertNull(
            CuaVisionFallbackPolicy.shouldRequestVision(
                densePlan,
                config,
                "打开设置",
                VisionProgressState(lastPackage = "com.other.app", lastTurnStalled = true),
            ),
        )
        assertNull(
            CuaVisionFallbackPolicy.shouldRequestVision(
                densePlan,
                config,
                "打开设置",
                VisionProgressState(),
            ),
        )
    }

    @Test
    fun `visual intent keywords trigger on non sparse page`() {
        val config = visionConfig()
        val densePlan = plan(denseNodes())
        val keywords = listOf(
            "图标", "图片", "封面", "画面", "广告", "叉号", "关闭按钮", "红色按钮",
            "左下角", "右下角", "右上角", "左上角", "中间", "看图",
        )
        keywords.forEach { keyword ->
            assertEquals(
                "keyword=$keyword",
                VisionTriggerReason.VISUAL_INTENT,
                CuaVisionFallbackPolicy.shouldRequestVision(densePlan, config, "请处理这个${keyword}"),
            )
        }
        assertNull(CuaVisionFallbackPolicy.shouldRequestVision(densePlan, config, "打开设置"))
    }

    @Test
    fun `sensitive permission and blackout plans never trigger vision`() {
        val config = visionConfig()
        val payPlan = plan(listOf(node(1, "收银台", clickable = false)), title = "收银台")
        assertTrue(payPlan.requiresHumanTakeover)
        assertNull(
            CuaVisionFallbackPolicy.shouldRequestVision(payPlan, config, "点击右上角关闭按钮"),
        )

        val permissionPlan = plan(sparseNodes(), pkg = "com.android.permissioncontroller")
        assertNull(
            CuaVisionFallbackPolicy.shouldRequestVision(permissionPlan, config, "点击右上角关闭按钮"),
        )
        val installerPlan = plan(sparseNodes(), pkg = "com.android.packageinstaller")
        assertNull(
            CuaVisionFallbackPolicy.shouldRequestVision(installerPlan, config, "点击右上角关闭按钮"),
        )

        val densePlan = plan(denseNodes())
        assertNull(
            CuaVisionFallbackPolicy.shouldRequestVision(
                densePlan.copy(captureAllowed = false),
                config,
                "点击图标",
            ),
        )
        assertNull(
            CuaVisionFallbackPolicy.shouldRequestVision(
                densePlan.copy(blackoutRequired = true),
                config,
                "点击图标",
            ),
        )
        assertNull(
            CuaVisionFallbackPolicy.shouldRequestVision(
                densePlan.copy(requiresHumanTakeover = true),
                config,
                "点击图标",
            ),
        )
        assertNull(
            CuaVisionFallbackPolicy.shouldRequestVision(
                densePlan.copy(maskedScreen = densePlan.maskedScreen.copy(isSecureWindow = true)),
                config,
                "点击图标",
            ),
        )
    }

    @Test
    fun `frame throttle enforces 350ms hard interval`() {
        var now = 1_000L
        val throttle = CuaVisionFrameThrottle(clock = { now })
        assertTrue(throttle.tryAcquire())
        now += 349L
        assertFalse(throttle.tryAcquire())
        assertEquals(1L, throttle.remainingCooldownMs())
        now += 1L
        assertEquals(0L, throttle.remainingCooldownMs())
        assertTrue(throttle.tryAcquire())
        now += 100L
        assertFalse(throttle.tryAcquire())
        throttle.reset()
        assertTrue(throttle.tryAcquire())
    }

    @Test
    fun `vision frame hash computes 8x8 dHash and hamming distance static decision`() {
        val zeros = Array(8) { IntArray(8) }
        assertEquals(0L, VisionFrameHash.fromGrayGrid(zeros))
        val firstColumnBright = Array(8) { row -> IntArray(8) { col -> if (col == 0) 255 else 0 } }
        assertEquals(0x0101010101010101L, VisionFrameHash.fromGrayGrid(firstColumnBright))

        val gradient = Array(8) { row -> IntArray(8) { col -> row * 10 + col * 5 } }
        val hash = VisionFrameHash.fromGrayGrid(gradient)
        assertEquals(0, VisionFrameHash.hammingDistance(hash, hash))
        assertTrue(VisionFrameHash.isStaticFrame(hash, hash, hasNewExecutedAction = false))
        assertTrue(VisionFrameHash.isStaticFrame(hash, hash xor 3L, hasNewExecutedAction = false))
        assertFalse(VisionFrameHash.isStaticFrame(hash, hash xor 7L, hasNewExecutedAction = false))
        assertFalse(VisionFrameHash.isStaticFrame(hash, hash, hasNewExecutedAction = true))
        assertFalse(VisionFrameHash.isStaticFrame(null, hash, hasNewExecutedAction = false))

        val pixels = IntArray(64) { index ->
            val x = index % 8
            val y = index / 8
            (0xFF shl 24) or ((x * 30) shl 16) or ((y * 30) shl 8) or (x * 10 + y)
        }
        val fromPixels = VisionFrameHash.computeDHash(pixels, 8, 8)
        // 水平单调递增图在循环右邻比较下除末列回绕外前 7 列均为 false → 每行只有 bit 7 置位。
        assertEquals(0x7F7F7F7F7F7F7F7FL.inv(), fromPixels)
        val invertedPixels = IntArray(64) { index ->
            val x = index % 8
            val y = index / 8
            (0xFF shl 24) or (((7 - x) * 30) shl 16) or ((y * 30) shl 8)
        }
        val invertedHash = VisionFrameHash.computeDHash(invertedPixels, 8, 8)
        assertEquals(0x7F7F7F7F7F7F7F7FL, invertedHash)
        assertEquals(64, VisionFrameHash.hammingDistance(fromPixels, invertedHash))
    }

    @Test
    fun `computeDownsampleSize respects short and long side limits and never upscales`() {
        assertEquals(432 to 960, computeDownsampleSize(1080, 2400))
        assertEquals(960 to 432, computeDownsampleSize(2400, 1080))
        assertEquals(540 to 960, computeDownsampleSize(1080, 1920))
        assertEquals(400 to 300, computeDownsampleSize(400, 300))
        assertEquals(1 to 1, computeDownsampleSize(1, 1))
        assertEquals(48 to 960, computeDownsampleSize(100, 2000))
        assertEquals(960 to 48, computeDownsampleSize(2000, 100))
        val ultraNarrow = computeDownsampleSize(100, 5000)
        assertTrue(ultraNarrow.first <= 540 && ultraNarrow.second <= 960)
        assertEquals(960, ultraNarrow.second)
        assertEquals(19, ultraNarrow.first)
        val ultraWide = computeDownsampleSize(5000, 100)
        assertTrue(ultraWide.first <= 960 && ultraWide.second <= 540)
        assertEquals(960, ultraWide.first)
        assertEquals(19, ultraWide.second)
        assertEquals(0 to 0, computeDownsampleSize(0, 100))
        assertEquals(0 to 0, computeDownsampleSize(-10, 100))
        assertEquals(0 to 0, computeDownsampleSize(100, 0))
        listOf(1080 to 2400, 1440 to 3200, 720 to 1600, 1080 to 1920, 100 to 5000).forEach { (w, h) ->
            val (scaledW, scaledH) = computeDownsampleSize(w, h)
            assertTrue(scaledW <= 960 && scaledH <= 960)
            assertTrue(minOf(scaledW, scaledH) <= 540)
            assertTrue(scaledW <= w && scaledH <= h)
        }
    }

    @Test
    fun `all black frame grid sampling uses 99 percent threshold`() {
        val black = 0xFF000000.toInt()
        val nearBlack = 0xFF040404.toInt()
        val white = 0xFFFFFFFF.toInt()
        val allBlack = IntArray(144) { black }
        assertTrue(isAllBlackFrameFromArgb(allBlack, 12, 12))
        assertTrue(isAllBlackFrameFromArgb(IntArray(144) { nearBlack }, 12, 12))
        assertFalse(isAllBlackFrameFromArgb(IntArray(144) { 0xFF050505.toInt() }, 12, 12))

        val mostlyBlack = IntArray(144) { black }
        mostlyBlack[143] = white
        assertTrue("143/144 = 99.3% >= 99%", isAllBlackFrameFromArgb(mostlyBlack, 12, 12))

        val belowThreshold = IntArray(144) { black }
        // 在内部 80% 视口放置非黑像素（模拟正常暗黑模式文字/图标）：应识别为非全黑帧（allowed）
        for (y in 2..4) {
            for (x in 2..4) {
                belowThreshold[y * 12 + x] = white
            }
        }
        assertFalse("内部视口存在 9% 亮像素不应误判为全黑帧", isAllBlackFrameFromArgb(belowThreshold, 12, 12))

        // 红队绕过回归：顶部 2 像素状态栏亮像素 + 内部纯黑（FLAG_SECURE 特征）必须判为全黑帧拦截！
        val statusBarBlack = IntArray(120 * 240) { black }
        for (y in 0 until 2) {
            for (x in 0 until 120) {
                statusBarBlack[y * 120 + x] = white
            }
        }
        assertTrue("顶部状态栏亮条但内部纯黑必须判为全黑帧", isAllBlackFrameFromArgb(statusBarBlack, 120, 240))

        assertFalse(isAllBlackFrameFromArgb(IntArray(144) { white }, 12, 12))
        assertFalse(isAllBlackFrameFromArgb(IntArray(0), 0, 0))
        assertFalse(isAllBlackFrameFromArgb(IntArray(10), 12, 12))
    }

    @Test
    fun `v5 system permission packages cover Xiaomi HyperOS GMS Samsung and truncated tree blocks vision`() {
        val config = visionConfig()
        val oemPermissionPkgs = listOf(
            "com.lbe.security.miui",
            "com.miui.packageinstaller",
            "com.miui.securitycenter",
            "com.google.android.permissioncontroller",
            "com.google.android.packageinstaller",
            "com.samsung.android.permissioncontroller",
            "com.android.systemui",
        )
        oemPermissionPkgs.forEach { pkg ->
            assertTrue("isSystemPermissionPackage 必须拦截 $pkg", CuaVisionFallbackPolicy.isSystemPermissionPackage(pkg))
            val permPlan = plan(sparseNodes(), pkg = pkg)
            assertNull("权限/系统包 $pkg 绝不触发视觉", CuaVisionFallbackPolicy.shouldRequestVision(permPlan, config, "点击图标"))
            assertEquals("system_permission_dialog", CuaVisionFrameSanitizer.precheckPlan(permPlan, pkg))
        }

        // 截断树（truncated = true）时禁止自动截屏外发，防止被截断的密码/支付控件漏涂黑。
        val sparsePlan = plan(sparseNodes())
        assertNull(
            "truncated=true 必须拒绝触发视觉截屏",
            CuaVisionFallbackPolicy.shouldRequestVision(sparsePlan, config, "点击图标", truncated = true),
        )

        // 32 位整型乘法溢出回归：65536*65536 在 Int 下溢出为 0，Long 守卫必须拦截为 IllegalArgumentException 而非 ArrayIndexOutOfBounds。
        var threwIae = false
        try {
            VisionFrameHash.computeDHash(IntArray(16), 65536, 65536)
        } catch (_: IllegalArgumentException) {
            threwIae = true
        }
        assertTrue("computeDHash 必须用 Long 校验拒绝 65536x65536 缓冲不足", threwIae)
        assertFalse(isAllBlackFrameFromArgb(IntArray(16), 65536, 65536))
    }

    @Test
    fun `mapVisionPointToScreenNormalized is identity for full screen and exact for split window`() {
        val full = IntBounds(0, 0, 1080, 2400)
        assertEquals(500 to 600, mapVisionPointToScreenNormalized(500, 600, full, 1080, 2400))
        assertEquals(0 to 0, mapVisionPointToScreenNormalized(0, 0, full, 1080, 2400))
        assertEquals(1000 to 1000, mapVisionPointToScreenNormalized(1000, 1000, full, 1080, 2400))
        assertEquals(1000 to 0, mapVisionPointToScreenNormalized(1200, -5, full, 1080, 2400))

        // 分屏下半屏：top=1000, height=1200；窗口内 y=500 对应全屏 667。
        val lowerSplit = IntBounds(0, 1000, 1080, 2200)
        assertEquals(500 to 667, mapVisionPointToScreenNormalized(500, 500, lowerSplit, 1080, 2400))
        assertEquals(0 to 417, mapVisionPointToScreenNormalized(0, 0, lowerSplit, 1080, 2400))
        assertEquals(1000 to 917, mapVisionPointToScreenNormalized(1000, 1000, lowerSplit, 1080, 2400))

        // 右半屏小窗：left=540, top=0, width=540, height=1200。
        val rightWindow = IntBounds(540, 0, 1080, 1200)
        assertEquals(750 to 250, mapVisionPointToScreenNormalized(500, 500, rightWindow, 1080, 2400))

        // 非法屏幕尺寸 / 空窗口：夹紧后恒等兜底。
        assertEquals(100 to 200, mapVisionPointToScreenNormalized(100, 200, IntBounds(0, 0, 0, 0), 1080, 2400))
        assertEquals(100 to 200, mapVisionPointToScreenNormalized(100, 200, full, 0, 0))
    }

    @Test
    fun `precheck plan blocks sensitive and system permission screens before capture`() {
        val payPlan = plan(listOf(node(1, "收银台", clickable = false)), title = "收银台")
        val payReason = CuaVisionFrameSanitizer.precheckPlan(payPlan, "com.demo.app")
        assertNotNull(payReason)
        assertTrue(payReason!!.startsWith("sensitive_plan"))

        val densePlan = plan(denseNodes())
        // plan 包名与期望权限包不一致同样非空拦截（package_mismatch）；包名一致时命中 system_permission_dialog。
        assertEquals(
            "package_mismatch",
            CuaVisionFrameSanitizer.precheckPlan(densePlan, "com.android.permissioncontroller"),
        )
        assertEquals(
            "system_permission_dialog",
            CuaVisionFrameSanitizer.precheckPlan(
                plan(denseNodes(), pkg = "com.android.packageinstaller"),
                "com.android.packageinstaller",
            ),
        )
        assertEquals(
            "expected_package_blank",
            CuaVisionFrameSanitizer.precheckPlan(plan(denseNodes(), pkg = ""), ""),
        )
        assertEquals(
            "expected_package_blank",
            CuaVisionFrameSanitizer.precheckPlan(densePlan, ""),
        )
        assertEquals(
            "package_mismatch",
            CuaVisionFrameSanitizer.precheckPlan(densePlan, "com.other.app"),
        )
        assertNull(CuaVisionFrameSanitizer.precheckPlan(densePlan, "com.demo.app"))
        assertEquals(
            "capture_not_allowed",
            CuaVisionFrameSanitizer.precheckPlan(densePlan.copy(captureAllowed = false), "com.demo.app"),
        )
        assertEquals(
            "blackout_required",
            CuaVisionFrameSanitizer.precheckPlan(densePlan.copy(blackoutRequired = true), "com.demo.app"),
        )
    }
}
