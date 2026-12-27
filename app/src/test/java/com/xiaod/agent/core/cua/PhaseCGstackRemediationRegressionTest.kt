package com.xiaod.agent.core.cua

import com.xiaod.agent.core.llm.DeepSeekClient
import com.xiaod.agent.core.llm.DeepSeekConfig
import com.xiaod.agent.core.llm.DeepSeekRequest
import com.xiaod.agent.core.llm.DeepSeekResponse
import com.xiaod.agent.core.llm.DeepSeekToolPolicy
import com.xiaod.agent.core.llm.DeepSeekUsage
import com.xiaod.agent.core.llm.LlmContentPart
import com.xiaod.agent.core.llm.ToolRoundBudgetTracker
import com.xiaod.agent.core.model.ActionSource
import com.xiaod.agent.core.model.ConfirmationActionType
import com.xiaod.agent.core.model.ConfirmationRequest
import com.xiaod.agent.core.model.ConfirmationStatus
import com.xiaod.agent.core.model.LedgerStatus
import com.xiaod.agent.core.model.TaskAction
import com.xiaod.agent.core.model.TaskPhase
import com.xiaod.agent.core.state.RecoveryPlan
import com.xiaod.agent.notify.TaskActionReceiver
import com.xiaod.agent.notify.isNotificationInlineConfirmSafe
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * GStack 独立审计整改（行动 1～4：P1-1～P1-3、代码 P2-1～P2-9 与推荐 P3 项）新增回归测试类。
 * 全部纯 JVM、零 Android KeyStore/Room 依赖；单例状态在 `@Before/@After` 显式复位，零跨类污染。
 */
class PhaseCGstackRemediationRegressionTest {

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
    // 共用假实现
    // ------------------------------------------------------------------

    private fun targetScreen(
        pkg: String = "com.demo.target",
        nodes: List<UiNodeItem> = listOf(
            UiNodeItem(id = 1, text = "发送", clickable = true, viewId = "btn_send", bounds = IntBounds(20, 300, 260, 380)),
        ),
        rev: Long = 10L,
    ) = UiScreenSnapshot(
        packageName = pkg,
        screenRevision = ScreenRevision(rev),
        nodes = nodes,
        windowTitle = "会话",
        screenWidth = 1_080,
        screenHeight = 2_400,
    )

    private fun frame540() = SanitizedVisionFrame(
        jpegBase64 = "QUJDRA==",
        bitmapWidth = 540,
        bitmapHeight = 960,
        captureBounds = IntBounds(0, 0, 1_080, 2_400),
        screenWidth = 1_080,
        screenHeight = 2_400,
        maskedRegionCount = 1,
        dHash = 0x12345678L,
        jpegBytesSize = 4,
    )

    private fun densePlan(): AndroidSecureMask.MaskPlan = AndroidSecureMask.sanitizeScreen(
        targetScreen(),
    )

    private fun usableVisionConfig(
        channel: CuaVisionCaptureChannel = CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW,
        trigger: CuaVisionTriggerMode = CuaVisionTriggerMode.ALWAYS_VISION,
    ): CuaVisionConfig {
        val base = CuaVisionConfig(
            enabled = true,
            apiKey = "sk-vision-unit-test-key",
            baseUrl = "https://vision.example.com/api/paas/v4",
            model = "glm-4v-test",
            captureChannel = channel,
            triggerMode = trigger,
        )
        return base.copy(boundCredentialFingerprint = base.credentialFingerprint)
    }

    private class CountingVisionProvider(
        private val resultProvider: suspend (Int) -> VisionCaptureResult,
    ) : CuaVisionFrameProvider {
        val calls = AtomicInteger(0)
        override suspend fun captureSanitizedFrame(
            plan: AndroidSecureMask.MaskPlan,
            expectedPackageName: String,
        ): VisionCaptureResult = resultProvider(calls.getAndIncrement())
    }

    private class FakeScreenProvider(
        private val screen: UiScreenSnapshot,
    ) : CuaScreenProvider {
        override suspend fun captureLatest(): UiScreenSnapshot = screen
        override suspend fun captureResult(): CompressedScreenResult = CompressedScreenResult(
            snapshot = screen,
            truncated = false,
            droppedNodeCount = 0,
            maxDepthReached = false,
        )
    }

    private open class NoOpDriver : CuaActionDriver {
        val clicks = AtomicInteger(0)
        val taps = AtomicInteger(0)
        val scrolls = AtomicInteger(0)
        val backs = AtomicInteger(0)
        val totalGestures = AtomicInteger(0)

        override suspend fun click(node: UiNodeItem): CuaDriverResult {
            clicks.incrementAndGet()
            totalGestures.incrementAndGet()
            onGesture()
            return CuaDriverResult.Ok
        }

        override suspend fun tapPoint(x: Int, y: Int): CuaDriverResult {
            taps.incrementAndGet()
            totalGestures.incrementAndGet()
            onGesture()
            return CuaDriverResult.Ok
        }

        override suspend fun scroll(direction: ScrollDirection, amount: Float): CuaDriverResult {
            scrolls.incrementAndGet()
            totalGestures.incrementAndGet()
            onGesture()
            return CuaDriverResult.Ok
        }

        override suspend fun back(): CuaDriverResult {
            backs.incrementAndGet()
            totalGestures.incrementAndGet()
            onGesture()
            return CuaDriverResult.Ok
        }

        override suspend fun typeText(node: UiNodeItem, text: String): CuaDriverResult {
            totalGestures.incrementAndGet()
            onGesture()
            return CuaDriverResult.Ok
        }

        open fun onGesture() = Unit
    }

    private class NoOpGuide : CuaGuideRenderer {
        val clearCount = AtomicInteger(0)
        override fun showHighlight(bounds: IntBounds, label: String) = Unit
        override fun clearImmediately() {
            clearCount.incrementAndGet()
        }
    }

    private class RecordingLedger : CuaLedgerSink {
        val events = CopyOnWriteArrayList<String>()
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
            events.add("STARTED:$actionId")
            return CuaLedgerReservation(true, "LED-${events.size}")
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

    private class FakeResolver(
        private val onInstalledApps: () -> Unit = {},
    ) : PackageResolver {
        override fun isInstalled(packageName: String): Boolean = true
        override fun installedLaunchableApps(): List<AppTarget> {
            onInstalledApps()
            return listOf(AppTarget("演示", "com.demo.target"))
        }

        override fun refreshInstalledLaunchableApps(): List<AppTarget> = installedLaunchableApps()
    }

    private class FakeLaunchDriver : AppLaunchDriver {
        override fun hasLaunchIntent(packageName: String): Boolean = true
        override fun start(packageName: String) = Unit
    }

    private class FakeProbe : ForegroundProbe {
        override suspend fun currentPackage(): String? = null
    }

    private class RecordingHost : CuaTaskHost {
        val completed = CopyOnWriteArrayList<String>()
        val failed = CopyOnWriteArrayList<String>()
        val cancelled = CopyOnWriteArrayList<String>()
        val logs = CopyOnWriteArrayList<String>()
        val runningHeadlines = CopyOnWriteArrayList<String>()
        val runningDetails = CopyOnWriteArrayList<String>()

        override suspend fun markRunning(taskId: String, headline: String, detail: String) {
            runningHeadlines.add(headline)
            runningDetails.add(detail)
        }

        override suspend fun appendAssistant(taskId: String, content: String) {
            completed.add(content)
        }

        override suspend fun logSystem(message: String) {
            logs.add(message)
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
        ): ConfirmationRequest = ConfirmationRequest(
            id = "CFM-X",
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
            status = ConfirmationStatus.PENDING,
            createdAt = 1L,
        )

        override suspend fun completeTask(taskId: String, summary: String) {
            completed.add(summary)
        }

        override suspend fun failTask(taskId: String, reason: String) {
            failed.add(reason)
        }

        override suspend fun cancelTask(taskId: String, reason: String, source: String) {
            cancelled.add("$taskId|$reason")
        }
    }

