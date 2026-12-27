package com.xiaod.agent.core.cua

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Base64
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xiaod.agent.core.AgentEngine
import com.xiaod.agent.core.AppPreferences
import com.xiaod.agent.core.data.LlmMessageEntity
import com.xiaod.agent.core.data.LlmSessionEntity
import com.xiaod.agent.core.data.XiaoDDatabase
import com.xiaod.agent.core.engine.SimulatedAgentExecutor
import com.xiaod.agent.core.llm.DeepSeekAgentExecutor
import com.xiaod.agent.core.llm.DeepSeekClient
import com.xiaod.agent.core.llm.DeepSeekConfig
import com.xiaod.agent.core.llm.LlmRepository
import com.xiaod.agent.core.model.ActionSource
import com.xiaod.agent.core.model.ConfirmationActionType
import com.xiaod.agent.core.model.ConfirmationRequest
import com.xiaod.agent.core.model.ConfirmationStatus
import com.xiaod.agent.core.model.LedgerStatus
import com.xiaod.agent.core.model.PlannedStep
import com.xiaod.agent.core.model.TaskAction
import com.xiaod.agent.core.model.TaskPhase
import com.xiaod.agent.core.state.TaskStateRepository
import com.xiaod.agent.notify.NotificationController
import com.xiaod.agent.notify.TaskActionReceiver
import com.xiaod.agent.notify.isNotificationInlineConfirmSafe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 阶段 C / GStack 整改补充仪器测试（**全部纯合成数据，绝不触碰 `SecureKeyStore`、不读写生产 Room 数据库文件、不发网络请求、不启动录屏**）。
 *
 * - P0-2：`decide` 对 0 框 OTP 与移位 `MaskPlan` 拒发，有效 OTP 涂黑后模型 JPEG 像素中心 RGB≤4；
 * - P2-6 / S-C-08③：直接调用 `TaskActionReceiver.onReceive` 内部使用的同一策略闸 `decideNotificationActionGate`（同步返回结果，非异步等待假 PENDING），
 *   含脏卡拒收与 `REJECT`/`CANCEL` 正控放行，并核对 `newIntent` 的 `EXTRA_*` extras 齐全；
 * - P0-3 / P2-7 / S-C-10①：用独立 **Room 内存数据库** `Room.inMemoryDatabaseBuilder` 注入 `STARTED` 台账 + 另一张无关 PENDING 旧卡，
 *   通过真实 `TaskStateRepository.start() → initializeLocked → recoverTask` 恢复链验证生成 `uncertainRecovery=true` 核对卡、
 *   卡面身份/目标全部以台账及其原卡为准、不串旧卡字段、不自动重放，且「核实完成」处置可命中台账。测试结束即关闭并丢弃内存库。
 */
@RunWith(AndroidJUnit4::class)
class PhaseCSupplementalInstrumentedTest {

    private fun solidBitmap(width: Int, height: Int, color: Int): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    private fun plan(
        pkg: String = "com.demo.app",
        nodes: List<UiNodeItem>,
        screenWidth: Int = 1080,
        screenHeight: Int = 2400,
    ) = AndroidSecureMask.sanitizeScreen(
        UiScreenSnapshot(
            packageName = pkg,
            screenRevision = ScreenRevision(1L),
            nodes = nodes,
            windowTitle = "订单详情",
            screenWidth = screenWidth,
            screenHeight = screenHeight,
        ),
    )

    @Test
    fun p02EgressRejectsEmptyBoundsAndShiftedMaskPlans() {
        val label = UiNodeItem(id = 1, text = "验证码", bounds = IntBounds(20, 200, 220, 260))
        val zeroBounds = UiNodeItem(id = 2, text = "482910", bounds = IntBounds(0, 0, 0, 0))
        val screen0 = UiScreenSnapshot(
            packageName = "com.demo.app",
            screenRevision = ScreenRevision(1L),
            nodes = listOf(label, zeroBounds),
            screenWidth = 1080,
            screenHeight = 2400,
        )
        val p0 = AndroidSecureMask.sanitizeScreen(screen0)
        val t = AndroidSecureMask.ScreenToBitmapTransform(1080, 2400, 540, 1200)
        assertFalse(p0.captureAllowed)
        assertTrue(
            CuaVisionEgressGate.decide(
                p0.copy(captureAllowed = true, blackoutRequired = false),
                t,
                frameAvailable = true,
                frameAllBlack = false,
                flagSecureConfirmed = true,
            ) is CuaVisionEgressGate.EgressDecision.Reject,
        )

        val otpOk = zeroBounds.copy(bounds = IntBounds(240, 200, 480, 260))
        val pOk = AndroidSecureMask.sanitizeScreen(screen0.copy(nodes = listOf(label, otpOk)))
        val shifted = pOk.copy(maskBounds = listOf(IntBounds(800, 1800, 1000, 2000)))
        assertTrue(
            CuaVisionEgressGate.decide(shifted, t, true, false, flagSecureConfirmed = true)
                is CuaVisionEgressGate.EgressDecision.Reject,
        )
    }

