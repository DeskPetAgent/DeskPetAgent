package com.xiaod.agent.core.cua

/**
 * 东方财富只读场景闭环（纯 Kotlin，可 100% JVM 单测）。
 *
 * 目标包名 [TARGET_PACKAGE]。流程严格为：
 * 1. 先经 [AndroidSecureMask.sanitizeScreen] 脱敏，**只读脱敏后的 `plan.maskedScreen`**；
 * 2. `plan.requiresHumanTakeover == true`（登录密码 / 资金密码 / 安全键盘 / 生物识别 / isSecureWindow）
 *    立即停循环交还真人；
 * 3. 在脱敏后的树里识别持仓/资产页的当日盈亏口径与**原样**数值文本
 *    （严禁自行换算、猜测或补全）；
 * 4. D3 四类停机交还条件任一命中即停，零编造、零绕过脱敏。
 */
object EastmoneyReadOnlyAdvisor {
    const val TARGET_PACKAGE = "com.eastmoney.android.berlin"

    /** 当日盈亏口径名（原样匹配，不做同义归并）。 */
    val PROFIT_METRICS: List<String> = listOf(
        "当日参考盈亏",
        "今日盈亏",
        "持仓盈亏",
        "当日盈亏",
    )

    private val LOGIN_KEYWORDS = listOf("立即登录", "账号登录", "请先登录", "登录后查看", "资金密码", "交易密码")
    private val PASSWORD_KEYWORDS = listOf("密码", "安全键盘", "生物识别", "指纹", "面容")

    /**
     * 盈亏金额原样数值（P2-9 单位分离）：可选正负号 + 数字（可含千分位与小数）+ 可选货币单位（元/万元/亿元/万/亿），
     * **明确排除 `%` 百分比**——`PROFIT_METRICS` 全部是金额口径，涨幅/比例类 `%` 数值绝不进盈亏金额槽；不做任何换算。
     */
    private val RAW_VALUE_REGEX = Regex("""^[+\-−]?\s*\d[\d,]*(?:\.\d+)?\s*(?:万元|亿元|元|万|亿)?$""")

    /** 数值搜索窗口：口径标签之后最多向后看多少个节点。 */
    const val VALUE_LOOKAHEAD = 6

    enum class HandBackReason(val label: String) {
        NOT_LOGGED_IN_OR_PASSWORD("未登录 / 登录弹窗 / 密码或资金密码页"),
        PAGE_JUMPED("中途切走页面或 App 退后台跳变"),
        VALUE_UNREADABLE("节点树缺少明确数值、被截断或目标位于不可读图表 Canvas"),
        MASKED_PRIVACY("目标数值或其容器命中隐私脱敏区"),
    }

    data class ProfitEntry(
        val metric: String,
        /** 原样数值文本，含正负号与单位；未做任何换算。 */
        val rawValue: String,
        val valueNodeId: Int,
    )

    sealed interface Advice {
        data class Readout(val entries: List<ProfitEntry>) : Advice
        data class HandBack(val reason: HandBackReason, val message: String) : Advice
    }

