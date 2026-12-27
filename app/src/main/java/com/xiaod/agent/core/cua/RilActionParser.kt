package com.xiaod.agent.core.cua

import java.text.Normalizer

/** 单行解析结果。 */
sealed interface RilParseOutcome {
    data class Success(val action: RilAction) : RilParseOutcome
    data class Failure(val error: RilParseError) : RilParseOutcome
}

/** 解析错误只暴露稳定错误码与通用说明，不回显原始载荷，避免把正文/凭据带进日志。 */
data class RilParseError(
    val line: Int,
    val code: String,
    val message: String,
)

data class RilParseResult(
    val actions: List<RilAction>,
    val errors: List<RilParseError>,
) {
    val ok: Boolean get() = errors.isEmpty()
}

/**
 * FlashCUA 紧凑 RIL 动作流解析器。
 *
 * 协议为单行 `«verb!payload»`（见 PHASE3_HANDOFF_DSH.md §3.2）：
 * - `«tap#14»` / `«tap@511,413»` / `«tap_text!"搜索"»`
 * - `«scroll!down,0.6»` / `«back»` / `«nav!home»` / `«nav!back»` / `«nav!recents»`
 * - `«type#7!"吃过了"»` / `«read!"今日持仓盈亏 +1,284.50 元"»`
 * - `«confirm!send_message|妈妈|吃过了»`（R1，强制手动确认；严格三段，任何字段不得含 `|`）
 * - `«handoff!payment_page»`（R2，强制交还真人）
 * - `«open!com.sankuai.meituan»`（跨 App 切换，R1）
 *
 * 防注入与畸形兜底：
 * - 只接受完整的 `«...»` 包裹，且内部不得再出现 `«` / `»`；
 * - 文本必须双引号包裹，仅支持 `\"` 与 `\\` 转义；换行/制表等控制字符、bidi 覆盖、零宽字符、
 *   Unicode 行/段分隔符一律拒绝；所有文本做 NFC 规范化，保证「展示串 == 发送串」；
 * - 节点号、坐标、滚动量、长度全部有界；未知动词、缺参、多参一律失败；
 * - `parse()` 与流式 `feed()` 均为「全或无」：本批出现任何错误则 `actions` 为空，调用方
 *   不会在未检查 `ok` 时执行未预期指令；
 * - 错误数量与处理行数均有上限；流式解析器以「模型回合」为作用域，`finish()` 后自动重置；
 * - 失败信息不回显载荷内容。
 */
object RilActionParser {
    const val MAX_LINE_CHARS = 4096
    const val MAX_TEXT_CHARS = 2000
    const val MAX_ACTIONS = 32
    const val MAX_ERRORS = 16
    const val MAX_LINES = 64
    const val MAX_NODE_ID = 99_999
    const val MAX_TAP_COORD = 1000
    const val MAX_TAP_TEXT_CHARS = 200

    const val ERR_EMPTY = "empty_line"
    const val ERR_NOT_WRAPPED = "not_wrapped"
    const val ERR_UNTERMINATED = "unterminated"
    const val ERR_TRAILING_GARBAGE = "trailing_garbage"
    const val ERR_MARKER_INJECTION = "marker_injection"
    const val ERR_CONTROL_CHAR = "control_char"
    const val ERR_UNSAFE_UNICODE = "unsafe_unicode"
    const val ERR_TOO_LONG = "too_long"
    const val ERR_TOO_MANY_ACTIONS = "too_many_actions"
    const val ERR_TOO_MANY_LINES = "too_many_lines"
    const val ERR_TOO_MANY_ERRORS = "too_many_errors"
    const val ERR_UNKNOWN_ACTION = "unknown_action"
    const val ERR_BAD_ARGS = "bad_args"
    const val ERR_OUT_OF_RANGE = "out_of_range"
    const val ERR_BAD_QUOTED = "bad_quoted"
    const val ERR_INVALID_ESCAPE = "invalid_escape"
    const val ERR_UNSUPPORTED_CONFIRM = "unsupported_confirm"

