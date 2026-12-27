package com.xiaod.agent.core.cua

import com.xiaod.agent.core.engine.InterruptionVerifier
import com.xiaod.agent.core.engine.RecoveryDecision
import com.xiaod.agent.core.llm.DeepSeekToolPolicy
import com.xiaod.agent.core.llm.ToolRoundBudgetTracker
import com.xiaod.agent.core.model.ActionSource
import com.xiaod.agent.core.model.ConfirmationActionType
import com.xiaod.agent.core.model.ConfirmationRequest
import com.xiaod.agent.core.model.ConfirmationStatus
import com.xiaod.agent.core.model.ExecutionLedger
import com.xiaod.agent.core.model.LedgerStatus
import com.xiaod.agent.core.model.TaskAction
import com.xiaod.agent.core.model.TaskPhase
import com.xiaod.agent.core.model.TaskRecord
import com.xiaod.agent.core.state.RecoveryPlan
import com.xiaod.agent.notify.collapsedNotificationTextForConfirm
import com.xiaod.agent.notify.isNotificationInlineConfirmSafe
import com.xiaod.agent.notify.shouldShowInlineConfirm
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 原 v5 审计实锤 P0/P1 与实操阻断升级 + 阶段 C 修正版安全回归测试（全部放在新增测试类中，0 修改 tracked 基线类）。
 */
class V5AndPhaseCSecurityRegressionTest {

    // ------------------------------------------------------------------
    // P0-1 工具双字段错位：严格未知键拒绝，唯一解码对象同时生卡/指纹/派发
    // ------------------------------------------------------------------

    @Test
    fun `P0-1 operate_phone rejects target content mix and unknown keys`() {
        // 合法 goal + app
        val clean = DeepSeekToolPolicy.decodeOperatePhoneArgs(
            JSONObject().put("goal", "给妈妈发消息").put("app", "微信"),
        )
        assertNotNull(clean)
        assertEquals("给妈妈发消息", clean!!.goal)
        assertEquals("微信", clean.appQuery)
        assertEquals("微信", clean.target)
        assertEquals("给妈妈发消息", clean.content)

        // 同时传 target/content 与 app/goal → 一律拒绝（不再出现卡显 A 派发 B）
        assertNull(
            DeepSeekToolPolicy.decodeOperatePhoneArgs(
                JSONObject()
                    .put("target", "微信").put("content", "给妈妈发消息")
                    .put("app", "支付宝").put("goal", "转账给陌生人"),
            ),
        )
        // 单独传 target/content 给 operate_phone 同样拒绝（杜绝双字段任一混用）
        assertNull(
            DeepSeekToolPolicy.decodeOperatePhoneArgs(
                JSONObject().put("target", "微信").put("goal", "给妈妈发消息"),
            ),
        )
        assertNull(
            DeepSeekToolPolicy.decodeOperatePhoneArgs(
                JSONObject().put("content", "正文").put("goal", "给妈妈发消息"),
            ),
        )
        // 任意未知键、非字符串类型、_parse_error、空 goal、超长 goal 一律拒绝
        assertNull(DeepSeekToolPolicy.decodeOperatePhoneArgs(JSONObject().put("goal", "点一下").put("evilKey", 1)))
        assertNull(DeepSeekToolPolicy.decodeOperatePhoneArgs(JSONObject().put("goal", "点一下").put("reason", "解释")))
        assertNull(DeepSeekToolPolicy.decodeOperatePhoneArgs(JSONObject().put("goal", JSONObject().put("x", 1))))
        assertNull(DeepSeekToolPolicy.decodeOperatePhoneArgs(JSONObject().put("goal", 12345)))
        assertNull(DeepSeekToolPolicy.decodeOperatePhoneArgs(JSONObject().put("goal", "   ")))
        assertNull(DeepSeekToolPolicy.decodeOperatePhoneArgs(JSONObject().put("goal", "长".repeat(2_001))))
        assertNull(DeepSeekToolPolicy.decodeOperatePhoneArgs(JSONObject().put("goal", "a").put("_parse_error", true)))
        assertNull(DeepSeekToolPolicy.decodeOperatePhoneArgs(null))

        // 改 app 或 goal 任一字段，从 decoded 算的指纹都必须改变（不会改了 app/goal 指纹却不变）
        val base = clean!!
        val baseFp = DeepSeekToolPolicy.fingerprintForOperatePhone("T1", "call1", base)
        assertNotEquals(
            baseFp,
            DeepSeekToolPolicy.fingerprintForOperatePhone("T1", "call1", base.copy(appQuery = "支付宝")),
        )
        assertNotEquals(
            baseFp,
            DeepSeekToolPolicy.fingerprintForOperatePhone("T1", "call1", base.copy(goal = "给妈妈发视频")),
        )
    }

