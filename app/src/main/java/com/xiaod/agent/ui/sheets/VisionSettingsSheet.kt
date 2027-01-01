package com.xiaod.agent.ui.sheets

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.xiaod.agent.core.cua.CuaVisionCaptureChannel
import com.xiaod.agent.core.cua.CuaVisionEndpoint
import com.xiaod.agent.core.cua.CuaVisionPreset
import com.xiaod.agent.core.cua.CuaVisionTriggerMode
import com.xiaod.agent.core.cua.cuaNeedsKeyRebind
import com.xiaod.agent.core.cua.selectedCuaPreset
import com.xiaod.agent.ui.ArrowRightGlyph
import com.xiaod.agent.ui.CuaVisionUiConfig
import com.xiaod.agent.ui.DeepSeekTestUiState
import com.xiaod.agent.ui.SpinnerArc
import com.xiaod.agent.ui.VisionStreamUiPolicy
import com.xiaod.agent.ui.theme.LocalXiaoDPalette
import com.xiaod.agent.ui.theme.XiaoDHitTarget
import com.xiaod.agent.ui.theme.XiaoDRadius
import com.xiaod.agent.ui.theme.XiaoDType

/**
 * V2.2 极简黑白灰分段选择胶囊（0 无限动画、0 彩色边框、热区 ≥48dp，长标签最多两行完整可读）。
 */