    private const val OPEN = '«'
    private const val CLOSE = '»'
    private val NODE_ID_RE = Regex("""^\d{1,6}$""")
    private val INT_RE = Regex("""^\d{1,4}$""")
    private val SCROLL_RE = Regex("""^-?\d{1,2}(?:\.\d{1,4})?$""")
    private val HANDOFF_REASON_RE = Regex("""^[a-z][a-z0-9_]{0,31}$""")
    private val PACKAGE_RE = Regex("""^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$""")

    private class ParseFailure(val code: String, val detail: String) : Exception(detail)

    fun parseLine(rawLine: String, lineNumber: Int = 1): RilParseOutcome {
        val line = rawLine.trim()
        if (line.isEmpty()) {
            return RilParseOutcome.Failure(RilParseError(lineNumber, ERR_EMPTY, "空行不是有效指令"))
        }
        if (line.length > MAX_LINE_CHARS) {
            return RilParseOutcome.Failure(RilParseError(lineNumber, ERR_TOO_LONG, "指令超过最大长度"))
        }
        if (line.any { it.code < 0x20 || it.code == 0x7f }) {
            return RilParseOutcome.Failure(RilParseError(lineNumber, ERR_CONTROL_CHAR, "指令包含控制字符"))
        }
        if (containsUnsafeUnicode(line)) {
            return RilParseOutcome.Failure(RilParseError(lineNumber, ERR_UNSAFE_UNICODE, "指令包含不可见或双向控制字符"))
        }
        if (line.first() != OPEN) {
            return RilParseOutcome.Failure(RilParseError(lineNumber, ERR_NOT_WRAPPED, "指令必须由 « 包裹"))
        }
        if (line.last() != CLOSE) {
            return RilParseOutcome.Failure(RilParseError(lineNumber, ERR_UNTERMINATED, "指令缺少闭合 »"))
        }
        val inner = line.substring(1, line.length - 1)
        if (inner.indexOf(OPEN) >= 0 || inner.indexOf(CLOSE) >= 0) {
            return RilParseOutcome.Failure(
                RilParseError(lineNumber, ERR_MARKER_INJECTION, "指令内部不允许再出现动作边界符"),
            )
        }
        val payload = inner.trim()
        if (payload.isEmpty()) {
            return RilParseOutcome.Failure(RilParseError(lineNumber, ERR_BAD_ARGS, "指令缺少动作与参数"))
        }
        return try {
            RilParseOutcome.Success(parsePayload(payload))
        } catch (failure: ParseFailure) {
            RilParseOutcome.Failure(RilParseError(lineNumber, failure.code, failure.detail))
        }
    }

    /**
     * 解析多行文本（模型一次输出多条动作）。
     *
     * 全或无：只要任意一行出错，返回的 `actions` 为空、`errors` 非空；空白行忽略。
     * 错误按行号收集，最多 [MAX_ERRORS] 条 + 一条截断汇总；非空行最多处理 [MAX_LINES] 行。
     */
    fun parse(text: String, startLine: Int = 1): RilParseResult {
        val actions = ArrayList<RilAction>()
        val errors = ArrayList<RilParseError>()
        val lines = text.split('\n')
        var nonBlankLines = 0
        var truncatedErrors = false
        for ((index, raw) in lines.withIndex()) {
            val line = raw.trimEnd('\r')
            if (line.isBlank()) continue
            val lineNo = startLine + index
            if (nonBlankLines >= MAX_LINES) {
                appendCappedError(
                    errors,
                    RilParseError(lineNo, ERR_TOO_MANY_LINES, "单批非空行数超过上限 $MAX_LINES"),
                )
                break
            }
            nonBlankLines += 1
            if (errors.size >= MAX_ERRORS) {
                if (!truncatedErrors) {
                    truncatedErrors = true
                    errors.add(RilParseError(lineNo, ERR_TOO_MANY_ERRORS, "错误行过多，后续行已停止解析"))
                }
                break
            }
            when (val outcome = parseLine(line, lineNo)) {
                is RilParseOutcome.Success -> {
                    if (actions.size >= MAX_ACTIONS) {
                        appendCappedError(
                            errors,
                            RilParseError(lineNo, ERR_TOO_MANY_ACTIONS, "单批动作数超过上限 $MAX_ACTIONS"),
                        )
                        break
                    }
                    actions.add(outcome.action)
                }

                is RilParseOutcome.Failure -> appendCappedError(errors, outcome.error)
            }
        }
        return if (errors.isEmpty()) {
            RilParseResult(actions = actions, errors = errors)
        } else {
            RilParseResult(actions = emptyList(), errors = errors)
        }
    }

