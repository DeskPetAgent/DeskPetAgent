package com.xiaod.agent.core.cua

import com.xiaod.agent.core.model.ActionSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §3.5 N-04 确认路由、台账与计数。
 *
 * 直接驱动生产类 [CuaPipelineExecutor] / [CuaRiskGate] / [AppLaunchExecutor]，
 * 假实现只提供「被调用计数」，不自建任何判定逻辑。
 */
class CuaPipelineExecutorTest {

    private class FakeDriver : CuaActionDriver {
        var clickCount = 0
        val clickedNodeIds = ArrayList<Int>()
        var tapPointCount = 0
        var scrollCount = 0
        var backCount = 0
        var typeCount = 0
        var failNext = false
        var throwCancellationOnClick = false

        override suspend fun click(node: UiNodeItem): CuaDriverResult {
            clickCount++
            clickedNodeIds.add(node.id)
            if (throwCancellationOnClick) throw CancellationException("cancelled_during_click")
            return if (failNext) CuaDriverResult.Failed("fake_click_failed") else CuaDriverResult.Ok
        }

        override suspend fun tapPoint(x: Int, y: Int): CuaDriverResult {
            tapPointCount++
            return CuaDriverResult.Ok
        }

        override suspend fun scroll(direction: ScrollDirection, amount: Float): CuaDriverResult {
            scrollCount++
            return CuaDriverResult.Ok
        }

        override suspend fun back(): CuaDriverResult {
            backCount++
            return CuaDriverResult.Ok
        }

        override suspend fun typeText(node: UiNodeItem, text: String): CuaDriverResult {
            typeCount++
            return CuaDriverResult.Ok
        }

        fun totalGestures(): Int = clickCount + tapPointCount + scrollCount + backCount + typeCount
    }

    private class FakeGuide : CuaGuideRenderer {
        var highlightCount = 0
        var clearCount = 0
        val labels = ArrayList<String>()

        override fun showHighlight(bounds: IntBounds, label: String) {
            highlightCount++
            labels.add(label)
        }

        override fun clearImmediately() {
            clearCount++
        }
    }

    private class FakeLedger : CuaLedgerSink {
        val events = ArrayList<String>()
        val actionIds = ArrayList<String>()
        private val reserved = HashSet<String>()
        private var nextId = 1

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
            actionIds.add(actionId)
            if (!reserved.add(actionFingerprint)) {
                events.add("RESERVE_DUPLICATE")
                return CuaLedgerReservation(false, null)
            }
            val id = "L${nextId++}"
            events.add("STARTED:$id")
            return CuaLedgerReservation(true, id)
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

    private class FakeScreens(private val queue: MutableList<UiScreenSnapshot?>) : CuaScreenProvider {
        override suspend fun captureLatest(): UiScreenSnapshot? =
            if (queue.size > 1) queue.removeAt(0) else queue.firstOrNull()
    }

    /**
     * 模拟真机无障碍服务：每次采样 `screenRevision` 严格自增（B1 根因），内容保持不变。
     */
    private class AutoIncrementScreens(
        private val nodes: List<UiNodeItem>,
        private val packageName: String = "com.demo.shop",
        private val truncated: Boolean = false,
        startRevision: Long = 1L,
    ) : CuaScreenProvider {
        private var revision = startRevision - 1L

        override suspend fun captureLatest(): UiScreenSnapshot {
            revision += 1L
            return UiScreenSnapshot(
                packageName = packageName,
                screenRevision = ScreenRevision(revision),
                nodes = nodes,
                screenWidth = 1080,
                screenHeight = 2400,
            )
        }

        override suspend fun captureResult(): CompressedScreenResult? {
            val snapshot = captureLatest()
            return CompressedScreenResult(
                snapshot = snapshot,
                truncated = truncated,
                droppedNodeCount = 0,
                maxDepthReached = false,
            )
        }
    }

    private class FakeLaunchDriver : AppLaunchDriver {
        var startCount = 0
        var hasIntent = true
        var throwOnStart = false

        override fun hasLaunchIntent(packageName: String): Boolean = hasIntent

        override fun start(packageName: String) {
            startCount++
            if (throwOnStart) throw IllegalStateException("start_failed")
        }
    }

    private class FakeProbe(private val pkg: String?) : ForegroundProbe {
        override suspend fun currentPackage(): String? = pkg
    }

    private class FakeResolver(
        private val installed: Boolean = true,
        private val throwOnQuery: Boolean = false,
    ) : PackageResolver {
        override fun isInstalled(packageName: String): Boolean {
            if (throwOnQuery) throw IllegalStateException("query_failed")
            return installed
        }
    }


