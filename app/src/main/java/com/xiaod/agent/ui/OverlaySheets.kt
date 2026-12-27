package com.xiaod.agent.ui

import android.content.ClipData
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xiaod.agent.R
import com.xiaod.agent.core.cua.ExecutionMode
import com.xiaod.agent.core.cua.CuaVisionEndpoint
import com.xiaod.agent.core.cua.CuaVisionCaptureChannel
import com.xiaod.agent.core.cua.CuaVisionPreset
import com.xiaod.agent.core.cua.CuaVisionTriggerMode
import com.xiaod.agent.core.cua.cuaNeedsKeyRebind
import com.xiaod.agent.core.cua.selectedCuaPreset
import com.xiaod.agent.core.llm.DEFAULT_DEEPSEEK_MODEL
import com.xiaod.agent.core.llm.DeepSeekEndpointPolicy
import com.xiaod.agent.core.llm.LlmUsageRecord
import com.xiaod.agent.core.llm.UsageSummary
import com.xiaod.agent.core.model.TaskPhase
import com.xiaod.agent.core.model.TaskRecord
import com.xiaod.agent.core.model.TaskSnapshot
import com.xiaod.agent.core.model.ThemeMode
import com.xiaod.agent.core.model.TimelineEvent
import com.xiaod.agent.core.voice.VoiceCapability
import com.xiaod.agent.core.voice.VoiceSnapshot
import com.xiaod.agent.core.voice.VoiceStandbyState
import com.xiaod.agent.ui.theme.LocalXiaoDPalette
import com.xiaod.agent.ui.theme.XiaoDHitTarget
import com.xiaod.agent.ui.theme.XiaoDMotion
import com.xiaod.agent.ui.theme.XiaoDRadius
import com.xiaod.agent.ui.theme.XiaoDSpace
import com.xiaod.agent.ui.theme.XiaoDType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * UI V2.0 底部抽屉容器：保留 28dp 顶部圆角、36×4dp 拖拽把手、下拉关闭与来源页返回，移除面板外描边。
 */
@Composable
fun InWindowDrawerOverlay(
    visible: Boolean,
    onDismissRequest: () -> Boolean,
    content: @Composable () -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    val density = LocalDensity.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val coroutineScope = rememberCoroutineScope()
    val dismissThresholdPx = with(density) { 100.dp.toPx() }
    val dismissVelocityPx = with(density) { 400.dp.toPx() }
    val dragOffsetY = remember { Animatable(0f).apply { updateBounds(lowerBound = 0f) } }
    var dragTargetY by remember { mutableFloatStateOf(0f) }
    val closePanelLabel = stringResource(R.string.cd_close_panel)

    LaunchedEffect(visible) {
        if (visible) {
            dragTargetY = 0f
            dragOffsetY.snapTo(0f)
        }
    }

    fun dismissSheet() {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        // UI-P2-6：仅在外部守卫拦截关闭（返回 false，如设置草稿确认框）时回弹归零；
        // 正常关闭直接沿下拉位置平滑退场，消除先向上跳回再滑出的割裂感。
        val accepted = onDismissRequest()
        if (!accepted) {
            dragTargetY = 0f
            coroutineScope.launch { dragOffsetY.animateTo(0f, XiaoDMotion.drawer) }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(XiaoDMotion.enter),
            exit = fadeOut(XiaoDMotion.exit),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(palette.scrim)
                    .clickable(
                        enabled = visible,
                        onClickLabel = closePanelLabel,
                        role = Role.Button,
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { dismissSheet() },
            )
        }
        AnimatedVisibility(
            visible = visible,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(XiaoDMotion.drawerOffset) { it },
            exit = slideOutVertically(XiaoDMotion.exitOffset) { it },
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(top = 28.dp)
                    .graphicsLayer {
                        translationY = dragOffsetY.value.coerceAtLeast(0f)
                    }
                    .draggable(
                        enabled = visible,
                        orientation = Orientation.Vertical,
                        state = rememberDraggableState { delta ->
                            dragTargetY = (dragTargetY + delta).coerceAtLeast(0f)
                            val target = dragTargetY
                            coroutineScope.launch { dragOffsetY.snapTo(target) }
                        },
                        onDragStarted = {
                            dragTargetY = dragOffsetY.value.coerceAtLeast(0f)
                        },
                        onDragStopped = { velocity ->
                            if (dragTargetY > dismissThresholdPx || velocity > dismissVelocityPx) {
                                dismissSheet()
                            } else {
                                dragTargetY = 0f
                                coroutineScope.launch {
                                    dragOffsetY.animateTo(0f, XiaoDMotion.drawer)
                                }
                            }
                        },
                    )
                    .pointerInput(Unit) { detectTapGestures {} },
                shape = RoundedCornerShape(topStart = XiaoDRadius.xl, topEnd = XiaoDRadius.xl),
                color = palette.surface,
                contentColor = palette.textPrimary,
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
            ) {
                Column {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp, bottom = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(width = 36.dp, height = 4.dp)
                                .clip(RoundedCornerShape(XiaoDRadius.pill))
                                .background(palette.textMuted.copy(alpha = 0.35f)),
                        )
                    }
                    content()
                }
            }
        }
    }
}

@Composable
private fun DrawerHeaderBar(
    title: String,
    subtitle: String? = null,
    subtitleColor: Color? = null,
    onBack: (() -> Unit)? = null,
    onDone: () -> Unit,
    doneLabel: String = "完成",
) {
    val palette = LocalXiaoDPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = if (onBack != null) 8.dp else 20.dp,
                end = 8.dp,
                top = 8.dp,
                bottom = 10.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) {
            SubDrawerBackButton(onBack = onBack)
            Spacer(modifier = Modifier.width(4.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = XiaoDType.topBarTitle,
                color = palette.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = XiaoDType.meta,
                    color = subtitleColor ?: palette.textSecondary,
                )
            }
        }
        TextButton(
            onClick = onDone,
            modifier = Modifier.defaultMinSize(minHeight = XiaoDHitTarget.standard),
        ) {
            Text(
                text = doneLabel,
                style = XiaoDType.button,
                color = palette.textPrimary,
            )
        }
    }
    HorizontalDivider(color = palette.hairline)
}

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