    @Test
    fun p02ValidOtpBlackInModelJpeg() {
        val label = UiNodeItem(id = 1, text = "验证码", bounds = IntBounds(20, 100, 110, 130))
        val otp = UiNodeItem(id = 2, text = "482910", bounds = IntBounds(120, 100, 240, 130))
        val p = plan(nodes = listOf(label, otp), screenWidth = 540, screenHeight = 1200)
        val bmp = solidBitmap(540, 1200, Color.WHITE)
        var decoded: Bitmap? = null
        try {
            val r = CuaVisionFrameSanitizer.processSoftwareBitmap(
                plan = p,
                softwareBitmap = bmp,
                windowBounds = IntBounds(0, 0, 540, 1200),
                screenWidth = 540,
                screenHeight = 1200,
                flagSecureConfirmed = true,
                expectedPackageName = "com.demo.app",
            )
            assertTrue("expect Ready but was $r", r is VisionCaptureResult.Ready)
            val bytes = Base64.decode((r as VisionCaptureResult.Ready).frame.jpegBase64, Base64.DEFAULT)
            val out = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            decoded = out
            assertNotNull(out)
            out!!
            // processSoftwareBitmap 将 540x1200 按 maxLongSide=960 以 0.8 降为 432x960 输出；
            // OTP 黑框映射后为 [96,80,192,104)，标签黑框为 [16,80,88,104)，margin 默认 0。
            assertEquals(432, out.width)
            assertEquals(960, out.height)
            // R2 P2-3：中心探针 (144,92)：所在 8x8 块行 y=88..95 整块纯黑，距上下黑框边界均 >=11px 无振铃。
            val center = out.getPixel(144, 92)
            assertTrue(
                "OTP center must be pure black RGB<=4 after render",
                Color.red(center) <= 4 && Color.green(center) <= 4 && Color.blue(center) <= 4,
            )
            // 白底探针 (144,50)：位于黑框顶边 y=80 上方 30px（所在 8x8 块行 y=48..55 整块全白，且不在标签黑框 x∈[16,88) 内）。
            assertTrue("outside white probe red>235", Color.red(out.getPixel(144, 50)) > 235)
        } finally {
            decoded?.let { if (!it.isRecycled) it.recycle() }
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    @Test
    fun notificationConfirmGateRejectsBlindCardsWithPositiveControl() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        fun card(id: String, target: String, content: String, summary: String) = ConfirmationRequest(
            id = id,
            taskId = "TASK-SYNTH-1",
            stepId = "S1",
            actionId = "ACT-$id",
            title = "确认",
            actionSummary = summary,
            detail = "合成详情",
            actionType = ConfirmationActionType.EXTERNAL_ACTION,
            actionTarget = target,
            actionContent = content,
            actionFingerprint = "FP-$id",
            status = ConfirmationStatus.PENDING,
            createdAt = 1L,
        )

        val typeTextCard = card(
            id = "C-TYPE",
            target = "com.demo · 输入框 #1",
            content = "向输入框输入文本（共 30 字）：" + "秘".repeat(30),
            summary = "向输入框「输入框 #1」输入文本（共 30 字）",
        )
        val shortSummaryCard = card(
            id = "C-SHORT",
            target = "妈妈",
            content = "今晚回家吃饭",
            summary = "向「妈妈」发送「今晚回家吃饭」",
        )

        // 负向判据（全部同步直调 onReceive 共用的策略闸，不存在「异步尚未跑完导致假 PENDING」窗口）。
        val negCases = listOf(
            TaskActionReceiver.decideNotificationActionGate(
                TaskAction.CONFIRM, false, "TASK-SYNTH-1", typeTextCard.id, typeTextCard.actionFingerprint, typeTextCard,
            ),
            TaskActionReceiver.decideNotificationActionGate(
                TaskAction.CONFIRM, false, "TASK-SYNTH-1", shortSummaryCard.id, shortSummaryCard.actionFingerprint, shortSummaryCard,
            ),
            TaskActionReceiver.decideNotificationActionGate(
                TaskAction.CONFIRM, false, "TASK-SYNTH-1", "WRONG-ID", shortSummaryCard.actionFingerprint, shortSummaryCard,
            ),
            TaskActionReceiver.decideNotificationActionGate(
                TaskAction.CONFIRM, true, "TASK-SYNTH-1", shortSummaryCard.id, shortSummaryCard.actionFingerprint, shortSummaryCard,
            ),
        )
        negCases.forEach { decision -> assertFalse("负向卡/参数不得放行: ${decision.reasonCode}", decision.allowed) }
        assertFalse(isNotificationInlineConfirmSafe(shortSummaryCard, shortSummaryCard.actionSummary, false))

        // 正控（证明策略函数按 action 分支真实执行，而非恒 false）：REJECT 与锁屏下 CANCEL 均放行。
        val posReject = TaskActionReceiver.decideNotificationActionGate(
            TaskAction.REJECT, false, "TASK-SYNTH-1", typeTextCard.id, typeTextCard.actionFingerprint, typeTextCard,
        )
        val posCancelLocked = TaskActionReceiver.decideNotificationActionGate(
            TaskAction.CANCEL, true, "TASK-SYNTH-1", "", null, null,
        )
        assertTrue("REJECT 正控必须放行", posReject.allowed)
        assertTrue("锁屏下 CANCEL（急停）正控必须放行", posCancelLocked.allowed)

        // Intent 工厂 extras 完整性：确认 `TaskActionReceiver` 实际读取的 EXTRA_ACTION 等 extra 全部存在。
        val intent = TaskActionReceiver.newIntent(
            context,
            "TASK-SYNTH-1",
            typeTextCard.id,
            TaskAction.CONFIRM,
            typeTextCard.actionFingerprint,
        )
        assertEquals(TaskActionReceiver.ACTION_CONFIRM, intent.action)
        assertEquals("CONFIRM", intent.getStringExtra(TaskActionReceiver.EXTRA_ACTION))
        assertEquals("TASK-SYNTH-1", intent.getStringExtra(TaskActionReceiver.EXTRA_TASK_ID))
        assertEquals(typeTextCard.id, intent.getStringExtra(TaskActionReceiver.EXTRA_CONFIRMATION_ID))
        assertEquals(typeTextCard.actionFingerprint, intent.getStringExtra(TaskActionReceiver.EXTRA_ACTION_FINGERPRINT))
    }

    @Test
    fun recoveryStartedLedgerInMemoryReconcilesWithLedgerIdentity() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, XiaoDDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repo1 = TaskStateRepository(db, scope1)
            val task = repo1.createTask(
                prompt = "合成恢复测试",
                title = "台账恢复测试",
                plannedSteps = listOf(
                    PlannedStep(
                        title = "页面浏览",
                        detail = "浏览目标页（非 externalAction 步骤以覆盖直达 CUA 台账归属）",
                        externalAction = false,
                        actionSummary = "浏览页面",
                        actionDetail = "浏览页面",
                        actionType = ConfirmationActionType.EXTERNAL_ACTION,
                    ),
                ),
            )
            val nonExternalStepId = db.agentDao().steps(task.id).single().id

            // 1) 先建未决台账真正对应的原确认卡 ledgerConf，随后将其置为已确认终态（重启前已确认执行中强杀）。
            val ledgerConf = requireNotNull(
                repo1.requestConfirmation(
                    taskId = task.id,
                    stepId = nonExternalStepId,
                    actionId = "cua-ledger-action-xyz",
                    title = "手动确认点击",
                    actionSummary = "向按钮点击发送问候",
                    detail = "真正目标详情",
                    actionType = ConfirmationActionType.EXTERNAL_ACTION,
                    actionTarget = "真正未决目标按钮",
                    actionContent = "真正未决目标正文",
                ),
            )
            val ledgerConfEntity = requireNotNull(db.agentDao().confirmation(ledgerConf.id))
            db.agentDao().updateConfirmation(
                ledgerConfEntity.copy(
                    status = ConfirmationStatus.CONFIRMED.name,
                    resolvedAt = System.currentTimeMillis(),
                ),
            )

            // 2) 再造一张与台账非同一动作的旧 PENDING 卡 confOld（模拟主脑 externalStep 旧卡 vs CUA 未决台账并存）。
            val oldConf = requireNotNull(
                repo1.requestConfirmation(
                    taskId = task.id,
                    stepId = null,
                    actionId = "old-unrelated-card-action",
                    title = "DeepSeek 请求执行外部动作",
                    actionSummary = "向「旧卡错误目标」执行「旧卡错误正文」",
                    detail = "旧卡详情",
                    actionType = ConfirmationActionType.SEND_MESSAGE,
                    actionTarget = "旧卡错误目标",
                    actionContent = "旧卡错误正文",
                ),
            )
            assertEquals(oldConf.id, db.agentDao().pendingConfirmation(task.id)?.id)

            // 3) 写入非 externalAction 步骤（cua_turn_0）的 STARTED 台账（指向 ledgerConf.id，actionId 与 ledgerConf 一致、与 oldConf 不同）。
            val ledgerActionId = "cua-ledger-action-xyz"
            val reservation = repo1.reserveExternalAction(
                taskId = task.id,
                stepId = "cua_turn_0",
                confirmationId = ledgerConf.id,
                actionType = "EXTERNAL_ACTION",
                actionId = ledgerActionId,
                actionTarget = "真正未决目标按钮",
                actionContent = "真正未决目标正文",
                actionFingerprint = ledgerConf.actionFingerprint,
            )
            assertTrue("前置：STARTED 台账必须写入成功", reservation.created)
            assertEquals(LedgerStatus.STARTED.name, db.agentDao().ledgerByAction(task.id, ledgerActionId)?.status)

            // 模拟进程重启：新建仓库实例并触发真实 start() -> initializeLocked -> recoverTask。
            val repo2 = TaskStateRepository(db, scope2)
            repo2.start()
            withTimeout(10_000L) { repo2.awaitReady() }

            val recoveredTask = repo2.getTask(task.id)
            assertNotNull(recoveredTask)
            assertEquals(TaskPhase.WAITING_CONFIRMATION, recoveredTask!!.phase)
            assertEquals(false, repo2.recovery.value?.shouldResume)

            val card = repo2.pendingConfirmation(task.id)
            assertNotNull("STARTED 未决台账必须生成核对卡（P0-3）", card)
            card!!
            assertTrue(card.uncertainRecovery)
            assertEquals("中断核对：动作结果未知", card.title)
            // P2-7：动作身份与目标正文均来自台账及其归属原卡，绝不串无关旧卡 confOld 字段。
            assertEquals(ledgerActionId, card.actionId)
            assertEquals(ledgerConf.actionFingerprint, card.actionFingerprint)
            assertEquals("真正未决目标按钮", card.actionTarget)
            assertEquals("真正未决目标正文", card.actionContent)
            assertNotEquals(oldConf.resolvedActionId, card.resolvedActionId)
            assertFalse(card.actionTarget.contains("旧卡错误目标"))
            assertFalse(card.actionContent.contains("旧卡错误正文"))
            assertTrue("卡详情应说明存在非本台账的历史卡", card.detail.contains("与本次未决台账非同一动作"))

            // 台账仍为未决 STARTED，未自动重放、未擅自改 SUCCEEDED。
            assertEquals(
                LedgerStatus.STARTED.name,
                db.agentDao().ledgerByAction(task.id, ledgerActionId)?.status,
            )

            // 用户手动「我已核实完成·继续」：按修复后的卡 actionId 能找到对应台账，返回 true 且不触发任何动作重放（只改台账/卡状态）。
            val resolved = repo2.resolveUncertainAction(
                taskId = task.id,
                confirmationId = card.id,
                verifiedSucceeded = true,
                source = ActionSource.IN_APP,
            )
            assertTrue("卡 actionId 与台账一致时手动核实必须成功（不再静默 false）", resolved)
            assertEquals(
                LedgerStatus.SUCCEEDED.name,
                db.agentDao().ledgerByAction(task.id, ledgerActionId)?.status,
            )

            // 追加场景 B（R2 P2-1 真实 Room 验证）：关联台账已非未决态（SUCCEEDED）但卡仍 PENDING 时，
            // 点「我已核实完成」返回 false（只 1 条原因气泡），再点「中止并取消」返回 true 且卡/任务进 REJECTED、原台账不改写。
            val task2 = repo2.createTask(
                prompt = "合成非未决台账中止分支测试",
                title = "中止分支测试",
                plannedSteps = listOf(
                    PlannedStep(
                        title = "步骤A",
                        detail = "普通步骤",
                        externalAction = false,
                        actionSummary = "步骤A",
                        actionDetail = "步骤A",
                        actionType = ConfirmationActionType.EXTERNAL_ACTION,
                    ),
                ),
            )
            val step2 = db.agentDao().steps(task2.id).single()
            val conf2 = requireNotNull(
                repo2.requestConfirmation(
                    taskId = task2.id,
                    stepId = step2.id,
                    actionId = "already-done-action",
                    title = "中断核对",
                    actionSummary = "历史核对动作",
                    detail = "核对详情",
                    actionType = ConfirmationActionType.EXTERNAL_ACTION,
                    actionTarget = "历史目标",
                    actionContent = "历史正文",
                ),
            )
            val res2 = repo2.reserveExternalAction(
                taskId = task2.id,
                stepId = step2.id,
                confirmationId = conf2.id,
                actionType = "EXTERNAL_ACTION",
                actionId = "already-done-action",
                actionTarget = "历史目标",
                actionContent = "历史正文",
            )
            assertTrue(res2.created)
            val led2Id = res2.ledger!!.id
            repo2.markLedgerSucceeded(led2Id, "原动作此前已成功")
            // 确保任务相位与 activeConfirmationId 精确满足核对卡前置
            val t2Entity = db.agentDao().task(task2.id)!!
            db.agentDao().updateTask(
                t2Entity.copy(phase = TaskPhase.WAITING_CONFIRMATION.name, activeConfirmationId = conf2.id),
            )

            val chatBeforeVerified = db.agentDao().assistantChatContents(task2.id).size
            val verifiedOnNonUncertain = repo2.resolveUncertainAction(
                taskId = task2.id,
                confirmationId = conf2.id,
                verifiedSucceeded = true,
                source = ActionSource.IN_APP,
            )
            assertFalse("台账已 SUCCEEDED 非未决态时，核实完成必须拒绝返回 false", verifiedOnNonUncertain)
            assertEquals(ConfirmationStatus.PENDING.name, db.agentDao().confirmation(conf2.id)?.status)
            assertEquals(TaskPhase.WAITING_CONFIRMATION, repo2.getTask(task2.id)?.phase)
            assertEquals(
                "非未决拒绝路径仓库层只写 1 条具体原因气泡（无重复气泡）",
                chatBeforeVerified + 1,
                db.agentDao().assistantChatContents(task2.id).size,
            )

            val chatBeforeAbort = db.agentDao().assistantChatContents(task2.id).size
            val abortedOnNonUncertain = repo2.resolveUncertainAction(
                taskId = task2.id,
                confirmationId = conf2.id,
                verifiedSucceeded = false,
                source = ActionSource.IN_APP,
            )
            assertTrue("R2 P2-1 修复：非未决台账下点「中止并取消」必须返回 true（消除自指循环）", abortedOnNonUncertain)
            assertEquals(ConfirmationStatus.REJECTED.name, db.agentDao().confirmation(conf2.id)?.status)
            assertEquals(TaskPhase.REJECTED, repo2.getTask(task2.id)?.phase)
            assertEquals("中止不得改写原台账状态", LedgerStatus.SUCCEEDED.name, db.agentDao().ledger(led2Id)?.status)
            assertEquals("中止分支只追加 1 条中止确认气泡", chatBeforeAbort + 1, db.agentDao().assistantChatContents(task2.id).size)
        } finally {
            scope1.cancel()
            scope2.cancel()
            // P3-11：关闭内存库前先等已启动的后台协程子项退出，避免 close 后迟到查询抛 database is closed。
            runBlocking {
                withTimeoutOrNull(2_000L) {
                    scope1.coroutineContext[Job]?.children?.forEach { it.join() }
                    scope2.coroutineContext[Job]?.children?.forEach { it.join() }
                }
            }
            db.close()
        }
    }

    // ==================================================================
    // R3 全量开放审计整改（Round 3）跨层集成回归（真实 Room + 真实 AgentEngine）
    // ==================================================================

    private fun buildEngineForR3(
        context: android.content.Context,
        db: XiaoDDatabase,
        repo: TaskStateRepository,
        scope: CoroutineScope,
    ): AgentEngine {
        val llm = LlmRepository(database = db, scope = scope)
        val prefs = AppPreferences(context)
        val notifications = NotificationController(context, prefs)
        val executor = SimulatedAgentExecutor(repository = repo, scope = scope, stepDelayMs = 30L, externalDelayMs = 30L)
        val deepSeek = DeepSeekAgentExecutor(
            repository = repo,
            llm = llm,
            client = DeepSeekClient(),
            configProvider = { DeepSeekConfig(apiKey = null, offlineMode = true) },
            scope = scope,
        )
        return AgentEngine(
            context = context,
            repository = repo,
            executor = executor,
            deepSeek = deepSeek,
            llm = llm,
            prefs = prefs,
            notifications = notifications,
            scope = scope,
        )
    }

    private suspend fun closeInMemoryDb(db: XiaoDDatabase, vararg scopes: CoroutineScope) {
        scopes.forEach { it.cancel() }
        runBlocking {
            withTimeoutOrNull(2_000L) {
                scopes.forEach { scope ->
                    scope.coroutineContext[Job]?.children?.forEach { it.join() }
                }
            }
        }
        runCatching { db.close() }
    }

    /**
     * R3 P2-1 跨层集成（真正拉起 AgentEngine.ensureExecution → resumeExecutorForLocked 决策层 + 真实 Room recoverTask）：
     * 1) CUA 任务带 STARTED 未决台账 → 恢复建出 uncertainRecovery 核对卡 → 冷启动 ensureExecution 后任务不得被取消、卡仍 PENDING；
     * 2) 普通无内存凭证 CUA 确认卡（非 uncertainRecovery）→ 仍必须按阶段 A 设计 CANCEL_STALE_CUA 诚实取消（安全策略不破）。
     */
    @Test
    fun r3CrossLayerColdStartKeepsUncertainRecoveryCardAndStillCancelsStaleCuaCard() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, XiaoDDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val swallow = kotlinx.coroutines.CoroutineExceptionHandler { _, _ -> }
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO + swallow)
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO + swallow)
        val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined + swallow)
        try {
            val repo1 = TaskStateRepository(db, scope1)
            val task = repo1.createTask(
                prompt = "手机操控合成恢复测试",
                title = "手机操控：合成恢复测试",
                plannedSteps = listOf(
                    PlannedStep(
                        title = "脱敏页面观察与动作规划",
                        detail = "合成 CUA 步骤",
                        externalAction = false,
                        actionSummary = "合成 CUA 动作",
                        actionDetail = "合成 CUA 动作详情",
                        actionType = ConfirmationActionType.EXTERNAL_ACTION,
                    ),
                ),
            )
            val oldCard = requireNotNull(
                repo1.requestConfirmation(
                    taskId = task.id,
                    stepId = "cua_turn_0",
                    actionId = "cua-r3-action",
                    title = "手动确认点击",
                    actionSummary = "点击合成按钮",
                    detail = "合成详情",
                    actionType = ConfirmationActionType.EXTERNAL_ACTION,
                    actionTarget = "合成目标",
                    actionContent = "合成正文",
                ),
            )
            val reservation = repo1.reserveExternalAction(
                taskId = task.id,
                stepId = "cua_turn_0",
                confirmationId = oldCard.id,
                actionType = "EXTERNAL_ACTION",
                actionId = "cua-r3-action",
                actionTarget = "合成目标",
                actionContent = "合成正文",
                actionFingerprint = oldCard.actionFingerprint,
            )
            assertTrue("前置：STARTED 未决台账必须写入成功", reservation.created)

            // 模拟冷启动：新仓库实例 start() → initializeLocked → recoverTask 建出 uncertainRecovery 核对卡。
            val repo2 = TaskStateRepository(db, scope2)
            repo2.start()
            withTimeout(10_000L) { repo2.awaitReady() }
            val uncertainCard = requireNotNull(repo2.pendingConfirmation(task.id))
            assertTrue("前置：恢复必须建出 uncertainRecovery 核对卡", uncertainCard.uncertainRecovery)
            assertEquals(TaskPhase.WAITING_CONFIRMATION, repo2.getTask(task.id)?.phase)

            // 真正拉起 AgentEngine.ensureExecution()（AgentTaskService onCreate/onStartCommand 同一入口）。
            val engine = buildEngineForR3(context, db, repo2, engineScope)
            engine.ensureExecution()
            // 屏障：同 engineMutex 排一条空操作任务并 join，确保 ensureExecution 锁内决策已完成（Unconfined 先入锁，顺序确定）。
            val barrier = engine.resolveTaskAction(TaskAction.CANCEL, "XD-NO-SUCH-TASK-R3", null, ActionSource.IN_APP)
            withTimeout(10_000L) { barrier.join() }

            val afterTask = requireNotNull(repo2.getTask(task.id))
            assertEquals("R3 P2-1：冷启动 ensureExecution 不得取消恢复出的核对任务", TaskPhase.WAITING_CONFIRMATION, afterTask.phase)
            val cardAfter = requireNotNull(repo2.pendingConfirmation(task.id))
            assertEquals("核对卡必须仍为 PENDING", ConfirmationStatus.PENDING, cardAfter.status)
            assertTrue(cardAfter.uncertainRecovery)
            assertEquals(uncertainCard.id, cardAfter.id)
            assertEquals("未决台账不得被改写", LedgerStatus.STARTED.name, db.agentDao().ledgerByAction(task.id, "cua-r3-action")?.status)
            assertEquals("P2-1：不得往内存 CuaConfirmationRegistry 塞 grant", false, CuaConfirmationRegistry.contains(cardAfter.id))

            // 场景 B：普通无内存凭证 CUA 确认卡（非 uncertainRecovery）→ 阶段 A 安全策略不变，仍诚实取消。
            val staleTask = repo2.createTask(
                prompt = "普通残留 CUA 卡测试",
                title = "手机操控：普通残留卡测试",
                plannedSteps = listOf(
                    PlannedStep(
                        title = "脱敏页面观察与动作规划",
                        detail = "合成 CUA 步骤",
                        externalAction = false,
                        actionSummary = "合成 CUA 动作",
                        actionDetail = "合成 CUA 动作详情",
                        actionType = ConfirmationActionType.EXTERNAL_ACTION,
                    ),
                ),
            )
            val staleCard = requireNotNull(
                repo2.requestConfirmation(
                    taskId = staleTask.id,
                    stepId = "cua_turn_0",
                    actionId = "cua-stale-action",
                    title = "手动确认点击",
                    actionSummary = "点击合成按钮",
                    detail = "合成详情",
                    actionType = ConfirmationActionType.EXTERNAL_ACTION,
                    actionTarget = "合成目标",
                    actionContent = "合成正文",
                ),
            )
            assertTrue(staleCard.isPending)
            assertFalse("前置：该卡不是 uncertainRecovery", staleCard.uncertainRecovery)
            engine.ensureExecution()
            val barrier2 = engine.resolveTaskAction(TaskAction.CANCEL, "XD-NO-SUCH-TASK-R3-B", null, ActionSource.IN_APP)
            withTimeout(10_000L) { barrier2.join() }

            val staleAfter = requireNotNull(repo2.getTask(staleTask.id))
            assertEquals("阶段 A 安全策略不破：普通无凭证 CUA 卡重启后仍须诚实取消", TaskPhase.CANCELLED, staleAfter.phase)
            assertTrue(
                "取消原因应为阶段 A 诚实文案: ${staleAfter.detail}",
                staleAfter.detail.contains("应用重启或手机操控执行上下文已丢失"),
            )
        } finally {
            engineScope.cancel()
            closeInMemoryDb(db, scope1, scope2)
        }
    }

    /**
     * R3 P2-2 跨层集成（真实 Room recoverTask + 真实 AgentEngine.resolveUncertainRecovery）：
     * 构造「主对话 operate_phone 已移交」的 DeepSeek 任务（普通标题、3 步骤、pendingToolCallsJson 已清空、工具结果为 dispatched_to_cua），
     * 带 STARTED 未决台账冷启动恢复出核对卡后，用户点「已核实完成·继续」→ 必须走 CUA 诚实收口（任务 CANCELLED），
     * 绝不调用模拟执行器假完成、绝不报「工具调用游标异常」。
     */
    @Test
    fun r3CrossLayerHandoverUncertainVerifiedClosesHonestlyWithoutSimulatorOrCursorError() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, XiaoDDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val swallow = kotlinx.coroutines.CoroutineExceptionHandler { _, _ -> }
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO + swallow)
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO + swallow)
        val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined + swallow)
        try {
            val repo1 = TaskStateRepository(db, scope1)
            val task = repo1.createTask(
                prompt = "帮我用手机点一份外卖",
                title = "帮我点外卖",
                plannedSteps = listOf(
                    PlannedStep(title = "检查本地上下文", detail = "只读检查", externalAction = false),
                    PlannedStep(
                        title = "执行外部动作",
                        detail = "手机操控待确认",
                        externalAction = true,
                        actionSummary = "手机操控",
                        actionDetail = "目标：外卖应用\n原因：需要确认",
                        actionType = ConfirmationActionType.EXTERNAL_ACTION,
                    ),
                    PlannedStep(title = "生成最终总结", detail = "总结", externalAction = false),
                ),
            )
            val step2 = db.agentDao().steps(task.id).single { it.stepIndex == 1 }
            val card = requireNotNull(
                repo1.requestConfirmation(
                    taskId = task.id,
                    stepId = step2.id,
                    actionId = "call_phone_r3",
                    toolCallId = "call_phone_r3",
                    title = "手机操控 · 待手动确认",
                    actionSummary = "手机操控",
                    detail = "目标：外卖应用\n正文：点一份外卖",
                    actionType = ConfirmationActionType.EXTERNAL_ACTION,
                    actionTarget = "外卖应用",
                    actionContent = "点一份外卖",
                    actionFingerprint = "fp-phone-r3",
                ),
            )
            val reservation = repo1.reserveExternalAction(
                taskId = task.id,
                stepId = step2.id,
                confirmationId = card.id,
                actionType = "DEEPSEEK_EXTERNAL_ACTION",
                actionId = "call_phone_r3",
                toolCallId = "call_phone_r3",
                actionTarget = "外卖应用",
                actionContent = "点一份外卖",
                actionFingerprint = "fp-phone-r3",
            )
            assertTrue(reservation.created)

            // 预置主对话 DeepSeek 会话：工具游标已清空（移交后 clearPendingTools），最后一条 tool 结果为 dispatched_to_cua。
            val now = System.currentTimeMillis()
            db.llmDao().insertSession(
                LlmSessionEntity(
                    taskId = task.id,
                    mode = "DEEPSEEK",
                    model = "deepseek-chat",
                    baseUrl = "https://api.deepseek.com",
                    credentialFingerprint = "fp-test",
                    roundIndex = 1,
                    pendingToolCallsJson = null,
                    pendingToolIndex = 0,
                    pendingConfirmationId = null,
                    contextSummary = null,
                    lastCompactedAt = null,
                    postCompactionPending = false,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
            db.llmDao().insertMessage(
                LlmMessageEntity(taskId = task.id, seq = 1, role = "user", content = "帮我用手机点一份外卖", toolCallsJson = null, toolCallId = null, name = null, compacted = false, createdAt = now),
            )
            db.llmDao().insertMessage(
                LlmMessageEntity(
                    taskId = task.id,
                    seq = 2,
                    role = "assistant",
                    content = null,
                    toolCallsJson = "[{\"id\":\"call_phone_r3\",\"name\":\"operate_phone\",\"arguments\":\"{\\\"goal\\\":\\\"点外卖\\\"}\"}]",
                    toolCallId = null,
                    name = null,
                    compacted = false,
                    createdAt = now,
                ),
            )
            db.llmDao().insertMessage(
                LlmMessageEntity(
                    taskId = task.id,
                    seq = 3,
                    role = "tool",
                    content = "{\"status\":\"dispatched_to_cua\",\"summary\":\"已移交真实手机操控流水线\"}",
                    toolCallsJson = null,
                    toolCallId = "call_phone_r3",
                    name = "operate_phone",
                    compacted = false,
                    createdAt = now,
                ),
            )

            // 模拟进程重启：recoverTask 走 STARTED 未决台账 → 建 uncertainRecovery 核对卡（stepId 为普通步骤 ID，非 cua_ 前缀）。
            val repo2 = TaskStateRepository(db, scope2)
            repo2.start()
            withTimeout(10_000L) { repo2.awaitReady() }
            val uncertainCard = requireNotNull(repo2.pendingConfirmation(task.id))
            assertTrue("前置：必须生成 uncertainRecovery 核对卡", uncertainCard.uncertainRecovery)
            assertEquals(TaskPhase.WAITING_CONFIRMATION, repo2.getTask(task.id)?.phase)
            val stepTitles = db.agentDao().steps(task.id).map { it.title }
            assertFalse(
                "前置：该任务标题/步骤不命中窄 CUA 标记（旧窄判据 isCuaTask=false 才会踩 P2-2）",
                CuaTaskMarker.isCuaTask(task.title, stepTitles),
            )
            assertFalse("前置：核对卡 stepId 非 cua_ 前缀", CuaConfirmationRegistry.isCuaStepId(uncertainCard.stepId))

            val engine = buildEngineForR3(context, db, repo2, engineScope)
            val callback = CompletableDeferred<Boolean>()
            engine.resolveUncertainRecovery(
                taskId = task.id,
                confirmationId = uncertainCard.id,
                verifiedSucceeded = true,
                source = ActionSource.IN_APP,
                onResult = { applied -> callback.complete(applied) },
            )
            assertTrue("核实完成处置必须回调 true", withTimeout(10_000L) { callback.await() })

            val afterTask = requireNotNull(repo2.getTask(task.id))
            assertEquals("R3 P2-2：移交任务核实完成后必须诚实收口为 CANCELLED（绝不落模拟器 COMPLETED）", TaskPhase.CANCELLED, afterTask.phase)
            assertTrue("收口文案应为诚实核实完成说明: ${afterTask.detail}", afterTask.detail.contains("已按你的核实记为完成"))
            assertEquals(LedgerStatus.SUCCEEDED.name, db.agentDao().ledgerByAction(task.id, "call_phone_r3")?.status)
            val bubbles = db.agentDao().assistantChatContents(task.id)
            assertTrue("仓库应已记录核实完成气泡", bubbles.any { it.contains("已按你的核实记为完成并继续") })
            assertFalse("绝不得出现工具调用游标异常", bubbles.any { it.contains("游标") })

            // 等待超过模拟执行器最短完成时间（30ms × 3 步），确认任务仍是 CANCELLED 而非被模拟器假完成。
            delay(500)
            assertEquals("绝不得落入模拟执行器假完成（COMPLETED）", TaskPhase.CANCELLED, repo2.getTask(task.id)?.phase)
        } finally {
            engineScope.cancel()
            closeInMemoryDb(db, scope1, scope2)
        }
    }

    /**
     * R3 P2-3：模拟仓库层抛非取消异常（关闭内存库）→ resolveUncertainRecovery 必须保证 onResult 恰好回调一次且为 false。
     */
    @Test
    fun r3ResolveUncertainRecoveryDeliversFalseExactlyOnceWhenRepositoryThrows() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, XiaoDDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val swallow = kotlinx.coroutines.CoroutineExceptionHandler { _, _ -> }
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + swallow)
        val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined + swallow)
        try {
            val repo = TaskStateRepository(db, repoScope)
            repo.start()
            withTimeout(10_000L) { repo.awaitReady() }
            val engine = buildEngineForR3(context, db, repo, engineScope)
            // 关闭内存库使后续 resolveUncertainAction / logSystem 抛出非取消异常。
            db.close()

            val count = java.util.concurrent.atomic.AtomicInteger(0)
            val values = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
            engine.resolveUncertainRecovery(
                taskId = "TASK-R3-ERR",
                confirmationId = "CFM-R3-ERR",
                verifiedSucceeded = true,
                source = ActionSource.IN_APP,
                onResult = { applied ->
                    values.add(applied)
                    count.incrementAndGet()
                },
            )
            val deadline = System.currentTimeMillis() + 5_000L
            while (count.get() == 0 && System.currentTimeMillis() < deadline) {
                delay(20)
            }
            delay(200)
            assertEquals("R3 P2-3：仓库异常时 onResult 必须恰好回调一次（防 submitting 永久锁死）", 1, count.get())
            assertEquals(listOf(false), values.toList())
        } finally {
            engineScope.cancel()
            closeInMemoryDb(db, repoScope)
        }
    }

    /**
     * R3 P3-02：普通确认卡 resolveConfirmation 未生效（指纹不符）→ onResult(false) 恰好一次、卡片保持 PENDING 可重试。
     */
    @Test
    fun r3NormalCardConfirmFailureDeliversFalseOnceAndKeepsCardPending() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, XiaoDDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val swallow = kotlinx.coroutines.CoroutineExceptionHandler { _, _ -> }
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + swallow)
        val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined + swallow)
        try {
            val repo = TaskStateRepository(db, repoScope)
            repo.start()
            withTimeout(10_000L) { repo.awaitReady() }
            val task = repo.createTask(
                prompt = "普通确认卡失败复位测试",
                title = "普通确认测试",
                plannedSteps = listOf(
                    PlannedStep(
                        title = "执行外部动作",
                        detail = "发送消息",
                        externalAction = true,
                        actionSummary = "发送消息",
                        actionDetail = "目标：好友\n正文：你好",
                        actionType = ConfirmationActionType.SEND_MESSAGE,
                    ),
                ),
            )
            val stepId = db.agentDao().steps(task.id).single().id
            val card = requireNotNull(
                repo.requestConfirmation(
                    taskId = task.id,
                    stepId = stepId,
                    actionId = "act-r3-normal",
                    title = "外部动作需要确认",
                    actionSummary = "发送消息",
                    detail = "目标：好友\n正文：你好",
                    actionType = ConfirmationActionType.SEND_MESSAGE,
                    actionTarget = "好友",
                    actionContent = "你好",
                    actionFingerprint = "fp-good-r3",
                ),
            )
            val engine = buildEngineForR3(context, db, repo, engineScope)
            val results = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
            val job = engine.resolveTaskAction(
                action = TaskAction.CONFIRM,
                taskId = task.id,
                confirmationId = card.id,
                source = ActionSource.IN_APP,
                expectedFingerprint = "fp-wrong-r3",
                onResult = { applied -> results.add(applied) },
            )
            withTimeout(10_000L) { job.join() }
            assertEquals("R3 P3-02：普通卡未生效必须回调 false 恰好一次", listOf(false), results.toList())
            assertEquals("指纹不符时卡片必须保持 PENDING 可重试", ConfirmationStatus.PENDING.name, db.agentDao().confirmation(card.id)?.status)
            assertEquals(TaskPhase.WAITING_CONFIRMATION, repo.getTask(task.id)?.phase)
        } finally {
            engineScope.cancel()
            closeInMemoryDb(db, repoScope)
        }
    }
}