    private fun runTurn(
        pipeline: CuaPipelineExecutor,
        actions: List<RilAction>,
        mode: ExecutionMode,
        expectedPackageName: String,
    ): CuaTurnOutcome = runBlocking { pipeline.executeTurn(actions, mode, expectedPackageName) }

    private fun runConfirmed(
        pipeline: CuaPipelineExecutor,
        action: RilAction,
        grant: ConfirmationGrant,
        source: ActionSource,
        mode: ExecutionMode,
        taskId: String,
        stepId: String,
        confirmationId: String,
        expectedPackageName: String,
        targetAnchor: CuaTargetAnchor? = null,
    ): CuaConfirmedOutcome = runBlocking {
        pipeline.executeConfirmedAction(
            action = action,
            grant = grant,
            source = source,
            mode = mode,
            taskId = taskId,
            stepId = stepId,
            confirmationId = confirmationId,
            expectedPackageName = expectedPackageName,
            targetAnchor = targetAnchor,
        )
    }

    private val pkg = "com.demo.shop"

    private fun screen(
        revision: Long,
        packageName: String = pkg,
        nodes: List<UiNodeItem>,
    ) = UiScreenSnapshot(
        packageName = packageName,
        screenRevision = ScreenRevision(revision),
        nodes = nodes,
        screenWidth = 1080,
        screenHeight = 2400,
    )

    private fun sendNode(id: Int = 1, enabled: Boolean = true) = UiNodeItem(
        id = id,
        text = "发送",
        clickable = true,
        enabled = enabled,
        bounds = IntBounds(0, 0, 200, 100),
    )

    private fun executor(
        screens: MutableList<UiScreenSnapshot?>,
        driver: FakeDriver,
        guide: FakeGuide,
        ledger: FakeLedger,
        launcher: AppLaunchExecutor? = null,
    ) = CuaPipelineExecutor(
        screenProvider = FakeScreens(screens),
        driver = driver,
        guide = guide,
        ledger = ledger,
        appLauncher = launcher,
    )

    private fun grant(action: RilAction, snapshot: UiScreenSnapshot, source: ActionSource): ConfirmationGrant {
        val context = RiskContext(
            screen = snapshot,
            expectedRevision = snapshot.screenRevision,
            expectedPackageName = snapshot.normalizedPackage,
            targetNode = null,
            switchesApp = action is RilAction.OpenApp,
            mode = ExecutionMode.LIVE,
        )
        val assessment = CuaRiskGate.assess(action, context)
        return requireNotNull(CuaRiskGate.issueConfirmationGrant(assessment, action, context, source))
    }

    @Test
    fun `unconfirmed cross app turn never launches or gestures`() {
        val driver = FakeDriver()
        val guide = FakeGuide()
        val ledger = FakeLedger()
        val launchDriver = FakeLaunchDriver()
        val launcher = AppLaunchExecutor(
            resolver = FakeResolver(),
            driver = launchDriver,
            probe = FakeProbe("com.sankuai.meituan"),
            timeoutMs = 0L,
            pollIntervalMs = 1L,
            sleeper = {},
        )
        val snapshot = screen(1L, nodes = listOf(sendNode()))
        val pipeline = executor(mutableListOf(snapshot), driver, guide, ledger, launcher)

        val outcome = runTurn(pipeline, 
            actions = listOf(RilAction.OpenApp("com.sankuai.meituan")),
            mode = ExecutionMode.LIVE,
            expectedPackageName = pkg,
        )

        assertTrue(outcome is CuaTurnOutcome.AwaitingConfirmation)
        assertEquals(0, driver.totalGestures())
        assertEquals("确认前 startActivity 计数必须为 0", 0, launchDriver.startCount)
        assertTrue(ledger.events.isEmpty())
    }

    @Test
    fun `voice source confirmation is rejected with zero execution`() {
        val driver = FakeDriver()
        val guide = FakeGuide()
        val ledger = FakeLedger()
        val snapshot = screen(1L, nodes = listOf(sendNode()))
        val action = RilAction.TapNode(1)
        val pipeline = executor(mutableListOf(snapshot), driver, guide, ledger)

        val outcome = runConfirmed(pipeline, 
            action = action,
            grant = grant(action, snapshot, ActionSource.IN_APP),
            source = ActionSource.VOICE,
            mode = ExecutionMode.LIVE,
            taskId = "T1",
            stepId = "S1",
            confirmationId = "C1",
            expectedPackageName = pkg,
        )

        assertTrue(outcome is CuaConfirmedOutcome.Rejected)
        assertEquals(0, driver.totalGestures())
        assertTrue(ledger.events.isEmpty())
    }