@Composable
private fun VpsDotsSettingsSection(
    config: DotsServerConfig,
    onSave: (Boolean, DotsConnectionMode, String, String?, Int, Int, Boolean) -> Boolean,
    onClearToken: () -> Unit,
    onDirtyChanged: (Boolean) -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var enabledDraft by remember(config.enabled) { mutableStateOf(config.enabled) }
    var modeDraft by remember(config.connectionMode) { mutableStateOf(config.connectionMode) }
    var urlDraft by remember(config.serverUrl) { mutableStateOf(config.serverUrl) }
    // 安全红线：配对密钥草稿仅存内存，严禁进入 rememberSaveable
    var tokenDraft by remember { mutableStateOf("") }
    var minutesDraft by remember(config.maxRunMinutes) { mutableStateOf(config.maxRunMinutes.toString()) }
    var stepsDraft by remember(config.maxStepBudget) { mutableStateOf(config.maxStepBudget.toString()) }
    var sandboxDraft by remember(config.browserSandboxOnDemand) { mutableStateOf(config.browserSandboxOnDemand) }
    var confirmClearToken by remember { mutableStateOf(false) }

    if (confirmClearToken) {
        AlertDialog(
            onDismissRequest = { confirmClearToken = false },
            containerColor = palette.surfaceElevated,
            titleContentColor = palette.textPrimary,
            textContentColor = palette.textSecondary,
            title = { Text("清空 VPS 配对密钥？", style = XiaoDType.cardTitle) },
            text = { Text("清空后将断开本机与 VPS Dots 节点的配对认证，需重新填入服务端签发的密钥。", style = XiaoDType.helper) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClearToken = false
                        tokenDraft = ""
                        onClearToken()
                    },
                ) {
                    Text("确认清空", style = XiaoDType.button, color = palette.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClearToken = false }) {
                    Text("取消", style = XiaoDType.button, color = palette.textPrimary)
                }
            },
        )
    }

    val urlValidation = remember(urlDraft, modeDraft) { DotsEndpointPolicy.validate(urlDraft, modeDraft) }
    val dirty = enabledDraft != config.enabled ||
        modeDraft != config.connectionMode ||
        DotsEndpointPolicy.normalize(urlDraft) != config.serverUrl ||
        tokenDraft.isNotBlank() ||
        minutesDraft.toIntOrNull() != config.maxRunMinutes ||
        stepsDraft.toIntOrNull() != config.maxStepBudget ||
        sandboxDraft != config.browserSandboxOnDemand
    LaunchedEffect(dirty) { onDirtyChanged(dirty) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            text = "适配 2C 2G Debian 轻量服务器（吉隆坡等节点）：常驻核心约 120MB 内存，支持时间/步数预算护栏与按需沙箱。",
            style = XiaoDType.meta,
            color = palette.textSecondary,
        )

        SettingSwitchRow(
            title = "启用 VPS Dots 服务端",
            subtitle = "连接后自动同步定时任务、资料卡与高风险审批推送",
            checked = enabledDraft,
            onCheckedChange = { enabledDraft = it },
        )

        Text("接入方式", style = XiaoDType.meta, color = palette.textMuted)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DotsConnectionMode.entries.forEach { mode ->
                val selected = mode == modeDraft
                Surface(
                    onClick = { modeDraft = mode },
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = XiaoDHitTarget.standard),
                    shape = RoundedCornerShape(XiaoDRadius.sm),
                    color = if (selected) palette.actionPrimary else palette.surfaceSoft,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = mode.label,
                            style = XiaoDType.meta,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) palette.onActionPrimary else palette.textPrimary,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }

        ConfigTextField(
            label = "服务端地址（HTTPS / WSS）",
            value = urlDraft,
            placeholder = if (modeDraft == DotsConnectionMode.TAILSCALE) {
                "https://debian-bhix.tailxxxx.ts.net"
            } else {
                "https://dots.yourdomain.com"
            },
            onValueChange = { urlDraft = it },
        )
        if (!urlValidation.valid && urlValidation.error != null) {
            Text(text = urlValidation.error, style = XiaoDType.meta, color = palette.danger)
        }

        ConfigTextField(
            label = "设备配对 Token",
            value = tokenDraft,
            placeholder = config.maskedToken?.let { "留空保持 $it" } ?: "粘贴服务端签发的配对密钥（Keystore 加密保存）",
            password = true,
            onValueChange = { tokenDraft = it },
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(modifier = Modifier.weight(1f)) {
                ConfigTextField(
                    label = "单次时长上限（分钟）",
                    value = minutesDraft,
                    placeholder = "3",
                    onValueChange = { raw -> minutesDraft = raw.filter(Char::isDigit).take(2) },
                )
            }
            Box(modifier = Modifier.weight(1f)) {
                ConfigTextField(
                    label = "单次最大步数预算",
                    value = stepsDraft,
                    placeholder = "12",
                    onValueChange = { raw -> stepsDraft = raw.filter(Char::isDigit).take(2) },
                )
            }
        }

        SettingSwitchRow(
            title = "无头浏览器沙箱按需拉起（2G 内存保护）",
            subtitle = "平时零常驻 Chromium，需要复杂网页检索时短时拉起容器并限制 768MB 内存，用完即销毁",
            checked = sandboxDraft,
            onCheckedChange = { sandboxDraft = it },
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = {
                    focusManager.clearFocus(force = true)
                    keyboardController?.hide()
                    val saved = onSave(
                        enabledDraft,
                        modeDraft,
                        urlDraft.trim(),
                        tokenDraft.trim().takeIf { it.isNotBlank() },
                        (minutesDraft.toIntOrNull() ?: 3).coerceIn(1, 30),
                        (stepsDraft.toIntOrNull() ?: 12).coerceIn(3, 50),
                        sandboxDraft,
                    )
                    if (saved) {
                        tokenDraft = ""
                        urlDraft = DotsEndpointPolicy.normalize(urlDraft)
                    }
                },
                enabled = urlValidation.valid,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = XiaoDHitTarget.standard),
                shape = RoundedCornerShape(XiaoDRadius.pill),
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.actionPrimary,
                    contentColor = palette.onActionPrimary,
                ),
            ) {
                Text("保存 VPS 配置", style = XiaoDType.button)
            }
            TextButton(
                onClick = {
                    focusManager.clearFocus(force = true)
                    keyboardController?.hide()
                    if (config.hasToken) {
                        confirmClearToken = true
                    } else {
                        tokenDraft = ""
                        onClearToken()
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = XiaoDHitTarget.standard),
                shape = RoundedCornerShape(XiaoDRadius.pill),
                colors = ButtonDefaults.textButtonColors(contentColor = palette.danger),
            ) {
                Text("清空配对密钥", style = XiaoDType.button)
            }
        }
    }
}

@Composable
private fun MemoryAndSafetySettingsSection(
    memory: DotsMemoryProfile,
    allowCrossTaskContext: Boolean,
    onToggleCrossTaskContext: (Boolean) -> Unit,
    onSaveMemory: (String, String) -> Unit,
    onDirtyChanged: (Boolean) -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var briefDraft by remember(memory.standingBrief) { mutableStateOf(memory.standingBrief) }
    var notesDraft by remember(memory.userNotes) { mutableStateOf(memory.userNotes) }
    val dirty = briefDraft.trim() != memory.standingBrief.trim() ||
        notesDraft.trim() != memory.userNotes.trim()
    LaunchedEffect(dirty) { onDirtyChanged(dirty) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            text = "长期委托（Standing Brief）",
            style = XiaoDType.meta,
            color = palette.textSecondary,
        )
        MultiLineConfigField(
            value = briefDraft,
            placeholder = "告诉小 D 你的长期目标、回复风格与关注重点…",
            onValueChange = { briefDraft = it },
        )

        Text(
            text = "个人偏好与事实（USER Notes）",
            style = XiaoDType.meta,
            color = palette.textSecondary,
        )
        MultiLineConfigField(
            value = notesDraft,
            placeholder = "例如：作息时间、常用工具、输出格式偏好（可随时清空）",
            onValueChange = { notesDraft = it },
        )

        Button(
            onClick = {
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
                onSaveMemory(briefDraft.trim(), notesDraft.trim())
            },
            enabled = dirty,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = XiaoDHitTarget.standard),
            shape = RoundedCornerShape(XiaoDRadius.pill),
            colors = ButtonDefaults.buttonColors(
                containerColor = palette.actionPrimary,
                contentColor = palette.onActionPrimary,
            ),
        ) {
            Text("保存记忆设定", style = XiaoDType.button)
        }

        HorizontalDivider(color = palette.hairline)

        SettingSwitchRow(
            title = "允许跨任务引用非离线摘要",
            subtitle = "默认关闭；开启后也绝不向模型暴露离线任务或其他任务正文",
            checked = allowCrossTaskContext,
            onCheckedChange = onToggleCrossTaskContext,
        )

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(XiaoDRadius.code),
            color = palette.surfaceSoft,
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("不可更改的安全禁区", style = XiaoDType.cardTitle, color = palette.textPrimary)
                memory.hardBoundaries.forEach { rule ->
                    Text("· $rule", style = XiaoDType.meta, color = palette.textSecondary)
                }
            }
        }
    }
}

@Composable
private fun MultiLineConfigField(
    value: String,
    placeholder: String,
    onValueChange: (String) -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    var focused by remember { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(XiaoDRadius.code),
        color = palette.surfaceSoft,
        border = if (focused) BorderStroke(1.dp, palette.textPrimary) else null,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            textStyle = XiaoDType.helper.copy(color = palette.textPrimary),
            cursorBrush = SolidColor(palette.textPrimary),
            minLines = 3,
            maxLines = 6,
            decorationBox = { inner ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                ) {
                    if (value.isEmpty()) {
                        Text(placeholder, style = XiaoDType.helper, color = palette.textMuted)
                    }
                    inner()
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { focused = it.isFocused },
        )
    }
}

@Composable
private fun SectionTitle(text: String) {
    val palette = LocalXiaoDPalette.current
    Text(
        text = text,
        style = XiaoDType.cardTitle,
        color = palette.textPrimary,
    )
}

