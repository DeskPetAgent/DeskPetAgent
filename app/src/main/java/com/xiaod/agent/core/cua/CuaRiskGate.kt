package com.xiaod.agent.core.cua

import com.xiaod.agent.core.model.ActionIdentity
import com.xiaod.agent.core.model.ActionSource
import java.text.Normalizer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 风险判定上下文（全部关键字段必填，无「省略即跳过校验」的默认值）。
 *
 * @param screen 当前屏幕快照
 * @param expectedRevision 调用方观察时的屏幕版本；与 `screen.screenRevision` 不一致即过期拦截
 * @param expectedPackageName 期望前台包名；与 `screen.normalizedPackage` 不一致即拦截
 * @param targetNode 可选：调用方缓存的目标节点；必须与快照中同 id 节点完全一致，否则拦截
 * @param switchesApp 该动作是否会导致切换 App（即使目标是当前页按钮）
 * @param mode 干跑（DRY_RUN）永不产出可自动执行手势许可
 */
data class RiskContext(
    val screen: UiScreenSnapshot,
    val expectedRevision: ScreenRevision,
    val expectedPackageName: String,
    val targetNode: UiNodeItem? = null,
    val switchesApp: Boolean = false,
    val mode: ExecutionMode,
)

/**
 * 风险门禁结果（构造函数为 internal，只能由 [CuaRiskGate] 产出）。
 *
 * - R0 且版本/包名有效：LIVE 下可自动执行并允许预采；DRY_RUN 下 `autoExecutable=false`；
 * - R1：必须手动点击确认（语音通道永远不可确认），流水线立即冻结；
 * - R2：立即交还用户手动完成，不自动执行、不截屏、不点击；
 * - revision 过期 / 包名不符 / 目标缺失或不可编辑：`blocked=true`，既不自动也不可确认继续。
 */
class RiskAssessment internal constructor(
    val risk: ActionRisk,
    val reason: String,
    val autoExecutable: Boolean,
    val requiresManualConfirmation: Boolean,
    val requiresHumanTakeover: Boolean,
    val allowsPipelinePrefetch: Boolean,
    val revisionValid: Boolean,
    val packageValid: Boolean,
    val dryRun: Boolean,
    val blocked: Boolean,
)

/**
 * 内核级一次性确认凭证：绑定规范化动作、包名与 screenRevision，只能消费一次。
 *
 * 注意：Step 3.1 尚未接执行器。Step 3.3 复用既有 `ConfirmationRequest(actionFingerprint=…)`、
 * `TaskStateRepository` 单次确认状态迁移、`source.allowsConfirmation` 拒绝与 `execution_ledger`
 * 幂等/恢复机制，但**不得照字面直接依赖现有 `AgentEngine.resolveTaskAction` 执行 CUA 动作**——
 * 该方法当前只会进入 LLM `pendingToolCalls` 分支或模拟执行器 `delay` 后直接 `markLedgerSucceeded`，
 * 会造成「动作未真实发生但台账成功」。必须在 `AgentEngine` 或专用 CUA 控制器新增明确的真实执行分支，
 * 确认 ALLOW 后调用真实无障碍/RemoteInput 执行器并据实写 `STARTED/SUCCEEDED/UNKNOWN`。
 * 本凭证只作内核辅助防御，不得单独作为执行许可。
 */
class ConfirmationGrant internal constructor(
    val actionFingerprint: String,
    val packageName: String,
    val screenRevision: ScreenRevision,
    val action: RilAction,
    /**
     * F1b：TapPoint 确认时绑定的「落点覆盖节点签名」（viewId + 脱敏 label + bounds）；
     * 仅存内存用于确认后比对，不打印不落库。非 TapPoint 为 null。
     */
    val tapPointSignature: String? = null,
) {
    private val consumed = AtomicBoolean(false)
    val isConsumed: Boolean get() = consumed.get()

    fun consume(action: RilAction, packageName: String, screenRevision: ScreenRevision): Boolean {
        val normalizedPackage = packageName.trim()
        if (normalizedPackage != this.packageName) return false
        if (screenRevision != this.screenRevision) return false
        if (action != this.action) return false
        if (actionFingerprint != CuaRiskGate.actionFingerprint(action, normalizedPackage, screenRevision)) return false
        return consumed.compareAndSet(false, true)
    }

    /**
     * 纯文本树模式的内容/目标不变消费：screenRevision 每次采样自增，因此不比对采样号，
     * 而由调用方先完成「前台包名 + 关键目标节点签名未变」校验后传入 contentUnchanged。
     */
    fun consumeSameContent(action: RilAction, packageName: String, contentUnchanged: Boolean): Boolean {
        if (!contentUnchanged) return false
        val normalizedPackage = packageName.trim()
        if (normalizedPackage != this.packageName) return false
        if (action != this.action) return false
        return consumed.compareAndSet(false, true)
    }
}