    @Test
    fun `P0-1 execute_external_action rejects goal app mix unknown keys nulls and malformed json`() {
        val ok = DeepSeekToolPolicy.decodeExternalActionArgs(
            JSONObject().put("action", "send_message").put("target", "妈妈").put("content", "吃饭").put("reason", "问候"),
        )
        assertNotNull(ok)
        assertEquals("妈妈", DeepSeekToolPolicy.targetOf(ok!!.canonicalJson()))
        assertEquals("吃饭", DeepSeekToolPolicy.contentOf(ok.canonicalJson()))

        // 反向混入 goal/app 或未知键一律拒绝
        assertNull(
            DeepSeekToolPolicy.decodeExternalActionArgs(
                JSONObject().put("target", "妈妈").put("content", "吃饭").put("goal", "真目标"),
            ),
        )
        assertNull(
            DeepSeekToolPolicy.decodeExternalActionArgs(
                JSONObject().put("target", "妈妈").put("app", "支付宝"),
            ),
        )
        assertNull(DeepSeekToolPolicy.decodeExternalActionArgs(JSONObject().put("target", "妈妈").put("unknown", "x")))
        assertNull(DeepSeekToolPolicy.decodeExternalActionArgs(null))

        // P3-24：真实畸形 JSON 字符串解析失败（JSONObject 抛 JSONException 或返回 _parse_error 兜底对象）→ decode 均返回 null。
        val malformedSamples = listOf(
            "{not valid json at all",
            "{\"action\":\"send_message\",",
            "{\"action\": \"send_message\", \"target\": }",
            "",
        )
        for (raw in malformedSamples) {
            val parsed = runCatching { JSONObject(raw) }.getOrNull()
            assertNull("畸形 JSON 不应产生合法解码对象: $raw", DeepSeekToolPolicy.decodeExternalActionArgs(parsed))
        }
        assertNull(
            DeepSeekToolPolicy.decodeExternalActionArgs(
                JSONObject().put("_parse_error", "bad").put("action", "send_message").put("target", "妈妈"),
            ),
        )
        // P2-8：null 值键、空 action/target、{} 一律拒绝。
        assertNull(DeepSeekToolPolicy.decodeExternalActionArgs(JSONObject()))
        assertNull(
            DeepSeekToolPolicy.decodeExternalActionArgs(
                JSONObject().put("action", JSONObject.NULL).put("target", "妈妈"),
            ),
        )
        assertNull(
            DeepSeekToolPolicy.decodeExternalActionArgs(
                JSONObject().put("action", "send_message").put("target", ""),
            ),
        )
    }

    // ------------------------------------------------------------------
    // P0-2 敏感节点无有效遮罩黑块覆盖时整图 fail-closed 拒发
    // ------------------------------------------------------------------

    private val gateTransform = AndroidSecureMask.ScreenToBitmapTransform(
        sourceWidth = 1080,
        sourceHeight = 2400,
        bitmapWidth = 540,
        bitmapHeight = 1200,
    )

    @Test
    fun `P0-2 OTP node with empty bounds gets zero Allow from both sanitizer and egress gate`() {
        val label = UiNodeItem(id = 1, text = "验证码", bounds = IntBounds(20, 200, 220, 260))
        val codeNoBounds = UiNodeItem(id = 2, text = "482910", bounds = IntBounds(0, 0, 0, 0))
        val screen = UiScreenSnapshot(
            packageName = "com.demo.app",
            screenRevision = ScreenRevision(1L),
            nodes = listOf(label, codeNoBounds),
            screenWidth = 1080,
            screenHeight = 2400,
        )
        val plan = AndroidSecureMask.sanitizeScreen(screen)
        assertTrue("前置：验证码数字节点已被标记敏感", 2 in plan.maskedNodeIds)
        assertFalse("含 0 框敏感节点时 plan.captureAllowed 必须 fail-closed", plan.captureAllowed)
        assertTrue(plan.blackoutRequired)

        val decision = CuaVisionEgressGate.decide(
            plan = plan,
            transform = gateTransform,
            frameAvailable = true,
            frameAllBlack = false,
            flagSecureConfirmed = true,
        )
        assertTrue("0 遮罩黑块覆盖敏感节点时 egress 严禁 Allow", decision is CuaVisionEgressGate.EgressDecision.Reject)

        // 即便恶意/旧代码强行 copy 回 captureAllowed=true/blackoutRequired=false，decide 的黑块完备性核验仍拒发。
        val forged = plan.copy(captureAllowed = true, blackoutRequired = false)
        val decision2 = CuaVisionEgressGate.decide(forged, gateTransform, true, false, flagSecureConfirmed = true)
        assertTrue(decision2 is CuaVisionEgressGate.EgressDecision.Reject)
        assertEquals("masked_node_empty_bounds", (decision2 as CuaVisionEgressGate.EgressDecision.Reject).reason)
    }