    @Test
    fun `dry run only highlights and never touches real driver`() {
        val driver = FakeDriver()
        val guide = FakeGuide()
        val ledger = FakeLedger()
        val snapshot = screen(1L, nodes = listOf(sendNode()))
        val pipeline = executor(mutableListOf(snapshot), driver, guide, ledger)

        val outcome = runTurn(pipeline, 
            actions = listOf(RilAction.TapNode(1), RilAction.Back),
            mode = ExecutionMode.DRY_RUN,
            expectedPackageName = pkg,
        )

        assertTrue(outcome is CuaTurnOutcome.Completed)
        assertEquals(0, driver.totalGestures())
        assertTrue("高亮回调必须正常触发", guide.highlightCount >= 2)
        assertTrue(guide.labels.any { it.startsWith("干跑") })
        assertTrue(ledger.events.isEmpty())
    }

    @Test
    fun `dry run confirmed action previews only and never executes`() {
        val driver = FakeDriver()
        val guide = FakeGuide()
        val ledger = FakeLedger()
        val snapshot = screen(1L, nodes = listOf(sendNode()))
        val action = RilAction.TapNode(1)
        val pipeline = executor(mutableListOf(snapshot), driver, guide, ledger)

        val outcome = runConfirmed(pipeline, 
            action = action,
            grant = grant(action, snapshot, ActionSource.IN_APP),
            source = ActionSource.IN_APP,
            mode = ExecutionMode.DRY_RUN,
            taskId = "T1",
            stepId = "S1",
            confirmationId = "C1",
            expectedPackageName = pkg,
        )

        assertTrue(outcome is CuaConfirmedOutcome.Rejected)
        assertEquals(0, driver.totalGestures())
        assertTrue(ledger.events.isEmpty())
    }

    @Test
    fun `confirmed action executes once and ledger goes started to succeeded`() {
        val driver = FakeDriver()
        val guide = FakeGuide()
        val ledger = FakeLedger()
        val snapshot = screen(1L, nodes = listOf(sendNode()))
        val action = RilAction.TapNode(1)
        val pipeline = executor(mutableListOf(snapshot), driver, guide, ledger)

        val outcome = runConfirmed(pipeline, 
            action = action,
            grant = grant(action, snapshot, ActionSource.IN_APP),
            source = ActionSource.IN_APP,
            mode = ExecutionMode.LIVE,
            taskId = "T1",
            stepId = "S1",
            confirmationId = "C1",
            expectedPackageName = pkg,
        )

        assertTrue(outcome is CuaConfirmedOutcome.Succeeded)
        assertEquals("真实驱动执行计数必须为 1", 1, driver.clickCount)
        assertEquals(listOf("STARTED:L1", "SUCCEEDED:L1"), ledger.events)
    }

    @Test
    fun `driver failure is recorded as failed not succeeded`() {
        val driver = FakeDriver().apply { failNext = true }
        val guide = FakeGuide()
        val ledger = FakeLedger()
        val snapshot = screen(1L, nodes = listOf(sendNode()))
        val action = RilAction.TapNode(1)
        val pipeline = executor(mutableListOf(snapshot), driver, guide, ledger)

        val outcome = runConfirmed(pipeline, 
            action = action,
            grant = grant(action, snapshot, ActionSource.IN_APP),
            source = ActionSource.IN_APP,
            mode = ExecutionMode.LIVE,
            taskId = "T1",
            stepId = "S1",
            confirmationId = "C1",
            expectedPackageName = pkg,
        )

        assertTrue(outcome is CuaConfirmedOutcome.Failed)
        assertEquals(listOf("STARTED:L1", "FAILED:L1"), ledger.events)
    }

    @Test
    fun `revision auto increment with unchanged content succeeds and executes once`() {
        // B1 回归：真机每次重采 screenRevision 必然自增；内容/目标不变时必须能消费 grant 并真实执行 1 次。
        val driver = FakeDriver()
        val guide = FakeGuide()
        val ledger = FakeLedger()
        val observed = screen(1L, nodes = listOf(sendNode()))
        val action = RilAction.TapNode(1)
        val issued = grant(action, observed, ActionSource.IN_APP)
        val provider = AutoIncrementScreens(nodes = listOf(sendNode()), startRevision = 2L)
        val pipeline = CuaPipelineExecutor(provider, driver, guide, ledger)

        val outcome = runConfirmed(
            pipeline,
            action = action,
            grant = issued,
            source = ActionSource.IN_APP,
            mode = ExecutionMode.LIVE,
            taskId = "T1",
            stepId = "S1",
            confirmationId = "C1",
            expectedPackageName = pkg,
            targetAnchor = sendNode().toAnchor(),
        )

        assertTrue("内容未变时确认后必须成功执行而不是 Stale", outcome is CuaConfirmedOutcome.Succeeded)
        assertEquals("手动确认后手势计数必须为 1", 1, driver.clickCount)
        assertEquals(listOf("STARTED:L1", "SUCCEEDED:L1"), ledger.events)
        assertEquals("台账 actionId 必须统一为签发时指纹", issued.actionFingerprint, ledger.actionIds.single())
    }