@Composable
internal fun VisionOptionSegmentedRow(
    options: List<Pair<String, String>>,
    selectedKey: String,
    enabled: Boolean,
    onSelect: (String) -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(XiaoDRadius.pill),
        color = palette.surfaceSoft,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            options.forEach { (key, label) ->
                val selected = selectedKey == key
                Surface(
                    onClick = { onSelect(key) },
                    enabled = enabled,
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = XiaoDHitTarget.standard)
                        // R3 P3-14：向 TalkBack 暴露选中态与 Tab 角色，屏幕阅读器可读出当前选中的是哪一项。
                        .semantics {
                            this.selected = selected
                            role = Role.Tab
                        },
                    shape = RoundedCornerShape(XiaoDRadius.pill),
                    color = if (selected) palette.actionPrimary else Color.Transparent,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            style = XiaoDType.meta,
                            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                            color = when {
                                selected -> palette.onActionPrimary
                                enabled -> palette.textSecondary
                                else -> palette.textMuted
                            },
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

/** 高速画面流状态与授权/停止/恢复按钮（设置页与手机操控抽屉共用，≥48dp 热区；P2-3/P2-4/P3-09 状态与文案对齐）。 */
@Composable
internal fun VisionStreamAuthControls(
    streamRunning: Boolean,
    streamSessionActive: Boolean,
    imageEgressBlocked: Boolean,
    streamStatusMessage: String,
    authEnabled: Boolean,
    onRequestStreamAuthorization: () -> Unit,
    onStopStream: () -> Unit,
    onRecoverWindowVision: () -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    val statusText = VisionStreamUiPolicy.statusMessage(
        sessionActive = streamSessionActive,
        running = streamRunning,
        imageEgressBlocked = imageEgressBlocked,
        rawMessage = streamStatusMessage,
    )
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(XiaoDRadius.code),
        color = palette.surfaceSoft,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Text(
            text = statusText,
            style = XiaoDType.meta,
            color = if (imageEgressBlocked) palette.warning else palette.textSecondary,
            modifier = Modifier.padding(12.dp),
        )
    }
    if (VisionStreamUiPolicy.showRecoverWindowButton(imageEgressBlocked)) {
        Button(
            onClick = onRecoverWindowVision,
            enabled = true,
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = XiaoDHitTarget.standard),
            colors = ButtonDefaults.buttonColors(
                containerColor = palette.actionPrimary,
                contentColor = palette.onActionPrimary,
            ),
        ) {
            Text(
                text = "恢复窗口级视觉",
                style = XiaoDType.button,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
    }
    if (VisionStreamUiPolicy.showAuthButton(streamSessionActive, imageEgressBlocked)) {
        Button(
            onClick = onRequestStreamAuthorization,
            enabled = authEnabled,
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = XiaoDHitTarget.standard),
            colors = ButtonDefaults.buttonColors(
                containerColor = palette.actionPrimary,
                contentColor = palette.onActionPrimary,
                disabledContainerColor = palette.surfacePressed,
                disabledContentColor = palette.textMuted,
            ),
        ) {
            Text(
                text = "开启高速画面流授权",
                style = XiaoDType.button,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
    }
    if (VisionStreamUiPolicy.showStopButton(streamSessionActive)) {
        // P2-4：只要投影/FGS 会话仍存活（含画面暂不可见暂停态），「停止画面流」按钮常显。
        // R3 P3-13：严格接线 showStopButton(sessionActive)——已停流且仅处于隐私阻断态（sessionActive=false）时
        // 不再多出「停止画面流」按钮（流其实已经停了）。
        TextButton(
            onClick = onStopStream,
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = XiaoDHitTarget.standard),
        ) {
            Text(
                text = "停止画面流",
                style = XiaoDType.button,
                color = palette.danger,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CuaVisionSettingsSection(
    config: CuaVisionUiConfig,
    testState: DeepSeekTestUiState,
    onToggleEnabled: (Boolean) -> Unit,
    onSave: (CuaVisionPreset, String?, String, String) -> Boolean,
    onClearKey: () -> Unit,
    onTest: () -> Unit,
    onChangeTriggerMode: (CuaVisionTriggerMode) -> Unit = {},
    onChangeCaptureChannel: (CuaVisionCaptureChannel) -> Unit = {},
    onRequestStreamAuthorization: () -> Unit = {},
    onStopStream: () -> Unit = {},
    onDirtyChanged: (Boolean) -> Unit = {},
) {
    val palette = LocalXiaoDPalette.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    // 安全红线：API Key 草稿严禁进入 rememberSaveable
    var keyDraft by remember { mutableStateOf("") }
    var presetDraft by remember(config.preset) { mutableStateOf(config.preset) }
    var baseUrlDraft by remember(config.baseUrl) { mutableStateOf(config.baseUrl) }
    var modelDraft by remember(config.model) { mutableStateOf(config.model) }
    var confirmClearKey by remember { mutableStateOf(false) }

    if (confirmClearKey) {
        AlertDialog(
            onDismissRequest = { confirmClearKey = false },
            containerColor = palette.surfaceElevated,
            titleContentColor = palette.textPrimary,
            textContentColor = palette.textSecondary,
            title = { Text("清空视觉模型 API Key？", style = XiaoDType.cardTitle) },
            text = { Text("清空后将从本机 Keystore 移除密钥并中止在途视觉操控，仅保留纯无障碍文本规划。", style = XiaoDType.helper) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClearKey = false
                        keyDraft = ""
                        onClearKey()
                    },
                ) {
                    Text("确认清空", style = XiaoDType.button, color = palette.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClearKey = false }) {
                    Text("取消", style = XiaoDType.button, color = palette.textPrimary)
                }
            },
        )
    }

    val urlValidation = remember(baseUrlDraft) { CuaVisionEndpoint.validate(baseUrlDraft) }
    val normalizedBaseDraft = if (urlValidation.valid) urlValidation.normalized else baseUrlDraft.trim()
    val normalizedConfigBase = remember(config.baseUrl) {
        CuaVisionEndpoint.validate(config.baseUrl).let { if (it.valid) it.normalized else config.baseUrl.trim() }
    }
    val urlChanged = !urlValidation.valid || normalizedBaseDraft != normalizedConfigBase
    val needsKeyRebind = cuaNeedsKeyRebind(
        hasKey = config.hasKey,
        keyDraftBlank = keyDraft.isBlank(),
        urlChanged = urlChanged,
        bindingValid = config.bindingValid,
    )
    val hasUnsavedTextEdits = keyDraft.isNotBlank() ||
        presetDraft != config.preset ||
        normalizedBaseDraft != normalizedConfigBase ||
        modelDraft.trim() != config.model.trim()
    LaunchedEffect(hasUnsavedTextEdits) { onDirtyChanged(hasUnsavedTextEdits) }
    val savedHostLabel = remember(config.baseUrl) {
        runCatching { java.net.URI(config.baseUrl).host }.getOrNull().orEmpty().ifBlank { "已配置服务端" }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionTitle("视觉 / 快脑模型（可选）")
        SettingSwitchRow(
            title = "启用视觉 / 快脑模型",
            subtitle = "默认关闭：当前即纯无障碍树 + 现有 DeepSeek 文本模式；开启后才会在需要时调用下方模型",
            checked = config.enabled,
            onCheckedChange = { enabled ->
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
                onToggleEnabled(enabled)
            },
        )
        // UI-P1-6：在启用视觉模型处明示图像外发范围与干跑预览适用边界，确保知情同意。
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(XiaoDRadius.code),
            color = palette.surfaceSoft,
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
        ) {
            Text(
                text = "隐私告知：开启后，识别页面时可能向已配置的视觉模型（$savedHostLabel）发送端侧脱敏后的当前窗口图像与页面结构（干跑预览同样适用）；付款、密码、验证码、系统授权弹窗及受保护窗口不会截屏外发。高速画面流（200ms 本机变化检测，模型仍取窗口核验图）仅在本机比对 dHash 变化，不缓存或上传整屏投屏图；拒绝或停止共享（含通知栏停止按钮）将暂停一切截图外发。",
                style = XiaoDType.meta,
                color = palette.textSecondary,
                modifier = Modifier.padding(12.dp),
            )
        }

        // 交付 5：触发策略与采集通道两项克制分段控件（立即生效并持久化；无有效高速流授权时自动回落窗口通道）。
        Text(
            text = "触发策略",
            style = XiaoDType.meta,
            color = palette.textSecondary,
        )
        VisionOptionSegmentedRow(
            options = listOf(
                CuaVisionTriggerMode.ON_DEMAND.name to "按需兜底（省流）",
                CuaVisionTriggerMode.ALWAYS_VISION.name to "每步附图（直连）",
            ),
            selectedKey = config.triggerMode.name,
            enabled = config.enabled,
            onSelect = { key ->
                runCatching { CuaVisionTriggerMode.valueOf(key) }.getOrNull()?.let(onChangeTriggerMode)
            },
        )
        Text(
            text = "采集通道",
            style = XiaoDType.meta,
            color = palette.textSecondary,
        )
        VisionOptionSegmentedRow(
            options = listOf(
                CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW.name to "无障碍窗口（350ms · 免授权窗）",
                CuaVisionCaptureChannel.MEDIA_PROJECTION_STREAM.name to "高速画面流（200ms · 需系统录屏授权）",
            ),
            selectedKey = config.captureChannel.name,
            enabled = config.enabled,
            onSelect = { key ->
                runCatching { CuaVisionCaptureChannel.valueOf(key) }.getOrNull()?.let(onChangeCaptureChannel)
            },
        )
        if (VisionStreamUiPolicy.shouldShowCard(
                config.captureChannel,
                sessionActive = config.streamSessionActive || config.streamRunning,
                imageEgressBlocked = config.streamImageEgressBlocked,
            )
        ) {
            VisionStreamAuthControls(
                streamRunning = config.streamRunning,
                streamSessionActive = config.streamSessionActive || config.streamRunning,
                imageEgressBlocked = config.streamImageEgressBlocked,
                streamStatusMessage = config.streamStatusMessage,
                authEnabled = config.enabled,
                onRequestStreamAuthorization = onRequestStreamAuthorization,
                onStopStream = onStopStream,
                onRecoverWindowVision = { onChangeCaptureChannel(CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW) },
            )
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            val configured = config.hasKey && config.bindingValid && config.urlValid &&
                config.baseUrl.isNotBlank() && config.model.isNotBlank()
            val dotColor = when {
                !config.enabled -> palette.textMuted
                configured -> palette.success
                else -> palette.warning
            }
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = when {
                    !config.enabled -> "未启用 · 当前为 DeepSeek 纯文本模式（纯无障碍树）"
                    !config.hasKey -> "已启用但未保存 API Key，不会发起视觉请求"
                    !config.bindingValid -> "已保存的 API Key 与当前 Base URL 不匹配，需重新填写并保存"
                    !config.urlValid -> "已启用但 Base URL 不合法，不会发起视觉请求"
                    config.model.isBlank() -> "已启用但未填写模型名，不会发起视觉请求"
                    else -> "已启用 · 已保存 ${config.maskedKey ?: "****"}（Key 已绑定当前 Base URL，换地址需重填）"
                },
                style = XiaoDType.meta,
                color = palette.textSecondary,
                modifier = Modifier.weight(1f),
            )
        }

        Text(
            text = "平台预设（仅占位 OpenAI 兼容 Base URL；模型名与 API Key 需按控制台实际信息手动填写并测试连通性）",
            style = XiaoDType.meta,
            color = palette.textSecondary,
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CuaVisionPreset.entries.forEach { preset ->
                val selected = selectedCuaPreset(presetDraft, baseUrlDraft) == preset
                Surface(
                    onClick = {
                        presetDraft = preset
                        baseUrlDraft = preset.baseUrl
                        modelDraft = ""
                    },
                    shape = RoundedCornerShape(XiaoDRadius.pill),
                    color = if (selected) palette.actionPrimary else palette.surfaceSoft,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                    modifier = Modifier.defaultMinSize(minHeight = 40.dp),
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = preset.label,
                            style = XiaoDType.meta,
                            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                            color = if (selected) palette.onActionPrimary else palette.textPrimary,
                        )
                    }
                }
            }
        }

        ConfigTextField(
            label = "API Key",
            value = keyDraft,
            placeholder = when {
                needsKeyRebind -> "Base URL 已变更，必须重新输入 API Key"
                config.maskedKey != null -> "留空保持 ${config.maskedKey}（仅同一 Base URL）"
                else -> "手动填写 API Key（仅本机 Keystore 加密保存）"
            },
            password = true,
            onValueChange = { keyDraft = it },
        )
        ConfigTextField(
            label = "Base URL",
            value = baseUrlDraft,
            placeholder = presetDraft.baseUrl.ifBlank { "https://…/v1" },
            onValueChange = { baseUrlDraft = it },
        )
        if (baseUrlDraft.isNotBlank() && !urlValidation.valid) {
            Text(
                text = "Base URL 必须是合法的 https 地址，且不能包含账号、查询参数或片段",
                style = XiaoDType.meta,
                color = palette.danger,
            )
        }
        ConfigTextField(
            label = "Model",
            value = modelDraft,
            placeholder = "手动填写模型名（以控制台实际信息为准）",
            onValueChange = { modelDraft = it },
        )

        if (needsKeyRebind) {
            Text(
                text = "Base URL 已变更：旧 API Key 不会发往新地址，请重新填写 Key 后再保存或测试。",
                style = XiaoDType.meta,
                color = palette.danger,
            )
        }
        if (hasUnsavedTextEdits) {
            Text(
                text = "有未保存的视觉配置修改，请先点下方「保存视觉配置」生效。",
                style = XiaoDType.meta,
                color = palette.warning,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = {
                    focusManager.clearFocus(force = true)
                    keyboardController?.hide()
                    val saved = onSave(
                        presetDraft,
                        keyDraft.trim().takeIf { it.isNotBlank() },
                        baseUrlDraft.trim(),
                        modelDraft.trim(),
                    )
                    if (saved) {
                        keyDraft = ""
                        val norm = CuaVisionEndpoint.validate(baseUrlDraft)
                        if (norm.valid) baseUrlDraft = norm.normalized
                        modelDraft = modelDraft.trim()
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = XiaoDHitTarget.standard),
                shape = RoundedCornerShape(XiaoDRadius.action),
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.actionPrimary,
                    contentColor = palette.onActionPrimary,
                ),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Text("保存视觉配置", style = XiaoDType.button, textAlign = TextAlign.Center)
            }
            TextButton(
                onClick = {
                    focusManager.clearFocus(force = true)
                    keyboardController?.hide()
                    if (config.hasKey) {
                        confirmClearKey = true
                    } else {
                        keyDraft = ""
                        onClearKey()
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = XiaoDHitTarget.standard),
                shape = RoundedCornerShape(XiaoDRadius.action),
                colors = ButtonDefaults.textButtonColors(contentColor = palette.danger),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Text("清空 Key", style = XiaoDType.button, textAlign = TextAlign.Center)
            }
        }

        Text(
            text = "点击测试会向已保存的 Base URL 发起一次真实文本请求（即使未开启开关）；仅验证文本接口连通性，不代表图片输入能力。",
            style = XiaoDType.meta,
            color = palette.textSecondary,
        )

        Surface(
            onClick = {
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
                onTest()
            },
            enabled = !testState.testing,
            shape = RoundedCornerShape(XiaoDRadius.code),
            color = palette.surfaceSoft,
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = XiaoDHitTarget.standard)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (testState.testing) "正在请求视觉模型…" else "测试视觉模型连通性（使用已保存配置）",
                    style = XiaoDType.helper,
                    fontWeight = FontWeight.Medium,
                    color = palette.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                if (testState.testing) {
                    SpinnerArc(color = palette.textSecondary, active = true, diameter = 16.dp)
                } else {
                    ArrowRightGlyph(tint = palette.textMuted, size = 16.dp)
                }
            }
        }

        when {
            testState.testing -> Text(
                text = "探活请求进行中，请稍候…",
                style = XiaoDType.meta,
                color = palette.textSecondary,
            )

            testState.success == true -> Text(
                text = "文本接口连通成功（未验证图片输入能力） · ${testState.latencyMs}ms · ${testState.message}",
                style = XiaoDType.metaNumeric,
                color = palette.success,
            )

            testState.success == false -> Text(
                text = "连接失败：${testState.message}",
                style = XiaoDType.meta,
                color = palette.danger,
            )
        }
    }
}