object CuaRiskGate {
    const val REASON_R0 = "r0_page_local"
    const val REASON_R1_SEND = "r1_send_message_manual_confirmation"
    const val REASON_R1_CROSS_APP = "r1_cross_app_manual_confirmation"
    const val REASON_R1_EXTERNAL_WRITE = "r1_external_write_manual_confirmation"
    const val REASON_R1_BLIND_TAP = "r1_blind_coordinate_tap_manual_confirmation"
    const val REASON_R1_CONTROL_CHAR = "r1_type_text_control_char_manual_confirmation"
    /** Step 3.2 管线层：纯文本无障碍模式无 FLAG_SECURE 证据，普通输入框输入也不得无人值守自动写入。 */
    const val REASON_R1_TYPE_TEXT = "r1_type_text_manual_confirmation"

    /** F1 管线层：LIVE 自动手势仅限只读/滚动/返回，所有普通点击（TapNode/TapPoint/TapText）统一升 R1 手动确认。 */
    const val REASON_R1_TAP_MANUAL = "r1_tap_manual_confirmation"

    /** nav(HOME/RECENTS) 会离开当前 App 进入系统桌面或最近任务，按跨 App 边界挂 R1 手动确认；BACK 保持 R0。 */
    const val REASON_R1_LEAVE_APP = "r1_nav_leave_app_manual_confirmation"
    const val REASON_TAP_TEXT_NOT_FOUND = "tap_text_target_not_found"
    const val REASON_TAP_TEXT_AMBIGUOUS = "tap_text_target_ambiguous"
    const val REASON_TAP_TEXT_INVALID = "tap_text_query_invalid"
    const val REASON_R2_HANDOFF = "r2_handoff_human_takeover"
    const val REASON_R2_SENSITIVE_SCREEN = "r2_sensitive_screen_human_takeover"
    const val REASON_R2_SENSITIVE_FIELD = "r2_sensitive_field_human_takeover"
    const val REASON_R2_PAYMENT_ACTION = "r2_payment_action_human_takeover"
    const val REASON_STALE_REVISION = "stale_screen_revision"
    const val REASON_PACKAGE_MISMATCH = "package_mismatch"
    const val REASON_TARGET_NODE_MISSING = "target_node_missing"
    const val REASON_TARGET_NODE_MISMATCH = "target_node_mismatch"
    const val REASON_TARGET_NOT_EDITABLE = "type_target_not_editable"

    /** TapNode 区域级候选的几何包含容差（像素）。 */
    const val CONTAINMENT_TOLERANCE_PX = 2

    private sealed interface Base {
        data class Risk(val risk: ActionRisk, val reason: String) : Base
        data class Blocked(val reason: String) : Base
    }

