package com.xiaod.agent.core.cua

import com.xiaod.agent.core.model.ActionSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** 真实动作驱动结果：无障碍执行器必须据实返回，严禁假写成功。 */
sealed interface CuaDriverResult {
    data object Ok : CuaDriverResult
    data class Failed(val reason: String) : CuaDriverResult
}

/**
 * 真实动作驱动（Android 侧由 XiaoDAccessibilityService 实现，JVM 单测注入假实现）。
 *
 * 硬约束：目标节点 `enabled == false` 时必须返回 [CuaDriverResult.Failed]，严禁假写成功。
 */
interface CuaActionDriver {
    suspend fun click(node: UiNodeItem): CuaDriverResult
    suspend fun tapPoint(x: Int, y: Int): CuaDriverResult
    suspend fun scroll(direction: ScrollDirection, amount: Float): CuaDriverResult
    suspend fun back(): CuaDriverResult
    suspend fun typeText(node: UiNodeItem, text: String): CuaDriverResult

    /** 点击经 [TapTextResolver] 唯一命中的目标节点（默认复用 click；提供方保持默认实现零破坏）。 */
    suspend fun tapText(node: UiNodeItem): CuaDriverResult = click(node)

    /** 全局导航：BACK 默认复用 back()；HOME/RECENTS 需真实驱动显式支持。 */
    suspend fun nav(target: NavTarget): CuaDriverResult = when (target) {
        NavTarget.BACK -> back()
        NavTarget.HOME, NavTarget.RECENTS -> CuaDriverResult.Failed("nav_not_supported")
    }
}

/**
 * 屏幕提供器：每次动作后等待无障碍窗口状态/内容稳定（防抖静默窗 + 超时退让上限），
 * 再返回最新快照；取不到时返回 null，由上层 fail-closed。
 */
interface CuaScreenProvider {
    suspend fun captureLatest(): UiScreenSnapshot?

    suspend fun captureResult(): CompressedScreenResult? =
        captureLatest()?.let {
            CompressedScreenResult(
                snapshot = it,
                truncated = false,
                droppedNodeCount = 0,
                maxDepthReached = false,
            )
        }

    suspend fun awaitWindowStability(
        quietWindowMs: Long = 350L,
        maxWaitMs: Long = 1_400L,
    ) = Unit
}

/** 屏上落点高亮：干跑只画高亮，不发任何真实手势。 */
interface CuaGuideRenderer {
    fun showHighlight(bounds: IntBounds, label: String)
    fun clearImmediately()
}

/** 台账预留结果（与 TaskStateRepository.LedgerReservation 解耦，便于 JVM 单测）。 */
data class CuaLedgerReservation(
    val created: Boolean,
    val ledgerId: String?,
)

/** 台账落账抽象：真实实现转调 TaskStateRepository 的 reserve/markLedger* 系列。 */
interface CuaLedgerSink {
    suspend fun reserve(
        taskId: String,
        stepId: String,
        confirmationId: String,
        actionType: String,
        actionId: String,
        actionTarget: String,
        actionContent: String,
        actionFingerprint: String,
    ): CuaLedgerReservation

    suspend fun markSucceeded(ledgerId: String, summary: String)
    suspend fun markFailed(ledgerId: String, summary: String)
    suspend fun markUnknown(ledgerId: String, summary: String)
}

/** 自动回合（未确认路径）的执行结果。 */
sealed interface CuaTurnOutcome {
    data class Completed(
        val executedCount: Int,
        val dryRunCount: Int,
        val planTrace: List<String>,
        val readOutputs: List<String> = emptyList(),
    ) : CuaTurnOutcome

    /** 遇到 R1：立即冻结队列，交由上层挂手动确认卡。 */
    data class AwaitingConfirmation(
        val action: RilAction,
        val assessment: RiskAssessment,
        val screen: UiScreenSnapshot,
    ) : CuaTurnOutcome

    /** 遇到 R2：立即停循环交还真人。 */
    data class HumanTakeover(val reason: String) : CuaTurnOutcome

    data class Blocked(val reason: String) : CuaTurnOutcome

    data class ScreenUnavailable(val reason: String) : CuaTurnOutcome

    data class DriverFailed(val reason: String) : CuaTurnOutcome
}