@Composable
private fun VoiceSettingsSection(
    voiceState: VoiceSnapshot,
    capability: VoiceCapability,
    microphoneGranted: Boolean,
    onToggleVoiceStandby: (Boolean) -> Unit,
    onSingleTurnVoice: () -> Unit,
    onRequestMicrophone: () -> Unit,
    onOpenMicrophoneSettings: () -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    val statusColor = when {
        voiceState.state == VoiceStandbyState.STOPPED_PERMISSION_REVOKED ||
            voiceState.state == VoiceStandbyState.STOPPED_UNAVAILABLE ||
            voiceState.state == VoiceStandbyState.ERROR -> palette.danger

        voiceState.state == VoiceStandbyState.PAUSED_LOCKED ||
            voiceState.state == VoiceStandbyState.STOPPED_BACKGROUND_RESTRICTED -> palette.warning

        voiceState.state.isCapturing -> palette.textPrimary
        else -> palette.textMuted
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        PermissionRow(
            title = "麦克风权限",
            subtitle = if (microphoneGranted) {
                "已授权 · ${capability.summary}"
            } else {
                "语音待命和单轮说话都需要麦克风；未授权时不会启动前台服务"
            },
            granted = microphoneGranted,
            buttonLabel = if (microphoneGranted) "查看设置" else "去授权",
            onClick = if (microphoneGranted) onOpenMicrophoneSettings else onRequestMicrophone,
        )
        SettingSwitchRow(
            title = "亮屏语音待命",
            subtitle = "说「小 D 小 D」跨应用唤醒；确认只能手动点击，锁屏、熄屏或撤权立即停止采集",
            checked = voiceState.enabled,
            onCheckedChange = onToggleVoiceStandby,
        )

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(XiaoDRadius.code),
            color = palette.surfaceSoft,
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(statusColor),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = voiceState.state.label,
                        style = XiaoDType.helper,
                        fontWeight = FontWeight.Medium,
                        color = palette.textPrimary,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = if (voiceState.state.isCapturing) "采集中" else "未采集",
                        style = XiaoDType.meta,
                        color = statusColor,
                    )
                }
                if (voiceState.message.isNotBlank()) {
                    Text(
                        text = voiceState.message,
                        style = XiaoDType.meta,
                        color = palette.textSecondary,
                    )
                }
                Text(
                    text = "识别能力：${capability.summary}",
                    style = XiaoDType.meta,
                    color = if (capability.usable) palette.success else palette.danger,
                )
                if (!capability.usable) {
                    Text(
                        text = "未检测到可用的端侧离线模型或系统端侧识别服务；小 D 不会回退到云端上传环境声。",
                        style = XiaoDType.meta,
                        color = palette.warning,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = onSingleTurnVoice,
                        enabled = microphoneGranted,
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
                        Text("直接说话", style = XiaoDType.helper, fontWeight = FontWeight.Medium)
                    }
                    Button(
                        onClick = onOpenMicrophoneSettings,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = XiaoDHitTarget.standard),
                        shape = RoundedCornerShape(XiaoDRadius.action),
                        elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.surfacePressed,
                            contentColor = palette.textPrimary,
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Text("系统设置", style = XiaoDType.helper, fontWeight = FontWeight.Medium)
                    }
                }

                Text(
                    text = "底栏麦克风：点按直接说话（免唤醒词），长按开关「小 D 小 D」跨应用待命。待确认动作仅支持手动点击卡片确认，不支持语音确认。",
                    style = XiaoDType.meta,
                    color = palette.textMuted,
                )
            }
        }
    }
}

