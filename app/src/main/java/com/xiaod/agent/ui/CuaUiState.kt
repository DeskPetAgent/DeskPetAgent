package com.xiaod.agent.ui

import com.xiaod.agent.core.cua.CuaVisionCaptureChannel
import com.xiaod.agent.core.cua.CuaVisionPreset
import com.xiaod.agent.core.cua.CuaVisionStreamTuning
import com.xiaod.agent.core.cua.CuaVisionTriggerMode
import com.xiaod.agent.core.cua.ExecutionMode

/** 高速画面流状态卡与按钮的纯 Kotlin 显隐/文案策略（供设置页与手机操控抽屉共用，100% 可 JVM 单测，P2-3 / P2-4）。 */
object VisionStreamUiPolicy {
    fun shouldShowCard(
        channel: CuaVisionCaptureChannel,
        sessionActive: Boolean,
        imageEgressBlocked: Boolean,
    ): Boolean =
        channel == CuaVisionCaptureChannel.MEDIA_PROJECTION_STREAM || sessionActive || imageEgressBlocked

    fun statusMessage(
        sessionActive: Boolean,
        running: Boolean,
        imageEgressBlocked: Boolean,
        rawMessage: String,
    ): String = when {
        imageEgressBlocked ->
            "已暂停一切截图外发（当前仅使用纯文本规划）。重新点选「无障碍窗口」或点下方「恢复窗口级视觉」可解除阻断。"
        sessionActive && !running ->
            "共享会话仍在（画面暂不可见已暂停取帧，模型图取窗口核验帧）；点下方「停止画面流」可彻底结束共享。"
        else -> rawMessage.ifBlank {
            if (running) "高速画面流运行中（本机变化检测 · 模型图取窗口核验帧）" else "高速画面流未授权（待机，模型图仍走窗口核验帧）"
        }
    }

    fun showRecoverWindowButton(imageEgressBlocked: Boolean): Boolean = imageEgressBlocked

    fun showStopButton(sessionActive: Boolean): Boolean = sessionActive

    /** P3-17：阻断时只保留唯一主按钮「恢复窗口级视觉」，不再叠放同款实心主按钮「开启高速画面流授权」。 */
    fun showAuthButton(sessionActive: Boolean, imageEgressBlocked: Boolean = false): Boolean =
        !sessionActive && !imageEgressBlocked
}

/** 设置页「视觉 / 快脑模型（可选）」的展示状态；默认关闭，不预置模型名。 */
data class CuaVisionUiConfig(
    val enabled: Boolean = false,
    val preset: CuaVisionPreset = CuaVisionPreset.ZHIPU,
    val hasKey: Boolean = false,
    val maskedKey: String? = null,
    val baseUrl: String = CuaVisionPreset.ZHIPU.baseUrl,
    val model: String = "",
    val urlValid: Boolean = true,
    val bindingValid: Boolean = false,
    val captureChannel: CuaVisionCaptureChannel = CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW,
    val triggerMode: CuaVisionTriggerMode = CuaVisionTriggerMode.ON_DEMAND,
    val streamIntervalMs: Long = CuaVisionStreamTuning.DEFAULT_STREAM_INTERVAL_MS,
    val streamRunning: Boolean = false,
    val streamSessionActive: Boolean = false,
    val streamImageEgressBlocked: Boolean = false,
    val streamStatusMessage: String = "高速画面流未授权（待机，模型图仍走窗口核验帧）",
)

/**
 * 「手机操控」抽屉面板展示状态。
 *
 * 默认模式强制 [ExecutionMode.DRY_RUN]（干跑预览）；切入 LIVE 必须由用户显式操作。
 * `lastSnapshotSummary` 只允许放**脱敏摘要**（前台包名 / screenRevision / 节点数 /
 * 是否截断 / 是否敏感或需接管），严禁回显原始敏感文字。
 */
data class CuaPhoneControlUiState(
    val mode: ExecutionMode = ExecutionMode.DRY_RUN,
    val accessibilityEnabled: Boolean = false,
    val accessibilityConnected: Boolean = false,
    val lastSnapshotSummary: String = "",
    /** 东方财富只读核对结果（来自脱敏后的树）；未执行时为空。 */
    val eastmoneyResult: String = "",
    /** 已索引的本机可启动桌面应用数（排除小 D 自身）。 */
    val indexedAppCount: Int = 0,
    /** 是否有编排器受管的手机操控 Job 正在运行。 */
    val running: Boolean = false,
    /** 本机应用索引是否已完成首轮加载；默认 true 兼容既有单测与调用，冷启动异步预热前可置为 false。 */
    val appIndexLoaded: Boolean = true,
    /** 阶段 C：高速画面流抽屉内最小增量状态（全部带默认值，兼容既有构造）。 */
    val visionEnabled: Boolean = false,
    val visionCaptureChannel: CuaVisionCaptureChannel = CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW,
    val streamRunning: Boolean = false,
    val streamSessionActive: Boolean = false,
    val streamImageEgressBlocked: Boolean = false,
    val streamStatusMessage: String = "高速画面流未授权（待机，模型图仍走窗口核验帧）",
) {
    val appIndexLabel: String
        get() = if (!appIndexLoaded && indexedAppCount == 0) {
            "正在索引本机应用…"
        } else {
            "已索引本机应用 ${indexedAppCount.coerceAtLeast(0)} 个"
        }

    /** 仅在首轮索引完成后且 N <= 1 时提示国产 ROM「获取应用列表」授权引导（允许一键刷新）。 */
    val showAppIndexPermissionHint: Boolean
        get() = appIndexLoaded && indexedAppCount <= 1

    val canEnterLive: Boolean
        get() = accessibilityEnabled && accessibilityConnected && !running

    val canSwitchMode: Boolean
        get() = !running

    val canRunReadOnlyShortcuts: Boolean
        get() = accessibilityEnabled && accessibilityConnected && !running

    val showInlineStrip: Boolean
        get() = running || mode == ExecutionMode.LIVE

    val appIndexPermissionHint: String
        get() = "仅索引到 0~1 个本机应用时，通常是系统未授予「获取应用列表」权限。请前往「应用信息 → 权限管理 → 获取应用列表」允许后，点击「刷新应用索引」。"

    /** 主对话极简操控态条文案：明确区分干跑预览与实操，进行中如实标注。 */
    val controlStripLabel: String
        get() = buildString {
            append("手机操控 · ")
            append(if (mode == ExecutionMode.LIVE) "实操" else "干跑预览")
            if (running) append(" · 执行中")
        }

    val statusLabel: String
        get() = when {
            !accessibilityEnabled -> "待开启无障碍权限"
            !accessibilityConnected -> "无障碍已授权 · 服务未连接"
            mode == ExecutionMode.DRY_RUN -> "干跑预览 · 无障碍已连接"
            else -> "实操模式 · 无障碍已连接"
        }

    val shortMeta: String
        get() = when {
            !accessibilityEnabled -> "未授权"
            // F6-8：已授权但服务实例未连接时，侧栏/探索页与抽屉内状态保持一致，不再误显示「干跑/实操」。
            !accessibilityConnected -> "未连接"
            mode == ExecutionMode.DRY_RUN -> "干跑"
            else -> "实操"
        }
}
