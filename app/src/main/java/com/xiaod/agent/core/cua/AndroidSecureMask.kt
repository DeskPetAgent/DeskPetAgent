package com.xiaod.agent.core.cua

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import java.text.Normalizer
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Freefall 风格端侧隐私遮罩（纯逻辑部分可 JVM 单测）。
 *
 * 红线：付款页 / 密码页 / 生物识别 / FLAG_SECURE 一律 R2 交还真人，不截屏、不点击。
 * 在把无障碍树或截图交给模型之前，本对象负责：
 * 1. 树级脱敏：密码节点、密码/验证码/动态口令/身份证/银行卡号命中节点替换为 [MASKED_SECRET]，
 *    相邻节点拆分的「验证码」+「482910」也会一并识别；`windowTitle` 同样脱敏；
 * 2. 帧级遮罩：给出需要涂黑的敏感节点屏幕像素 bounds；敏感界面直接禁止截图（captureAllowed=false、
 *    blackoutRequired=true，不依赖节点并集涂全屏）；坐标换算由 [mapScreenBoundsToBitmap] 完成；
 * 3. 敏感界面识别：收银台/支付密码/付款码/生物识别/密码键盘/敏感金融包名/FLAG_SECURE。
 *
 * 注意：`UiScreenSnapshot.isSecureWindow` 是外部采集层证据，Android 无障碍 API 读不到其他 App 的
 * FLAG_SECURE 位；Step 3.2 采集层遇到黑帧/取帧异常/无法确认时必须按敏感处理（fail-closed），
 * 不得把黑帧当正常帧外发。
 */
object AndroidSecureMask {
    const val MASKED_SECRET = "[MASKED_SECRET]"

    enum class SensitiveKind(val label: String) {
        SECURE_WINDOW("FLAG_SECURE / 黑帧受保护界面"),
        PAYMENT_PAGE("付款 / 收银台界面"),
        BIOMETRIC("生物识别验证"),
        PASSWORD_KEYBOARD("密码键盘 / 密码输入"),
    }

    data class SensitiveScreen(
        val sensitive: Boolean,
        val kind: SensitiveKind? = null,
        val reason: String = "",
    )

    /**
     * 屏幕坐标（物理像素）→ 截图 Bitmap 像素的换算参数。
     * `captureLeft/captureTop` 为截图区域左上角在源屏幕中的像素坐标（裁状态栏等），
     * `captureWidth/captureHeight` 为该区域在源屏幕中的像素尺寸，`bitmapWidth/Height` 为其降采样后的尺寸。
     */
    data class ScreenToBitmapTransform(
        val sourceWidth: Int,
        val sourceHeight: Int,
        val bitmapWidth: Int,
        val bitmapHeight: Int,
        val captureLeft: Int = 0,
        val captureTop: Int = 0,
        val captureWidth: Int = sourceWidth - captureLeft,
        val captureHeight: Int = sourceHeight - captureTop,
    ) {
        val valid: Boolean
            get() = sourceWidth > 0 && sourceHeight > 0 &&
                bitmapWidth > 0 && bitmapHeight > 0 &&
                captureLeft >= 0 && captureTop >= 0 &&
                captureWidth > 0 && captureHeight > 0 &&
                captureLeft.toLong() + captureWidth <= sourceWidth &&
                captureTop.toLong() + captureHeight <= sourceHeight
    }

    data class MaskPlan(
        val maskedScreen: UiScreenSnapshot,
        val maskedNodeIds: Set<Int>,
        val maskBounds: List<IntBounds>,
        val maskedNodeCount: Int,
        val requiresHumanTakeover: Boolean,
        val captureAllowed: Boolean,
        val blackoutRequired: Boolean,
        val sensitiveKind: SensitiveKind? = null,
        val sensitiveReason: String = "",
    )

    private const val OTP_KEYWORD_PATTERN =
        "(验证码|校验码|动态码|动态口令|口令|一次性密码|verification\\s*code|security\\s*code|" +
            "one[-\\s]?time\\s*(?:passcode|password|code)|passcode|\\botp\\b)"