    fun assess(action: RilAction, context: RiskContext): RiskAssessment {
        val screen = context.screen
        val expectedPackage = context.expectedPackageName.trim()
        val packageValid = expectedPackage.isNotEmpty() && screen.normalizedPackage == expectedPackage
        val revisionValid = screen.screenRevision == context.expectedRevision
        val dryRun = context.mode == ExecutionMode.DRY_RUN

        if (!revisionValid || !packageValid) {
            val reason = if (!revisionValid) {
                "$REASON_STALE_REVISION:expected=${context.expectedRevision.value},actual=${screen.screenRevision.value}"
            } else {
                REASON_PACKAGE_MISMATCH
            }
            return blockedAssessment(
                risk = fallbackRisk(action, context),
                reason = reason,
                revisionValid = revisionValid,
                packageValid = packageValid,
                dryRun = dryRun,
            )
        }

        context.targetNode?.let { provided ->
            val actual = screen.nodeById(provided.id)
            val expectedId = when (action) {
                is RilAction.TapNode -> action.nodeId
                is RilAction.TypeText -> action.nodeId
                else -> null
            }
            if (actual == null || actual != provided || (expectedId != null && provided.id != expectedId)) {
                return blockedAssessment(
                    ActionRisk.R1,
                    REASON_TARGET_NODE_MISMATCH,
                    revisionValid = true,
                    packageValid = true,
                    dryRun = dryRun,
                )
            }
        }

        return when (val base = classifyBase(action, context, screen)) {
            is Base.Blocked -> blockedAssessment(
                ActionRisk.R1,
                base.reason,
                revisionValid = true,
                packageValid = true,
                dryRun = dryRun,
            )

            is Base.Risk -> buildAssessment(
                risk = base.risk,
                reason = base.reason,
                revisionValid = true,
                packageValid = true,
                dryRun = dryRun,
            )
        }
    }

    /** UI 预检：是否允许向用户展示手动确认入口（不是执行许可；语音来源永远为 false）。 */
    fun isConfirmationUiAllowed(assessment: RiskAssessment, source: ActionSource): Boolean =
        assessment.requiresManualConfirmation &&
            !assessment.requiresHumanTakeover &&
            assessment.revisionValid &&
            assessment.packageValid &&
            !assessment.dryRun &&
            !assessment.blocked &&
            source.allowsConfirmation

    /**
     * Step 3.2 管线策略（不改变 Step 3.1 [assess] 定义）：
     * 纯文本无障碍树无 FLAG_SECURE 证据，LIVE 下无人值守自动执行仅限只读/滚动/返回（Scroll/Back/Read）；
     * 所有普通点击（TapNode/TapPoint R0）与文字输入（TypeText R0）统一升 R1 手动确认，
     * 与手机操控面板「外部点击均弹手动确认卡」承诺一致。R2/已拦截/干跑保持原样。
     */
    fun enforcePipelinePolicy(action: RilAction, assessment: RiskAssessment): RiskAssessment {
        if (assessment.risk != ActionRisk.R0 || assessment.blocked || assessment.requiresHumanTakeover) {
            return assessment
        }
        val manualReason = when (action) {
            is RilAction.TypeText -> REASON_R1_TYPE_TEXT
            is RilAction.TapNode, is RilAction.TapPoint, is RilAction.TapText -> REASON_R1_TAP_MANUAL
            else -> return assessment
        }
        return RiskAssessment(
            risk = ActionRisk.R1,
            reason = manualReason,
            autoExecutable = false,
            requiresManualConfirmation = true,
            requiresHumanTakeover = false,
            allowsPipelinePrefetch = false,
            revisionValid = assessment.revisionValid,
            packageValid = assessment.packageValid,
            dryRun = assessment.dryRun,
            blocked = false,
        )
    }

    /**
     * 签发绑定动作/包名/版本的一次性确认凭证；不满足 R1 手动确认条件时返回 null。
     * 内部按 `assess(action, context)` 重算，不信任外部传入的 assessment，防止「拿 A 的评估给 B 签发」。
     */
    fun issueConfirmationGrant(
        assessment: RiskAssessment,
        action: RilAction,
        context: RiskContext,
        source: ActionSource,
    ): ConfirmationGrant? {
        val base = assess(action, context)
        val pipeline = enforcePipelinePolicy(action, base)
        // Step 3.1 兼容（保护 CuaRiskGateTest 零改动）：TypeText 管线收紧无条件生效；
        // TapNode/TapPoint 的管线升级在「传入的是别的动作的外来 R1 评估」时不生效——
        // 真实链路 executeTurn → AwaitingConfirmation 传入的是 R1 TAP_MANUAL 或同动作 R0 评估；
        // 而拿 A 的 R1 评估给 R0 点击签发仍按重算拒绝。
        val fresh = when {
            pipeline.reason != REASON_R1_TAP_MANUAL -> pipeline
            assessment.risk == ActionRisk.R1 && assessment.reason != REASON_R1_TAP_MANUAL -> base
            else -> pipeline
        }
        if (!isConfirmationUiAllowed(fresh, source)) return null
        if (fresh.risk != ActionRisk.R1) return null
        val packageName = context.screen.normalizedPackage
        val revision = context.screen.screenRevision
        // F1b：TapPoint 无锚点，签发时绑定落点覆盖节点签名（脱敏 label），确认后重算比对防同包跳页盲点。
        val tapPointSignature = if (action is RilAction.TapPoint) {
            tapPointTargetSignature(
                screen = context.screen,
                maskedScreen = AndroidSecureMask.sanitizeScreen(context.screen).maskedScreen,
                action = action,
            )
        } else {
            null
        }
        return ConfirmationGrant(
            actionFingerprint = actionFingerprint(action, packageName, revision),
            packageName = packageName,
            screenRevision = revision,
            action = action,
            tapPointSignature = tapPointSignature,
        )
    }