    private fun appendCappedError(errors: MutableList<RilParseError>, error: RilParseError) {
        if (errors.size < MAX_ERRORS) {
            errors.add(error)
        } else if (errors.none { it.code == ERR_TOO_MANY_ERRORS }) {
            errors.add(RilParseError(error.line, ERR_TOO_MANY_ERRORS, "错误行过多，已截断"))
        }
    }

    private fun parsePayload(payload: String): RilAction {
        if (payload == "back") return RilAction.Back
        if (payload.startsWith("back")) {
            throw ParseFailure(ERR_BAD_ARGS, "back 不接受额外参数")
        }
        if (payload.startsWith("tap#")) {
            return RilAction.TapNode(parseNodeId(payload.removePrefix("tap#")))
        }
        if (payload.startsWith("tap@")) {
            return parseTapPoint(payload.removePrefix("tap@"))
        }
        if (payload.startsWith("tap_text!")) {
            val text = parseQuoted(payload.removePrefix("tap_text!"))
            if (text.length > MAX_TAP_TEXT_CHARS) {
                throw ParseFailure(ERR_TOO_LONG, "tap_text 文本超过长度上限")
            }
            return RilAction.TapText(text)
        }
        if (payload.startsWith("tap_text")) {
            throw ParseFailure(ERR_BAD_ARGS, "tap_text 需要 !\"文本\"")
        }
        if (payload.startsWith("nav!")) {
            val target = NavTarget.fromWire(payload.removePrefix("nav!"))
                ?: throw ParseFailure(ERR_BAD_ARGS, "nav 目标只能是 home/back/recents")
            return RilAction.Nav(target)
        }
        if (payload.startsWith("nav")) {
            throw ParseFailure(ERR_BAD_ARGS, "nav 需要 !home / !back / !recents")
        }
        if (payload.startsWith("scroll!")) {
            return parseScroll(payload.removePrefix("scroll!"))
        }
        if (payload.startsWith("type#")) {
            return parseType(payload.removePrefix("type#"))
        }
        if (payload.startsWith("read!")) {
            return RilAction.Read(parseQuoted(payload.removePrefix("read!")))
        }
        if (payload.startsWith("confirm!")) {
            return parseConfirm(payload.removePrefix("confirm!"))
        }
        if (payload.startsWith("handoff!")) {
            val reason = payload.removePrefix("handoff!").trim()
            if (!HANDOFF_REASON_RE.matches(reason)) {
                throw ParseFailure(ERR_BAD_ARGS, "handoff 原因码格式不合法")
            }
            return RilAction.Handoff(reason)
        }
        if (payload.startsWith("open!")) {
            val pkg = payload.removePrefix("open!").trim()
            if (pkg.isEmpty() || pkg.length > 128 || !PACKAGE_RE.matches(pkg)) {
                throw ParseFailure(ERR_BAD_ARGS, "open 需要合法包名")
            }
            return RilAction.OpenApp(pkg)
        }
        throw ParseFailure(ERR_UNKNOWN_ACTION, "未知动作")
    }