    private val PASSWORD_VIEW_ID = Regex("""(?i)(password|passwd|pwd|passcode|secret|token)""")
    private val PASSWORD_HINT = Regex("""(?i)(密码|口令|安全键盘|password|passwd|passcode|\bpin\b)""")
    private val PASSWORD_SCREEN_TEXT = Regex(
        """(?i)(enter\s+password|password\s*[:：]|passcode|请输入[^\n]{0,6}密码|输入[^\n]{0,6}密码|密码键盘|安全键盘|支付密码)""",
    )
    private val OTP_VIEW_ID = Regex(
        """(?i)(otp|sms.?code|verify.?code|verification.?code|auth.?code|one.?time|passcode|验证码|校验码|动态码|动态口令|口令)""",
    )
    private val OTP_LABEL = Regex("(?i)$OTP_KEYWORD_PATTERN")
    private val OTP_TEXT = Regex("(?i)$OTP_KEYWORD_PATTERN[^\\d]{0,12}\\d{4,8}")
    private val OTP_TEXT_REVERSED = Regex("(?i)\\d{4,8}[^\\d]{0,6}$OTP_KEYWORD_PATTERN")
    private val SHORT_OTP_VALUE = Regex("""^\d{4,8}$""")
    private val ID_CARD_18 = Regex(
        """(?<!\d)[1-9]\d{5}(?:19|20)\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01])\d{3}[\dXx](?!\d)""",
    )
    private val ID_CARD_15 = Regex(
        """(?<!\d)[1-9]\d{7}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01])\d{3}(?!\d)""",
    )
    private val BANK_CARD = Regex("""(?<!\d)\d(?:[ \-]*\d){15,18}(?!\d)""")
    private val ID_VIEW_ID = Regex("""(?i)(id.?card|idcard|identity.?card|身份证)""")
    private val BANK_VIEW_ID = Regex("""(?i)(bank.?card|card.?number|银行卡|卡号)""")
    private val PASSWORD_CLASS_HINT = Regex("""(?i)(password|passwd|pwd|passcode|secure.?keyboard|numeric.?password)""")
    private val SENSITIVE_PACKAGE = Regex(
        """(?i)(alipay|unionpay|bank|cmb|icbc|ccb|abchina|bocom|psbc|spdb|cmbc|cebbank|bankcomm|hxb|pingan)""",
    )

    /** 整屏 R2 锁定词：只保留明确的收银台/支付密码/生物识别/付款码/密码界面特征，避免泛词误锁。 */
    private val SCREEN_SENSITIVE_KEYWORDS = listOf(
        "收银台",
        "支付密码",
        "付款码",
        "免密支付",
        "指纹支付",
        "面容支付",
        "支付宝付款",
        "安全键盘",
        "密码键盘",
        "请输入密码",
        "输入密码",
        "checkout",
        "cashier",
        "payment summary",
        "payment method",
        "payment details",
        "payment page",
        "billing address",
    )

    private val SCREEN_TITLE_EXACT = setOf(
        "payment",
        "pay",
        "checkout",
        "confirm payment",
        "pay now",
        "支付",
        "付款",
        "确认支付",
    )

    private val BIOMETRIC_KEYWORDS = listOf(
        "指纹支付",
        "面容支付",
        "指纹识别",
        "面容识别",
        "人脸识别",
        "验证指纹",
        "请验证指纹",
        "请进行面容识别",
        "生物识别",
        "touch id",
        "face id",
    )

    /** 按钮级支付/扣款动作：只作用于命中的目标节点（点击升 R2），不锁整屏导航/只读。 */
    private val PAYMENT_ACTION_KEYWORDS = listOf(
        "确认支付",
        "立即支付",
        "去支付",
        "立即付款",
        "确认付款",
        "支付订单",
        "付款码",
    )
    private val PAYMENT_ACTION_BARE = setOf("支付", "付款")
    private val PAYMENT_ACTION_EN = Regex(
        """(?i)\b(pay|pay now|confirm payment|checkout|purchase|buy now|place order|payment)\b""",
    )

    /** 按钮级外部写入动作：只作用于命中的目标节点（点击升 R1 手动确认）。 */
    private val EXTERNAL_WRITE_KEYWORDS = listOf(
        "发送",
        "提交",
        "发布",
        "删除",
        "下单",
        "购买",
        "立即购买",
        "确认订单",
        "加入购物车",
        "转账",
        "授权",
        "关注",
        "退出登录",
        "注销",
        "清空",
        "保存",
        "修改",
        "确认",
        "确定",
        "微信支付",
        "支付宝",
        "待支付",
        "取消订单",
    )
    private val EXTERNAL_WRITE_EN = Regex(
        """(?i)\b(send|submit|confirm|ok|delete|remove|transfer|order|buy|save|publish|post|follow|unfollow|logout|clear|edit|modify|apply|accept|agree)\b""",
    )

