package com.xiaod.agent.core.cua

import com.xiaod.agent.core.model.ConfirmationActionType
import com.xiaod.agent.core.model.ConfirmationRequest
import com.xiaod.agent.ui.CuaPhoneControlUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 跨机型动态应用目录、L0 精确/前缀/歧义解析、打开后接动作路由、应用索引 UI 状态与 8s 冷启动常量单测。
 */
class DynamicAppCatalogTest {

    private class FakeResolver(
        private var apps: List<AppTarget> = emptyList(),
        private val extraInstalled: Set<String> = emptySet(),
        private val throwOnList: Boolean = false,
        private val installedByPkg: Boolean = true,
    ) : PackageResolver {
        override fun isInstalled(packageName: String): Boolean =
            if (throwOnList) throw IllegalStateException("visibility denied")
            else installedByPkg && (apps.any { it.packageName == packageName } || packageName in extraInstalled)

        override fun installedLaunchableApps(): List<AppTarget> {
            if (throwOnList) throw IllegalStateException("list denied")
            return apps
        }

        override fun refreshInstalledLaunchableApps(): List<AppTarget> = installedLaunchableApps()
    }

    private class FakeLaunchDriver : AppLaunchDriver {
        var startCount = 0
        val startedPackages = ArrayList<String>()
        override fun hasLaunchIntent(packageName: String): Boolean = true
        override fun start(packageName: String) {
            startCount++
            startedPackages.add(packageName)
        }
    }

    private class FakeProbe(private val pkg: String?) : ForegroundProbe {
        override suspend fun currentPackage(): String? = pkg
    }

    private class FakeDriver : CuaActionDriver {
        var clicks = 0
        override suspend fun click(node: UiNodeItem): CuaDriverResult { clicks++; return CuaDriverResult.Ok }
        override suspend fun tapPoint(x: Int, y: Int): CuaDriverResult = CuaDriverResult.Ok
        override suspend fun scroll(direction: ScrollDirection, amount: Float): CuaDriverResult = CuaDriverResult.Ok
        override suspend fun back(): CuaDriverResult = CuaDriverResult.Ok
        override suspend fun typeText(node: UiNodeItem, text: String): CuaDriverResult = CuaDriverResult.Ok
    }

    private class FakeGuide : CuaGuideRenderer {
        override fun showHighlight(bounds: IntBounds, label: String) = Unit
        override fun clearImmediately() = Unit
    }

    private class FakeLedger : CuaLedgerSink {
        override suspend fun reserve(
            taskId: String, stepId: String, confirmationId: String, actionType: String,
            actionId: String, actionTarget: String, actionContent: String, actionFingerprint: String,
        ): CuaLedgerReservation = CuaLedgerReservation(true, "L1")
        override suspend fun markSucceeded(ledgerId: String, summary: String) = Unit
        override suspend fun markFailed(ledgerId: String, summary: String) = Unit
        override suspend fun markUnknown(ledgerId: String, summary: String) = Unit
    }

    private class FakeModel(private val lines: List<String>) : CuaRilModelClient {
        var calls = 0
        override suspend fun generateTurnChunks(
            goal: String, maskedTreePrompt: String, historyTrace: List<String>,
        ): Result<List<String>> {
            calls++
            return Result.success(lines.map { "$it\n" })
        }
    }

    private class FakeHost : CuaTaskHost {
        val completed = ArrayList<String>()
        val failed = ArrayList<String>()
        val confirmations = ArrayList<ConfirmationRequest>()
        override suspend fun markRunning(taskId: String, headline: String, detail: String) = Unit
        override suspend fun appendAssistant(taskId: String, content: String) = Unit
        override suspend fun logSystem(message: String) = Unit
        override suspend fun requestConfirmation(
            taskId: String, stepId: String?, actionId: String, title: String, actionSummary: String,
            detail: String, actionType: ConfirmationActionType, actionTarget: String,
            actionContent: String, actionFingerprint: String,
        ): ConfirmationRequest = ConfirmationRequest(
            id = "CFM-${confirmations.size + 1}",
            taskId = taskId, stepId = stepId, actionId = actionId, title = title,
            actionSummary = actionSummary, detail = detail, actionType = actionType,
            actionTarget = actionTarget, actionContent = actionContent,
            actionFingerprint = actionFingerprint, createdAt = 1L,
        ).also { confirmations.add(it) }