    @Test
    fun `revision auto increment with changed target text is stale with zero gesture`() {
        val driver = FakeDriver()
        val guide = FakeGuide()
        val ledger = FakeLedger()
        val observed = screen(1L, nodes = listOf(sendNode()))
        val action = RilAction.TapNode(1)
        val changed = sendNode().copy(text = "查看详情")
        val pipeline = executor(mutableListOf(screen(2L, nodes = listOf(changed))), driver, guide, ledger)

        val outcome = runConfirmed(
            pipeline,
            action = action,
            grant = grant(action, observed, ActionSource.IN_APP),
            source = ActionSource.IN_APP,
            mode = ExecutionMode.LIVE,
            taskId = "T1",
            stepId = "S1",
            confirmationId = "C1",
            expectedPackageName = pkg,
            targetAnchor = sendNode().toAnchor(),
        )

        assertTrue(outcome is CuaConfirmedOutcome.Stale)
        assertEquals(CuaPipelineExecutor.REASON_TARGET_NODE_CHANGED, (outcome as CuaConfirmedOutcome.Stale).reason)
        assertEquals(0, driver.totalGestures())
        assertTrue("作废不得写台账", ledger.events.isEmpty())
    }

    @Test
    fun `revision auto increment with bounds moved beyond tolerance is stale with zero gesture`() {
        val driver = FakeDriver()
        val guide = FakeGuide()
        val ledger = FakeLedger()
        val observed = screen(1L, nodes = listOf(sendNode()))
        val action = RilAction.TapNode(1)
        val moved = sendNode().copy(bounds = IntBounds(20, 0, 220, 100))
        val pipeline = executor(mutableListOf(screen(2L, nodes = listOf(moved))), driver, guide, ledger)

        val outcome = runConfirmed(
            pipeline,
            action = action,
            grant = grant(action, observed, ActionSource.IN_APP),
            source = ActionSource.IN_APP,
            mode = ExecutionMode.LIVE,
            taskId = "T1",
            stepId = "S1",
            confirmationId = "C1",
            expectedPackageName = pkg,
            targetAnchor = sendNode().toAnchor(),
        )

        assertTrue(outcome is CuaConfirmedOutcome.Stale)
        assertEquals(0, driver.totalGestures())
        assertTrue(ledger.events.isEmpty())
    }

    @Test
    fun `revision auto increment with swapped target id never clicks wrong button`() {
        val driver = FakeDriver()
        val guide = FakeGuide()
        val ledger = FakeLedger()
        val observed = screen(1L, nodes = listOf(sendNode()))
        val action = RilAction.TapNode(1)
        // 同 id、同 bounds，但文案被换成另一个按钮：锚点不匹配必须作废，绝不点错按钮。
        val swapped = UiNodeItem(
            id = 1,
            text = "查看详情",
            clickable = true,
            bounds = IntBounds(0, 0, 200, 100),
        )
        val pipeline = executor(mutableListOf(screen(2L, nodes = listOf(swapped))), driver, guide, ledger)

        val outcome = runConfirmed(
            pipeline,
            action = action,
            grant = grant(action, observed, ActionSource.IN_APP),
            source = ActionSource.IN_APP,
            mode = ExecutionMode.LIVE,
            taskId = "T1",
            stepId = "S1",
            confirmationId = "C1",
            expectedPackageName = pkg,
            targetAnchor = sendNode().toAnchor(),
        )

        assertTrue(outcome is CuaConfirmedOutcome.Stale)
        assertEquals("绝不能点到被调包的按钮", 0, driver.totalGestures())
        assertTrue(ledger.events.isEmpty())
    }

    @Test
    fun `revision auto increment with renumbered target id clicks the anchored node`() {
        val driver = FakeDriver()
        val guide = FakeGuide()
        val ledger = FakeLedger()
        val observed = screen(1L, nodes = listOf(sendNode()))
        val action = RilAction.TapNode(1)
        // 压缩序号漂移（id 1 → 5）但锚点 viewId/文案/bounds 完全一致：
        // B1 锚点重定位必须把动作重映射到最新 id 并真实点击该目标，而不是误报 target_node_mismatch 作废。
        val renumbered = sendNode().copy(id = 5)
        val issued = grant(action, observed, ActionSource.IN_APP)
        val pipeline = executor(mutableListOf(screen(2L, nodes = listOf(renumbered))), driver, guide, ledger)

        val outcome = runConfirmed(
            pipeline,
            action = action,
            grant = issued,
            source = ActionSource.IN_APP,
            mode = ExecutionMode.LIVE,
            taskId = "T1",
            stepId = "S1",
            confirmationId = "C1",
            expectedPackageName = pkg,
            targetAnchor = sendNode().toAnchor(),
        )

        assertTrue("编号漂移但锚点一致时必须成功执行而不是 Stale", outcome is CuaConfirmedOutcome.Succeeded)
        assertEquals(1, driver.clickCount)
        assertEquals("必须点击最新快照中的真实目标 id=5", listOf(5), driver.clickedNodeIds)
        assertEquals("台账 actionId 仍为签发时指纹", issued.actionFingerprint, ledger.actionIds.single())
    }