    @Test
    fun `P0-2 valid sensitive node fully covered by mask bounds is still allowed`() {
        val label = UiNodeItem(id = 1, text = "验证码", bounds = IntBounds(20, 200, 220, 260))
        val codeOk = UiNodeItem(id = 2, text = "482910", bounds = IntBounds(240, 200, 480, 260))
        val plan = AndroidSecureMask.sanitizeScreen(
            UiScreenSnapshot(
                packageName = "com.demo.app",
                screenRevision = ScreenRevision(1L),
                nodes = listOf(label, codeOk),
                screenWidth = 1080,
                screenHeight = 2400,
            ),
        )
        assertTrue(plan.captureAllowed)
        assertNull(AndroidSecureMask.uncoveredMaskCoverageReason(plan, gateTransform))
        assertTrue(
            CuaVisionEgressGate.decide(plan, gateTransform, true, false, flagSecureConfirmed = true)
                is CuaVisionEgressGate.EgressDecision.Allow,
        )

        // 覆盖矩形若被挪动到别处未覆盖敏感节点 → 判 Reject("masked_node_not_covered")。
        val shiftedMask = plan.copy(maskBounds = listOf(IntBounds(800, 1800, 1000, 2000)))
        assertNotNull(AndroidSecureMask.uncoveredMaskCoverageReason(shiftedMask, gateTransform))
        assertTrue(
            CuaVisionEgressGate.decide(shiftedMask, gateTransform, true, false, flagSecureConfirmed = true)
                is CuaVisionEgressGate.EgressDecision.Reject,
        )
    }

    // ------------------------------------------------------------------
    // P0-3 CUA 强杀恢复：无卡且无 externalAction 步骤仍按任务扫描 STARTED 台账
    // ------------------------------------------------------------------

    @Test
    fun `P0-3 recovery scans task-wide STARTED and UNKNOWN ledgers even without card or external step`() {
        fun ledger(id: String, status: LedgerStatus, startedAt: Long) = ExecutionLedger(
            id = id,
            idempotencyKey = "k-$id",
            taskId = "T-CUA",
            stepId = null,
            confirmationId = null,
            actionId = "act-$id",
            actionType = "CUA_RIL",
            status = status,
            startedAt = startedAt,
        )
        val lStartedOld = ledger("L1", LedgerStatus.STARTED, 100L)
        val lUnknownNew = ledger("L2", LedgerStatus.UNKNOWN, 200L)
        val lDone = ledger("L3", LedgerStatus.SUCCEEDED, 300L)

        // 按 step / confirmation 匹配选不中（返回 null），但按任务扫描必须抓到 STARTED/UNKNOWN 未决账。
        assertNull(RecoveryPlan.selectLedgerForRecovery(listOf(lStartedOld), null, null))
        assertEquals("L2", RecoveryPlan.selectPendingLedgerForTask(listOf(lStartedOld, lUnknownNew, lDone))?.id)
        assertEquals("L1", RecoveryPlan.selectPendingLedgerForTask(listOf(lStartedOld, lDone))?.id)
        assertNull(RecoveryPlan.selectPendingLedgerForTask(listOf(lDone, ledger("L4", LedgerStatus.FAILED, 5L))))

        val task = TaskRecord(
            id = "T-CUA",
            title = "CUA 任务",
            prompt = "点击按钮",
            phase = TaskPhase.RUNNING_BACKGROUND,
            progress = 20,
            stepCount = 1,
            completedStepCount = 0,
            activeConfirmationId = null,
            createdAt = 1L,
            updatedAt = 1L,
        )
        val decision = InterruptionVerifier.verify(
            task = task,
            steps = emptyList(),
            activeConfirmation = null,
            ledger = RecoveryPlan.selectPendingLedgerForTask(listOf(lStartedOld)),
        )
        assertTrue("命中 STARTED 未决账必须要求人工核对而非 Resume 自动续跑", decision is RecoveryDecision.RequireReconfirmation)
        assertEquals("L1", (decision as RecoveryDecision.RequireReconfirmation).uncertainLedger?.id)
    }

