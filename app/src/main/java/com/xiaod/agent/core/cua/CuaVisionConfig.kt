package com.xiaod.agent.core.cua

import com.xiaod.agent.core.llm.DeepSeekConfig
import com.xiaod.agent.core.llm.maskApiKey
import com.xiaod.agent.core.llm.redactUrl
import com.xiaod.agent.core.model.ActionIdentity
import java.net.URI

/**
 * 视觉 / 快脑模型的中性 OpenAI 兼容 Base URL 预设。
 *
 * 只提供服务商入口地址占位；不预置模型名，也不对计费或配额作任何承诺，
 * 实际模型名与 API Key 均由用户手动填写并测试连通性。
 */
enum class CuaVisionPreset(val label: String, val baseUrl: String) {
    ZHIPU("智谱", "https://open.bigmodel.cn/api/paas/v4"),
    DASHSCOPE("阿里云百炼", "https://dashscope.aliyuncs.com/compatible-mode/v1"),
    VOLCENGINE("火山方舟", "https://ark.cn-beijing.volces.com/api/v3"),
    CUSTOM("自定义（OpenAI 兼容）", ""),
}

/** Base URL 校验与规范化：强制 https、无 userinfo/query/fragment，scheme/host 小写并去默认端口 443。 */
object CuaVisionEndpoint {
    data class Validation(
        val valid: Boolean,
        val normalized: String,
        val error: String? = null,
    )

    fun validate(raw: String): Validation {
        val text = raw.trim()
        if (text.isEmpty()) return Validation(false, "", "empty")
        if (text.length > 512) return Validation(false, "", "too_long")
        if (text.any { it.code < 0x20 || it.code == 0x7f || it.isWhitespace() }) {
            return Validation(false, "", "whitespace_or_control")
        }
        if (text.contains('?') || text.contains('#')) {
            return Validation(false, "", "query_or_fragment_not_allowed")
        }
        val uri = runCatching { URI(text) }.getOrNull()
            ?: return Validation(false, "", "malformed")
        if (!uri.scheme.equals("https", ignoreCase = true)) {
            return Validation(false, "", "https_required")
        }
        if (uri.rawUserInfo != null || uri.rawAuthority?.contains('@') == true) {
            return Validation(false, "", "userinfo_not_allowed")
        }
        val host = uri.host?.trim()?.lowercase()
        if (host.isNullOrEmpty()) return Validation(false, "", "host_required")
        val port = uri.port
        if (port != -1 && port !in 1..65535) {
            return Validation(false, "", "port_invalid")
        }
        val path = (uri.rawPath ?: "").trimEnd('/')
        val portPart = if (port == -1 || port == 443) "" else ":$port"
        return Validation(true, "https://$host$portPart$path", null)
    }
}

/** 视觉采集通道：默认无障碍窗口截屏；高速画面流必须用户显式开启并完成系统录屏授权。 */
enum class CuaVisionCaptureChannel {
    ACCESSIBILITY_WINDOW,
    MEDIA_PROJECTION_STREAM,
}

/** 视觉触发策略：默认按需兜底；ALWAYS_VISION 每步直连仍须先过全部安全硬闸门。 */
enum class CuaVisionTriggerMode {
    ON_DEMAND,
    ALWAYS_VISION,
}

/** 高速视觉流纯常量节流与 TTL 参数（防恶意 SharedPreferences 值）。 */
object CuaVisionStreamTuning {
    const val DEFAULT_STREAM_INTERVAL_MS = 200L
    const val MIN_STREAM_INTERVAL_MS = 100L
    const val MAX_STREAM_INTERVAL_MS = 1_000L
    const val MAX_FRAME_TTL_MS = 600L

    fun clampIntervalMs(raw: Long): Long =
        raw.coerceIn(MIN_STREAM_INTERVAL_MS, MAX_STREAM_INTERVAL_MS)
}

/**
 * 视觉 / 快脑模型可选配置。
 *
 * 默认关闭：仅使用无障碍树 + 现有 DeepSeek 文本配置；只有显式开启、Base URL 合法、模型名与
 * API Key 齐全且 Key 绑定指纹与当前 Base URL 匹配时才可能被调用。
 * `boundCredentialFingerprint` 是保存 Key 时按规范化 Base URL + Key 计算的 16 位指纹，
 * 换 Base URL 后旧 Key 绑定失效，必须重新输入 Key；`toString` 刻意脱敏。
 */
