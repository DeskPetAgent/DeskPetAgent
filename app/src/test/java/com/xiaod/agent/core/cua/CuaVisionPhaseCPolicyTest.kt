package com.xiaod.agent.core.cua

import com.xiaod.agent.core.llm.DeepSeekClient
import com.xiaod.agent.core.llm.DeepSeekConfig
import com.xiaod.agent.core.llm.DeepSeekRequest
import com.xiaod.agent.core.llm.DeepSeekResponse
import com.xiaod.agent.core.llm.DeepSeekUsage
import com.xiaod.agent.core.model.ConfirmationActionType
import com.xiaod.agent.core.model.ConfirmationRequest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Skydive 阶段 C 新增 JVM 测试类 2：配置钳制、350ms 节流与 360ms 限频退避、ALWAYS_VISION 安全硬闸门矩阵、
 * 全黑/内区 10×10 92% R2 拦截、shouldSkipStaticFrame、dHash 动态稳定等待、Markdown 围栏全矩阵、
 * Composite 双通道降级与 SecureWindowBlocked 绝不降级、编排器通道摘要与急停/切干跑流钩子。
 */
class CuaVisionPhaseCPolicyTest {

    private class FakeDeepSeekClient(
        private val contentProvider: () -> String,
    ) : DeepSeekClient(serviceLabel = "视觉模型测试") {
        val calls = AtomicInteger(0)
        override suspend fun chat(
            config: DeepSeekConfig,
            request: DeepSeekRequest,
            totalTimeoutMs: Long,
        ): DeepSeekResponse {
            calls.incrementAndGet()
            return DeepSeekResponse(
                content = contentProvider(),
                toolCalls = emptyList(),
                usage = DeepSeekUsage(),
                finishReason = "stop",
            )
        }
    }

    private class FakeTextRilClient : CuaRilModelClient {
        val calls = AtomicInteger(0)
        override suspend fun generateTurnChunks(
            goal: String,
            maskedTreePrompt: String,
            historyTrace: List<String>,
        ): Result<List<String>> {
            calls.incrementAndGet()
            return Result.success(listOf("«read!\"文本降级结果\"»\n"))
        }

        override suspend fun generateTurnChunks(
            goal: String,
            maskedTreePrompt: String,
            historyTrace: List<String>,
            visionFrame: SanitizedVisionFrame?,
        ): Result<CuaRilTurnOutput> {
            calls.incrementAndGet()
            return Result.success(CuaRilTurnOutput(listOf("«read!\"文本降级结果\"»\n"), usedVision = false))
        }
    }

    private class QueueVisionProvider(
        private val results: List<VisionCaptureResult>,
    ) : CuaVisionFrameProvider {
        val calls = AtomicInteger(0)
        override suspend fun captureSanitizedFrame(
            plan: AndroidSecureMask.MaskPlan,
            expectedPackageName: String,
        ): VisionCaptureResult {
            val idx = calls.getAndIncrement()
            return results[minOf(idx, results.lastIndex).coerceAtLeast(0)]
        }
    }

    private class StreamAwareFakeProvider(
        private val result: VisionCaptureResult,
    ) : CuaVisionFrameProvider, StreamAwareVisionProvider {
        val clearCalls = AtomicInteger(0)
        val stopCalls = AtomicInteger(0)
        override suspend fun captureSanitizedFrame(
            plan: AndroidSecureMask.MaskPlan,
            expectedPackageName: String,
        ): VisionCaptureResult = result

        override fun isStreamActiveNow(config: CuaVisionConfig): Boolean = config.usable
        override fun latestStreamMeta(): StreamFrameMeta? = null
        override fun clearStreamFramesNow(reason: String) {
            clearCalls.incrementAndGet()
        }
        override fun stopStreamSession(reason: String) {
            stopCalls.incrementAndGet()
        }
    }

    private fun usableVisionConfig(
        triggerMode: CuaVisionTriggerMode = CuaVisionTriggerMode.ON_DEMAND,
        captureChannel: CuaVisionCaptureChannel = CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW,
        enabled: Boolean = true,
        bind: Boolean = true,
    ): CuaVisionConfig {
        val draft = CuaVisionConfig(
            enabled = enabled,
            apiKey = "sk-vision-phasec-123456",
            baseUrl = "https://vision.example.com/v1",
            model = "private-64g-vl",
            triggerMode = triggerMode,
            captureChannel = captureChannel,
        )
        return draft.copy(
            boundCredentialFingerprint = if (bind) draft.credentialFingerprint else "bad-fingerprint",
        )
    }

    private fun frame540(): SanitizedVisionFrame = SanitizedVisionFrame(
        jpegBase64 = "QUJDRA==",
        bitmapWidth = 540,
        bitmapHeight = 960,
        captureBounds = IntBounds(0, 0, 1080, 2400),
        screenWidth = 1080,
        screenHeight = 2400,
        maskedRegionCount = 1,
        dHash = 0x12345678L,
        jpegBytesSize = 4,
    )

    private fun densePlan(
        pkg: String = "com.demo.app",
        title: String = "首页",
        nodes: List<UiNodeItem> = denseNodes(),
        isSecureWindow: Boolean = false,
    ): AndroidSecureMask.MaskPlan = AndroidSecureMask.sanitizeScreen(
        UiScreenSnapshot(
            packageName = pkg,
            screenRevision = ScreenRevision(1L),
            nodes = nodes,
            windowTitle = title,
            isSecureWindow = isSecureWindow,
            screenWidth = 1080,
            screenHeight = 2400,
        ),
    )

    private companion object {
        fun denseNodes() = listOf(
            UiNodeItem(id = 1, text = "首页", clickable = true, viewId = "tab_home", bounds = IntBounds(0, 2000, 270, 2200)),
            UiNodeItem(id = 2, text = "推荐", clickable = true, viewId = "tab_rec", bounds = IntBounds(270, 2000, 540, 2200)),
            UiNodeItem(id = 3, text = "消息", clickable = true, viewId = "tab_msg", bounds = IntBounds(540, 2000, 810, 2200)),
            UiNodeItem(id = 4, text = "我的", clickable = true, viewId = "tab_me", bounds = IntBounds(810, 2000, 1080, 2200)),
        )
    }

