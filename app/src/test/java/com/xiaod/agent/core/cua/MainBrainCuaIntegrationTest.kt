package com.xiaod.agent.core.cua

import com.xiaod.agent.core.llm.DeepSeekConfig
import com.xiaod.agent.core.llm.DeepSeekMessage
import com.xiaod.agent.core.llm.DeepSeekPrompt
import com.xiaod.agent.core.llm.DeepSeekRequest
import com.xiaod.agent.core.llm.DeepSeekToolCall
import com.xiaod.agent.core.llm.DeepSeekToolPolicy
import com.xiaod.agent.core.llm.PhoneControlDispatchResult
import com.xiaod.agent.core.llm.PhoneControlToolRequest
import com.xiaod.agent.core.model.ConfirmationActionType
import com.xiaod.agent.core.model.ConfirmationRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 主对话 DeepSeek 与统一 CUA 流水线接通：固定工具 Schema 顺序、KV Cache 静态前缀稳定、
 * `list_installed_apps` 只读回传、`operate_phone` 参数/确认/真实托管派发与追问前 CUA 隔离。
 */
class MainBrainCuaIntegrationTest {

    private class FakeModel(
        private val lines: List<String> = listOf("«read!\"已完成只读读取\"»"),
        private val blockForever: Boolean = false,
        private val gate: CompletableDeferred<Unit>? = null,
    ) : CuaRilModelClient {
        var calls = 0
        val started = CompletableDeferred<Unit>()
        val seenPrompts = ArrayList<String>()

        override suspend fun generateTurnChunks(
            goal: String, maskedTreePrompt: String, historyTrace: List<String>,
        ): Result<List<String>> {
            calls++
            seenPrompts.add(maskedTreePrompt)
            started.complete(Unit)
            if (gate != null) gate.await()
            if (blockForever) awaitCancellation()
            return Result.success(lines.map { "$it\n" })
        }
    }

    private class FakeScreens(private val pkg: String) : CuaScreenProvider {
        override suspend fun captureLatest(): UiScreenSnapshot = snapshot(pkg)
        override suspend fun captureResult(): CompressedScreenResult = CompressedScreenResult(
            snapshot = snapshot(pkg), truncated = false, droppedNodeCount = 0, maxDepthReached = false,
        )

        private fun snapshot(pkgName: String) = UiScreenSnapshot(
            packageName = pkgName,
            screenRevision = ScreenRevision(System.nanoTime().coerceAtLeast(1L)),
            nodes = listOf(UiNodeItem(id = 1, text = "详情", clickable = true, bounds = IntBounds(10, 10, 200, 90))),
            screenWidth = 1080,
            screenHeight = 2400,
        )
    }

    private class FakeDriver : CuaActionDriver {
        override suspend fun click(node: UiNodeItem): CuaDriverResult = CuaDriverResult.Ok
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

    private class FakeLaunchDriver : AppLaunchDriver {
        val startedPackages = ArrayList<String>()
        override fun hasLaunchIntent(packageName: String): Boolean = true
        override fun start(packageName: String) { startedPackages.add(packageName) }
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
            id = "CFM-${confirmations.size + 1}", taskId = taskId, stepId = stepId, actionId = actionId,
            title = title, actionSummary = actionSummary, detail = detail, actionType = actionType,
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

    private fun makeOrchestrator(
        apps: List<AppTarget>,
        model: FakeModel,
        host: FakeHost = FakeHost(),
        launchDriver: FakeLaunchDriver = FakeLaunchDriver(),
        accessibilityConnected: Boolean = true,
        mode: ExecutionMode = ExecutionMode.LIVE,
    ): Pair<CuaTurnOrchestrator, FakeHost> {
        val resolver = object : PackageResolver {
            override fun isInstalled(packageName: String): Boolean =
                apps.any { it.packageName == packageName }
            override fun installedLaunchableApps(): List<AppTarget> = apps
        }
        val screens = FakeScreens("com.current.page")
        val pipeline = CuaPipelineExecutor(
            screens, FakeDriver(), FakeGuide(), FakeLedger(),
            appLauncher = AppLaunchExecutor(
                resolver = resolver, driver = launchDriver,
                probe = object : ForegroundProbe {
                    override suspend fun currentPackage(): String? = apps.firstOrNull()?.packageName
                },
                timeoutMs = 200L, pollIntervalMs = 1L, sleeper = {},
            ),
        )
        return CuaTurnOrchestrator(
            screenProvider = screens,
            guide = FakeGuide(),
            pipeline = pipeline,
            appLauncher = AppLaunchExecutor(
                resolver = resolver, driver = launchDriver,
                probe = object : ForegroundProbe {
                    override suspend fun currentPackage(): String? = apps.firstOrNull()?.packageName
                },
                timeoutMs = 200L, pollIntervalMs = 1L, sleeper = {},
            ),
            packageResolver = resolver,
            modelClient = model,
            taskHost = host,
            scope = scope,
            maxTurns = 2,
            accessibilityConnectedProvider = { accessibilityConnected },
        ).also { it.setMode(mode) } to host
    }