    private fun normalizeForMatch(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFKC)

    /** 单段文本是否命中密码/验证码/动态口令/身份证/银行卡号规则。 */
    fun isSensitiveText(raw: String): Boolean {
        if (raw.isBlank()) return false
        val text = normalizeForMatch(raw)
        if (PASSWORD_HINT.containsMatchIn(text)) return true
        if (OTP_TEXT.containsMatchIn(text) || OTP_TEXT_REVERSED.containsMatchIn(text)) return true
        if (ID_CARD_18.containsMatchIn(text) || ID_CARD_15.containsMatchIn(text)) return true
        if (BANK_CARD.containsMatchIn(text)) return true
        return false
    }

    /** 节点级脱敏判定：密码标志、密码/验证码/动态口令/身份证/银行卡号命中。 */
    fun isSensitiveNode(node: UiNodeItem): Boolean {
        if (node.isPassword) return true
        val text = normalizeForMatch(node.text)
        val desc = normalizeForMatch(node.contentDescription)
        val combined = "$text\n$desc"
        if (PASSWORD_VIEW_ID.containsMatchIn(node.viewId)) return true
        if (PASSWORD_HINT.containsMatchIn(text) || PASSWORD_HINT.containsMatchIn(desc)) return true
        if (OTP_VIEW_ID.containsMatchIn(node.viewId) && combined.any { it.isDigit() }) return true
        if (OTP_TEXT.containsMatchIn(combined) || OTP_TEXT_REVERSED.containsMatchIn(combined)) return true
        if (ID_CARD_18.containsMatchIn(combined) || ID_CARD_15.containsMatchIn(combined)) return true
        if (BANK_CARD.containsMatchIn(combined)) return true
        if (ID_VIEW_ID.containsMatchIn(node.viewId) && (text.isNotBlank() || desc.isNotBlank())) return true
        if (BANK_VIEW_ID.containsMatchIn(node.viewId) && (text.isNotBlank() || desc.isNotBlank())) return true
        return false
    }

    /** 需要强制 R2 交还的输入/展示节点（密码 / 验证码 / 动态口令）。 */
    fun isSensitiveInputNode(node: UiNodeItem?): Boolean {
        if (node == null) return false
        if (node.isPassword) return true
        if (PASSWORD_VIEW_ID.containsMatchIn(node.viewId)) return true
        if (OTP_VIEW_ID.containsMatchIn(node.viewId)) return true
        val text = normalizeForMatch(node.text)
        val desc = normalizeForMatch(node.contentDescription)
        if (node.editable && (PASSWORD_HINT.containsMatchIn(text) || PASSWORD_HINT.containsMatchIn(desc))) {
            return true
        }
        if (PASSWORD_SCREEN_TEXT.containsMatchIn(text) || PASSWORD_SCREEN_TEXT.containsMatchIn(desc)) {
            return true
        }
        if (OTP_TEXT.containsMatchIn(text) || OTP_TEXT.containsMatchIn(desc)) return true
        if (OTP_TEXT_REVERSED.containsMatchIn(text) || OTP_TEXT_REVERSED.containsMatchIn(desc)) return true
        return false
    }

    fun isPaymentActionLabel(text: String): Boolean {
        val normalized = normalizeForMatch(text).trim().trim('。', '!', '！', ' ')
        val lower = normalized.lowercase()
        if (PAYMENT_ACTION_KEYWORDS.any { lower.contains(it) }) return true
        if (lower in PAYMENT_ACTION_BARE) return true
        return PAYMENT_ACTION_EN.containsMatchIn(normalized)
    }

    fun isExternalWriteLabel(text: String): Boolean {
        val normalized = normalizeForMatch(text)
        val lower = normalized.lowercase()
        if (EXTERNAL_WRITE_KEYWORDS.any { lower.contains(it) }) return true
        return EXTERNAL_WRITE_EN.containsMatchIn(normalized)
    }