    @Before
    fun setUp() {
        CuaConfirmationRegistry.clear()
        VisionStreamRuntimeRegistry.resetForTests()
    }

    @After
    fun tearDown() {
        CuaConfirmationRegistry.clear()
        VisionStreamRuntimeRegistry.resetForTests()
    }

    // ------------------------------------------------------------------
    // 交付 1：配置钳制 / 350ms 节流 / 360ms 限频退避 / ALWAYS_VISION 安全硬闸门
    // ------------------------------------------------------------------

    @Test
    fun `vision config defaults and stream interval pure clamp 100 to 1000`() {
        val defaultCfg = CuaVisionConfig()
        assertEquals(CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW, defaultCfg.captureChannel)
        assertEquals(CuaVisionTriggerMode.ON_DEMAND, defaultCfg.triggerMode)
        assertEquals(200L, defaultCfg.streamIntervalMs)
        assertEquals(200L, defaultCfg.normalizedStreamIntervalMs)

        assertEquals(100L, CuaVisionStreamTuning.clampIntervalMs(-10_000L))
        assertEquals(100L, CuaVisionStreamTuning.clampIntervalMs(0L))
        assertEquals(100L, CuaVisionStreamTuning.clampIntervalMs(99L))
        assertEquals(100L, CuaVisionStreamTuning.clampIntervalMs(100L))
        assertEquals(200L, CuaVisionStreamTuning.clampIntervalMs(200L))
        assertEquals(1_000L, CuaVisionStreamTuning.clampIntervalMs(1_000L))
        assertEquals(1_000L, CuaVisionStreamTuning.clampIntervalMs(50_000L))
        assertEquals(1_000L, CuaVisionStreamTuning.clampIntervalMs(Long.MAX_VALUE))
        assertEquals(100L, CuaVisionStreamTuning.clampIntervalMs(Long.MIN_VALUE))
        assertEquals(100L, CuaVisionConfig(streamIntervalMs = 1L).normalizedStreamIntervalMs)
        assertEquals(1_000L, CuaVisionConfig(streamIntervalMs = 99_999L).normalizedStreamIntervalMs)
    }

    @Test
    fun `frame throttle 350ms allows at 350 blocks at 349 and backoff retries once after 360ms`() {
        assertEquals(350L, CuaVisionFrameThrottle.MIN_INTERVAL_MS)
        var now = 10_000L
        val throttle = CuaVisionFrameThrottle(clock = { now })
        assertTrue(throttle.tryAcquire())
        now += 349L
        assertFalse(throttle.tryAcquire())
        assertEquals(1L, throttle.remainingCooldownMs())
        now += 1L
        assertTrue(throttle.tryAcquire())

        // 系统限频码 3 → interval_too_short：首次退避 360ms 允许重试一次，第二次仍限频则不再重试（不崩溃）。
        assertEquals(
            VisionCaptureResult.Unavailable("interval_too_short"),
            mapScreenshotFailureCode(SCREENSHOT_ERROR_INTERVAL_TIME_SHORT_CODE),
        )
        assertEquals(360L, CuaIntervalShortBackoffPolicy.nextBackoffDelayMs("interval_too_short", retryAttempt = 0))
        assertNull(CuaIntervalShortBackoffPolicy.nextBackoffDelayMs("interval_too_short", retryAttempt = 1))
        assertNull(CuaIntervalShortBackoffPolicy.nextBackoffDelayMs("interval_too_short", retryAttempt = 2))
        assertNull(CuaIntervalShortBackoffPolicy.nextBackoffDelayMs("interval_too_short", retryAttempt = -1))
        assertNull(CuaIntervalShortBackoffPolicy.nextBackoffDelayMs("os_flag_secure_window", retryAttempt = 0))
        assertNull(CuaIntervalShortBackoffPolicy.nextBackoffDelayMs("black_frame_detected", retryAttempt = 0))
    }

    @Test
    fun `ALWAYS_VISION returns ALWAYS_DIRECT on dense normal page while ON_DEMAND returns null`() {
        val plan = densePlan()
        assertFalse(CuaVisionFallbackPolicy.isSparseTree(plan))
        val goal = "继续浏览当前页面"

        assertNull(CuaVisionFallbackPolicy.shouldRequestVision(plan, usableVisionConfig(), goal))
        val alwaysConfig = usableVisionConfig(triggerMode = CuaVisionTriggerMode.ALWAYS_VISION)
        val reason = CuaVisionFallbackPolicy.shouldRequestVision(plan, alwaysConfig, goal)
        assertEquals(CuaVisionFallbackPolicy.TriggerReason.ALWAYS_DIRECT, reason)
        assertEquals("always_direct", reason?.wire)
    }