    @Test
    fun `agent tool schema has four fixed tools in stable order and prefix has zero dynamic apps`() {
        val arr = JSONArray(DeepSeekPrompt.AGENT_TOOLS_JSON)
        assertEquals(4, arr.length())
        val names = (0 until arr.length()).map { arr.getJSONObject(it).getJSONObject("function").getString("name") }
        assertEquals(
            listOf(
                DeepSeekToolPolicy.INSPECT_CONTEXT,
                DeepSeekToolPolicy.EXTERNAL_ACTION,
                DeepSeekToolPolicy.LIST_INSTALLED_APPS,
                DeepSeekToolPolicy.OPERATE_PHONE,
            ),
            names,
        )

        val prefix1 = DeepSeekPrompt.agentStaticPrefix()
        val prefix2 = DeepSeekPrompt.agentStaticPrefix()
        assertEquals(prefix1, prefix2)
        listOf("2026", "XD-", "taskId", "当前时间", "抖音", "小红书", "com.ss.android.ugc.aweme", "com.xingin.xhs")
            .forEach { forbidden ->
                assertFalse("static prefix must not contain $forbidden", prefix1.contains(forbidden))
            }

        val messages = DeepSeekPrompt.buildMessages(
            history = listOf(DeepSeekMessage("user", "帮我看看手机")), contextSummary = null,
        )
        val req = DeepSeekRequest(
            model = "deepseek-chat", messages = messages, toolsJson = DeepSeekPrompt.AGENT_TOOLS_JSON,
        ).toJson()
        assertEquals(4, req.getJSONArray("tools").length())
        assertEquals("system", req.getJSONArray("messages").getJSONObject(0).getString("role"))
        assertEquals(DeepSeekPrompt.SYSTEM_PROMPT, req.getJSONArray("messages").getJSONObject(0).getString("content"))

        // 旧 2 工具常量保留原样以便既有前缀基线测试继续锚定。
        assertEquals(2, JSONArray(DeepSeekPrompt.TOOLS_JSON).length())
        assertEquals("system=${DeepSeekPrompt.SYSTEM_PROMPT}\ntools=${DeepSeekPrompt.TOOLS_JSON}", DeepSeekPrompt.staticPrefix())
    }

    @Test
    fun `deepseek tool policy classifies phone tools and keeps full payload binding`() {
        assertTrue(DeepSeekToolPolicy.isInternal(DeepSeekToolPolicy.LIST_INSTALLED_APPS))
        assertFalse(DeepSeekToolPolicy.isExternal(DeepSeekToolPolicy.LIST_INSTALLED_APPS))
        assertTrue(DeepSeekToolPolicy.isExternal(DeepSeekToolPolicy.OPERATE_PHONE))
        assertFalse(DeepSeekToolPolicy.isInternal(DeepSeekToolPolicy.OPERATE_PHONE))

        val longGoal = "在抖音搜索附近好评榜第一的咖啡店，筛选步行十分钟以内并列出前两家完整名称与评分：" + "详细".repeat(400)
        val args = JSONObject().put("goal", longGoal).put("app", "抖音")
        assertEquals("抖音", DeepSeekToolPolicy.targetOf(args))
        assertEquals(longGoal, DeepSeekToolPolicy.contentOf(args))
        assertEquals(ConfirmationActionType.EXTERNAL_ACTION, DeepSeekToolPolicy.actionType(args))

        val fp = DeepSeekToolPolicy.fingerprintForToolCall("T1", "call_1", args)
        val mutated = JSONObject(args.toString()).put("goal", longGoal.dropLast(1) + "改")
        assertNotEquals(fp, DeepSeekToolPolicy.fingerprintForToolCall("T1", "call_1", mutated))
        assertNotEquals(fp, DeepSeekToolPolicy.fingerprintForToolCall("T1", "call_2", args))

        // 工具结果 tail 追加不改变静态前缀。
        val before = DeepSeekPrompt.agentStaticPrefix()
        DeepSeekToolPolicy.listInstalledAppsResultJson(
            listOf(AppTarget("抖音", "com.ss.android.ugc.aweme")), query = "",
        )
        assertEquals(before, DeepSeekPrompt.agentStaticPrefix())
    }