@Composable
private fun DeepSeekSettingsSection(
    config: DeepSeekUiConfig,
    testState: DeepSeekTestUiState,
    onSave: (String?, String, String, Boolean) -> Boolean,
    onClearKey: () -> Unit,
    onTest: () -> Unit,
    onToggleOfflineMode: (Boolean) -> Unit,
    onToggleCrossTaskContext: (Boolean) -> Unit,
    onDirtyChanged: (Boolean) -> Unit = {},
) {
    val palette = LocalXiaoDPalette.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    // 安全红线：API Key 草稿严禁进入 rememberSaveable
    var keyDraft by remember { mutableStateOf("") }
    var baseUrlDraft by remember(config.baseUrl) { mutableStateOf(config.baseUrl) }
    var modelDraft by remember(config.model) { mutableStateOf(config.model) }
    var confirmClearKey by remember { mutableStateOf(false) }

    if (confirmClearKey) {
        AlertDialog(
            onDismissRequest = { confirmClearKey = false },
            containerColor = palette.surfaceElevated,
            titleContentColor = palette.textPrimary,
            textContentColor = palette.textSecondary,
            title = { Text("清空 DeepSeek API Key？", style = XiaoDType.cardTitle) },
            text = { Text("清空后将从本机 Keystore 移除密钥并回落为离线模拟模式，如需恢复请重新输入。", style = XiaoDType.helper) },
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
    val normalizedBaseDraft = DeepSeekEndpointPolicy.normalize(baseUrlDraft)
    val normalizedModelDraft = modelDraft.trim().ifBlank { DEFAULT_DEEPSEEK_MODEL }
    val hasUnsavedTextEdits = keyDraft.isNotBlank() ||
        normalizedBaseDraft != DeepSeekEndpointPolicy.normalize(config.baseUrl) ||
        normalizedModelDraft != config.model.trim().ifBlank { DEFAULT_DEEPSEEK_MODEL }
    LaunchedEffect(hasUnsavedTextEdits) { onDirtyChanged(hasUnsavedTextEdits) }
    val keyReady = config.hasKey && config.urlValid && config.bindingValid

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionTitle("模型与数据（DeepSeek）")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(if (keyReady) palette.success else palette.warning),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = when {
                    !config.urlValid ->
                        "已保存的 Base URL 不合法（仅支持 https 且不能含账号、查询参数或片段），不会发起网络请求"
                    config.hasKey && !config.bindingValid ->
                        "已保存的 API Key 与当前 Base URL 绑定失效，请重新填写 Key 并保存"
                    config.hasKey -> "已保存 ${config.maskedKey ?: "sk-****"}（更换服务地址会锁定旧会话）"
                    else -> "未配置 API Key，当前自动回落离线模拟"
                },
                style = XiaoDType.meta,
                color = palette.textSecondary,
                modifier = Modifier.weight(1f),
            )
        }

        ConfigTextField(
            label = "API Key",
            value = keyDraft,
            placeholder = config.maskedKey?.let { "留空保持 $it" } ?: "粘贴 sk-...（仅 Keystore 加密保存）",
            password = true,
            onValueChange = { keyDraft = it },
        )
        ConfigTextField(
            label = "Base URL",
            value = baseUrlDraft,
            placeholder = "https://api.deepseek.com",
            onValueChange = { baseUrlDraft = it },
        )
        ConfigTextField(
            label = "Model",
            value = modelDraft,
            placeholder = "deepseek-chat",
            onValueChange = { modelDraft = it },
        )

        SettingSwitchRow(
            title = "离线模拟模式",
            subtitle = "开启后立即生效，不访问真实 API，改走离线模拟执行",
            checked = config.offlineMode,
            onCheckedChange = { enabled ->
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
                onToggleOfflineMode(enabled)
            },
        )
        SettingSwitchRow(
            title = "允许跨任务引用非离线摘要",
            subtitle = "默认关闭；开启后也绝不向模型暴露离线任务或其它任务正文",
            checked = config.allowCrossTaskContext,
            onCheckedChange = { enabled ->
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
                onToggleCrossTaskContext(enabled)
            },
        )

        if (hasUnsavedTextEdits) {
            Text(
                text = "有未保存的 Key / 地址 / 模型修改，请先点下方「保存配置」生效。",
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
                        keyDraft.trim().takeIf { it.isNotBlank() },
                        baseUrlDraft.trim(),
                        modelDraft.trim(),
                        config.offlineMode,
                    )
                    if (saved) {
                        keyDraft = ""
                        baseUrlDraft = DeepSeekEndpointPolicy.normalize(baseUrlDraft)
                        modelDraft = modelDraft.trim().ifBlank { DEFAULT_DEEPSEEK_MODEL }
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
                Text("保存配置", style = XiaoDType.button, textAlign = TextAlign.Center)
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
                    text = if (testState.testing) "正在请求 DeepSeek…" else "测试连通性（使用已保存配置）",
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
                text = "连接成功 · ${testState.latencyMs}ms · ${testState.message}",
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

/**
 * V2.2 极简黑白灰分段选择胶囊（0 无限动画、0 彩色边框、热区 ≥48dp，长标签最多两行完整可读）。
 */
@Composable
private fun VisionOptionSegmentedRow(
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
private fun VisionStreamAuthControls(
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
private fun CuaVisionSettingsSection(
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

@Composable
private fun ConfigTextField(
    label: String,
    value: String,
    placeholder: String,
    password: Boolean = false,
    onValueChange: (String) -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var revealPassword by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(
            text = label,
            style = XiaoDType.meta,
            color = palette.textSecondary,
        )
        Surface(
            shape = RoundedCornerShape(XiaoDRadius.sm),
            color = palette.surfaceSoft,
            border = if (focused) BorderStroke(1.dp, palette.textPrimary) else null,
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = if (password) 4.dp else 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    singleLine = true,
                    textStyle = XiaoDType.helper.copy(color = palette.textPrimary),
                    cursorBrush = SolidColor(palette.textPrimary),
                    keyboardOptions = if (password) {
                        KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done)
                    } else {
                        KeyboardOptions(imeAction = ImeAction.Done)
                    },
                    keyboardActions = KeyboardActions(
                        onDone = {
                            focusManager.clearFocus(force = true)
                            keyboardController?.hide()
                        },
                    ),
                    visualTransformation = if (password && !revealPassword) {
                        PasswordVisualTransformation()
                    } else {
                        VisualTransformation.None
                    },
                    decorationBox = { innerTextField ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = XiaoDHitTarget.standard)
                                .padding(vertical = 12.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            if (value.isEmpty()) {
                                Text(
                                    text = placeholder,
                                    style = XiaoDType.helper,
                                    color = palette.textMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            innerTextField()
                        }
                    },
                    modifier = Modifier
                        .weight(1f)
                        .onFocusChanged { focused = it.isFocused },
                )
                if (password) {
                    Spacer(modifier = Modifier.width(4.dp))
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minWidth = XiaoDHitTarget.standard, minHeight = XiaoDHitTarget.standard)
                            .clip(RoundedCornerShape(XiaoDRadius.xs))
                            .clickable(role = Role.Button) { revealPassword = !revealPassword }
                            .semantics(mergeDescendants = true) {
                                contentDescription = if (revealPassword) "隐藏密码" else "显示密码"
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (revealPassword) "隐藏" else "显示",
                            style = XiaoDType.meta,
                            color = palette.textPrimary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionRow(
    title: String,
    subtitle: String,
    granted: Boolean,
    buttonLabel: String,
    onClick: () -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    val statusColor = if (granted) palette.success else palette.warning
    Surface(
        shape = RoundedCornerShape(XiaoDRadius.code),
        color = palette.surfaceSoft,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier.size(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (granted) {
                    CheckGlyph(tint = statusColor, size = 16.dp)
                } else {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(statusColor),
                    )
                }
            }
            Spacer(modifier = Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = XiaoDType.listItem, color = palette.textPrimary)
                Text(subtitle, style = XiaoDType.meta, color = palette.textSecondary)
            }
            Spacer(modifier = Modifier.width(6.dp))
            TextButton(
                onClick = onClick,
                modifier = Modifier.defaultMinSize(minHeight = XiaoDHitTarget.standard),
            ) {
                Text(
                    text = buttonLabel,
                    style = XiaoDType.helper,
                    fontWeight = FontWeight.Medium,
                    color = if (granted) palette.textSecondary else statusColor,
                )
            }
        }
    }
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(XiaoDRadius.sm))
            .toggleable(
                value = checked,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .defaultMinSize(minHeight = XiaoDHitTarget.standard)
            .padding(horizontal = 2.dp, vertical = 6.dp)
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = XiaoDType.listItem, color = palette.textPrimary)
            Text(subtitle, style = XiaoDType.meta, color = palette.textSecondary)
        }
        Spacer(modifier = Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = null,
            colors = SwitchDefaults.colors(
                checkedThumbColor = palette.onActionPrimary,
                checkedTrackColor = palette.actionPrimary,
                uncheckedThumbColor = palette.textSecondary,
                uncheckedTrackColor = palette.surfacePressed,
                uncheckedBorderColor = Color.Transparent,
            ),
        )
    }
}

@Composable
private fun SubDrawerBackButton(onBack: () -> Unit) {
    val palette = LocalXiaoDPalette.current
    val press = rememberPressSource()
    val backDesc = stringResource(R.string.cd_navigate_back)
    Box(
        modifier = Modifier
            .size(XiaoDHitTarget.standard)
            .clip(CircleShape)
            .clickable(
                interactionSource = press,
                indication = null,
                role = Role.Button,
                onClick = onBack,
            )
            .pressScale(press)
            .semantics(mergeDescendants = true) { contentDescription = backDesc },
        contentAlignment = Alignment.Center,
    ) {
        BackGlyph(tint = palette.textPrimary, size = 20.dp)
    }
}

/**
 * UI V2.0 实验室抽屉：彩色 LabChip 改为分组操作行，始终保留仅测试任务隔离提示与禁用条件。
 */
@Composable
fun LabDrawerContent(
    snapshot: TaskSnapshot,
    onDemoAction: (DemoAction) -> Unit,
    onClose: () -> Unit,
    onBack: (() -> Unit)? = null,
) {
    val palette = LocalXiaoDPalette.current
    val isTestActive = snapshot.isTestTask && snapshot.phase.isActive
    val canAdvanceTest = snapshot.isTestTask && (
        snapshot.phase == TaskPhase.CREATED ||
            snapshot.phase == TaskPhase.PLANNING ||
            snapshot.phase == TaskPhase.RUNNING_BACKGROUND
        )
    val canResolveTestTerminal = snapshot.isTestTask && snapshot.phase.isActive

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding(),
    ) {
        DrawerHeaderBar(
            title = "实验室",
            subtitle = "严格隔离，仅可作用于测试任务",
            subtitleColor = palette.warning,
            onBack = onBack,
            onDone = onClose,
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(XiaoDRadius.code),
                color = palette.surfaceSoft,
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
            ) {
                Text(
                    text = if (snapshot.isTestTask) {
                        "当前任务「${snapshot.title}」为测试任务（isTestTask=true），可使用下列联调操作。"
                    } else if (snapshot.isIdle) {
                        "当前为空闲态，请先点击下方测试任务启动入口。"
                    } else {
                        "当前任务为普通用户会话（isTestTask=false），强杀与手工状态改写已自动拦截。"
                    },
                    style = XiaoDType.meta,
                    color = palette.textSecondary,
                    modifier = Modifier.padding(14.dp),
                )
            }

            SectionTitle("测试任务入口")
            LabActionGroup {
                LabActionRow(
                    label = "启动测试：回妈妈（单动作）",
                    enabled = true,
                    onClick = {
                        onDemoAction(DemoAction.START_TEST_SINGLE)
                        onClose()
                    },
                )
                HorizontalDivider(color = palette.hairline)
                LabActionRow(
                    label = "启动测试：甲/乙双动作",
                    enabled = true,
                    onClick = {
                        onDemoAction(DemoAction.START_TEST_TWO_ACTIONS)
                        onClose()
                    },
                )
                HorizontalDivider(color = palette.hairline)
                LabActionRow(
                    label = "模拟唤醒在听",
                    enabled = true,
                    onClick = { onDemoAction(DemoAction.WAKE) },
                )
                HorizontalDivider(color = palette.hairline)
                LabActionRow(
                    label = "压缩上下文实测",
                    enabled = true,
                    onClick = {
                        onDemoAction(DemoAction.COMPACT_CONTEXT)
                        onClose()
                    },
                )
            }

            SectionTitle("测试态控制（仅测试任务可用）")
            LabActionGroup {
                LabActionRow(
                    label = "推进一步",
                    enabled = canAdvanceTest,
                    onClick = { onDemoAction(DemoAction.ADVANCE) },
                )
                HorizontalDivider(color = palette.hairline)
                LabActionRow(
                    label = "请求待确认",
                    enabled = canAdvanceTest,
                    onClick = { onDemoAction(DemoAction.REQUEST_CONFIRM) },
                )
                HorizontalDivider(color = palette.hairline)
                LabActionRow(
                    label = "模拟强杀中断",
                    enabled = snapshot.isTestTask && snapshot.needsConfirmation,
                    destructive = true,
                    onClick = { onDemoAction(DemoAction.SIMULATE_INTERRUPT) },
                )
                HorizontalDivider(color = palette.hairline)
                LabActionRow(
                    label = "标记完成",
                    enabled = canResolveTestTerminal,
                    onClick = { onDemoAction(DemoAction.COMPLETE) },
                )
                HorizontalDivider(color = palette.hairline)
                LabActionRow(
                    label = "标记失败",
                    enabled = canResolveTestTerminal,
                    destructive = true,
                    onClick = { onDemoAction(DemoAction.FAIL) },
                )
                HorizontalDivider(color = palette.hairline)
                LabActionRow(
                    label = "取消当前测试",
                    enabled = isTestActive,
                    destructive = true,
                    onClick = { onDemoAction(DemoAction.CANCEL) },
                )
                HorizontalDivider(color = palette.hairline)
                LabActionRow(
                    label = "重置首页视图",
                    enabled = true,
                    onClick = {
                        onDemoAction(DemoAction.RESET)
                        onClose()
                    },
                )
            }
        }
    }
}

