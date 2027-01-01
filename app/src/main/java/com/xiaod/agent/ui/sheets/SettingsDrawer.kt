package com.xiaod.agent.ui.sheets

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.xiaod.agent.core.cua.CuaVisionCaptureChannel
import com.xiaod.agent.core.cua.CuaVisionPreset
import com.xiaod.agent.core.cua.CuaVisionTriggerMode
import com.xiaod.agent.core.model.ThemeMode
import com.xiaod.agent.core.voice.VoiceCapability
import com.xiaod.agent.core.voice.VoiceSnapshot
import com.xiaod.agent.ui.ArrowRightGlyph
import com.xiaod.agent.ui.BellGlyph
import com.xiaod.agent.ui.BrainGlyph
import com.xiaod.agent.ui.ChartGlyph
import com.xiaod.agent.ui.CuaVisionUiConfig
import com.xiaod.agent.ui.DeepSeekTestUiState
import com.xiaod.agent.ui.DeepSeekUiConfig
import com.xiaod.agent.ui.DotsConnectionMode
import com.xiaod.agent.ui.DotsUiState
import com.xiaod.agent.ui.FlaskGlyph
import com.xiaod.agent.ui.HistoryGlyph
import com.xiaod.agent.ui.PermissionState
import com.xiaod.agent.ui.ServerGlyph
import com.xiaod.agent.ui.ShieldGlyph
import com.xiaod.agent.ui.pressScale
import com.xiaod.agent.ui.rememberPressSource
import com.xiaod.agent.ui.theme.LocalXiaoDPalette
import com.xiaod.agent.ui.theme.XiaoDHitTarget
import com.xiaod.agent.ui.theme.XiaoDMotion
import com.xiaod.agent.ui.theme.XiaoDRadius
import com.xiaod.agent.ui.theme.XiaoDSpace
import com.xiaod.agent.ui.theme.XiaoDType

enum class SettingsSectionPage(val title: String) {
    ROOT("设置"),
    VOICE_NOTIFY("语音与超级岛"),
    MODELS("模型与视觉"),
    VPS_DOTS("VPS Dots 服务端"),
    MEMORY_SAFETY("记忆与安全边界"),
}

/**
 * UI V2.1 原生多级分类设置（对齐 ChatGPT SettingsTheme.js Android 规范）：
 * - 一级根目录零输入框、零调试堆砌，仅呈现干净分组（外圆角 24dp / 内圆角 4dp / 行距 2dp / 行高 56dp）
 * - 二级子页自带顶部返回键与未保存草稿退出拦截（Models / VPS Dots / Memory）
 */
