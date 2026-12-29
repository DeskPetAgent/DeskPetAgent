package com.xiaod.agent.core.llm

import com.xiaod.agent.core.model.ActionIdentity

const val DEFAULT_DEEPSEEK_BASE_URL = "https://api.deepseek.com"
const val DEFAULT_DEEPSEEK_MODEL = "deepseek-chat"

/**
 * DeepSeek 运行配置。`toString` 刻意脱敏，避免误入 Logcat / TaskEvent。
 */
data class DeepSeekConfig(
    val apiKey: String? = null,
    val baseUrl: String = DEFAULT_DEEPSEEK_BASE_URL,
    val model: String = DEFAULT_DEEPSEEK_MODEL,
    val offlineMode: Boolean = false,
    val boundCredentialFingerprint: String? = null,
) {
    val hasKey: Boolean get() = !apiKey.isNullOrBlank()

    /** Base URL 必须是合法 https 地址（不能带账号、查询参数或片段）。 */
    val urlValid: Boolean get() = DeepSeekEndpointPolicy.validate(baseUrl).valid

    /** 已保存的 Key 必须绑定到当前规范化 Base URL 的指纹，换地址即视为绑定失效。 */
    val bindingValid: Boolean
        get() = hasKey && boundCredentialFingerprint != null &&
            boundCredentialFingerprint == credentialFingerprint

    /** URL、Key 与绑定指纹三者同时有效才算配置完整。 */
    val configured: Boolean get() = urlValid && hasKey && bindingValid

    /** 只有用户未强制离线且 URL、Key、绑定指纹均有效时才走真实模型。 */
    val enabled: Boolean get() = configured && !offlineMode

    val normalizedBaseUrl: String
        get() = DeepSeekEndpointPolicy.validate(baseUrl).let { validation ->
            if (validation.valid) {
                validation.normalized
            } else {
                baseUrl.trim().trimEnd('/').ifBlank { DEFAULT_DEEPSEEK_BASE_URL }
            }
        }

    val normalizedModel: String
        get() = model.trim().ifBlank { DEFAULT_DEEPSEEK_MODEL }

    /** 会话绑定的服务地址与凭据指纹（不可逆摘要，绝不含明文 Key）。 */
    val credentialFingerprint: String
        get() = ActionIdentity.sha256Hex("${normalizedBaseUrl}|${apiKey?.trim().orEmpty()}").take(16)

    val maskedKey: String?
        get() = apiKey?.let(::maskApiKey)

    val redactedBaseUrl: String
        get() = redactUrl(normalizedBaseUrl)

    override fun toString(): String = "DeepSeekConfig(apiKey=${if (hasKey) "***" else "null"}, " +
        "baseUrl=$redactedBaseUrl, model=$normalizedModel, offlineMode=$offlineMode)"
}

/** 去掉 userinfo、query 与 fragment；userinfo 以最后一个 `@` 界定，兼容密码内含 `@` / `/`。 */
fun redactUrl(rawUrl: String): String {
    val noFragment = rawUrl.substringBefore('#')
    val noQuery = noFragment.substringBefore('?')
    val schemeEnd = noQuery.indexOf("://")
    if (schemeEnd < 0) return noQuery
    val scheme = noQuery.substring(0, schemeEnd + 3)
    val rest = noQuery.substring(schemeEnd + 3)
    val at = rest.lastIndexOf('@')
    if (at < 0) return noQuery
    return scheme + "***@" + rest.substring(at + 1)
}

fun maskApiKey(raw: String): String {
    val key = raw.trim()
    if (key.isEmpty()) return ""
    if (key.length <= 8) return "****"
    val tail = key.takeLast(4)
    return if (key.startsWith("sk-")) "sk-****$tail" else "****$tail"
}