    /** 干跑永不执行真实手势；实操也只放行未被拦截的 R0 自动动作，R1 仍需走确认。 */
    fun allowsUnattendedGesture(assessment: RiskAssessment, mode: ExecutionMode): Boolean =
        mode == ExecutionMode.LIVE &&
            assessment.autoExecutable &&
            assessment.revisionValid &&
            assessment.packageValid &&
            !assessment.blocked &&
            !assessment.dryRun

    /** 规范化动作 + 包名 + 屏幕版本的绑定指纹（NFC 规范化后计算，不含任何展示差异）。 */
    fun actionFingerprint(action: RilAction, packageName: String, screenRevision: ScreenRevision): String {
        val canonical = buildString {
            append(
                when (action) {
                    is RilAction.TapNode -> "tap#"
                    is RilAction.TapText -> "tap_text"
                    is RilAction.Nav -> "nav"
                    is RilAction.TapPoint -> "tap@"
                    is RilAction.Scroll -> "scroll"
                    RilAction.Back -> "back"
                    is RilAction.TypeText -> "type#"
                    is RilAction.Read -> "read"
                    is RilAction.ConfirmSend -> "confirm"
                    is RilAction.Handoff -> "handoff"
                    is RilAction.OpenApp -> "open"
                },
            )
            append('|')
            append(packageName.trim())
            append('|')
            append(screenRevision.value)
            append('|')
            when (action) {
                is RilAction.TapNode -> append(action.nodeId)
                is RilAction.TapText -> append(normalizeText(action.text))
                is RilAction.Nav -> append(action.target.wire)
                is RilAction.TapPoint -> append("${action.x},${action.y}")
                is RilAction.Scroll -> append("${action.direction.wire},${action.amount}")
                RilAction.Back -> append("back")
                is RilAction.TypeText -> append("${action.nodeId}|${normalizeText(action.text)}")
                is RilAction.Read -> append(normalizeText(action.text))
                is RilAction.ConfirmSend -> append("${normalizeText(action.target)}|${normalizeText(action.content)}")
                is RilAction.Handoff -> append(action.reason)
                is RilAction.OpenApp -> append("${action.packageName}|${normalizeText(action.label)}")
            }
        }
        return ActionIdentity.sha256Hex(canonical).take(32)
    }

    private fun normalizeText(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFC)