    @Test
    fun `foreground package jump after confirmation invalidates execution with zero count`() {
        val driver = FakeDriver()
        val guide = FakeGuide()
        val ledger = FakeLedger()
        val observed = screen(1L, nodes = listOf(sendNode()))
        val jumped = screen(1L, packageName = "com.other.app", nodes = listOf(sendNode()))
        val action = RilAction.TapNode(1)
        val pipeline = executor(mutableListOf(jumped), driver, guide, ledger)

        val outcome = runConfirmed(pipeline, 
            action = action,
            grant = grant(action, observed, ActionSource.IN_APP),
            source = ActionSource.IN_APP,
            mode = ExecutionMode.LIVE,
            taskId = "T1",
            stepId = "S1",
            confirmationId = "C1",
            expectedPackageName = pkg,
        )

        assertTrue(outcome is CuaConfirmedOutcome.Stale)
        assertEquals(0, driver.totalGestures())
        assertTrue(ledger.events.isEmpty())
    }

    @Test
    fun `repeated confirmation with same grant does not replay`() {
        val driver = FakeDriver()
        val guide = FakeGuide()
        val ledger = FakeLedger()
        val snapshot = screen(1L, nodes = listOf(sendNode()))
        val action = RilAction.TapNode(1)
        val sharedGrant = grant(action, snapshot, ActionSource.IN_APP)
        val pipeline = executor(mutableListOf(snapshot), driver, guide, ledger)

        val first = runConfirmed(pipeline, 
            action, sharedGrant, ActionSource.IN_APP, ExecutionMode.LIVE,
            "T1", "S1", "C1", pkg,
        )
        val second = runConfirmed(pipeline, 
            action, sharedGrant, ActionSource.IN_APP, ExecutionMode.LIVE,
            "T1", "S1", "C1", pkg,
        )

        assertTrue(first is CuaConfirmedOutcome.Succeeded)
        assertTrue(second is CuaConfirmedOutcome.Stale)
        assertEquals("重复点击确认不重放", 1, driver.clickCount)
    }

    @Test
    fun `repeated confirmation with fresh grant is blocked by ledger reservation`() {
        val driver = FakeDriver()
        val guide = FakeGuide()
        val ledger = FakeLedger()
        val snapshot = screen(1L, nodes = listOf(sendNode()))
        val action = RilAction.TapNode(1)
        val pipeline = executor(mutableListOf(snapshot), driver, guide, ledger)

        val first = runConfirmed(pipeline, 
            action, grant(action, snapshot, ActionSource.IN_APP), ActionSource.IN_APP,
            ExecutionMode.LIVE, "T1", "S1", "C1", pkg,
        )
        val second = runConfirmed(pipeline, 
            action, grant(action, snapshot, ActionSource.IN_APP), ActionSource.IN_APP,
            ExecutionMode.LIVE, "T1", "S1", "C1", pkg,
        )

        assertTrue(first is CuaConfirmedOutcome.Succeeded)
        assertTrue(second is CuaConfirmedOutcome.Failed)
        assertEquals(1, driver.clickCount)
        assertTrue(ledger.events.contains("RESERVE_DUPLICATE"))
    }

    @Test
    fun `disabled target node fails honestly without fake success`() {
        val driver = FakeDriver()
        val guide = FakeGuide()
        val ledger = FakeLedger()
        val snapshot = screen(1L, nodes = listOf(sendNode(enabled = false)))
        val action = RilAction.TapNode(1)
        val pipeline = executor(mutableListOf(snapshot), driver, guide, ledger)

        val outcome = runConfirmed(pipeline, 
            action, grant(action, snapshot, ActionSource.IN_APP), ActionSource.IN_APP,
            ExecutionMode.LIVE, "T1", "S1", "C1", pkg,
        )

        assertTrue(outcome is CuaConfirmedOutcome.Failed)
        assertEquals("禁用节点不得触发真实驱动", 0, driver.totalGestures())
        assertTrue(ledger.events.isEmpty())
    }