    // ------------------------------------------------------------------
    // P0-4 系统权限弹窗：树层 requiresHumanTakeover=true 树图双零外发
    // ------------------------------------------------------------------

    @Test
    fun `P0-4 system permission package forces requiresHumanTakeover true and tree plus image zero egress`() {
        val alwaysConfig = CuaVisionConfig(
            enabled = true,
            apiKey = "sk-vision-12345678",
            baseUrl = "https://vision.example.com/v1",
            model = "m",
            triggerMode = CuaVisionTriggerMode.ALWAYS_VISION,
        ).let { it.copy(boundCredentialFingerprint = it.credentialFingerprint) }

        listOf(
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.lbe.security.miui",
            "com.miui.securitycenter",
            "com.android.packageinstaller",
        ).forEach { pkg ->
            val plan = AndroidSecureMask.sanitizeScreen(
                UiScreenSnapshot(
                    packageName = pkg,
                    screenRevision = ScreenRevision(1L),
                    nodes = listOf(UiNodeItem(id = 1, text = "允许", clickable = true, bounds = IntBounds(0, 0, 200, 100))),
                    screenWidth = 1080,
                    screenHeight = 2400,
                ),
            )
            assertTrue("$pkg 必须在树层置 requiresHumanTakeover=true", plan.requiresHumanTakeover)
            assertFalse(plan.captureAllowed)
            assertTrue(plan.blackoutRequired)
            // precheck 固定码值不变；shouldRequestVision 为 null（0 截屏）。
            assertEquals("system_permission_dialog", CuaVisionFrameSanitizer.precheckPlan(plan, pkg))
            assertNull(CuaVisionFallbackPolicy.shouldRequestVision(plan, alwaysConfig, "允许权限"))
            assertTrue(
                CuaVisionEgressGate.decide(plan, gateTransform, true, false, flagSecureConfirmed = true)
                    is CuaVisionEgressGate.EgressDecision.Reject,
            )
        }
    }

    // ------------------------------------------------------------------
    // P0-5 通知未 100% 展示完整原文一律禁通知栏直批
    // ------------------------------------------------------------------

    private fun card(
        target: String,
        content: String,
        summary: String,
        uncertain: Boolean = false,
    ) = ConfirmationRequest(
        id = "C-NOTIFY",
        taskId = "T-NOTIFY",
        stepId = "S1",
        actionId = "A1",
        title = "确认",
        actionSummary = summary,
        detail = "详情",
        actionType = ConfirmationActionType.EXTERNAL_ACTION,
        actionTarget = target,
        actionContent = content,
        actionFingerprint = "fp",
        status = ConfirmationStatus.PENDING,
        uncertainRecovery = uncertain,
        createdAt = 1L,
    )

    @Test
    fun `P0-5 and P2-6 notification inline confirm uniformly disabled for all cards`() {
        // P2-6：通知折叠单行会 ellipsize，统一取消内联「确认」，所有卡片（含 TypeText、坐标点击、短正文外部动作）一律 false。
        val textBody = "向输入框输入文本（共 30 字）：" + "秘".repeat(30)
        val typeTextCard = card(
            target = "com.demo · 输入框 #1",
            content = textBody,
            summary = "向输入框「输入框 #1」输入文本（共 30 字）",
        )
        assertFalse(isNotificationInlineConfirmSafe(typeTextCard, collapsedNotificationTextForConfirm(typeTextCard), false))
        assertTrue("底层非锁屏 showInline 纯函数行为不变（供 NotifyT3Test 基线）", shouldShowInlineConfirm(false, TaskAction.CONFIRM))

        val tapCard = card(
            target = "演示应用 · 坐标 (500,600)",
            content = "视觉定位点击坐标 (500,600)（全屏 0..1000）",
            summary = "视觉定位点击 · 演示应用 · (500,600)",
        )
        assertFalse(isNotificationInlineConfirmSafe(tapCard, collapsedNotificationTextForConfirm(tapCard), false))

        // 即便折叠文本字符串包含完整 target/content 且 ≤80 字，P2-6 下仍一律不画通知内联确认。
        val shortCard = card(target = "妈妈", content = "今晚回家吃饭", summary = "向「妈妈」发送「今晚回家吃饭」")
        val shortText = collapsedNotificationTextForConfirm(shortCard)
        assertTrue(shortText.contains("妈妈") && shortText.contains("今晚回家吃饭"))
        assertFalse(isNotificationInlineConfirmSafe(shortCard, shortText, isDeviceLocked = false))
        assertFalse(isNotificationInlineConfirmSafe(shortCard, shortText, isDeviceLocked = true))
        assertFalse(isNotificationInlineConfirmSafe(card("妈妈", "\u202E今晚回家", "向「妈妈」发送「今晚回家」"), shortText, false))
        assertFalse(isNotificationInlineConfirmSafe(shortCard.copy(uncertainRecovery = true), shortText, false))
    }