    private fun parseNodeId(raw: String): Int {
        val text = raw.trim()
        if (!NODE_ID_RE.matches(text)) {
            throw ParseFailure(ERR_BAD_ARGS, "节点编号必须是正整数")
        }
        val id = text.toIntOrNull() ?: throw ParseFailure(ERR_BAD_ARGS, "节点编号非法")
        if (id !in 1..MAX_NODE_ID) {
            throw ParseFailure(ERR_OUT_OF_RANGE, "节点编号超出范围")
        }
        return id
    }

    private fun parseTapPoint(raw: String): RilAction.TapPoint {
        val parts = raw.split(',')
        if (parts.size != 2) {
            throw ParseFailure(ERR_BAD_ARGS, "tap@ 需要 x,y 两个坐标")
        }
        val x = parseCoord(parts[0])
        val y = parseCoord(parts[1])
        return RilAction.TapPoint(x, y)
    }

    private fun parseCoord(raw: String): Int {
        val text = raw.trim()
        if (!INT_RE.matches(text)) {
            throw ParseFailure(ERR_BAD_ARGS, "坐标必须是 0..$MAX_TAP_COORD 的整数")
        }
        val value = text.toIntOrNull() ?: throw ParseFailure(ERR_BAD_ARGS, "坐标非法")
        if (value !in 0..MAX_TAP_COORD) {
            throw ParseFailure(ERR_OUT_OF_RANGE, "坐标超出 0..$MAX_TAP_COORD")
        }
        return value
    }

    private fun parseScroll(raw: String): RilAction.Scroll {
        val parts = raw.split(',')
        if (parts.size != 2) {
            throw ParseFailure(ERR_BAD_ARGS, "scroll 需要 方向,比例 两个参数")
        }
        val direction = ScrollDirection.fromWire(parts[0])
            ?: throw ParseFailure(ERR_BAD_ARGS, "scroll 方向只能是 up/down/left/right")
        val amountText = parts[1].trim()
        if (!SCROLL_RE.matches(amountText)) {
            throw ParseFailure(ERR_BAD_ARGS, "scroll 比例格式非法")
        }
        val amount = amountText.toFloatOrNull() ?: throw ParseFailure(ERR_BAD_ARGS, "scroll 比例非法")
        if (!amount.isFinite() || amount <= 0f || amount > 1f) {
            throw ParseFailure(ERR_OUT_OF_RANGE, "scroll 比例必须位于 (0, 1]")
        }
        return RilAction.Scroll(direction, amount)
    }

    private fun parseType(raw: String): RilAction.TypeText {
        val bang = raw.indexOf('!')
        if (bang <= 0) {
            throw ParseFailure(ERR_BAD_ARGS, "type# 需要 !\"文本\"")
        }
        val nodeId = parseNodeId(raw.substring(0, bang))
        val text = parseQuoted(raw.substring(bang + 1))
        return RilAction.TypeText(nodeId, text)
    }

    private fun parseConfirm(raw: String): RilAction.ConfirmSend {
        // 严格三段：目标或正文中的 `|` 不能静默改写收件人/正文边界。
        val parts = raw.split('|')
        if (parts.size != 3) {
            throw ParseFailure(ERR_BAD_ARGS, "confirm 必须是 动作|目标|正文 三段且字段内不得含 |")
        }
        if (parts[0].trim() != "send_message") {
            throw ParseFailure(ERR_UNSUPPORTED_CONFIRM, "confirm 仅支持 send_message")
        }
        val target = normalizeConfirmField(parts[1].trim(), 200, "目标")
        val content = normalizeConfirmField(parts[2].trim(), MAX_TEXT_CHARS, "正文")
        return RilAction.ConfirmSend(target = target, content = content)
    }