@Composable
private fun LabActionGroup(content: @Composable () -> Unit) {
    val palette = LocalXiaoDPalette.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(XiaoDRadius.code),
        color = palette.surfaceSoft,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            content()
        }
    }
}

@Composable
private fun LabActionRow(
    label: String,
    enabled: Boolean,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    val contentAlpha by animateFloatAsState(
        targetValue = if (enabled) 1f else 0.42f,
        animationSpec = XiaoDMotion.state,
        label = "labRowAlpha",
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = XiaoDHitTarget.standard)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp)
            .graphicsLayer { alpha = contentAlpha },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = XiaoDType.listItem,
            color = if (destructive && enabled) palette.danger else palette.textPrimary,
            modifier = Modifier.weight(1f),
        )
        ArrowRightGlyph(tint = palette.textMuted, size = 16.dp)
    }
}

/**
 * UI V2.0 扁平原生侧栏（严格按 ChatGPT 移动端层级）：
 * - 顶部：48dp 搜索框 + 单枚新建对话图标
 * - 工具区：缓存与用量、执行轨迹、实验室、手机操控（预留禁用行，显示「未开放」）
 * - 历史区：进行中、今天、7 天内、更早（选中行仅用 12dp 圆角 selectedSurface，无竖条）
 * - 测试区：联调测试记录折叠入口
 * - 底部：56dp 设置入口（保留小 D 品牌头像）
 */