/** 手动确认后的真实执行结果。 */
sealed interface CuaConfirmedOutcome {
    data class Succeeded(val ledgerId: String, val summary: String) : CuaConfirmedOutcome
    data class Failed(val ledgerId: String?, val reason: String) : CuaConfirmedOutcome
    data class Unknown(val ledgerId: String?, val reason: String) : CuaConfirmedOutcome

    /** 页面跳变作废：执行计数严格为 0，不写台账，提示重新观察。 */
    data class Stale(val reason: String) : CuaConfirmedOutcome

    /** 语音来源 / 干跑 / 无法重采样等：执行计数严格为 0。 */
    data class Rejected(val reason: String) : CuaConfirmedOutcome

    data class HumanTakeover(val reason: String) : CuaConfirmedOutcome
}

/**
 * CUA 执行管线（纯 Kotlin，Android 侧注入真实驱动）。
 *
 * N-04 真实执行分支：确认后调用真实驱动并据实落账 STARTED → SUCCEEDED / FAILED / UNKNOWN，
 * 严禁落入模拟执行器的 delay 假写 SUCCEEDED。
 *
 * 干跑 vs 实操：
 * - DRY_RUN 只画 400ms 高亮与记录计划轨迹，真实点击/滑动/输入手势计数与未确认 startActivity 计数严格为 0；
 * - LIVE 仅自动执行 `CuaRiskGate.allowsUnattendedGesture(assessment, LIVE) == true` 的 R0 动作；
 *   遇到 R1 立即停队列挂手动确认卡；遇到 R2 立即停循环交还真人。
 */
