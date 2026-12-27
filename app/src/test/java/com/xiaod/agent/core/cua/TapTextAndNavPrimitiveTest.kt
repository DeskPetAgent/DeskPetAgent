package com.xiaod.agent.core.cua

import com.xiaod.agent.core.model.ActionSource
import com.xiaod.agent.core.model.ConfirmationActionType
import com.xiaod.agent.core.model.ConfirmationRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `tap_text` 与 `nav` 的 RIL 解析、脱敏唯一匹配、R0/R1/R2 风险边界、锚点确认防漂移与真实驱动闭环单测。
 */
class TapTextAndNavPrimitiveTest {

    private class FakeDriver : CuaActionDriver {
        var clickCount = 0
        var tapTextCount = 0
        val tapTextIds = ArrayList<Int>()
        val navTargets = ArrayList<NavTarget>()
        var failTapText = false

        override suspend fun click(node: UiNodeItem): CuaDriverResult {
            clickCount++
            return CuaDriverResult.Ok
        }

        override suspend fun tapText(node: UiNodeItem): CuaDriverResult {
            tapTextCount++
            tapTextIds.add(node.id)
            return if (failTapText) CuaDriverResult.Failed("tap_text_failed") else CuaDriverResult.Ok
        }

        override suspend fun nav(target: NavTarget): CuaDriverResult {
            navTargets.add(target)
            return CuaDriverResult.Ok
        }

        override suspend fun tapPoint(x: Int, y: Int): CuaDriverResult = CuaDriverResult.Ok
        override suspend fun scroll(direction: ScrollDirection, amount: Float): CuaDriverResult = CuaDriverResult.Ok
        override suspend fun back(): CuaDriverResult = CuaDriverResult.Ok
        override suspend fun typeText(node: UiNodeItem, text: String): CuaDriverResult = CuaDriverResult.Ok
    }

    private class FakeGuide : CuaGuideRenderer {
        var highlightCount = 0
        override fun showHighlight(bounds: IntBounds, label: String) { highlightCount++ }
        override fun clearImmediately() = Unit
    }

    private class FakeLedger : CuaLedgerSink {
        val events = ArrayList<String>()
        override suspend fun reserve(
            taskId: String, stepId: String, confirmationId: String, actionType: String,
            actionId: String, actionTarget: String, actionContent: String, actionFingerprint: String,
        ): CuaLedgerReservation {
            events.add("STARTED:$actionId")
            return CuaLedgerReservation(true, "LED-1")
        }
        override suspend fun markSucceeded(ledgerId: String, summary: String) { events.add("SUCCEEDED:$ledgerId") }
        override suspend fun markFailed(ledgerId: String, summary: String) { events.add("FAILED:$ledgerId") }
        override suspend fun markUnknown(ledgerId: String, summary: String) { events.add("UNKNOWN:$ledgerId") }
    }

    private class FixedScreens(
        private val screen: UiScreenSnapshot,
        private val truncated: Boolean = false,
        private val autoIncrement: Boolean = false,
    ) : CuaScreenProvider {
        private var rev = screen.screenRevision.value
        override suspend fun captureLatest(): UiScreenSnapshot =
            if (autoIncrement) screen.copy(screenRevision = ScreenRevision(++rev)) else screen

        override suspend fun captureResult(): CompressedScreenResult = CompressedScreenResult(
            snapshot = captureLatest(),
            truncated = truncated,
            droppedNodeCount = 0,
            maxDepthReached = false,
        )
    }

    private class FakeModel(private val lines: List<String>) : CuaRilModelClient {
        override suspend fun generateTurnChunks(
            goal: String, maskedTreePrompt: String, historyTrace: List<String>,
        ): Result<List<String>> = Result.success(lines.map { "$it\n" })
    }

    private class FakeHost : CuaTaskHost {
        val confirmations = ArrayList<ConfirmationRequest>()
        val failed = ArrayList<String>()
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
        override suspend fun completeTask(taskId: String, summary: String) = Unit
        override suspend fun failTask(taskId: String, reason: String) { failed.add(reason) }
        override suspend fun cancelTask(taskId: String, reason: String, source: String) = Unit
    }

    private val pkg = "com.example.app"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() {
        scope.cancel()
        CuaConfirmationRegistry.clear()
    }