    @Test
    fun `ALWAYS_VISION never bypasses any safety hard gate including password payment secure and permission packages`() {
        val always = usableVisionConfig(triggerMode = CuaVisionTriggerMode.ALWAYS_VISION)
        val normal = densePlan()

        // 1) config.usable == false（开关关 / Key 未绑定当前 Base URL）
        assertNull(CuaVisionFallbackPolicy.shouldRequestVision(normal, always.copy(enabled = false), "点"))
        assertNull(CuaVisionFallbackPolicy.shouldRequestVision(normal, always.copy(boundCredentialFingerprint = "stale"), "点"))
        assertFalse(always.copy(enabled = false).usable)
        assertFalse(always.copy(boundCredentialFingerprint = "stale").usable)

        // 2) truncated == true
        assertNull(CuaVisionFallbackPolicy.shouldRequestVision(normal, always, "点", truncated = true))

        // 3) 密码框 / 支付密码页 / 收银台（真实 AndroidSecureMask.sanitizeScreen 识别）
        val passwordPlan = densePlan(
            title = "安全键盘",
            nodes = listOf(
                UiNodeItem(id = 1, text = "输入密码", isPassword = true, editable = true, bounds = IntBounds(100, 400, 980, 520)),
            ),
        )
        assertTrue("测试前置：密码页必须被识别为需接管", passwordPlan.requiresHumanTakeover)
        assertNull(CuaVisionFallbackPolicy.shouldRequestVision(passwordPlan, always, "点密码"))

        val cashierPlan = densePlan(title = "收银台", nodes = listOf(
            UiNodeItem(id = 1, text = "确认付款 ¥128.00", clickable = true, bounds = IntBounds(100, 1800, 980, 1950)),
        ))
        assertTrue("测试前置：收银台页必须被识别为需接管", cashierPlan.requiresHumanTakeover)
        assertNull(CuaVisionFallbackPolicy.shouldRequestVision(cashierPlan, always, "继续"))

        // 4) requiresHumanTakeover / captureAllowed=false / blackoutRequired=true / isSecureWindow=true
        assertNull(CuaVisionFallbackPolicy.shouldRequestVision(normal.copy(requiresHumanTakeover = true), always, "点"))
        assertNull(CuaVisionFallbackPolicy.shouldRequestVision(normal.copy(captureAllowed = false), always, "点"))
        assertNull(CuaVisionFallbackPolicy.shouldRequestVision(normal.copy(blackoutRequired = true), always, "点"))
        assertNull(CuaVisionFallbackPolicy.shouldRequestVision(densePlan(isSecureWindow = true), always, "点"))

        // 5) 系统权限包（AOSP / GMS / 小米 HyperOS / 安装器 / SystemUI）
        listOf(
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.lbe.security.miui",
            "com.miui.packageinstaller",
            "com.android.packageinstaller",
            "com.miui.securitycenter",
            "com.android.systemui",
        ).forEach { pkg ->
            val permPlan = densePlan(pkg = pkg)
            assertNull("权限包 $pkg 在 ALWAYS_VISION 下也必须 0 触发 0 截屏", CuaVisionFallbackPolicy.shouldRequestVision(permPlan, always, "允许权限"))
        }
    }

    @Test
    fun `inner 10x10 92 percent black frame triggers R2 SecureWindowBlocked via egress gate`() {
        // 构造外圈 20 个网格采样点亮、内区 10×10 全黑：全屏 100/144≈69% < 99%，但内区 100% ≥ 92%。
        val coords = (0 until 12).map { row -> (((2L * row + 1L) * 1_200L) / 24L).toInt() }
        val innerCoords = coords.subList(1, 11).toSet()
        val frameAllBlack = isAllBlackFrame(1_200, 1_200) { x, y ->
            val bright = x !in innerCoords || y !in innerCoords
            if (bright) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        }
        assertTrue("内区 10×10 ≥92% 黑必须判为受保护黑帧", frameAllBlack)

        val plan = densePlan()
        val transform = AndroidSecureMask.ScreenToBitmapTransform(
            sourceWidth = 1_080,
            sourceHeight = 2_400,
            bitmapWidth = 540,
            bitmapHeight = 960,
        )
        assertEquals(
            VisionCaptureResult.SecureWindowBlocked("black_frame_detected"),
            CuaVisionFrameSanitizer.evaluateEgress(
                plan = plan,
                transform = transform,
                frameAllBlack = true,
                flagSecureConfirmed = true,
            ),
        )
    }

    // ------------------------------------------------------------------
    // 静态帧去重与 dHash 驱动稳定等待
    // ------------------------------------------------------------------

    @Test
    fun `shouldSkipStaticFrame never skips first frame new action or hold timeout`() {
        val h = 0xFFFFL
        assertFalse("首帧（prevHash=null）严禁跳过", shouldSkipStaticFrame(null, h, false, 0L, 5_000L))
        assertFalse("新动作后必采", shouldSkipStaticFrame(h, h, true, 0L, 5_000L))
        assertFalse("超过 maxHoldMs 必须强制发送防永久静默", shouldSkipStaticFrame(h, h, false, 5_000L, 5_000L))
        assertFalse("负时间偏移异常 fail-open 发送", shouldSkipStaticFrame(h, h, false, -1L, 5_000L))
        assertFalse("maxHoldMs<=0 禁用静默", shouldSkipStaticFrame(h, h, false, 100L, 0L))

        // 汉明距离 <= 2 判静态跳过；> 2 判画面已变化。
        assertTrue(shouldSkipStaticFrame(h, h, false, 500L, 5_000L))
        assertTrue(shouldSkipStaticFrame(h, h xor 0b11L, false, 500L, 5_000L))
        assertFalse(shouldSkipStaticFrame(h, h xor 0b111L, false, 500L, 5_000L))
        // R3 P3-19：删除原同源自证恒真断言（顶层包装只是 1:1 转发同一函数、自己和自己比恒相等），改为字面预期。
        assertTrue(VisionFrameHash.shouldSkipStaticFrame(h, h xor 0b11L, false, 500L, 5_000L))
        assertFalse(VisionFrameHash.shouldSkipStaticFrame(h, h xor 0b111L, false, 500L, 5_000L))
    }

    @Test
    fun `computeFastDHash samples only 256 pixels and preserves hamming semantics`() {
        var readCount = 0L
        // 纯横向递增灰度梯度：所有相邻对满足 left < right → 0 比特。
        val hashA = CuaStreamPolicy.computeFastDHash(1_080, 2_400) { x, _ ->
            readCount += 1L
            val gray = x % 256
            (255 shl 24) or (gray shl 16) or (gray shl 8) or gray
        }
        assertEquals("快速 dHash 1080x2400 恒为 256 次像素采样", 256L, readCount)
        val hashA2 = CuaStreamPolicy.computeFastDHash(1_080, 2_400) { x, _ ->
            val gray = x % 256
            (255 shl 24) or (gray shl 16) or (gray shl 8) or gray
        }
        assertEquals(0, VisionFrameHash.hammingDistance(hashA, hashA2))

        // 纯横向递减灰度梯度：所有相邻对满足 left > right → 64 比特全 1，汉明距离恒为 64。
        var readCountB = 0L
        val hashB = CuaStreamPolicy.computeFastDHash(1_080, 2_400) { x, _ ->
            readCountB += 1L
            val gray = 255 - (x % 256)
            (255 shl 24) or (gray shl 16) or (gray shl 8) or gray
        }
        assertEquals(256L, readCountB)
        assertEquals(64, VisionFrameHash.hammingDistance(hashA, hashB))

        // 分辨率缩小到 540×960 仍然只读 256 点且哈希值有效（同输入确定性一致、反相输入汉明距离>0）。
        var readCountSmall = 0
        val smallHash1 = CuaStreamPolicy.computeFastDHash(540, 960) { x, y ->
            readCountSmall += 1
            val gray = (x * 3 + y * 5) and 0xFF
            (0xFF shl 24) or (gray shl 16) or (gray shl 8) or gray
        }
        assertEquals(256, readCountSmall)
        val smallHash2 = CuaStreamPolicy.computeFastDHash(540, 960) { x, y ->
            val gray = 255 - ((x * 3 + y * 5) and 0xFF)
            (0xFF shl 24) or (gray shl 16) or (gray shl 8) or gray
        }
        assertEquals(smallHash1, CuaStreamPolicy.computeFastDHash(540, 960) { x, y ->
            val gray = (x * 3 + y * 5) and 0xFF
            (0xFF shl 24) or (gray shl 16) or (gray shl 8) or gray
        })
        assertTrue("有效灰度梯度反相后 dHash 不应完全相同", VisionFrameHash.hammingDistance(smallHash1, smallHash2) > 0)
    }