    private fun newPipeline(
        screen: UiScreenSnapshot,
        driver: CuaActionDriver,
        ledger: CuaLedgerSink = RecordingLedger(),
        guide: CuaGuideRenderer = NoOpGuide(),
    ): CuaPipelineExecutor {
        val launcher = AppLaunchExecutor(
            resolver = FakeResolver(),
            driver = FakeLaunchDriver(),
            probe = FakeProbe(),
            timeoutMs = 0L,
            pollIntervalMs = 1L,
            sleeper = {},
        )
        return CuaPipelineExecutor(FakeScreenProvider(screen), driver, guide, ledger, launcher)
    }

    private fun newOrchestrator(
        scope: CoroutineScope,
        screen: UiScreenSnapshot,
        driver: CuaActionDriver,
        host: CuaTaskHost,
        pipeline: CuaPipelineExecutor,
        visionFrameProvider: CuaVisionFrameProvider = NoopVisionFrameProvider,
        visionConfig: CuaVisionConfig = CuaVisionConfig(),
        modelClient: CuaRilModelClient = object : CuaRilModelClient {
            override suspend fun generateTurnChunks(
                goal: String,
                maskedTreePrompt: String,
                historyTrace: List<String>,
            ): Result<List<String>> = Result.success(listOf("«read!\"纯文本结果\"»\n"))
        },
        foregroundProvider: (() -> String?)? = null,
        confirmTimeoutMs: Long = CuaTurnOrchestrator.DEFAULT_CONFIRM_RETURN_TIMEOUT_MS,
        confirmPollMs: Long = 10L,
        confirmSettleMs: Long = 10L,
        resolver: PackageResolver = FakeResolver(),
    ): CuaTurnOrchestrator {
        val launcher = AppLaunchExecutor(
            resolver = FakeResolver(),
            driver = FakeLaunchDriver(),
            probe = FakeProbe(),
            timeoutMs = 0L,
            pollIntervalMs = 1L,
            sleeper = {},
        )
        val baseArgsForeground = foregroundProvider
        // 通过默认参数构造器构造（foregroundPackageProvider 为可空函数参数默认 null 时须回退到默认探针，因此仅非 null 时注入）。
        return if (baseArgsForeground != null) {
            CuaTurnOrchestrator(
                screenProvider = FakeScreenProvider(screen),
                guide = NoOpGuide(),
                pipeline = pipeline,
                appLauncher = launcher,
                packageResolver = resolver,
                modelClient = modelClient,
                taskHost = host,
                scope = scope,
                maxTurns = 1,
                accessibilityConnectedProvider = { true },
                visionConfigProvider = { visionConfig },
                visionFrameProvider = visionFrameProvider,
                foregroundPackageProvider = baseArgsForeground,
                confirmationReturnTimeoutMs = confirmTimeoutMs,
                confirmationReturnPollMs = confirmPollMs,
                confirmationReturnSettleMs = confirmSettleMs,
            ).also { it.setMode(ExecutionMode.LIVE) }
        } else {
            CuaTurnOrchestrator(
                screenProvider = FakeScreenProvider(screen),
                guide = NoOpGuide(),
                pipeline = pipeline,
                appLauncher = launcher,
                packageResolver = resolver,
                modelClient = modelClient,
                taskHost = host,
                scope = scope,
                maxTurns = 1,
                accessibilityConnectedProvider = { true },
                visionConfigProvider = { visionConfig },
                visionFrameProvider = visionFrameProvider,
                confirmationReturnTimeoutMs = confirmTimeoutMs,
                confirmationReturnPollMs = confirmPollMs,
                confirmationReturnSettleMs = confirmSettleMs,
            ).also { it.setMode(ExecutionMode.LIVE) }
        }
    }

    private fun issueTapGrant(screen: UiScreenSnapshot, action: RilAction.TapNode): ConfirmationGrant {
        val ctx = RiskContext(
            screen = screen,
            expectedRevision = screen.screenRevision,
            expectedPackageName = screen.normalizedPackage,
            targetNode = screen.nodeById(action.nodeId),
            switchesApp = false,
            mode = ExecutionMode.LIVE,
        )
        return requireNotNull(CuaRiskGate.issueConfirmationGrant(CuaRiskGate.assess(action, ctx), action, ctx, ActionSource.IN_APP))
    }

    // ------------------------------------------------------------------
    // Action 1 / P1-1：通知栏停止画面流置隐私阻断锁
    // ------------------------------------------------------------------

    @Test
    fun `P1-1 notification ACTION_STOP entry sets privacy block and both image providers stay zero-called`() = runBlocking {
        val windowCalls = AtomicInteger(0)
        val windowProvider = object : CuaVisionFrameProvider {
            override suspend fun captureSanitizedFrame(
                plan: AndroidSecureMask.MaskPlan,
                expectedPackageName: String,
            ): VisionCaptureResult {
                windowCalls.incrementAndGet()
                return VisionCaptureResult.Ready(frame540())
            }
        }
        val composite = CompositeVisionFrameProvider(
            accessibilityProvider = windowProvider,
            channelSelector = { CuaVisionCaptureChannel.MEDIA_PROJECTION_STREAM },
            streamActiveChecker = { true },
        )

        // 未置锁时窗口核验帧正常工作（证明测试前置有效）。
        assertTrue(composite.captureSanitizedFrame(densePlan(), "com.demo.target") is VisionCaptureResult.Ready)
        assertEquals(1, windowCalls.get())

        // 调用 ACTION_STOP 分支同款纯策略入口。
        var capturedReason = ""
        handleScreenVisionStreamNotificationStop { reason ->
            capturedReason = reason
            VisionStreamRuntimeRegistry.blockImageEgressForUserRevocation(reason)
        }
        assertEquals(STREAM_NOTIFICATION_STOP_REASON, capturedReason)
        assertTrue("通知栏 ACTION_STOP 后必须置隐私阻断", VisionStreamRuntimeRegistry.isImageEgressBlockedByUser())
        assertTrue(VisionStreamRuntimeRegistry.uiStatus.value.imageEgressBlocked)
        assertTrue(capturedReason.contains("纯文本"))

        repeat(3) {
            val r = composite.captureSanitizedFrame(densePlan(), "com.demo.target")
            assertEquals(VisionCaptureResult.Unavailable("image_egress_blocked_by_user"), r)
        }
        assertEquals("置锁后无障碍窗口截图调用必须不再新增（保持 1 次初始对照，后续 0 截图）", 1, windowCalls.get())

        // 仅显式用户 opt-in 解除后恢复。
        VisionStreamRuntimeRegistry.unblockImageEgressByExplicitUserOptIn()
        assertTrue(composite.captureSanitizedFrame(densePlan(), "com.demo.target") is VisionCaptureResult.Ready)
        assertEquals(2, windowCalls.get())
    }

    // ------------------------------------------------------------------
    // Action 2 / P1-2：确认后回目标 App 闭环
    // ------------------------------------------------------------------

    @Test
    fun `P1-2 confirm in XiaoD then return to same target page executes real click once without cancelTask`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val screen = targetScreen()
            val action = RilAction.TapNode(1)
            val grant = issueTapGrant(screen, action)
            val driver = NoOpDriver()
            val ledger = RecordingLedger()
            val host = RecordingHost()
            val pipeline = newPipeline(screen, driver, ledger)
            val fgCalls = AtomicInteger(0)
            val orch = newOrchestrator(
                scope = scope,
                screen = screen,
                driver = driver,
                host = host,
                pipeline = pipeline,
                foregroundProvider = {
                    // 前 2 次轮询前台仍是小 D，第 3 次起用户切回目标 App 同页。
                    if (fgCalls.incrementAndGet() <= 2) "com.xiaod.agent" else "com.demo.target"
                },
                confirmTimeoutMs = 3_000L,
                confirmPollMs = 15L,
                confirmSettleMs = 10L,
            )
            val pending = CuaConfirmationRegistry.Pending(
                action = action,
                grant = grant,
                expectedPackageName = "com.demo.target",
                taskId = "T-R1-POS",
                stepId = "S1",
                mode = ExecutionMode.LIVE,
            )
            withTimeout(5_000L) { orch.runConfirmedContinuation("T-R1-POS", "CFM-POS", pending, ActionSource.IN_APP).join() }