    // ------------------------------------------------------------------
    // P1-1 CuaTurnBuffer 严格 1..3 条
    // ------------------------------------------------------------------

    @Test
    fun `P1-1 CuaTurnBuffer strictly rejects four actions and accepts one to three`() {
        val three = CuaTurnBuffer()
        assertTrue(three.feed("«back»\n«back»\n«back»\n"))
        val r3 = three.finish()
        assertTrue(r3.ok && r3.executable)
        assertEquals(3, r3.actions.size)

        val four = CuaTurnBuffer()
        assertTrue(four.feed("«back»\n«back»\n«back»\n«back»\n"))
        val r4 = four.finish()
        assertFalse("4 条动作必须整回合拒收", r4.ok)
        assertFalse(r4.executable)
        assertTrue(r4.actions.isEmpty())
        assertTrue(r4.errors.any { it.code == "action_count_out_of_1_3" })
        assertFalse(r4.errors.joinToString(" ") { it.code }.contains("back"))
    }

    // ------------------------------------------------------------------
    // P1-2 工具轮数预算：任务级单调计数，上下文压缩不倒退
    // ------------------------------------------------------------------

    @Test
    fun `P1-2 monotonic tool round budget never regresses across compaction and resets only on new user turn`() {
        val tracker = ToolRoundBudgetTracker()
        assertEquals(1, tracker.countForTaskTurn("T1", newestUserSeqInWindow = 100L, activeWindowCount = 1))
        assertEquals(5, tracker.countForTaskTurn("T1", newestUserSeqInWindow = 100L, activeWindowCount = 5))
        assertEquals(7, tracker.countForTaskTurn("T1", newestUserSeqInWindow = 100L, activeWindowCount = 7))

        // 模拟上下文压缩：activeMessages 只剩 3 条工具轮，甚至锚点 user 消息被折叠（窗口最新 user seq = -1）→ 仍保持 7 不倒退！
        assertEquals(7, tracker.countForTaskTurn("T1", newestUserSeqInWindow = 100L, activeWindowCount = 3))
        assertEquals(7, tracker.countForTaskTurn("T1", newestUserSeqInWindow = -1L, activeWindowCount = 2))
        // 后续再推进到 8 → 单调增长到 8（达到上限判定口径不变）。
        assertEquals(8, tracker.countForTaskTurn("T1", newestUserSeqInWindow = -1L, activeWindowCount = 8))

        // 其它任务互不影响；同任务出现更新 seq 的真实用户追问 → 开启新预算周期。
        assertEquals(1, tracker.countForTaskTurn("T2", newestUserSeqInWindow = 50L, activeWindowCount = 1))
        assertEquals(1, tracker.countForTaskTurn("T1", newestUserSeqInWindow = 150L, activeWindowCount = 1))
    }

    // ------------------------------------------------------------------
    // P1-3 东方财富：同行/同父组一对一匹配，拒绝「今日盈亏/持仓盈亏」串读同一节点
    // ------------------------------------------------------------------