    @Test
    fun `dHash driven stability wakes early after change plus 150ms quiet and caps static at 1200ms`() = runBlocking {
        // 场景 A：画面在 t=200ms 变化后保持稳定 → 应在 ~300..400ms 提前放行（远小于 1200ms 死等）。
        var nowA = 0L
        val releasedA = awaitStreamStabilityDrivenByDHash(
            baselineHash = 100L,
            latestMetaProvider = {
                val h = if (nowA >= 200L) 999L else 100L
                StreamFrameMeta(capturedAtElapsedMs = nowA, dHash = h, frameSeq = nowA)
            },
            isStillActive = { true },
            clockMs = { nowA },
            sleeper = { ms -> nowA += ms },
        )
        assertTrue(releasedA)
        assertTrue("变化+150ms 静默即应提前唤醒，实际等待 $nowA ms", nowA in 250L..500L)

        // 场景 B：画面始终不变 → 死等到上限，且即使调用方传 5000ms 也硬封顶 ≤1200ms。
        var nowB = 0L
        val releasedB = awaitStreamStabilityDrivenByDHash(
            baselineHash = 100L,
            latestMetaProvider = { StreamFrameMeta(nowB, 100L, nowB) },
            isStillActive = { true },
            clockMs = { nowB },
            sleeper = { ms -> nowB += ms },
            maxWaitMs = 5_000L,
        )
        assertTrue(releasedB)
        assertEquals(1_200L, nowB)

        // 场景 C：画面每 100ms 持续抖动 → 不提前放行，1200ms 兜底放行。
        var nowC = 0L
        var seqC = 0L
        awaitStreamStabilityDrivenByDHash(
            baselineHash = 0L,
            latestMetaProvider = { StreamFrameMeta(nowC, seqC++, nowC) },
            isStillActive = { true },
            clockMs = { nowC },
            sleeper = { ms -> nowC += ms },
        )
        assertEquals(1_200L, nowC)

        // 场景 D：等待中途流会话停止 → 立即返回 false 让调用方回落无障碍窗口稳定等待。
        var nowD = 0L
        val handledD = awaitStreamStabilityDrivenByDHash(
            baselineHash = 100L,
            latestMetaProvider = { null },
            isStillActive = { nowD < 200L },
            clockMs = { nowD },
            sleeper = { ms -> nowD += ms },
        )
        assertFalse(handledD)
        assertEquals(200L, nowD)
    }

    // ------------------------------------------------------------------
    // 交付 4：Markdown 围栏剥离纯函数与端到端放行/拒收矩阵
    // ------------------------------------------------------------------

    @Test
    fun `stripMarkdownCodeFence pure function strips only clean single fences and returns raw otherwise`() {
        assertEquals("«tap@500,600»", stripMarkdownCodeFence("«tap@500,600»"))
        assertEquals("«tap@500,600»", stripMarkdownCodeFence("```\n«tap@500,600»\n```"))
        assertEquals("«back»", stripMarkdownCodeFence("  ```ril\n«back»\n```  "))
        assertEquals("«back»", stripMarkdownCodeFence("```text\n«back»\n```"))
        assertEquals("«back»", stripMarkdownCodeFence("```plain\n«back»\n```"))
        assertEquals("«back»", stripMarkdownCodeFence("```\r\n«back»\r\n```"))
        assertEquals(
            "«tap@500,600»\n«scroll!down,0.6»",
            stripMarkdownCodeFence("```ril\n«tap@500,600»\n«scroll!down,0.6»\n```"),
        )

        val rejectedRaws = listOf(
            "好的，我帮你点：\n```\n«tap@1,1»\n```",
            "```\n«tap@1,1»\n```\n已点击完成",
            "前言\n```ril\n«tap@1,1»\n```\n后记",
            "```\n```\n«tap@1,1»\n```\n```",
            "```\n«tap@1,1»\n```\n```\n«back»\n```",
            "```\n```",
            "```\n   \n```",
            "```\n示例指令：«tap@1,1»\n```",
            "```\n«tap@1,1»\n«back»\n«back»\n«back»\n```",
            "```«tap@1,1»```",
            "```ril 1\n«back»\n```",
            "```RIL1\n«back»\n```",
        )
        rejectedRaws.forEach { raw ->
            assertEquals("非纯净围栏必须原样返回不得乱捞：$raw", raw, stripMarkdownCodeFence(raw))
        }
        // isValidVisionRilOutput 本身保持严格：直接传入带围栏文本仍判 false。
        assertFalse(isValidVisionRilOutput(listOf("```\n«tap@500,600»\n```\n")))
    }