            assertEquals("同页切回目标 App 后必须真实点击执行恰好 1 次", 1, driver.clicks.get())
            assertTrue(grant.isConsumed)
            assertTrue("台账必须 SUCCEEDED 完结", ledger.events.any { it.startsWith("SUCCEEDED:") })
            assertTrue("不得误取消任务（cancelTask 次数=0）", host.cancelled.isEmpty())
            assertTrue("不得误报执行失败", host.failed.isEmpty())
            assertTrue(host.completed.any { it.contains("已完成你手动确认") })
            assertTrue(host.runningHeadlines.contains("已批准 · 等待你切回目标应用"))
            assertTrue(host.runningDetails.any { it.contains("10") || it.contains("秒内") })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `P1-2 confirm timeout without returning to target app runs zero gestures and completes neutrally`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val screen = targetScreen()
            val action = RilAction.TapNode(1)
            val grant = issueTapGrant(screen, action)
            val driver = NoOpDriver()
            val ledger = RecordingLedger()
            val host = RecordingHost()
            val pipeline = newPipeline(screen, driver, ledger)
            val orch = newOrchestrator(
                scope = scope,
                screen = screen,
                driver = driver,
                host = host,
                pipeline = pipeline,
                foregroundProvider = { "com.xiaod.agent" },
                confirmTimeoutMs = 120L,
                confirmPollMs = 20L,
                confirmSettleMs = 10L,
            )
            val pending = CuaConfirmationRegistry.Pending(
                action = action,
                grant = grant,
                expectedPackageName = "com.demo.target",
                taskId = "T-R1-TIMEOUT",
                stepId = "S1",
                mode = ExecutionMode.LIVE,
            )
            withTimeout(5_000L) { orch.runConfirmedContinuation("T-R1-TIMEOUT", "CFM-TO", pending, ActionSource.IN_APP).join() }

            assertEquals("超时未切回目标 App 时手势必须为 0", 0, driver.totalGestures.get())
            assertFalse("超时作废不得预烧一次性 grant", grant.isConsumed)
            assertTrue("超时不得预留执行台账", ledger.events.isEmpty())
            assertTrue("超时不得 cancelTask 误杀任务", host.cancelled.isEmpty())
            assertTrue(host.failed.isEmpty())
            assertEquals(1, host.completed.size)
            assertTrue(host.completed.single().contains("未在"))
            assertTrue(host.completed.single().contains("执行数 0"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `P1-2 cross-page target change after returning to target app safely voids with zero gestures and zero cancelTask`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val screenAtGrant = targetScreen()
            val action = RilAction.TapNode(1)
            val grant = issueTapGrant(screenAtGrant, action)
            // 确认后用户切回了同包目标 App，但页面已跳成无原目标按钮的另一页。
            val jumpedScreen = targetScreen(
                nodes = listOf(UiNodeItem(id = 7, text = "另一个页面按钮", clickable = true, bounds = IntBounds(20, 600, 260, 680))),
                rev = 99L,
            )
            val driver = NoOpDriver()
            val ledger = RecordingLedger()
            val host = RecordingHost()
            val pipeline = newPipeline(jumpedScreen, driver, ledger)
            val fgCalls = AtomicInteger(0)
            val orch = newOrchestrator(
                scope = scope,
                screen = jumpedScreen,
                driver = driver,
                host = host,
                pipeline = pipeline,
                foregroundProvider = {
                    if (fgCalls.incrementAndGet() <= 1) "com.xiaod.agent" else "com.demo.target"
                },
                confirmTimeoutMs = 3_000L,
                confirmPollMs = 10L,
                confirmSettleMs = 5L,
            )
            val pending = CuaConfirmationRegistry.Pending(
                action = action,
                grant = grant,
                expectedPackageName = "com.demo.target",
                taskId = "T-R1-CROSS",
                stepId = "S1",
                mode = ExecutionMode.LIVE,
            )
            withTimeout(5_000L) { orch.runConfirmedContinuation("T-R1-CROSS", "CFM-CR", pending, ActionSource.IN_APP).join() }

            assertEquals("跨页作废真实手势必须为 0", 0, driver.totalGestures.get())
            assertFalse(grant.isConsumed)
            assertTrue(ledger.events.isEmpty())
            assertTrue("跨页作废不调用 cancelTask（handleConfirmedOutcome 直接调用分支另行保持原样）", host.cancelled.isEmpty())
            assertTrue(host.failed.isEmpty())
            assertEquals(1, host.completed.size)
            assertTrue(host.completed.single().contains("本次动作已安全作废未执行（执行数 0）"))
            assertTrue("系统日志应如实记录 stale: reason", host.logs.any { it.contains("stale:target_node_changed") })
        } finally {
            scope.cancel()
        }
    }

    // ------------------------------------------------------------------
    // Action 3 / P1-3：急停后残余手势 = 0
    // ------------------------------------------------------------------