    /**
     * @param expectedRevision 调用方观察时的屏幕版本；不一致即视为页面跳变。
     * @param truncated 树压缩器是否报告截断（截断即视为数值不可信）。
     */
    fun advise(
        snapshot: UiScreenSnapshot,
        expectedRevision: ScreenRevision,
        truncated: Boolean,
    ): Advice {
        if (snapshot.normalizedPackage != TARGET_PACKAGE) {
            return Advice.HandBack(HandBackReason.PAGE_JUMPED, "当前前台不是东方财富，已停止自动读取。")
        }
        if (snapshot.screenRevision != expectedRevision) {
            return Advice.HandBack(HandBackReason.PAGE_JUMPED, "页面已发生跳变，已停止自动读取。")
        }

        val plan = AndroidSecureMask.sanitizeScreen(snapshot)
        if (plan.requiresHumanTakeover) {
            return Advice.HandBack(
                HandBackReason.NOT_LOGGED_IN_OR_PASSWORD,
                "命中敏感界面（${plan.sensitiveKind?.label ?: "受保护界面"}），已交还你自行查看。",
            )
        }

        val masked = plan.maskedScreen
        val allLabels = masked.nodes.joinToString(" ") { it.text + " " + it.contentDescription }
        if (LOGIN_KEYWORDS.any { allLabels.contains(it) }) {
            return Advice.HandBack(HandBackReason.NOT_LOGGED_IN_OR_PASSWORD, "检测到登录弹窗或未登录状态，已交还你自行查看。")
        }
        if (PASSWORD_KEYWORDS.any { allLabels.contains(it) } &&
            masked.nodes.none { node -> PROFIT_METRICS.any { node.text.contains(it) } }
        ) {
            return Advice.HandBack(HandBackReason.NOT_LOGGED_IN_OR_PASSWORD, "检测到密码或安全键盘页面，已交还你自行查看。")
        }

        val entries = ArrayList<ProfitEntry>()
        val usedValueNodeIds = LinkedHashSet<Int>()
        for (metric in PROFIT_METRICS) {
            val labelIndex = masked.nodes.indexOfFirst { it.text.contains(metric) || it.contentDescription.contains(metric) }
            if (labelIndex < 0) continue
            val labelNode = masked.nodes[labelIndex]

            if (labelNode.id in plan.maskedNodeIds) {
                return Advice.HandBack(HandBackReason.MASKED_PRIVACY, "口径「$metric」命中隐私脱敏区，已交还你自行查看。")
            }

            val windowEnd = (labelIndex + VALUE_LOOKAHEAD).coerceAtMost(masked.nodes.lastIndex)
            var found: UiNodeItem? = null
            for (index in labelIndex..windowEnd) {
                val candidate = masked.nodes[index]
                // P1-3：同行展开列表里右侧列的标签常排在左侧列数值之前（row-major 顺序），
                // 只有「同列正下方出现的下一个口径标签」才终止本组搜索；侧邻列标签跳过继续找本列数值。
                if (index > labelIndex && isMetricLabelNode(candidate)) {
                    if (isSameVerticalColumn(labelNode, candidate)) break else continue
                }
                if (candidate.id in plan.maskedNodeIds) {
                    return Advice.HandBack(
                        HandBackReason.MASKED_PRIVACY,
                        "口径「$metric」附近的数值命中隐私脱敏区，已交还你自行查看。",
                    )
                }
                val raw = candidate.text.trim()
                if (raw.isEmpty()) continue
                if (raw == AndroidSecureMask.MASKED_SECRET) {
                    return Advice.HandBack(
                        HandBackReason.MASKED_PRIVACY,
                        "口径「$metric」的数值已被脱敏，已交还你自行查看。",
                    )
                }
                if (RAW_VALUE_REGEX.matches(raw) && isInSameRowGroup(labelNode, candidate)) {
                    found = candidate
                    break
                }
            }

            if (found == null) {
                val hasChart = masked.nodes.any { it.className.contains("Canvas", ignoreCase = true) }
                val detail = if (hasChart) {
                    "口径「$metric」的数值位于不可读图表 Canvas。"
                } else {
                    "口径「$metric」缺少同行/同组明确数值。"
                }
                return Advice.HandBack(HandBackReason.VALUE_UNREADABLE, "$detail 已交还你自行查看。")
            }
            // P1-3：一对一匹配铁律——同一数值节点一旦被其它口径使用，拒绝串读复用并交还人工核对。
            if (!usedValueNodeIds.add(found.id)) {
                return Advice.HandBack(
                    HandBackReason.VALUE_UNREADABLE,
                    "口径「$metric」的数值与前一指标指向同一节点（疑似串读），已拒绝输出并交还你自行查看。",
                )
            }
            entries.add(ProfitEntry(metric = metric, rawValue = found.text, valueNodeId = found.id))
        }

        if (entries.isEmpty()) {
            return Advice.HandBack(HandBackReason.VALUE_UNREADABLE, "当前页面未找到盈亏口径，已交还你自行查看。")
        }
        if (truncated) {
            return Advice.HandBack(HandBackReason.VALUE_UNREADABLE, "节点树被截断，数值不可信，已交还你自行查看。")
        }
        return Advice.Readout(entries)
    }

    private fun isMetricLabelNode(node: UiNodeItem): Boolean =
        PROFIT_METRICS.any { node.text.contains(it) || node.contentDescription.contains(it) }

    private fun isSameVerticalColumn(label: UiNodeItem, otherLabel: UiNodeItem): Boolean {
        if (label.bounds.isEmpty || otherLabel.bounds.isEmpty) return true
        if (otherLabel.bounds.top < label.bounds.top) return false
        return kotlin.math.abs(otherLabel.bounds.centerX - label.bounds.centerX) <=
            maxOf(label.bounds.width, 200)
    }

    /**
     * 同行/同父组几何归属判定（纯函数，P2-9 收紧防跨卡/邻列认领）：
     * - 同行：纵向重叠比例 ≥ 较小框高度 50%（或值中线落在标签行高带内，拒绝仅 1~2px 边缘相触的邻卡），且横向间距在合理列宽内；
     * - 正下方同列：值紧贴标签正下方（纵向间距 ≤ max(36, min(120, 2×行高))）且横向中心严格对齐（偏差 ≤ max(140, 标签宽/2)），
     *   避免宽标签凭宽大容差把右邻列的值认作「正下方同列」；
     * - bounds 退化时保守回退按阅读顺序已筛出的同组候选。
     */
    private fun isInSameRowGroup(label: UiNodeItem, value: UiNodeItem): Boolean {
        if (label.bounds.isEmpty || value.bounds.isEmpty) return true
        val yOverlap = minOf(label.bounds.bottom, value.bounds.bottom) - maxOf(label.bounds.top, value.bounds.top)
        val minHeight = minOf(label.bounds.height, value.bounds.height).coerceAtLeast(1)
        val centerXDiff = kotlin.math.abs(value.bounds.centerX - label.bounds.centerX)
        val verticalRowMatch = (yOverlap > 0 && yOverlap.toLong() * 2L >= minHeight.toLong()) ||
            value.bounds.centerY in label.bounds.top..label.bounds.bottom
        val gapX = maxOf(0, value.bounds.left - label.bounds.right, label.bounds.left - value.bounds.right)
        val sameRow = verticalRowMatch &&
            centerXDiff <= maxOf(320, label.bounds.width) &&
            gapX <= maxOf(160, label.bounds.width)

        val gapBelow = value.bounds.top - label.bounds.bottom
        val maxGapBelow = maxOf(36, minOf(120, label.bounds.height * 2))
        val belowSameColumn = gapBelow in 0..maxGapBelow &&
            centerXDiff <= maxOf(140, label.bounds.width / 2)
        return sameRow || belowSameColumn
    }
}