private val SECRET_URL_TOKEN_REGEX = Regex("""(?i)https?://\S++""")
private val SECRET_SK_REGEX = Regex("""(?i)\bsk-[A-Za-z0-9._:/\-]{4,}""")
private val SECRET_AUTH_BEARER_REGEX = Regex("""(?i)\bauthorization\s*+:\s*+bearer\s++[^\s"',}\\]++""")
private val SECRET_BEARER_REGEX = Regex("""(?i)\bBearer\s++[^\s"',}\\]++""")
private val SECRET_KEY_VALUE_REGEX = Regex(
    """(?i)(\\?["']?(?:authorization|apikey|api[_-]?key|access[_-]?token|token|secret|password|passwd|pwd)\\?["']?\s*+[:=]\s*+\\?["']?(?:(?:Bearer|Token|Basic)\s++)?)[^\s&"',}\\;]++""",
)
private val SECRET_QUERY_REGEX = Regex(
    """(?i)((?:[?&]|&amp;)(?:key|apikey|api[_-]?key|token|secret|password|passwd|pwd))=[^&\s"'\\]++""",
)

private fun redactUrlToken(token: String): String {
    val noFragment = token.substringBefore('#')
    val schemeEnd = noFragment.indexOf("://")
    if (schemeEnd < 0) return noFragment
    val scheme = noFragment.substring(0, schemeEnd + 3)
    val afterScheme = noFragment.substring(schemeEnd + 3)
    val queryIndex = afterScheme.indexOf('?')
    val beforeQuery = if (queryIndex >= 0) afterScheme.substring(0, queryIndex) else afterScheme
    val querySuffix = if (queryIndex >= 0) afterScheme.substring(queryIndex) else ""
    val at = beforeQuery.lastIndexOf('@')
    if (at < 0) return noFragment
    return scheme + "***@" + beforeQuery.substring(at + 1) + querySuffix
}

private val SENSITIVE_FIELD_NAMES: Set<String> = setOf(
    "authorization",
    "apikey",
    "api_key",
    "api-key",
    "accesstoken",
    "access_token",
    "access-token",
    "token",
    "secret",
    "password",
    "passwd",
    "pwd",
)

private val AUTH_SCHEME_PREFIXES: List<String> = listOf("bearer", "token", "basic")

private fun isSensitiveKeyWordChar(ch: Char): Boolean =
    ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '_' || ch == '-'

private fun isWhitespaceChar(ch: Char): Boolean =
    ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n'

private fun matchAuthSchemePrefixLength(text: String, start: Int): Int {
    val n = text.length
    for (scheme in AUTH_SCHEME_PREFIXES) {
        val len = scheme.length
        if (start + len < n &&
            text.regionMatches(start, scheme, 0, len, ignoreCase = true) &&
            (text[start + len] == ' ' || text[start + len] == '\t')
        ) {
            var p = start + len
            while (p < n && (text[p] == ' ' || text[p] == '\t')) p += 1
            return p - start
        }
    }
    return 0
}

/**
 * R3-FINAL-P2-03：纯线性 O(n) 扫描器，完整替换 JSON/嵌套转义/单引号敏感字段的值（含空格、逗号、&、分号、转义引号等），
 * 杜绝正则在分隔符处早停漏出后缀；同时返回 `hadAmbiguousBoundary` 标识是否遇到未闭合引号等无法确认边界的敏感值。
 */
internal data class RedactionReport(
    val text: String,
    val hadAmbiguousBoundary: Boolean,
)