        override suspend fun completeTask(taskId: String, summary: String) { completed.add(summary) }
        override suspend fun failTask(taskId: String, reason: String) { failed.add(reason) }
        override suspend fun cancelTask(taskId: String, reason: String, source: String) = Unit
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() {
        scope.cancel()
        CuaConfirmationRegistry.clear()
    }

    private val douyin = AppTarget("抖音", "com.ss.android.ugc.aweme")
    private val douyinLite = AppTarget("抖音极速版", "com.ss.android.ugc.aweme.lite")
    private val bili = AppTarget("哔哩哔哩", "tv.danmaku.bili", aliases = listOf("B站", "哔哩哔哩"))
    private val xhs = AppTarget("小红书", "com.xingin.xhs", aliases = listOf("小红薯"))

    private fun screen(pkg: String = "com.demo.home") = UiScreenSnapshot(
        packageName = pkg,
        screenRevision = ScreenRevision(1L),
        nodes = listOf(
            UiNodeItem(id = 1, text = "普通列表", clickable = false, bounds = IntBounds(0, 0, 1000, 1000)),
        ),
        screenWidth = 1080,
        screenHeight = 2400,
    )

    private fun orchestrator(
        resolver: PackageResolver,
        launchDriver: FakeLaunchDriver = FakeLaunchDriver(),
        probePkg: String = "com.ss.android.ugc.aweme",
        model: FakeModel = FakeModel(listOf("«read!\"完成\"»")),
        host: FakeHost = FakeHost(),
        mode: ExecutionMode = ExecutionMode.LIVE,
    ): Pair<CuaTurnOrchestrator, FakeHost> {
        val screens = object : CuaScreenProvider {
            override suspend fun captureLatest(): UiScreenSnapshot = screen(probePkg)
            override suspend fun captureResult(): CompressedScreenResult = CompressedScreenResult(
                snapshot = screen(probePkg), truncated = false, droppedNodeCount = 0, maxDepthReached = false,
            )
        }
        val pipeline = CuaPipelineExecutor(
            screenProvider = screens,
            driver = FakeDriver(),
            guide = FakeGuide(),
            ledger = FakeLedger(),
        )
        return CuaTurnOrchestrator(
            screenProvider = screens,
            guide = FakeGuide(),
            pipeline = pipeline,
            appLauncher = AppLaunchExecutor(
                resolver = resolver,
                driver = launchDriver,
                probe = FakeProbe(probePkg),
                timeoutMs = 200L,
                pollIntervalMs = 1L,
                sleeper = {},
            ),
            packageResolver = resolver,
            modelClient = model,
            taskHost = host,
            scope = scope,
            maxTurns = 3,
        ).also { it.setMode(mode) } to host
    }

    @Test
    fun `exact match wins over sibling app and short alias tolerates space`() {
        val resolver = FakeResolver(listOf(douyin, douyinLite, bili))

        val exact = AppLauncherTool.resolve("打开抖音", resolver, LaunchOrigin.USER_EXPLICIT)
        assertTrue(exact is LaunchResolution.Ready)
        assertEquals("com.ss.android.ugc.aweme", (exact as LaunchResolution.Ready).target.packageName)

        val lite = AppLauncherTool.resolve("打开抖音极速版", resolver, LaunchOrigin.USER_EXPLICIT)
        assertTrue(lite is LaunchResolution.Ready)
        assertEquals("com.ss.android.ugc.aweme.lite", (lite as LaunchResolution.Ready).target.packageName)

        listOf("帮我打开 B 站", "打开B站", "打开哔哩哔哩").forEach { query ->
            val r = AppLauncherTool.resolve(query, resolver, LaunchOrigin.USER_EXPLICIT)
            assertTrue("query=$query expected Ready got $r", r is LaunchResolution.Ready)
            assertEquals("tv.danmaku.bili", (r as LaunchResolution.Ready).target.packageName)
        }
    }