    fun detectSensitiveScreen(screen: UiScreenSnapshot): SensitiveScreen {
        if (screen.isSecureWindow) {
            return SensitiveScreen(true, SensitiveKind.SECURE_WINDOW, "flag_secure_or_capture_failure")
        }
        if (SENSITIVE_PACKAGE.containsMatchIn(screen.normalizedPackage)) {
            return SensitiveScreen(true, SensitiveKind.PAYMENT_PAGE, "sensitive_package")
        }
        val joined = buildString {
            append(screen.windowTitle)
            append('\n')
            screen.nodes.forEach { node ->
                append(node.text)
                append('\n')
                append(node.contentDescription)
                append('\n')
                append(node.viewId)
                append('\n')
                append(node.className)
                append('\n')
            }
        }
        val normalized = normalizeForMatch(joined)
        val lower = normalized.lowercase()
        val titleNormalized = normalizeForMatch(screen.windowTitle).trim().lowercase()

        if (titleNormalized in SCREEN_TITLE_EXACT) {
            return SensitiveScreen(true, SensitiveKind.PAYMENT_PAGE, "payment_title:$titleNormalized")
        }
        SCREEN_SENSITIVE_KEYWORDS.firstOrNull { lower.contains(it) }?.let { keyword ->
            return SensitiveScreen(true, SensitiveKind.PAYMENT_PAGE, "payment_feature:$keyword")
        }
        BIOMETRIC_KEYWORDS.firstOrNull { lower.contains(it) }?.let { keyword ->
            return SensitiveScreen(true, SensitiveKind.BIOMETRIC, "biometric_feature:$keyword")
        }
        val hasPasswordFlag = screen.keyboardIsPassword ||
            PASSWORD_SCREEN_TEXT.containsMatchIn(normalizeForMatch(screen.windowTitle)) ||
            screen.nodes.any { node ->
            node.isPassword ||
                PASSWORD_CLASS_HINT.containsMatchIn(node.viewId) ||
                PASSWORD_CLASS_HINT.containsMatchIn(node.className) ||
                PASSWORD_SCREEN_TEXT.containsMatchIn(normalizeForMatch(node.text)) ||
                PASSWORD_SCREEN_TEXT.containsMatchIn(normalizeForMatch(node.contentDescription))
        }
        if (hasPasswordFlag) {
            return SensitiveScreen(
                true,
                SensitiveKind.PASSWORD_KEYBOARD,
                if (screen.keyboardIsPassword) "password_keyboard" else "password_field",
            )
        }
        return SensitiveScreen(false)
    }

    /** 生成可安全交给模型的屏幕快照 + 截图涂黑计划。 */
    fun sanitizeScreen(screen: UiScreenSnapshot): MaskPlan {
        val sensitive = detectSensitiveScreen(screen)
        // P0-4：系统权限弹窗在树层同样置 requiresHumanTakeover=true（0 文本外发，0 图像外发，双零外发）。
        val isSystemPermissionDialog = CuaVisionFallbackPolicy.isSystemPermissionPackage(screen.normalizedPackage)
        val marked = LinkedHashSet<Int>()
        screen.nodes.forEachIndexed { index, node ->
            if (isSensitiveNode(node)) marked.add(index)
        }
        markAdjacentOtpNodes(screen.nodes, marked)
        markAdjacentPasswordInputNodes(screen.nodes, marked)

        val maskedNodes = ArrayList<UiNodeItem>(screen.nodes.size)
        val maskedIds = LinkedHashSet<Int>()
        val sensitiveBounds = ArrayList<IntBounds>()
        screen.nodes.forEachIndexed { index, node ->
            if (index in marked) {
                maskedIds.add(node.id)
                maskedNodes.add(
                    node.copy(
                        text = if (node.text.isNotEmpty()) MASKED_SECRET else "",
                        contentDescription = if (node.contentDescription.isNotEmpty()) MASKED_SECRET else "",
                    ),
                )
                if (!node.bounds.isEmpty) {
                    sensitiveBounds.add(node.bounds)
                }
            } else {
                maskedNodes.add(node)
            }
        }
        val titleSensitive = screen.windowTitle.isNotBlank() && isSensitiveText(screen.windowTitle)
        val maskedTitle = if (titleSensitive) MASKED_SECRET else screen.windowTitle
        val maskedScreen = screen.copy(windowTitle = maskedTitle, nodes = maskedNodes)
        if (isSystemPermissionDialog) {
            return MaskPlan(
                maskedScreen = maskedScreen,
                maskedNodeIds = maskedIds,
                maskBounds = emptyList(),
                maskedNodeCount = maskedIds.size,
                requiresHumanTakeover = true,
                captureAllowed = false,
                blackoutRequired = true,
                sensitiveKind = sensitive.kind,
                sensitiveReason = "system_permission_dialog",
            )
        }
        if (sensitive.sensitive || titleSensitive) {
            return MaskPlan(
                maskedScreen = maskedScreen,
                maskedNodeIds = maskedIds,
                maskBounds = emptyList(),
                maskedNodeCount = maskedIds.size,
                requiresHumanTakeover = sensitive.sensitive,
                captureAllowed = false,
                blackoutRequired = true,
                sensitiveKind = sensitive.kind,
                sensitiveReason = if (sensitive.sensitive) sensitive.reason else "sensitive_window_title",
            )
        }
        // P0-2：任一被标记的敏感节点（如验证码）因 bounds 为空未能进入遮罩矩形集合时，整张图 fail-closed 禁截屏。
        val hasUncoveredSensitiveBounds = marked.isNotEmpty() && sensitiveBounds.size != marked.size
        return MaskPlan(
            maskedScreen = maskedScreen,
            maskedNodeIds = maskedIds,
            maskBounds = sensitiveBounds,
            maskedNodeCount = maskedIds.size,
            requiresHumanTakeover = false,
            captureAllowed = !hasUncoveredSensitiveBounds,
            blackoutRequired = hasUncoveredSensitiveBounds,
            sensitiveKind = null,
            sensitiveReason = "",
        )
    }