    private fun node(
        id: Int,
        text: String = "",
        desc: String = "",
        clickable: Boolean = true,
        enabled: Boolean = true,
        password: Boolean = false,
        bounds: IntBounds = IntBounds(0, id * 100, 800, id * 100 + 80),
    ) = UiNodeItem(
        id = id, text = text, contentDescription = desc, clickable = clickable,
        enabled = enabled, isPassword = password, bounds = bounds,
    )

    private fun screen(
        nodes: List<UiNodeItem>,
        pkgName: String = pkg,
        title: String = "",
        rev: Long = 1L,
    ) = UiScreenSnapshot(
        packageName = pkgName,
        screenRevision = ScreenRevision(rev),
        nodes = nodes,
        windowTitle = title,
        screenWidth = 1080,
        screenHeight = 2400,
    )

    private fun context(
        screen: UiScreenSnapshot,
        target: UiNodeItem? = null,
        switchesApp: Boolean = false,
        mode: ExecutionMode = ExecutionMode.LIVE,
    ) = RiskContext(
        screen = screen,
        expectedRevision = screen.screenRevision,
        expectedPackageName = screen.normalizedPackage,
        targetNode = target,
        switchesApp = switchesApp,
        mode = mode,
    )

    private fun pipeline(
        screen: UiScreenSnapshot,
        driver: FakeDriver = FakeDriver(),
        guide: FakeGuide = FakeGuide(),
        ledger: FakeLedger = FakeLedger(),
        truncated: Boolean = false,
        autoIncrement: Boolean = false,
    ) = CuaPipelineExecutor(FixedScreens(screen, truncated, autoIncrement), driver, guide, ledger)

    @Test
    fun `parser parses tap_text and nav and keeps tap text private in toString`() {
        assertEquals(RilAction.TapText("搜索"), RilActionParser.parse("«tap_text!\"搜索\"»").actions.single())
        assertEquals(RilAction.Nav(NavTarget.HOME), RilActionParser.parse("«nav!home»").actions.single())
        assertEquals(RilAction.Nav(NavTarget.BACK), RilActionParser.parse("«nav!back»").actions.single())
        assertEquals(RilAction.Nav(NavTarget.RECENTS), RilActionParser.parse("«nav!recents»").actions.single())
        assertEquals(RilAction.Nav(NavTarget.HOME), RilActionParser.parse("«nav!HOME»").actions.single())

        val batch = RilActionParser.parse("«tap_text!\"搜索\"»\n«nav!back»")
        assertTrue(batch.ok)
        assertEquals(2, batch.actions.size)

        val toString = RilAction.TapText("私密联系人姓名").toString()
        assertFalse(toString.contains("私密联系人姓名"))
        assertTrue(toString.contains("***"))
    }

    @Test
    fun `parser rejects malformed tap_text and nav without echoing payload`() {
        val cases = mapOf(
            "«tap_text!搜索»" to RilActionParser.ERR_BAD_QUOTED,
            "«tap_text!\"\"»" to RilActionParser.ERR_BAD_ARGS,
            "«tap_text!\"\"   \"\"»" to RilActionParser.ERR_TRAILING_GARBAGE,
            "«tap_text!\"第一\n第二\"»" to RilActionParser.ERR_CONTROL_CHAR,
            "«tap_text\"»" to RilActionParser.ERR_BAD_ARGS,
            "«nav!recent»" to RilActionParser.ERR_BAD_ARGS,
            "«nav!desktop»" to RilActionParser.ERR_BAD_ARGS,
            "«nav!home,1»" to RilActionParser.ERR_BAD_ARGS,
            "«nav»" to RilActionParser.ERR_BAD_ARGS,
        )
        cases.forEach { (line, code) ->
            val out = RilActionParser.parseLine(line)
            assertTrue("expected failure for $line got $out", out is RilParseOutcome.Failure)
            assertEquals(line, code, (out as RilParseOutcome.Failure).error.code)
        }
        val tooLong = "«tap_text!\"" + "长".repeat(RilActionParser.MAX_TAP_TEXT_CHARS + 1) + "\"»"
        val longOut = RilActionParser.parseLine(tooLong)
        assertTrue(longOut is RilParseOutcome.Failure)
        assertEquals(RilActionParser.ERR_TOO_LONG, (longOut as RilParseOutcome.Failure).error.code)
        assertFalse(longOut.error.message.contains("长长长"))

        val newline = RilActionParser.parseLine("«tap_text!\"a\\nb\"»")
        assertTrue(newline is RilParseOutcome.Failure)
        assertEquals(RilActionParser.ERR_CONTROL_CHAR, (newline as RilParseOutcome.Failure).error.code)
    }