    private fun classifyBase(action: RilAction, context: RiskContext, screen: UiScreenSnapshot): Base {
        if (action is RilAction.Handoff) {
            return Base.Risk(ActionRisk.R2, "$REASON_R2_HANDOFF:${action.reason}")
        }
        val sensitiveScreen = AndroidSecureMask.detectSensitiveScreen(screen)
        if (sensitiveScreen.sensitive) {
            return Base.Risk(
                ActionRisk.R2,
                "$REASON_R2_SENSITIVE_SCREEN:${sensitiveScreen.kind?.name?.lowercase()}",
            )
        }
        if (action is RilAction.ConfirmSend) {
            return Base.Risk(ActionRisk.R1, REASON_R1_SEND)
        }
        if (action is RilAction.OpenApp) {
            return Base.Risk(ActionRisk.R1, REASON_R1_CROSS_APP)
        }
        if (context.switchesApp) {
            return Base.Risk(ActionRisk.R1, REASON_R1_CROSS_APP)
        }
        return when (action) {
            is RilAction.Read, is RilAction.Scroll, RilAction.Back -> Base.Risk(ActionRisk.R0, REASON_R0)

            is RilAction.Nav -> when (action.target) {
                // BACK 属于页内导航 R0；HOME/RECENTS 离开当前 App，必须 R1 手动确认。
                NavTarget.BACK -> Base.Risk(ActionRisk.R0, REASON_R0)
                NavTarget.HOME, NavTarget.RECENTS -> Base.Risk(ActionRisk.R1, REASON_R1_LEAVE_APP)
            }

            is RilAction.TapText -> {
                val resolved = when (val result = TapTextResolver.resolve(screen, action.text)) {
                    is TapTextResolution.Unique -> result.node
                    TapTextResolution.NotFound -> return Base.Blocked(REASON_TAP_TEXT_NOT_FOUND)
                    is TapTextResolution.Ambiguous ->
                        return Base.Blocked("$REASON_TAP_TEXT_AMBIGUOUS:${result.matchCount}")
                    TapTextResolution.InvalidQuery -> return Base.Blocked(REASON_TAP_TEXT_INVALID)
                }
                val provided = context.targetNode
                if (provided != null && (provided.id != resolved.id || screen.nodeById(provided.id) != provided)) {
                    return Base.Blocked(REASON_TARGET_NODE_MISMATCH)
                }
                if (!resolved.bounds.isEmpty) {
                    classifyTapCandidates(tapNodeCandidates(screen, resolved))
                } else {
                    classifyNodeTap(resolved)
                }
            }

            is RilAction.TapNode -> {
                val target = screen.nodeById(action.nodeId)
                    ?: return Base.Blocked(REASON_TARGET_NODE_MISSING)
                if (!target.bounds.isEmpty) {
                    // 区域级纵深防绕过：中心点覆盖节点 + target 自身 + 几何上完全包含于 target.bounds 内
                    // （2px 容差）或中心点落在 target.bounds 内的非空节点，全部取最高风险。
                    // 只按几何包含/中心落入取候选，相邻不重叠的兄弟按钮不会被误伤。
                    classifyTapCandidates(tapNodeCandidates(screen, target))
                } else {
                    classifyNodeTap(target)
                }
            }

            is RilAction.TapPoint -> {
                val pixel = screen.normalizedToPixel(action.x, action.y)
                    ?: return Base.Risk(ActionRisk.R1, REASON_R1_BLIND_TAP)
                val candidates = screen.nodesAt(pixel.first, pixel.second)
                if (candidates.isEmpty()) {
                    return Base.Risk(ActionRisk.R1, REASON_R1_BLIND_TAP)
                }
                val providedTarget = context.targetNode
                if (providedTarget != null && candidates.none { it.id == providedTarget.id }) {
                    return Base.Blocked(REASON_TARGET_NODE_MISMATCH)
                }
                classifyTapCandidates(candidates)
            }

            is RilAction.TypeText -> {
                val target = screen.nodeById(action.nodeId)
                    ?: return Base.Blocked(REASON_TARGET_NODE_MISSING)
                if (!target.editable) {
                    return Base.Blocked(REASON_TARGET_NOT_EDITABLE)
                }
                if (containsUnsafeText(action.text)) {
                    return Base.Risk(ActionRisk.R1, REASON_R1_CONTROL_CHAR)
                }
                if (AndroidSecureMask.isSensitiveInputNode(target)) {
                    Base.Risk(ActionRisk.R2, REASON_R2_SENSITIVE_FIELD)
                } else {
                    Base.Risk(ActionRisk.R0, REASON_R0)
                }
            }

            else -> Base.Risk(ActionRisk.R0, REASON_R0)
        }
    }

    /** 同一落点覆盖多个节点（父容器在前、子按钮在后）时取最高风险：R2 > R1 > R0。 */
    private fun classifyTapCandidates(candidates: List<UiNodeItem>): Base {
        var highest: Base.Risk? = null
        candidates.forEach { candidate ->
            val result = classifyNodeTap(candidate)
            if (result is Base.Risk && (highest == null || result.risk.ordinal > highest!!.risk.ordinal)) {
                highest = result
            }
        }
        return highest ?: Base.Risk(ActionRisk.R1, REASON_R1_BLIND_TAP)
    }