    @Test
    fun `P1-3 Eastmoney advisor never reuses one value node for both today profit and holdings profit`() {
        val pkg = EastmoneyReadOnlyAdvisor.TARGET_PACKAGE
        // 布局 A：两个标签紧挨，下面只有一个共享数值节点 → 旧逻辑两个口径都抓同一个值；新逻辑必须拒串读交还！
        val sharedOnly = UiScreenSnapshot(
            packageName = pkg,
            screenRevision = ScreenRevision(1L),
            windowTitle = "持仓",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNodeItem(id = 1, text = "今日盈亏", bounds = IntBounds(0, 100, 200, 130)),
                UiNodeItem(id = 2, text = "持仓盈亏", bounds = IntBounds(300, 100, 500, 130)),
                UiNodeItem(id = 3, text = "+1,000.00", bounds = IntBounds(0, 140, 200, 170)),
            ),
        )
        val adviceA = EastmoneyReadOnlyAdvisor.advise(sharedOnly, sharedOnly.screenRevision, truncated = false)
        assertTrue(adviceA is EastmoneyReadOnlyAdvisor.Advice.HandBack)
        assertEquals(
            EastmoneyReadOnlyAdvisor.HandBackReason.VALUE_UNREADABLE,
            (adviceA as EastmoneyReadOnlyAdvisor.Advice.HandBack).reason,
        )