    @Test
    fun `tap text resolver prefers exact over fuzzy and supports content description`() {
        val exactNode = node(2, text = "搜索")
        val fuzzyNode = node(1, text = "搜索历史")
        val s = screen(listOf(fuzzyNode, exactNode))
        val unique = TapTextResolver.resolve(s, "搜索")
        assertTrue(unique is TapTextResolution.Unique)
        assertEquals(2, (unique as TapTextResolution.Unique).node.id)

        assertEquals(TapTextResolution.NotFound, TapTextResolver.resolve(s, "搜"))
        val contains = TapTextResolver.resolve(s, "搜索历")
        assertTrue(contains is TapTextResolution.Unique)
        assertEquals(1, (contains as TapTextResolution.Unique).node.id)

        val descScreen = screen(listOf(node(3, text = "", desc = "扫一扫")))
        val descMatch = TapTextResolver.resolve(descScreen, "扫一扫")
        assertTrue(descMatch is TapTextResolution.Unique)
        assertEquals(3, (descMatch as TapTextResolution.Unique).node.id)
    }

    @Test
    fun `tap text blocks ambiguous missing and masked secret targets with zero gestures`() = runBlocking {
        val driver = FakeDriver()
        val ambiguousScreen = screen(listOf(node(1, text = "首页"), node(2, text = "首页")))
        val ambAssess = CuaRiskGate.assess(RilAction.TapText("首页"), context(ambiguousScreen))
        assertTrue(ambAssess.blocked)
        assertFalse(ambAssess.requiresManualConfirmation)
        assertTrue(ambAssess.reason.startsWith(CuaRiskGate.REASON_TAP_TEXT_AMBIGUOUS))

        val ambTurn = pipeline(ambiguousScreen, driver)
            .executeTurn(listOf(RilAction.TapText("首页")), ExecutionMode.LIVE, pkg)
        assertTrue(ambTurn is CuaTurnOutcome.Blocked)
        assertEquals(0, driver.tapTextCount)

        // 模糊多命中也不点（「我的」命中我的订单与我的收藏）。
        val fuzzyAmbScreen = screen(listOf(node(1, text = "我的订单"), node(2, text = "我的收藏")))
        assertTrue(CuaRiskGate.assess(RilAction.TapText("我的"), context(fuzzyAmbScreen)).blocked)

        val missing = CuaRiskGate.assess(RilAction.TapText("不存在的按钮"), context(ambiguousScreen))
        assertTrue(missing.blocked)
        assertTrue(missing.reason.startsWith(CuaRiskGate.REASON_TAP_TEXT_NOT_FOUND))

        // 卡号节点已被脱敏为 [MASKED_SECRET]：禁止按卡号或按 [MASKED_SECRET] 匹配并点击。
        val cardNode = node(5, text = "银行卡 622202123456789012", clickable = true)
        val cardScreen = screen(listOf(cardNode))
        assertTrue(TapTextResolver.resolve(cardScreen, "622202123456789012") !is TapTextResolution.Unique)
        val secretTap = CuaRiskGate.assess(RilAction.TapText("银行卡 622202123456789012"), context(cardScreen))
        assertTrue(secretTap.blocked)
        assertTrue(CuaRiskGate.assess(RilAction.TapText(AndroidSecureMask.MASKED_SECRET), context(cardScreen)).blocked)
        assertEquals(0, driver.tapTextCount)
    }