private fun redactQuotedSensitiveFieldValues(text: String): RedactionReport {
    val n = text.length
    if (n == 0) return RedactionReport(text, false)
    val out = StringBuilder(n)
    var i = 0
    var hadAmbiguous = false
    while (i < n) {
        val quoteStart = i
        var p = i
        var keyQuote = ""
        if (p + 1 < n && text[p] == '\\' && (text[p + 1] == '"' || text[p + 1] == '\'')) {
            keyQuote = text.substring(p, p + 2)
            p += 2
        } else if (text[p] == '"' || text[p] == '\'') {
            keyQuote = text[p].toString()
            p += 1
        } else if (p > 0 && isSensitiveKeyWordChar(text[p - 1])) {
            out.append(text[i])
            i += 1
            continue
        }

        val keyStart = p
        while (p < n && (text[p] in 'a'..'z' || text[p] in 'A'..'Z' || text[p] == '_' || text[p] == '-')) {
            p += 1
        }
        val keyLen = p - keyStart
        // 先行的完整 Key 脱敏可能已把同名字段（如 token）替换成掩码。
        val maskedField = keyLen == 0 && text.startsWith("****", p)
        if (maskedField) p += 4
        val matchedKey = maskedField ||
            (keyLen in 3..13 && text.substring(keyStart, p).lowercase() in SENSITIVE_FIELD_NAMES)
        if (!matchedKey) {
            out.append(text[i])
            i += 1
            continue
        }

        if (keyQuote.isNotEmpty()) {
            // 多层转义字段名（如 \\\"pwd\\\"）的右引号不再是单层 \"。
            // 无法确定值边界时舍弃剩余诊断，不能漏给只识别单词的正则。
            if (keyQuote.length == 2 && text.startsWith("\\\\", p)) {
                out.append("****")
                return RedactionReport(out.toString(), true)
            }
            if (!text.startsWith(keyQuote, p)) {
                out.append(text[i])
                i += 1
                continue
            }
            p += keyQuote.length
        } else if (p < n && isSensitiveKeyWordChar(text[p])) {
            out.append(text[i])
            i += 1
            continue
        }

        while (p < n && isWhitespaceChar(text[p])) p += 1
        if (p >= n || (text[p] != ':' && text[p] != '=')) {
            out.append(text[i])
            i += 1
            continue
        }
        p += 1
        while (p < n && isWhitespaceChar(text[p])) p += 1
        // 诊断头可采用 Authorization: Bearer "..."，方案名在引号或容器外。
        // 完整 Key 预先脱敏时方案名也可能已经变成 ****。
        if (text.startsWith("****", p) && p + 4 < n && isWhitespaceChar(text[p + 4])) {
            p += 4
            while (p < n && isWhitespaceChar(text[p])) p += 1
        } else {
            p += matchAuthSchemePrefixLength(text, p)
        }
        if (p >= n) {
            out.append(text, quoteStart, n)
            i = n
            break
        }

        if (text.startsWith("\\\\", p)) {
            out.append(text, quoteStart, p).append("****")
            return RedactionReport(out.toString(), true)
        }

        // Case 1: 嵌套转义引号 \"...\" 或 \'...\'
        if (p + 1 < n && text[p] == '\\' && (text[p + 1] == '"' || text[p + 1] == '\'')) {
            val q = text[p + 1]
            val valStart = p + 2
            val authPrefixLen = matchAuthSchemePrefixLength(text, valStart)
            out.append(text, quoteStart, valStart + authPrefixLen)
            var j = valStart + authPrefixLen
            var closed = false
            while (j < n) {
                val ch = text[j]
                if (ch == '\\') {
                    var k = j
                    while (k < n && text[k] == '\\') k += 1
                    val bsCount = k - j
                    if (k < n && text[k] == q) {
                        if (bsCount == 1) {
                            out.append("****\\").append(q)
                            i = k + 1
                            closed = true
                            break
                        } else if (bsCount % 2 == 1) {
                            // 嵌套字符串内部转义引号（例如 \\\"）：仍在值内部，继续扫描。
                            j = k + 1
                        } else {
                            // 偶数个反斜线后紧跟原始外层引号：内层值边界无法闭合，fail-closed 掩码至外层引号前并标歧义。
                            out.append("****")
                            hadAmbiguous = true
                            i = k
                            closed = true
                            break
                        }
                    } else {
                        j = k
                    }
                } else if (ch == q) {
                    // 未转义的外层原始引号：内层敏感值未闭合，fail-closed 掩码至外层引号前并标歧义。
                    out.append("****")
                    hadAmbiguous = true
                    i = j
                    closed = true
                    break
                } else {
                    j += 1
                }
            }
            if (!closed) {
                out.append("****")
                hadAmbiguous = true
                i = n
            }
            continue
        }

        // Case 2: 标准双引号 "..." 或单引号 '...'
        if (text[p] == '"' || text[p] == '\'') {
            val q = text[p]
            val valStart = p + 1
            val authPrefixLen = matchAuthSchemePrefixLength(text, valStart)
            out.append(text, quoteStart, valStart + authPrefixLen)
            var j = valStart + authPrefixLen
            var closed = false
            while (j < n) {
                val ch = text[j]
                if (ch == '\\') {
                    if (j + 1 >= n) {
                        break
                    }
                    j += 2
                } else if (ch == q) {
                    out.append("****").append(q)
                    i = j + 1
                    closed = true
                    break
                } else {
                    j += 1
                }
            }
            if (!closed) {
                out.append("****")
                hadAmbiguous = true
                i = n
            }
            continue
        }

        // Case 3: JSON 对象或数组值（例如 "password": ["part1", "part2"]）
        if (text[p] == '{' || text[p] == '[') {
            out.append(text, quoteStart, p)
            var j = p + 1
            // 同时核对括号类型与引号，避免将字符串内的 ] / } 当作容器结束。
            // 超过诊断允许的嵌套深度时保守退回固定文案，不递归也不按输入长度建栈。
            val expected = CharArray(64)
            expected[0] = if (text[p] == '[') ']' else '}'
            var depth = 1
            var quote: Char? = null
            while (j < n && depth > 0) {
                val ch = text[j++]
                if (quote != null) {
                    if (ch == '\\' && j < n) j++
                    else if (ch == quote) quote = null
                } else {
                    when (ch) {
                        '"', '\'' -> quote = ch
                        '{', '[' -> {
                            if (depth == expected.size) break
                            expected[depth++] = if (ch == '[') ']' else '}'
                        }
                        '}', ']' -> {
                            if (expected[depth - 1] != ch) break
                            depth--
                        }
                        '\\' -> break // 容器外层还有转义，无法按原始 JSON 确认边界
                    }
                }
            }
            out.append("\"****\"")
            if (depth != 0) return RedactionReport(out.toString(), true)
            i = j
            continue
        }

        // 未加引号的简单值留给后续正则处理
        out.append(text[i])
        i += 1
    }
    return RedactionReport(out.toString(), hadAmbiguous)
}