    /** 相邻 2~3 个节点里出现「验证码」标签 + 4~8 位短数字时，一并标记为敏感。 */
    private fun markAdjacentOtpNodes(nodes: List<UiNodeItem>, marked: MutableSet<Int>) {
        val normalizedTexts = nodes.map { normalizeForMatch(it.text).trim() }
        val normalizedDescs = nodes.map { normalizeForMatch(it.contentDescription).trim() }
        nodes.indices.forEach { index ->
            val isLabel = OTP_LABEL.containsMatchIn(normalizedTexts[index]) ||
                OTP_LABEL.containsMatchIn(normalizedDescs[index])
            if (!isLabel) return@forEach
            val isValue = SHORT_OTP_VALUE.matches(normalizedTexts[index].replace(" ", "")) ||
                SHORT_OTP_VALUE.matches(normalizedDescs[index].replace(" ", ""))
            if (isValue) {
                marked.add(index)
                return@forEach
            }
            var matchedNeighbor = false
            for (delta in listOf(-2, -1, 1, 2)) {
                val neighbor = index + delta
                if (neighbor !in nodes.indices) continue
                val candidateText = normalizedTexts[neighbor].replace(" ", "")
                val candidateDesc = normalizedDescs[neighbor].replace(" ", "")
                if (SHORT_OTP_VALUE.matches(candidateText) || SHORT_OTP_VALUE.matches(candidateDesc)) {
                    marked.add(neighbor)
                    matchedNeighbor = true
                }
            }
            if (matchedNeighbor) marked.add(index)
        }
    }

    /**
     * 纵深兜底：若前一个标签节点含密码提示（如「登录密码」「支付密码」），紧邻的可编辑输入框
     * 即使被自定义 Flutter/WebView 漏标 `isPassword=true` 与 `viewId`，也一并纳入脱敏。
     *
     * P2-B：按几何/结构判断邻接（同一行右侧或正下方相邻行），在后续 8 个节点内找首个满足几何条件的
     * editable 即停——既不会跨卡片误遮下一卡片的金额输入框，也不会被中间夹着的装饰/图标节点挡住漏遮。
     */
    private fun markAdjacentPasswordInputNodes(nodes: List<UiNodeItem>, marked: MutableSet<Int>) {
        nodes.indices.forEach { index ->
            val current = nodes[index]
            val text = normalizeForMatch(current.text)
            val desc = normalizeForMatch(current.contentDescription)
            val isPasswordLabel = PASSWORD_HINT.containsMatchIn(text) || PASSWORD_HINT.containsMatchIn(desc)
            if (!isPasswordLabel) return@forEach
            val searchEnd = (index + ADJACENT_PASSWORD_SEARCH_WINDOW).coerceAtMost(nodes.lastIndex)
            for (neighbor in (index + 1)..searchEnd) {
                val candidate = nodes[neighbor]
                if (!candidate.editable) continue
                if (isAdjacentPasswordInput(current.bounds, candidate.bounds)) {
                    marked.add(neighbor)
                    break
                }
            }
        }
    }

