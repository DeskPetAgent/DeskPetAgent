package com.xiaod.agent.ui

import java.net.URI
import java.util.Locale

enum class DotsConnectionMode(val label: String, val subtitle: String) {
    HTTPS_WSS("域名 HTTPS / WSS", "自有域名 + Caddy 自动证书"),
    TAILSCALE("Tailscale 私有组网", "免公网暴露，仅私有设备直连"),
}

data class DotsServerConfig(
    val enabled: Boolean = false,
    val serverUrl: String = "",
    val connectionMode: DotsConnectionMode = DotsConnectionMode.HTTPS_WSS,
    val hasToken: Boolean = false,
    val maskedToken: String? = null,
    val maxRunMinutes: Int = 3,
    val maxStepBudget: Int = 12,
    val browserSandboxOnDemand: Boolean = true,
    val urlValid: Boolean = true,
) {
    val configured: Boolean get() = enabled && serverUrl.isNotBlank() && urlValid && hasToken
}

data class DotsScheduleItem(
    val id: String,
    val title: String,
    val cadence: String,
    val brief: String,
    val enabled: Boolean = true,
    val budgetMinutes: Int = 3,
    val lastRunSummary: String = "等待接入 VPS 调度",
)

data class DotsMemoryProfile(
    val standingBrief: String = "",
    val userNotes: String = "",
    val hardBoundaries: List<String> = DEFAULT_HARD_BOUNDARIES,
) {
    companion object {
        val DEFAULT_HARD_BOUNDARIES = listOf(
            "所有对外发消息、跨 App 写入操作必须弹出手动确认卡，禁止云端静默执行",
            "语音永远不可触发高风险动作确认",
            "涉及金融交易、支付与账号密码修改一律硬拦截交还本人",
        )
    }
}

data class DotsUiState(
    val paused: Boolean = false,
    val serverConfig: DotsServerConfig = DotsServerConfig(),
    val schedules: List<DotsScheduleItem> = emptyList(),
    val memory: DotsMemoryProfile = DotsMemoryProfile(),
)

data class DotsUrlValidation(
    val valid: Boolean,
    val normalized: String,
    val error: String? = null,
)

/**
 * VPS Dots 服务地址纯校验（fail-closed）：
 * - 允许空白（表示暂未配置）；
 * - HTTPS / WSS 合法地址直接放行；
 * - 禁止携带 userinfo、query、fragment；
 * - 仅 Tailscale 私有域（.ts.net）、CGNAT 网段（100.64.0.0/10）或本机回环允许明文 http/ws，
 *   其余一律强制 https/wss（禁止用 `100.` 前缀放行公网 IP 或 `100.evil.com` 这类域名）。
 */
object DotsEndpointPolicy {
    fun normalize(raw: String): String = raw.trim().trimEnd('/')

    /** 严格十进制 IPv4 解析：四段、每段 1~3 位纯数字、无前导零、0~255；否则返回 null。 */
    private fun parseIpv4OrNull(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3) return null
            if (part.length > 1 && part[0] == '0') return null
            if (!part.all { it in '0'..'9' }) return null
            val n = part.toIntOrNull() ?: return null
            if (n !in 0..255) return null
            out[i] = n
        }
        return out
    }

    /** Tailscale CGNAT 网段 100.64.0.0/10（即 100.64.x.x ~ 100.127.x.x）。 */
    private fun isCgnatTailscaleIp(host: String): Boolean {
        val octets = parseIpv4OrNull(host) ?: return false
        return octets[0] == 100 && octets[1] in 64..127
    }

    fun validate(raw: String, mode: DotsConnectionMode): DotsUrlValidation {
        val normalized = normalize(raw)
        if (normalized.isEmpty()) {
            return DotsUrlValidation(valid = true, normalized = "")
        }
        val uri = runCatching { URI(normalized) }.getOrNull()
            ?: return DotsUrlValidation(false, normalized, "地址格式不正确")
        val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        if (host.isBlank()) {
            return DotsUrlValidation(false, normalized, "缺少合法主机名或 IP")
        }
        if (normalized.length > 512 || uri.rawUserInfo != null || uri.rawAuthority?.contains('@') == true ||
            !uri.rawQuery.isNullOrEmpty() || !uri.rawFragment.isNullOrEmpty()
        ) {
            return DotsUrlValidation(false, normalized, "地址不得包含账号密码、查询参数或片段，且长度需合规")
        }
        if (uri.port != -1 && uri.port !in 1..65535) {
            return DotsUrlValidation(false, normalized, "端口号不合法")
        }
        val secureScheme = scheme == "https" || scheme == "wss"
        val isPrivateTsNetHost = host.length > ".ts.net".length &&
            !host.startsWith(".") &&
            host.endsWith(".ts.net")
        val privateTailscaleScheme = mode == DotsConnectionMode.TAILSCALE &&
            (scheme == "http" || scheme == "ws") &&
            (isPrivateTsNetHost || isCgnatTailscaleIp(host) || host == "localhost" || host == "127.0.0.1")
        if (!secureScheme && !privateTailscaleScheme) {
            return DotsUrlValidation(
                valid = false,
                normalized = normalized,
                error = if (mode == DotsConnectionMode.TAILSCALE) {
                    "请使用 https/wss，或 Tailscale 私有地址（100.64.0.0/10 · *.ts.net · 本机回环）"
                } else {
                    "公网地址仅允许 https:// 或 wss://，禁止明文传输"
                },
            )
        }
        return DotsUrlValidation(valid = true, normalized = normalized)
    }
}