@Composable
fun ConversationSidebarContent(
    history: List<TaskRecord>,
    currentTaskId: String?,
    onSelectTask: (String) -> Unit,
    onNewChat: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    usageSummaryLabel: String? = null,
    eventCount: Int = 0,
    voiceStandbyOn: Boolean = false,
    onOpenUsage: (() -> Unit)? = null,
    onOpenTimeline: (() -> Unit)? = null,
    onOpenLab: (() -> Unit)? = null,
    onOpenPhoneControl: (() -> Unit)? = null,
    phoneControlMeta: String = "未开放",
) {
    val palette = LocalXiaoDPalette.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var searchQuery by remember { mutableStateOf("") }
    var showTestTasks by remember { mutableStateOf(false) }

    val cleanQuery = searchQuery.trim()
    val normalTasks = remember(history) { history.filter { !it.isTestTask } }
    val testTasks = remember(history) { history.filter { it.isTestTask } }
    val groupedNormal = remember(normalTasks) { groupTasksByRecency(normalTasks) }
    val filteredSearch = remember(history, cleanQuery) {
        if (cleanQuery.isBlank()) {
            emptyList()
        } else {
            history.filter {
                it.title.contains(cleanQuery, ignoreCase = true) ||
                    it.prompt.contains(cleanQuery, ignoreCase = true)
            }
        }
    }

    fun dismissSidebarIme() {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
    }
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
    val newChatDesc = stringResource(R.string.cd_new_chat)
    val clearSearchDesc = stringResource(R.string.cd_clear_search)

    Surface(
        modifier = modifier.fillMaxHeight(),
        color = palette.surface,
        contentColor = palette.textPrimary,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
        ) {
            // 顶部：48dp 搜索胶囊 + 新建对话图标
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = XiaoDHitTarget.standard),
                    shape = RoundedCornerShape(XiaoDRadius.pill),
                    // UI-P2-11：浅色侧栏底色为纯白，搜索框用 surfaceSoft (#F4F4F4) 避免白底白框不可见；深色用 surfaceElevated。
                    color = if (palette.isDark) palette.surfaceElevated else palette.surfaceSoft,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 14.dp, end = if (searchQuery.isNotEmpty()) 4.dp else 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SearchMagnifierGlyph(tint = palette.textMuted, size = 18.dp)
                        Spacer(modifier = Modifier.width(10.dp))
                        BasicTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            singleLine = true,
                            textStyle = XiaoDType.listItem.copy(color = palette.textPrimary),
                            cursorBrush = SolidColor(palette.textPrimary),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { dismissSidebarIme() }),
                            decorationBox = { innerTextField ->
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .defaultMinSize(minHeight = XiaoDHitTarget.standard),
                                    contentAlignment = Alignment.CenterStart,
                                ) {
                                    if (searchQuery.isEmpty()) {
                                        Text(
                                            text = "搜索",
                                            style = XiaoDType.listItem,
                                            color = palette.textMuted,
                                            maxLines = 1,
                                        )
                                    }
                                    innerTextField()
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                        if (searchQuery.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .size(XiaoDHitTarget.standard)
                                    .clip(CircleShape)
                                    .clickable(role = Role.Button) { searchQuery = "" }
                                    .semantics(mergeDescendants = true) {
                                        contentDescription = clearSearchDesc
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                CloseGlyph(tint = palette.textMuted, size = 16.dp)
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.width(4.dp))

                val newChatPress = rememberPressSource()
                Box(
                    modifier = Modifier
                        .size(XiaoDHitTarget.standard)
                        .clip(CircleShape)
                        .clickable(
                            interactionSource = newChatPress,
                            indication = null,
                            role = Role.Button,
                        ) {
                            dismissSidebarIme()
                            onNewChat()
                        }
                        .pressScale(newChatPress)
                        .semantics(mergeDescendants = true) { contentDescription = newChatDesc },
                    contentAlignment = Alignment.Center,
                ) {
                    EditComposeGlyph(tint = palette.textPrimary, size = 22.dp)
                }
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .nestedScroll(clearFocusOnDrag)
                    .padding(horizontal = 10.dp),
            ) {
                if (cleanQuery.isNotBlank()) {
                    if (filteredSearch.isEmpty()) {
                        item(key = "empty_search") { SidebarEmptyMessage("没有匹配的会话") }
                    } else {
                        item(key = "search_header") { SidebarSectionHeader("搜索结果 (${filteredSearch.size})") }
                        items(filteredSearch, key = { it.id }) { task ->
                            ConversationSidebarRow(
                                task = task,
                                selected = task.id == currentTaskId,
                                statusColor = historyPhaseColor(task.phase, palette),
                                onClick = {
                                    dismissSidebarIme()
                                    onSelectTask(task.id)
                                },
                            )
                        }
                    }
                } else {
                    // 工具区（扁平单色线性图标行 + 预留手机操控禁用行）
                    if (onOpenUsage != null || onOpenTimeline != null || onOpenLab != null) {
                        item(key = "tools_section") {
                            Column(
                                modifier = Modifier.padding(top = 4.dp, bottom = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                if (onOpenUsage != null) {
                                    SidebarToolRow(
                                        title = "缓存与用量",
                                        meta = usageSummaryLabel,
                                        glyph = { tint -> ChartGlyph(tint = tint, size = 20.dp) },
                                        onClick = {
                                            dismissSidebarIme()
                                            onOpenUsage()
                                        },
                                    )
                                }
                                if (onOpenTimeline != null) {
                                    SidebarToolRow(
                                        title = "执行轨迹",
                                        meta = if (eventCount > 0) "$eventCount" else null,
                                        glyph = { tint -> HistoryGlyph(tint = tint, size = 20.dp) },
                                        onClick = {
                                            dismissSidebarIme()
                                            onOpenTimeline()
                                        },
                                    )
                                }
                                if (onOpenLab != null) {
                                    SidebarToolRow(
                                        title = "实验室",
                                        meta = "测试",
                                        glyph = { tint -> FlaskGlyph(tint = tint, size = 20.dp) },
                                        onClick = {
                                            dismissSidebarIme()
                                            onOpenLab()
                                        },
                                    )
                                }
                                // Step 3.2 手机操控入口：打开统一的极简黑白灰「手机操控」抽屉面板
                                if (onOpenPhoneControl != null) {
                                    SidebarToolRow(
                                        title = "手机操控",
                                        meta = phoneControlMeta,
                                        glyph = { tint -> PhoneControlGlyph(tint = tint, size = 20.dp) },
                                        onClick = {
                                            dismissSidebarIme()
                                            onOpenPhoneControl()
                                        },
                                    )
                                }
                            }
                        }
                    }

                    if (normalTasks.isEmpty() && testTasks.isEmpty()) {
                        item(key = "empty_history") {
                            SidebarEmptyMessage("还没有历史对话")
                        }
                    } else {
                        groupedNormal.forEach { (groupTitle, tasksInGroup) ->
                            item(key = "group_$groupTitle") { SidebarSectionHeader(groupTitle) }
                            items(tasksInGroup, key = { it.id }) { task ->
                                ConversationSidebarRow(
                                    task = task,
                                    selected = task.id == currentTaskId,
                                    statusColor = historyPhaseColor(task.phase, palette),
                                    onClick = {
                                        dismissSidebarIme()
                                        onSelectTask(task.id)
                                    },
                                )
                            }
                        }
                        if (testTasks.isNotEmpty()) {
                            item(key = "test_section") {
                                Column(modifier = Modifier.padding(top = 8.dp)) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .defaultMinSize(minHeight = XiaoDHitTarget.standard)
                                            .clip(RoundedCornerShape(XiaoDRadius.sm))
                                            .clickable(role = Role.Button) { showTestTasks = !showTestTasks }
                                            .padding(horizontal = 12.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = "联调测试记录 (${testTasks.size})",
                                            style = XiaoDType.meta,
                                            color = palette.textMuted,
                                        )
                                        ChevronGlyph(
                                            tint = palette.textMuted,
                                            expanded = showTestTasks,
                                            size = 16.dp,
                                        )
                                    }
                                    AnimatedVisibility(
                                        visible = showTestTasks,
                                        enter = fadeIn(XiaoDMotion.enter) + expandVertically(XiaoDMotion.enterSize),
                                        exit = fadeOut(XiaoDMotion.exit) + shrinkVertically(XiaoDMotion.exitSize),
                                    ) {
                                        Column {
                                            testTasks.forEach { task ->
                                                ConversationSidebarRow(
                                                    task = task,
                                                    selected = task.id == currentTaskId,
                                                    statusColor = historyPhaseColor(task.phase, palette),
                                                    onClick = {
                                                        dismissSidebarIme()
                                                        onSelectTask(task.id)
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            HorizontalDivider(color = palette.hairline)

            // 底部：56dp 独立设置入口（保留小 D 品牌头像）
            val settingsPress = rememberPressSource()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .clickable(
                        interactionSource = settingsPress,
                        indication = null,
                        role = Role.Button,
                    ) {
                        dismissSidebarIme()
                        onOpenSettings()
                    }
                    .pressScale(settingsPress)
                    .padding(horizontal = 18.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DewdropAvatarBadge(size = 28.dp)
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.app_name),
                        style = XiaoDType.listItem,
                        fontWeight = FontWeight.Medium,
                        color = palette.textPrimary,
                        maxLines = 1,
                    )
                    if (voiceStandbyOn) {
                        Text(
                            text = "语音待命已开启",
                            style = XiaoDType.meta,
                            color = palette.textMuted,
                            maxLines = 1,
                        )
                    }
                }
                SettingsGearIcon(tint = palette.textSecondary, size = 20.dp)
            }
        }
    }
}

@Composable
private fun SidebarToolRow(
    title: String,
    meta: String?,
    glyph: @Composable (Color) -> Unit,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    val palette = LocalXiaoDPalette.current
    val press = rememberPressSource()
    val iconColor = if (enabled) palette.textSecondary else palette.textMuted.copy(alpha = 0.65f)
    val titleColor = if (enabled) palette.textPrimary else palette.textMuted
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = XiaoDHitTarget.standard)
            .clip(RoundedCornerShape(XiaoDRadius.sm))
            .clickable(
                enabled = enabled,
                interactionSource = press,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .pressScale(press, enabled = enabled)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        glyph(iconColor)
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = title,
            style = XiaoDType.listItem,
            color = titleColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (!meta.isNullOrBlank()) {
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = meta,
                style = XiaoDType.metaNumeric,
                color = palette.textMuted,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun SidebarSectionHeader(title: String) {
    val palette = LocalXiaoDPalette.current
    Text(
        text = title,
        style = XiaoDType.meta,
        color = palette.textMuted,
        modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 14.dp, bottom = 6.dp),
    )
}

@Composable
private fun SidebarEmptyMessage(message: String) {
    val palette = LocalXiaoDPalette.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = message,
            style = XiaoDType.helper,
            color = palette.textMuted,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun ConversationSidebarRow(
    task: TaskRecord,
    selected: Boolean,
    statusColor: Color,
    onClick: () -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    val title = remember(task.id, task.prompt, task.title) { displayConversationTitle(task) }
    val showStatusDot = !task.phase.isTerminal
    val press = rememberPressSource()
    Surface(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .pressScale(press),
        interactionSource = press,
        shape = RoundedCornerShape(XiaoDRadius.sm),
        color = if (selected) palette.selectedSurface else Color.Transparent,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = XiaoDHitTarget.standard)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showStatusDot) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(statusColor),
                )
                Spacer(modifier = Modifier.width(8.dp))
            }
            Text(
                text = title,
                style = XiaoDType.listItem.copy(
                    fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                ),
                color = palette.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (task.phase == TaskPhase.WAITING_CONFIRMATION || task.phase == TaskPhase.INTERRUPTED_VERIFYING) {
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = task.phase.shortLabel,
                    style = XiaoDType.meta,
                    color = statusColor,
                    maxLines = 1,
                )
            }
        }
    }
}

private fun displayConversationTitle(task: TaskRecord): String {
    val raw = task.prompt
        .trim()
        .lineSequence()
        .firstOrNull()
        ?.removePrefix("【测试任务】")
        ?.trim()
    return raw?.takeIf { it.isNotBlank() } ?: task.title
}

private fun groupTasksByRecency(tasks: List<TaskRecord>): List<Pair<String, List<TaskRecord>>> {
    if (tasks.isEmpty()) return emptyList()
    val now = java.util.Calendar.getInstance()
    val todayYear = now.get(java.util.Calendar.YEAR)
    val todayDay = now.get(java.util.Calendar.DAY_OF_YEAR)
    val weekCutoff = System.currentTimeMillis() - 7L * 24L * 60L * 60L * 1000L

    val active = mutableListOf<TaskRecord>()
    val today = mutableListOf<TaskRecord>()
    val week = mutableListOf<TaskRecord>()
    val earlier = mutableListOf<TaskRecord>()

    tasks.forEach { task ->
        if (!task.phase.isTerminal) {
            active.add(task)
        } else {
            val cal = java.util.Calendar.getInstance().apply { timeInMillis = task.updatedAt }
            val isToday = cal.get(java.util.Calendar.YEAR) == todayYear &&
                cal.get(java.util.Calendar.DAY_OF_YEAR) == todayDay
            when {
                isToday -> today.add(task)
                task.updatedAt >= weekCutoff -> week.add(task)
                else -> earlier.add(task)
            }
        }
    }
    return buildList {
        if (active.isNotEmpty()) add("进行中" to active)
        if (today.isNotEmpty()) add("今天" to today)
        if (week.isNotEmpty()) add("7 天内" to week)
        if (earlier.isNotEmpty()) add("更早" to earlier)
    }
}

/**
 * UI V2.0 执行轨迹抽屉：取消事件独立卡片，改为时间列 + 状态点 + 事件正文的连续列表。
 */
@Composable
fun TimelineDrawerContent(
    events: List<TimelineEvent>,
    onClose: () -> Unit,
    onBack: (() -> Unit)? = null,
) {
    val palette = LocalXiaoDPalette.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding(),
    ) {
        DrawerHeaderBar(
            title = "执行轨迹",
            subtitle = "状态变更、幂等拦截与中断恢复全记录（${events.size} 条）",
            onBack = onBack,
            onDone = onClose,
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
        ) {
            if (events.isEmpty()) {
                Text(
                    text = "暂无轨迹记录。",
                    style = XiaoDType.helper,
                    color = palette.textMuted,
                    modifier = Modifier.padding(vertical = 16.dp),
                )
            } else {
                val visibleEvents = events.take(80)
                visibleEvents.forEachIndexed { idx, event ->
                    val dotColor = historyPhaseColor(event.phase, palette)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Text(
                            text = formatTime(event.at),
                            style = XiaoDType.metaNumeric,
                            color = palette.textMuted,
                            modifier = Modifier.width(64.dp),
                        )
                        Box(
                            modifier = Modifier
                                .padding(top = 6.dp)
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(dotColor),
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = event.message,
                            style = XiaoDType.helper,
                            color = palette.textPrimary,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (idx < visibleEvents.lastIndex) {
                        HorizontalDivider(color = palette.hairline)
                    }
                }
            }
        }
    }
}

/**
 * UI V2.0 缓存与用量抽屉：取消三张彩色指标卡，改为同一行数字摘要 + 扁平明细列表。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UsageDrawerContent(
    records: List<LlmUsageRecord>,
    onClose: () -> Unit,
    onBack: (() -> Unit)? = null,
) {
    val palette = LocalXiaoDPalette.current
    val clipboard = LocalClipboard.current
    val clipboardScope = rememberCoroutineScope()
    val totals = remember(records) { UsageSummary.totals(records) }
    val stats = remember(records) { UsageSummary.stageStats(records) }
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(2500)
            copied = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding(),
    ) {
        DrawerHeaderBar(
            title = "缓存与用量",
            subtitle = "DeepSeek KV Cache 分阶段实测证据",
            onBack = onBack,
            onDone = onClose,
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 同一行数字摘要（无彩色描边卡）
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(XiaoDRadius.code),
                color = palette.surfaceSoft,
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    UsageSummaryMetric(
                        label = "有效调用",
                        value = "${totals.calls}",
                        modifier = Modifier.weight(1f),
                    )
                    UsageSummaryMetric(
                        label = "整体命中率",
                        value = UsageSummary.percent(totals.hitRate),
                        valueColor = if (totals.calls > 0) palette.success else palette.textPrimary,
                        modifier = Modifier.weight(1f),
                    )
                    UsageSummaryMetric(
                        label = "hit / miss",
                        value = "${totals.hitTokens}/${totals.missTokens}",
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            SectionTitle("分阶段对比")
            Column {
                stats.forEachIndexed { idx, stat ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = stat.stage.label,
                            style = XiaoDType.helper,
                            fontWeight = FontWeight.Medium,
                            color = palette.textPrimary,
                        )
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = "hit ${stat.hitTokens} / miss ${stat.missTokens}",
                                style = XiaoDType.metaNumeric,
                                color = palette.textMuted,
                            )
                            Text(
                                text = "${stat.calls} 次",
                                style = XiaoDType.metaNumeric,
                                color = palette.textPrimary,
                            )
                            Text(
                                text = UsageSummary.percent(stat.hitRate),
                                style = XiaoDType.metaNumeric,
                                color = if (stat.cacheTotal == 0) palette.textMuted else palette.success,
                            )
                            Text(
                                text = "${stat.averageLatencyMs}ms",
                                style = XiaoDType.metaNumeric,
                                color = palette.textMuted,
                            )
                        }
                    }
                    if (idx < stats.lastIndex) {
                        HorizontalDivider(color = palette.hairline)
                    }
                }
            }

            SectionTitle("请求明细")
            if (records.isEmpty()) {
                Text(
                    text = "还没有真实调用记录。配置 DeepSeek Key 并运行对话后会写入明细。",
                    style = XiaoDType.helper,
                    color = palette.textSecondary,
                )
            } else {
                val visibleRecords = records.take(40)
                Column {
                    visibleRecords.forEachIndexed { idx, record ->
                        UsageRecordRow(record)
                        if (idx < visibleRecords.lastIndex) {
                            HorizontalDivider(color = palette.hairline)
                        }
                    }
                }
            }

            Button(
                onClick = {
                    clipboardScope.launch {
                        runCatching {
                            clipboard.setClipEntry(
                                ClipEntry(
                                    ClipData.newPlainText(
                                        "usage_summary",
                                        UsageSummary.markdown(records, System.currentTimeMillis()),
                                    ),
                                ),
                            )
                        }.onSuccess {
                            copied = true
                        }
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = XiaoDHitTarget.standard),
                shape = RoundedCornerShape(XiaoDRadius.action),
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.actionPrimary,
                    contentColor = palette.onActionPrimary,
                ),
            ) {
                Text(
                    text = if (copied) "已复制 Markdown 摘要" else "复制 Markdown 摘要（不含 Key）",
                    style = XiaoDType.button,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun UsageSummaryMetric(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color? = null,
) {
    val palette = LocalXiaoDPalette.current
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = label,
            style = XiaoDType.meta,
            color = palette.textMuted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = value,
            style = XiaoDType.cardTitle.copy(
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                fontFeatureSettings = "tnum",
            ),
            color = valueColor ?: palette.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun UsageRecordRow(record: LlmUsageRecord) {
    val palette = LocalXiaoDPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "${record.stage.label} · round ${record.roundIndex}",
                style = XiaoDType.helper,
                color = palette.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${record.taskId?.takeLast(10) ?: "connectivity"} · ${record.model} · ${formatDateTime(record.createdAt)}",
                style = XiaoDType.metaNumeric,
                color = palette.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(modifier = Modifier.width(10.dp))
        Column(horizontalAlignment = Alignment.End) {
            Text(
                text = "hit ${record.cacheHitTokens} / miss ${record.cacheMissTokens}",
                style = XiaoDType.metaNumeric,
                color = palette.textSecondary,
                maxLines = 1,
            )
            Text(
                text = "prompt ${record.promptTokens} · ${record.latencyMs}ms",
                style = XiaoDType.metaNumeric,
                color = palette.textMuted,
                maxLines = 1,
            )
        }
    }
}

/**
 * Step 3.2「手机操控」抽屉面板（极简黑白灰，遵循 UI V2.1）。
 *
 * 默认模式强制 [ExecutionMode.DRY_RUN]；切入 LIVE 必须由用户显式操作并展示醒目警示文案。
 * 快照摘要只展示脱敏后的结构信息，严禁回显原始敏感文字。
 */
@Composable
fun PhoneControlDrawerContent(
    state: CuaPhoneControlUiState,
    onClose: () -> Unit,
    onBack: (() -> Unit)? = null,
    onOpenAccessibilitySettings: () -> Unit = {},
    onOpenAppInfoSettings: () -> Unit = {},
    onSetMode: (ExecutionMode) -> Unit = {},
    onEmergencyStop: () -> Unit = {},
    onObservePage: () -> Unit = {},
    onEastmoneyRead: () -> Unit = {},
    onRefreshAppIndex: () -> Unit = {},
    onChangeCuaVisionChannel: (CuaVisionCaptureChannel) -> Unit = {},
    onRequestStreamAuthorization: () -> Unit = {},
    onStopStream: () -> Unit = {},
) {
    val palette = LocalXiaoDPalette.current
    val isLive = state.mode == ExecutionMode.LIVE

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding(),
    ) {
        DrawerHeaderBar(
            title = "手机操控",
            subtitle = state.statusLabel,
            onBack = onBack,
            onDone = onClose,
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // ① 无障碍服务状态 + 跳转入口
            SectionTitle("无障碍服务")
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(XiaoDRadius.code),
                color = palette.surfaceSoft,
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
            ) {
                Text(
                    text = state.statusLabel,
                    style = XiaoDType.meta,
                    color = palette.textSecondary,
                    modifier = Modifier.padding(14.dp),
                )
            }
            TextButton(
                onClick = onOpenAccessibilitySettings,
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = XiaoDHitTarget.standard),
            ) {
                Text("打开无障碍设置", style = XiaoDType.button, color = palette.textPrimary)
            }
            Text(
                text = "小米 HyperOS 侧载安装首次开启若开关置灰：请先点「打开应用信息」→ 右上角 ⋮ → 允许受限设置 → 返回无障碍列表开启「小 D」。",
                style = XiaoDType.helper,
                color = palette.textMuted,
            )
            TextButton(
                onClick = onOpenAppInfoSettings,
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = XiaoDHitTarget.standard),
            ) {
                Text("打开应用信息", style = XiaoDType.button, color = palette.textPrimary)
            }

            // ①b 跨机型本机应用索引与「获取应用列表」权限引导
            SectionTitle("本机应用索引")
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(XiaoDRadius.code),
                color = palette.surfaceSoft,
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = state.appIndexLabel,
                        style = XiaoDType.helper,
                        color = palette.textPrimary,
                    )
                    if (state.showAppIndexPermissionHint) {
                        Text(
                            text = state.appIndexPermissionHint,
                            style = XiaoDType.meta,
                            color = palette.textSecondary,
                        )
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(
                    onClick = onRefreshAppIndex,
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = XiaoDHitTarget.standard),
                ) {
                    Text("刷新应用索引", style = XiaoDType.button, color = palette.textPrimary)
                }
                if (state.showAppIndexPermissionHint) {
                    TextButton(
                        onClick = onOpenAppInfoSettings,
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = XiaoDHitTarget.standard),
                    ) {
                        Text("去权限管理", style = XiaoDType.button, color = palette.textPrimary)
                    }
                }
            }

            // ② 干跑 / 实操 分段胶囊切换（UI-P1-5：运行中锁定切换，无障碍未连接禁入实操）
            SectionTitle("执行模式")
            val dryRunEnabled = state.canSwitchMode
            val liveEnabled = state.canSwitchMode && (isLive || state.canEnterLive)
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
                    Surface(
                        onClick = { onSetMode(ExecutionMode.DRY_RUN) },
                        enabled = dryRunEnabled,
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = XiaoDHitTarget.standard),
                        shape = RoundedCornerShape(XiaoDRadius.pill),
                        color = if (!isLive) palette.actionPrimary else Color.Transparent,
                        tonalElevation = 0.dp,
                        shadowElevation = 0.dp,
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (!isLive) "干跑预览（当前）" else "干跑预览",
                                style = XiaoDType.button,
                                color = when {
                                    !isLive -> palette.onActionPrimary
                                    dryRunEnabled -> palette.textSecondary
                                    else -> palette.textMuted
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Surface(
                        onClick = { onSetMode(ExecutionMode.LIVE) },
                        enabled = liveEnabled,
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = XiaoDHitTarget.standard),
                        shape = RoundedCornerShape(XiaoDRadius.pill),
                        color = if (isLive) palette.actionPrimary else Color.Transparent,
                        tonalElevation = 0.dp,
                        shadowElevation = 0.dp,
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (isLive) "实操（当前）" else "实操",
                                style = XiaoDType.button,
                                color = when {
                                    isLive -> palette.onActionPrimary
                                    liveEnabled -> palette.textSecondary
                                    else -> palette.textMuted
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            if (state.running) {
                Text(
                    text = "手机操控执行中，请先点击下方「停止当前操控」后再切换模式。",
                    style = XiaoDType.meta,
                    color = palette.warning,
                )
            } else if (!isLive && !state.canEnterLive) {
                Text(
                    text = "无障碍服务尚未开启或连接，请先开启无障碍权限后再切入实操模式。",
                    style = XiaoDType.meta,
                    color = palette.textMuted,
                )
            }
            if (isLive) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(XiaoDRadius.code),
                    color = palette.surfaceSoft,
                    border = BorderStroke(1.dp, palette.border),
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    Text(
                        text = "仅只读观察与页内滚动/返回自动执行；跨 App、文字输入与外部点击均弹手动确认卡；资金结账、凭据输入及身份核验界面立即停机交还。",
                        style = XiaoDType.helper,
                        color = palette.textPrimary,
                        modifier = Modifier.padding(14.dp),
                    )
                }
            }

            // ②b 画面采集通道最小增量（与设置页同源持久化偏好，高速流授权/停止一键直达）
            SectionTitle("画面采集通道")
            Text(
                text = "说明：高速流仅在本机比对画面变化（200ms 变化检测）、不上传整屏；发给模型的图仍是脱敏后的目标窗口核验截图（干跑开视觉也会外发）。拒绝或停止共享（含通知栏停止按钮）将暂停一切截图外发。",
                style = XiaoDType.meta,
                color = palette.textSecondary,
                modifier = Modifier.padding(bottom = 4.dp),
            )
            VisionOptionSegmentedRow(
                options = listOf(
                    CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW.name to "无障碍窗口（350ms · 免授权窗）",
                    CuaVisionCaptureChannel.MEDIA_PROJECTION_STREAM.name to "高速画面流（200ms · 需系统录屏授权）",
                ),
                selectedKey = state.visionCaptureChannel.name,
                enabled = state.visionEnabled,
                onSelect = { key ->
                    runCatching { CuaVisionCaptureChannel.valueOf(key) }.getOrNull()
                        ?.let(onChangeCuaVisionChannel)
                },
            )
            if (VisionStreamUiPolicy.shouldShowCard(
                    state.visionCaptureChannel,
                    sessionActive = state.streamSessionActive || state.streamRunning,
                    imageEgressBlocked = state.streamImageEgressBlocked,
                )
            ) {
                VisionStreamAuthControls(
                    streamRunning = state.streamRunning,
                    streamSessionActive = state.streamSessionActive || state.streamRunning,
                    imageEgressBlocked = state.streamImageEgressBlocked,
                    streamStatusMessage = state.streamStatusMessage,
                    authEnabled = state.visionEnabled,
                    onRequestStreamAuthorization = onRequestStreamAuthorization,
                    onStopStream = onStopStream,
                    onRecoverWindowVision = { onChangeCuaVisionChannel(CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW) },
                )
            }

            // ③ 最近一次脱敏快照摘要
            SectionTitle("最近一次脱敏快照")
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(XiaoDRadius.code),
                color = palette.surfaceSoft,
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
            ) {
                Text(
                    text = state.lastSnapshotSummary.ifBlank { "尚无采样" },
                    style = XiaoDType.metaNumeric,
                    color = palette.textSecondary,
                    modifier = Modifier.padding(14.dp),
                )
            }

            // ④ 常用只读快捷验证入口（UI-P2-8：无障碍未连接或操控运行中置灰禁用）
            SectionTitle("只读快捷验证")
            val shortcutsEnabled = state.canRunReadOnlyShortcuts
            TextButton(
                onClick = onObservePage,
                enabled = shortcutsEnabled,
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = XiaoDHitTarget.standard),
            ) {
                Text(
                    text = "观察当前页面",
                    style = XiaoDType.button,
                    color = if (shortcutsEnabled) palette.textPrimary else palette.textMuted,
                )
            }
            TextButton(
                onClick = onEastmoneyRead,
                enabled = shortcutsEnabled,
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = XiaoDHitTarget.standard),
            ) {
                Text(
                    text = "东方财富今日盈亏只读核对",
                    style = XiaoDType.button,
                    color = if (shortcutsEnabled) palette.textPrimary else palette.textMuted,
                )
            }
            if (!shortcutsEnabled) {
                Text(
                    text = if (state.running) "操控执行中，请先停止后再发起只读快捷核对。" else "需开启并连接无障碍服务后方可使用只读快捷验证。",
                    style = XiaoDType.meta,
                    color = palette.textMuted,
                )
            }
            if (state.eastmoneyResult.isNotBlank()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(XiaoDRadius.code),
                    color = palette.surfaceSoft,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    Text(
                        text = state.eastmoneyResult,
                        style = XiaoDType.meta,
                        color = palette.textPrimary,
                        modifier = Modifier.padding(14.dp),
                    )
                }
            }
        }

        // UI-P2-8：急停按钮常驻固定于滚动区域之外，操控执行中或实操态随时一触即停，无需滚动寻找。
        HorizontalDivider(color = palette.hairline)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 12.dp),
        ) {
            Button(
                onClick = onEmergencyStop,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = XiaoDHitTarget.standard),
                shape = RoundedCornerShape(XiaoDRadius.pill),
                elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (state.showInlineStrip) palette.dangerSoft else palette.surfaceSoft,
                    contentColor = palette.danger,
                ),
            ) {
                Text(
                    text = if (state.running) "立即停止当前操控" else "停止当前操控",
                    style = XiaoDType.button,
                )
            }
        }
    }
}
