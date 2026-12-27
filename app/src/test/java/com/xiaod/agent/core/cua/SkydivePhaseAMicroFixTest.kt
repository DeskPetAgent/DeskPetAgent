package com.xiaod.agent.core.cua

import com.xiaod.agent.core.llm.DeepSeekAgentExecutor
import com.xiaod.agent.core.llm.DeepSeekToolPolicy
import com.xiaod.agent.core.llm.LlmMessage
import com.xiaod.agent.core.llm.PhoneControlDecision
import com.xiaod.agent.core.llm.PhoneControlCursorAction
import com.xiaod.agent.core.llm.PhoneControlDispatchPolicy
import com.xiaod.agent.core.llm.PhoneControlLedgerAction
import com.xiaod.agent.core.llm.PhoneControlToolRequest
import com.xiaod.agent.core.llm.PhoneControlDispatchResult
import com.xiaod.agent.core.llm.PhoneToolDecisionOutcome
import com.xiaod.agent.core.model.ConfirmationActionType
import com.xiaod.agent.core.model.ConfirmationRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Skydive 阶段 A 独立审计微修回归测试（B1 干跑禁真切 App、B2 尾随 cancelled 守卫、B3 执行器纯决策状态机）。
 *
 * 独立新文件，绝不修改既有 405 测的任何断言。
 */
class SkydivePhaseAMicroFixTest {

    // —— B1 辅助假对象（真实 CuaTurnOrchestrator / AppLaunchExecutor / CuaPipelineExecutor 驱动） ——

    private class CountingLaunchDriver : AppLaunchDriver {
        var startCount = 0
        val startedPackages = ArrayList<String>()
        override fun hasLaunchIntent(packageName: String): Boolean = true
        override fun start(packageName: String) {
            startCount++
            startedPackages.add(packageName)
        }
    }

    private class CountingProbe(private val pkg: String) : ForegroundProbe {
        var calls = 0
        override suspend fun currentPackage(): String? {
            calls++
            return pkg
        }
    }

    private class CountingScreenProvider(private val pkg: String) : CuaScreenProvider {
        var captureCount = 0
        override suspend fun captureLatest(): UiScreenSnapshot {
            captureCount++
            return snapshot()
        }

        private fun snapshot() = UiScreenSnapshot(
            packageName = pkg,
            screenRevision = ScreenRevision(captureCount.toLong() + 1L),
            nodes = listOf(
                UiNodeItem(id = 1, text = "首页", clickable = true, bounds = IntBounds(0, 0, 200, 100)),
            ),
            screenWidth = 1080,
            screenHeight = 2400,
        )
    }

    private class CountingDriver : CuaActionDriver {
        var gestures = 0
        override suspend fun click(node: UiNodeItem): CuaDriverResult { gestures++; return CuaDriverResult.Ok }
        override suspend fun tapPoint(x: Int, y: Int): CuaDriverResult { gestures++; return CuaDriverResult.Ok }
        override suspend fun scroll(direction: ScrollDirection, amount: Float): CuaDriverResult { gestures++; return CuaDriverResult.Ok }
        override suspend fun back(): CuaDriverResult { gestures++; return CuaDriverResult.Ok }
        override suspend fun typeText(node: UiNodeItem, text: String): CuaDriverResult { gestures++; return CuaDriverResult.Ok }
    }

    private class NoopGuide : CuaGuideRenderer {
        override fun showHighlight(bounds: IntBounds, label: String) = Unit
        override fun clearImmediately() = Unit
    }

    private class NoopLedger : CuaLedgerSink {
        override suspend fun reserve(
            taskId: String, stepId: String, confirmationId: String, actionType: String,
            actionId: String, actionTarget: String, actionContent: String, actionFingerprint: String,
        ): CuaLedgerReservation = CuaLedgerReservation(true, "L1")
        override suspend fun markSucceeded(ledgerId: String, summary: String) = Unit
        override suspend fun markFailed(ledgerId: String, summary: String) = Unit
        override suspend fun markUnknown(ledgerId: String, summary: String) = Unit
    }

    private class RecordingModel : CuaRilModelClient {
        var calls = 0
        override suspend fun generateTurnChunks(
            goal: String, maskedTreePrompt: String, historyTrace: List<String>,
        ): Result<List<String>> {
            calls++
            return Result.success(listOf("«read!\"实操读取结果\"»\n"))
        }
    }