    @Test
    fun `r2 payment target hands back to human without execution`() {
        val driver = FakeDriver()
        val guide = FakeGuide()
        val ledger = FakeLedger()
        val payment = UiNodeItem(
            id = 1,
            text = "确认支付",
            clickable = true,
            bounds = IntBounds(0, 0, 200, 100),
        )
        val snapshot = screen(1L, nodes = listOf(payment))
        val pipeline = executor(mutableListOf(snapshot), driver, guide, ledger)

        val outcome = runTurn(pipeline, 
            actions = listOf(RilAction.TapNode(1)),
            mode = ExecutionMode.LIVE,
            expectedPackageName = pkg,
        )

        assertTrue(outcome is CuaTurnOutcome.HumanTakeover)
        assertEquals(0, driver.totalGestures())
    }

    @Test
    fun `live tap on benign or permission label requires manual confirmation`() {
        // F1：LIVE 下无人值守自动执行仅限只读/滚动/返回；普通良性按钮与权限弹窗按钮都必须挂 R1 确认卡、0 自动点击。
        listOf("查看详情", "允许", "仅在使用中允许").forEach { label ->
            val driver = FakeDriver()
            val guide = FakeGuide()
            val ledger = FakeLedger()
            val node = UiNodeItem(
                id = 1,
                text = label,
                clickable = true,
                bounds = IntBounds(0, 0, 200, 100),
            )
            val snapshot = screen(1L, nodes = listOf(node))
            val pipeline = executor(mutableListOf(snapshot), driver, guide, ledger)

            val outcome = runTurn(
                pipeline,
                actions = listOf(RilAction.TapNode(1)),
                mode = ExecutionMode.LIVE,
                expectedPackageName = pkg,
            )

            assertTrue("「$label」必须挂手动确认而不是自动点击", outcome is CuaTurnOutcome.AwaitingConfirmation)
            val awaiting = outcome as CuaTurnOutcome.AwaitingConfirmation
            assertEquals(CuaRiskGate.REASON_R1_TAP_MANUAL, awaiting.assessment.reason)
            assertTrue(awaiting.assessment.requiresManualConfirmation)
            assertEquals("「$label」不得被无人值守自动点击", 0, driver.clickCount)
        }
    }

    @Test
    fun `system permission dialog package hands back to human with zero gesture`() {
        // F1 顺手加固：系统权限授权弹窗直接交还真人，小 D 不代点「允许」。
        val driver = FakeDriver()
        val guide = FakeGuide()
        val ledger = FakeLedger()
        val permissionNode = UiNodeItem(
            id = 1,
            text = "允许",
            clickable = true,
            bounds = IntBounds(0, 0, 200, 100),
        )
        val snapshot = screen(
            revision = 1L,
            packageName = "com.android.permissioncontroller",
            nodes = listOf(permissionNode),
        )
        val pipeline = executor(mutableListOf(snapshot), driver, guide, ledger)

        val outcome = runTurn(
            pipeline,
            actions = listOf(RilAction.TapNode(1)),
            mode = ExecutionMode.LIVE,
            expectedPackageName = "com.android.permissioncontroller",
        )

        assertTrue(outcome is CuaTurnOutcome.HumanTakeover)
        assertEquals(
            CuaPipelineExecutor.REASON_SYSTEM_PERMISSION_DIALOG,
            (outcome as CuaTurnOutcome.HumanTakeover).reason,
        )
        assertEquals("系统权限弹窗不得有任何自动手势", 0, driver.totalGestures())
        assertTrue(ledger.events.isEmpty())
    }

    @Test
    fun `missing screen fails closed`() {
        val driver = FakeDriver()
        val guide = FakeGuide()
        val ledger = FakeLedger()
        val pipeline = executor(mutableListOf(null), driver, guide, ledger)

        val outcome = runTurn(pipeline, 
            actions = listOf(RilAction.Back),
            mode = ExecutionMode.LIVE,
            expectedPackageName = pkg,
        )

        assertTrue(outcome is CuaTurnOutcome.ScreenUnavailable)
        assertEquals(0, driver.totalGestures())
    }

    @Test
    fun `live type text on normal editable field awaits manual confirmation with zero input`() {
        // B6：普通输入框 TypeText 在 LIVE 下不再 R0 自动写入，必须挂 R1 手动确认卡。
        val editable = UiNodeItem(
            id = 1,
            text = "",
            viewId = "et_search",
            editable = true,
            clickable = false,
            bounds = IntBounds(0, 0, 600, 100),
        )
        val driver = FakeDriver()
        val guide = FakeGuide()
        val ledger = FakeLedger()
        val pipeline = executor(mutableListOf(screen(1L, nodes = listOf(editable))), driver, guide, ledger)

        val outcome = runTurn(pipeline, listOf(RilAction.TypeText(1, "东方财富")), ExecutionMode.LIVE, pkg)

        assertTrue(outcome is CuaTurnOutcome.AwaitingConfirmation)
        val awaiting = outcome as CuaTurnOutcome.AwaitingConfirmation
        assertTrue(awaiting.assessment.requiresManualConfirmation)
        assertEquals(CuaRiskGate.REASON_R1_TYPE_TEXT, awaiting.assessment.reason)
        assertEquals("普通输入框不得无人值守自动写入", 0, driver.typeCount)
        assertEquals(0, driver.totalGestures())
        assertTrue(ledger.events.isEmpty())
    }