    @Test
    fun `unique prefix or unique contains resolves while multiple matches are ambiguous`() {
        val noAliasAmap = AppTarget("高德地图", "com.autonavi.minimap")
        val gdRide = AppTarget("高德打车", "com.example.gdride")
        val resolver = FakeResolver(listOf(xhs, noAliasAmap, gdRide))

        val prefix = AppLauncherTool.resolve("打开小红", resolver, LaunchOrigin.USER_EXPLICIT)
        assertTrue("unique prefix must match xhs: $prefix", prefix is LaunchResolution.Ready)
        assertEquals("com.xingin.xhs", (prefix as LaunchResolution.Ready).target.packageName)

        val contains = AppLauncherTool.resolve("地图", FakeResolver(listOf(noAliasAmap)), LaunchOrigin.USER_EXPLICIT)
        assertTrue("unique contains must match amap: $contains", contains is LaunchResolution.Ready)

        val ambiguous = AppLauncherTool.resolve("打开高德", resolver, LaunchOrigin.USER_EXPLICIT)
        assertTrue("expected Ambiguous got $ambiguous", ambiguous is LaunchResolution.Ambiguous)
        ambiguous as LaunchResolution.Ambiguous
        assertEquals(2, ambiguous.candidates.size)
        assertEquals(
            setOf("com.autonavi.minimap", "com.example.gdride"),
            ambiguous.candidates.map { it.packageName }.toSet(),
        )

        // 查询少于 2 字且非精确：不猜。
        assertTrue(AppLauncherTool.resolve("高", resolver, LaunchOrigin.USER_EXPLICIT) is LaunchResolution.Unsupported)
        assertTrue(AppLauncherTool.resolve("不存在的软件名", resolver, LaunchOrigin.USER_EXPLICIT) is LaunchResolution.Unsupported)
    }

    @Test
    fun `model planned launch from dynamic catalog always requires manual confirmation`() = runBlocking {
        val resolver = FakeResolver(listOf(douyin, xhs))
        assertTrue(AppLauncherTool.resolve("抖音", resolver, LaunchOrigin.MODEL_PLANNED) is LaunchResolution.ConfirmationRequired)
        assertTrue(AppLauncherTool.resolve("小红", resolver, LaunchOrigin.MODEL_PLANNED) is LaunchResolution.ConfirmationRequired)

        val driver = FakeLaunchDriver()
        val executor = AppLaunchExecutor(
            resolver = resolver,
            driver = driver,
            probe = FakeProbe("com.ss.android.ugc.aweme"),
            timeoutMs = 100L,
            pollIntervalMs = 1L,
            sleeper = {},
        )
        val beforeConfirm = executor.launch("抖音", LaunchOrigin.MODEL_PLANNED, confirmed = false)
        assertTrue(beforeConfirm is AppLaunchOutcome.ConfirmationRequired)
        assertEquals("模型计划未确认前不得 startActivity", 0, driver.startCount)

        val afterConfirm = executor.launch("抖音", LaunchOrigin.MODEL_PLANNED, confirmed = true)
        assertTrue(afterConfirm is AppLaunchOutcome.Launched)
        assertEquals(1, driver.startCount)
    }

    @Test
    fun `default resolver methods and list exceptions stay safe and backward compatible`() {
        val legacy = object : PackageResolver {
            override fun isInstalled(packageName: String): Boolean = packageName == "com.tencent.mm"
        }
        assertTrue(legacy.installedLaunchableApps().isEmpty())
        assertTrue(legacy.refreshInstalledLaunchableApps().isEmpty())
        assertTrue(AppLauncherTool.resolve("打开微信", legacy, LaunchOrigin.USER_EXPLICIT) is LaunchResolution.Ready)
        assertTrue(AppLauncherTool.resolve("打开拼多多", legacy, LaunchOrigin.USER_EXPLICIT) is LaunchResolution.Unsupported)

        val broken = FakeResolver(throwOnList = true)
        assertTrue(AppLauncherTool.resolve("抖音", broken, LaunchOrigin.USER_EXPLICIT) is LaunchResolution.Unsupported)
    }