    @Test
    fun `tap text risk escalates payment to r2 send to r1 and normal taps to pipeline r1`() = runBlocking {
        val payScreen = screen(listOf(node(1, text = "确认支付")))
        val payAssess = CuaRiskGate.assess(RilAction.TapText("确认支付"), context(payScreen))
        assertEquals(ActionRisk.R2, payAssess.risk)
        assertTrue(payAssess.requiresHumanTakeover)
        val payDriver = FakeDriver()
        val payTurn = pipeline(payScreen, payDriver)
            .executeTurn(listOf(RilAction.TapText("确认支付")), ExecutionMode.LIVE, pkg)
        assertTrue(payTurn is CuaTurnOutcome.HumanTakeover)
        assertEquals(0, payDriver.tapTextCount)

        val sendScreen = screen(listOf(node(1, text = "发送")))
        val sendAssess = CuaRiskGate.assess(RilAction.TapText("发送"), context(sendScreen))
        assertEquals(ActionRisk.R1, sendAssess.risk)
        assertEquals(CuaRiskGate.REASON_R1_EXTERNAL_WRITE, sendAssess.reason)
        assertEquals(
            ActionRisk.R1,
            CuaRiskGate.enforcePipelinePolicy(RilAction.TapText("发送"), sendAssess).risk,
        )

        val detailNode = node(4, text = "详情")
        val normalScreen = screen(listOf(detailNode))
        val baseAssess = CuaRiskGate.assess(RilAction.TapText("详情"), context(normalScreen))
        assertEquals(ActionRisk.R0, baseAssess.risk)
        assertTrue(baseAssess.autoExecutable)
        val liveAssess = CuaRiskGate.enforcePipelinePolicy(RilAction.TapText("详情"), baseAssess)
        assertEquals(ActionRisk.R1, liveAssess.risk)
        assertEquals(CuaRiskGate.REASON_R1_TAP_MANUAL, liveAssess.reason)
        assertTrue(baseAssess.allowsPipelinePrefetch)

        val liveDriver = FakeDriver()
        val turn = pipeline(normalScreen, liveDriver)
            .executeTurn(listOf(RilAction.TapText("详情")), ExecutionMode.LIVE, pkg)
        assertTrue(turn is CuaTurnOutcome.AwaitingConfirmation)
        assertEquals(0, liveDriver.tapTextCount)

        val dryDriver = FakeDriver()
        val dryGuide = FakeGuide()
        val dry = pipeline(normalScreen, dryDriver, guide = dryGuide)
            .executeTurn(listOf(RilAction.TapText("详情")), ExecutionMode.DRY_RUN, pkg)
        assertTrue(dry is CuaTurnOutcome.Completed)
        assertEquals(1, (dry as CuaTurnOutcome.Completed).dryRunCount)
        assertEquals(1, dryGuide.highlightCount)
        assertEquals(0, dryDriver.tapTextCount)

        val truncatedTurn = pipeline(normalScreen, liveDriver, truncated = true)
            .executeTurn(listOf(RilAction.TapText("详情")), ExecutionMode.LIVE, pkg)
        assertTrue(truncatedTurn is CuaTurnOutcome.Blocked)
        assertEquals(0, liveDriver.tapTextCount)
    }

