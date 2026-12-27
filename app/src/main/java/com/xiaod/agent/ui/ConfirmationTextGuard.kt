package com.xiaod.agent.ui

/**
 * 高风险确认卡隐藏字符防视觉欺骗检测（纯 Kotlin）。
 *
 * 借鉴钱包/敏感动作审批安全实践：
 * 1. 检测 ASCII 控制字符（< 0x20 且非 \t/\n/\r，及 0x7F）、C1 控制符（U+0080~U+009F）、
 *    Unicode 行/段分隔符（U+2028~U+2029），以及肉眼不可见的零宽欺骗字符：
 *    零宽空格 U+200B、词连接符 U+2060、零宽不换行空格/BOM U+FEFF、软连字符 U+00AD；
 * 2. 检测 Unicode 双向控制/隔离字符（Bidi Override / Isolate / Mark，如 U+202E RLO），
 *    防止攻击者用不可见字符反转目标联系人、金额或链接展示顺序。
 * 3. 只告警与高亮码点，绝不删改、折叠或替换原始确认目标与正文。
 *
 * 明确不检测 U+200D（emoji ZWJ 组合序列）与 U+200C（阿拉伯/波斯文 ZWNJ），避免误伤正常内容。
 */
data class SuspiciousTextInspection(
    val suspiciousCount: Int = 0,
    val hasBidi: Boolean = false,
    val hasControl: Boolean = false,
    val codepoints: List<String> = emptyList(),
    val hasZeroWidth: Boolean = false,
) {
    val isSuspicious: Boolean get() = suspiciousCount > 0
}

object ConfirmationTextGuard {
    fun inspect(vararg texts: String): SuspiciousTextInspection {
        var count = 0
        var hasBidi = false
        var hasControl = false
        var hasZeroWidth = false
        val distinctCodes = LinkedHashSet<String>()

        for (text in texts) {
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                val charCount = Character.charCount(cp)
                when {
                    isBidiControl(cp) -> {
                        count++
                        hasBidi = true
                        distinctCodes.add(formatCodepoint(cp))
                    }

                    isZeroWidth(cp) -> {
                        count++
                        hasZeroWidth = true
                        distinctCodes.add(formatCodepoint(cp))
                    }

                    isControlChar(cp) -> {
                        count++
                        hasControl = true
                        distinctCodes.add(formatCodepoint(cp))
                    }
                }
                i += charCount
            }
        }
        return SuspiciousTextInspection(
            suspiciousCount = count,
            hasBidi = hasBidi,
            hasControl = hasControl,
            codepoints = distinctCodes.take(6),
            hasZeroWidth = hasZeroWidth,
        )
    }

    /** 如实描述本次检测命中的隐藏字符类别组合，避免多类共存时漏报。 */
    fun warningTypeLabel(inspection: SuspiciousTextInspection): String = when {
        inspection.hasBidi && inspection.hasControl && inspection.hasZeroWidth -> "双向控制、不可见控制与隐藏零宽字符"
        inspection.hasBidi && inspection.hasControl -> "双向控制与不可见控制字符"
        inspection.hasBidi && inspection.hasZeroWidth -> "双向控制与隐藏零宽字符"
        inspection.hasControl && inspection.hasZeroWidth -> "不可见控制与隐藏零宽字符"
        inspection.hasBidi -> "双向控制字符"
        inspection.hasControl -> "不可见控制字符"
        inspection.hasZeroWidth -> "隐藏零宽字符"
        inspection.isSuspicious -> "隐藏控制字符"
        else -> ""
    }

    private fun isControlChar(cp: Int): Boolean =
        (cp < 0x20 && cp != 0x09 && cp != 0x0A && cp != 0x0D) ||
            cp == 0x7F ||
            cp in 0x80..0x9F || // C1 控制符（含 U+0085 NEL）
            cp in 0x2028..0x2029 // Unicode 行分隔符 / 段落分隔符

    private fun isZeroWidth(cp: Int): Boolean =
        cp == 0x00AD || // 软连字符（视觉上不可见，可拆分关键词）
            cp == 0x200B || // 零宽空格（paypa\u200Bl.com 肉眼难辨）
            cp == 0x2060 || // 词连接符 Word Joiner（不可见零宽字符）
            cp == 0xFEFF // 零宽不换行空格 / BOM

    private fun isBidiControl(cp: Int): Boolean =
        cp in 0x202A..0x202E ||
            cp in 0x2066..0x2069 ||
            cp == 0x200E ||
            cp == 0x200F ||
            cp == 0x061C

    private fun formatCodepoint(cp: Int): String =
        "U+" + cp.toString(16).uppercase().padStart(4, '0')
}