    private fun normalizeConfirmField(raw: String, maxChars: Int, label: String): String {
        if (raw.isEmpty()) {
            throw ParseFailure(ERR_BAD_ARGS, "confirm ${label}不能为空")
        }
        if (raw.length > maxChars) {
            throw ParseFailure(ERR_TOO_LONG, "confirm ${label}超过长度上限")
        }
        if (raw.any { it.code < 0x20 || it.code == 0x7f }) {
            throw ParseFailure(ERR_CONTROL_CHAR, "confirm ${label}包含控制字符")
        }
        if (containsUnsafeUnicode(raw)) {
            throw ParseFailure(ERR_UNSAFE_UNICODE, "confirm ${label}包含不可见或双向控制字符")
        }
        val normalized = Normalizer.normalize(raw, Normalizer.Form.NFC)
        if (containsUnsafeUnicode(normalized)) {
            throw ParseFailure(ERR_UNSAFE_UNICODE, "confirm ${label}规范化后包含不安全字符")
        }
        if (normalized.isBlank()) {
            throw ParseFailure(ERR_BAD_ARGS, "confirm ${label}不能为空")
        }
        return normalized
    }

    private fun parseQuoted(raw: String): String {
        val text = raw.trim()
        if (text.length < 2 || !text.startsWith('"') || !text.endsWith('"')) {
            throw ParseFailure(ERR_BAD_QUOTED, "文本必须用双引号包裹")
        }
        val body = text.substring(1, text.length - 1)
        val out = StringBuilder(body.length)
        var index = 0
        while (index < body.length) {
            val ch = body[index]
            when {
                ch == '\\' -> {
                    if (index + 1 >= body.length) {
                        throw ParseFailure(ERR_INVALID_ESCAPE, "转义符不完整")
                    }
                    val escaped = body[index + 1]
                    when (escaped) {
                        '"' -> out.append('"')
                        '\\' -> out.append('\\')
                        'n', 'r', 't' -> throw ParseFailure(
                            ERR_CONTROL_CHAR,
                            "文本不允许换行或制表等控制字符",
                        )

                        else -> throw ParseFailure(ERR_INVALID_ESCAPE, "不支持的转义序列")
                    }
                    index += 2
                }

                ch == '"' -> throw ParseFailure(ERR_TRAILING_GARBAGE, "引号闭合后存在多余内容")
                ch == OPEN || ch == CLOSE -> throw ParseFailure(ERR_MARKER_INJECTION, "文本中不允许出现动作边界符")
                ch.code < 0x20 || ch.code == 0x7f -> throw ParseFailure(ERR_CONTROL_CHAR, "文本包含控制字符")
                else -> {
                    out.append(ch)
                    index += 1
                }
            }
            if (out.length > MAX_TEXT_CHARS) {
                throw ParseFailure(ERR_TOO_LONG, "文本超过最大长度")
            }
        }
        val decoded = out.toString()
        if (containsUnsafeUnicode(decoded)) {
            throw ParseFailure(ERR_UNSAFE_UNICODE, "文本包含不可见或双向控制字符")
        }
        val result = Normalizer.normalize(decoded, Normalizer.Form.NFC)
        if (containsUnsafeUnicode(result)) {
            throw ParseFailure(ERR_UNSAFE_UNICODE, "文本规范化后包含不安全字符")
        }
        if (result.isBlank()) {
            throw ParseFailure(ERR_BAD_ARGS, "文本不能为空")
        }
        return result
    }