    @Test
    fun `confirmed tap text follows anchor and executes exactly once with ledger`() = runBlocking {
        val observedNode = node(2, text = "详情", bounds = IntBounds(100, 200, 400, 280))
        val observed = screen(listOf(observedNode), rev = 5L)
        val action = RilAction.TapText("详情")
        val base = CuaRiskGate.assess(action, context(observed))
        val assessment = CuaRiskGate.enforcePipelinePolicy(action, base)
        val grant = CuaRiskGate.issueConfirmationGrant(
            assessment, action, context(observed), ActionSource.IN_APP,
        )
        assertNotNull(grant)

        // 编号漂移但锚点内容/bounds 不变：应重定位到最新节点并点击。
        val renumberedNode = observedNode.copy(id = 9)
        val latest = observed.copy(screenRevision = ScreenRevision(6L), nodes = listOf(renumberedNode))
        val driver = FakeDriver()
        val ledger = FakeLedger()
        val pipe = CuaPipelineExecutor(FixedScreens(latest), driver, FakeGuide(), ledger)

        val outcome = pipe.executeConfirmedAction(
            action = action, grant = grant!!, source = ActionSource.IN_APP, mode = ExecutionMode.LIVE,
            taskId = "T1", stepId = "S1", confirmationId = "C1",
            expectedPackageName = pkg, targetAnchor = observedNode.toAnchor(),
        )
        assertTrue("expected Succeeded got $outcome", outcome is CuaConfirmedOutcome.Succeeded)
        assertEquals(1, driver.tapTextCount)
        assertEquals(listOf(9), driver.tapTextIds)
        assertEquals(1, ledger.events.count { it.startsWith("SUCCEEDED:") })

        // 重放同一 grant 必须被拦截。
        val replay = pipe.executeConfirmedAction(
            action = action, grant = grant, source = ActionSource.IN_APP, mode = ExecutionMode.LIVE,
            taskId = "T1", stepId = "S1", confirmationId = "C1",
            expectedPackageName = pkg, targetAnchor = observedNode.toAnchor(),
        )
        assertTrue(replay is CuaConfirmedOutcome.Stale)
        assertEquals(1, driver.tapTextCount)

        // 文案变化后确认作废。
        val changedGrant = CuaRiskGate.issueConfirmationGrant(
            CuaRiskGate.enforcePipelinePolicy(action, CuaRiskGate.assess(action, context(observed))),
            action, context(observed), ActionSource.IN_APP,
        )!!
        val swappedDriver = FakeDriver()
        val changedPipe = CuaPipelineExecutor(
            FixedScreens(observed.copy(nodes = listOf(observedNode.copy(text = "立即购买")))),
            swappedDriver, FakeGuide(), FakeLedger(),
        )
        val stale = changedPipe.executeConfirmedAction(
            action = action, grant = changedGrant, source = ActionSource.IN_APP, mode = ExecutionMode.LIVE,
            taskId = "T1", stepId = "S1", confirmationId = "C2",
            expectedPackageName = pkg, targetAnchor = observedNode.toAnchor(),
        )
        assertTrue(stale is CuaConfirmedOutcome.Stale)
        assertEquals(0, swappedDriver.tapTextCount)

        // 语音来源确认一律拒绝。
        val voiceGrant = CuaRiskGate.issueConfirmationGrant(
            assessment, action, context(observed), ActionSource.IN_APP,
        )!!
        val voiceOutcome = pipe.executeConfirmedAction(
            action = action, grant = voiceGrant, source = ActionSource.VOICE, mode = ExecutionMode.LIVE,
            taskId = "T1", stepId = "S1", confirmationId = "C3",
            expectedPackageName = pkg, targetAnchor = observedNode.toAnchor(),
        )
        assertTrue(voiceOutcome is CuaConfirmedOutcome.Rejected)
    }

    @Test
    fun `nav back is r0 while home and recents are r1 and sensitive screens stay r2`() = runBlocking {
        val normal = screen(listOf(node(1, text = "正文", clickable = false)))
        val backAssess = CuaRiskGate.assess(RilAction.Nav(NavTarget.BACK), context(normal))
        assertEquals(ActionRisk.R0, backAssess.risk)
        assertTrue(CuaRiskGate.allowsUnattendedGesture(backAssess, ExecutionMode.LIVE))
        assertEquals(ActionRisk.R0, CuaRiskGate.enforcePipelinePolicy(RilAction.Nav(NavTarget.BACK), backAssess).risk)

        val backDriver = FakeDriver()
        val backTurn = pipeline(normal, backDriver)
            .executeTurn(listOf(RilAction.Nav(NavTarget.BACK)), ExecutionMode.LIVE, pkg)
        assertTrue(backTurn is CuaTurnOutcome.Completed)
        assertEquals(listOf(NavTarget.BACK), backDriver.navTargets)

        listOf(NavTarget.HOME, NavTarget.RECENTS).forEach { target ->
            val action = RilAction.Nav(target)
            val a = CuaRiskGate.assess(action, context(normal, switchesApp = true))
            assertEquals("nav $target must be R1 because it leaves current app", ActionRisk.R1, a.risk)
            assertTrue(a.requiresManualConfirmation)
            assertFalse(a.autoExecutable)
            assertFalse(CuaRiskGate.isConfirmationUiAllowed(a, ActionSource.VOICE))

            val driver = FakeDriver()
            val turn = pipeline(normal, driver)
                .executeTurn(listOf(action), ExecutionMode.LIVE, pkg)
            assertTrue("nav $target LIVE must await confirmation: $turn", turn is CuaTurnOutcome.AwaitingConfirmation)
            assertTrue(driver.navTargets.isEmpty())

            // 干跑仅高亮预览，绝不触发全局导航。
            val dryDriver = FakeDriver()
            val dry = pipeline(normal, dryDriver)
                .executeTurn(listOf(action), ExecutionMode.DRY_RUN, pkg)
            assertTrue(dry is CuaTurnOutcome.Completed)
            assertTrue(dryDriver.navTargets.isEmpty())

            // 手动确认后真实调用 performGlobalAction 对应的驱动一次并落台账。
            val grant = CuaRiskGate.issueConfirmationGrant(
                a, action, context(normal, switchesApp = true), ActionSource.IN_APP,
            )
            assertNotNull("grant for confirmed $target", grant)
            val confirmDriver = FakeDriver()
            val confirmLedger = FakeLedger()
            val pipe = CuaPipelineExecutor(FixedScreens(normal), confirmDriver, FakeGuide(), confirmLedger)
            val confirmed = pipe.executeConfirmedAction(
                action = action, grant = grant!!, source = ActionSource.IN_APP, mode = ExecutionMode.LIVE,
                taskId = "TN", stepId = "SN", confirmationId = "CN-$target",
                expectedPackageName = pkg,
            )
            assertTrue("confirmed $target must succeed: $confirmed", confirmed is CuaConfirmedOutcome.Succeeded)
            assertEquals(listOf(target), confirmDriver.navTargets)
            assertEquals(1, confirmLedger.events.count { it.startsWith("SUCCEEDED:") })
        }

        // 敏感收银台界面上 BACK / HOME / tap_text 一律 R2 交还，不被导航放行绕过。
        val cashier = screen(listOf(node(1, text = "收银台"), node(2, text = "返回")))
        assertEquals(ActionRisk.R2, CuaRiskGate.assess(RilAction.Nav(NavTarget.BACK), context(cashier)).risk)
        assertEquals(ActionRisk.R2, CuaRiskGate.assess(RilAction.Nav(NavTarget.HOME), context(cashier)).risk)
        assertEquals(ActionRisk.R2, CuaRiskGate.assess(RilAction.TapText("返回"), context(cashier)).risk)
    }