    @Test
    fun `intent router handles direct open ambiguity and open then act without hijacking negatives`() {
        val resolver = FakeResolver(
            listOf(
                douyin,
                xhs,
                bili,
                AppTarget("高德地图", "com.autonavi.minimap", aliases = listOf("高德", "高德地图")),
            ),
        )
        assertTrue(CuaIntentRouter.classify("打开抖音", resolver) is CuaUserIntent.DirectOpenApp)
        assertTrue(CuaIntentRouter.classify("帮我打开小红书", resolver) is CuaUserIntent.DirectOpenApp)
        assertTrue(CuaIntentRouter.classify("打开 B 站", resolver) is CuaUserIntent.DirectOpenApp)

        val act = CuaIntentRouter.classify("打开抖音刷两条", resolver)
        assertTrue("expected OpenAppThenAct got $act", act is CuaUserIntent.OpenAppThenAct)
        assertEquals("com.ss.android.ugc.aweme", (act as CuaUserIntent.OpenAppThenAct).target.packageName)
        assertTrue(act.goal.contains("刷两条"))

        val mapAct = CuaIntentRouter.classify("帮我打开高德查去机场路线", resolver)
        assertTrue("expected map OpenAppThenAct got $mapAct", mapAct is CuaUserIntent.OpenAppThenAct)
        assertEquals("com.autonavi.minimap", (mapAct as CuaUserIntent.OpenAppThenAct).target.packageName)
        assertTrue(mapAct.goal.contains("查去机场路线"))

        listOf(
            "不要打开抖音刷两条",
            "别打开抖音",
            "别启动抖音",
            "不用打开小红书",
            "打开抖音看股票怎么样",
        ).forEach { prompt ->
            assertEquals("negated/financial prompt must not hijack: $prompt",
                CuaUserIntent.NotCua, CuaIntentRouter.classify(prompt, resolver))
        }

        val ambiguousResolver = FakeResolver(listOf(
            AppTarget("高德地图", "com.autonavi.minimap"),
            AppTarget("高德打车", "com.example.gdride"),
        ))
        val amb = CuaIntentRouter.classify("打开高德", ambiguousResolver)
        assertTrue("ambiguous direct open must route to DirectOpenApp for candidate list: $amb",
            amb is CuaUserIntent.DirectOpenApp)
        assertNull((amb as CuaUserIntent.DirectOpenApp).target)
    }

    @Test
    fun `direct open reports ambiguous candidates and not installed without guessing`() = runBlocking {
        val resolver = FakeResolver(
            apps = listOf(AppTarget("高德地图", "com.autonavi.minimap"), AppTarget("高德打车", "com.example.gdride")),
            installedByPkg = false,
        )
        val launchDriver = FakeLaunchDriver()
        val (orch, host) = orchestrator(resolver, launchDriver = launchDriver)

        orch.startDirectAppOpen("T-AMB", "打开高德").join()
        assertEquals(1, host.completed.size)
        val reply = host.completed.single()
        assertTrue(reply.contains("高德地图") && reply.contains("com.autonavi.minimap"))
        assertTrue(reply.contains("高德打车") && reply.contains("com.example.gdride"))
        assertEquals("歧义未选择前严禁拉起任何 App", 0, launchDriver.startCount)

        orch.startDirectAppOpen("T-NOTINST", "打开 com.example.missing").join()
        assertTrue(host.failed.any { it.contains("未在本机检测到") })
        assertEquals(0, launchDriver.startCount)
    }

