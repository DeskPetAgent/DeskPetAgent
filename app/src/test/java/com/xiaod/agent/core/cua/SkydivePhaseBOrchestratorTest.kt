package com.xiaod.agent.core.cua

import com.xiaod.agent.core.llm.DeepSeekApiException
import com.xiaod.agent.core.llm.DeepSeekClient
import com.xiaod.agent.core.llm.DeepSeekConfig
import com.xiaod.agent.core.llm.DeepSeekRequest
import com.xiaod.agent.core.llm.DeepSeekResponse
import com.xiaod.agent.core.llm.DeepSeekUsage
import com.xiaod.agent.core.model.ActionSource
import com.xiaod.agent.core.model.ConfirmationActionType
import com.xiaod.agent.core.model.ConfirmationRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Skydive 阶段 B 编排端到端测试（接入生产 `HybridCuaRilClient` + `VisionCuaRilClient` + `DeepSeekCuaRilClient`，
 * 底层以 Fake `DeepSeekClient` 注入网络响应，不再用自分发模型桩绕开真实路由/降级逻辑）。
 */
class SkydivePhaseBOrchestratorTest {

    private class FakeHttpClient(
        private val responder: (DeepSeekRequest) -> String,
    ) : DeepSeekClient(serviceLabel = "测试替身") {
        private val callsRef = AtomicInteger(0)
        val calls: Int get() = callsRef.get()
        val requests = CopyOnWriteArrayList<DeepSeekRequest>()
        override suspend fun chat(
            config: DeepSeekConfig,
            request: DeepSeekRequest,
            totalTimeoutMs: Long,
        ): DeepSeekResponse {
            callsRef.incrementAndGet()
            requests.add(request)
            return DeepSeekResponse(
                content = responder(request),
                toolCalls = emptyList(),
                usage = DeepSeekUsage(),
                finishReason = "stop",
            )
        }
    }

    private class CountingLaunchDriver : AppLaunchDriver {
        var startCount = 0
        override fun hasLaunchIntent(packageName: String): Boolean = true
        override fun start(packageName: String) {
            startCount += 1
        }
    }

    private class Probe(private val pkg: String) : ForegroundProbe {
        override suspend fun currentPackage(): String? = pkg
    }

    private class FakeScreenProvider(
        private val pkg: String,
        private val nodes: List<UiNodeItem>,
    ) : CuaScreenProvider {
        private val captureCountRef = AtomicInteger(0)
        val captureCount: Int get() = captureCountRef.get()

        override suspend fun captureLatest(): UiScreenSnapshot = snapshot()

        override suspend fun captureResult(): CompressedScreenResult {
            val rev = captureCountRef.incrementAndGet()
            return CompressedScreenResult(
                snapshot = snapshot(rev),
                truncated = false,
                droppedNodeCount = 0,
                maxDepthReached = false,
            )
        }

        private fun snapshot(rev: Int = captureCountRef.get()) = UiScreenSnapshot(
            packageName = pkg,
            screenRevision = ScreenRevision(rev.toLong() + 1L),
            nodes = nodes,
            windowTitle = "播放页",
            screenWidth = 1080,
            screenHeight = 2400,
        )
    }

    private class RecordingDriver : CuaActionDriver {
        private val gesturesRef = AtomicInteger(0)
        private val clicksRef = AtomicInteger(0)
        val gestures: Int get() = gesturesRef.get()
        val clicks: Int get() = clicksRef.get()
        val tapPoints = CopyOnWriteArrayList<Pair<Int, Int>>()
        override suspend fun click(node: UiNodeItem): CuaDriverResult {
            gesturesRef.incrementAndGet()
            clicksRef.incrementAndGet()
            return CuaDriverResult.Ok
        }

        override suspend fun tapPoint(x: Int, y: Int): CuaDriverResult {
            gesturesRef.incrementAndGet()
            tapPoints.add(x to y)
            return CuaDriverResult.Ok
        }

        override suspend fun scroll(direction: ScrollDirection, amount: Float): CuaDriverResult {
            gesturesRef.incrementAndGet()
            return CuaDriverResult.Ok
        }

        override suspend fun back(): CuaDriverResult {
            gesturesRef.incrementAndGet()
            return CuaDriverResult.Ok
        }

        override suspend fun typeText(node: UiNodeItem, text: String): CuaDriverResult {
            gesturesRef.incrementAndGet()
            return CuaDriverResult.Ok
        }
    }

    private class RecordingGuide : CuaGuideRenderer {
        var highlightCount = 0
        var clearCount = 0
        val labels = ArrayList<String>()
        override fun showHighlight(bounds: IntBounds, label: String) {
            highlightCount += 1
            labels.add(label)
        }

        override fun clearImmediately() {
            clearCount += 1
        }
    }

    private class RecordingLedger : CuaLedgerSink {
        val events = ArrayList<String>()
        private var seq = 0
        override suspend fun reserve(
            taskId: String,
            stepId: String,
            confirmationId: String,
            actionType: String,
            actionId: String,
            actionTarget: String,
            actionContent: String,
            actionFingerprint: String,
        ): CuaLedgerReservation {
            seq += 1
            val id = "LED-$seq"
            events.add("STARTED:$id")
            return CuaLedgerReservation(created = true, ledgerId = id)
        }

        override suspend fun markSucceeded(ledgerId: String, summary: String) {
            events.add("SUCCEEDED:$ledgerId")
        }