    /** 拒绝 C0/C1 控制符、bidi 覆盖/隔离、零宽、行/段分隔符与未配对代理项。 */
    private fun containsUnsafeUnicode(text: String): Boolean {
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

    /**
     * 流式解析器：模型分块输出时按行缓冲，只在收到完整 `«...»` 后产出动作；
     * 未闭合的尾部留在缓冲区，`finish()` 时统一报错。
     *
     * 生命周期为「一个模型回合」：`finish()` 返回尾部结果后自动 [reset]，可继续下一回合；
     * 也可随时手动 [reset]。单回合内成功动作与错误数量共享上限，且全或无（本批有错误时
     * `actions` 为空）。
     */
    class StreamParser(private val maxBufferChars: Int = MAX_LINE_CHARS * 2) {
        private val buffer = StringBuilder()
        private var lineNo = 0
        private var emittedActions = 0
        private var processedLines = 0
        private var errorCount = 0
        private var summaryErrorAdded = false
        private var overflowed = false

        fun feed(chunk: String): RilParseResult {
            val actions = ArrayList<RilAction>()
            val errors = ArrayList<RilParseError>()
            if (chunk.isNotEmpty()) {
                val remaining = (maxBufferChars - buffer.length).coerceAtLeast(0)
                if (chunk.length > remaining) {
                    buffer.append(chunk, 0, remaining)
                    overflowed = true
                } else {
                    buffer.append(chunk)
                }
            }
            while (true) {
                val newline = buffer.indexOf("\n")
                if (newline < 0) break
                val rawLine = buffer.substring(0, newline).trimEnd('\r')
                buffer.delete(0, newline + 1)
                lineNo += 1
                if (rawLine.isBlank()) continue
                collect(rawLine, lineNo, actions, errors)
                if (errors.any { it.code == ERR_TOO_MANY_ERRORS || it.code == ERR_TOO_MANY_LINES || it.code == ERR_TOO_MANY_ACTIONS }) {
                    break
                }
            }
            if (overflowed || buffer.length >= maxBufferChars) {
                lineNo += 1
                addCapped(errors, RilParseError(lineNo, ERR_TOO_LONG, "单行缓冲超过上限"))
                buffer.setLength(0)
                overflowed = false
            }
            return finalizeResult(actions, errors)
        }

        fun finish(): RilParseResult {
            val actions = ArrayList<RilAction>()
            val errors = ArrayList<RilParseError>()
            val tail = buffer.toString().trim()
            if (tail.isNotEmpty()) {
                lineNo += 1
                collect(tail, lineNo, actions, errors)
            }
            val result = finalizeResult(actions, errors)
            reset()
            return result
        }

        fun reset() {
            buffer.setLength(0)
            lineNo = 0
            emittedActions = 0
            processedLines = 0
            errorCount = 0
            summaryErrorAdded = false
            overflowed = false
        }

        private fun finalizeResult(actions: List<RilAction>, errors: List<RilParseError>): RilParseResult =
            if (errors.isEmpty()) RilParseResult(actions = actions, errors = errors) else RilParseResult(emptyList(), errors)

        private fun collect(
            rawLine: String,
            line: Int,
            actions: MutableList<RilAction>,
            errors: MutableList<RilParseError>,
        ) {
            if (processedLines >= MAX_LINES) {
                addCapped(errors, RilParseError(line, ERR_TOO_MANY_LINES, "单回合非空行数超过上限 $MAX_LINES"))
                return
            }
            processedLines += 1
            if (emittedActions >= MAX_ACTIONS) {
                addCapped(errors, RilParseError(line, ERR_TOO_MANY_ACTIONS, "单回合动作数超过上限 $MAX_ACTIONS"))
                return
            }
            when (val outcome = parseLine(rawLine, line)) {
                is RilParseOutcome.Success -> {
                    emittedActions += 1
                    actions.add(outcome.action)
                }

                is RilParseOutcome.Failure -> addCapped(errors, outcome.error)
            }
        }

        private fun addCapped(errors: MutableList<RilParseError>, error: RilParseError) {
            if (errorCount < MAX_ERRORS) {
                errorCount += 1
                errors.add(error)
            } else if (!summaryErrorAdded) {
                summaryErrorAdded = true
                errors.add(RilParseError(error.line, ERR_TOO_MANY_ERRORS, "错误行过多，已截断"))
            }
        }
    }
}