/** 内部带边界诊断的脱敏入口：供 [DeepSeekClient.httpError] 在敏感字段边界无法确认时退回纯固定状态文案。 */
internal fun redactSecretsWithReport(text: String): RedactionReport {
    if (text.isEmpty()) return RedactionReport(text, false)
    val quotedReport = redactQuotedSensitiveFieldValues(text)
    val cleaned = quotedReport.text
        .replace(SECRET_URL_TOKEN_REGEX) { redactUrlToken(it.value) }
        .replace(SECRET_SK_REGEX, "sk-****")
        .replace(SECRET_AUTH_BEARER_REGEX, "Authorization: Bearer ****")
        .replace(SECRET_BEARER_REGEX, "Bearer ****")
        // 兼容非引号形式与 query 参数：token=abc / api_key=xyz / ?password=...
        .replace(SECRET_KEY_VALUE_REGEX, "$1****")
        .replace(SECRET_QUERY_REGEX, "$1=****")
    return RedactionReport(cleaned, quotedReport.hadAmbiguousBoundary)
}

/** 错误信息、日志中再次兜底脱敏。全量线性扫描 + 预编译正则，严格 O(n) 杜绝 ReDoS 与后缀残留。 */
fun redactSecrets(text: String): String = redactSecretsWithReport(text).text
