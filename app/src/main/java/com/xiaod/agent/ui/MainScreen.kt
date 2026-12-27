package com.xiaod.agent.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.add
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.xiaod.agent.R
import com.xiaod.agent.core.llm.LlmUsageRecord
import com.xiaod.agent.core.llm.UsageSummary
import com.xiaod.agent.core.model.ChatMessage
import com.xiaod.agent.core.model.ChatRole
import com.xiaod.agent.core.model.TaskAction
import com.xiaod.agent.core.model.TaskPhase
import com.xiaod.agent.core.model.TaskRecord
import com.xiaod.agent.core.model.TaskSnapshot
import com.xiaod.agent.core.model.TaskStep
import com.xiaod.agent.core.model.ThemeMode
import com.xiaod.agent.core.model.TimelineEvent
import com.xiaod.agent.core.voice.VoiceCapability
import com.xiaod.agent.core.voice.VoiceSnapshot
import com.xiaod.agent.core.voice.VoiceWaveformBuffer
import com.xiaod.agent.ui.theme.LocalXiaoDPalette
import com.xiaod.agent.ui.theme.XiaoDHitTarget
import com.xiaod.agent.ui.theme.XiaoDMotion
import com.xiaod.agent.ui.theme.XiaoDSpace
import com.xiaod.agent.ui.theme.XiaoDType
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot

data class PermissionState(
    val notifications: Boolean = false,
    val promotedSettingsAvailable: Boolean = false,
    val promotedGranted: Boolean = false,
    val microphone: Boolean = false,
    val accessibilityEnabled: Boolean = false,
    val accessibilityConnected: Boolean = false,
)

enum class DemoAction {
    START,
    START_TEST_SINGLE,
    START_TEST_TWO_ACTIONS,
    ADVANCE,
    REQUEST_CONFIRM,
    WAKE,
    COMPLETE,
    FAIL,
    CANCEL,
    RESET,
    SIMULATE_INTERRUPT,
    COMPACT_CONTEXT,
}

private enum class ActiveDrawer {
    NONE,
    SETTINGS,
    USAGE,
    TIMELINE,
    LAB,
    PHONE_CONTROL,
}

private data class DrawerPresentation(
    val drawer: ActiveDrawer,
    val hasBack: Boolean,
)