    @Test
    fun `VisionCuaRilClient and Hybrid accept clean fences and fall back on dirty double empty and over three`() = runBlocking {
        val cleanAccepted = listOf(
            "«tap@500,600»",
            "```\n«tap@500,600»\n```",
            "```ril\n«tap@500,600»\n«back»\n```",
            "```text\n«tap_text!\"确定\"»\n```",
        )
        cleanAccepted.forEach { content ->
            val cfg = usableVisionConfig()
            val visionHttp = FakeDeepSeekClient { content }
            val textFake = FakeTextRilClient()
            val hybrid = HybridCuaRilClient(
                visionClient = VisionCuaRilClient(visionHttp) { cfg },
                textClient = textFake,
                visionConfigProvider = { cfg },
            )
            val out = hybrid.generateTurnChunks("点", "树", emptyList(), frame540()).getOrThrow()
            assertTrue("纯净 RIL/纯净围栏应走视觉成功：$content", out.usedVision)
            assertEquals("纯净输出不应降级调用文本脑", 0, textFake.calls.get())
            assertTrue(isValidVisionRilOutput(out.chunks))
        }

        val dirtyRejected = listOf(
            "好的我帮你点：\n```\n«tap@1,1»\n```",
            "```\n«tap@1,1»\n```\n好了",
            "```\n```\n«tap@1,1»\n```\n```",
            "```\n```",
            "```\n«back»\n«back»\n«back»\n«back»\n```",
            "```\n自然语言解释\n«tap@1,1»\n```",
        )
        dirtyRejected.forEach { content ->
            val cfg = usableVisionConfig()
            val visionHttp = FakeDeepSeekClient { content }
            val textFake = FakeTextRilClient()
            val logs = ArrayList<String>()
            val hybrid = HybridCuaRilClient(
                visionClient = VisionCuaRilClient(visionHttp) { cfg },
                textClient = textFake,
                visionConfigProvider = { cfg },
                onFallback = { logs.add(it) },
            )
            val out = hybrid.generateTurnChunks("秘密目标文字", "树", emptyList(), frame540()).getOrThrow()
            assertFalse("脏/双/空/超限围栏必须 100% 拒收降级：$content", out.usedVision)
            assertEquals(1, textFake.calls.get())
            assertEquals(1, logs.size)
            assertTrue(logs.single().contains("已降级为纯文本规划"))
            assertFalse("降级日志严禁携带模型原始输出或用户目标", logs.single().contains("tap@1,1"))
            assertFalse(logs.single().contains("秘密目标文字"))
        }
    }

    // ------------------------------------------------------------------
    // 交付 3：Composite 双通道降级 / SecureWindowBlocked 绝不降级
    // ------------------------------------------------------------------

    @Test
    fun `CompositeVisionFrameProvider never egresses stream whole screen and always uses verified window frame`() = runBlocking {
        val plan = densePlan()
        val traces = ArrayList<String>()
        val windowFake = QueueVisionProvider(listOf(VisionCaptureResult.Ready(frame540())))
        var streamActive = true
        // P3-21 后 Composite 构造器不再接收流像素 Provider（结构上彻底无整屏流图外发引信）。
        val composite = CompositeVisionFrameProvider(
            accessibilityProvider = windowFake,
            channelSelector = { CuaVisionCaptureChannel.MEDIA_PROJECTION_STREAM },
            streamActiveChecker = { streamActive },
            onTrace = { traces.add(it) },
        )

        val cfg = usableVisionConfig(captureChannel = CuaVisionCaptureChannel.MEDIA_PROJECTION_STREAM)
        assertTrue(composite.isStreamActiveNow(cfg))
        assertTrue(traces.isEmpty())

        // 高速流活跃：模型帧依然 100% 来自可验证目标窗口核验 Provider（无未接线流源的恒真计数断言，QA T-P3-3）。
        val r1 = composite.captureSanitizedFrame(plan, "com.demo.app")
        assertTrue(r1 is VisionCaptureResult.Ready)
        assertEquals(CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW, (r1 as VisionCaptureResult.Ready).sourceChannel)
        assertEquals(1, windowFake.calls.get())
        assertTrue("高速流用于本机变化检测的诚实轨迹应记录一次", traces.isNotEmpty())

        streamActive = false
        assertFalse(composite.isStreamActiveNow(cfg))
        assertFalse(composite.isStreamActiveNow(cfg.copy(captureChannel = CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW)))
    }

    @Test
    fun `CompositeVisionFrameProvider blocks both image providers on user denial or sharing stop until explicit opt-in`() = runBlocking {
        val plan = densePlan()
        val windowFake = QueueVisionProvider(listOf(VisionCaptureResult.Ready(frame540())))
        val composite = CompositeVisionFrameProvider(
            accessibilityProvider = windowFake,
            channelSelector = { CuaVisionCaptureChannel.MEDIA_PROJECTION_STREAM },
            streamActiveChecker = { true },
        )

        // 模拟用户拒绝录屏授权 / 停止共享：窗口图像源也绝不被调用（不偷偷改走无障碍窗口截屏外发；流像素源已结构上移除）。
        VisionStreamRuntimeRegistry.blockImageEgressForUserRevocation("测试模拟拒绝录屏/停止共享")
        repeat(3) {
            val r = composite.captureSanitizedFrame(plan, "com.demo.app")
            assertEquals(VisionCaptureResult.Unavailable("image_egress_blocked_by_user"), r)
        }
        assertEquals("用户停止共享后严禁改用无障碍截屏继续外发", 0, windowFake.calls.get())

        // 只有用户显式重新授权/显式选择窗口通道后才解除阻断。
        VisionStreamRuntimeRegistry.unblockImageEgressByExplicitUserOptIn()
        val r2 = composite.captureSanitizedFrame(plan, "com.demo.app")
        assertTrue(r2 is VisionCaptureResult.Ready)
        assertEquals(1, windowFake.calls.get())

        // 窗口通道自身命中 SecureWindowBlocked 时同样原样上交 R2，不吞不降级。
        val windowBlocked = QueueVisionProvider(listOf(VisionCaptureResult.SecureWindowBlocked("secure_window")))
        val compositeBlocked = CompositeVisionFrameProvider(
            accessibilityProvider = windowBlocked,
            channelSelector = { CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW },
        )
        assertEquals(
            VisionCaptureResult.SecureWindowBlocked("secure_window"),
            compositeBlocked.captureSanitizedFrame(plan, "com.demo.app"),
        )
    }