    @Test
    fun `live type text with control char is rejected without blind confirmation card`() {
        val editable = UiNodeItem(
            id = 1,
            text = "",
            viewId = "et_search",
            editable = true,
            bounds = IntBounds(0, 0, 600, 100),
        )
        val driver = FakeDriver()
        val guide = FakeGuide()
        val ledger = FakeLedger()
        val pipeline = executor(mutableListOf(screen(1L, nodes = listOf(editable))), driver, guide, ledger)

        val outcome = runTurn(pipeline, listOf(RilAction.TypeText(1, "第一行\n第二行")), ExecutionMode.LIVE, pkg)

        assertTrue(outcome is CuaTurnOutcome.Blocked)
        assertEquals(
            CuaPipelineExecutor.REASON_TYPE_TEXT_CONTROL_CHAR_REJECTED,
            (outcome as CuaTurnOutcome.Blocked).reason,
        )
        assertEquals(0, driver.typeCount)
    }

    @Test
    fun `truncated screen blocks unattended blind tap point`() {
        val driver = FakeDriver()
        val guide = FakeGuide()
        val ledger = FakeLedger()
        val provider = AutoIncrementScreens(nodes = listOf(sendNode()), truncated = true)
        val pipeline = CuaPipelineExecutor(provider, driver, guide, ledger)

        val outcome = runTurn(pipeline, listOf(RilAction.TapPoint(500, 500)), ExecutionMode.LIVE, pkg)

        assertTrue(outcome is CuaTurnOutcome.Blocked)
        assertEquals(
            CuaPipelineExecutor.REASON_SCREEN_TRUNCATED_REOBSERVE,
            (outcome as CuaTurnOutcome.Blocked).reason,
        )
        assertEquals(0, driver.tapPointCount)
    }

    @Test
    fun `non truncated scroll and back still execute automatically as r0`() {
        val benign = UiNodeItem(id = 1, text = "列表", bounds = IntBounds(0, 0, 1080, 2000))
        val driver = FakeDriver()
        val guide = FakeGuide()
        val ledger = FakeLedger()
        val provider = AutoIncrementScreens(nodes = listOf(benign), truncated = false)
        val pipeline = CuaPipelineExecutor(provider, driver, guide, ledger)

        val outcome = runTurn(
            pipeline,
            listOf(RilAction.Scroll(ScrollDirection.DOWN, 0.6f), RilAction.Back),
            ExecutionMode.LIVE,
            pkg,
        )

        assertTrue(outcome is CuaTurnOutcome.Completed)
        assertEquals(1, driver.scrollCount)
        assertEquals(1, driver.backCount)
    }

    @Test
    fun `confirmed tap point on truncated screen is rejected with zero gestures`() {
        val driver = FakeDriver()
        val guide = FakeGuide()
        val ledger = FakeLedger()
        val observed = screen(1L, nodes = listOf(sendNode()))
        val action = RilAction.TapPoint(500, 500)
        val issued = grant(action, observed, ActionSource.IN_APP)
        val provider = AutoIncrementScreens(nodes = listOf(sendNode()), truncated = true, startRevision = 2L)
        val pipeline = CuaPipelineExecutor(provider, driver, guide, ledger)

        val outcome = runConfirmed(
            pipeline,
            action = action,
            grant = issued,
            source = ActionSource.IN_APP,
            mode = ExecutionMode.LIVE,
            taskId = "T1",
            stepId = "S1",
            confirmationId = "C1",
            expectedPackageName = pkg,
        )

        assertTrue(outcome is CuaConfirmedOutcome.Rejected)
        assertEquals(
            CuaPipelineExecutor.REASON_SCREEN_TRUNCATED_REOBSERVE,
            (outcome as CuaConfirmedOutcome.Rejected).reason,
        )
        assertEquals(0, driver.totalGestures())
        assertTrue(ledger.events.isEmpty())
    }