    @Test
    fun `list installed apps json is read only bounded filterable and explains empty permission`() {
        val apps = (1..150).map { AppTarget("应用$it", "com.pkg.app$it") } + AppTarget("小红书", "com.xingin.xhs", listOf("红书"))
        val allJson = JSONObject(DeepSeekToolPolicy.listInstalledAppsResultJson(apps))
        assertEquals("ok", allJson.getString("status"))
        assertTrue(allJson.getBoolean("readOnly"))
        assertEquals(151, allJson.getInt("totalIndexed"))
        assertEquals(120, allJson.getInt("returned"))
        assertTrue(allJson.getBoolean("truncated"))
        assertEquals(120, allJson.getJSONArray("apps").length())

        val filtered = JSONObject(DeepSeekToolPolicy.listInstalledAppsResultJson(apps, query = "红书"))
        assertEquals(1, filtered.getInt("returned"))
        val first = filtered.getJSONArray("apps").getJSONObject(0)
        assertEquals("com.xingin.xhs", first.getString("packageName"))
        assertEquals("小红书", first.getString("name"))

        val empty = JSONObject(DeepSeekToolPolicy.listInstalledAppsResultJson(emptyList()))
        assertEquals(0, empty.getInt("totalIndexed"))
        assertTrue(empty.getString("note").contains("获取应用列表"))
    }

    @Test
    fun `dispatchFromMainBrain refuses honestly when accessibility off and runs managed CUA when on`() = runBlocking {
        val douyin = AppTarget("抖音", "com.ss.android.ugc.aweme")
        val modelOff = FakeModel()
        val (orchOff, hostOff) = makeOrchestrator(listOf(douyin), modelOff, accessibilityConnected = false)
        val rejected = orchOff.dispatchFromMainBrain(
            PhoneControlToolRequest("TASK-OFF", "call_off", "在抖音里搜索咖啡", douyin.displayName),
        )
        assertTrue(rejected is PhoneControlDispatchResult.Rejected)
        rejected as PhoneControlDispatchResult.Rejected
        assertEquals("accessibility_not_enabled", rejected.code)
        assertTrue(rejected.userMessage.contains("空间与工具 → 手机操控"))
        assertEquals(0, modelOff.calls)
        assertTrue(hostOff.completed.isEmpty() && hostOff.failed.isEmpty())

        // 无障碍在线 + 已确认移交：立即受管于同一 taskId，先拉起点名 App 再进入真实 RIL 循环并汇报。
        val launchDriver = FakeLaunchDriver()
        val gate = CompletableDeferred<Unit>()
        val modelOn = FakeModel(lines = listOf("«read!\"已找到两家咖啡店\"»"), gate = gate)
        val (orchOn, hostOn) = makeOrchestrator(listOf(douyin), modelOn, launchDriver = launchDriver)
        val dispatched = orchOn.dispatchFromMainBrain(
            PhoneControlToolRequest("TASK-ON", "call_on", "搜索附近咖啡店", "com.ss.android.ugc.aweme"),
        )
        assertTrue(dispatched is PhoneControlDispatchResult.Dispatched)

        // 模型被 gate 门闩稳定停在运行态，断言任务归属与运行标记确实由编排器持有。
        withTimeout(2_000) { modelOn.started.await() }
        assertTrue("task must be owned by orchestrator while running", orchOn.managesTask("TASK-ON"))
        assertTrue(orchOn.isTaskActive("TASK-ON"))
        assertTrue(orchOn.running.value)

        gate.complete(Unit)
        withTimeout(3_000) {
            while (orchOn.running.value) delay(15)
        }
        assertEquals(listOf("com.ss.android.ugc.aweme"), launchDriver.startedPackages)
        assertTrue("expected real CUA completion summary: ${hostOn.completed}, failed=${hostOn.failed}",
            hostOn.completed.contains("已找到两家咖啡店"))
        assertFalse(orchOn.managesTask("TASK-ON"))
    }

