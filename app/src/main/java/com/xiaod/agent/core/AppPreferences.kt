package com.xiaod.agent.core

import android.content.Context
import androidx.core.content.edit
import com.xiaod.agent.core.cua.CuaVisionCaptureChannel
import com.xiaod.agent.core.cua.CuaVisionConfig
import com.xiaod.agent.core.cua.CuaVisionEndpoint
import com.xiaod.agent.core.cua.CuaVisionPreset
import com.xiaod.agent.core.cua.CuaVisionStreamTuning
import com.xiaod.agent.core.cua.CuaVisionTriggerMode
import com.xiaod.agent.core.llm.DEFAULT_DEEPSEEK_BASE_URL
import com.xiaod.agent.core.llm.DEFAULT_DEEPSEEK_MODEL
import com.xiaod.agent.core.llm.DeepSeekConfig
import com.xiaod.agent.core.llm.DeepSeekEndpointPolicy
import com.xiaod.agent.core.llm.maskApiKey
import com.xiaod.agent.core.model.ThemeMode
import com.xiaod.agent.core.security.SecureKeyStore
import com.xiaod.agent.ui.DotsConnectionMode
import com.xiaod.agent.ui.DotsEndpointPolicy
import com.xiaod.agent.ui.DotsMemoryProfile
import com.xiaod.agent.ui.DotsScheduleItem
import com.xiaod.agent.ui.DotsServerConfig
import com.xiaod.agent.ui.DotsUiState
import org.json.JSONArray
import org.json.JSONObject

class AppPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("xiaod_settings", Context.MODE_PRIVATE)
    private val secureKeyStore = SecureKeyStore(context)

    /** 小米焦点通知是未公开协议，默认尝试注入，但不影响标准通知。 */
    var focusNotificationExperiment: Boolean
        get() = prefs.getBoolean(KEY_FOCUS_EXPERIMENT, true)
        set(value) = prefs.edit { putBoolean(KEY_FOCUS_EXPERIMENT, value) }

    /** Android 16+ 实时通知通道接入开关（系统借此将未签名白名单应用准入原生超级岛）。 */
    var promotedLiveUpdate: Boolean
        get() = prefs.getBoolean(KEY_PROMOTED_LIVE_UPDATE, true)
        set(value) = prefs.edit { putBoolean(KEY_PROMOTED_LIVE_UPDATE, value) }

    var deepSeekBaseUrl: String
        get() = DeepSeekEndpointPolicy.normalize(
            prefs.getString(KEY_DEEPSEEK_BASE_URL, DEFAULT_DEEPSEEK_BASE_URL)
                ?: DEFAULT_DEEPSEEK_BASE_URL,
        )
        set(value) = prefs.edit { putString(KEY_DEEPSEEK_BASE_URL, DeepSeekEndpointPolicy.normalize(value)) }

    var deepSeekModel: String
        get() = prefs.getString(KEY_DEEPSEEK_MODEL, DEFAULT_DEEPSEEK_MODEL)
            ?: DEFAULT_DEEPSEEK_MODEL
        set(value) = prefs.edit { putString(KEY_DEEPSEEK_MODEL, value.trim()) }

    /** 手动离线模拟开关；未填 Key 时无论开关如何都回落模拟执行器。 */
    var deepSeekOfflineMode: Boolean
        get() = prefs.getBoolean(KEY_DEEPSEEK_OFFLINE, false)
        set(value) = prefs.edit { putBoolean(KEY_DEEPSEEK_OFFLINE, value) }

    /** 亮屏解锁语音待命；服务被系统停止后不自动从后台拉起，需用户再次开启。 */
    var voiceStandbyEnabled: Boolean
        get() = prefs.getBoolean(KEY_VOICE_STANDBY, false)
        set(value) = prefs.edit { putBoolean(KEY_VOICE_STANDBY, value) }

    /** 外观主题：默认跟随系统，支持暖昼浅色与深空暗夜手动切换。 */
    var themeMode: ThemeMode
        get() = prefs.getString(KEY_THEME_MODE, ThemeMode.SYSTEM.name)
            ?.let { raw -> runCatching { ThemeMode.valueOf(raw) }.getOrNull() }
            ?: ThemeMode.SYSTEM
        set(value) = prefs.edit { putString(KEY_THEME_MODE, value.name) }

    /** 跨任务引用历史开关：默认关闭；仅显式打开时模型才可读取非离线历史摘要。 */
    var allowCrossTaskContext: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_CROSS_TASK_CONTEXT, false)
        set(value) = prefs.edit { putBoolean(KEY_ALLOW_CROSS_TASK_CONTEXT, value) }

    /** 已完成预热的服务端前缀指纹（prompt + tools + baseUrl + model），用于区分真冷启动。 */
    var lastWarmPrefixHash: String?
        get() = prefs.getString(KEY_LAST_WARM_PREFIX_HASH, null)
        set(value) = prefs.edit { putString(KEY_LAST_WARM_PREFIX_HASH, value) }

    fun deepSeekConfig(): DeepSeekConfig = DeepSeekConfig(
        apiKey = secureKeyStore.load(),
        baseUrl = deepSeekBaseUrl,
        model = deepSeekModel,
        offlineMode = deepSeekOfflineMode,
        boundCredentialFingerprint = run {
            migrateLegacyDeepSeekKeyBindingIfNeeded()
            deepSeekKeyFingerprint
        },
    )

    /** 保存 Key 时绑定到规范化 Base URL 的指纹；换地址后旧 Key 绑定失效。 */
    var deepSeekKeyFingerprint: String?
        get() = prefs.getString(KEY_DEEPSEEK_KEY_FINGERPRINT, null)
        private set(value) {
            prefs.edit {
                if (value == null) remove(KEY_DEEPSEEK_KEY_FINGERPRINT)
                else putString(KEY_DEEPSEEK_KEY_FINGERPRINT, value)
            }
        }

    /**
     * 老版本只保存了 Key 与 Base URL，没有绑定指纹。升级后首次读取配置时：
     * - Base URL 合法（https、无 userinfo/query/fragment）→ 按旧凭据指纹补写绑定，老用户无感继续可用；
     * - Base URL 不合法 → 不补写指纹，配置自然 fail-closed，绝不把旧 Key 发往坏地址。
     */
    private fun migrateLegacyDeepSeekKeyBindingIfNeeded() {
        if (prefs.contains(KEY_DEEPSEEK_KEY_FINGERPRINT)) return
        val storedKey = secureKeyStore.load() ?: return
        val currentBaseUrl = deepSeekBaseUrl
        val validation = DeepSeekEndpointPolicy.validate(currentBaseUrl)
        if (!validation.valid) return
        val fingerprint = DeepSeekConfig(
            apiKey = storedKey,
            baseUrl = validation.normalized,
        ).credentialFingerprint
        prefs.edit { putString(KEY_DEEPSEEK_KEY_FINGERPRINT, fingerprint) }
    }

    fun maskedDeepSeekKey(): String? = secureKeyStore.load()?.let(::maskApiKey)

    fun saveDeepSeekKey(apiKey: String?, boundBaseUrl: String) {
        if (apiKey.isNullOrBlank()) {
            secureKeyStore.clear()
            deepSeekKeyFingerprint = null
            return
        }
        val validation = DeepSeekEndpointPolicy.validate(boundBaseUrl)
        require(validation.valid) { "deepseek_base_url_invalid" }
        val trimmed = apiKey.trim()
        val fingerprint = DeepSeekConfig(
            apiKey = trimmed,
            baseUrl = validation.normalized,
        ).credentialFingerprint
        secureKeyStore.save(trimmed)
        deepSeekKeyFingerprint = fingerprint
    }

    fun clearDeepSeekKey() {
        secureKeyStore.clear()
        deepSeekKeyFingerprint = null
    }

    /** 视觉 / 快脑模型开关：默认关闭，仅使用无障碍树与现有 DeepSeek 文本配置。 */
    var cuaVisionEnabled: Boolean
        get() = prefs.getBoolean(KEY_CUA_VISION_ENABLED, false)
        set(value) = prefs.edit { putBoolean(KEY_CUA_VISION_ENABLED, value) }

    var cuaVisionPreset: CuaVisionPreset
        get() = prefs.getString(KEY_CUA_VISION_PRESET, CuaVisionPreset.ZHIPU.name)
            ?.let { raw -> runCatching { CuaVisionPreset.valueOf(raw) }.getOrNull() }
            ?: CuaVisionPreset.ZHIPU
        set(value) = prefs.edit { putString(KEY_CUA_VISION_PRESET, value.name) }

    var cuaVisionBaseUrl: String
        get() = prefs.getString(KEY_CUA_VISION_BASE_URL, CuaVisionPreset.ZHIPU.baseUrl)
            ?: CuaVisionPreset.ZHIPU.baseUrl
        set(value) = prefs.edit { putString(KEY_CUA_VISION_BASE_URL, value.trim()) }

    /** 视觉模型名由用户按控制台实际信息手动填写，不设默认模型名。 */
    var cuaVisionModel: String
        get() = prefs.getString(KEY_CUA_VISION_MODEL, "") ?: ""
        set(value) = prefs.edit { putString(KEY_CUA_VISION_MODEL, value.trim()) }

    /** 保存视觉 Key 时绑定的规范化 Base URL 指纹；换地址后旧 Key 绑定失效。 */
    var cuaVisionKeyFingerprint: String?
        get() = prefs.getString(KEY_CUA_VISION_KEY_FINGERPRINT, null)
        private set(value) {
            prefs.edit {
                if (value == null) remove(KEY_CUA_VISION_KEY_FINGERPRINT)
                else putString(KEY_CUA_VISION_KEY_FINGERPRINT, value)
            }
        }

    /** 采集通道持久化偏好（默认无障碍窗口；仅偏好值，不代表当前持有有效录屏令牌）。 */
    var cuaVisionCaptureChannel: CuaVisionCaptureChannel
        get() = prefs.getString(KEY_CUA_VISION_CAPTURE_CHANNEL, CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW.name)
            ?.let { raw -> runCatching { CuaVisionCaptureChannel.valueOf(raw) }.getOrNull() }
            ?: CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW
        set(value) = prefs.edit { putString(KEY_CUA_VISION_CAPTURE_CHANNEL, value.name) }

    var cuaVisionTriggerMode: CuaVisionTriggerMode
        get() = prefs.getString(KEY_CUA_VISION_TRIGGER_MODE, CuaVisionTriggerMode.ON_DEMAND.name)
            ?.let { raw -> runCatching { CuaVisionTriggerMode.valueOf(raw) }.getOrNull() }
            ?: CuaVisionTriggerMode.ON_DEMAND
        set(value) = prefs.edit { putString(KEY_CUA_VISION_TRIGGER_MODE, value.name) }

    /** 高速流帧间隔偏好：读写两侧均按纯常量钳制到 100L..1000L（默认 200L）。 */
    var cuaVisionStreamIntervalMs: Long
        get() = CuaVisionStreamTuning.clampIntervalMs(
            prefs.getLong(KEY_CUA_VISION_STREAM_INTERVAL_MS, CuaVisionStreamTuning.DEFAULT_STREAM_INTERVAL_MS),
        )
        set(value) = prefs.edit {
            putLong(KEY_CUA_VISION_STREAM_INTERVAL_MS, CuaVisionStreamTuning.clampIntervalMs(value))
        }

    /** 隐私阻断持久化布尔（P2-2：进程重启后仍保持，不存任何图像或令牌）。 */
    val cuaImageEgressBlocked: Boolean
        get() = prefs.getBoolean(KEY_CUA_IMAGE_EGRESS_BLOCKED, false)

    /** 隐私阻断原因中文说明（纯文本原因，供状态卡展示）。 */
    val cuaImageEgressBlockReason: String?
        get() = prefs.getString(KEY_CUA_IMAGE_EGRESS_BLOCK_REASON, null)

    /** 单事务同步提交（commit=true，P3-07 防置锁后毫秒级强杀未落盘）写入阻断布尔与原因：仅显式用户 opt-in 解除时写 false 并清除原因。 */
    fun setCuaImageEgressBlock(blocked: Boolean, reason: String?) {
        prefs.edit(commit = true) {
            putBoolean(KEY_CUA_IMAGE_EGRESS_BLOCKED, blocked)
            if (blocked && !reason.isNullOrBlank()) {
                putString(KEY_CUA_IMAGE_EGRESS_BLOCK_REASON, reason)
            } else {
                remove(KEY_CUA_IMAGE_EGRESS_BLOCK_REASON)
            }
        }
    }

    fun cuaVisionConfig(): CuaVisionConfig = CuaVisionConfig(
        enabled = cuaVisionEnabled,
        preset = cuaVisionPreset,
        apiKey = secureKeyStore.load(SecureKeyStore.Slot.CUA_VISION),
        baseUrl = cuaVisionBaseUrl,
        model = cuaVisionModel,
        boundCredentialFingerprint = cuaVisionKeyFingerprint,
        captureChannel = cuaVisionCaptureChannel,
        triggerMode = cuaVisionTriggerMode,
        streamIntervalMs = cuaVisionStreamIntervalMs,
    )

    fun maskedCuaVisionKey(): String? =
        secureKeyStore.load(SecureKeyStore.Slot.CUA_VISION)?.let(::maskApiKey)

    /**
     * 保存视觉模型 Key 并绑定到规范化 Base URL 的指纹。
     * 顺序：先校验 URL → 先加密写入 Key（失败则抛错且不改绑定）→ 再写绑定指纹。
     */
    fun saveCuaVisionKey(apiKey: String?, boundBaseUrl: String) {
        if (apiKey.isNullOrBlank()) {
            secureKeyStore.clear(SecureKeyStore.Slot.CUA_VISION)
            cuaVisionKeyFingerprint = null
            return
        }
        val validation = CuaVisionEndpoint.validate(boundBaseUrl)
        require(validation.valid) { "vision_base_url_invalid" }
        val trimmed = apiKey.trim()
        val fingerprint = CuaVisionConfig(
            apiKey = trimmed,
            baseUrl = validation.normalized,
        ).credentialFingerprint
        secureKeyStore.save(trimmed, SecureKeyStore.Slot.CUA_VISION)
        cuaVisionKeyFingerprint = fingerprint
    }

    fun clearCuaVisionKey() {
        secureKeyStore.clear(SecureKeyStore.Slot.CUA_VISION)
        cuaVisionKeyFingerprint = null
    }

    // ------------------------------------------------------------------------
    // Dots 常驻个人 Bot 偏好与本地状态（不修改 Room v4 结构，待 VPS 接入后自动同步）
    // ------------------------------------------------------------------------

    var dotsPaused: Boolean
        get() = prefs.getBoolean(KEY_DOTS_PAUSED, false)
        set(value) = prefs.edit { putBoolean(KEY_DOTS_PAUSED, value) }

    var dotsServerEnabled: Boolean
        get() = prefs.getBoolean(KEY_DOTS_ENABLED, false)
        set(value) = prefs.edit { putBoolean(KEY_DOTS_ENABLED, value) }

    var dotsServerUrl: String
        get() = prefs.getString(KEY_DOTS_SERVER_URL, "") ?: ""
        set(value) = prefs.edit { putString(KEY_DOTS_SERVER_URL, DotsEndpointPolicy.normalize(value)) }

    var dotsConnectionMode: DotsConnectionMode
        get() = prefs.getString(KEY_DOTS_CONNECTION_MODE, DotsConnectionMode.HTTPS_WSS.name)
            ?.let { raw -> runCatching { DotsConnectionMode.valueOf(raw) }.getOrNull() }
            ?: DotsConnectionMode.HTTPS_WSS
        set(value) = prefs.edit { putString(KEY_DOTS_CONNECTION_MODE, value.name) }

    var dotsMaxRunMinutes: Int
        get() = prefs.getInt(KEY_DOTS_MAX_RUN_MINUTES, 3).coerceIn(1, 30)
        set(value) = prefs.edit { putInt(KEY_DOTS_MAX_RUN_MINUTES, value.coerceIn(1, 30)) }

    var dotsMaxStepBudget: Int
        get() = prefs.getInt(KEY_DOTS_MAX_STEP_BUDGET, 12).coerceIn(3, 50)
        set(value) = prefs.edit { putInt(KEY_DOTS_MAX_STEP_BUDGET, value.coerceIn(3, 50)) }

    var dotsBrowserSandboxOnDemand: Boolean
        get() = prefs.getBoolean(KEY_DOTS_BROWSER_SANDBOX, true)
        set(value) = prefs.edit { putBoolean(KEY_DOTS_BROWSER_SANDBOX, value) }

    var dotsStandingBrief: String
        get() = prefs.getString(KEY_DOTS_STANDING_BRIEF, DEFAULT_STANDING_BRIEF)
            ?: DEFAULT_STANDING_BRIEF
        set(value) = prefs.edit { putString(KEY_DOTS_STANDING_BRIEF, value.trim()) }

    var dotsUserNotes: String
        get() = prefs.getString(KEY_DOTS_USER_NOTES, "") ?: ""
        set(value) = prefs.edit { putString(KEY_DOTS_USER_NOTES, value.trim()) }

    fun saveDotsToken(token: String?) {
        if (token.isNullOrBlank()) {
            secureKeyStore.clear(SecureKeyStore.Slot.DOTS_TOKEN)
        } else {
            secureKeyStore.save(token.trim(), SecureKeyStore.Slot.DOTS_TOKEN)
        }
    }

    fun clearDotsToken() {
        secureKeyStore.clear(SecureKeyStore.Slot.DOTS_TOKEN)
    }

    fun dotsSchedules(): List<DotsScheduleItem> {
        val raw = prefs.getString(KEY_DOTS_SCHEDULES_JSON, null)
        if (raw.isNullOrBlank()) return DEFAULT_DOTS_SCHEDULES
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val id = obj.optSafeString("id").trim()
                    val title = obj.optSafeString("title").trim()
                    if (id.isEmpty() || title.isEmpty()) continue
                    add(
                        DotsScheduleItem(
                            id = id,
                            title = title,
                            cadence = obj.optSafeString("cadence").ifBlank { "每天 08:30" },
                            brief = obj.optSafeString("brief"),
                            enabled = obj.optBoolean("enabled", true),
                            budgetMinutes = obj.optInt("budgetMinutes", 3).coerceIn(1, 30),
                            lastRunSummary = obj.optSafeString("lastRunSummary").ifBlank { "等待接入 VPS 调度" },
                        ),
                    )
                }
            }
        }.getOrDefault(DEFAULT_DOTS_SCHEDULES)
    }

    fun saveDotsSchedules(items: List<DotsScheduleItem>) {
        val array = JSONArray()
        items.forEach { item ->
            array.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("title", item.title)
                    put("cadence", item.cadence)
                    put("brief", item.brief)
                    put("enabled", item.enabled)
                    put("budgetMinutes", item.budgetMinutes)
                    put("lastRunSummary", item.lastRunSummary)
                },
            )
        }
        prefs.edit { putString(KEY_DOTS_SCHEDULES_JSON, array.toString()) }
    }

    fun dotsUiState(): DotsUiState {
        val mode = dotsConnectionMode
        val url = dotsServerUrl
        val token = secureKeyStore.load(SecureKeyStore.Slot.DOTS_TOKEN)
        val validation = DotsEndpointPolicy.validate(url, mode)
        return DotsUiState(
            paused = dotsPaused,
            serverConfig = DotsServerConfig(
                enabled = dotsServerEnabled,
                serverUrl = url,
                connectionMode = mode,
                hasToken = !token.isNullOrBlank(),
                maskedToken = token?.let(::maskApiKey),
                maxRunMinutes = dotsMaxRunMinutes,
                maxStepBudget = dotsMaxStepBudget,
                browserSandboxOnDemand = dotsBrowserSandboxOnDemand,
                urlValid = validation.valid,
            ),
            schedules = dotsSchedules(),
            memory = DotsMemoryProfile(
                standingBrief = dotsStandingBrief,
                userNotes = dotsUserNotes,
            ),
        )
    }

    private fun JSONObject.optSafeString(key: String): String =
        if (isNull(key)) "" else optString(key, "")

    private companion object {
        const val KEY_DOTS_PAUSED = "dots_paused"
        const val KEY_DOTS_ENABLED = "dots_server_enabled"
        const val KEY_DOTS_SERVER_URL = "dots_server_url"
        const val KEY_DOTS_CONNECTION_MODE = "dots_connection_mode"
        const val KEY_DOTS_MAX_RUN_MINUTES = "dots_max_run_minutes"
        const val KEY_DOTS_MAX_STEP_BUDGET = "dots_max_step_budget"
        const val KEY_DOTS_BROWSER_SANDBOX = "dots_browser_sandbox_on_demand"
        const val KEY_DOTS_STANDING_BRIEF = "dots_standing_brief"
        const val KEY_DOTS_USER_NOTES = "dots_user_notes"
        const val KEY_DOTS_SCHEDULES_JSON = "dots_schedules_json"
        const val DEFAULT_STANDING_BRIEF =
            "优先用中文简洁输出结论与行动项；主动整理每日待办、重点资讯与持仓异动，涉及外发与修改动作前必须暂停并请求本人手动确认。"
        val DEFAULT_DOTS_SCHEDULES = listOf(
            DotsScheduleItem(
                id = "sched_morning_brief",
                title = "每日早间简报",
                cadence = "每天 08:30",
                brief = "汇总今日日程、待办优先级与关注领域的隔夜重要变化，以简报卡片推送。",
                enabled = true,
                budgetMinutes = 3,
                lastRunSummary = "等待接入吉隆坡 VPS 调度",
            ),
            DotsScheduleItem(
                id = "sched_evening_wrap",
                title = "晚间复盘与待办清理",
                cadence = "工作日 21:30",
                brief = "复盘当天已完成任务，提取未闭环事项并提醒明日第一件重要工作。",
                enabled = false,
                budgetMinutes = 2,
                lastRunSummary = "已关闭 · 可随时启用",
            ),
        )
        const val KEY_CUA_VISION_ENABLED = "cua_vision_enabled"
        const val KEY_CUA_VISION_PRESET = "cua_vision_preset"
        const val KEY_CUA_VISION_BASE_URL = "cua_vision_base_url"
        const val KEY_CUA_VISION_MODEL = "cua_vision_model"
        const val KEY_CUA_VISION_KEY_FINGERPRINT = "cua_vision_key_fingerprint"
        const val KEY_CUA_VISION_CAPTURE_CHANNEL = "cua_vision_capture_channel"
        const val KEY_CUA_VISION_TRIGGER_MODE = "cua_vision_trigger_mode"
        const val KEY_CUA_VISION_STREAM_INTERVAL_MS = "cua_vision_stream_interval_ms"
        const val KEY_CUA_IMAGE_EGRESS_BLOCKED = "cua_image_egress_blocked"
        const val KEY_CUA_IMAGE_EGRESS_BLOCK_REASON = "cua_image_egress_block_reason"
        const val KEY_FOCUS_EXPERIMENT = "focus_notification_experiment"
        const val KEY_PROMOTED_LIVE_UPDATE = "promoted_live_update"
        const val KEY_DEEPSEEK_BASE_URL = "deepseek_base_url"
        const val KEY_DEEPSEEK_MODEL = "deepseek_model"
        const val KEY_DEEPSEEK_OFFLINE = "deepseek_offline_mode"
        const val KEY_DEEPSEEK_KEY_FINGERPRINT = "deepseek_key_fingerprint"
        const val KEY_VOICE_STANDBY = "voice_standby_enabled"
        const val KEY_THEME_MODE = "theme_mode"
        const val KEY_ALLOW_CROSS_TASK_CONTEXT = "allow_cross_task_context"
        const val KEY_LAST_WARM_PREFIX_HASH = "last_warm_prefix_hash"
    }
}