    private const val ADJACENT_PASSWORD_SEARCH_WINDOW = 8
    private const val ADJACENT_SAME_ROW_MAX_GAP_PX = 80
    private const val ADJACENT_BELOW_MAX_GAP_PX = 120

    /**
     * 密码标签与候选输入框的几何邻接判定：同行右侧（垂直重叠 ≥ 50% 且右缘间距 0~80px）
     * 或正下方相邻行（水平重叠 ≥ 50% 且上下间距 0~120px）；bounds 缺失时保守按结构相邻处理。
     */
    private fun isAdjacentPasswordInput(label: IntBounds, candidate: IntBounds): Boolean {
        if (label.isEmpty || candidate.isEmpty) return true
        val verticalOverlap = (minOf(label.bottom, candidate.bottom) - maxOf(label.top, candidate.top)).coerceAtLeast(0)
        val minHeight = minOf(label.height, candidate.height)
        val sameRowRight = minHeight > 0 &&
            verticalOverlap * 2 >= minHeight &&
            candidate.left >= label.right &&
            candidate.left - label.right <= ADJACENT_SAME_ROW_MAX_GAP_PX
        val horizontalOverlap = (minOf(label.right, candidate.right) - maxOf(label.left, candidate.left)).coerceAtLeast(0)
        val minWidth = minOf(label.width, candidate.width)
        val below = minWidth > 0 &&
            horizontalOverlap * 2 >= minWidth &&
            candidate.top >= label.bottom &&
            candidate.top - label.bottom <= ADJACENT_BELOW_MAX_GAP_PX
        return sameRowRight || below
    }

    /**
     * 把屏幕像素 bounds 换算为 Bitmap 像素 bounds（外扩取整，保证敏感区完全被覆盖）。
     * 变换参数非法或矩形完全落在截图区域外时返回 null。
     */
    fun mapScreenBoundsToBitmap(bounds: IntBounds, transform: ScreenToBitmapTransform): IntBounds? {
        if (!transform.valid || bounds.isEmpty) return null
        val scaleX = transform.bitmapWidth.toDouble() / transform.captureWidth.toDouble()
        val scaleY = transform.bitmapHeight.toDouble() / transform.captureHeight.toDouble()
        val left = floor((bounds.left - transform.captureLeft) * scaleX).toInt()
        val top = floor((bounds.top - transform.captureTop) * scaleY).toInt()
        val right = ceil((bounds.right - transform.captureLeft) * scaleX).toInt()
        val bottom = ceil((bounds.bottom - transform.captureTop) * scaleY).toInt()
        val clampedLeft = left.coerceIn(0, transform.bitmapWidth)
        val clampedTop = top.coerceIn(0, transform.bitmapHeight)
        val clampedRight = right.coerceIn(0, transform.bitmapWidth)
        val clampedBottom = bottom.coerceIn(0, transform.bitmapHeight)
        if (clampedRight <= clampedLeft || clampedBottom <= clampedTop) return null
        return IntBounds(clampedLeft, clampedTop, clampedRight, clampedBottom)
    }