    /** 区域级候选：中心点覆盖节点 + target 自身 + 几何包含/中心落入 target.bounds 的非空节点。 */
    private fun tapNodeCandidates(screen: UiScreenSnapshot, target: UiNodeItem): List<UiNodeItem> {
        val candidates = LinkedHashMap<Int, UiNodeItem>()
        screen.nodesAt(target.bounds.centerX, target.bounds.centerY)
            .forEach { candidates[it.id] = it }
        candidates[target.id] = target
        val targetBounds = target.bounds
        screen.nodes.forEach { node ->
            if (node.id == target.id || node.bounds.isEmpty) return@forEach
            val fullyContained = node.bounds.left >= targetBounds.left - CONTAINMENT_TOLERANCE_PX &&
                node.bounds.top >= targetBounds.top - CONTAINMENT_TOLERANCE_PX &&
                node.bounds.right <= targetBounds.right + CONTAINMENT_TOLERANCE_PX &&
                node.bounds.bottom <= targetBounds.bottom + CONTAINMENT_TOLERANCE_PX
            val centerInside = targetBounds.contains(node.bounds.centerX, node.bounds.centerY)
            if (fullyContained || centerInside) {
                candidates[node.id] = node
            }
        }
        return candidates.values.toList()
    }

    private fun classifyNodeTap(target: UiNodeItem): Base {
        if (AndroidSecureMask.isSensitiveInputNode(target)) {
            return Base.Risk(ActionRisk.R2, REASON_R2_SENSITIVE_FIELD)
        }
        val label = listOf(target.text, target.contentDescription, target.viewId).joinToString(" ")
        if (AndroidSecureMask.isPaymentActionLabel(label)) {
            return Base.Risk(ActionRisk.R2, REASON_R2_PAYMENT_ACTION)
        }
        if (AndroidSecureMask.isExternalWriteLabel(label)) {
            return Base.Risk(ActionRisk.R1, REASON_R1_EXTERNAL_WRITE)
        }
        return Base.Risk(ActionRisk.R0, REASON_R0)
    }

    private fun containsUnsafeText(text: String): Boolean {
        var index = 0
        while (index < text.length) {
            val cp = text.codePointAt(index)
            if (cp < 0x20 || cp == 0x7f) return true
            val type = Character.getType(cp)
            if (type == Character.FORMAT.toInt() ||
                type == Character.CONTROL.toInt() ||
                type == Character.LINE_SEPARATOR.toInt() ||
                type == Character.PARAGRAPH_SEPARATOR.toInt() ||
                type == Character.SURROGATE.toInt()
            ) {
                return true
            }
            index += Character.charCount(cp)
        }
        return false
    }

    private fun fallbackRisk(action: RilAction, context: RiskContext): ActionRisk = when (action) {
        is RilAction.Handoff -> ActionRisk.R2
        is RilAction.ConfirmSend, is RilAction.OpenApp -> ActionRisk.R1
        is RilAction.Nav -> if (action.target == NavTarget.BACK) ActionRisk.R0 else ActionRisk.R1
        else -> if (context.switchesApp) ActionRisk.R1 else ActionRisk.R0
    }

    private fun buildAssessment(
        risk: ActionRisk,
        reason: String,
        revisionValid: Boolean,
        packageValid: Boolean,
        dryRun: Boolean,
    ): RiskAssessment = when (risk) {
        ActionRisk.R0 -> RiskAssessment(
            risk = ActionRisk.R0,
            reason = reason,
            autoExecutable = !dryRun,
            requiresManualConfirmation = false,
            requiresHumanTakeover = false,
            allowsPipelinePrefetch = !dryRun,
            revisionValid = revisionValid,
            packageValid = packageValid,
            dryRun = dryRun,
            blocked = false,
        )

        ActionRisk.R1 -> RiskAssessment(
            risk = ActionRisk.R1,
            reason = reason,
            autoExecutable = false,
            requiresManualConfirmation = true,
            requiresHumanTakeover = false,
            allowsPipelinePrefetch = false,
            revisionValid = revisionValid,
            packageValid = packageValid,
            dryRun = dryRun,
            blocked = false,
        )

        ActionRisk.R2 -> RiskAssessment(
            risk = ActionRisk.R2,
            reason = reason,
            autoExecutable = false,
            requiresManualConfirmation = false,
            requiresHumanTakeover = true,
            allowsPipelinePrefetch = false,
            revisionValid = revisionValid,
            packageValid = packageValid,
            dryRun = dryRun,
            blocked = true,
        )
    }