    @Test
    fun `open app confirmation card prefers dynamic chinese display name`() = runBlocking {
        val xhs = AppTarget("小红书", "com.xingin.xhs", aliases = listOf("小红"))
        val model = FakeModel(lines = listOf("«open!com.xingin.xhs»"))
        val launchDriver = FakeLaunchDriver()
        val (orch, host) = makeOrchestrator(listOf(xhs), model, launchDriver = launchDriver)

        orch.startTurnLoop("TASK-XHS", "切换到小红书").join()

        assertEquals(1, host.confirmations.size)
        val card = host.confirmations.single()
        assertEquals(ConfirmationActionType.OPEN_APP, card.actionType)
        assertEquals("小红书（com.xingin.xhs）", card.actionTarget)
        assertEquals("确认前不得 startActivity", 0, launchDriver.startedPackages.size)
        assertEquals(1, CuaConfirmationRegistry.size())
    }

    @Test
    fun `cua prompt formatter supplies compact relevant app mapping within prompt budget`() = runBlocking {
        val apps = listOf(
            AppTarget("小红书", "com.xingin.xhs"),
            AppTarget("抖音", "com.ss.android.ugc.aweme"),
            AppTarget("哔哩哔哩", "tv.danmaku.bili"),
        )
        val model = FakeModel(lines = listOf("«read!\"收到\"»"))
        val (orch, _) = makeOrchestrator(apps, model)
        orch.startTurnLoop("TASK-PROMPT", "打开小红书看看").join()

        val seen = model.seenPrompts.single()
        assertTrue(seen.contains("本机已装应用映射"))
        assertTrue(seen.contains("app: 小红书 -> com.xingin.xhs"))
        assertTrue(seen.length <= CuaPromptFormatter.MAX_PROMPT_CHARS)
    }

    @Test
    fun `follow up isolation stops active cua before reopen and preserves call order`() = runBlocking {
        val model = FakeModel(blockForever = true)
        val (orch, _) = makeOrchestrator(emptyList(), model, mode = ExecutionMode.LIVE)
        val taskId = "TASK-REOPEN"

        orch.startTurnLoop(taskId, "长时间浏览").start()
        withTimeout(2_000) { model.started.await() }
        assertTrue(orch.isTaskActive(taskId))
        assertEquals(taskId, orch.activeTask)

        val order = ArrayList<String>()
        var cuaStoppedInsideReopen = false
        val reopened = FollowUpCuaIsolation.reopenAfterStoppingCua(
            stopSimulated = { order.add("sim") },
            stopDeepSeek = { order.add("deepseek") },
            stopActiveCua = {
                order.add("stopCua")
                orch.stopTask(taskId)
            },
            reopen = {
                order.add("reopen")
                cuaStoppedInsideReopen = orch.activeTask == null && !orch.running.value
                true
            },
        )

        assertTrue(reopened)
        assertEquals(listOf("sim", "deepseek", "stopCua", "reopen"), order)
        assertTrue("CUA 必须在 reopenAndAppendFollowUp 前完全停止", cuaStoppedInsideReopen)
        assertFalse(orch.managesTask(taskId))

        // reopen 返回 false 也如实透传。
        val second = FollowUpCuaIsolation.reopenAfterStoppingCua(
            stopSimulated = {}, stopDeepSeek = {}, stopActiveCua = {}, reopen = { false },
        )
        assertFalse(second)
    }

    @Test
    fun `config and marker classes remain non android constructible`() {
        // 确保本测试类的 JVM 纯依赖与配置模型构造无副作用（Room schema 不触碰）。
        val raw = DeepSeekConfig(apiKey = "sk-test", baseUrl = "https://api.deepseek.com")
        val cfg = raw.copy(boundCredentialFingerprint = raw.credentialFingerprint)
        assertTrue(cfg.enabled)
        assertEquals("operate_phone", DeepSeekToolCall("id", DeepSeekToolPolicy.OPERATE_PHONE, "{}").name)
    }
}