    /**
     * P0-2 黑块覆盖完备性核验（纯函数）：返回 null 表示所有敏感节点都能被有效黑块完整覆盖，非 null 为拒发原因码。
     * - 任一敏感标记节点在 `maskedScreen.nodes` 中找不到、bounds 为空、映射到位图后为空或不可映射 → 拒发；
     * - 位图级映射后，`plan.maskBounds` 中至少一个非空遮罩矩形必须完整包含该敏感节点的映射矩形；
     * - `maskBounds` 自身若有无法映射成有效矩形的项也一并拒发（不静默跳过空矩形假装修好）。
     */
    fun uncoveredMaskCoverageReason(plan: MaskPlan, transform: ScreenToBitmapTransform): String? {
        if (!transform.valid) return "transform_invalid"
        if (plan.maskedNodeIds.isEmpty()) {
            return if (plan.maskedNodeCount != 0) "masked_node_count_mismatch" else null
        }
        if (plan.maskedNodeCount != plan.maskedNodeIds.size) return "masked_node_count_mismatch"
        if (plan.maskBounds.isEmpty()) return "sensitive_mask_bounds_empty"
        val mappedMasks = ArrayList<IntBounds>(plan.maskBounds.size)
        for (mask in plan.maskBounds) {
            val mapped = mapScreenBoundsToBitmap(mask, transform) ?: return "mask_rect_unmappable"
            mappedMasks.add(mapped)
        }
        val nodesById = plan.maskedScreen.nodes.associateBy { it.id }
        for (maskedId in plan.maskedNodeIds) {
            val node = nodesById[maskedId] ?: return "masked_node_missing_from_screen"
            if (node.bounds.isEmpty) return "masked_node_empty_bounds"
            val mappedNode = mapScreenBoundsToBitmap(node.bounds, transform)
                ?: return "masked_node_outside_capture"
            val covered = mappedMasks.any { m ->
                m.left <= mappedNode.left && m.top <= mappedNode.top &&
                    m.right >= mappedNode.right && m.bottom >= mappedNode.bottom
            }
            if (!covered) return "masked_node_not_covered"
        }
        return null
    }

    /** 是否允许把本屏幕的遮罩结果外发给模型：敏感屏/敏感标题/非法变换一律禁止。 */
    fun canSendToModel(plan: MaskPlan, transform: ScreenToBitmapTransform): Boolean =
        plan.captureAllowed && !plan.blackoutRequired && transform.valid

    /**
     * 截图唯一出口：敏感屏/敏感标题/非法变换返回全黑副本，其余按屏幕像素 bounds 映射后涂黑；
     * 始终返回新副本，不修改原图。
     *
     * 返回全黑副本代表**禁止外发模型**；外发前必须先通过 [canSendToModel] 判断，不得把黑图当作正常截图发送。
     */
    fun renderForModel(plan: MaskPlan, bitmap: Bitmap, transform: ScreenToBitmapTransform): Bitmap {
        if (!plan.captureAllowed || plan.blackoutRequired || !transform.valid) {
            return blackoutBitmap(bitmap)
        }
        return maskBitmap(bitmap, plan.maskBounds, transform, blackoutRequired = false)
    }

    /**
     * 帧级涂黑：始终复制为可变 ARGB_8888 新位图后绘制并返回副本，不修改传入位图；
     * `blackoutRequired=true` 或变换非法时 fail-closed 返回全黑副本。
     * 注意：普通页无敏感节点时 `bounds` 为空是正常情况，应返回未遮副本（不是全黑）。
     */
    fun maskBitmap(
        bitmap: Bitmap,
        bounds: List<IntBounds>,
        transform: ScreenToBitmapTransform,
        blackoutRequired: Boolean = false,
    ): Bitmap {
        require(!bitmap.isRecycled) { "bitmap_recycled" }
        if (blackoutRequired) return blackoutBitmap(bitmap)
        if (!transform.valid) return blackoutBitmap(bitmap)
        val copy = bitmap.copy(Bitmap.Config.ARGB_8888, true)
            ?: throw IllegalStateException("bitmap_copy_failed")
        if (bounds.isEmpty()) return copy
        val canvas = Canvas(copy)
        val paint = Paint().apply {
            color = Color.BLACK
            style = Paint.Style.FILL
        }
        bounds.forEach { bound ->
            val mapped = mapScreenBoundsToBitmap(bound, transform) ?: return@forEach
            canvas.drawRect(
                mapped.left.toFloat(),
                mapped.top.toFloat(),
                mapped.right.toFloat(),
                mapped.bottom.toFloat(),
                paint,
            )
        }
        return copy
    }

    /** 敏感界面禁止截图的兜底：返回全像素不透明黑（#FF000000）的副本，不修改原图。 */
    fun blackoutBitmap(bitmap: Bitmap): Bitmap {
        require(!bitmap.isRecycled) { "bitmap_recycled" }
        val copy = bitmap.copy(Bitmap.Config.ARGB_8888, true)
            ?: throw IllegalStateException("bitmap_copy_failed")
        Canvas(copy).drawColor(Color.BLACK)
        return copy
    }
}