@Composable
fun MainScreen(
    snapshot: TaskSnapshot,
    events: List<TimelineEvent>,
    steps: List<TaskStep> = emptyList(),
    history: List<TaskRecord> = emptyList(),
    chatMessages: List<ChatMessage> = emptyList(),
    usageRecords: List<LlmUsageRecord> = emptyList(),
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    deepSeekConfig: DeepSeekUiConfig = DeepSeekUiConfig(),
    deepSeekTestState: DeepSeekTestUiState = DeepSeekTestUiState(),
    cuaVisionConfig: CuaVisionUiConfig = CuaVisionUiConfig(),
    cuaVisionTestState: DeepSeekTestUiState = DeepSeekTestUiState(),
    voiceState: VoiceSnapshot = VoiceSnapshot(),
    audioLevels: List<Float> = VoiceWaveformBuffer.ZERO_LEVELS,
    partialTranscript: String = "",
    speakingMessageId: String? = null,
    voiceCapability: VoiceCapability = VoiceCapability(
        apiSupported = false,
        recognitionAvailable = false,
        onDeviceAvailable = false,
    ),
    dotsState: DotsUiState = DotsUiState(),
    permissions: PermissionState,
    highlightedTaskId: String?,
    focusExperiment: Boolean,
    promotedLiveUpdate: Boolean,
    onSelectTheme: (ThemeMode) -> Unit = {},
    onRequestNotification: () -> Unit,
    onOpenNotificationSettings: () -> Unit,
    onOpenPromotedSettings: () -> Unit,
    onToggleFocus: (Boolean) -> Unit,
    onTogglePromoted: (Boolean) -> Unit,
    onDemoAction: (DemoAction) -> Unit,
    onSubmitMessage: (String) -> Unit = {},
    onStartTaskWithPrompt: (String) -> Unit = { _ -> onDemoAction(DemoAction.START) },
    onResolveAction: (action: TaskAction, taskId: String, confirmationId: String, expectedFingerprint: String) -> Unit,
    onCancelTask: () -> Unit = {},
    onResolveUncertain: (verifiedSucceeded: Boolean, taskId: String, confirmationId: String) -> Unit = { _, _, _ -> },
    uncertainSubmitResetNonce: Int = 0,
    onNewChat: () -> Unit = {},
    onSelectHistoryTask: (String) -> Unit = {},
    onMicClick: () -> Unit = {},
    onCancelDictation: () -> Unit = onMicClick,
    onMicLongClick: () -> Unit = {},
    onCommitVoice: (prefix: String, onSubmitted: () -> Unit) -> Unit = { _, _ -> },
    onStopVoiceToDraft: (onResult: (String) -> Unit) -> Unit = {},
    onToggleSpeakMessage: (messageId: String, content: String) -> Unit = { _, _ -> },
    onSingleTurnVoice: () -> Unit = {},
    onToggleVoiceStandby: (Boolean) -> Unit = {},
    onRequestMicrophone: () -> Unit = {},
    onOpenMicrophoneSettings: () -> Unit = {},
    onGoHome: () -> Unit,
    onSaveDeepSeek: (String?, String, String, Boolean) -> Boolean = { _, _, _, _ -> false },
    onClearDeepSeekKey: () -> Unit = {},
    onTestDeepSeek: () -> Unit = {},
    onToggleOfflineMode: (Boolean) -> Unit = {},
    onToggleCrossTaskContext: (Boolean) -> Unit = {},
    onToggleCuaVision: (Boolean) -> Unit = {},
    onSaveCuaVision: (com.xiaod.agent.core.cua.CuaVisionPreset, String?, String, String) -> Boolean = { _, _, _, _ -> false },
    onClearCuaVisionKey: () -> Unit = {},
    onTestCuaVision: () -> Unit = {},
    onSetCuaVisionTriggerMode: (com.xiaod.agent.core.cua.CuaVisionTriggerMode) -> Unit = {},
    onSetCuaVisionCaptureChannel: (com.xiaod.agent.core.cua.CuaVisionCaptureChannel) -> Unit = {},
    onRequestStreamAuthorization: () -> Unit = {},
    onStopScreenStream: () -> Unit = {},
    onToggleDotsPause: (Boolean) -> Unit = {},
    onToggleDotsSchedule: (String, Boolean) -> Unit = { _, _ -> },
    onAddDotsSchedule: (String, String, String, Int) -> Unit = { _, _, _, _ -> },
    onDeleteDotsSchedule: (String) -> Unit = {},
    onSaveDotsServer: (Boolean, DotsConnectionMode, String, String?, Int, Int, Boolean) -> Boolean = { _, _, _, _, _, _, _ -> false },
    onClearDotsToken: () -> Unit = {},
    onSaveDotsMemory: (String, String) -> Unit = { _, _ -> },
    cuaPhoneState: CuaPhoneControlUiState = CuaPhoneControlUiState(),
    isCuaManagedTask: Boolean = false,
    onOpenAccessibilitySettings: () -> Unit = {},
    onOpenAppInfoSettings: () -> Unit = {},
    onSetCuaMode: (com.xiaod.agent.core.cua.ExecutionMode) -> Unit = {},
    onCuaEmergencyStop: () -> Unit = {},
    onCuaObservePage: () -> Unit = {},
    onCuaEastmoneyRead: () -> Unit = {},
    onRefreshCuaAppIndex: () -> Unit = {},
) {
    val palette = LocalXiaoDPalette.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    fun dismissIme() {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
    }
    LaunchedEffect(Unit) {
        focusManager.clearFocus(force = true)
    }

    var activeDrawer by remember { mutableStateOf(ActiveDrawer.NONE) }
    var settingsInitialPage by remember { mutableStateOf(SettingsSectionPage.ROOT) }
    var currentTab by rememberSaveable { mutableStateOf(MainTab.CHAT) }
    // Dots「立即试跑」待确认的 brief：VPS 调度尚未接入，必须用户确认后才在本机执行
    var pendingDotsTrialBrief by remember { mutableStateOf<String?>(null) }
    // 设置页未保存草稿：遮罩点击 / 面板下拉关闭也要走确认，不能绕过页内守卫
    var settingsDirty by remember { mutableStateOf(false) }
    var pendingSettingsClose by remember { mutableStateOf<(() -> Unit)?>(null) }
    var lastPresentation by remember {
        mutableStateOf(DrawerPresentation(ActiveDrawer.SETTINGS, hasBack = false))
    }
    var drawerParent by remember { mutableStateOf<ActiveDrawer?>(null) }
    val displayedPresentation = if (activeDrawer != ActiveDrawer.NONE) {
        DrawerPresentation(activeDrawer, hasBack = drawerParent != null)
    } else {
        lastPresentation
    }

    val dotVisualState = when {
        snapshot.needsConfirmation -> DotVisualState.APPROVAL_PENDING
        dotsState.paused -> DotVisualState.PAUSED
        snapshot.phase.isBusy || snapshot.phase == TaskPhase.CREATED -> DotVisualState.RUNNING
        else -> DotVisualState.IDLE
    }

    var promptDraft by rememberSaveable { mutableStateOf("") }
    // UI-P1-3：真实手机操控/直达应用/东方财富只读任务不因未配 DeepSeek Key 误标为「离线模拟」；测试任务始终标注。
    val isCuaTask = isCuaManagedTask ||
        snapshot.confirmation?.title in TRUSTED_CUA_CONFIRMATION_TITLES ||
        (!snapshot.isTestTask && (
            snapshot.title.startsWith("打开 ") ||
                snapshot.title.contains("东方财富") ||
                snapshot.title.contains("手机操控")
            ))
    val offlineSimulated = snapshot.isTestTask || (!deepSeekConfig.usable && !isCuaTask)

    // 保留成熟稳定的侧栏进度钳位与防回退逻辑（严禁移除下界保护，防止负圆角崩溃）
    val drawerProgress = remember {
        Animatable(0f).apply { updateBounds(lowerBound = 0f, upperBound = 1f) }
    }
    val coroutineScope = rememberCoroutineScope()
    var drawerAnimJob by remember { mutableStateOf<Job?>(null) }
    var sidebarOpen by remember { mutableStateOf(false) }
    var sidebarDragging by remember { mutableStateOf(false) }
    var recentSidebarCloseGuard by remember { mutableStateOf(false) }
    var closeGuardJob by remember { mutableStateOf<Job?>(null) }

    fun armRecentCloseGuard() {
        closeGuardJob?.cancel()
        recentSidebarCloseGuard = true
        closeGuardJob = coroutineScope.launch {
            delay(400)
            recentSidebarCloseGuard = false
        }
    }

    fun openDrawer(target: ActiveDrawer, parent: ActiveDrawer? = null) {
        dismissIme()
        if (target == ActiveDrawer.SETTINGS && parent == null) {
            settingsInitialPage = SettingsSectionPage.ROOT
        }
        drawerParent = parent
        lastPresentation = DrawerPresentation(target, hasBack = parent != null)
        activeDrawer = target
    }

    fun openSettingsPage(page: SettingsSectionPage) {
        dismissIme()
        settingsDirty = false
        pendingSettingsClose = null
        settingsInitialPage = page
        drawerParent = null
        lastPresentation = DrawerPresentation(ActiveDrawer.SETTINGS, hasBack = false)
        activeDrawer = ActiveDrawer.SETTINGS
    }

    fun requestGuardedCloseDrawer(action: () -> Unit): Boolean {
        return if (settingsDirty) {
            pendingSettingsClose = action
            false
        } else {
            settingsDirty = false
            action()
            true
        }
    }

    fun closeDrawer() {
        dismissIme()
        settingsDirty = false
        pendingSettingsClose = null
        drawerParent = null
        activeDrawer = ActiveDrawer.NONE
    }

    LaunchedEffect(activeDrawer) {
        if (activeDrawer != ActiveDrawer.SETTINGS) settingsDirty = false
        if (activeDrawer == ActiveDrawer.PHONE_CONTROL) onRefreshCuaAppIndex()
    }

    fun navigateDrawerBack() {
        dismissIme()
        val parent = drawerParent
        if (parent != null) {
            drawerParent = null
            lastPresentation = DrawerPresentation(parent, hasBack = false)
            activeDrawer = parent
        } else {
            activeDrawer = ActiveDrawer.NONE
        }
    }

    fun openSidebar() {
        dismissIme()
        closeGuardJob?.cancel()
        recentSidebarCloseGuard = false
        sidebarOpen = true
        drawerAnimJob?.cancel()
        drawerAnimJob = coroutineScope.launch {
            drawerProgress.animateTo(1f, XiaoDMotion.drawer)
        }
    }

    fun closeSidebar(withCloseGuard: Boolean = false) {
        dismissIme()
        sidebarOpen = false
        if (withCloseGuard) armRecentCloseGuard()
        drawerAnimJob?.cancel()
        drawerAnimJob = coroutineScope.launch {
            drawerProgress.animateTo(0f, XiaoDMotion.drawerExit)
        }
    }

    fun settleSidebarFromDrag(shouldOpen: Boolean, fromProgress: Float, velocityX: Float, travelPx: Float) {
        val clampedStart = fromProgress.coerceIn(0f, 1f)
        val clampedVel = (velocityX / travelPx).coerceIn(-6f, 6f)
        sidebarOpen = shouldOpen
        if (!shouldOpen) armRecentCloseGuard()
        drawerAnimJob?.cancel()
        drawerAnimJob = coroutineScope.launch {
            drawerProgress.snapTo(clampedStart)
            drawerProgress.animateTo(
                targetValue = if (shouldOpen) 1f else 0f,
                animationSpec = if (shouldOpen) XiaoDMotion.drawer else XiaoDMotion.drawerExit,
                initialVelocity = clampedVel,
            )
        }
    }

    val hasPendingSetup = !permissions.notifications ||
        (permissions.promotedSettingsAvailable && !permissions.promotedGranted)
    val visibleMessages = remember(chatMessages, snapshot.taskId) {
        val currentId = snapshot.taskId ?: return@remember emptyList()
        chatMessages.filter { it.taskId == currentId }
    }
    val usageSummaryLabel = remember(usageRecords) {
        val totals = UsageSummary.totals(usageRecords)
        if (totals.calls == 0) null else "${totals.calls}次 · ${UsageSummary.percent(totals.hitRate)}"
    }

    val listState = rememberLazyListState()
    val atBottom by remember { derivedStateOf { !listState.canScrollForward } }
    val isScrolled by remember { derivedStateOf { listState.canScrollBackward } }
    val focusScrollThreshold = with(LocalDensity.current) { 12.dp.toPx() }
    var stickToBottom by remember { mutableStateOf(true) }
    val activeConfirmationId = if (snapshot.needsConfirmation) snapshot.confirmation?.id else null
    val needsConfirmationState = rememberUpdatedState(activeConfirmationId != null)
    // 记录已自动定位到顶部的确认卡 ID，避免用户阅读长正文时被粘底逻辑反复拉走
    var positionedConfirmationId by remember(snapshot.taskId) { mutableStateOf<String?>(null) }
    // Dots 收件箱点击跳转时自增，强制重新定位到当前确认卡顶部（UI-P2-3）
    var inboxJumpSerial by remember { mutableIntStateOf(0) }
    var stripHeightPx by remember { mutableIntStateOf(0) }
    LaunchedEffect(cuaPhoneState.showInlineStrip) {
        if (!cuaPhoneState.showInlineStrip) stripHeightPx = 0
    }
    // 通知栏/超级岛跳转某任务时，自动切回 CHAT Tab 并收起遮挡抽屉与侧栏（UI-P2-3）
    LaunchedEffect(highlightedTaskId) {
        if (!highlightedTaskId.isNullOrBlank()) {
            dismissIme()
            currentTab = MainTab.CHAT
            if (sidebarOpen) closeSidebar()
            when (activeDrawer) {
                ActiveDrawer.SETTINGS -> requestGuardedCloseDrawer { closeDrawer() }
                ActiveDrawer.NONE -> Unit
                else -> closeDrawer()
            }
        }
    }

    fun computeConfirmationItemIndex(): Int =
        (if (hasPendingSetup) 1 else 0) +
            visibleMessages.size +
            (if (!snapshot.isIdle) 1 else 0)

    val listNestedScroll = remember(focusManager, keyboardController, listState, focusScrollThreshold) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput) {
                    if (available.y > 4f && listState.canScrollBackward) {
                        stickToBottom = false
                    }
                    if (abs(available.y) > focusScrollThreshold) {
                        focusManager.clearFocus(force = true)
                        keyboardController?.hide()
                    }
                }
                return Offset.Zero
            }
        }
    }
    LaunchedEffect(atBottom, activeConfirmationId) {
        if (atBottom && activeConfirmationId == null) {
            stickToBottom = true
        }
    }

    // 切换会话或新建对话：若该会话处于待确认态，优先定位到确认卡顶部；否则定位到底部
    LaunchedEffect(snapshot.taskId) {
        if (snapshot.isIdle && visibleMessages.isEmpty()) {
            stickToBottom = true
            listState.scrollToItem(0)
            return@LaunchedEffect
        }
        withFrameNanos { }
        val totalItems = listState.layoutInfo.totalItemsCount
        if (totalItems > 0) {
            if (activeConfirmationId != null) {
                stickToBottom = false
                positionedConfirmationId = activeConfirmationId
                val targetIndex = computeConfirmationItemIndex().coerceIn(0, totalItems - 1)
                listState.scrollToItem(targetIndex, scrollOffset = 0)
            } else {
                stickToBottom = true
                listState.scrollToItem(maxOf(0, totalItems - 1))
            }
        }
    }

    // 键盘弹起时若不在确认核对期间且原本在底部，保持最新消息贴齐输入栏上方
    LaunchedEffect(listState) {
        var lastViewportHeight = 0
        snapshotFlow { listState.layoutInfo.viewportSize.height }
            .distinctUntilChanged()
            .collect { height ->
                if (lastViewportHeight > 0 &&
                    height in 1 until lastViewportHeight &&
                    stickToBottom &&
                    !needsConfirmationState.value
                ) {
                    val total = listState.layoutInfo.totalItemsCount
                    if (total > 0) listState.scrollToItem(total - 1)
                }
                lastViewportHeight = height
            }
    }

    // V2.0 核心交互修复：新确认卡首次出现（或从 Dots/探索页切回 CHAT / 收件箱点按跳转）时定位到 confirm_${conf.id} 卡片顶部，
    // 防止超长正文直接滚到 bottom_spacer 而先露出按钮、把目标和正文留在视口上方
    LaunchedEffect(activeConfirmationId, snapshot.taskId, currentTab, inboxJumpSerial) {
        if (activeConfirmationId == null) {
            positionedConfirmationId = null
            return@LaunchedEffect
        }
        if (currentTab != MainTab.CHAT) return@LaunchedEffect
        dismissIme()
        if (positionedConfirmationId == activeConfirmationId) return@LaunchedEffect
        withFrameNanos { }
        val totalItems = listState.layoutInfo.totalItemsCount
        if (totalItems > 0) {
            stickToBottom = false
            positionedConfirmationId = activeConfirmationId
            val targetIndex = computeConfirmationItemIndex().coerceIn(0, totalItems - 1)
            listState.animateScrollToItem(index = targetIndex, scrollOffset = 0)
        }
    }

    // 普通对话消息与阶段更新自动跟随到底部；待确认核对期间自动让位，不打断阅读
    LaunchedEffect(visibleMessages.size, snapshot.taskId, snapshot.phase) {
        if (snapshot.isIdle && visibleMessages.isEmpty()) return@LaunchedEffect
        if (activeConfirmationId != null) return@LaunchedEffect
        val totalItems = listState.layoutInfo.totalItemsCount
        val lastIsUser = visibleMessages.lastOrNull()?.role == ChatRole.USER
        if (totalItems > 0 && (stickToBottom || lastIsUser)) {
            stickToBottom = true
            listState.animateScrollToItem(totalItems - 1)
        }
    }

    val scrollToBottomDesc = stringResource(R.string.cd_scroll_to_bottom)
    val closeSidebarDesc = stringResource(R.string.cd_close_sidebar)

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.surface),
    ) {
        val density = LocalDensity.current
        val drawerWidth = (maxWidth * 0.80f).coerceAtMost(340.dp)
        val drawerWidthPx = with(density) { drawerWidth.toPx() }.coerceAtLeast(1f)
        val flingVelocityThresholdPx = with(density) { 260.dp.toPx() }
        val contentHorizontal = if (maxWidth > 680.dp) {
            (maxWidth - 680.dp) / 2 + XiaoDSpace.pageHorizontal
        } else {
            XiaoDSpace.pageHorizontal
        }
        val isSidebarVisible by remember { derivedStateOf { drawerProgress.value > 0.01f } }
        val activeDrawerState = rememberUpdatedState(activeDrawer)

        // 保留已验证的双向跟手侧栏手势算法（斜率判定、子手势让行、速度吸附、防回退）
        val swipeDrawerModifier = Modifier.pointerInput(drawerWidthPx) {
            val touchSlop = viewConfiguration.touchSlop
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                if (activeDrawerState.value != ActiveDrawer.NONE) return@awaitEachGesture

                val pointerId = down.id
                val startProgress = drawerProgress.value.coerceIn(0f, 1f)
                val wasOpen = startProgress > 0.5f
                val inFlight = startProgress > 0.01f && startProgress < 0.99f

                var totalDx = 0f
                var totalDy = 0f
                var dragArmed = false
                var settled = false
                var currentProgress = startProgress
                val velocityTracker = VelocityTracker()

                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        val change = event.changes.firstOrNull { it.id == pointerId } ?: break

                        if (!change.pressed) {
                            if (dragArmed) {
                                val vx = velocityTracker.calculateVelocity().x
                                val shouldOpen = when {
                                    vx > flingVelocityThresholdPx -> true
                                    vx < -flingVelocityThresholdPx -> false
                                    wasOpen -> currentProgress > 0.72f
                                    else -> currentProgress > 0.28f
                                }
                                settled = true
                                settleSidebarFromDrag(shouldOpen, currentProgress, vx, drawerWidthPx)
                            }
                            break
                        }

                        if (!dragArmed) {
                            if (change.isConsumed) break
                            val dx = change.position.x - change.previousPosition.x
                            val dy = change.position.y - change.previousPosition.y
                            totalDx += dx
                            totalDy += dy
                            if (hypot(totalDx, totalDy) > touchSlop) {
                                val isHorizontal = abs(totalDx) > abs(totalDy) * 1.25f
                                val validDirection = when {
                                    inFlight -> true
                                    wasOpen -> totalDx < 0f
                                    else -> totalDx > 0f
                                }
                                if (!isHorizontal || !validDirection) break

                                dragArmed = true
                                sidebarDragging = true
                                dismissIme()
                                drawerAnimJob?.cancel()
                                velocityTracker.resetTracking()
                                velocityTracker.addPosition(down.uptimeMillis, down.position)
                                velocityTracker.addPosition(change.uptimeMillis, change.position)
                                change.consume()
                                currentProgress = (startProgress + totalDx / drawerWidthPx).coerceIn(0f, 1f)
                                val snapTarget = currentProgress
                                drawerAnimJob = coroutineScope.launch { drawerProgress.snapTo(snapTarget) }
                            }
                        } else {
                            velocityTracker.addPosition(change.uptimeMillis, change.position)
                            val dx = change.position.x - change.previousPosition.x
                            change.consume()
                            currentProgress = (currentProgress + dx / drawerWidthPx).coerceIn(0f, 1f)
                            val snapTarget = currentProgress
                            drawerAnimJob?.cancel()
                            drawerAnimJob = coroutineScope.launch { drawerProgress.snapTo(snapTarget) }
                        }
                    }
                } finally {
                    sidebarDragging = false
                    if (dragArmed && !settled) {
                        settleSidebarFromDrag(currentProgress >= 0.5f, currentProgress, 0f, drawerWidthPx)
                    }
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(swipeDrawerModifier),
        ) {
            // 侧栏：取消视差与透明度变化，静稳贴合底部
            if (isSidebarVisible) {
                ConversationSidebarContent(
                    history = history,
                    currentTaskId = snapshot.taskId,
                    usageSummaryLabel = usageSummaryLabel,
                    eventCount = events.size,
                    voiceStandbyOn = voiceState.enabled && voiceState.state.isOperational,
                    onSelectTask = { taskId ->
                        currentTab = MainTab.CHAT
                        onSelectHistoryTask(taskId)
                        closeSidebar()
                    },
                    onNewChat = {
                        currentTab = MainTab.CHAT
                        onNewChat()
                        closeSidebar()
                    },
                    onOpenSettings = {
                        closeSidebar()
                        openSettingsPage(SettingsSectionPage.ROOT)
                    },
                    onOpenUsage = {
                        closeSidebar()
                        openDrawer(ActiveDrawer.USAGE, parent = null)
                    },
                    onOpenTimeline = {
                        closeSidebar()
                        openDrawer(ActiveDrawer.TIMELINE, parent = null)
                    },
                    onOpenLab = {
                        closeSidebar()
                        openDrawer(ActiveDrawer.LAB, parent = null)
                    },
                    onOpenPhoneControl = {
                        closeSidebar()
                        openDrawer(ActiveDrawer.PHONE_CONTROL, parent = null)
                    },
                    phoneControlMeta = cuaPhoneState.shortMeta,
                    modifier = Modifier
                        .width(drawerWidth)
                        .then(
                            if (activeDrawer != ActiveDrawer.NONE) {
                                Modifier.semantics { hideFromAccessibility() }
                            } else {
                                Modifier
                            },
                        ),
                )
            }

            // 主聊天页面：缩放收敛至 0.985，阴影降至 4dp
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val p = drawerProgress.value.coerceIn(0f, 1f)
                        translationX = drawerWidthPx * p
                        val scale = 1f - 0.015f * p
                        scaleX = scale
                        scaleY = scale
                        transformOrigin = TransformOrigin(0f, 0.5f)
                        shape = RoundedCornerShape((20f * p).coerceAtLeast(0f).dp)
                        clip = p > 0.001f
                        shadowElevation = (4.dp.toPx() * p).coerceAtLeast(0f)
                    }
                    .background(palette.background)
                    .then(
                        if (activeDrawer != ActiveDrawer.NONE || sidebarOpen) {
                            Modifier.semantics { hideFromAccessibility() }
                        } else {
                            Modifier
                        },
                    ),
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    // 关键性能与动效修复：严禁在组合阶段读取 WindowInsets.ime.getBottom()！
                    // 改用纯布局阶段 WindowInsets.ime.union(navigationBars + 54.dp)：
                    // 1. 弹键盘全程零全屏重组，开键盘瞬间跟手不卡顿；
                    // 2. 底栏始终静稳常驻在底部，收键盘时输入栏平滑落回底栏上方，彻底杜绝底栏先消失再弹出。
                    val contentBottomInsets = WindowInsets.ime.union(
                        WindowInsets.navigationBars.add(WindowInsets(bottom = 54.dp)),
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .statusBarsPadding()
                            .windowInsetsPadding(contentBottomInsets),
                    ) {
                        TopChatBar(
                            snapshot = snapshot,
                            voiceState = voiceState,
                            elevated = currentTab == MainTab.CHAT && isScrolled,
                            titleOverride = when (currentTab) {
                                MainTab.CHAT -> null
                                MainTab.DOTS -> "小 D Dots"
                                MainTab.EXPLORE -> "空间与工具"
                            },
                            showChatActions = currentTab == MainTab.CHAT,
                            onOpenSidebar = { openSidebar() },
                            onToggleVoiceStandby = onMicLongClick,
                            onNewChat = {
                                dismissIme()
                                currentTab = MainTab.CHAT
                                onNewChat()
                            },
                            onOpenSettings = { openSettingsPage(SettingsSectionPage.ROOT) },
                        )

                        // Tab 内容切换：短交叉淡入（弹簧驱动），取代原先的硬切
                        AnimatedContent(
                            targetState = currentTab,
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            transitionSpec = {
                                fadeIn(XiaoDMotion.enter) togetherWith fadeOut(XiaoDMotion.exit)
                            },
                            label = "mainTabContent",
                        ) { tab ->
                        when (tab) {
                            MainTab.CHAT -> {
                                // 必须显式包裹 Column：AnimatedContent 内部为 BoxScope，
                                // 否则 ChatInputBar 会与消息列表叠在 TopStart 压死欢迎页与顶部消息。
                                Column(modifier = Modifier.fillMaxSize()) {
                                BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxWidth()) {
                                    val listViewportHeight = maxHeight
                                    LazyColumn(
                                        state = listState,
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .nestedScroll(listNestedScroll),
                                        contentPadding = PaddingValues(
                                            horizontal = contentHorizontal,
                                            vertical = 12.dp,
                                        ),
                                    ) {
                                        if (hasPendingSetup) {
                                            item(key = "perm_strip") {
                                                PermissionPromptStrip(
                                                    permissions = permissions,
                                                    onGrantNotification = onRequestNotification,
                                                    onGrantPromoted = onOpenPromotedSettings,
                                                )
                                            }
                                        }

                                        if (snapshot.isIdle && visibleMessages.isEmpty()) {
                                            item(key = "welcome") {
                                                WelcomeEmptyState(
                                                    hasKeyConfigured = deepSeekConfig.usable,
                                                    voiceState = voiceState,
                                                    viewportHeight = listViewportHeight,
                                                    onSelectStarter = { prompt -> onStartTaskWithPrompt(prompt) },
                                                    onVoiceHint = onMicLongClick,
                                                    onSingleTurnVoice = onSingleTurnVoice,
                                                )
                                            }
                                        } else {
                                            itemsIndexed(
                                                items = visibleMessages,
                                                key = { _, msg -> msg.id },
                                            ) { index, message ->
                                                val prevRole = visibleMessages.getOrNull(index - 1)?.role
                                                val topGap = when {
                                                    index == 0 && hasPendingSetup -> XiaoDSpace.toolCardGap
                                                    index == 0 -> 4.dp
                                                    prevRole == message.role -> XiaoDSpace.sameRoleGap
                                                    else -> XiaoDSpace.crossRoleGap
                                                }
                                                ChatMessageItem(
                                                    message = message,
                                                    modifier = Modifier.padding(top = topGap),
                                                    isSpeaking = speakingMessageId == message.id,
                                                    onToggleSpeak = {
                                                        onToggleSpeakMessage(message.id, message.content)
                                                    },
                                                )
                                            }

                                            if (!snapshot.isIdle) {
                                                item(key = "task_progress_${snapshot.taskId}") {
                                                    InlineTaskProgressCard(
                                                        snapshot = snapshot,
                                                        steps = steps,
                                                        highlightedFromIsland = !highlightedTaskId.isNullOrBlank() &&
                                                            snapshot.taskId == highlightedTaskId,
                                                        offlineSimulated = offlineSimulated,
                                                        onCancelTask = onCancelTask,
                                                        onGoHome = onGoHome,
                                                        onOpenTimeline = { openDrawer(ActiveDrawer.TIMELINE, parent = null) },
                                                        modifier = Modifier.padding(top = XiaoDSpace.toolCardGap),
                                                    )
                                                }
                                            }

                                            if (snapshot.needsConfirmation && snapshot.confirmation != null) {
                                                val conf = snapshot.confirmation
                                                item(key = "confirm_${conf.id}") {
                                                    InlineToolConfirmationCard(
                                                        confirmation = conf,
                                                        offlineSimulated = offlineSimulated,
                                                        onConfirm = {
                                                            onResolveAction(
                                                                TaskAction.CONFIRM,
                                                                conf.taskId,
                                                                conf.id,
                                                                conf.actionFingerprint,
                                                            )
                                                        },
                                                        onReject = {
                                                            onResolveAction(
                                                                TaskAction.REJECT,
                                                                conf.taskId,
                                                                conf.id,
                                                                conf.actionFingerprint,
                                                            )
                                                        },
                                                        onCancel = {
                                                            onResolveAction(
                                                                TaskAction.CANCEL,
                                                                conf.taskId,
                                                                conf.id,
                                                                conf.actionFingerprint,
                                                            )
                                                        },
                                                        onResolveUncertain = { verified ->
                                                            onResolveUncertain(verified, conf.taskId, conf.id)
                                                        },
                                                        submitResetNonce = uncertainSubmitResetNonce,
                                                        modifier = Modifier.padding(top = XiaoDSpace.toolCardGap),
                                                    )
                                                }
                                            }
                                        }

                                        item(key = "bottom_spacer") {
                                            Spacer(modifier = Modifier.height(12.dp))
                                        }
                                    }

                                    // 仅悬浮回到底部按钮保留 2dp 轻微阴影
                                    androidx.compose.animation.AnimatedVisibility(
                                        visible = !atBottom && visibleMessages.isNotEmpty(),
                                        modifier = Modifier
                                            .align(Alignment.BottomCenter)
                                            .padding(bottom = 10.dp),
                                        enter = fadeIn(XiaoDMotion.enter) + scaleIn(initialScale = 0.9f, animationSpec = XiaoDMotion.enter),
                                        exit = fadeOut(XiaoDMotion.exit) + scaleOut(targetScale = 0.9f, animationSpec = XiaoDMotion.exit),
                                    ) {
                                        val backPress = rememberPressSource()
                                        Surface(
                                            onClick = {
                                                if (!needsConfirmationState.value) stickToBottom = true
                                                coroutineScope.launch {
                                                    listState.animateScrollToItem(
                                                        (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0),
                                                    )
                                                }
                                            },
                                            shape = CircleShape,
                                            color = palette.surfaceElevated,
                                            border = BorderStroke(0.5.dp, palette.border),
                                            tonalElevation = 0.dp,
                                            shadowElevation = if (palette.isDark) 0.dp else 2.dp,
                                            interactionSource = backPress,
                                            modifier = Modifier
                                                .minimumInteractiveComponentSize()
                                                .size(38.dp)
                                                .pressScale(backPress)
                                                .semantics(mergeDescendants = true) {
                                                    contentDescription = scrollToBottomDesc
                                                },
                                        ) {
                                            Box(contentAlignment = Alignment.Center) {
                                                ArrowDownGlyph(tint = palette.textPrimary, size = 18.dp)
                                            }
                                        }
                                    }
                                }

                                Column(
                                    modifier = Modifier
                                        .align(Alignment.CenterHorizontally)
                                        .widthIn(max = 720.dp)
                                        .fillMaxWidth(),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    // 仅在实操模式或手机操控执行中显示一行极简状态条（无无限动画、无花哨按钮），清晰感知并可一键急停。
                                    if (cuaPhoneState.showInlineStrip) {
                                        CuaInlineModeStrip(
                                            state = cuaPhoneState,
                                            onToggleMode = {
                                                val next = if (cuaPhoneState.mode == com.xiaod.agent.core.cua.ExecutionMode.LIVE) {
                                                    com.xiaod.agent.core.cua.ExecutionMode.DRY_RUN
                                                } else {
                                                    com.xiaod.agent.core.cua.ExecutionMode.LIVE
                                                }
                                                onSetCuaMode(next)
                                            },
                                            // UI-P1-4：手机操控条的急停只停止 CUA 编排器与无障碍高亮，绝不顺手取消无关的普通对话/DeepSeek 任务。
                                            onStop = onCuaEmergencyStop,
                                            modifier = Modifier.onSizeChanged { stripHeightPx = it.height },
                                        )
                                    }
                                    ChatInputBar(
                                        snapshot = snapshot,
                                        voiceState = voiceState,
                                        audioLevels = audioLevels,
                                        partialTranscript = partialTranscript,
                                        promptDraft = promptDraft,
                                        onPromptChange = { promptDraft = it },
                                        onSubmit = {
                                            val trimmed = promptDraft.trim()
                                            if (trimmed.isNotEmpty()) {
                                                if (!needsConfirmationState.value) stickToBottom = true
                                                onSubmitMessage(trimmed)
                                                promptDraft = ""
                                                dismissIme()
                                            }
                                        },
                                        onCancelTask = onCancelTask,
                                        onMicClick = onMicClick,
                                        onCancelDictation = onCancelDictation,
                                        onMicLongClick = onMicLongClick,
                                        anchorAboveExtraPx = if (cuaPhoneState.showInlineStrip) stripHeightPx else 0,
                                        onCommitVoice = {
                                            onCommitVoice(promptDraft) {
                                                promptDraft = ""
                                            }
                                        },
                                        onStopVoiceToDraft = {
                                            onStopVoiceToDraft { raw ->
                                                val captured = raw.trim()
                                                if (captured.isNotEmpty()) {
                                                    promptDraft = if (promptDraft.isBlank()) {
                                                        captured
                                                    } else {
                                                        "${promptDraft.trimEnd()} $captured"
                                                    }
                                                }
                                            }
                                        },
                                        onNewChat = {
                                            dismissIme()
                                            onNewChat()
                                        },
                                        onOpenDots = {
                                            dismissIme()
                                            currentTab = MainTab.DOTS
                                        },
                                        onOpenTimeline = { openDrawer(ActiveDrawer.TIMELINE, parent = null) },
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                                }
                            }

                            MainTab.DOTS -> {
                                DotsWorkspaceScreen(
                                    snapshot = snapshot,
                                    dotsState = dotsState,
                                    dotVisualState = dotVisualState,
                                    usageRecords = usageRecords,
                                    contentHorizontal = contentHorizontal,
                                    onTogglePause = onToggleDotsPause,
                                    onToggleSchedule = onToggleDotsSchedule,
                                    onAddSchedule = onAddDotsSchedule,
                                    onDeleteSchedule = onDeleteDotsSchedule,
                                    onRunScheduleBrief = { brief ->
                                        dismissIme()
                                        pendingDotsTrialBrief = brief
                                    },
                                    onJumpToApproval = {
                                        positionedConfirmationId = null
                                        inboxJumpSerial += 1
                                        currentTab = MainTab.CHAT
                                    },
                                    onOpenVpsSettings = { openSettingsPage(SettingsSectionPage.VPS_DOTS) },
                                    onOpenMemorySettings = { openSettingsPage(SettingsSectionPage.MEMORY_SAFETY) },
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }

                            MainTab.EXPLORE -> {
                                ExploreWorkspaceScreen(
                                    history = history,
                                    usageRecords = usageRecords,
                                    eventCount = events.size,
                                    dotsState = dotsState,
                                    contentHorizontal = contentHorizontal,
                                    onOpenVpsSettings = { openSettingsPage(SettingsSectionPage.VPS_DOTS) },
                                    onOpenMemorySettings = { openSettingsPage(SettingsSectionPage.MEMORY_SAFETY) },
                                    onOpenUsage = { openDrawer(ActiveDrawer.USAGE, parent = null) },
                                    onOpenTimeline = { openDrawer(ActiveDrawer.TIMELINE, parent = null) },
                                    onOpenLab = { openDrawer(ActiveDrawer.LAB, parent = null) },
                                    onOpenSettings = { openSettingsPage(SettingsSectionPage.ROOT) },
                                    onOpenPhoneControl = { openDrawer(ActiveDrawer.PHONE_CONTROL, parent = null) },
                                    phoneControlSubtitle = cuaPhoneState.statusLabel,
                                    onSelectHistoryTask = { taskId ->
                                        currentTab = MainTab.CHAT
                                        onSelectHistoryTask(taskId)
                                    },
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                        }
                        }
                    }

                    // 底部三 Tab 导航栏常驻底部（系统键盘自然覆盖其上，退键盘时平滑露出，绝不闪退重弹）
                    XiaoDBottomTabBar(
                        currentTab = currentTab,
                        dotVisualState = dotVisualState,
                        onSelectTab = { tab ->
                            dismissIme()
                            currentTab = tab
                        },
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )

                    // 侧栏遮罩：只要可见就拦截触摸，避免跟手/回弹期间点击穿透到下方聊天内容
                    if (isSidebarVisible) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    alpha = (0.28f * drawerProgress.value).coerceIn(0f, 0.28f)
                                }
                                .background(palette.scrim)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                ) {
                                    if (sidebarOpen) closeSidebar() else closeSidebar(withCloseGuard = true)
                                }
                                .semantics { contentDescription = closeSidebarDesc },
                        )
                    }
                }
            }
        }

        BackHandler(
            enabled = activeDrawer != ActiveDrawer.NONE ||
                sidebarOpen ||
                sidebarDragging ||
                isSidebarVisible ||
                recentSidebarCloseGuard ||
                currentTab != MainTab.CHAT,
        ) {
            when {
                activeDrawer != ActiveDrawer.NONE -> navigateDrawerBack()
                sidebarOpen || sidebarDragging || isSidebarVisible -> closeSidebar(withCloseGuard = true)
                // UI-P2-4：侧栏刚关闭 400ms 防误退护栏优先级高于跨 Tab 回退，避免在 DOTS/EXPLORE 快速关侧栏时误跳回 CHAT。
                recentSidebarCloseGuard -> Unit
                currentTab != MainTab.CHAT -> currentTab = MainTab.CHAT
                else -> Unit
            }
        }

        InWindowDrawerOverlay(
            visible = activeDrawer != ActiveDrawer.NONE,
            onDismissRequest = {
                if (activeDrawer == ActiveDrawer.SETTINGS) {
                    requestGuardedCloseDrawer { closeDrawer() }
                } else {
                    closeDrawer()
                    true
                }
            },
        ) {
            AnimatedContent(
                targetState = displayedPresentation,
                transitionSpec = {
                    val enteringSub = initialState.drawer == ActiveDrawer.SETTINGS && targetState.drawer != ActiveDrawer.SETTINGS
                    val returningToSettings = targetState.drawer == ActiveDrawer.SETTINGS && initialState.drawer != ActiveDrawer.SETTINGS
                    when {
                        enteringSub -> (
                            slideInHorizontally(XiaoDMotion.emphasizedIn(200)) { it / 5 } +
                                fadeIn(XiaoDMotion.enter)
                            ) togetherWith (
                            slideOutHorizontally(XiaoDMotion.emphasizedOut(140)) { -it / 6 } +
                                fadeOut(XiaoDMotion.exit)
                            )

                        returningToSettings -> (
                            slideInHorizontally(XiaoDMotion.emphasizedIn(200)) { -it / 5 } +
                                fadeIn(XiaoDMotion.enter)
                            ) togetherWith (
                            slideOutHorizontally(XiaoDMotion.emphasizedOut(140)) { it / 6 } +
                                fadeOut(XiaoDMotion.exit)
                            )

                        else -> fadeIn(XiaoDMotion.enter) togetherWith fadeOut(XiaoDMotion.exit)
                    }.using(SizeTransform(clip = false))
                },
                label = "drawerContent",
            ) { presentation ->
                val subBack: (() -> Unit)? = if (presentation.hasBack) ({ navigateDrawerBack() }) else null
                when (presentation.drawer) {
                    ActiveDrawer.SETTINGS -> SettingsDrawerContent(
                        themeMode = themeMode,
                        permissions = permissions,
                        focusExperiment = focusExperiment,
                        promotedLiveUpdate = promotedLiveUpdate,
                        deepSeekConfig = deepSeekConfig,
                        deepSeekTestState = deepSeekTestState,
                        cuaVisionConfig = cuaVisionConfig,
                        cuaVisionTestState = cuaVisionTestState,
                        voiceState = voiceState,
                        voiceCapability = voiceCapability,
                        dotsState = dotsState,
                        initialPage = settingsInitialPage,
                        onDirtyChanged = { settingsDirty = it },
                        onOpenAccessibilitySettings = onOpenAccessibilitySettings,
                        onOpenAppInfoSettings = onOpenAppInfoSettings,
                        onSelectTheme = onSelectTheme,
                        onRequestNotification = onRequestNotification,
                        onOpenNotificationSettings = onOpenNotificationSettings,
                        onOpenPromotedSettings = onOpenPromotedSettings,
                        onToggleFocus = onToggleFocus,
                        onTogglePromoted = onTogglePromoted,
                        onToggleVoiceStandby = onToggleVoiceStandby,
                        onSingleTurnVoice = onSingleTurnVoice,
                        onRequestMicrophone = onRequestMicrophone,
                        onOpenMicrophoneSettings = onOpenMicrophoneSettings,
                        onSaveDeepSeek = onSaveDeepSeek,
                        onClearDeepSeekKey = onClearDeepSeekKey,
                        onTestDeepSeek = onTestDeepSeek,
                        onToggleOfflineMode = onToggleOfflineMode,
                        onToggleCrossTaskContext = onToggleCrossTaskContext,
                        onToggleCuaVision = onToggleCuaVision,
                        onSaveCuaVision = onSaveCuaVision,
                        onClearCuaVisionKey = onClearCuaVisionKey,
                        onTestCuaVision = onTestCuaVision,
                        onChangeCuaVisionTriggerMode = onSetCuaVisionTriggerMode,
                        onChangeCuaVisionCaptureChannel = onSetCuaVisionCaptureChannel,
                        onRequestStreamAuthorization = onRequestStreamAuthorization,
                        onStopScreenStream = onStopScreenStream,
                        onSaveDotsServer = onSaveDotsServer,
                        onClearDotsToken = onClearDotsToken,
                        onSaveDotsMemory = onSaveDotsMemory,
                        onOpenUsage = { openDrawer(ActiveDrawer.USAGE, parent = ActiveDrawer.SETTINGS) },
                        onOpenTimeline = { openDrawer(ActiveDrawer.TIMELINE, parent = ActiveDrawer.SETTINGS) },
                        onOpenLab = { openDrawer(ActiveDrawer.LAB, parent = ActiveDrawer.SETTINGS) },
                        onClose = { closeDrawer() },
                    )

                    ActiveDrawer.LAB -> LabDrawerContent(
                        snapshot = snapshot,
                        onDemoAction = onDemoAction,
                        onClose = { closeDrawer() },
                        onBack = subBack,
                    )

                    ActiveDrawer.TIMELINE -> TimelineDrawerContent(
                        events = events,
                        onClose = { closeDrawer() },
                        onBack = subBack,
                    )

                    ActiveDrawer.USAGE -> UsageDrawerContent(
                        records = usageRecords,
                        onClose = { closeDrawer() },
                        onBack = subBack,
                    )

                    ActiveDrawer.PHONE_CONTROL -> PhoneControlDrawerContent(
                        state = cuaPhoneState,
                        onClose = { closeDrawer() },
                        onBack = subBack,
                        onOpenAccessibilitySettings = onOpenAccessibilitySettings,
                        onOpenAppInfoSettings = onOpenAppInfoSettings,
                        onSetMode = onSetCuaMode,
                        onEmergencyStop = onCuaEmergencyStop,
                        onObservePage = onCuaObservePage,
                        onEastmoneyRead = onCuaEastmoneyRead,
                        onRefreshAppIndex = onRefreshCuaAppIndex,
                        onChangeCuaVisionChannel = onSetCuaVisionCaptureChannel,
                        onRequestStreamAuthorization = onRequestStreamAuthorization,
                        onStopStream = onStopScreenStream,
                    )

                    ActiveDrawer.NONE -> Unit
                }
            }
        }

        // Dots「立即试跑」确认：VPS 调度未接入，明示会抢占本机主引擎并取消后台任务
        val trialBriefToConfirm = pendingDotsTrialBrief
        if (trialBriefToConfirm != null) {
            AlertDialog(
                onDismissRequest = { pendingDotsTrialBrief = null },
                containerColor = palette.surfaceElevated,
                titleContentColor = palette.textPrimary,
                textContentColor = palette.textSecondary,
                title = { Text("在本机执行这条指令？") },
                text = {
                    Text("VPS Dots 调度尚未接入。继续将切回对话，把这段内容作为普通指令在本机立即执行，并会取消当前正在后台进行的任务。")
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            pendingDotsTrialBrief = null
                            currentTab = MainTab.CHAT
                            onSubmitMessage(trialBriefToConfirm)
                        },
                    ) {
                        Text("仍要执行", color = palette.textPrimary)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pendingDotsTrialBrief = null }) {
                        Text("取消", color = palette.textSecondary)
                    }
                },
            )
        }

        // 设置草稿外层关闭确认：遮罩点击 / 面板下拉关闭时与页内守卫对齐
        val guardedCloseAction = pendingSettingsClose
        if (guardedCloseAction != null) {
            AlertDialog(
                onDismissRequest = { pendingSettingsClose = null },
                containerColor = palette.surfaceElevated,
                titleContentColor = palette.textPrimary,
                textContentColor = palette.textSecondary,
                title = { Text("放弃未保存的修改？") },
                text = {
                    Text("当前设置页有尚未保存的文本或密钥草稿，关闭抽屉后将丢失（已切换的开关已生效）。")
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            settingsDirty = false
                            pendingSettingsClose = null
                            guardedCloseAction()
                        },
                    ) {
                        Text("放弃并关闭", color = palette.danger)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pendingSettingsClose = null }) {
                        Text("继续编辑", color = palette.textPrimary)
                    }
                },
            )
        }
    }
}