@Composable
fun SettingsDrawerContent(
    themeMode: ThemeMode,
    permissions: PermissionState,
    focusExperiment: Boolean,
    promotedLiveUpdate: Boolean,
    deepSeekConfig: DeepSeekUiConfig,
    deepSeekTestState: DeepSeekTestUiState,
    cuaVisionConfig: CuaVisionUiConfig,
    cuaVisionTestState: DeepSeekTestUiState,
    voiceState: VoiceSnapshot,
    voiceCapability: VoiceCapability,
    dotsState: DotsUiState = DotsUiState(),
    initialPage: SettingsSectionPage = SettingsSectionPage.ROOT,
    onDirtyChanged: (Boolean) -> Unit = {},
    onOpenAccessibilitySettings: () -> Unit = {},
    onOpenAppInfoSettings: () -> Unit = {},
    onSelectTheme: (ThemeMode) -> Unit,
    onRequestNotification: () -> Unit,
    onOpenNotificationSettings: () -> Unit,
    onOpenPromotedSettings: () -> Unit,
    onToggleFocus: (Boolean) -> Unit,
    onTogglePromoted: (Boolean) -> Unit,
    onToggleVoiceStandby: (Boolean) -> Unit,
    onSingleTurnVoice: () -> Unit,
    onRequestMicrophone: () -> Unit,
    onOpenMicrophoneSettings: () -> Unit,
    onSaveDeepSeek: (String?, String, String, Boolean) -> Boolean,
    onClearDeepSeekKey: () -> Unit,
    onTestDeepSeek: () -> Unit,
    onToggleOfflineMode: (Boolean) -> Unit,
    onToggleCrossTaskContext: (Boolean) -> Unit,
    onToggleCuaVision: (Boolean) -> Unit,
    onSaveCuaVision: (CuaVisionPreset, String?, String, String) -> Boolean,
    onClearCuaVisionKey: () -> Unit,
    onTestCuaVision: () -> Unit,
    onChangeCuaVisionTriggerMode: (CuaVisionTriggerMode) -> Unit = {},
    onChangeCuaVisionCaptureChannel: (CuaVisionCaptureChannel) -> Unit = {},
    onRequestStreamAuthorization: () -> Unit = {},
    onStopScreenStream: () -> Unit = {},
    onSaveDotsServer: (
        enabled: Boolean,
        mode: DotsConnectionMode,
        url: String,
        token: String?,
        maxMinutes: Int,
        maxSteps: Int,
        sandboxOnDemand: Boolean,
    ) -> Boolean = { _, _, _, _, _, _, _ -> false },
    onClearDotsToken: () -> Unit = {},
    onSaveDotsMemory: (standingBrief: String, userNotes: String) -> Unit = { _, _ -> },
    onOpenUsage: () -> Unit,
    onOpenTimeline: () -> Unit,
    onOpenLab: () -> Unit,
    onClose: () -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusScrollThreshold = with(LocalDensity.current) { 12.dp.toPx() }
    val clearFocusOnDrag = remember(focusManager, keyboardController, focusScrollThreshold) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && kotlin.math.abs(available.y) > focusScrollThreshold) {
                    focusManager.clearFocus(force = true)
                    keyboardController?.hide()
                }
                return Offset.Zero
            }
        }
    }

    var currentPage by remember(initialPage) { mutableStateOf(initialPage) }
    var currentPageDirty by remember { mutableStateOf(false) }
    var pendingDiscardAction by remember { mutableStateOf<(() -> Unit)?>(null) }

    val dirtyCallback by rememberUpdatedState(onDirtyChanged)
    LaunchedEffect(currentPageDirty) {
        dirtyCallback(currentPageDirty)
    }

    fun dismissAnd(block: () -> Unit) {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        block()
    }

    fun requestNavigate(action: () -> Unit) {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        if (currentPageDirty && currentPage != SettingsSectionPage.ROOT) {
            pendingDiscardAction = action
        } else {
            currentPageDirty = false
            action()
        }
    }

    BackHandler(enabled = currentPage != SettingsSectionPage.ROOT) {
        requestNavigate { currentPage = SettingsSectionPage.ROOT }
    }

    if (pendingDiscardAction != null) {
        AlertDialog(
            onDismissRequest = { pendingDiscardAction = null },
            containerColor = palette.surfaceElevated,
            titleContentColor = palette.textPrimary,
            textContentColor = palette.textSecondary,
            title = { Text("放弃未保存的修改？", style = XiaoDType.cardTitle) },
            text = {
                Text(
                    "当前文本或密钥草稿尚未保存。已切换的开关设置会立即生效、不在回滚范围；离开后未保存草稿将丢失。",
                    style = XiaoDType.helper,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val action = pendingDiscardAction
                        pendingDiscardAction = null
                        currentPageDirty = false
                        action?.invoke()
                    },
                ) {
                    Text("放弃修改", style = XiaoDType.button, color = palette.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDiscardAction = null }) {
                    Text("继续编辑", style = XiaoDType.button, color = palette.textPrimary)
                }
            },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        DrawerHeaderBar(
            title = currentPage.title,
            onBack = if (currentPage != SettingsSectionPage.ROOT) {
                { requestNavigate { currentPage = SettingsSectionPage.ROOT } }
            } else {
                null
            },
            onDone = { requestNavigate(onClose) },
            doneLabel = if (currentPageDirty) "关闭" else "完成",
        )

        AnimatedContent(
            targetState = currentPage,
            transitionSpec = {
                val forward = initialState == SettingsSectionPage.ROOT && targetState != SettingsSectionPage.ROOT
                val back = initialState != SettingsSectionPage.ROOT && targetState == SettingsSectionPage.ROOT
                when {
                    forward -> (
                        slideInHorizontally(XiaoDMotion.emphasizedIn(200)) { it / 5 } +
                            fadeIn(XiaoDMotion.enter)
                        ) togetherWith (
                        slideOutHorizontally(XiaoDMotion.emphasizedOut(140)) { -it / 6 } +
                            fadeOut(XiaoDMotion.exit)
                        )

                    back -> (
                        slideInHorizontally(XiaoDMotion.emphasizedIn(200)) { -it / 5 } +
                            fadeIn(XiaoDMotion.enter)
                        ) togetherWith (
                        slideOutHorizontally(XiaoDMotion.emphasizedOut(140)) { it / 6 } +
                            fadeOut(XiaoDMotion.exit)
                        )

                    else -> fadeIn(XiaoDMotion.enter) togetherWith fadeOut(XiaoDMotion.exit)
                }.using(SizeTransform(clip = false))
            },
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false),
            label = "settingsSubPage",
        ) { page ->
            val scrollState = rememberScrollState()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .nestedScroll(clearFocusOnDrag)
                    .verticalScroll(scrollState)
                    .padding(horizontal = 16.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(XiaoDSpace.settingsSectionGap),
            ) {
                when (page) {
                    SettingsSectionPage.ROOT -> {
                        LaunchedEffect(Unit) { currentPageDirty = false }
                        SettingsRootPage(
                            themeMode = themeMode,
                            permissions = permissions,
                            deepSeekConfig = deepSeekConfig,
                            voiceState = voiceState,
                            dotsState = dotsState,
                            onSelectTheme = onSelectTheme,
                            onOpenSubPage = { target ->
                                currentPageDirty = false
                                currentPage = target
                            },
                            onOpenUsage = { dismissAnd(onOpenUsage) },
                            onOpenTimeline = { dismissAnd(onOpenTimeline) },
                            onOpenLab = { dismissAnd(onOpenLab) },
                        )
                    }

                    SettingsSectionPage.VOICE_NOTIFY -> {
                        LaunchedEffect(Unit) { currentPageDirty = false }
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            PermissionRow(
                                title = "系统通知权限",
                                subtitle = if (permissions.notifications) "已授权 · 锁屏仅显示非敏感状态" else "未授权，后台无法推送进度",
                                granted = permissions.notifications,
                                buttonLabel = if (permissions.notifications) "查看设置" else "去授权",
                                onClick = if (permissions.notifications) onOpenNotificationSettings else onRequestNotification,
                            )
                            if (permissions.promotedSettingsAvailable) {
                                PermissionRow(
                                    title = "系统实时更新（Promoted）",
                                    subtitle = if (permissions.promotedGranted) "已允许原生超级岛与焦点通知" else "开启后系统可原生置顶超级岛",
                                    granted = permissions.promotedGranted,
                                    buttonLabel = if (permissions.promotedGranted) "已开启" else "去打开",
                                    onClick = onOpenPromotedSettings,
                                )
                            }
                            SettingSwitchRow(
                                title = "小米澎湃超级岛协议",
                                subtitle = "发送 param_v2 + param_island 渲染原生胶囊与焦点卡片",
                                checked = focusExperiment,
                                onCheckedChange = onToggleFocus,
                            )
                            SettingSwitchRow(
                                title = "启用 Android 实时更新标记",
                                subtitle = "附带 Promoted Ongoing 标记以接入系统级实时通知",
                                checked = promotedLiveUpdate,
                                onCheckedChange = onTogglePromoted,
                            )
                            HorizontalDivider(color = palette.hairline)
                            // Step 3.2 无障碍服务权限（含小米 HyperOS 受限设置解锁指引）
                            PermissionRow(
                                title = "无障碍服务权限",
                                subtitle = when {
                                    permissions.accessibilityEnabled && permissions.accessibilityConnected ->
                                        "已授权 · 服务已连接"
                                    permissions.accessibilityEnabled -> "已授权 · 服务未连接，请回到无障碍列表重新开启"
                                    else -> "未授权，手机操控无法读取页面结构"
                                },
                                granted = permissions.accessibilityEnabled && permissions.accessibilityConnected,
                                buttonLabel = if (permissions.accessibilityEnabled) "查看设置" else "去授权",
                                onClick = onOpenAccessibilitySettings,
                            )
                            Text(
                                text = "小米 HyperOS 侧载安装首次开启若开关置灰：请先点「打开应用信息」→ 右上角 ⋮ → 允许受限设置 → 返回无障碍列表开启「小 D」。",
                                style = XiaoDType.helper,
                                color = palette.textMuted,
                            )
                            TextButton(
                                onClick = onOpenAppInfoSettings,
                                modifier = Modifier.defaultMinSize(minHeight = XiaoDHitTarget.standard),
                            ) {
                                Text("打开应用信息", style = XiaoDType.button, color = palette.textPrimary)
                            }
                            HorizontalDivider(color = palette.hairline)
                            VoiceSettingsSection(
                                voiceState = voiceState,
                                capability = voiceCapability,
                                microphoneGranted = permissions.microphone,
                                onToggleVoiceStandby = onToggleVoiceStandby,
                                onSingleTurnVoice = {
                                    dismissAnd {
                                        onClose()
                                        onSingleTurnVoice()
                                    }
                                },
                                onRequestMicrophone = onRequestMicrophone,
                                onOpenMicrophoneSettings = onOpenMicrophoneSettings,
                            )
                        }
                    }

                    SettingsSectionPage.MODELS -> {
                        var deepSeekDirty by remember { mutableStateOf(false) }
                        var cuaDirty by remember { mutableStateOf(false) }
                        LaunchedEffect(deepSeekDirty, cuaDirty) {
                            currentPageDirty = deepSeekDirty || cuaDirty
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            DeepSeekSettingsSection(
                                config = deepSeekConfig,
                                testState = deepSeekTestState,
                                onSave = onSaveDeepSeek,
                                onClearKey = onClearDeepSeekKey,
                                onTest = onTestDeepSeek,
                                onToggleOfflineMode = onToggleOfflineMode,
                                onToggleCrossTaskContext = onToggleCrossTaskContext,
                                onDirtyChanged = { deepSeekDirty = it },
                            )
                            HorizontalDivider(color = palette.hairline)
                            CuaVisionSettingsSection(
                                config = cuaVisionConfig,
                                testState = cuaVisionTestState,
                                onToggleEnabled = onToggleCuaVision,
                                onSave = onSaveCuaVision,
                                onClearKey = onClearCuaVisionKey,
                                onTest = onTestCuaVision,
                                onChangeTriggerMode = onChangeCuaVisionTriggerMode,
                                onChangeCaptureChannel = onChangeCuaVisionCaptureChannel,
                                onRequestStreamAuthorization = onRequestStreamAuthorization,
                                onStopStream = onStopScreenStream,
                                onDirtyChanged = { cuaDirty = it },
                            )
                        }
                    }

                    SettingsSectionPage.VPS_DOTS -> {
                        VpsDotsSettingsSection(
                            config = dotsState.serverConfig,
                            onSave = onSaveDotsServer,
                            onClearToken = onClearDotsToken,
                            onDirtyChanged = { currentPageDirty = it },
                        )
                    }

                    SettingsSectionPage.MEMORY_SAFETY -> {
                        MemoryAndSafetySettingsSection(
                            memory = dotsState.memory,
                            allowCrossTaskContext = deepSeekConfig.allowCrossTaskContext,
                            onToggleCrossTaskContext = onToggleCrossTaskContext,
                            onSaveMemory = onSaveDotsMemory,
                            onDirtyChanged = { currentPageDirty = it },
                        )
                    }
                }
            }
        }
    }
}