        override suspend fun markFailed(ledgerId: String, summary: String) {
            events.add("FAILED:$ledgerId")
        }

        override suspend fun markUnknown(ledgerId: String, summary: String) {
            events.add("UNKNOWN:$ledgerId")
        }
    }

    private class RecordingHost : CuaTaskHost {
        val completed = CopyOnWriteArrayList<String>()
        val failed = CopyOnWriteArrayList<String>()
        val cancelled = CopyOnWriteArrayList<String>()
        val systemLogs = CopyOnWriteArrayList<String>()
        val confirmations = CopyOnWriteArrayList<ConfirmationRequest>()
        private val markRunningCallsRef = AtomicInteger(0)
        val markRunningCalls: Int get() = markRunningCallsRef.get()
        @Volatile
        var onMarkRunning: (suspend (Int) -> Unit)? = null
        @Volatile
        var onRequestConfirmation: (suspend () -> Unit)? = null
        override suspend fun markRunning(taskId: String, headline: String, detail: String) {
            val count = markRunningCallsRef.incrementAndGet()
            onMarkRunning?.invoke(count)
        }
        override suspend fun appendAssistant(taskId: String, content: String) = Unit
        override suspend fun logSystem(message: String) {
            systemLogs.add(message)
        }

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
        ): ConfirmationRequest {
            onRequestConfirmation?.invoke()
            return ConfirmationRequest(
                id = "CFM-${confirmations.size + 1}",
                taskId = taskId,
                stepId = stepId,
                actionId = actionId,
                title = title,
                actionSummary = actionSummary,
                detail = detail,
                actionType = actionType,
                actionTarget = actionTarget,
                actionContent = actionContent,
                actionFingerprint = actionFingerprint,
                createdAt = 1L,
            ).also { confirmations.add(it) }
        }

        override suspend fun completeTask(taskId: String, summary: String) {
            completed.add(summary)
        }

        override suspend fun failTask(taskId: String, reason: String) {
            failed.add(reason)
        }

