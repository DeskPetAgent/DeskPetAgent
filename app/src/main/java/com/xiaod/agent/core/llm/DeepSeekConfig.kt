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

/** 错误信息、日志中再次兜底脱敏。全量预编译正则且严格 O(n)，杜绝 ReDoS。 */
fun redactSecrets(text: String): String {
    if (text.isEmpty()) return text
    return text
        .replace(SECRET_URL_TOKEN_REGEX) { redactUrlToken(it.value) }
        .replace(SECRET_SK_REGEX, "sk-****")
        .replace(SECRET_AUTH_BEARER_REGEX, "Authorization: Bearer ****")
        .replace(SECRET_BEARER_REGEX, "Bearer ****")
        // 兼容 JSON 带引号/转义引号/单引号键名：`"api_key": "..."` / `\"token\": \"...\"` / `'secret': '...'`。
        .replace(SECRET_KEY_VALUE_REGEX, "$1****")
        // query 裸 key 参数：`?key=...` / `&token=...` / `&amp;apikey=...`。
        .replace(SECRET_QUERY_REGEX, "$1=****")
}