    @Test
    fun `open app then act starts named app via L0 then enters ril read loop`() = runBlocking {
        val resolver = FakeResolver(listOf(douyin))
        val launchDriver = FakeLaunchDriver()
        val model = FakeModel(listOf("«read!\"已浏览两条视频\"»"))
        val (orch, host) = orchestrator(
            resolver = resolver,
            launchDriver = launchDriver,
            probePkg = "com.ss.android.ugc.aweme",
            model = model,
        )
        val intent = CuaIntentRouter.classify("打开抖音刷两条", resolver)
        assertTrue(intent is CuaUserIntent.OpenAppThenAct)
        intent as CuaUserIntent.OpenAppThenAct

        orch.startTurnLoop("T-SEQ", intent.goal, initialLaunchQuery = intent.appQuery).join()

        assertEquals(listOf("com.ss.android.ugc.aweme"), launchDriver.startedPackages)
        assertEquals(1, model.calls)
        assertEquals(listOf("已浏览两条视频"), host.completed)
        assertTrue(host.failed.isEmpty())
    }

    @Test
    fun `phone control ui state exposes app count permission hint and control strip label`() {
        val empty = CuaPhoneControlUiState(indexedAppCount = 0)
        assertEquals("已索引本机应用 0 个", empty.appIndexLabel)
        assertTrue(empty.showAppIndexPermissionHint)
        assertTrue(empty.appIndexPermissionHint.contains("获取应用列表"))
        assertTrue(empty.appIndexPermissionHint.contains("应用信息"))
        assertTrue(empty.appIndexPermissionHint.contains("权限管理"))

        val one = CuaPhoneControlUiState(indexedAppCount = 1)
        assertTrue(one.showAppIndexPermissionHint)

        val many = CuaPhoneControlUiState(
            indexedAppCount = 42,
            mode = ExecutionMode.DRY_RUN,
            running = true,
        )
        assertFalse(many.showAppIndexPermissionHint)
        assertTrue(many.controlStripLabel.contains("干跑预览"))
        assertTrue(many.controlStripLabel.contains("执行中"))
        assertEquals("手机操控 · 实操", many.copy(mode = ExecutionMode.LIVE, running = false).controlStripLabel)
    }

    @Test
    fun `cold start foreground timeout default is eight seconds`() {
        assertEquals(8_000L, AppLaunchExecutor.DEFAULT_FOREGROUND_TIMEOUT_MS)
        assertNotNull(AppLaunchExecutor.DEFAULT_FOREGROUND_TIMEOUT_MS)
    }

    @Test
    fun `prompt formatter includes relevant installed app mapping within whole line budget`() {
        val apps = (1..40).map { idx -> AppTarget("应用$idx", "com.demo.app$idx") } + xhs
        val targetScreen = UiScreenSnapshot(
            packageName = "com.demo.home",
            screenRevision = ScreenRevision(2L),
            nodes = listOf(UiNodeItem(id = 1, text = "首页", clickable = true, bounds = IntBounds(0, 0, 200, 80))),
            screenWidth = 1080,
            screenHeight = 2400,
        )
        val plan = AndroidSecureMask.sanitizeScreen(targetScreen)
        val built = CuaPromptFormatter.buildPrompt(
            plan = plan, truncated = false, goal = "打开小红书看看",
            historyTrace = emptyList(), installedApps = apps,
        )
        assertTrue(built.text.length <= CuaPromptFormatter.MAX_PROMPT_CHARS)
        assertTrue(built.text.contains("app: 小红书 -> com.xingin.xhs"))
        assertTrue(built.text.endsWith("\n"))

        // 极紧预算下同样按整行收缩且总长不超预算、不虚报 truncated=no。
        val tight = CuaPromptFormatter.buildPrompt(
            plan = plan, truncated = false, goal = "查看", historyTrace = emptyList(),
            maxChars = 450, installedApps = apps,
        )
        assertTrue("tight budget must be respected: ${tight.text.length}", tight.text.length <= 450)
        tight.text.lines().filter { it.isNotBlank() }.forEach { line ->
            if (line.startsWith("app: ")) assertTrue("whole app line expected: $line", line.contains(" -> "))
        }
    }
}