    @Test
    fun `P1-3 multi action R0 turn cancelled during first gesture executes zero subsequent driver calls`() = runBlocking {
        val screen = targetScreen()
        val firstGestureDone = java.util.concurrent.CountDownLatch(1)
        val holder = arrayOfNulls<Job>(1)
        val driver = object : NoOpDriver() {
            override fun onGesture() {
                if (scrolls.get() == 1) {
                    // 首个滚动刚打出，外部急停 job.cancel()（模拟 CUA 急停协程取消）。
                    holder[0]?.cancel()
                    firstGestureDone.countDown()
                }
            }
        }
        val pipeline = newPipeline(screen, driver)
        val job = Job()
        holder[0] = job
        val scope = CoroutineScope(job + Dispatchers.Default)
        val actions = listOf(
            RilAction.Scroll(ScrollDirection.DOWN, 0.5f),
            RilAction.Scroll(ScrollDirection.DOWN, 0.5f),
            RilAction.Back,
        )
        val runJob = scope.launch {
            try {
                pipeline.executeTurn(actions, ExecutionMode.LIVE, "com.demo.target")
            } catch (ce: CancellationException) {
                throw ce
            }
        }
        runJob.join()
        assertTrue(firstGestureDone.await(1L, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals("急停取消后只允许首个在途手势，后续滚动/返回必须全部拦截为 0", 1, driver.totalGestures.get())
        assertEquals(1, driver.scrolls.get())
        assertEquals(0, driver.backs.get())
        scope.cancel()
    }

    @Test
    fun `P1-3 CuaRuntimeBridge throws CE after non suspending hook returns true when job cancelled in hook`() = runBlocking {
        val bridge = CuaRuntimeBridge(
            postActionStabilityHook = StreamPostActionStabilityHook { _, _ ->
                // 钩子内部非挂起取消当前子协程 Job 并立即返回 true（复现静态页 0ms 直通窗口）。
                kotlinx.coroutines.currentCoroutineContext()[Job]?.cancel()
                true
            },
        )
        val parent = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val caughtCeInChild = java.util.concurrent.atomic.AtomicBoolean(false)
        val child = parent.launch {
            try {
                bridge.awaitWindowStability(quietWindowMs = 350L, maxWaitMs = 1_400L)
            } catch (ce: CancellationException) {
                caughtCeInChild.set(true)
            }
        }
        child.join()
        assertTrue("钩子非挂起返回 true 后必须立即 ensureActive 抛出 CancellationException", caughtCeInChild.get())
        assertTrue(child.isCancelled)
        parent.cancel()
    }

    @Test
    fun `P2-5 CuaRuntimeBridge forwards quietWindowMs 350 and maxWaitMs 1400 to hook`() = runBlocking {
        val seen = ArrayList<Pair<Long, Long>>()
        val bridge = CuaRuntimeBridge(
            postActionStabilityHook = StreamPostActionStabilityHook { quietMs, maxMs ->
                seen.add(quietMs to maxMs)
                true
            },
        )
        bridge.awaitWindowStability(quietWindowMs = 350L, maxWaitMs = 1_400L)
        bridge.awaitWindowStability(quietWindowMs = 450L, maxWaitMs = 2_000L) // 非默认窗口不接管
        assertEquals(listOf(350L to 1_400L), seen)
    }

    // ------------------------------------------------------------------
    // P2-1：隐私阻断在途 TOCTOU（出口复核 + epoch 复核 + HTTP 前闸口）
    // ------------------------------------------------------------------

    @Test
    fun `P2-1 Composite discards Ready frame if user blocks image egress during window capture`() = runBlocking {
        val windowProvider = object : CuaVisionFrameProvider {
            override suspend fun captureSanitizedFrame(
                plan: AndroidSecureMask.MaskPlan,
                expectedPackageName: String,
            ): VisionCaptureResult {
                // 截屏在途期间用户点了停止共享 / 系统 onStop。
                VisionStreamRuntimeRegistry.blockImageEgressForUserRevocation("在途截屏时停止共享")
                return VisionCaptureResult.Ready(frame540())
            }
        }
        val composite = CompositeVisionFrameProvider(
            accessibilityProvider = windowProvider,
            channelSelector = { CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW },
        )
        val result = composite.captureSanitizedFrame(densePlan(), "com.demo.target")
        assertEquals("截屏返回 Ready 但出口复核发现已置锁，必须弃帧返回 Unavailable", VisionCaptureResult.Unavailable("image_egress_blocked_by_user"), result)
    }

    @Test
    fun `P2-1 orchestrator drops captured frame before HTTP when epoch changes during prompt build`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val screen = targetScreen()
            val windowReady = CountingVisionProvider { VisionCaptureResult.Ready(frame540()) }
            val seenFrames = CopyOnWriteArrayList<SanitizedVisionFrame?>()
            val modelClient = object : CuaRilModelClient {
                override suspend fun generateTurnChunks(
                    goal: String,
                    maskedTreePrompt: String,
                    historyTrace: List<String>,
                ): Result<List<String>> = Result.success(listOf("«read!\"完成\"»\n"))

                override suspend fun generateTurnChunks(
                    goal: String,
                    maskedTreePrompt: String,
                    historyTrace: List<String>,
                    visionFrame: SanitizedVisionFrame?,
                ): Result<CuaRilTurnOutput> {
                    seenFrames.add(visionFrame)
                    return Result.success(CuaRilTurnOutput(listOf("«read!\"收到\"»\n"), usedVision = false))
                }
            }
            val blockOnce = AtomicBoolean(true)
            val resolver = FakeResolver(
                onInstalledApps = {
                    if (blockOnce.compareAndSet(true, false)) {
                        VisionStreamRuntimeRegistry.blockImageEgressForUserRevocation("组 prompt 期间停止共享")
                    }
                },
            )
            val driver = NoOpDriver()
            val host = RecordingHost()
            val pipeline = newPipeline(screen, driver)
            val orch = newOrchestrator(
                scope = scope,
                screen = screen,
                driver = driver,
                host = host,
                pipeline = pipeline,
                visionFrameProvider = windowReady,
                visionConfig = usableVisionConfig(channel = CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW),
                modelClient = modelClient,
                resolver = resolver,
            )
            orch.startTurnLoop("T-EPOCH-DROP", "读一下屏幕").join()

            assertTrue("截屏本身已调用一次", windowReady.calls.get() >= 1)
            assertEquals(1, seenFrames.size)
            assertNull("epoch 变化后模型收到的 visionFrame 必须为 null（纯文本树）", seenFrames.single())
            assertTrue(orch.lastSnapshotSummary.value.contains("纯树（已停共享）"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `P2-1 VisionCuaRilClient blocks image HTTP request after privacy lock while control case sends image`() = runBlocking {
        class RecordingHttpClient : DeepSeekClient(serviceLabel = "test-vision") {
            val imageParts = AtomicInteger(0)
            val calls = AtomicInteger(0)
            override suspend fun chat(
                config: DeepSeekConfig,
                request: DeepSeekRequest,
                totalTimeoutMs: Long,
            ): DeepSeekResponse {
                calls.incrementAndGet()
                val imgs = request.messages.sumOf { msg ->
                    msg.contentParts.orEmpty().count { it is LlmContentPart.ImageDataUrl }
                }
                imageParts.addAndGet(imgs)
                return DeepSeekResponse(
                    content = "«tap@500,600»",
                    toolCalls = emptyList(),
                    usage = DeepSeekUsage(),
                    finishReason = "stop",
                )
            }
        }
        val http = RecordingHttpClient()
        val client = VisionCuaRilClient(client = http, visionConfigProvider = { usableVisionConfig() })

        // 对照组：未置锁时正常发起 1 次带图 HTTP 请求（证明假网关能抓到图）。
        val okRes = client.generateTurnChunks("goal", "tree", emptyList(), frame540())
        assertTrue(okRes.isSuccess)
        assertEquals(1, http.calls.get())
        assertEquals(1, http.imageParts.get())

        // 置锁后：HTTP 调用次数与图像部件数都不再增加。
        VisionStreamRuntimeRegistry.blockImageEgressForUserRevocation("HTTP 前停止共享")
        val blockedRes = client.generateTurnChunks("goal", "tree", emptyList(), frame540())
        assertTrue(blockedRes.isFailure)
        assertEquals(1, http.calls.get())
        assertEquals(1, http.imageParts.get())
    }

    // ------------------------------------------------------------------
    // P2-2：阻断持久化 + 进程重创建模拟
    // ------------------------------------------------------------------

    @Test
    fun `P2-2 image egress block survives simulated process restart via persistence and only clears on explicit opt-in`() = runBlocking {
        val store = HashMap<String, Any?>()
        val loader: () -> Pair<Boolean, String?>? = {
            (store["blocked"] as? Boolean ?: false) to (store["reason"] as? String)
        }
        val writer: (Boolean, String?) -> Unit = { b, r ->
            store["blocked"] = b
            store["reason"] = r
        }
        try {
            VisionStreamRuntimeRegistry.attachBlockPersistence(loader, writer)
            VisionStreamRuntimeRegistry.blockImageEgressForUserRevocation("用户停止画面流（持久化测试）")
            assertEquals(true, store["blocked"])
            assertTrue(VisionStreamRuntimeRegistry.isImageEgressBlockedByUser())

            // 模拟进程被杀：清空全部内存态与回调（新进程启动前内存锁必然复位 false）。
            VisionStreamRuntimeRegistry.resetForTests()
            assertFalse("新进程未绑定持久化前内存初值为 false", VisionStreamRuntimeRegistry.isImageEgressBlockedByUser())

            // 新进程启动绑定持久化后 → 阻断恢复。
            VisionStreamRuntimeRegistry.attachBlockPersistence(loader, writer)
            assertTrue("进程重创建后持久化阻断必须恢复生效", VisionStreamRuntimeRegistry.isImageEgressBlockedByUser())

            val windowCalls = AtomicInteger(0)
            val composite = CompositeVisionFrameProvider(
                accessibilityProvider = CountingVisionProvider {
                    windowCalls.incrementAndGet()
                    VisionCaptureResult.Ready(frame540())
                },
                channelSelector = { CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW },
            )
            assertEquals(
                VisionCaptureResult.Unavailable("image_egress_blocked_by_user"),
                composite.captureSanitizedFrame(densePlan(), "com.demo.target"),
            )
            assertEquals(0, windowCalls.get())

            // 仅显式 opt-in 清除持久化标志。
            VisionStreamRuntimeRegistry.unblockImageEgressByExplicitUserOptIn()
            assertEquals(false, store["blocked"])
            assertTrue(composite.captureSanitizedFrame(densePlan(), "com.demo.target") is VisionCaptureResult.Ready)
            assertEquals(1, windowCalls.get())
        } finally {
            VisionStreamRuntimeRegistry.resetForTests()
        }
    }

    // ------------------------------------------------------------------
    // P2-4：sessionActive 与 running 分离
    // ------------------------------------------------------------------

    @Test
    fun `P2-4 sessionActive stays true when content hidden pauses intake and clears on session release`() {
        class DummyHandle : CuaStreamRuntimeHandle {
            var alive = true
            override fun isStreamSessionActive(): Boolean = alive
            override fun latestStreamFrameMeta(): StreamFrameMeta? = StreamFrameMeta(1L, 1L, 1L)
            override fun clearStreamFramesNow(reason: String) = Unit
            override fun stopStreamAndReleaseProjection(reason: String) {
                alive = false
            }
        }
        val handle = DummyHandle()
        VisionStreamRuntimeRegistry.registerActive(handle, 200L, "running")
        assertTrue(VisionStreamRuntimeRegistry.uiStatus.value.running)
        assertTrue(VisionStreamRuntimeRegistry.uiStatus.value.sessionActive)

        // 模拟 onCapturedContentVisibilityChanged(false)：running=false 但 sessionActive=true → UI 停止按钮常显。
        VisionStreamRuntimeRegistry.publishStatus(
            message = "共享画面暂时不可见，已暂停本机取帧",
            running = false,
            sessionActive = true,
        )
        assertFalse(VisionStreamRuntimeRegistry.uiStatus.value.running)
        assertTrue("暂停取帧时会话仍存活，sessionActive 必须为 true", VisionStreamRuntimeRegistry.uiStatus.value.sessionActive)

        VisionStreamRuntimeRegistry.stopStreamAndReleaseProjection("用户彻底停止")
        assertFalse(VisionStreamRuntimeRegistry.uiStatus.value.running)
        assertFalse(VisionStreamRuntimeRegistry.uiStatus.value.sessionActive)
        assertFalse(handle.alive)
    }

    // ------------------------------------------------------------------
    // P2-6 + P3-06：通知接收器策略闸（正负控齐备）
    // ------------------------------------------------------------------

    @Test
    fun `P2-6 TaskActionReceiver gate rejects all CONFIRM intents including formerly valid short cards but allows REJECT and CANCEL`() {
        val shortCard = ConfirmationRequest(
            id = "C1",
            taskId = "T1",
            stepId = "S1",
            actionId = "A1",
            title = "外部操作",
            actionSummary = "外部动作：send_message · 向「妈妈」执行「今晚吃饭」",
            detail = "详情",
            actionType = ConfirmationActionType.SEND_MESSAGE,
            actionTarget = "妈妈",
            actionContent = "今晚吃饭",
            actionFingerprint = "fp1",
            status = ConfirmationStatus.PENDING,
            createdAt = 1L,
        )
        assertFalse(isNotificationInlineConfirmSafe(shortCard, shortCard.actionSummary, false))
        assertFalse(
            TaskActionReceiver.decideNotificationActionGate(
                TaskAction.CONFIRM, false, "T1", "C1", "fp1", shortCard,
            ).allowed,
        )
        assertFalse(
            TaskActionReceiver.decideNotificationActionGate(
                TaskAction.CONFIRM, false, "T1", "WRONG-ID", "fp1", shortCard,
            ).allowed,
        )
        assertFalse(
            TaskActionReceiver.decideNotificationActionGate(
                TaskAction.CONFIRM, true, "T1", "C1", "fp1", shortCard,
            ).allowed,
        )
        // 正控：REJECT 与锁屏下 CANCEL 均放行（证明不是「所有分支恒 false」的假测试）。
        assertTrue(
            TaskActionReceiver.decideNotificationActionGate(
                TaskAction.REJECT, false, "T1", "C1", "fp1", shortCard,
            ).allowed,
        )
        assertTrue(
            TaskActionReceiver.decideNotificationActionGate(
                TaskAction.CANCEL, true, "T1", "", null, null,
            ).allowed,
        )
    }

    // ------------------------------------------------------------------
    // P2-8：外部动作参数非空/长度/null 与精确 actionType 白名单
    // ------------------------------------------------------------------

    @Test
    fun `P2-8 external action decoder rejects blank overlength and null values and exact actionType whitelist`() {
        assertNull(DeepSeekToolPolicy.decodeExternalActionArgs(JSONObject()))
        assertNull(DeepSeekToolPolicy.decodeExternalActionArgs(JSONObject().put("action", "").put("target", "妈妈")))
        assertNull(DeepSeekToolPolicy.decodeExternalActionArgs(JSONObject().put("action", "  ").put("target", "妈妈")))
        assertNull(DeepSeekToolPolicy.decodeExternalActionArgs(JSONObject().put("action", "send_message").put("target", "  ")))
        assertNull(
            DeepSeekToolPolicy.decodeExternalActionArgs(
                JSONObject().put("action", "a".repeat(65)).put("target", "妈妈"),
            ),
        )
        assertNull(
            DeepSeekToolPolicy.decodeExternalActionArgs(
                JSONObject().put("action", "send_message").put("target", "目".repeat(201)),
            ),
        )
        assertNull(
            DeepSeekToolPolicy.decodeExternalActionArgs(
                JSONObject().put("action", "send_message").put("target", "妈妈").put("content", "字".repeat(2_001)),
            ),
        )
        assertNull(
            DeepSeekToolPolicy.decodeExternalActionArgs(
                JSONObject().put("action", "send_message").put("target", "妈妈").put("reason", "因".repeat(501)),
            ),
        )
        assertNull(
            DeepSeekToolPolicy.decodeExternalActionArgs(
                JSONObject().put("action", "send_message").put("target", "妈妈").put("reason", JSONObject.NULL),
            ),
        )
        val validBoundary = DeepSeekToolPolicy.decodeExternalActionArgs(
            JSONObject()
                .put("action", "a".repeat(64))
                .put("target", "目".repeat(200))
                .put("content", "字".repeat(2_000))
                .put("reason", "因".repeat(500)),
        )
        assertNotNull("恰好达上限的合法参数必须放行", validBoundary)

        fun typeOf(action: String?) = DeepSeekToolPolicy.actionType(
            if (action == null) JSONObject().put("action", JSONObject.NULL) else JSONObject().put("action", action),
        )
        assertEquals(ConfirmationActionType.OPEN_APP, typeOf("open_app"))
        assertEquals(ConfirmationActionType.OPEN_APP, typeOf("launch_app"))
        assertEquals(ConfirmationActionType.SEND_MESSAGE, typeOf("send_message"))
        assertEquals(ConfirmationActionType.SEND_MESSAGE, typeOf("reply_message"))
        assertEquals(ConfirmationActionType.EXTERNAL_ACTION, typeOf("reopen_ticket"))
        assertEquals(ConfirmationActionType.EXTERNAL_ACTION, typeOf("send_report"))
        assertEquals(ConfirmationActionType.EXTERNAL_ACTION, typeOf("message_digest"))
        assertEquals(ConfirmationActionType.EXTERNAL_ACTION, typeOf("reopen"))
        assertEquals(ConfirmationActionType.EXTERNAL_ACTION, typeOf(null))
    }

    // ------------------------------------------------------------------
    // P2-9：东财 %/金额分离与跨卡几何防误认（两条产品官复现样本）
    // ------------------------------------------------------------------

    @Test
    fun `P2-9 percent ratio before amount is never read as money and wide label does not claim neighbor card`() {
        val pkg = EastmoneyReadOnlyAdvisor.TARGET_PACKAGE
        // 样本 1：`%` 比例节点排在金额前面 → 必须跳过 `%` 取到后面的真实金额；若只有 `%` 则 HandBack 而非读出百分比。
        val pctFirstNodes = listOf(
            UiNodeItem(id = 1, text = "今日盈亏", bounds = IntBounds(0, 100, 240, 140)),
            UiNodeItem(id = 2, text = "+2.35%", bounds = IntBounds(0, 150, 240, 180)),
            UiNodeItem(id = 3, text = "+1,200.00", bounds = IntBounds(0, 190, 240, 230)),
        )
        val screen1 = UiScreenSnapshot(packageName = pkg, screenRevision = ScreenRevision(1L), nodes = pctFirstNodes, windowTitle = "持仓", screenWidth = 1_080, screenHeight = 2_400)
        val advice1 = EastmoneyReadOnlyAdvisor.advise(screen1, screen1.screenRevision, false)
        assertTrue("百分比排前时应找到后面的真实金额，实际=$advice1", advice1 is EastmoneyReadOnlyAdvisor.Advice.Readout)
        val entry1 = (advice1 as EastmoneyReadOnlyAdvisor.Advice.Readout).entries.single()
        assertEquals("+1,200.00", entry1.rawValue)

        val onlyPct = UiScreenSnapshot(
            packageName = pkg,
            screenRevision = ScreenRevision(2L),
            nodes = listOf(pctFirstNodes[0], pctFirstNodes[1]),
            windowTitle = "持仓",
            screenWidth = 1_080,
            screenHeight = 2_400,
        )
        assertTrue(EastmoneyReadOnlyAdvisor.advise(onlyPct, onlyPct.screenRevision, false) is EastmoneyReadOnlyAdvisor.Advice.HandBack)

        // 样本 2：宽标签 w=400 与右邻「今日涨幅」标签纵向仅重叠 2px，右邻金额或百分比不得被跨卡认领。
        val neighborLabel = UiNodeItem(id = 2, text = "今日涨幅", bounds = IntBounds(440, 48, 640, 98))
        val wideLabelOnlyNeighborMoney = UiScreenSnapshot(
            packageName = pkg,
            screenRevision = ScreenRevision(3L),
            nodes = listOf(
                UiNodeItem(id = 1, text = "今日盈亏", bounds = IntBounds(0, 0, 400, 50)),
                neighborLabel,
                UiNodeItem(id = 3, text = "+888.00", bounds = IntBounds(460, 48, 660, 98)),
            ),
            windowTitle = "持仓",
            screenWidth = 1_080,
            screenHeight = 2_400,
        )
        assertTrue(
            "宽标签不得跨认领右邻卡的金额数值",
            EastmoneyReadOnlyAdvisor.advise(wideLabelOnlyNeighborMoney, ScreenRevision(3L), false)
                is EastmoneyReadOnlyAdvisor.Advice.HandBack,
        )

        // 宽标签有自己正下方的真金额时，正确读出本列金额而非邻列 +2.35%。
        val withOwnMoney = UiScreenSnapshot(
            packageName = pkg,
            screenRevision = ScreenRevision(4L),
            nodes = listOf(
                UiNodeItem(id = 1, text = "今日盈亏", bounds = IntBounds(0, 0, 400, 50)),
                neighborLabel,
                UiNodeItem(id = 3, text = "+2.35%", bounds = IntBounds(460, 48, 660, 98)),
                UiNodeItem(id = 4, text = "-66.20", bounds = IntBounds(0, 60, 220, 95)),
            ),
            windowTitle = "持仓",
            screenWidth = 1_080,
            screenHeight = 2_400,
        )
        val advice2 = EastmoneyReadOnlyAdvisor.advise(withOwnMoney, ScreenRevision(4L), false)
        assertTrue(advice2 is EastmoneyReadOnlyAdvisor.Advice.Readout)
        assertEquals("-66.20", (advice2 as EastmoneyReadOnlyAdvisor.Advice.Readout).entries.single().rawValue)
    }

    // ------------------------------------------------------------------
    // P3-01：ToolRoundBudgetTracker 真 LRU 且不淘汰当前任务
    // ------------------------------------------------------------------

    @Test
    fun `P3-01 tool round budget tracker uses true access-order LRU and never evicts current task`() {
        val tracker = ToolRoundBudgetTracker(maxTrackedTasks = 4)
        tracker.countForTaskTurn("T1", 1L, 5)
        tracker.countForTaskTurn("T2", 1L, 2)
        tracker.countForTaskTurn("T3", 1L, 3)
        tracker.countForTaskTurn("T4", 1L, 4)
        // 访问 T1 刷新为最近使用（真 LRU 行为），随后插入 T5 应淘汰最久未使用的 T2 而非插入最早的 T1。
        assertEquals(5, tracker.countForTaskTurn("T1", 1L, 1))
        tracker.countForTaskTurn("T5", 1L, 1)
        assertEquals("T1 刚被访问不应被淘汰，计数保持 5", 5, tracker.countForTaskTurn("T1", 1L, 1))

        val t2Tracker = ToolRoundBudgetTracker(maxTrackedTasks = 4)
        t2Tracker.countForTaskTurn("T1", 1L, 5)
        t2Tracker.countForTaskTurn("T2", 1L, 7) // T2 原计数为 7
        t2Tracker.countForTaskTurn("T3", 1L, 3)
        t2Tracker.countForTaskTurn("T4", 1L, 4)
        t2Tracker.countForTaskTurn("T1", 1L, 1) // 访问 T1 使其成为最近使用
        t2Tracker.countForTaskTurn("T5", 1L, 1) // 插入第 5 项，应淘汰最久未使用的 T2
        // 用同一用户锚点 seq=1、较小 activeWindowCount=3 重查 T2：若未淘汰会 maxOf(7,3)=7，被淘汰则以新条目返回 3。
        assertEquals(
            "必须真实淘汰最久未访问的 T2（若删掉淘汰循环此断言会失败）",
            3,
            t2Tracker.countForTaskTurn("T2", newestUserSeqInWindow = 1L, activeWindowCount = 3),
        )

        val singleSlot = ToolRoundBudgetTracker(maxTrackedTasks = 1)
        assertEquals(6, singleSlot.countForTaskTurn("ONLY", 1L, 6))
        assertEquals(6, singleSlot.countForTaskTurn("ONLY", 1L, 2))
    }

    // ------------------------------------------------------------------
    // P3-20：脱敏线性扫描器残余空格/Tab/NUL/编码前缀变体
    // ------------------------------------------------------------------

    @Test
    fun `P3-20 sanitizer strips space tab NUL separated base64 remnants and partial percent-encoded prefixes`() {
        val key = "k-test-secret-123"
        val httpClient = DeepSeekClient(serviceLabel = "unit-test")
        val groupA = "A".repeat(64)
        val groupB = "B".repeat(120)

        for (sep in listOf(" ", "\t", "\u0000")) {
            val raw = "data:image/png;base64,$groupA$sep$groupB!END"
            val out = httpClient.sanitizeMessage(raw, key)
            assertFalse("空格/Tab/NUL 分隔后的 base64 残段必须洗净: ${out.take(80)}", out.contains("B".repeat(24)))
            assertTrue(out.endsWith("!END"))
        }

        // SPACE_B64：form-urldecode 把 `+` 解码成空格后的 4 组 64 字符 base64。
        val base58 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz012345"
        assertEquals(58, base58.length)
        val base60 = base58 + "XY"
        val fourGroups = (1..4).map { "$base60${it}${it}${it}${it}" }
        fourGroups.forEach { assertEquals(64, it.length) }
        val joined = fourGroups.joinToString(" ")
        val spaceOut = httpClient.sanitizeMessage("echo data:image/png;base64,$joined == tail", key).take(240)
        for (g in fourGroups) {
            assertFalse("空格分隔的整组 base64 不得残留", spaceOut.contains(g.take(32)))
        }

        val b64Body = "QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVo0NTY3ODkw".repeat(4)
        val prefixVariants = listOf(
            "data:image/png;base64,",
            "data:image%2Fpng;base64,",
            "data%3Aimage/png;base64,",
            "%64ata:image/png;base64,",
            "data:image\\/png;base64,",
            "data:image/ png;base64,",
        )
        for (prefix in prefixVariants) {
            val out = httpClient.sanitizeMessage("err $prefix$b64Body!END", key)
            assertTrue("前缀变体 $prefix 应被识别并洗净", out.startsWith("err [REDACTED_IMAGE_DATA]"))
            assertTrue(out.endsWith("!END"))
            assertFalse(out.contains("QUJDREVGR0hJ"))
        }

        // R2 P3-06：空行 \n\n 后接长 base64 残段（≥24 token）也纳入区间洗净；而空行后短英文 `tail`（<24）仍保留。
        val blankLineB64 = "data:image/png;base64,${"A".repeat(64)}\n\n${"B".repeat(120)}!END"
        val blankOut = httpClient.sanitizeMessage(blankLineB64, key)
        assertTrue(blankOut.endsWith("!END"))
        assertFalse("空行后的长 base64 残段必须洗净", blankOut.contains("B".repeat(24)))
        assertEquals("[REDACTED_IMAGE_DATA]\n\ntail", httpClient.sanitizeMessage("data:image/png;base64,${"A".repeat(64)}\n\ntail", key))

        // E5 普通说明文本没有 `;base64,` 载荷段 → 原样保留不误洗；短尾词 `tail` 也不误吞。
        val benign = "parameter data%3Aimage%2Fpng is invalid here"
        assertEquals(benign, httpClient.sanitizeMessage(benign, key))
        assertEquals("bad [REDACTED_IMAGE_DATA] tail", httpClient.sanitizeMessage("bad data:image/png;base64,$b64Body tail", key))
    }

    // ------------------------------------------------------------------
    // P2-3 / P2-4 UI 显隐与文案纯策略（设置页/抽屉共用同一 VisionStreamUiPolicy）
    // ------------------------------------------------------------------

    @Test
    fun `P2-3 and P2-4 VisionStreamUiPolicy keeps blocked card and recover entry visible and stop button visible when paused`() {
        // P2-3 复现场景：拒绝授权后 channel 被回写为 ACCESSIBILITY_WINDOW 且 running=false，仅 imageEgressBlocked=true。
        val showBlockedCard = com.xiaod.agent.ui.VisionStreamUiPolicy.shouldShowCard(
            channel = CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW,
            sessionActive = false,
            imageEgressBlocked = true,
        )
        assertTrue("拒绝授权置阻断后，即便通道已回窗口且流未运行，状态卡也必须显示", showBlockedCard)
        assertTrue(com.xiaod.agent.ui.VisionStreamUiPolicy.showRecoverWindowButton(true))
        val blockedText = com.xiaod.agent.ui.VisionStreamUiPolicy.statusMessage(
            sessionActive = false,
            running = false,
            imageEgressBlocked = true,
            rawMessage = "未授予屏幕录制权限",
        )
        assertTrue(blockedText.contains("已暂停一切截图外发"))
        assertTrue(blockedText.contains("恢复窗口级视觉"))

        // 普通窗口通道未阻断：状态卡隐藏（基线简洁界面不变）。
        assertFalse(
            com.xiaod.agent.ui.VisionStreamUiPolicy.shouldShowCard(
                channel = CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW,
                sessionActive = false,
                imageEgressBlocked = false,
            ),
        )

        // P2-4 共享画面暂不可见：sessionActive=true、running=false → 仍显示「停止画面流」而不显示「开启授权」。
        assertTrue(
            com.xiaod.agent.ui.VisionStreamUiPolicy.shouldShowCard(
                channel = CuaVisionCaptureChannel.MEDIA_PROJECTION_STREAM,
                sessionActive = true,
                imageEgressBlocked = false,
            ),
        )
        assertTrue(com.xiaod.agent.ui.VisionStreamUiPolicy.showStopButton(true))
        assertFalse(com.xiaod.agent.ui.VisionStreamUiPolicy.showAuthButton(true))
        // P3-17：阻断态未存活会话时不叠放第二枚「开启授权」主按钮；解除阻断且会话停止后才显示授权按钮。
        assertFalse(com.xiaod.agent.ui.VisionStreamUiPolicy.showAuthButton(false, imageEgressBlocked = true))
        assertTrue(com.xiaod.agent.ui.VisionStreamUiPolicy.showAuthButton(false, imageEgressBlocked = false))
        val pausedText = com.xiaod.agent.ui.VisionStreamUiPolicy.statusMessage(
            sessionActive = true,
            running = false,
            imageEgressBlocked = false,
            rawMessage = "",
        )
        assertTrue(pausedText.contains("共享会话仍在"))
    }

    // ------------------------------------------------------------------
    // R2 Round 2 复审整改新增回归：P2-1 分支策略、P2-2 跨会话回调守卫、等待期急停不复活（P3-03②）
    // ------------------------------------------------------------------

    @Test
    fun `R2 P2-1 resolveUncertainAction branch policy allows abort on non-uncertain ledger and rejects verifiedSucceeded`() {
        fun input(
            verified: Boolean,
            ledger: LedgerStatus?,
            phase: TaskPhase? = TaskPhase.WAITING_CONFIRMATION,
            pending: Boolean = true,
            activeCard: Boolean = true,
            exists: Boolean = true,
            allowSource: Boolean = true,
        ) = RecoveryPlan.UncertainResolutionInput(
            verifiedSucceeded = verified,
            sourceAllowsConfirmation = allowSource,
            taskPhase = phase,
            confirmationExists = exists,
            confirmationIsPending = pending,
            confirmationIsActiveForTask = activeCard,
            ledgerStatus = ledger,
        )

        // 核心修复：台账已 SUCCEEDED / FAILED（非未决），verifiedSucceeded=false → APPLY_ABORT_CANCEL（卡/任务 REJECTED、不改台账、返回 true）。
        for (nonUncertain in listOf(LedgerStatus.SUCCEEDED, LedgerStatus.FAILED)) {
            val abort = RecoveryPlan.decideUncertainResolution(input(verified = false, ledger = nonUncertain))
            assertEquals(RecoveryPlan.UncertainResolutionBranch.APPLY_ABORT_CANCEL, abort)
            assertTrue("中止分支生产 appliedResult 必须为 true", abort.appliedResult)
            assertEquals("中止分支卡片目标状态必须为 REJECTED", ConfirmationStatus.REJECTED, abort.targetCardStatus)
            assertEquals("中止分支任务目标相位必须为 REJECTED", TaskPhase.REJECTED, abort.targetTaskPhase)
            assertFalse("中止分支绝不把原台账标记为成功", abort.markLedgerSucceeded)

            // 负向对照：同一非未决台账，verifiedSucceeded=true 仍必须拒绝返回 false（保留防误标完成红线）。
            val rejectVerified = RecoveryPlan.decideUncertainResolution(input(verified = true, ledger = nonUncertain))
            assertEquals(RecoveryPlan.UncertainResolutionBranch.REJECT_NON_UNCERTAIN_LEDGER, rejectVerified)
            assertFalse(rejectVerified.appliedResult)
        }

        // 无台账时：false 中止成功、true 核实拒绝。
        assertEquals(RecoveryPlan.UncertainResolutionBranch.APPLY_ABORT_CANCEL, RecoveryPlan.decideUncertainResolution(input(false, null)))
        assertEquals(RecoveryPlan.UncertainResolutionBranch.REJECT_NO_LEDGER, RecoveryPlan.decideUncertainResolution(input(true, null)))

        // 原未决台账（STARTED/UNKNOWN）行为保持：核实→SUCCEEDED、中止→REJECTED 均 true。
        for (uncertain in listOf(LedgerStatus.STARTED, LedgerStatus.UNKNOWN)) {
            val ok = RecoveryPlan.decideUncertainResolution(input(true, uncertain))
            assertEquals(RecoveryPlan.UncertainResolutionBranch.APPLY_VERIFIED_SUCCEEDED, ok)
            assertTrue(ok.appliedResult && ok.markLedgerSucceeded)
            assertEquals(ConfirmationStatus.CONFIRMED, ok.targetCardStatus)
            val abortUncertain = RecoveryPlan.decideUncertainResolution(input(false, uncertain))
            assertEquals(RecoveryPlan.UncertainResolutionBranch.APPLY_ABORT_CANCEL, abortUncertain)
            assertTrue(abortUncertain.appliedResult)
        }
        assertEquals(
            RecoveryPlan.UncertainResolutionBranch.APPLY_ABORT_CANCEL,
            RecoveryPlan.decideUncertainResolution(input(false, LedgerStatus.SUCCEEDED, phase = TaskPhase.INTERRUPTED_VERIFYING)),
        )

        // 前置守卫不被中止绕过：非当前卡/非 PENDING/相位不对 即使点中止也拒绝，不会误关别的卡。
        assertEquals(RecoveryPlan.UncertainResolutionBranch.REJECT_CARD_STATE, RecoveryPlan.decideUncertainResolution(input(false, LedgerStatus.SUCCEEDED, pending = false)))
        assertEquals(RecoveryPlan.UncertainResolutionBranch.REJECT_CARD_STATE, RecoveryPlan.decideUncertainResolution(input(false, LedgerStatus.SUCCEEDED, activeCard = false)))
        assertEquals(RecoveryPlan.UncertainResolutionBranch.REJECT_CARD_STATE, RecoveryPlan.decideUncertainResolution(input(false, LedgerStatus.SUCCEEDED, exists = false)))
        assertEquals(RecoveryPlan.UncertainResolutionBranch.REJECT_TASK_PHASE, RecoveryPlan.decideUncertainResolution(input(false, LedgerStatus.SUCCEEDED, phase = TaskPhase.COMPLETED)))
        assertEquals(RecoveryPlan.UncertainResolutionBranch.REJECT_TASK_PHASE, RecoveryPlan.decideUncertainResolution(input(false, LedgerStatus.SUCCEEDED, phase = null)))
        assertEquals(RecoveryPlan.UncertainResolutionBranch.REJECT_SOURCE, RecoveryPlan.decideUncertainResolution(input(true, LedgerStatus.STARTED, allowSource = false)))
    }

    @Test
    fun `R2 P2-2 late onStop from replaced session guard and projection is ignored while new session stays active`() {
        val guardA = ScreenVisionStreamSessionGuard()
        val projA = Any() // 模拟会话 A 的 MediaProjection 实例
        val guardB = ScreenVisionStreamSessionGuard()
        val projB = Any() // 模拟重授权后新会话 B 的 MediaProjection 实例
        // 当前服务字段 holder（模拟 `sessionGuard` / `mediaProjection` 字段引用）
        val currentGuardRef = arrayOf<ScreenVisionStreamSessionGuard>(guardA)
        val currentProjectionRef = arrayOf<Any?>(projA)
        var onStopBlockExecutedCount = 0

        fun deliverProjectionOnStop(expectedGuard: ScreenVisionStreamSessionGuard, expectedProjection: Any): Boolean {
            val currentGuard = currentGuardRef[0]
            if (StreamCallbackIdentityGuard.shouldIgnore(
                    destroyed = false,
                    currentGuard = currentGuard,
                    callbackGuard = expectedGuard,
                    currentProjection = currentProjectionRef[0],
                    callbackProjection = expectedProjection,
                    currentGuardStopped = currentGuard.isTerminalStopped(),
                )
            ) {
                return false
            }
            onStopBlockExecutedCount += 1
            VisionStreamRuntimeRegistry.blockImageEgressForUserRevocation("test onStop from current session")
            return true
        }

        try {
            // 会话 A 活跃时，A 自己的回调身份门禁不误拦（返回 false 代表处理）。
            assertFalse(
                StreamCallbackIdentityGuard.shouldIgnore(false, currentGuardRef[0], guardA, currentProjectionRef[0], projA, guardA.isTerminalStopped()),
            )

            // 模拟重授权 teardownOldSessionForRestart + 新会话 B 启动完成：
            guardA.stop() // 旧会话门卫置 STOPPED（但即便它非 STOPPED，下方引用不等也能拦截）
            currentGuardRef[0] = guardB
            currentProjectionRef[0] = projB
            assertFalse(VisionStreamRuntimeRegistry.isImageEgressBlockedByUser())

            // 核心：会话 A 已排队迟到的 onStop 现在才在 Handler 队列执行 → 必须忽略，不停 B、不置阻断。
            val oldLateOnStopHandled = deliverProjectionOnStop(guardA, projA)
            assertFalse("旧会话迟到 onStop 必须被判为跨会话忽略", oldLateOnStopHandled)
            assertEquals(0, onStopBlockExecutedCount)
            assertFalse("旧回调不得置隐私阻断", VisionStreamRuntimeRegistry.isImageEgressBlockedByUser())
            assertFalse("新会话 guardB 不得被旧回调置 STOPPED", guardB.isTerminalStopped())

            // 即便旧 guard 未 STOPPED（例如旧任务只换了 projection 的极端中途），引用不等仍拦截迟到 resize/onStop。
            val guardSameFresh = ScreenVisionStreamSessionGuard()
            assertTrue(
                "不同 guard 引用必须判跨会话忽略",
                StreamCallbackIdentityGuard.shouldIgnore(false, guardB, guardSameFresh, projB, Any(), false),
            )
            // 同 guard 但不同 projection 实例同样忽略。
            assertTrue(StreamCallbackIdentityGuard.shouldIgnore(false, guardB, guardB, projB, Any(), false))

            // 正控：新会话 B 自己的 onStop 不被守卫误拦，确实执行隐私阻断。
            val currentBOnStopHandled = deliverProjectionOnStop(guardB, projB)
            assertTrue("新会话自己的 onStop 必须正常处理", currentBOnStopHandled)
            assertTrue(VisionStreamRuntimeRegistry.isImageEgressBlockedByUser())
            assertEquals(1, onStopBlockExecutedCount)

            // 终态/销毁后自身守卫仍早退（即便再投递迟到回调也不重复执行）。
            guardB.stop()
            assertTrue(StreamCallbackIdentityGuard.shouldIgnore(false, guardB, guardB, projB, projB, guardB.isTerminalStopped()))
            assertTrue(StreamCallbackIdentityGuard.shouldIgnore(true, guardA, guardA, projA, projA, false))
        } finally {
            VisionStreamRuntimeRegistry.resetForTests()
        }
    }

    @Test
    fun `P3-03 confirm return wait cancelled by stopTask during 10s window runs zero gestures and never writes timeout completion`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val screen = targetScreen()
            val action = RilAction.TapNode(1)
            val grant = issueTapGrant(screen, action)
            val driver = NoOpDriver()
            val ledger = RecordingLedger()
            val host = RecordingHost()
            val pipeline = newPipeline(screen, driver, ledger)
            val orch = newOrchestrator(
                scope = scope,
                screen = screen,
                driver = driver,
                host = host,
                pipeline = pipeline,
                foregroundProvider = { "com.xiaod.agent" },
                confirmTimeoutMs = 2_000L,
                confirmPollMs = 20L,
                confirmSettleMs = 10L,
            )
            val pending = CuaConfirmationRegistry.Pending(
                action = action,
                grant = grant,
                expectedPackageName = "com.demo.target",
                taskId = "T-R1-ABORT-WAIT",
                stepId = "S1",
                mode = ExecutionMode.LIVE,
            )
            val job = orch.runConfirmedContinuation("T-R1-ABORT-WAIT", "CFM-ABORT", pending, ActionSource.IN_APP)
            // 确认已进入 10s 返回等待门后再取消（不依赖固定 Thread.sleep）。
            withTimeout(3_000L) {
                while (!host.runningHeadlines.contains("已批准 · 等待你切回目标应用")) {
                    kotlinx.coroutines.delay(10L)
                }
            }
            orch.stopTask("T-R1-ABORT-WAIT")
            withTimeout(5_000L) { job.join() }

            assertTrue(job.isCancelled)
            assertEquals("等待期急停后真实手势必须为 0", 0, driver.totalGestures.get())
            assertFalse("取消不得预烧 grant", grant.isConsumed)
            assertTrue(ledger.events.isEmpty())
            assertTrue("取消方负责收口，确认续跑超时分支不得复活写 completeTask 覆盖取消", host.completed.isEmpty())
            assertTrue(host.failed.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    // ------------------------------------------------------------------
    // P3-22：权限包模糊子串限定系统前缀
    // ------------------------------------------------------------------

    @Test
    fun `P3-22 permission package matching keeps system packages and rejects unrelated third-party substring names`() {
        assertTrue(CuaVisionFallbackPolicy.isSystemPermissionPackage("com.lbe.security.miui"))
        assertTrue(CuaVisionFallbackPolicy.isSystemPermissionPackage("com.android.permissioncontroller"))
        assertFalse(CuaVisionFallbackPolicy.isSystemPermissionPackage("com.example.game.permissioncontroller.helper"))
    }
}