    @Test
    fun `awaitLocalStreamVisualSettled enforces post-action quiet window from startMs and falls back on null or timeout`() = runBlocking {
        // P2-5：动作前画面已静默 500ms，动作刚开始（startMs=1000）时绝不允许 0ms 直通——必须从动作起重新计满 quietWindowMs。
        var now1 = 1_000L
        val r1 = awaitLocalStreamVisualSettled(
            latestMetaProvider = { StreamFrameMeta(now1, 42L, 1L, lastVisualChangeAtElapsedMs = 500L) },
            isStillActive = { true },
            clockMs = { now1 },
            sleeper = { ms -> now1 += ms },
            quietWindowMs = 350L,
        )
        assertTrue(r1)
        assertTrue("动作后未满静默窗不得放行（耗时=${now1 - 1_000L}ms）", now1 - 1_000L >= 350L)
        assertTrue(now1 > 1_000L)

        // 透传 150ms 静默窗：同样必须等满动作后 150ms，而不是 0ms。
        var nowDefault = 5_000L
        assertTrue(
            awaitLocalStreamVisualSettled(
                latestMetaProvider = { StreamFrameMeta(nowDefault, 42L, 1L, lastVisualChangeAtElapsedMs = 4_000L) },
                isStillActive = { true },
                clockMs = { nowDefault },
                sleeper = { ms -> nowDefault += ms },
            ),
        )
        assertTrue(nowDefault - 5_000L >= 150L)

        // 动作下发后 t=1050 画面发生新变化 → 从 1050 重算静默窗，不能拿动作前的 950 或 startMs 蒙混过关。
        var now2 = 1_000L
        val r2 = awaitLocalStreamVisualSettled(
            latestMetaProvider = { StreamFrameMeta(now2, 42L, 1L, lastVisualChangeAtElapsedMs = 1_050L) },
            isStillActive = { true },
            clockMs = { now2 },
            sleeper = { ms -> now2 += ms },
            quietWindowMs = 150L,
        )
        assertTrue(r2)
        assertTrue("变化后静默满 150ms 才放行（末时刻=$now2）", now2 >= 1_200L)

        // 持续抖动每 100ms 刷新变化时间 → 触及 1200ms 上限时返回 false（未确认静默，回落无障碍窗口稳定等待），绝不虚报 true。
        var now3 = 0L
        val r3 = awaitLocalStreamVisualSettled(
            latestMetaProvider = { StreamFrameMeta(now3, 42L, 1L, lastVisualChangeAtElapsedMs = now3) },
            isStillActive = { true },
            clockMs = { now3 },
            sleeper = { ms -> now3 += ms },
            maxWaitMs = 5_000L,
        )
        assertFalse(r3)
        assertEquals(1_200L, now3)

        // meta==null（流已开但无帧基线）→ P3-14 立即快速返回 false（0ms），由桥回落无障碍稳定等待，不空等 1200ms。
        var now4 = 0L
        val r4 = awaitLocalStreamVisualSettled(
            latestMetaProvider = { null },
            isStillActive = { true },
            clockMs = { now4 },
            sleeper = { ms -> now4 += ms },
        )
        assertFalse(r4)
        assertEquals(0L, now4)
    }

    @Test
    fun `stream geometry resolver handles full screen single app and rejects over 16px mismatch`() {
        val screenW = 1_080
        val screenH = 2_400
        val fullWin = IntBounds(0, 0, 1_080, 2_400)

        // 1) 整屏共享（原始捕获帧 1080x2400 与全屏 bounds 尺寸一致）。
        val fullRes = CuaStreamPolicy.resolveStreamCaptureBounds(1_080, 2_400, screenW, screenH, fullWin)
        assertEquals(IntBounds(0, 0, 1_080, 2_400), fullRes.captureBounds)
        assertEquals(CuaStreamPolicy.ShareMode.FULL_SCREEN, fullRes.shareMode)

        // 2) 单应用共享：分屏下半屏（原始捕获帧 1080x1200 与窗口屏幕 bounds 尺寸一致）→ 返回窗口屏幕坐标 bounds。
        val halfWin = IntBounds(0, 1_200, 1_080, 2_400)
        val appRes = CuaStreamPolicy.resolveStreamCaptureBounds(1_080, 1_200, screenW, screenH, halfWin)
        assertEquals(halfWin, appRes.captureBounds)
        assertEquals(CuaStreamPolicy.ShareMode.SINGLE_APP_WINDOW, appRes.shareMode)

        // 原始捕获帧宽度 1040 与窗口 1080 相差 40px（>16px 线性上限）且非全屏 → fail-closed 拒绝。
        val badRes = CuaStreamPolicy.resolveStreamCaptureBounds(1_040, 1_200, screenW, screenH, halfWin)
        assertNull(badRes.captureBounds)

        // 窗口 bounds 越界（负坐标）时不采纳该窗口 bounds，回退按整屏 bounds 映射（与生产 L425-427 fallback 一致），不构造越界 transform。
        val outOfScreen = CuaStreamPolicy.resolveStreamCaptureBounds(1_080, 2_400, screenW, screenH, IntBounds(-50, 0, 1_030, 2_400))
        assertEquals(IntBounds(0, 0, screenW, screenH), outOfScreen.captureBounds)

        // 时间戳同步校验：事件晚于帧采集时间或处理期间事件变化 → false。
        assertTrue(CuaStreamPolicy.isStreamFrameTreeSynchronized(1_000L, 990L, 990L, 990L))
        assertFalse("树状态比帧像素更新时严禁发帧", CuaStreamPolicy.isStreamFrameTreeSynchronized(1_000L, 1_001L, 1_001L, 1_001L))
        assertFalse("提取期间窗口事件变化时严禁发帧", CuaStreamPolicy.isStreamFrameTreeSynchronized(1_000L, 990L, 990L, 995L))
    }

    // ------------------------------------------------------------------
    // 编排器集成：通道摘要、SecureWindowBlocked R2、急停/切干跑流钩子
    // ------------------------------------------------------------------