        override suspend fun cancelTask(taskId: String, reason: String, source: String) {
            cancelled.add(reason)
        }
    }

    private class FakeVisionProvider(
        private val results: List<VisionCaptureResult>,
    ) : CuaVisionFrameProvider {
        private val callsRef = AtomicInteger(0)
        val calls: Int get() = callsRef.get()
        @Volatile
        var lastPackage: String? = null
        override suspend fun captureSanitizedFrame(
            plan: AndroidSecureMask.MaskPlan,
            expectedPackageName: String,
        ): VisionCaptureResult {
            val idx = callsRef.incrementAndGet()
            lastPackage = expectedPackageName
            val index = minOf(idx - 1, results.lastIndex)
            return results[index.coerceAtLeast(0)]
        }
    }

    private class SimpleResolver(private val apps: List<AppTarget>) : PackageResolver {
        override fun isInstalled(packageName: String): Boolean =
            apps.any { it.packageName == packageName } || packageName.startsWith("com.")
        override fun installedLaunchableApps(): List<AppTarget> = apps
        override fun refreshInstalledLaunchableApps(): List<AppTarget> = apps
    }

    private class CountingResolver(private val apps: List<AppTarget>) : PackageResolver {
        var installedCalls = 0
        var refreshCalls = 0
        override fun isInstalled(packageName: String): Boolean = true
        override fun installedLaunchableApps(): List<AppTarget> {
            installedCalls += 1
            return apps
        }

        override fun refreshInstalledLaunchableApps(): List<AppTarget> {
            refreshCalls += 1
            return apps
        }
    }

    private data class Fixture(
        val orchestrator: CuaTurnOrchestrator,
        val host: RecordingHost,
        val visionHttp: FakeHttpClient,
        val textHttp: FakeHttpClient,
        val screens: FakeScreenProvider,
        val driver: RecordingDriver,
        val guide: RecordingGuide,
        val ledger: RecordingLedger,
        val provider: FakeVisionProvider,
        val pipeline: CuaPipelineExecutor,
        val fallbackLogs: List<String>,
    )

    private val scopes = ArrayList<CoroutineScope>()

    @Before
    fun setUp() {
        CuaConfirmationRegistry.clear()
    }

    @After
    fun tearDown() {
        scopes.forEach { it.cancel() }
        scopes.clear()
        CuaConfirmationRegistry.clear()
    }

    private fun visionConfig(enabled: Boolean = true, bind: Boolean = true): CuaVisionConfig {
        val draft = CuaVisionConfig(
            enabled = enabled,
            apiKey = "sk-vision-key-123456",
            baseUrl = "https://vision.example.com/v1",
            model = "glm-4v-flash",
        )
        return draft.copy(boundCredentialFingerprint = if (bind) draft.credentialFingerprint else null)
    }

    private fun deepSeekTextConfig(): DeepSeekConfig {
        val draft = DeepSeekConfig(
            apiKey = "sk-deepseek-test-123456",
            baseUrl = "https://api.deepseek.com",
            model = "deepseek-chat",
            offlineMode = false,
        )
        return draft.copy(boundCredentialFingerprint = draft.credentialFingerprint)
    }

    private fun visionFrame(
        captureBounds: IntBounds = IntBounds(0, 0, 1080, 2400),
    ) = SanitizedVisionFrame(
        jpegBase64 = "QUJDRA==",
        bitmapWidth = 540,
        bitmapHeight = 960,
        captureBounds = captureBounds,
        screenWidth = 1080,
        screenHeight = 2400,
        maskedRegionCount = 1,
        dHash = 42L,
        jpegBytesSize = 32,
    )

    private fun sparseNodes() = listOf(
        UiNodeItem(id = 1, text = "视频", clickable = true, bounds = IntBounds(0, 0, 1080, 300)),
        UiNodeItem(id = 2, text = "播放页", clickable = false, bounds = IntBounds(0, 300, 1080, 400)),
    )

    private fun denseNodes() = listOf(
        UiNodeItem(id = 1, text = "首页", clickable = true, viewId = "tab_home", bounds = IntBounds(0, 2000, 270, 2200)),
        UiNodeItem(id = 2, text = "推荐", clickable = true, viewId = "tab_rec", bounds = IntBounds(270, 2000, 540, 2200)),
        UiNodeItem(id = 3, text = "消息", clickable = true, viewId = "tab_msg", bounds = IntBounds(540, 2000, 810, 2200)),
        UiNodeItem(id = 4, text = "我的", clickable = true, viewId = "tab_me", bounds = IntBounds(810, 2000, 1080, 2200)),
    )

    private fun newFixture(
        mode: ExecutionMode,
        configProvider: () -> CuaVisionConfig = { visionConfig() },
        visionResults: List<VisionCaptureResult> = listOf(VisionCaptureResult.Ready(visionFrame())),
        visionResponder: (DeepSeekRequest) -> String = { "«tap@500,600»" },
        textResponder: (DeepSeekRequest) -> String = { "«read!\"文本兜底\"»" },
        nodes: List<UiNodeItem> = sparseNodes(),
        resolver: PackageResolver = SimpleResolver(listOf(AppTarget("视频应用", "com.demo.video"))),
        maxTurns: Int = 3,
        dispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
    ): Fixture {
        val pkg = "com.demo.video"
        val screens = FakeScreenProvider(pkg, nodes)
        val driver = RecordingDriver()
        val guide = RecordingGuide()
        val ledger = RecordingLedger()
        val host = RecordingHost()
        val visionHttp = FakeHttpClient(visionResponder)
        val textHttp = FakeHttpClient(textResponder)
        val fallbackLogs = ArrayList<String>()
        val provider = FakeVisionProvider(visionResults)
        val launcher = AppLaunchExecutor(
            resolver = resolver,
            driver = CountingLaunchDriver(),
            probe = Probe(pkg),
            timeoutMs = 0L,
            pollIntervalMs = 1L,
            sleeper = {},
        )
        val pipeline = CuaPipelineExecutor(
            screenProvider = screens,
            driver = driver,
            guide = guide,
            ledger = ledger,
            appLauncher = launcher,
        )
        val modelClient = HybridCuaRilClient(
            visionClient = VisionCuaRilClient(visionHttp, configProvider),
            textClient = DeepSeekCuaRilClient(textHttp) { deepSeekTextConfig() },
            visionConfigProvider = configProvider,
            onFallback = { fallbackLogs.add(it) },
        )
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        scopes.add(scope)
        val orchestrator = CuaTurnOrchestrator(
            screenProvider = screens,
            guide = guide,
            pipeline = pipeline,
            appLauncher = launcher,
            packageResolver = resolver,
            modelClient = modelClient,
            taskHost = host,
            scope = scope,
            maxTurns = maxTurns,
            accessibilityConnectedProvider = { true },
            visionConfigProvider = configProvider,
            visionFrameProvider = provider,
        )
        orchestrator.setMode(mode)
        return Fixture(
            orchestrator, host, visionHttp, textHttp, screens, driver, guide, ledger, provider, pipeline, fallbackLogs,
        )
    }

    @Test
    fun `vision disabled by default never calls provider and keeps phase a text path`() = runBlocking {
        val fx = newFixture(
            mode = ExecutionMode.LIVE,
            configProvider = { CuaVisionConfig() },
            textResponder = { "«read!\"阶段A结果\"»" },
        )

        fx.orchestrator.startTurnLoop("T-DISABLED", "播放视频").join()

        assertEquals("默认关闭视觉时 0 次调用截屏提供者", 0, fx.provider.calls)
        assertEquals(0, fx.visionHttp.calls)
        assertEquals(1, fx.textHttp.calls)
        assertEquals(listOf("阶段A结果"), fx.host.completed)
        assertEquals(0, fx.driver.gestures)
        assertTrue(fx.orchestrator.lastSnapshotSummary.value.contains("· 纯树"))
    }

    @Test
    fun `vision enabled but binding invalid never calls provider and uses text model`() = runBlocking {
        val fx = newFixture(
            mode = ExecutionMode.LIVE,
            configProvider = { visionConfig(enabled = true, bind = false) },
        )

        fx.orchestrator.startTurnLoop("T-BADBIND", "播放视频").join()

        assertEquals(0, fx.provider.calls)
        assertEquals(0, fx.visionHttp.calls)
        assertEquals(1, fx.textHttp.calls)
        assertTrue(fx.host.completed.single().contains("文本兜底"))
    }

    @Test
    fun `sparse tree vision tap point requires r1 manual confirmation then executes mapped tap and ledger`() = runBlocking {
        val fx = newFixture(mode = ExecutionMode.LIVE)

        fx.orchestrator.startTurnLoop("T-VISION-LIVE", "播放视频").join()

        assertEquals(1, fx.provider.calls)
        assertEquals("com.demo.video", fx.provider.lastPackage)
        assertEquals(1, fx.visionHttp.calls)
        assertEquals(0, fx.textHttp.calls)
        assertNotNull("视觉请求 user 消息必须携带图像 part", fx.visionHttp.requests.single().messages[1].contentParts)
        assertEquals("LIVE 下视觉坐标点击必须挂 R1 手动确认，确认前 0 手势", 0, fx.driver.gestures)
        assertTrue(fx.driver.tapPoints.isEmpty())
        assertTrue(fx.ledger.events.isEmpty())
        assertEquals(1, fx.host.confirmations.size)
        val conf = fx.host.confirmations.single()
        assertTrue(conf.title.contains("视觉定位点击"))
        assertTrue(conf.actionSummary.contains("视觉定位点击"))
        assertTrue(conf.actionTarget.contains("视频应用"))
        assertTrue(conf.actionTarget.contains("坐标 (500,600)"))
        assertTrue(conf.actionContent.contains("视觉定位点击"))
        assertTrue(conf.actionContent.contains("坐标 (500,600)"))
        assertTrue("通知栏内联确认正文必须 <= 80 字，实际=${conf.actionContent.length}", conf.actionContent.length <= 80)
        assertTrue("挂起确认时需画一次落点高亮", fx.guide.highlightCount >= 1)
        assertTrue(fx.orchestrator.lastSnapshotSummary.value.contains("视觉帧 540x960（遮罩 1 处）"))

        val pending = requireNotNull(CuaConfirmationRegistry.take(conf.id))
        assertEquals(RilAction.TapPoint(500, 600), pending.action)
        // 语音来源确认必须被拒绝且不消耗 grant、0 手势、0 台账。
        val voiceOutcome = fx.pipeline.executeConfirmedAction(
            action = pending.action,
            grant = pending.grant,
            source = ActionSource.VOICE,
            mode = ExecutionMode.LIVE,
            taskId = "T-VISION-LIVE",
            stepId = pending.stepId,
            confirmationId = conf.id,
            expectedPackageName = pending.expectedPackageName,
            targetAnchor = pending.targetAnchor,
        )
        assertTrue(voiceOutcome is CuaConfirmedOutcome.Rejected)
        assertEquals(0, fx.driver.gestures)
        assertTrue(fx.ledger.events.isEmpty())

        val outcome = fx.pipeline.executeConfirmedAction(
            action = pending.action,
            grant = pending.grant,
            source = ActionSource.IN_APP,
            mode = ExecutionMode.LIVE,
            taskId = "T-VISION-LIVE",
            stepId = pending.stepId,
            confirmationId = conf.id,
            expectedPackageName = pending.expectedPackageName,
            targetAnchor = pending.targetAnchor,
        )
        assertTrue(outcome is CuaConfirmedOutcome.Succeeded)
        assertEquals(1, fx.driver.gestures)
        assertEquals(listOf(540 to 1440), fx.driver.tapPoints)
        assertEquals(listOf("STARTED:LED-1", "SUCCEEDED:LED-1"), fx.ledger.events)
    }

    @Test
    fun `vision dry run highlights planned tap with zero real gestures`() = runBlocking {
        val fx = newFixture(mode = ExecutionMode.DRY_RUN)

        fx.orchestrator.startTurnLoop("T-VISION-DRY", "播放视频").join()

        assertEquals(1, fx.provider.calls)
        assertEquals(1, fx.visionHttp.calls)
        assertEquals(0, fx.textHttp.calls)
        assertEquals("干跑模式下 0 真实手势", 0, fx.driver.gestures)
        assertTrue(fx.driver.tapPoints.isEmpty())
        assertTrue(fx.host.confirmations.isEmpty())
        assertTrue(fx.host.completed.single().contains("干跑预览完成"))
        assertTrue("干跑需用 GuideOverlayRenderer 画高亮", fx.guide.highlightCount >= 1)
        assertTrue(fx.orchestrator.lastSnapshotSummary.value.contains("视觉帧 540x960"))
    }

    @Test
    fun `vision split window coordinates map to full screen before confirmation and tap`() = runBlocking {
        val splitBounds = IntBounds(0, 1000, 1080, 2200)
        val fx = newFixture(
            mode = ExecutionMode.LIVE,
            visionResults = listOf(VisionCaptureResult.Ready(visionFrame(splitBounds))),
            visionResponder = { "«tap@500,500»" },
        )

        fx.orchestrator.startTurnLoop("T-VISION-SPLIT", "播放视频").join()

        val conf = fx.host.confirmations.single()
        assertTrue(conf.actionTarget.contains("坐标 (500,667)"))
        val pending = requireNotNull(CuaConfirmationRegistry.take(conf.id))
        assertEquals(RilAction.TapPoint(500, 667), pending.action)
        val outcome = fx.pipeline.executeConfirmedAction(
            action = pending.action,
            grant = pending.grant,
            source = ActionSource.IN_APP,
            mode = ExecutionMode.LIVE,
            taskId = "T-VISION-SPLIT",
            stepId = pending.stepId,
            confirmationId = conf.id,
            expectedPackageName = pending.expectedPackageName,
            targetAnchor = pending.targetAnchor,
        )
        assertTrue(outcome is CuaConfirmedOutcome.Succeeded)
        assertEquals(listOf(540 to 1600), fx.driver.tapPoints)
    }

    @Test
    fun `secure window blocked triggers r2 handoff clear guide zero fallback and zero gestures`() = runBlocking {
        listOf("os_flag_secure_window", "black_frame_detected").forEach { reason ->
            val fx = newFixture(
                mode = ExecutionMode.LIVE,
                visionResults = listOf(VisionCaptureResult.SecureWindowBlocked(reason)),
            )

            fx.orchestrator.startTurnLoop("T-SECURE-$reason", "播放视频").join()

            assertEquals(1, fx.provider.calls)
            assertEquals("SecureWindowBlocked 不得降级调用视觉或文本模型", 0, fx.visionHttp.calls)
            assertEquals(0, fx.textHttp.calls)
            assertEquals(0, fx.driver.gestures)
            assertTrue(fx.driver.tapPoints.isEmpty())
            assertTrue(fx.host.confirmations.isEmpty())
            assertTrue(fx.host.completed.isEmpty())
            assertTrue(fx.ledger.events.isEmpty())
            assertEquals(1, fx.host.failed.size)
            val failed = fx.host.failed.single()
            assertTrue("reason=$reason msg=$failed", failed.contains("受保护界面"))
            assertTrue("reason=$reason msg=$failed", failed.contains(reason))
            assertTrue("reason=$reason msg=$failed", failed.contains("交还"))
            assertTrue("必须立即清高亮", fx.guide.clearCount >= 1)
        }
    }

    @Test
    fun `vision unavailable falls back to text planning`() = runBlocking {
        val fx = newFixture(
            mode = ExecutionMode.LIVE,
            visionResults = listOf(VisionCaptureResult.Unavailable("api_below_34_flag_secure_unconfirmed")),
        )

        fx.orchestrator.startTurnLoop("T-UNAVAILABLE", "播放视频").join()

        assertEquals(1, fx.provider.calls)
        assertEquals(0, fx.visionHttp.calls)
        assertEquals(1, fx.textHttp.calls)
        assertEquals(listOf("文本兜底"), fx.host.completed)
        assertTrue(fx.host.failed.isEmpty())
        assertEquals(0, fx.driver.gestures)
        assertTrue(
            fx.host.systemLogs.any {
                it.contains("视觉截屏暂不可用") && it.contains("api_below_34_flag_secure_unconfirmed")
            },
        )
        assertTrue(fx.orchestrator.lastSnapshotSummary.value.contains("· 纯树"))
    }

    @Test
    fun `window mismatch unavailable reobserves instead of sending stale tree text to model`() = runBlocking {
        // P3-1：持续 mismatch 走独立重观察预算（最多 MAX_REOBSERVE_ATTEMPTS 次，不占 maxTurns 业务回合），超限 failTask 交还。
        listOf(3, 10).forEach { turnBudget ->
            val fx = newFixture(
                mode = ExecutionMode.LIVE,
                visionResults = listOf(VisionCaptureResult.Unavailable("target_window_mismatch")),
                maxTurns = turnBudget,
            )
            fx.orchestrator.startTurnLoop("T-MISMATCH-LOOP-$turnBudget", "播放视频").join()
            val expectedCaptures = 1 + CuaTurnOrchestrator.MAX_REOBSERVE_ATTEMPTS
            assertEquals("重观察耗尽次数不得受 maxTurns($turnBudget) 影响（不烧业务回合）", expectedCaptures, fx.provider.calls)
            assertEquals(expectedCaptures, fx.screens.captureCount)
            assertEquals(0, fx.textHttp.calls)
            assertEquals(0, fx.visionHttp.calls)
            assertEquals(0, fx.driver.gestures)
            assertTrue("mismatch 耗尽必须 failTask 而非 completeTask 假完成: ${fx.host.completed}", fx.host.completed.isEmpty())
            assertEquals(1, fx.host.failed.size)
            assertTrue(fx.host.failed.single().contains("持续变化"))
            assertTrue(fx.host.failed.single().contains("交还"))
            assertTrue(
                "竞态重观察期间不得打印误导性的『已安全退回纯无障碍文本树规划』",
                fx.host.systemLogs.none { it.contains("已安全退回纯无障碍文本树规划") },
            )
        }

        // 首次 mismatch 后第二次 Ready：重采样后恢复正常视觉链路。
        val recovering = newFixture(
            mode = ExecutionMode.LIVE,
            visionResults = listOf(
                VisionCaptureResult.Unavailable("target_window_mismatch"),
                VisionCaptureResult.Ready(visionFrame()),
            ),
        )
        recovering.orchestrator.startTurnLoop("T-MISMATCH-RECOVER", "播放视频").join()
        assertEquals(2, recovering.provider.calls)
        assertEquals(1, recovering.visionHttp.calls)
        assertEquals(0, recovering.textHttp.calls)
        assertTrue(recovering.host.failed.isEmpty())
    }

    @Test
    fun `hybrid fallback text tap point is not remapped and not labeled vision`() = runBlocking {
        val splitBounds = IntBounds(0, 1000, 1080, 2200)
        val fx = newFixture(
            mode = ExecutionMode.LIVE,
            visionResults = listOf(VisionCaptureResult.Ready(visionFrame(splitBounds))),
            visionResponder = { throw DeepSeekApiException(500, "视觉服务暂时不可用（HTTP 500）") },
            textResponder = { "«tap@250,400»" },
        )

        fx.orchestrator.startTurnLoop("T-HYBRID-FB-COORD", "播放视频").join()

        assertEquals(1, fx.visionHttp.calls)
        assertEquals(1, fx.textHttp.calls)
        assertEquals(1, fx.fallbackLogs.size)
        assertTrue(fx.fallbackLogs.single().contains("DeepSeekApiException:HTTP 500"))
        val conf = fx.host.confirmations.single()
        assertFalse("降级文本 TapPoint 卡片不得标为视觉定位点击: ${conf.actionTarget}", conf.actionTarget.contains("视觉定位点击"))
        assertFalse(conf.actionContent.contains("视觉定位点击"))
        val pending = requireNotNull(CuaConfirmationRegistry.take(conf.id))
        // 若误按 splitBounds 二次映射会得到 y≈750（像素 1800）；此处必须保持文本全屏 (250,400)。
        assertEquals(RilAction.TapPoint(250, 400), pending.action)
        val outcome = fx.pipeline.executeConfirmedAction(
            action = pending.action,
            grant = pending.grant,
            source = ActionSource.IN_APP,
            mode = ExecutionMode.LIVE,
            taskId = "T-HYBRID-FB-COORD",
            stepId = pending.stepId,
            confirmationId = conf.id,
            expectedPackageName = pending.expectedPackageName,
            targetAnchor = pending.targetAnchor,
        )
        assertTrue(outcome is CuaConfirmedOutcome.Succeeded)
        assertEquals(listOf(270 to 960), fx.driver.tapPoints)
    }

    @Test
    fun `vision empty and non ril outputs fall back to text in orchestrator`() = runBlocking {
        val invalidContents = listOf("", "抱歉，无法识别图片", "结果如下：\n```\n«tap@500,600»\n```")
        invalidContents.forEachIndexed { index, content ->
            val fx = newFixture(
                mode = ExecutionMode.LIVE,
                visionResponder = { content },
                textResponder = { "«read!\"文本收口\"»" },
            )
            fx.orchestrator.startTurnLoop("T-EMPTY-VISION-$index", "播放视频").join()
            assertEquals(1, fx.provider.calls)
            assertEquals(1, fx.visionHttp.calls)
            assertEquals("空/非 RIL 必须自动降级文本脑（content=$content）", 1, fx.textHttp.calls)
            assertTrue(fx.host.failed.isEmpty())
            assertEquals(listOf("文本收口"), fx.host.completed)
            assertEquals(0, fx.driver.gestures)
            assertEquals(1, fx.fallbackLogs.size)
        }
    }

    @Test
    fun `vision progress survives manual confirmation so stalled progress triggers`() = runBlocking {
        // 防假绿设计（V2-P2-2）：
        // 1) 走真实公开入口 runConfirmedContinuation（内部真实 executeConfirmedAction + handleConfirmedOutcome + startTurnLoop Job2）；
        // 2) 使用真实多线程调度器 Dispatchers.Default（非 Unconfined 同步连跑）；
        // 3) 在 Job2 的 startTurnLoop 首个挂起点 taskHost.markRunning（早于读取 visionProgressByTask）用 CompletableDeferred 精确驻留；
        // 4) 测试主线程先 join Job1（确保 Job1 的 finally 100% 已执行完毕）再放行 Job2 —— 若 finally 守卫缺失必删 map，本测试 100% 失败。
        val secondMarkRunningEntered = CompletableDeferred<Unit>()
        val releaseSecondMarkRunning = CompletableDeferred<Unit>()
        val fx = newFixture(
            mode = ExecutionMode.LIVE,
            nodes = denseNodes(),
            visionResponder = { "«read!\"视觉完成\"»" },
            textResponder = { "«tap#1»" },
            dispatcher = Dispatchers.Default,
        )
        fx.host.onMarkRunning = { callIndex ->
            // 第 1 次 markRunning 来自初始 startTurnLoop（Job1）；第 2 次来自确认续跑创建的 Job2 startTurnLoop。
            if (callIndex == 2) {
                secondMarkRunningEntered.complete(Unit)
                withTimeout(5_000L) { releaseSecondMarkRunning.await() }
            }
        }

        fx.orchestrator.startTurnLoop("T-STALL-CONF", "播放视频").join()
        // 第 1 轮稠密树无视觉触发：走文本脑输出 tap#1，因 R1 管线策略挂手动确认卡。
        assertEquals(0, fx.provider.calls)
        assertEquals(1, fx.textHttp.calls)
        assertEquals(1, fx.host.confirmations.size)

        val conf = fx.host.confirmations.single()
        val pending = requireNotNull(CuaConfirmationRegistry.take(conf.id))
        val continuationJob = fx.orchestrator.runConfirmedContinuation(
            taskId = "T-STALL-CONF",
            confirmationId = conf.id,
            pending = pending,
            source = ActionSource.IN_APP,
        )

        // 等 Job2 已创建并精确挂起在 markRunning（尚未读 visionProgressByTask）。
        withTimeout(5_000L) { secondMarkRunningEntered.await() }
        // 确定性等 Job1（runConfirmedContinuation 所在受管 Job）完整结束（含其 finally 清理块执行完）。
        withTimeout(5_000L) { continuationJob.join() }
        assertEquals("确认动作真实执行 1 次点击", 1, fx.driver.clicks)

        // 现在才放行 Job2 继续往下读 visionProgressByTask。
        releaseSecondMarkRunning.complete(Unit)
        withTimeout(5_000L) {
            while (fx.host.completed.isEmpty() && fx.host.failed.isEmpty()) {
                delay(10L)
            }
        }

        // 确认续跑后第 2 轮页面结构与上轮一致 → STALLED_PROGRESS 触发视觉兜底并由视觉脑完成读取。
        assertEquals("跨确认进度保留后必须触发视觉截屏", 1, fx.provider.calls)
        assertEquals(1, fx.visionHttp.calls)
        assertEquals(1, fx.textHttp.calls)
        assertEquals(listOf("视觉完成"), fx.host.completed)
        assertTrue(fx.host.failed.isEmpty())
        assertEquals("续跑后 STALLED_PROGRESS 只读屏幕，0 额外手势", 1, fx.driver.gestures)
    }

    @Test
    fun `cold start indexed app count starts zero without sync scan then async refresh updates`() = runBlocking {
        val apps = (1..7).map { AppTarget("应用$it", "com.demo.app$it") }
        val resolver = CountingResolver(apps)
        val screens = FakeScreenProvider("com.demo.video", sparseNodes())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scopes.add(scope)
        val launcher = AppLaunchExecutor(
            resolver = resolver,
            driver = CountingLaunchDriver(),
            probe = Probe("com.demo.video"),
            timeoutMs = 0L,
            pollIntervalMs = 1L,
            sleeper = {},
        )
        val pipeline = CuaPipelineExecutor(
            screenProvider = screens,
            driver = RecordingDriver(),
            guide = RecordingGuide(),
            ledger = RecordingLedger(),
            appLauncher = launcher,
        )
        val orchestrator = CuaTurnOrchestrator(
            screenProvider = screens,
            guide = RecordingGuide(),
            pipeline = pipeline,
            appLauncher = launcher,
            packageResolver = resolver,
            modelClient = object : CuaRilModelClient {
                override suspend fun generateTurnChunks(
                    goal: String,
                    maskedTreePrompt: String,
                    historyTrace: List<String>,
                ): Result<List<String>> = Result.success(listOf("«back»\n"))
            },
            taskHost = RecordingHost(),
            scope = scope,
            accessibilityConnectedProvider = { true },
        )

        assertEquals("构造阶段主线程不得同步扫包", 0, resolver.installedCalls)
        assertEquals(0, resolver.refreshCalls)
        assertEquals(0, orchestrator.indexedAppCount.value)

        orchestrator.refreshInstalledAppIndexAsync()
        withTimeout(2_000L) {
            while (orchestrator.indexedAppCount.value != 7) delay(10)
        }
        assertEquals(7, orchestrator.indexedAppCount.value)
        assertTrue("异步刷新必须真正触发目录查询", resolver.refreshCalls >= 1)
        assertEquals("构造阶段保持 0 次 installedLaunchableApps 同步调用", 0, resolver.installedCalls)
    }

    @Test
    fun `intent router routes open douyin then search food to open app then act`() {
        val apps = listOf(
            AppTarget("抖音", "com.ss.android.ugc.aweme", aliases = listOf("抖音")),
            AppTarget("淘宝", "com.taobao.taobao"),
            AppTarget("浏览器", "com.android.browser"),
            AppTarget("地图", "com.autonavi.minimap"),
        )
        val resolver = SimpleResolver(apps)

        val intent = CuaIntentRouter.classify("打开抖音去搜一下美食", resolver)

        assertTrue("expected OpenAppThenAct got $intent", intent is CuaUserIntent.OpenAppThenAct)
        intent as CuaUserIntent.OpenAppThenAct
        assertEquals("com.ss.android.ugc.aweme", intent.appQuery)
        assertEquals("com.ss.android.ugc.aweme", intent.target.packageName)
        assertTrue(intent.goal.contains("去搜一下美食"))
        // 既有路径不回归
        assertTrue(CuaIntentRouter.classify("打开抖音", resolver) is CuaUserIntent.DirectOpenApp)
        assertTrue(CuaIntentRouter.classify("打开抖音刷两条", resolver) is CuaUserIntent.OpenAppThenAct)
        assertFalse(CuaIntentRouter.classify("打开抖音看股票怎么样", resolver) is CuaUserIntent.OpenAppThenAct)

        // 「去」开头的时间/名词短语不得误路由为 OpenAppThenAct（必须落回普通对话 NotCua）。
        listOf(
            "打开淘宝去年买的订单",
            "打开淘宝 去年买的订单",
            "打开浏览器去年度总结网页",
            "打开地图去去年的那个地方",
            "打开浏览器去年年度账单",
        ).forEach { prompt ->
            assertEquals(
                "误吞非动作短语: $prompt",
                CuaUserIntent.NotCua,
                CuaIntentRouter.classify(prompt, resolver),
            )
        }
        // 去中心化词根排除（用目录中真实存在的浏览器 App 验证）。
        assertEquals(
            CuaUserIntent.NotCua,
            CuaIntentRouter.classify("打开浏览器去中心化应用是什么", resolver),
        )

        // P3-2 正向小词表 ^去(搜|查|找|看|点|进|打开)：正向动作全部命中 OpenAppThenAct。
        listOf("去搜一下美食", "去查一下余额", "去找附近门店", "去看榜单", "去点开第一个视频", "去进入设置", "去打开扫一扫").forEach { act ->
            val prompt = "打开抖音$act"
            val r = CuaIntentRouter.classify(prompt, resolver)
            assertTrue("正向「去」动作应路由 OpenAppThenAct: $prompt -> $r", r is CuaUserIntent.OpenAppThenAct)
        }

        // 「去水印教程 / 去黑头方法」中「去水印」「去黑头」是名词性词组，绝不误触 OpenAppThenAct 把词组当动作下发。
        listOf(
            "打开小红书去水印教程" to "小红书",
            "打开淘宝去黑头方法" to "淘宝",
        ).forEach { (prompt, _) ->
            val r = CuaIntentRouter.classify(prompt, resolver)
            assertFalse("名词性「去xx」不得误触 OpenAppThenAct: $prompt -> $r", r is CuaUserIntent.OpenAppThenAct)
            assertEquals(CuaUserIntent.NotCua, r)
            assertEquals(null, CuaIntentRouter.parseOpenThenAct(prompt, resolver))
        }

        // 「去中心化钱包页面」不被窄黑名单粗暴误吞为动作，也不被误拆成「执行：去中心化钱包页面」的 OpenAppThenAct 指令。
        val quCenterPrompt = "打开浏览器去中心化钱包页面"
        assertEquals(null, CuaIntentRouter.parseOpenThenAct(quCenterPrompt, resolver))
        assertFalse(CuaIntentRouter.classify(quCenterPrompt, resolver) is CuaUserIntent.OpenAppThenAct)
    }

    @Test
    fun `v5 hard stop blocks zombie continuation and aborts confirmation registration and keeps long app content concise`() = runBlocking {
        // 1) P0-1：锁内记录 expectedGen 后若发生硬停，续跑绝不抢占/不执行手势/不调模型。
        val fxStop = newFixture(mode = ExecutionMode.LIVE)
        fxStop.orchestrator.startTurnLoop("T-ZOMBIE", "播放视频").join()
        val conf = fxStop.host.confirmations.single()
        val pending = requireNotNull(CuaConfirmationRegistry.take(conf.id))
        val genBeforeHardStop = fxStop.orchestrator.snapshotHardStopGeneration()
        fxStop.orchestrator.onHardStop(CuaLifecycleGuard.Trigger.EMERGENCY_STOP)

        fxStop.orchestrator.runConfirmedContinuation(
            taskId = "T-ZOMBIE",
            confirmationId = conf.id,
            pending = pending,
            source = ActionSource.IN_APP,
            expectedGen = genBeforeHardStop,
        ).join()
        assertEquals("硬停后的僵尸续跑必须 0 手势", 0, fxStop.driver.gestures)
        assertEquals("硬停后的僵尸续跑不得再调用视觉模型", 1, fxStop.visionHttp.calls)

        // 2) P1-1：suspendForManualConfirmation 挂起写库期间触发硬停，绝不回填登记表。
        val fxRace = newFixture(mode = ExecutionMode.LIVE)
        fxRace.host.onRequestConfirmation = {
            fxRace.orchestrator.onHardStop(CuaLifecycleGuard.Trigger.SCREEN_OFF)
        }
        fxRace.orchestrator.startTurnLoop("T-RACE-REG", "播放视频").join()
        assertTrue("硬停后登记表必须为空", CuaConfirmationRegistry.taskIdsSnapshot().isEmpty())

        // 3) P1-2：40 字超长应用名下视觉定位确认卡正文仍 <= 80 字，保住通知栏内联确认按钮。
        val longName = "超级长名称测试专用客户端视频播放器高清极速专业尊享版二零二六特别版四十字符"
        val fxLong = newFixture(
            mode = ExecutionMode.LIVE,
            resolver = SimpleResolver(listOf(AppTarget(longName, "com.demo.video"))),
        )
        fxLong.orchestrator.startTurnLoop("T-LONG-APP", "播放视频").join()
        val longConf = fxLong.host.confirmations.single()
        assertTrue("长应用名正文仍须 <= 80 字，实际=${longConf.actionContent.length}", longConf.actionContent.length <= 80)

        // 4) P2-4 + 降级摘要：tap_text 找不到目标标记停滞并在下轮触发视觉兜底；降级时快照摘要标注「纯树（视觉降级）」。
        val fxTapText = newFixture(
            mode = ExecutionMode.LIVE,
            nodes = denseNodes(),
            textResponder = { "«tap_text!\"不存在的按钮\"»" },
            visionResponder = { "«read!\"视觉接管完成\"»" },
            maxTurns = 3,
        )
        fxTapText.orchestrator.startTurnLoop("T-TAPTEXT-STALL", "点击指定按钮").join()
        assertEquals("tap_text 缺失后下轮应触发视觉兜底", 1, fxTapText.provider.calls)
        assertEquals(listOf("视觉接管完成"), fxTapText.host.completed)

        val fxFallbackSummary = newFixture(
            mode = ExecutionMode.LIVE,
            visionResponder = { throw DeepSeekApiException(500, "视觉异常") },
            textResponder = { "«read!\"纯树完成\"»" },
        )
        fxFallbackSummary.orchestrator.startTurnLoop("T-FB-SUM", "播放视频").join()
        assertTrue(
            "降级后快照摘要应诚实标注纯树（视觉降级），实际=${fxFallbackSummary.orchestrator.lastSnapshotSummary.value}",
            fxFallbackSummary.orchestrator.lastSnapshotSummary.value.contains("纯树（视觉降级）"),
        )
    }
}