    @Test
    fun `driver cancellation rethrows and marks ledger unknown instead of swallowing`() {
        // P2-D：驱动取消必须原样重抛 CE（先据实把台账记为 unknown），不得被当成普通失败继续走后续分支。
        val driver = FakeDriver().apply { throwCancellationOnClick = true }
        val guide = FakeGuide()
        val ledger = FakeLedger()
        val snapshot = screen(1L, nodes = listOf(sendNode()))
        val action = RilAction.TapNode(1)
        val pipeline = executor(mutableListOf(snapshot), driver, guide, ledger)

        val result = runCatching {
            runConfirmed(
                pipeline,
                action = action,
                grant = grant(action, snapshot, ActionSource.IN_APP),
                source = ActionSource.IN_APP,
                mode = ExecutionMode.LIVE,
                taskId = "T1",
                stepId = "S1",
                confirmationId = "C1",
                expectedPackageName = pkg,
            )
        }

        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals(listOf("STARTED:L1", "UNKNOWN:L1"), ledger.events)
    }

    @Test
    fun `confirmed tap point turns stale when landing button changes within same package`() {
        // F1b：同包内跳页换了落点下的按钮（screenRevision 自增）→ 必须 Stale、0 手势。
        val driver = FakeDriver()
        val guide = FakeGuide()
        val ledger = FakeLedger()
        val observedNode = UiNodeItem(
            id = 1,
            text = "查看详情",
            clickable = true,
            bounds = IntBounds(400, 1100, 700, 1300),
        )
        val observed = screen(1L, nodes = listOf(observedNode))
        val action = RilAction.TapPoint(500, 500) // → 像素 (540, 1200)，落在 observedNode 内
        val issued = grant(action, observed, ActionSource.IN_APP)
        val jumped = screen(2L, nodes = listOf(observedNode.copy(text = "立即转账")))
        val pipeline = executor(mutableListOf(jumped), driver, guide, ledger)

        val outcome = runConfirmed(
            pipeline,
            action = action,
            grant = issued,
            source = ActionSource.IN_APP,
            mode = ExecutionMode.LIVE,
            taskId = "T1",
            stepId = "S1",
            confirmationId = "C1",
            expectedPackageName = pkg,
        )

        assertTrue("同包跳页导致落点按钮变化必须作废", outcome is CuaConfirmedOutcome.Stale)
        assertEquals(0, driver.totalGestures())
        assertTrue(ledger.events.isEmpty())
    }

    @Test
    fun `confirmed tap point still executes when only text outside landing node changes`() {
        // F1b：落点外的行情数字跳动（落点按钮不变）不得误作废。
        val driver = FakeDriver()
        val guide = FakeGuide()
        val ledger = FakeLedger()
        val landing = UiNodeItem(
            id = 1,
            text = "查看详情",
            clickable = true,
            bounds = IntBounds(400, 1100, 700, 1300),
        )
        val price = UiNodeItem(id = 2, text = "¥99.00", bounds = IntBounds(0, 0, 300, 80))
        val observed = screen(1L, nodes = listOf(landing, price))
        val action = RilAction.TapPoint(500, 500)
        val issued = grant(action, observed, ActionSource.IN_APP)
        val latest = screen(2L, nodes = listOf(landing, price.copy(text = "¥101.50")))
        val pipeline = executor(mutableListOf(latest), driver, guide, ledger)

        val outcome = runConfirmed(
            pipeline,
            action = action,
            grant = issued,
            source = ActionSource.IN_APP,
            mode = ExecutionMode.LIVE,
            taskId = "T1",
            stepId = "S1",
            confirmationId = "C1",
            expectedPackageName = pkg,
        )

        assertTrue("落点外文本变化不得误作废", outcome is CuaConfirmedOutcome.Succeeded)
        assertEquals(1, driver.tapPointCount)
    }

    @Test
    fun `extra truncated prompt blocks blind tap point even when capture itself is not truncated`() {
        // F5：Prompt 因预算省略节点行（extraTruncated=true）时，即使压缩器未截断也拦截盲坐标点击。
        val driver = FakeDriver()
        val guide = FakeGuide()
        val ledger = FakeLedger()
        val provider = AutoIncrementScreens(nodes = listOf(sendNode()), truncated = false)
        val pipeline = CuaPipelineExecutor(provider, driver, guide, ledger)

        val outcome = runBlocking {
            pipeline.executeTurn(
                actions = listOf(RilAction.TapPoint(500, 500)),
                mode = ExecutionMode.LIVE,
                expectedPackageName = pkg,
                extraTruncated = true,
            )
        }

        assertTrue(outcome is CuaTurnOutcome.Blocked)
        assertEquals(
            CuaPipelineExecutor.REASON_SCREEN_TRUNCATED_REOBSERVE,
            (outcome as CuaTurnOutcome.Blocked).reason,
        )
        assertEquals(0, driver.tapPointCount)
    }
}