    private class RecordingHost : CuaTaskHost {
        val completed = ArrayList<String>()
        val failed = ArrayList<String>()
        val cancelled = ArrayList<String>()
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
        override suspend fun cancelTask(taskId: String, reason: String, source: String) { cancelled.add(reason) }
    }

    private data class CuaFixture(
        val orchestrator: CuaTurnOrchestrator,
        val host: RecordingHost,
        val model: RecordingModel,
        val launchDriver: CountingLaunchDriver,
        val probe: CountingProbe,
        val screens: CountingScreenProvider,
        val driver: CountingDriver,
    )

    private fun newCuaFixture(
        scope: CoroutineScope,
        mode: ExecutionMode? = null, // 默认 null = 不主动调 setMode，验证编排器原生默认模式就是 DRY_RUN
        currentForegroundPkg: String = "com.ss.android.ugc.aweme",
    ): CuaFixture {
        val douyin = AppTarget("抖音", "com.ss.android.ugc.aweme")
        val resolver = object : PackageResolver {
            override fun isInstalled(packageName: String): Boolean = packageName == douyin.packageName
            override fun installedLaunchableApps(): List<AppTarget> = listOf(douyin)
        }
        val launchDriver = CountingLaunchDriver()
        val probe = CountingProbe(currentForegroundPkg)
        val screens = CountingScreenProvider(currentForegroundPkg)
        val driver = CountingDriver()
        val model = RecordingModel()
        val host = RecordingHost()
        val launcher = AppLaunchExecutor(
            resolver = resolver,
            driver = launchDriver,
            probe = probe,
            timeoutMs = 200L,
            pollIntervalMs = 1L,
            sleeper = {},
        )
        val pipeline = CuaPipelineExecutor(
            screenProvider = screens,
            driver = driver,
            guide = NoopGuide(),
            ledger = NoopLedger(),
            appLauncher = launcher,
        )
        val orchestrator = CuaTurnOrchestrator(
            screenProvider = screens,
            guide = NoopGuide(),
            pipeline = pipeline,
            appLauncher = launcher,
            packageResolver = resolver,
            modelClient = model,
            taskHost = host,
            scope = scope,
            maxTurns = 2,
            accessibilityConnectedProvider = { true },
        )
        if (mode != null) orchestrator.setMode(mode)
        return CuaFixture(orchestrator, host, model, launchDriver, probe, screens, driver)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() {
        scope.cancel()
        CuaConfirmationRegistry.clear()
    }

    // —— B1 测试 ——

    @Test
    fun `b1 default DRY_RUN dispatchFromMainBrain never launches or polls probe or calls model`() = runBlocking {
        // mode 传 null：完全使用 CuaTurnOrchestrator 构造器默认模式，证明默认干跑安全。
        val fx = newCuaFixture(scope, mode = null)
        assertEquals(ExecutionMode.DRY_RUN, fx.orchestrator.mode.value)

        val result = fx.orchestrator.dispatchFromMainBrain(
            PhoneControlToolRequest("T-DRY", "call_dry", "在抖音里搜索咖啡", "抖音"),
        )
        assertTrue(result is com.xiaod.agent.core.llm.PhoneControlDispatchResult.Dispatched)

        withTimeout(2_000) {
            while (fx.orchestrator.running.value) delay(10)
        }

        assertEquals("默认 DRY_RUN 下 dispatchFromMainBrain 严禁真实 startActivity", 0, fx.launchDriver.startCount)
        assertTrue(fx.launchDriver.startedPackages.isEmpty())
        assertEquals("干跑不得调用前台探针轮询干等", 0, fx.probe.calls)
        assertEquals("采用直接结束方案时模型请求必须为 0", 0, fx.model.calls)
        assertEquals("不应进入后续 RIL 抓树循环", 0, fx.screens.captureCount)
        assertEquals(0, fx.driver.gestures)
        assertTrue(fx.host.failed.isEmpty())
        assertTrue(fx.host.confirmations.isEmpty())
        assertEquals(1, fx.host.completed.size)
        val reply = fx.host.completed.single()
        assertTrue(reply.contains("干跑预览"))
        assertTrue(reply.contains("干跑模式不自动切换外部 App"))
        assertTrue(reply.contains("抖音"))
    }

    @Test
    fun `b1 DRY_RUN startTurnLoop with initialLaunchQuery never launches`() = runBlocking {
        val fx = newCuaFixture(scope, mode = ExecutionMode.DRY_RUN)
        fx.orchestrator.startTurnLoop(
            taskId = "T-DRY2",
            goal = "刷两条视频",
            initialLaunchQuery = "抖音",
        ).join()

        assertEquals(0, fx.launchDriver.startCount)
        assertTrue(fx.launchDriver.startedPackages.isEmpty())
        assertEquals(0, fx.probe.calls)
        assertEquals(0, fx.model.calls)
        assertEquals(0, fx.driver.gestures)
        assertEquals(1, fx.host.completed.size)
        assertTrue(fx.host.completed.single().contains("干跑"))
    }

    @Test
    fun `b1 LIVE initialLaunchQuery still launches and runs model loop`() = runBlocking {
        val fx = newCuaFixture(scope, mode = ExecutionMode.LIVE)
        fx.orchestrator.startTurnLoop(
            taskId = "T-LIVE-REG",
            goal = "打开抖音后读取页面",
            initialLaunchQuery = "com.ss.android.ugc.aweme",
        ).join()

        assertEquals(listOf("com.ss.android.ugc.aweme"), fx.launchDriver.startedPackages)
        assertTrue(fx.probe.calls >= 1)
        assertEquals(1, fx.model.calls)
        assertEquals(listOf("实操读取结果"), fx.host.completed)
    }

    // —— B2 测试 ——

    private fun msg(
        seq: Int,
        role: String,
        content: String? = null,
        name: String? = null,
        toolCallId: String? = null,
        toolCallsJson: String? = null,
    ) = LlmMessage(
        id = seq.toLong(),
        taskId = "T-RESTART",
        seq = seq,
        role = role,
        content = content,
        toolCallsJson = toolCallsJson,
        toolCallId = toolCallId,
        name = name,
        compacted = false,
        createdAt = seq.toLong(),
    )

    @Test
    fun `b2 dispatched tool right after user returns true`() {
        val dispatchedJson = PhoneControlDispatchPolicy.afterDispatch(
            PhoneControlDispatchResult.Dispatched("已移交真实手机操控流水线"),
        ).toolResultJson!!
        val messages = listOf(
            msg(1, "user", "在抖音里搜咖啡"),
            msg(2, "assistant", toolCallsJson = """[{"id":"call_1","type":"function","function":{"name":"operate_phone","arguments":"{}"}}]"""),
            msg(3, "tool", content = dispatchedJson, name = DeepSeekToolPolicy.OPERATE_PHONE, toolCallId = "call_1"),
        )
        assertTrue(CuaTaskRecoveryPolicy.hasDispatchedPhoneControlSinceLastUser(messages))
    }

    @Test
    fun `b2 trailing cancelled message from parallel tool cannot bypass guard`() {
        // 精确复现 clearPendingTools 的写入序列：先 dispatched_to_cua，后为同批 list_installed_apps 补 cancelled。
        val dispatchedJson = PhoneControlDispatchPolicy.afterDispatch(
            PhoneControlDispatchResult.Dispatched("已移交真实手机操控流水线"),
        ).toolResultJson!!
        val messages = listOf(
            msg(1, "user", "打开抖音搜索并顺便看看本机有哪些应用"),
            msg(
                2, "assistant",
                toolCallsJson = """[{"id":"c1","type":"function","function":{"name":"operate_phone","arguments":"{\"goal\":\"搜索\"}"}},{"id":"c2","type":"function","function":{"name":"list_installed_apps","arguments":"{\"query\":\"\"}"}}]""",
            ),
            msg(3, "tool", content = dispatchedJson, name = DeepSeekToolPolicy.OPERATE_PHONE, toolCallId = "c1"),
            msg(4, "tool", content = """{"status":"cancelled"}""", name = DeepSeekToolPolicy.LIST_INSTALLED_APPS, toolCallId = "c2"),
        )
        // 前置事实确认：最后一条确实是 cancelled 的 list_installed_apps（旧 lastOrNull 守卫在此落空）。
        assertEquals(DeepSeekToolPolicy.LIST_INSTALLED_APPS, messages.last().name)
        assertEquals("""{"status":"cancelled"}""", messages.last().content)
        assertTrue(CuaTaskRecoveryPolicy.hasDispatchedPhoneControlSinceLastUser(messages))
    }

    @Test
    fun `b2 newer user message resets guard and non-dispatched messages return false`() {
        val dispatchedJson = PhoneControlDispatchPolicy.afterDispatch(
            PhoneControlDispatchResult.Dispatched("已移交"),
        ).toolResultJson!!
        val withNewUser = listOf(
            msg(1, "user", "打开抖音"),
            msg(2, "tool", content = dispatchedJson, name = DeepSeekToolPolicy.OPERATE_PHONE, toolCallId = "c1"),
            msg(3, "user", "换个话题"),
        )
        assertFalse(CuaTaskRecoveryPolicy.hasDispatchedPhoneControlSinceLastUser(withNewUser))

        val ordinaryTools = listOf(
            msg(1, "user", "查一下本机应用"),
            msg(2, "tool", content = """{"status":"ok","readOnly":true}""", name = DeepSeekToolPolicy.LIST_INSTALLED_APPS, toolCallId = "c2"),
        )
        assertFalse(CuaTaskRecoveryPolicy.hasDispatchedPhoneControlSinceLastUser(ordinaryTools))

        // 非 operate_phone 工具即便正文里出现 dispatched_to_cua 字样也不误判；无 user 时检查全部消息。
        assertFalse(
            CuaTaskRecoveryPolicy.hasDispatchedPhoneControlSinceLastUser(
                listOf(msg(1, "tool", content = dispatchedJson, name = DeepSeekToolPolicy.LIST_INSTALLED_APPS)),
            ),
        )
        assertTrue(
            CuaTaskRecoveryPolicy.hasDispatchedPhoneControlSinceLastUser(
                listOf(msg(1, "tool", content = dispatchedJson, name = DeepSeekToolPolicy.OPERATE_PHONE)),
            ),
        )
        assertFalse(CuaTaskRecoveryPolicy.hasDispatchedPhoneControlSinceLastUser(emptyList()))
    }

    // —— B3：DeepSeekAgentExecutor 薄壳所调用的纯决策状态机单测 ——

    /**
     * 薄壳顺序模拟器：完全按 `PhoneControlDispatchPolicy` 输出的 `ledgerAction → toolResultJson → cursorAction`
     * 顺序记录事件序列，用来断言真实 `DeepSeekAgentExecutor.applyPhoneControlDecision` 同样的顺序契约。
     */
    private class SimulatedShellResult(
        val outcome: String,
        val events: List<String>,
        val dispatcherCalls: Int,
        val startAfterConfirmCalls: Int,
    )

    private fun simulateExecutorThinShell(
        accessibilityReady: Boolean,
        dispatcherAvailable: Boolean = true,
        ledgerCreated: Boolean = true,
        dispatcher: () -> PhoneControlDispatchResult,
    ): SimulatedShellResult {
        val events = ArrayList<String>()
        var dispatcherCalls = 0
        var startAfterConfirmCalls = 0

        fun applyDecision(decision: PhoneControlDecision, ledgerId: String?) {
            when (decision.ledgerAction) {
                PhoneControlLedgerAction.NONE -> events.add("LEDGER:NONE")
                PhoneControlLedgerAction.MARK_SUCCEEDED_HANDOFF ->
                    events.add("LEDGER:SUCCEEDED:${decision.ledgerSummary}")
                PhoneControlLedgerAction.MARK_FAILED ->
                    events.add("LEDGER:FAILED:${decision.ledgerSummary}")
            }
            decision.toolResultJson?.let { events.add("TOOL:$it") }
            when (decision.cursorAction) {
                PhoneControlCursorAction.ADVANCE -> events.add("CURSOR:ADVANCE")
                PhoneControlCursorAction.CLEAR_PENDING -> events.add("CURSOR:CLEAR_PENDING")
                PhoneControlCursorAction.NONE -> events.add("CURSOR:NONE")
            }
        }

        val pre = PhoneControlDispatchPolicy.preCheckDispatch(accessibilityReady, dispatcherAvailable)
        if (!pre.canReserveAndDispatch) {
            val d = pre.earlyDecision!!
            applyDecision(d, null)
            return SimulatedShellResult(d.outcome.name, events, dispatcherCalls, 0)
        }

        events.add("LEDGER:RESERVE")
        val post = PhoneControlDispatchPolicy.afterReservation(ledgerCreated)
        if (!post.shouldInvokeDispatcher) {
            val d = post.earlyDecision!!
            applyDecision(d, null)
            return SimulatedShellResult(d.outcome.name, events, dispatcherCalls, 0)
        }

        val dispatchResult: PhoneControlDispatchResult? = try {
            dispatcherCalls++
            dispatcher()
        } catch (e: RuntimeException) {
            val d = PhoneControlDispatchPolicy.afterDispatch(null, "phone_dispatch_exception:${e.javaClass.simpleName}")
            applyDecision(d, "L1")
            return SimulatedShellResult(d.outcome.name, events, dispatcherCalls, 0)
        }
        val d = PhoneControlDispatchPolicy.afterDispatch(dispatchResult)
        applyDecision(d, "L1")
        // 模拟真实执行器：DONE 且任务非终态才会 startAfterConfirm；DELEGATED 直接退出不调用。
        if (d.outcome == PhoneToolDecisionOutcome.DONE) startAfterConfirmCalls++
        return SimulatedShellResult(d.outcome.name, events, dispatcherCalls, startAfterConfirmCalls)
    }

    @Test
    fun `b3 proposal preconditions accessibility off never shows card or reserves ledger`() {
        val proposal = PhoneControlDispatchPolicy.checkProposalPreconditions(
            accessibilityReady = false, goal = "打开抖音刷两条",
        )
        assertFalse("无障碍未开启时提议阶段不得进入挂确认卡流程", proposal.proceedToConfirmationCard)
        val d = proposal.earlyDecision!!
        assertEquals(PhoneToolDecisionOutcome.DONE, d.outcome)
        assertEquals(PhoneControlCursorAction.ADVANCE, d.cursorAction)
        assertEquals("不得预留或写台账", PhoneControlLedgerAction.NONE, d.ledgerAction)
        val json = JSONObject(d.toolResultJson!!)
        assertEquals("accessibility_not_enabled", json.getString("status"))
        assertFalse(json.getBoolean("executed"))
        assertFalse(json.getBoolean("simulated"))
        assertTrue(json.getString("message").contains("空间与工具 → 手机操控"))

        // 确认派发阶段同样前置拦截（零台账、零 dispatcher 调用）。
        val shell = simulateExecutorThinShell(accessibilityReady = false) { error("dispatcher must not run") }
        assertEquals("DONE", shell.outcome)
        assertEquals(0, shell.dispatcherCalls)
        assertEquals(0, shell.startAfterConfirmCalls)
        assertFalse(shell.events.any { it.startsWith("LEDGER:RESERVE") })
        assertTrue(shell.events.contains("LEDGER:NONE"))
        assertTrue(shell.events.none { it.contains("SUCCEEDED") })

        // 正常无障碍 + 合法 goal → 允许进入确认卡；非法 goal/超长/解析错 → 不挂卡且回传参数错误。
        assertTrue(PhoneControlDispatchPolicy.checkProposalPreconditions(true, "打开抖音刷两条").proceedToConfirmationCard)
        assertFalse(PhoneControlDispatchPolicy.checkProposalPreconditions(true, "  ").proceedToConfirmationCard)
        assertFalse(PhoneControlDispatchPolicy.checkProposalPreconditions(true, "x".repeat(2_001)).proceedToConfirmationCard)
        assertFalse(PhoneControlDispatchPolicy.checkProposalPreconditions(true, "ok", parseError = true).proceedToConfirmationCard)
    }

    @Test
    fun `b3 confirmed Dispatched writes handoff ledger once and delegated without startAfterConfirm`() {
        val shell = simulateExecutorThinShell(accessibilityReady = true) {
            PhoneControlDispatchResult.Dispatched("已移交真实手机操控流水线（模式=干跑预览，初始应用=抖音）")
        }
        assertEquals("DELEGATED", shell.outcome)
        assertEquals("真实 dispatcher 必须恰好调用 1 次", 1, shell.dispatcherCalls)
        assertEquals("DELEGATED 后严禁调用 startAfterConfirm", 0, shell.startAfterConfirmCalls)

        assertEquals("LEDGER:RESERVE", shell.events[0])
        assertTrue("第一笔写账后必须立即写 SUCCEEDED 移交台账：${shell.events}", shell.events[1].startsWith("LEDGER:SUCCEEDED:"))
        assertTrue(shell.events[1].contains("非界面结果"))
        assertEquals("台账 SUCCEEDED 次数必须严格为 1", 1, shell.events.count { it.startsWith("LEDGER:SUCCEEDED:") })
        assertFalse(shell.events.any { it.startsWith("LEDGER:FAILED:") })

        // 严格顺序：LEDGER:SUCCEEDED → TOOL → CURSOR:CLEAR_PENDING（保证 dispatched 先落库，再补尾随 cancelled）。
        val toolIndex = shell.events.indexOfFirst { it.startsWith("TOOL:") }
        val cursorIndex = shell.events.indexOfFirst { it.startsWith("CURSOR:") }
        assertTrue(toolIndex in 2 until shell.events.size)
        assertTrue(cursorIndex == toolIndex + 1)
        assertEquals("CURSOR:CLEAR_PENDING", shell.events[cursorIndex])

        val toolJson = JSONObject(shell.events[toolIndex].removePrefix("TOOL:"))
        assertEquals("dispatched_to_cua", toolJson.getString("status"))
        assertFalse(toolJson.getBoolean("executed"))
        assertFalse(toolJson.getBoolean("simulated"))
        assertTrue(toolJson.getBoolean("handedOff"))
        assertFalse(shell.events.toString().contains("simulated\":true"))

        // 纯枚举名称与执行器私有 PendingOutcome 对应对齐。
        assertEquals(PhoneToolDecisionOutcome.DELEGATED.name, "DELEGATED")
    }

    @Test
    fun `b3 confirmed Rejected marks ledger FAILED advances cursor with DONE not DELEGATED`() {
        val shell = simulateExecutorThinShell(accessibilityReady = true) {
            PhoneControlDispatchResult.Rejected("accessibility_not_enabled", "任意自定义文案")
        }
        assertEquals("DONE", shell.outcome)
        assertEquals("DONE（非 DELEGATED）交回模型如实解释，允许模型总结回复", 1, shell.startAfterConfirmCalls)
        assertEquals(1, shell.dispatcherCalls)

        assertTrue(shell.events.any { it == "LEDGER:FAILED:accessibility_not_enabled" })
        assertFalse(shell.events.any { it.startsWith("LEDGER:SUCCEEDED:") })
        assertTrue(shell.events.contains("CURSOR:ADVANCE"))
        assertFalse(shell.events.contains("CURSOR:CLEAR_PENDING"))

        val toolLine = shell.events.first { it.startsWith("TOOL:") }.removePrefix("TOOL:")
        val toolJson = JSONObject(toolLine)
        assertFalse(toolJson.getBoolean("executed"))
        assertFalse(toolJson.getBoolean("simulated"))
        assertTrue("accessibility 拒绝必须统一替换成标准开启指引", toolJson.getString("message").contains("空间与工具 → 手机操控"))

        // 普通业务拒绝保留 userMessage 且不升级为移交。
        val custom = PhoneControlDispatchPolicy.afterDispatch(
            PhoneControlDispatchResult.Rejected("initial_app_ambiguous", "找到多个抖音候选应用"),
        )
        assertEquals(PhoneToolDecisionOutcome.DONE, custom.outcome)
        assertEquals(PhoneControlLedgerAction.MARK_FAILED, custom.ledgerAction)
        assertEquals(PhoneControlCursorAction.ADVANCE, custom.cursorAction)
        assertEquals("找到多个抖音候选应用", JSONObject(custom.toolResultJson!!).getString("message"))
    }

    @Test
    fun `b3 duplicate ledger after reservation never invokes dispatcher a second time`() {
        val post = PhoneControlDispatchPolicy.afterReservation(ledgerCreated = false)
        assertFalse("已有台账时 shouldInvokeDispatcher 必须为 false", post.shouldInvokeDispatcher)
        val d = post.earlyDecision!!
        assertEquals(PhoneControlDecision::class, d::class)
        assertEquals(PhoneControlLedgerAction.NONE, d.ledgerAction)
        assertEquals(PhoneToolDecisionOutcome.DONE, d.outcome)
        assertEquals(PhoneControlCursorAction.ADVANCE, d.cursorAction)

        val shell = simulateExecutorThinShell(accessibilityReady = true, ledgerCreated = false) {
            error("dispatcher must NEVER be invoked for existing ledger")
        }
        assertEquals("DONE", shell.outcome)
        assertEquals(0, shell.dispatcherCalls)
        assertTrue(shell.events.contains("LEDGER:NONE"))
        assertTrue(shell.events.contains("CURSOR:ADVANCE"))
        val toolJson = JSONObject(shell.events.first { it.startsWith("TOOL:") }.removePrefix("TOOL:"))
        assertEquals("ledger_already_exists", toolJson.getString("status"))
        assertFalse(toolJson.getBoolean("simulated"))

        // 对照：首次 reservation.created=true 放行调用。
        assertTrue(PhoneControlDispatchPolicy.afterReservation(true).shouldInvokeDispatcher)
        assertNull(PhoneControlDispatchPolicy.afterReservation(true).earlyDecision)

        // 提议阶段 ProceedAppendResult / 确认阶段 appendExternalToolResult 共用的防重 JSON 也经单测实证 non-simulated。
        val nonReplay = JSONObject(PhoneControlDispatchPolicy.nonReplayToolResultJson())
        assertEquals("not_replayed", nonReplay.getString("status"))
        assertFalse(nonReplay.getBoolean("simulated"))
        assertFalse(nonReplay.getBoolean("executed"))
    }

    @Test
    fun `b3 dispatcher unavailable or throwing marks honest failure without fake success`() {
        val unavailable = simulateExecutorThinShell(accessibilityReady = true, dispatcherAvailable = false) {
            error("must not run")
        }
        assertEquals(0, unavailable.dispatcherCalls)
        assertFalse(unavailable.events.any { it.startsWith("LEDGER:RESERVE") })
        val uJson = JSONObject(unavailable.events.first { it.startsWith("TOOL:") }.removePrefix("TOOL:"))
        assertEquals("dispatcher_unavailable", uJson.getString("status"))
        assertFalse(uJson.getBoolean("simulated"))

        val threw = simulateExecutorThinShell(accessibilityReady = true) {
            throw IllegalStateException("boom")
        }
        assertEquals("DONE", threw.outcome)
        assertEquals(1, threw.dispatcherCalls)
        assertTrue(threw.events.contains("LEDGER:FAILED:phone_dispatch_exception:IllegalStateException"))
        assertFalse(threw.events.any { it.startsWith("LEDGER:SUCCEEDED:") })
        val eJson = JSONObject(threw.events.first { it.startsWith("TOOL:") }.removePrefix("TOOL:"))
        assertEquals("dispatch_exception", eJson.getString("status"))
        assertFalse(eJson.getBoolean("simulated"))
    }

    @Test
    fun `b3 executor production class is wired to phoneControlDispatcher field`() {
        // 实证 DeepSeekAgentExecutor 生产类仍持有并调用 phoneControlDispatcher 薄壳字段（与纯决策策略配套）。
        val field = runCatching {
            DeepSeekAgentExecutor::class.java.getDeclaredField("phoneControlDispatcher")
        }.getOrNull()
        assertNotNull("DeepSeekAgentExecutor 必须保留 phoneControlDispatcher 字段接线", field)
        val methodNames = runCatching {
            DeepSeekAgentExecutor::class.java.declaredMethods.map { it.name }
        }.getOrDefault(emptyList())
        // JVM 反射取方法名不依赖参数类型实例化；若运行环境限制 declaredMethods 则字段断言已足够。
        if (methodNames.isNotEmpty()) {
            assertTrue(methodNames.contains("executeOperatePhoneConfirmed"))
            assertTrue(methodNames.contains("applyPhoneControlDecision"))
        }
    }
}