private enum class SettingsGroupPosition {
    SINGLE,
    FIRST,
    MIDDLE,
    LAST,
}

private fun settingsRowShape(position: SettingsGroupPosition): RoundedCornerShape {
    val outer = XiaoDRadius.settingsOuter
    val inner = XiaoDRadius.settingsInner
    return when (position) {
        SettingsGroupPosition.SINGLE -> RoundedCornerShape(outer)
        SettingsGroupPosition.FIRST -> RoundedCornerShape(topStart = outer, topEnd = outer, bottomStart = inner, bottomEnd = inner)
        SettingsGroupPosition.MIDDLE -> RoundedCornerShape(inner)
        SettingsGroupPosition.LAST -> RoundedCornerShape(topStart = inner, topEnd = inner, bottomStart = outer, bottomEnd = outer)
    }
}

@Composable
private fun SettingsRootPage(
    themeMode: ThemeMode,
    permissions: PermissionState,
    deepSeekConfig: DeepSeekUiConfig,
    voiceState: VoiceSnapshot,
    dotsState: DotsUiState,
    onSelectTheme: (ThemeMode) -> Unit,
    onOpenSubPage: (SettingsSectionPage) -> Unit,
    onOpenUsage: () -> Unit,
    onOpenTimeline: () -> Unit,
    onOpenLab: () -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    val voiceMeta = when {
        voiceState.enabled && voiceState.state.isOperational -> "待命开"
        !permissions.notifications || !permissions.microphone -> "待授权"
        else -> "就绪"
    }
    val modelMeta = if (deepSeekConfig.usable) deepSeekConfig.model else "离线模拟"
    val vpsMeta = when {
        dotsState.serverConfig.configured -> "已配置"
        dotsState.serverConfig.serverUrl.isNotBlank() -> "待配对"
        else -> "未连接"
    }

    // 1. 外观切换
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = "外观",
            style = XiaoDType.meta,
            color = palette.textMuted,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ThemeMode.entries.forEach { mode ->
                val selected = mode == themeMode
                val modePress = rememberPressSource()
                Surface(
                    onClick = { onSelectTheme(mode) },
                    interactionSource = modePress,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = XiaoDHitTarget.standard)
                        .pressScale(modePress),
                    shape = RoundedCornerShape(XiaoDRadius.pill),
                    color = if (selected) palette.actionPrimary else palette.surfaceSoft,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = mode.label,
                            style = XiaoDType.helper,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) palette.onActionPrimary else palette.textPrimary,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }
    }

    // 2. 核心配置（Android 24dp/4dp 分组卡片栈，零输入框）
    Column(verticalArrangement = Arrangement.spacedBy(XiaoDSpace.settingsRowGap)) {
        Text(
            text = "核心配置",
            style = XiaoDType.meta,
            color = palette.textMuted,
            modifier = Modifier.padding(start = 16.dp, bottom = 6.dp),
        )
        SettingsGroupNavRow(
            title = "语音与超级岛",
            meta = voiceMeta,
            position = SettingsGroupPosition.FIRST,
            glyph = { tint -> BellGlyph(tint = tint, size = 20.dp) },
            onClick = { onOpenSubPage(SettingsSectionPage.VOICE_NOTIFY) },
        )
        SettingsGroupNavRow(
            title = "模型与视觉",
            meta = modelMeta,
            position = SettingsGroupPosition.MIDDLE,
            glyph = { tint -> BrainGlyph(tint = tint, size = 20.dp) },
            onClick = { onOpenSubPage(SettingsSectionPage.MODELS) },
        )
        SettingsGroupNavRow(
            title = "VPS Dots 服务端",
            meta = vpsMeta,
            position = SettingsGroupPosition.MIDDLE,
            glyph = { tint -> ServerGlyph(tint = tint, size = 20.dp) },
            onClick = { onOpenSubPage(SettingsSectionPage.VPS_DOTS) },
        )
        SettingsGroupNavRow(
            title = "记忆与安全边界",
            meta = if (deepSeekConfig.allowCrossTaskContext) "跨任务开" else "严格隔离",
            position = SettingsGroupPosition.LAST,
            glyph = { tint -> ShieldGlyph(tint = tint, size = 20.dp) },
            onClick = { onOpenSubPage(SettingsSectionPage.MEMORY_SAFETY) },
        )
    }

    // 3. 工具与诊断
    Column(verticalArrangement = Arrangement.spacedBy(XiaoDSpace.settingsRowGap)) {
        Text(
            text = "工具与诊断",
            style = XiaoDType.meta,
            color = palette.textMuted,
            modifier = Modifier.padding(start = 16.dp, bottom = 6.dp),
        )
        SettingsGroupNavRow(
            title = "缓存与用量",
            meta = null,
            position = SettingsGroupPosition.FIRST,
            glyph = { tint -> ChartGlyph(tint = tint, size = 20.dp) },
            onClick = onOpenUsage,
        )
        SettingsGroupNavRow(
            title = "执行轨迹",
            meta = null,
            position = SettingsGroupPosition.MIDDLE,
            glyph = { tint -> HistoryGlyph(tint = tint, size = 20.dp) },
            onClick = onOpenTimeline,
        )
        SettingsGroupNavRow(
            title = "实验室（仅测试任务）",
            meta = "隔离",
            position = SettingsGroupPosition.LAST,
            glyph = { tint -> FlaskGlyph(tint = tint, size = 20.dp) },
            onClick = onOpenLab,
        )
    }
}

@Composable
private fun SettingsGroupNavRow(
    title: String,
    meta: String?,
    position: SettingsGroupPosition,
    glyph: @Composable (Color) -> Unit,
    onClick: () -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    val press = rememberPressSource()
    val rowBg = if (palette.isDark) palette.surfaceElevated else palette.surfaceSoft
    Surface(
        onClick = onClick,
        interactionSource = press,
        modifier = Modifier
            .fillMaxWidth()
            .pressScale(press),
        shape = settingsRowShape(position),
        color = rowBg,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = XiaoDHitTarget.settingsRow)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            glyph(palette.textPrimary)
            Spacer(modifier = Modifier.width(14.dp))
            Text(
                text = title,
                style = XiaoDType.listItem,
                color = palette.textPrimary,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!meta.isNullOrBlank()) {
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = meta,
                    style = XiaoDType.meta,
                    color = palette.textMuted,
                    maxLines = 1,
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            ArrowRightGlyph(tint = palette.textMuted, size = 16.dp)
        }
    }
}