class CuaPipelineExecutor(
    private val screenProvider: CuaScreenProvider,
    private val driver: CuaActionDriver,
    private val guide: CuaGuideRenderer,
    private val ledger: CuaLedgerSink,
    private val appLauncher: AppLaunchExecutor? = null,
) {
    /**
     * 执行一个**已整回合缓冲且零错误**的动作列表。
     * 调用方必须先经 [CuaTurnBuffer.finish] 且 `executable == true`。
     */
    suspend fun executeTurn(
        actions: List<RilAction>,
        mode: ExecutionMode,
        expectedPackageName: String,
        extraTruncated: Boolean = false,
    ): CuaTurnOutcome {
        var executed = 0
        var dryRun = 0
        val trace = ArrayList<String>()
        val readOutputs = ArrayList<String>()

        for (action in actions) {
            // P1-3 急停红线：每个动作迭代首行强制检查协程取消（不依赖下方 delay 是否执行）。
            currentCoroutineContext().ensureActive()
            val captured = screenProvider.captureResult()
                ?: return CuaTurnOutcome.ScreenUnavailable("screen_unavailable")
            val screen = captured.snapshot
            // F5：压缩器截断或 Prompt 因预算省略了节点行都视为截断，供后续 TapPoint 拦截使用。
            val isTruncated = captured.truncated || extraTruncated
            // F1 + 红队 P1-3 加固：所有系统权限/安全弹窗（AOSP/GMS/小米 HyperOS/三星）直接交还真人，小 D 不代点权限授权、不挂确认卡。
            if (CuaVisionFallbackPolicy.isSystemPermissionPackage(screen.normalizedPackage)) {
                return CuaTurnOutcome.HumanTakeover(REASON_SYSTEM_PERMISSION_DIALOG)
            }
            val context = RiskContext(
                screen = screen,
                expectedRevision = screen.screenRevision,
                expectedPackageName = expectedPackageName,
                targetNode = null,
                switchesApp = action is RilAction.OpenApp ||
                    (action is RilAction.Nav && action.target != NavTarget.BACK),
                mode = mode,
            )
            // F1/B6：纯文本无障碍模式无 FLAG_SECURE 证据，LIVE 自动手势仅限只读/滚动/返回，
            // 普通点击（TapNode/TapPoint）与文字输入（TypeText）统一在管线层升级为 R1 手动确认。
            val assessment = CuaRiskGate.enforcePipelinePolicy(action, CuaRiskGate.assess(action, context))
            val label = describeAction(action)

            if (assessment.requiresHumanTakeover) {
                return CuaTurnOutcome.HumanTakeover(assessment.reason)
            }
            if (assessment.blocked) {
                return CuaTurnOutcome.Blocked(assessment.reason)
            }

            if (mode == ExecutionMode.DRY_RUN) {
                // 干跑：只画高亮与记录轨迹，绝不触碰真实驱动。
                guide.showHighlight(highlightBounds(action, screen), "干跑 · $label")
                trace.add("dry_run:$label")
                if (action is RilAction.Read) {
                    readOutputs.add(action.text)
                }
                dryRun += 1
                continue
            }

            // P2-C：含不可见控制字符的输入在管线直接拒绝，绝不挂 text=*** 的盲签确认卡。
            if (action is RilAction.TypeText && assessment.reason == CuaRiskGate.REASON_R1_CONTROL_CHAR) {
                return CuaTurnOutcome.Blocked(REASON_TYPE_TEXT_CONTROL_CHAR_REJECTED)
            }
            // B6/F5：截断快照或 Prompt 省略节点时可能漏掉高风险子标签，盲坐标点击一律拦截。
            if (action is RilAction.TapPoint && isTruncated) {
                return CuaTurnOutcome.Blocked(REASON_SCREEN_TRUNCATED_REOBSERVE)
            }
            // TapText 的唯一性判定依赖完整可见树：截断快照下不在部分节点里赌唯一性。
            if (action is RilAction.TapText && isTruncated) {
                return CuaTurnOutcome.Blocked(REASON_SCREEN_TRUNCATED_REOBSERVE)
            }

            if (assessment.requiresManualConfirmation) {
                return CuaTurnOutcome.AwaitingConfirmation(action, assessment, screen)
            }
            if (!CuaRiskGate.allowsUnattendedGesture(assessment, mode)) {
                return CuaTurnOutcome.Blocked("gesture_not_allowed:${assessment.reason}")
            }

            val target = resolveTargetNode(action, screen)
            if (target != null && !target.enabled) {
                // 禁用节点诚实失败：绝不假写成功。
                return CuaTurnOutcome.DriverFailed("target_node_disabled")
            }

            // P1-3 急停红线：派发真实手势前再次强制检查协程取消。
            currentCoroutineContext().ensureActive()
            val result = performReal(action, screen, target)
            if (result is CuaDriverResult.Failed) {
                return CuaTurnOutcome.DriverFailed(result.reason)
            }
            if (action is RilAction.Read) {
                readOutputs.add(action.text)
            } else {
                guide.showHighlight(highlightBounds(action, screen), label)
                screenProvider.awaitWindowStability()
            }
            trace.add("live:$label")
            executed += 1
        }

        return CuaTurnOutcome.Completed(
            executedCount = executed,
            dryRunCount = dryRun,
            planTrace = trace,
            readOutputs = readOutputs,
        )
    }

    /**
     * N-04：手动确认后的真实执行。
     *
     * 顺序：语音/干跑拦截 → 重采样最新快照 → 按目标锚点重新定位目标（B1）→
     * `ConfirmationGrant.consumeSameContent` 一次性内容不变消费 → 复检前台包名/风险/目标 →
     * 预留台账（防重放，actionId 统一用签发时指纹）→ 真实驱动 → 据实落账。
     *
     * @param targetAnchor 签发确认凭证时记录的目标锚点（TapNode/TypeText）；为空时兼容按旧 id 定位。
     */
    suspend fun executeConfirmedAction(
        action: RilAction,
        grant: ConfirmationGrant,
        source: ActionSource,
        mode: ExecutionMode,
        taskId: String,
        stepId: String,
        confirmationId: String,
        expectedPackageName: String,
        targetAnchor: CuaTargetAnchor? = null,
    ): CuaConfirmedOutcome {
        if (!source.allowsConfirmation) {
            return CuaConfirmedOutcome.Rejected("source_forbidden:${source.name}")
        }
        if (mode == ExecutionMode.DRY_RUN) {
            val screen = screenProvider.captureLatest()
            if (screen != null) {
                guide.showHighlight(highlightBounds(action, screen), "干跑 · ${describeAction(action)}")
            }
            return CuaConfirmedOutcome.Rejected("dry_run_preview_only")
        }

        val captured = screenProvider.captureResult()
            ?: return CuaConfirmedOutcome.Rejected("screen_unavailable")
        val latest = captured.snapshot

        // B1：screenRevision 每次采样必然自增，不能再要求版本号严格相等；
        // 改为「按目标锚点在最新快照重新定位 + 内容/前台包名未变」的一次性消费，绝不点到漂移后的别的按钮。
        val isNodeTargeted = action is RilAction.TapNode || action is RilAction.TypeText || action is RilAction.TapText
        val target: UiNodeItem? = if (isNodeTargeted) {
            val located = if (targetAnchor != null) {
                findAnchorMatch(latest.nodes, targetAnchor)
            } else {
                when (action) {
                    is RilAction.TapNode -> latest.nodeById(action.nodeId)
                    is RilAction.TypeText -> latest.nodeById(action.nodeId)
                    is RilAction.TapText -> (TapTextResolver.resolve(latest, action.text) as? TapTextResolution.Unique)?.node
                    else -> null
                }
            }
            located ?: return CuaConfirmedOutcome.Stale(REASON_TARGET_NODE_CHANGED)
        } else {
            null
        }

        // B1 修复：锚点命中但压缩序号已漂移（target.id != action.nodeId）时，把待评估/执行动作重映射到
        // 最新快照中的真实目标 id；否则 CuaRiskGate 的 targetNode.id != action.nodeId 校验会把
        // 「目标内容完全一致、只是编号漂移」误判成 target_node_mismatch 作废（锚点重定位形同死代码）。
        val effectiveAction: RilAction = when {
            target != null && action is RilAction.TapNode && target.id != action.nodeId ->
                action.copy(nodeId = target.id)

            target != null && action is RilAction.TypeText && target.id != action.nodeId ->
                action.copy(nodeId = target.id)

            else -> action
        }

        // F1b + 实操阻断升级：TapPoint 必须重算落点签名比对（无覆盖节点时为非空屏幕上下文指纹，
        // 杜绝 null == null 把跨页跳变误判为未变）；其余动作核对包名。
        val contentUnchanged: Boolean = when (action) {
            is RilAction.TapNode, is RilAction.TypeText, is RilAction.TapText -> true
            is RilAction.TapPoint -> {
                val latestMasked = AndroidSecureMask.sanitizeScreen(latest).maskedScreen
                val latestSig = tapPointTargetSignature(latest, latestMasked, action)
                grant.tapPointSignature != null && grant.tapPointSignature == latestSig
            }
            else -> latest.normalizedPackage == grant.packageName
        }
        // grant 仍绑定签发时的原始 action（一次性消费语义不变）。
        if (!grant.consumeSameContent(action, latest.normalizedPackage, contentUnchanged = contentUnchanged)) {
            return CuaConfirmedOutcome.Stale("confirmation_grant_invalidated")
        }
        if (latest.normalizedPackage != expectedPackageName.trim()) {
            return CuaConfirmedOutcome.Stale("foreground_package_changed")
        }

        val context = RiskContext(
            screen = latest,
            expectedRevision = latest.screenRevision,
            expectedPackageName = expectedPackageName,
            targetNode = target,
            switchesApp = effectiveAction is RilAction.OpenApp ||
                (effectiveAction is RilAction.Nav && effectiveAction.target != NavTarget.BACK),
            mode = ExecutionMode.LIVE,
        )
        val assessment = CuaRiskGate.enforcePipelinePolicy(
            effectiveAction,
            CuaRiskGate.assess(effectiveAction, context),
        )
        if (assessment.requiresHumanTakeover || assessment.risk == ActionRisk.R2) {
            return CuaConfirmedOutcome.HumanTakeover(assessment.reason)
        }
        if (assessment.blocked) {
            return CuaConfirmedOutcome.Stale("post_confirm_reassess_blocked:${assessment.reason}")
        }
        // P2-C：含不可见控制字符的输入直接拒绝，绝不以 text=*** 盲签卡执行。
        if (effectiveAction is RilAction.TypeText && assessment.reason == CuaRiskGate.REASON_R1_CONTROL_CHAR) {
            return CuaConfirmedOutcome.Failed(null, REASON_TYPE_TEXT_CONTROL_CHAR_REJECTED)
        }
        // B6：截断快照下盲坐标点击可能漏掉被截掉的高风险标签，确认后也不执行。
        if (effectiveAction is RilAction.TapPoint && captured.truncated) {
            return CuaConfirmedOutcome.Rejected(REASON_SCREEN_TRUNCATED_REOBSERVE)
        }
        if (effectiveAction is RilAction.TapText && captured.truncated) {
            return CuaConfirmedOutcome.Rejected(REASON_SCREEN_TRUNCATED_REOBSERVE)
        }

        if (target != null && !target.enabled) {
            return CuaConfirmedOutcome.Failed(null, "target_node_disabled")
        }

        // 台账 actionId 与 actionFingerprint 统一使用确认单签发时的 grant.actionFingerprint，
        // 与 confirmation.resolvedActionId 一致，保证 dao.ledgerByAction(taskId, resolvedActionId) 能命中。
        val fingerprint = grant.actionFingerprint
        val reservation = ledger.reserve(
            taskId = taskId,
            stepId = stepId,
            confirmationId = confirmationId,
            actionType = confirmationActionType(effectiveAction).name,
            actionId = fingerprint,
            actionTarget = describeAction(effectiveAction),
            actionContent = describeAction(effectiveAction),
            actionFingerprint = fingerprint,
        )
        if (!reservation.created || reservation.ledgerId == null) {
            // 重复点击确认不重放：台账已存在即拦截，执行计数保持不变。
            return CuaConfirmedOutcome.Failed(null, "ledger_already_reserved")
        }
        val ledgerId = reservation.ledgerId

        val outcome: CuaDriverResult? = try {
            if (effectiveAction is RilAction.OpenApp) {
                launchConfirmedApp(effectiveAction)
            } else {
                performReal(effectiveAction, latest, target)
            }
        } catch (ce: CancellationException) {
            // 取消不是「结果未知」的业务失败：先据实把台账记为 unknown，再把 CE 原样重抛。
            withContext(NonCancellable) {
                runCatching { ledger.markUnknown(ledgerId, "cancelled") }
            }
            throw ce
        } catch (t: Throwable) {
            val reason = "driver_exception:${t.javaClass.simpleName}"
            ledger.markUnknown(ledgerId, reason)
            return CuaConfirmedOutcome.Unknown(ledgerId, reason)
        }
        return when (outcome) {
            is CuaDriverResult.Failed -> {
                ledger.markFailed(ledgerId, outcome.reason)
                CuaConfirmedOutcome.Failed(ledgerId, outcome.reason)
            }

            is CuaDriverResult.Ok -> {
                val summary = "cua_executed:${describeAction(effectiveAction)}"
                ledger.markSucceeded(ledgerId, summary)
                CuaConfirmedOutcome.Succeeded(ledgerId, summary)
            }

            null -> {
                val reason = "app_launch_failed"
                ledger.markFailed(ledgerId, reason)
                CuaConfirmedOutcome.Failed(ledgerId, reason)
            }
        }
    }

    private suspend fun launchConfirmedApp(action: RilAction.OpenApp): CuaDriverResult {
        val launcher = appLauncher ?: return CuaDriverResult.Failed("app_launcher_unavailable")
        return when (val outcome = launcher.launch(action.packageName, LaunchOrigin.MODEL_PLANNED, confirmed = true)) {
            is AppLaunchOutcome.Launched -> CuaDriverResult.Ok
            is AppLaunchOutcome.ConfirmationRequired -> CuaDriverResult.Failed("app_launch_still_requires_confirmation")
            is AppLaunchOutcome.Ambiguous -> CuaDriverResult.Failed("app_launch_ambiguous")
            is AppLaunchOutcome.Failed -> CuaDriverResult.Failed(outcome.reason)
        }
    }

    private suspend fun performReal(
        action: RilAction,
        screen: UiScreenSnapshot,
        target: UiNodeItem?,
    ): CuaDriverResult {
        // P1-3：performReal 函数首行兜底 ensureActive（覆盖 executeTurn 与 executeConfirmedAction 两条调用链）。
        currentCoroutineContext().ensureActive()
        return when (action) {
            is RilAction.TapNode -> {
                val node = target ?: return CuaDriverResult.Failed("target_node_missing")
                driver.click(node)
            }

            is RilAction.TapText -> {
                // target 已在前面由 resolveTargetNode / 锚点重定位并通过了 CuaRiskGate 复检，直接执行该已校验节点。
                val node = target ?: return CuaDriverResult.Failed("tap_text_target_missing")
                driver.tapText(node)
            }

            is RilAction.Nav -> driver.nav(action.target)

            is RilAction.TapPoint -> {
                val pixel = screen.normalizedToPixel(action.x, action.y)
                    ?: return CuaDriverResult.Failed("screen_size_unknown")
                driver.tapPoint(pixel.first, pixel.second)
            }

            is RilAction.Scroll -> driver.scroll(action.direction, action.amount)
            RilAction.Back -> driver.back()

            is RilAction.TypeText -> {
                val node = target ?: return CuaDriverResult.Failed("target_node_missing")
                driver.typeText(node, action.text)
            }

            is RilAction.Read -> CuaDriverResult.Ok
            is RilAction.ConfirmSend -> CuaDriverResult.Failed("confirm_send_not_executable_in_pipeline")
            is RilAction.Handoff -> CuaDriverResult.Failed("handoff_not_executable")
            is RilAction.OpenApp -> CuaDriverResult.Failed("open_app_requires_confirmation_route")
        }
    }

    private fun resolveTapTextNode(action: RilAction.TapText, screen: UiScreenSnapshot): UiNodeItem? =
        (TapTextResolver.resolve(screen, action.text) as? TapTextResolution.Unique)?.node

    private fun resolveTargetNode(action: RilAction, screen: UiScreenSnapshot): UiNodeItem? = when (action) {
        is RilAction.TapNode -> screen.nodeById(action.nodeId)
        is RilAction.TypeText -> screen.nodeById(action.nodeId)
        is RilAction.TapText -> resolveTapTextNode(action, screen)
        else -> null
    }

    private fun highlightBounds(action: RilAction, screen: UiScreenSnapshot): IntBounds = when (action) {
        is RilAction.TapNode -> screen.nodeById(action.nodeId)?.bounds ?: IntBounds(0, 0, 0, 0)
        is RilAction.TapText -> resolveTapTextNode(action, screen)?.bounds ?: IntBounds(0, 0, 0, 0)
        is RilAction.TypeText -> screen.nodeById(action.nodeId)?.bounds ?: IntBounds(0, 0, 0, 0)
        is RilAction.TapPoint -> screen.normalizedToPixel(action.x, action.y)
            ?.let { (x, y) -> IntBounds(x - 24, y - 24, x + 24, y + 24) }
            ?: IntBounds(0, 0, 0, 0)

        else -> IntBounds(0, 0, screen.screenWidth, screen.screenHeight)
    }

    private fun describeAction(action: RilAction): String = when (action) {
        is RilAction.TapNode -> "点击 #${action.nodeId}"
        is RilAction.TapText -> "按文本定位点击控件"
        is RilAction.Nav -> "系统导航 ${action.target.wire}"
        is RilAction.TapPoint -> "点击 (${action.x},${action.y})"
        is RilAction.Scroll -> "滚动 ${action.direction.wire}"
        RilAction.Back -> "返回"
        is RilAction.TypeText -> "输入 #${action.nodeId}"
        is RilAction.Read -> "读取"
        is RilAction.ConfirmSend -> "发送（需确认）"
        is RilAction.Handoff -> "交还真人"
        is RilAction.OpenApp -> "打开 ${action.packageName}"
    }

    private fun confirmationActionType(action: RilAction) = when (action) {
        is RilAction.OpenApp -> com.xiaod.agent.core.model.ConfirmationActionType.OPEN_APP
        is RilAction.ConfirmSend -> com.xiaod.agent.core.model.ConfirmationActionType.SEND_MESSAGE
        else -> com.xiaod.agent.core.model.ConfirmationActionType.EXTERNAL_ACTION
    }

    companion object {
        /** B1：按锚点/目标在最新快照中找不到原目标（文案或位置已变）。 */
        const val REASON_TARGET_NODE_CHANGED = "target_node_changed"

        /** P2-C：含不可见控制字符的输入直接拒绝，不挂盲签确认卡。 */
        const val REASON_TYPE_TEXT_CONTROL_CHAR_REJECTED = "type_text_control_char_rejected"

        /** B6：截断快照下 TapPoint 盲点风险，拒绝无人值守/确认执行。 */
        const val REASON_SCREEN_TRUNCATED_REOBSERVE = "screen_truncated_reobserve"

        /** F1：系统权限授权弹窗包名 → 直接交还真人，小 D 不代点权限授权。 */
        const val REASON_SYSTEM_PERMISSION_DIALOG = "system_permission_dialog_handoff"
    }
}