data class CuaVisionConfig(
    val enabled: Boolean = false,
    val preset: CuaVisionPreset = CuaVisionPreset.ZHIPU,
    val apiKey: String? = null,
    val baseUrl: String = CuaVisionPreset.ZHIPU.baseUrl,
    val model: String = "",
    val boundCredentialFingerprint: String? = null,
    val captureChannel: CuaVisionCaptureChannel = CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW,
    val triggerMode: CuaVisionTriggerMode = CuaVisionTriggerMode.ON_DEMAND,
    val streamIntervalMs: Long = CuaVisionStreamTuning.DEFAULT_STREAM_INTERVAL_MS,
) {
    /** 钳制到 100..1000ms 的纯常量安全间隔，任何调用方都不直接使用未校验的 streamIntervalMs。 */
    val normalizedStreamIntervalMs: Long get() = CuaVisionStreamTuning.clampIntervalMs(streamIntervalMs)

    val baseUrlValidation: CuaVisionEndpoint.Validation get() = CuaVisionEndpoint.validate(baseUrl)

    val urlValid: Boolean get() = baseUrlValidation.valid

    val hasKey: Boolean get() = !apiKey.isNullOrBlank()

    val hasBaseUrl: Boolean get() = urlValid

    val hasModel: Boolean get() = normalizedModel.isNotBlank()

    val normalizedBaseUrl: String
        get() = if (urlValid) baseUrlValidation.normalized else baseUrl.trim().trimEnd('/')

    val normalizedModel: String get() = model.trim()

    /** 与 DeepSeek 相同的凭据隔离规则：规范化 Base URL 或 Key 任一变化都会改变指纹。 */
    val credentialFingerprint: String
        get() = ActionIdentity.sha256Hex("$normalizedBaseUrl|${apiKey?.trim().orEmpty()}").take(16)

    /** 已保存的 Key 必须与当前 Base URL 的指纹一致，否则视为跨地址错配并拒绝使用。 */
    val bindingValid: Boolean
        get() = hasKey && boundCredentialFingerprint != null &&
            boundCredentialFingerprint == credentialFingerprint

    /** 三项齐全且 Key 绑定有效（可做连通性测试）。 */
    val configured: Boolean get() = urlValid && hasModel && hasKey && bindingValid

    /** 真正可被视觉兜底调用：开关开启且配置完整、绑定有效。 */
    val usable: Boolean get() = enabled && configured

    val maskedKey: String? get() = apiKey?.let(::maskApiKey)

    val redactedBaseUrl: String get() = redactUrl(baseUrl.trim())

    /**
     * 映射为既有 OpenAI 兼容配置；配置不完整（URL 非法/缺模型/缺 Key/绑定失效）时直接抛错，
     * 绝不回退到 DeepSeek 默认地址或默认模型。
     */
    fun toDeepSeekConfig(): DeepSeekConfig {
        check(configured) { "vision_config_incomplete" }
        return DeepSeekConfig(
            apiKey = apiKey?.trim(),
            baseUrl = normalizedBaseUrl,
            model = normalizedModel,
            offlineMode = !enabled,
            boundCredentialFingerprint = boundCredentialFingerprint,
        )
    }

    override fun toString(): String = "CuaVisionConfig(enabled=$enabled, preset=${preset.name}, " +
        "apiKey=${if (hasKey) "***" else "null"}, baseUrl=$redactedBaseUrl, model=$normalizedModel, " +
        "bound=${if (boundCredentialFingerprint != null) "set" else "none"}, " +
        "captureChannel=${captureChannel.name}, triggerMode=${triggerMode.name}, " +
        "streamIntervalMs=$normalizedStreamIntervalMs)"
}

/**
 * 保存视觉模型配置的纯逻辑策略（可 JVM 单测，不依赖 SharedPreferences/Keystore）：
 * - URL 必须合法 https 且无 userinfo/query/fragment；
 * - 模型名必须手动填写；
 * - Base URL 变更（或旧 Key 绑定缺失/失效）且 Key 输入为空时拒绝保存，绝不把旧 Key 绑到新地址；
 * - 同 URL 且绑定有效时留空 Key 保持原 Key；输入新 Key 则重绑当前 URL。
 */
object CuaVisionSettingsPolicy {
    enum class Error(val message: String) {
        INVALID_BASE_URL("Base URL 必须是合法的 https 地址，且不能包含账号、查询参数或片段"),
        INVALID_MODEL("请手动填写模型名（以控制台实际信息为准）"),
        KEY_REBIND_REQUIRED("Base URL 已变更或 Key 绑定失效，必须重新填写 API Key 后才能保存"),
    }

    data class Decision(
        val allowed: Boolean,
        val error: Error? = null,
        val normalizedBaseUrl: String = "",
        val normalizedModel: String = "",
        val effectiveKey: String? = null,
        val keyMustBeSaved: Boolean = false,
    )

    fun evaluateSave(
        current: CuaVisionConfig,
        newBaseUrl: String,
        newModel: String,
        newKeyInput: String?,
    ): Decision {
        val validation = CuaVisionEndpoint.validate(newBaseUrl)
        if (!validation.valid) return Decision(allowed = false, error = Error.INVALID_BASE_URL)
        val model = newModel.trim()
        if (model.isEmpty()) return Decision(allowed = false, error = Error.INVALID_MODEL)
        val input = newKeyInput?.trim().orEmpty()
        if (input.isNotEmpty()) {
            return Decision(
                allowed = true,
                normalizedBaseUrl = validation.normalized,
                normalizedModel = model,
                effectiveKey = input,
                keyMustBeSaved = true,
            )
        }
        if (current.hasKey) {
            if (!current.bindingValid || current.normalizedBaseUrl != validation.normalized) {
                return Decision(allowed = false, error = Error.KEY_REBIND_REQUIRED)
            }
            return Decision(
                allowed = true,
                normalizedBaseUrl = validation.normalized,
                normalizedModel = model,
                effectiveKey = current.apiKey?.trim(),
                keyMustBeSaved = false,
            )
        }
        return Decision(
            allowed = true,
            normalizedBaseUrl = validation.normalized,
            normalizedModel = model,
            effectiveKey = null,
            keyMustBeSaved = false,
        )
    }
}
