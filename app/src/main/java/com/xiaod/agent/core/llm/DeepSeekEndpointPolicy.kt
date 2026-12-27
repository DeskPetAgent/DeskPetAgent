package com.xiaod.agent.core.llm

import java.net.URI

/**
 * DeepSeek Base URL 校验、规范化与保存策略（纯 Kotlin，零 Android 依赖，可 JVM 直接单测）。
 *
 * 规则：
 * - 空串回退默认 [DEFAULT_DEEPSEEK_BASE_URL]；`trim().trimEnd('/')` 规范化；
 * - 强制 `https`（拒绝 `http://` 明文端点）、拒绝 userinfo/query/fragment；
 * - scheme/host 统一小写并去掉默认端口 443；
 * - 已保存 Key 时，更换 Base URL 且未填写新 Key 则拒绝保存，避免把旧 Key 发给新服务；
 *   根本没有已保存 Key 时不阻止改地址（不存在可泄露的旧 Key）。
 */
object DeepSeekEndpointPolicy {
    data class Validation(
        val valid: Boolean,
        val normalized: String,
        val error: String? = null,
    )

    data class SaveDecision(
        val allowed: Boolean,
        val error: String? = null,
        val normalizedBaseUrl: String = "",
        val normalizedModel: String = "",
        val effectiveKey: String? = null,
        val keyMustBeSaved: Boolean = false,
    )

    fun normalize(raw: String): String {
        val text = raw.trim().trimEnd('/')
        return text.ifBlank { DEFAULT_DEEPSEEK_BASE_URL }
    }

    fun validate(raw: String): Validation {
        val text = raw.trim()
        if (text.isEmpty()) return Validation(true, DEFAULT_DEEPSEEK_BASE_URL, null)
        if (text.length > 512) return Validation(false, "", "Base URL 过长")
        if (text.any { it.code < 0x20 || it.code == 0x7f || it.isWhitespace() }) {
            return Validation(false, "", "Base URL 不能包含空白或控制字符")
        }
        if (text.contains('?')) return Validation(false, "", "Base URL 不能包含查询参数")
        if (text.contains('#')) return Validation(false, "", "Base URL 不能包含 # 片段")
        val uri = runCatching { URI(text) }.getOrNull()
            ?: return Validation(false, "", "Base URL 格式不正确")
        val scheme = uri.scheme?.lowercase()
            ?: return Validation(false, "", "Base URL 必须使用 https 地址")
        if (scheme == "http") return Validation(false, "", "出于安全不支持明文 HTTP 端点")
        if (scheme != "https") return Validation(false, "", "Base URL 必须使用 https 地址")
        if (uri.rawUserInfo != null || uri.rawAuthority?.contains('@') == true) {
            return Validation(false, "", "Base URL 不能包含账号或密码信息")
        }
        val host = uri.host?.trim()?.lowercase()
        if (host.isNullOrEmpty()) return Validation(false, "", "Base URL 缺少合法主机名")
        val port = uri.port
        if (port != -1 && port !in 1..65535) {
            return Validation(false, "", "Base URL 端口不合法")
        }
        val path = (uri.rawPath ?: "").trimEnd('/')
        val portPart = if (port == -1 || port == 443) "" else ":$port"
        return Validation(true, "https://$host$portPart$path", null)
    }

    /**
     * 已保存 Key 且新规范化 URL 与当前 URL 不同、又未填新 Key 时必须拒绝保存。
     * 当前根本没有已保存 Key（hasKey=false）时不存在可被带到新地址的旧凭据，应允许改地址。
     */
    fun shouldRejectSave(
        currentBaseUrl: String,
        newBaseUrl: String,
        newKeyInput: String?,
        hasKey: Boolean,
    ): Boolean {
        val next = validate(newBaseUrl)
        if (!next.valid) return false
        val current = validate(currentBaseUrl).let { if (it.valid) it.normalized else normalize(currentBaseUrl) }
        return hasKey && next.normalized != current && newKeyInput.isNullOrBlank()
    }

    fun evaluateSave(
        currentBaseUrl: String,
        newBaseUrl: String,
        newModel: String,
        newKeyInput: String?,
        hasKey: Boolean,
    ): SaveDecision {
        val validation = validate(newBaseUrl)
        if (!validation.valid) {
            return SaveDecision(allowed = false, error = validation.error ?: "Base URL 不合法")
        }
        val model = newModel.trim().ifBlank { DEFAULT_DEEPSEEK_MODEL }
        val key = newKeyInput?.trim().orEmpty()
        if (key.isEmpty() && shouldRejectSave(currentBaseUrl, newBaseUrl, newKeyInput, hasKey)) {
            return SaveDecision(
                allowed = false,
                error = "为避免旧 Key 泄露到新服务，请重新填写 API Key 后再保存；或先点「清空 Key」",
            )
        }
        return SaveDecision(
            allowed = true,
            normalizedBaseUrl = validation.normalized,
            normalizedModel = model,
            effectiveKey = key.takeIf { it.isNotEmpty() },
            keyMustBeSaved = key.isNotEmpty(),
        )
    }
}