/**
 * 主对话极简手机操控态条（仅在实操模式或操控执行中出现）：
 * 中性黑白灰单行胶囊，不引入无限动画；点击右侧即可切换干跑/实操或一键急停。
 */
@Composable
private fun CuaInlineModeStrip(
    state: CuaPhoneControlUiState,
    onToggleMode: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalXiaoDPalette.current
    val isLive = state.mode == com.xiaod.agent.core.cua.ExecutionMode.LIVE
    val toggleEnabled = state.canSwitchMode && (isLive || state.canEnterLive)
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        shape = RoundedCornerShape(18.dp),
        color = palette.surfaceSoft,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = state.controlStripLabel,
                style = XiaoDType.meta,
                color = palette.textPrimary,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            TextButton(
                onClick = onToggleMode,
                enabled = toggleEnabled,
                modifier = Modifier.defaultMinSize(minHeight = XiaoDHitTarget.standard),
            ) {
                Text(
                    text = if (isLive) "切为干跑" else "切为实操",
                    style = XiaoDType.meta,
                    color = if (toggleEnabled) palette.textSecondary else palette.textMuted,
                    maxLines = 1,
                    softWrap = false,
                )
            }
            TextButton(
                onClick = onStop,
                modifier = Modifier.defaultMinSize(minHeight = XiaoDHitTarget.standard),
            ) {
                Text(
                    text = "停止",
                    style = XiaoDType.meta,
                    color = palette.danger,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}