    @Test
    fun `action fingerprints distinguish tap text payloads and nav targets`() {
        val rev = ScreenRevision(3L)
        assertNotEquals(
            CuaRiskGate.actionFingerprint(RilAction.TapText("搜索"), pkg, rev),
            CuaRiskGate.actionFingerprint(RilAction.TapText("确定"), pkg, rev),
        )
        assertNotEquals(
            CuaRiskGate.actionFingerprint(RilAction.Nav(NavTarget.HOME), pkg, rev),
            CuaRiskGate.actionFingerprint(RilAction.Nav(NavTarget.BACK), pkg, rev),
        )
    }

    @Test
    fun `orchestrator registers full target cards for tap text and nav without auto executing`() = runBlocking {
        val s = screen(listOf(node(1, text = "详情", clickable = true)))
        val screens = FixedScreens(s)
        listOf("«tap_text!\"详情\"»" to "详情", "«nav!home»" to "系统桌面").forEach { (ril, expectedInCard) ->
            CuaConfirmationRegistry.clear()
            val driver = FakeDriver()
            val host = FakeHost()
            val pipeline = CuaPipelineExecutor(screens, driver, FakeGuide(), FakeLedger())
            val launcher = AppLaunchExecutor(
                resolver = object : PackageResolver {
                    override fun isInstalled(packageName: String) = true
                },
                driver = object : AppLaunchDriver {
                    override fun hasLaunchIntent(packageName: String) = true
                    override fun start(packageName: String) = Unit
                },
                probe = object : ForegroundProbe {
                    override suspend fun currentPackage(): String? = pkg
                },
            )
            val orch = CuaTurnOrchestrator(
                screenProvider = screens, guide = FakeGuide(), pipeline = pipeline,
                appLauncher = launcher,
                packageResolver = object : PackageResolver { override fun isInstalled(packageName: String) = true },
                modelClient = FakeModel(listOf(ril)), taskHost = host, scope = scope,
            ).apply { setMode(ExecutionMode.LIVE) }

            orch.startTurnLoop("TASK-CARD-$ril", "测试动作").join()
            assertEquals(1, host.confirmations.size)
            val card = host.confirmations.single()
            assertTrue(card.actionTarget.contains(expectedInCard) || card.actionContent.contains(expectedInCard))
            assertFalse(card.actionContent.contains("..."))
            assertFalse(card.contentTruncatedOrEllipsis())
            assertEquals(0, driver.tapTextCount)
            assertTrue(driver.navTargets.isEmpty())
        }
    }

    private fun ConfirmationRequest.contentTruncatedOrEllipsis(): Boolean =
        actionContent.contains("…") || actionTarget.contains("…")
}