        // 布局 B：左右两列卡片，今日盈亏在左、持仓盈亏在右，各自正下方有对应值 → 一对一各配各的数值节点！
        val twoColumns = UiScreenSnapshot(
            packageName = pkg,
            screenRevision = ScreenRevision(2L),
            windowTitle = "持仓",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNodeItem(id = 1, text = "今日盈亏", bounds = IntBounds(0, 100, 240, 130)),
                UiNodeItem(id = 2, text = "持仓盈亏", bounds = IntBounds(540, 100, 800, 130)),
                UiNodeItem(id = 3, text = "-56.78", bounds = IntBounds(0, 140, 240, 175)),
                UiNodeItem(id = 4, text = "+1,284.50", bounds = IntBounds(540, 140, 800, 175)),
            ),
        )
        val adviceB = EastmoneyReadOnlyAdvisor.advise(twoColumns, twoColumns.screenRevision, truncated = false)
        assertTrue("合理两列布局应成功一对一读出，实际=$adviceB", adviceB is EastmoneyReadOnlyAdvisor.Advice.Readout)
        val entries = (adviceB as EastmoneyReadOnlyAdvisor.Advice.Readout).entries
        val byMetric = entries.associateBy { it.metric }
        assertEquals("-56.78", byMetric["今日盈亏"]?.rawValue)
        assertEquals("+1,284.50", byMetric["持仓盈亏"]?.rawValue)
        assertNotEquals(byMetric["今日盈亏"]?.valueNodeId, byMetric["持仓盈亏"]?.valueNodeId)
    }

    // ------------------------------------------------------------------
    // 实操阻断 1：视觉 TapPoint 两侧都无节点不得误判「页面未变」
    // ------------------------------------------------------------------

    private class FixedScreenProvider(private val screens: List<UiScreenSnapshot>) : CuaScreenProvider {
        private val idx = AtomicInteger(0)
        override suspend fun captureLatest(): UiScreenSnapshot = next()
        override suspend fun captureResult(): CompressedScreenResult = CompressedScreenResult(
            snapshot = next(),
            truncated = false,
            droppedNodeCount = 0,
            maxDepthReached = false,
        )
        private fun next(): UiScreenSnapshot {
            val i = idx.getAndIncrement()
            return screens[minOf(i, screens.lastIndex)]
        }
    }

    private class CountingTapDriver : CuaActionDriver {
        val tapPoints = CopyOnWriteArrayList<Pair<Int, Int>>()
        override suspend fun click(node: UiNodeItem): CuaDriverResult = CuaDriverResult.Ok
        override suspend fun tapPoint(x: Int, y: Int): CuaDriverResult {
            tapPoints.add(x to y)
            return CuaDriverResult.Ok
        }
        override suspend fun scroll(direction: ScrollDirection, amount: Float): CuaDriverResult = CuaDriverResult.Ok
        override suspend fun back(): CuaDriverResult = CuaDriverResult.Ok
        override suspend fun typeText(node: UiNodeItem, text: String): CuaDriverResult = CuaDriverResult.Ok
    }

    private class NoopGuide : CuaGuideRenderer {
        override fun showHighlight(bounds: IntBounds, label: String) = Unit
        override fun clearImmediately() = Unit
    }

    private class NoopLedger : CuaLedgerSink {
        override suspend fun reserve(
            taskId: String,
            stepId: String,
            confirmationId: String,
            actionType: String,
            actionId: String,
            actionTarget: String,
            actionContent: String,
            actionFingerprint: String,
        ): CuaLedgerReservation = CuaLedgerReservation(true, "L-$taskId-$stepId")
        override suspend fun markSucceeded(ledgerId: String, summary: String) = Unit
        override suspend fun markFailed(ledgerId: String, summary: String) = Unit
        override suspend fun markUnknown(ledgerId: String, summary: String) = Unit
    }

    private fun tapScreen(rev: Long, nodes: List<UiNodeItem>) = UiScreenSnapshot(
        packageName = "com.demo.page",
        screenRevision = ScreenRevision(rev),
        nodes = nodes,
        windowTitle = "页面",
        screenWidth = 1080,
        screenHeight = 2400,
    )

    @Test
    fun `Blocker-1 TapPoint with no covering nodes on both sides never treats page jump as unchanged`() = runBlocking {
        val action = RilAction.TapPoint(500, 200) // 像素 (540, 480)
        val screenA1 = tapScreen(1L, listOf(UiNodeItem(id = 1, text = "旧页按钮", viewId = "old_btn", clickable = true, bounds = IntBounds(0, 1800, 400, 1950))))
        val screenA2 = tapScreen(2L, screenA1.nodes) // 同结构不同 revision
        val screenB = tapScreen(3L, listOf(
            UiNodeItem(id = 1, text = "新页按钮", viewId = "brand_new_btn", clickable = true, bounds = IntBounds(100, 1700, 900, 1900)),
            UiNodeItem(id = 2, text = "底部导航", viewId = "bottom_nav", clickable = true, bounds = IntBounds(0, 2200, 1080, 2360)),
        ))
        assertTrue("前置：落点 (540,480) 在 A、B 两侧均无覆盖节点", screenA1.nodesAt(540, 480).isEmpty() && screenB.nodesAt(540, 480).isEmpty())

        val sigA1 = tapPointTargetSignature(screenA1, AndroidSecureMask.sanitizeScreen(screenA1).maskedScreen, action)
        val sigA2 = tapPointTargetSignature(screenA2, AndroidSecureMask.sanitizeScreen(screenA2).maskedScreen, action)
        val sigB = tapPointTargetSignature(screenB, AndroidSecureMask.sanitizeScreen(screenB).maskedScreen, action)
        assertTrue(sigA1.isNotEmpty())
        assertEquals("同页面同落点签名应稳定一致", sigA1, sigA2)
        assertNotEquals("跨页跳变签名必须不同，不再 null==null", sigA1, sigB)

        // 1) 同页续确认（仅 revision 变化）→ Succeeded
        val ctxA = RiskContext(
            screen = screenA1,
            expectedRevision = screenA1.screenRevision,
            expectedPackageName = "com.demo.page",
            mode = ExecutionMode.LIVE,
        )
        val grantOk = requireNotNull(CuaRiskGate.issueConfirmationGrant(CuaRiskGate.assess(action, ctxA), action, ctxA, ActionSource.IN_APP))
        val driverOk = CountingTapDriver()
        val pipeOk = CuaPipelineExecutor(FixedScreenProvider(listOf(screenA2)), driverOk, NoopGuide(), NoopLedger())
        val okOutcome = pipeOk.executeConfirmedAction(
            action = action,
            grant = grantOk,
            source = ActionSource.IN_APP,
            mode = ExecutionMode.LIVE,
            taskId = "T-SAME",
            stepId = "S1",
            confirmationId = "C-OK",
            expectedPackageName = "com.demo.page",
        )
        assertTrue("同页仅 revision 变化应正常执行，实际=$okOutcome", okOutcome is CuaConfirmedOutcome.Succeeded)
        assertEquals(1, driverOk.tapPoints.size)

        // 2) 跨页跳变（两侧落点均无节点）→ 必须 Stale，0 真实点击！
        val grantJump = requireNotNull(CuaRiskGate.issueConfirmationGrant(CuaRiskGate.assess(action, ctxA), action, ctxA, ActionSource.IN_APP))
        val driverJump = CountingTapDriver()
        val pipeJump = CuaPipelineExecutor(FixedScreenProvider(listOf(screenB)), driverJump, NoopGuide(), NoopLedger())
        val jumpOutcome = pipeJump.executeConfirmedAction(
            action = action,
            grant = grantJump,
            source = ActionSource.IN_APP,
            mode = ExecutionMode.LIVE,
            taskId = "T-JUMP",
            stepId = "S2",
            confirmationId = "C-JUMP",
            expectedPackageName = "com.demo.page",
        )
        assertTrue("跨页无节点场景严禁盲点继续，实际=$jumpOutcome", jumpOutcome is CuaConfirmedOutcome.Stale)
        assertTrue(driverJump.tapPoints.isEmpty())
    }

    // ------------------------------------------------------------------
    // 实操阻断 2：显式打开 / 东财入口在 DRY_RUN 下严禁真实切 App
    // ------------------------------------------------------------------

    private class FakeLaunchDriver : AppLaunchDriver {
        val started = CopyOnWriteArrayList<String>()
        override fun hasLaunchIntent(packageName: String): Boolean = true
        override fun start(packageName: String) {
            started.add(packageName)
        }
    }

    private class SimpleProbe : ForegroundProbe {
        override suspend fun currentPackage(): String? = "com.demo.other"
    }

    private class SimpleResolver : PackageResolver {
        override fun isInstalled(packageName: String): Boolean = true
        override fun installedLaunchableApps(): List<AppTarget> = listOf(AppTarget("抖音", "com.ss.android.ugc.aweme"))
        override fun refreshInstalledLaunchableApps(): List<AppTarget> = installedLaunchableApps()
    }

    private class SimpleHost : CuaTaskHost {
        val completed = ArrayList<String>()
        val failed = ArrayList<String>()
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

    private class SimpleModel : CuaRilModelClient {
        override suspend fun generateTurnChunks(
            goal: String,
            maskedTreePrompt: String,
            historyTrace: List<String>,
        ): Result<List<String>> = Result.success(listOf("«read!\"完成\"»\n"))
    }

    @Test
    fun `Blocker-2 startDirectAppOpen and explicit Eastmoney entry never switch app in DRY_RUN`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val screens = object : CuaScreenProvider {
                override suspend fun captureLatest(): UiScreenSnapshot = snapshot()
                private fun snapshot() = UiScreenSnapshot(
                    packageName = "com.demo.other",
                    screenRevision = ScreenRevision(1L),
                    nodes = listOf(UiNodeItem(id = 1, text = "按钮", clickable = true, bounds = IntBounds(0, 0, 200, 100))),
                    screenWidth = 1080,
                    screenHeight = 2400,
                )
            }
            val launchDriver = FakeLaunchDriver()
            val resolver = SimpleResolver()
            val launcher = AppLaunchExecutor(
                resolver = resolver,
                driver = launchDriver,
                probe = SimpleProbe(),
                timeoutMs = 0L,
                pollIntervalMs = 1L,
                sleeper = {},
            )
            val host = SimpleHost()
            val guide = NoopGuide()
            val driver = CountingTapDriver()
            val pipeline = CuaPipelineExecutor(screens, driver, guide, NoopLedger(), launcher)
            val orch = CuaTurnOrchestrator(
                screenProvider = screens,
                guide = guide,
                pipeline = pipeline,
                appLauncher = launcher,
                packageResolver = resolver,
                modelClient = SimpleModel(),
                taskHost = host,
                scope = scope,
                accessibilityConnectedProvider = { true },
            )
            orch.setMode(ExecutionMode.DRY_RUN)

            orch.startDirectAppOpen("T-DRY-L0", "打开抖音").join()
            assertTrue("DRY_RUN startDirectAppOpen 严禁真实拉起 App", launchDriver.started.isEmpty())
            assertTrue(host.failed.isEmpty())
            assertTrue(host.completed.single().contains("干跑预览"))
            assertTrue(host.completed.single().contains("抖音"))

            // 东财显式入口：即使 explicitLaunchAllowed=true，在 DRY_RUN 下也严禁 appLauncher.launch；P3-05 起走中性 completeTask。
            orch.startEastmoneyReadOnly("T-DRY-EM", explicitLaunchAllowed = true).join()
            assertTrue("DRY_RUN 东财显式入口严禁真实切到东方财富", launchDriver.started.isEmpty())
            assertTrue(
                "P3-05 东财干跑预览应走 completeTask（不再误标执行失败）",
                host.completed.last().contains("干跑预览") && host.completed.last().contains("东方财富"),
            )
            assertTrue(host.failed.none { it.contains("干跑预览") })

            // LIVE 对照：同一入口在实操模式确实会拉起。
            orch.setMode(ExecutionMode.LIVE)
            orch.startDirectAppOpen("T-LIVE-L0", "打开抖音").join()
            assertEquals(1, launchDriver.started.size)
        } finally {
            scope.cancel()
        }
    }

}