    private class SimpleScreenProvider : CuaScreenProvider {
        override suspend fun captureLatest(): UiScreenSnapshot = snapshot()
        override suspend fun captureResult(): CompressedScreenResult = CompressedScreenResult(
            snapshot = snapshot(),
            truncated = false,
            droppedNodeCount = 0,
            maxDepthReached = false,
        )
        private fun snapshot() = UiScreenSnapshot(
            packageName = "com.demo.app",
            screenRevision = ScreenRevision(2L),
            nodes = denseNodes(),
            windowTitle = "首页",
            screenWidth = 1_080,
            screenHeight = 2_400,
        )
    }

    private class SimpleDriver : CuaActionDriver {
        val gestures = AtomicInteger(0)
        override suspend fun click(node: UiNodeItem): CuaDriverResult {
            gestures.incrementAndGet()
            return CuaDriverResult.Ok
        }
        override suspend fun tapPoint(x: Int, y: Int): CuaDriverResult {
            gestures.incrementAndGet()
            return CuaDriverResult.Ok
        }
        override suspend fun scroll(direction: ScrollDirection, amount: Float): CuaDriverResult {
            gestures.incrementAndGet()
            return CuaDriverResult.Ok
        }
        override suspend fun back(): CuaDriverResult {
            gestures.incrementAndGet()
            return CuaDriverResult.Ok
        }
        override suspend fun typeText(node: UiNodeItem, text: String): CuaDriverResult {
            gestures.incrementAndGet()
            return CuaDriverResult.Ok
        }
    }

    private class SimpleGuide : CuaGuideRenderer {
        val cleared = AtomicInteger(0)
        override fun showHighlight(bounds: IntBounds, label: String) = Unit
        override fun clearImmediately() {
            cleared.incrementAndGet()
        }
    }

    private class SimpleLedger : CuaLedgerSink {
        override suspend fun reserve(
            taskId: String,
            stepId: String,
            confirmationId: String,
            actionType: String,
            actionId: String,
            actionTarget: String,
            actionContent: String,
            actionFingerprint: String,
        ): CuaLedgerReservation = CuaLedgerReservation(true, "L-1")
        override suspend fun markSucceeded(ledgerId: String, summary: String) = Unit
        override suspend fun markFailed(ledgerId: String, summary: String) = Unit
        override suspend fun markUnknown(ledgerId: String, summary: String) = Unit
    }

    private class SimpleResolver : PackageResolver {
        override fun isInstalled(packageName: String): Boolean = true
        override fun installedLaunchableApps(): List<AppTarget> = listOf(AppTarget("演示", "com.demo.app"))
        override fun refreshInstalledLaunchableApps(): List<AppTarget> = installedLaunchableApps()
    }

    private class SimpleLaunchDriver : AppLaunchDriver {
        override fun hasLaunchIntent(packageName: String): Boolean = true
        override fun start(packageName: String) = Unit
    }

    private class SimpleProbe : ForegroundProbe {
        override suspend fun currentPackage(): String? = "com.demo.app"
    }

    private class RecordingHost : CuaTaskHost {
        val completed = CopyOnWriteArrayList<String>()
        val failed = CopyOnWriteArrayList<String>()
        override suspend fun markRunning(taskId: String, headline: String, detail: String) = Unit
        override suspend fun appendAssistant(taskId: String, content: String) = Unit
        override suspend fun logSystem(message: String) = Unit
        override suspend fun requestConfirmation(
            taskId: String,
            stepId: String?,
            actionId: String,
            title: String,
            actionSummary: String,
            detail: String,
            actionType: ConfirmationActionType,
            actionTarget: String,
            actionContent: String,
            actionFingerprint: String,
        ): ConfirmationRequest? = null
        override suspend fun completeTask(taskId: String, summary: String) {
            completed.add(summary)
        }
        override suspend fun failTask(taskId: String, reason: String) {
            failed.add(reason)
        }
        override suspend fun cancelTask(taskId: String, reason: String, source: String) = Unit
    }

    private class FixedTurnModelClient(
        private val output: CuaRilTurnOutput,
    ) : CuaRilModelClient {
        val calls = AtomicInteger(0)
        val seenVisionFrames = CopyOnWriteArrayList<SanitizedVisionFrame?>()
        override suspend fun generateTurnChunks(
            goal: String,
            maskedTreePrompt: String,
            historyTrace: List<String>,
        ): Result<List<String>> = Result.success(output.chunks)

        override suspend fun generateTurnChunks(
            goal: String,
            maskedTreePrompt: String,
            historyTrace: List<String>,
            visionFrame: SanitizedVisionFrame?,
        ): Result<CuaRilTurnOutput> {
            calls.incrementAndGet()
            seenVisionFrames.add(visionFrame)
            return Result.success(output)
        }
    }

    private fun newOrchestrator(
        scope: CoroutineScope,
        config: CuaVisionConfig,
        visionProvider: CuaVisionFrameProvider,
        modelClient: CuaRilModelClient,
        host: RecordingHost,
        driver: SimpleDriver = SimpleDriver(),
        guide: SimpleGuide = SimpleGuide(),
    ): CuaTurnOrchestrator {
        val resolver = SimpleResolver()
        val launcher = AppLaunchExecutor(
            resolver = resolver,
            driver = SimpleLaunchDriver(),
            probe = SimpleProbe(),
            timeoutMs = 0L,
            pollIntervalMs = 1L,
            sleeper = {},
        )
        val pipeline = CuaPipelineExecutor(
            screenProvider = SimpleScreenProvider(),
            driver = driver,
            guide = guide,
            ledger = SimpleLedger(),
            appLauncher = launcher,
        )
        return CuaTurnOrchestrator(
            screenProvider = SimpleScreenProvider(),
            guide = guide,
            pipeline = pipeline,
            appLauncher = launcher,
            packageResolver = resolver,
            modelClient = modelClient,
            taskHost = host,
            scope = scope,
            maxTurns = 2,
            accessibilityConnectedProvider = { true },
            visionConfigProvider = { config },
            visionFrameProvider = visionProvider,
        ).also { it.setMode(ExecutionMode.LIVE) }
    }