    private fun blockedAssessment(
        risk: ActionRisk,
        reason: String,
        revisionValid: Boolean,
        packageValid: Boolean,
        dryRun: Boolean,
    ): RiskAssessment = RiskAssessment(
        risk = risk,
        reason = reason,
        autoExecutable = false,
        requiresManualConfirmation = false,
        requiresHumanTakeover = risk == ActionRisk.R2,
        allowsPipelinePrefetch = false,
        revisionValid = revisionValid,
        packageValid = packageValid,
        dryRun = dryRun,
        blocked = true,
    )
}

/** `tap_text` 目标定位结果（纯 Kotlin，全部匹配基于脱敏后的快照）。 */
sealed interface TapTextResolution {
    data class Unique(val node: UiNodeItem) : TapTextResolution
    data object NotFound : TapTextResolution
    data class Ambiguous(val matchCount: Int) : TapTextResolution
    data object InvalidQuery : TapTextResolution
}

/**
 * `tap_text` 唯一目标解析器：
 * - 只在脱敏后快照的「可见、可点、启用且非敏感遮罩」节点池里查找（绝不匹配密码/卡号/验证码等 `[MASKED_SECRET]` 节点）；
 * - 精确匹配（text 或 contentDescription 相等，忽略首尾空白）优先；有多个精确命中即 Ambiguous，不降级模糊猜；
 * - 无精确命中且查询 ≥ 2 字时才允许「唯一包含命中」；0 个返回 NotFound，≥2 个返回 Ambiguous，绝不盲点。
 */
object TapTextResolver {
    const val MAX_QUERY_CHARS = 100

    fun resolve(screen: UiScreenSnapshot, rawQuery: String): TapTextResolution {
        val query = rawQuery.trim()
        if (query.isEmpty() ||
            query.length > MAX_QUERY_CHARS ||
            query == AndroidSecureMask.MASKED_SECRET ||
            containsUnsafe(query)
        ) {
            return TapTextResolution.InvalidQuery
        }
        val plan = AndroidSecureMask.sanitizeScreen(screen)
        val pool = plan.maskedScreen.nodes
            .asSequence()
            .filter { it.clickable && it.enabled && !it.isPassword }
            .filter { it.id !in plan.maskedNodeIds }
            .distinctBy { it.id }
            .toList()

        val exact = pool.filter { node ->
            node.text.trim().equals(query, ignoreCase = true) ||
                (node.contentDescription.isNotBlank() &&
                    node.contentDescription.trim().equals(query, ignoreCase = true))
        }
        if (exact.size == 1) return TapTextResolution.Unique(exact.single())
        if (exact.size > 1) return TapTextResolution.Ambiguous(exact.size)

        if (query.length >= 2) {
            val partial = pool.filter { node ->
                node.text.contains(query, ignoreCase = true) ||
                    node.contentDescription.contains(query, ignoreCase = true)
            }
            if (partial.size == 1) return TapTextResolution.Unique(partial.single())
            if (partial.size > 1) return TapTextResolution.Ambiguous(partial.size)
        }
        return TapTextResolution.NotFound
    }

    private fun containsUnsafe(text: String): Boolean {
        var index = 0
        while (index < text.length) {
            val cp = text.codePointAt(index)
            if (cp < 0x20 || cp == 0x7f) return true
            val type = Character.getType(cp)
            if (type == Character.FORMAT.toInt() ||
                type == Character.CONTROL.toInt() ||
                type == Character.LINE_SEPARATOR.toInt() ||
                type == Character.PARAGRAPH_SEPARATOR.toInt() ||
                type == Character.SURROGATE.toInt()
            ) {
                return true
            }
            index += Character.charCount(cp)
        }
        return false
    }
}