    @Test
    fun `summary formatter unreachable stream branch window frame and degraded pure tree labels`() = runBlocking {
        val scopes = ArrayList<CoroutineScope>()
        try {
            val cfg = usableVisionConfig(triggerMode = CuaVisionTriggerMode.ALWAYS_VISION)

            // 1) 纯格式化分支测试（未接入生产模型链）：Composite 恒把 Ready.sourceChannel 强制改回 ACCESSIBILITY_WINDOW，
            //    生产模型外发链不会出现 sourceChannel=MEDIA_PROJECTION_STREAM；此处仅验证 formatVisionFrameSummarySuffix 对入参的格式化逻辑。
            val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            scopes.add(scope1)
            val streamReady = VisionCaptureResult.Ready(
                frame = frame540(),
                sourceChannel = CuaVisionCaptureChannel.MEDIA_PROJECTION_STREAM,
            )
            val orch1 = newOrchestrator(
                scope = scope1,
                config = cfg,
                visionProvider = StreamAwareFakeProvider(streamReady),
                modelClient = FixedTurnModelClient(CuaRilTurnOutput(listOf("«read!\"高速完成\"»\n"), usedVision = true)),
                host = RecordingHost(),
            )
            orch1.startTurnLoop("T-SUM-STREAM", "观察").join()
            assertTrue(
                orch1.lastSnapshotSummary.value.contains("· 高速流 540x960（200ms · 遮罩 1 处）"),
            )

            // 2) 无障碍窗口帧 → 标窗口且保留既有子串兼容。
            val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            scopes.add(scope2)
            val windowReady = VisionCaptureResult.Ready(
                frame = frame540(),
                sourceChannel = CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW,
            )
            val orch2 = newOrchestrator(
                scope = scope2,
                config = cfg,
                visionProvider = StreamAwareFakeProvider(windowReady),
                modelClient = FixedTurnModelClient(CuaRilTurnOutput(listOf("«read!\"窗口完成\"»\n"), usedVision = true)),
                host = RecordingHost(),
            )
            orch2.startTurnLoop("T-SUM-WIN", "观察").join()
            assertTrue(orch2.lastSnapshotSummary.value.contains("窗口视觉帧 540x960（遮罩 1 处）"))
            assertTrue(orch2.lastSnapshotSummary.value.contains("视觉帧 540x960（遮罩 1 处）"))

            // 3) 截到了帧但模型降级文本 → 「· 纯树（视觉降级）」。
            val scope3 = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            scopes.add(scope3)
            val orch3 = newOrchestrator(
                scope = scope3,
                config = cfg,
                visionProvider = StreamAwareFakeProvider(streamReady),
                modelClient = FixedTurnModelClient(CuaRilTurnOutput(listOf("«read!\"文本完成\"»\n"), usedVision = false)),
                host = RecordingHost(),
            )
            orch3.startTurnLoop("T-SUM-DEG", "观察").join()
            assertTrue(orch3.lastSnapshotSummary.value.contains("纯树（视觉降级）"))
        } finally {
            scopes.forEach { it.cancel() }
        }
    }

    @Test
    fun `orchestrator R2 on SecureWindowBlocked and hard stop hooks to stream provider`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val cfg = usableVisionConfig(triggerMode = CuaVisionTriggerMode.ALWAYS_VISION)
            val host = RecordingHost()
            val driver = SimpleDriver()
            val guide = SimpleGuide()
            val provider = StreamAwareFakeProvider(VisionCaptureResult.SecureWindowBlocked("black_frame_detected"))
            val model = FixedTurnModelClient(CuaRilTurnOutput(listOf("«tap@1,1»\n"), usedVision = true))
            val orch = newOrchestrator(scope, cfg, provider, model, host, driver, guide)
            orch.setMode(ExecutionMode.LIVE)

            orch.startTurnLoop("T-R2-STREAM", "观察").join()
            assertEquals("命中 SecureWindowBlocked 必须 R2 failTask 交还", 1, host.failed.size)
            assertEquals(0, model.calls.get())
            assertEquals(0, driver.gestures.get())
            assertTrue(guide.cleared.get() >= 1)

            // 切干跑 → 清缓存帧；打断硬停 → 清缓存帧；用户急停 → 停服释放令牌。
            val clearsBefore = provider.clearCalls.get()
            orch.setMode(ExecutionMode.DRY_RUN)
            assertEquals(clearsBefore + 1, provider.clearCalls.get())

            orch.onHardStop(CuaLifecycleGuard.Trigger.ON_INTERRUPT)
            assertEquals(clearsBefore + 2, provider.clearCalls.get())
            assertEquals(0, provider.stopCalls.get())

            orch.onHardStop(CuaLifecycleGuard.Trigger.EMERGENCY_STOP)
            assertEquals(1, provider.stopCalls.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `orchestrator under user-revoked image block uses pure text tree zero screenshot and honest summary`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            VisionStreamRuntimeRegistry.blockImageEgressForUserRevocation("测试用户拒绝录屏/停止共享")
            val cfg = usableVisionConfig(
                triggerMode = CuaVisionTriggerMode.ALWAYS_VISION,
                captureChannel = CuaVisionCaptureChannel.MEDIA_PROJECTION_STREAM,
            )
            val windowFake = QueueVisionProvider(listOf(VisionCaptureResult.Ready(frame540())))
            val composite = CompositeVisionFrameProvider(
                accessibilityProvider = windowFake,
                channelSelector = { CuaVisionCaptureChannel.MEDIA_PROJECTION_STREAM },
                streamActiveChecker = { true },
            )
            val host = RecordingHost()
            val model = FixedTurnModelClient(CuaRilTurnOutput(listOf("«read!\"纯文本树结果\"»\n"), usedVision = false))
            val orch = newOrchestrator(scope, cfg, composite, model, host)

            orch.startTurnLoop("T-PRIVACY-PURE", "观察").join()
            assertEquals("拒绝/停共享后窗口截屏 API 调用必须为 0", 0, windowFake.calls.get())
            assertEquals(1, model.calls.get())
            assertEquals("模型收到的图像必须为 null（纯文本树）", listOf(null), model.seenVisionFrames.toList())
            assertTrue(host.failed.isEmpty())
            assertEquals(listOf("纯文本树结果"), host.completed)
            assertTrue(orch.lastSnapshotSummary.value.contains("纯树（已停共享）"))
        } finally {
            VisionStreamRuntimeRegistry.unblockImageEgressByExplicitUserOptIn()
            scope.cancel()
        }
    }
}
