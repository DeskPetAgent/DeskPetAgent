package com.xiaod.agent.ui

import android.Manifest
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.xiaod.agent.core.AppGraph
import com.xiaod.agent.core.cua.CuaVisionCaptureChannel
import com.xiaod.agent.core.cua.CuaVisionSettingsPolicy
import com.xiaod.agent.core.cua.VisionStreamRuntimeRegistry
import com.xiaod.agent.core.cua.XiaoDAccessibilityService
import com.xiaod.agent.core.llm.DeepSeekEndpointPolicy
import com.xiaod.agent.core.model.ActionSource
import com.xiaod.agent.core.model.TaskAction
import com.xiaod.agent.core.model.ThemeMode
import com.xiaod.agent.core.voice.VoiceStandbyState
import com.xiaod.agent.service.ScreenVisionStreamService
import com.xiaod.agent.ui.theme.XiaoDTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val highlightedTaskId = mutableStateOf<String?>(null)
    private val permissionRefreshTick = mutableIntStateOf(0)

    /** R3 P3-02：确认卡（中断核对卡 + 普通确认卡）提交失败/异常时递增，驱动 Compose 复位 submitting 防连点锁。 */
    private val cardSubmitResetNonce = mutableIntStateOf(0)
    private lateinit var requestNotificationPermission: androidx.activity.result.ActivityResultLauncher<String>
    private lateinit var requestAudioPermission: androidx.activity.result.ActivityResultLauncher<String>
    private var pendingVoiceAction: PendingVoiceActionType? = null
    private var highlightJob: Job? = null
    private val uiPrefs by lazy { getSharedPreferences("xiaod_ui_prefs", MODE_PRIVATE) }
    @Volatile
    private var cuaVisionTestSeq = 0L
    @Volatile
    private var deepSeekTestSeq = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        AppGraph.init(applicationContext)
        pendingVoiceAction = PendingVoiceActionType.fromPersistedKey(
            savedInstanceState?.getString(KEY_PENDING_VOICE_ACTION),
        )

        requestNotificationPermission = registerForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) {
            permissionRefreshTick.intValue += 1
        }
        requestAudioPermission = registerForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { granted ->
            permissionRefreshTick.intValue += 1
            val action = pendingVoiceAction
            pendingVoiceAction = null
            val effectiveGranted = granted && hasMicrophonePermission()
            if (effectiveGranted) {
                AppGraph.voice.onMicrophonePermissionChanged(true)
                executePendingVoiceAction(action)
            } else {
                AppGraph.voice.onMicrophonePermissionChanged(false)
                toast(
                    if (granted) {
                        "系统权限管理中麦克风被禁止，请前往权限设置允许"
                    } else {
                        "未授予麦克风权限；语音待命不会启动，也不会回退云端"
                    },
                )
            }
        }

        // T1-5 / G1-08：数据库初始化/迁移失败显性提示，消灭「界面在、写库无反应」静默僵尸态。
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                AppGraph.repository.initError.collectLatest { msg ->
                    if (!msg.isNullOrBlank()) toast(msg)
                }
            }
        }

        handleIntent(intent)

        setContent {
            var themeMode by remember { mutableStateOf(AppGraph.prefs.themeMode) }
            val systemDark = isSystemInDarkTheme()
            val darkTheme = when (themeMode) {
                ThemeMode.SYSTEM -> systemDark
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            XiaoDTheme(darkTheme = darkTheme) {
                val snapshot by AppGraph.repository.snapshot.collectAsStateWithLifecycle()
                val events by AppGraph.repository.events.collectAsStateWithLifecycle()
                val steps by AppGraph.repository.steps.collectAsStateWithLifecycle()
                val history by AppGraph.repository.history.collectAsStateWithLifecycle()
                val chatMessages by AppGraph.repository.chatMessages.collectAsStateWithLifecycle()
                val usageRecords by AppGraph.llm.usageRecords.collectAsStateWithLifecycle()
                val voiceState by AppGraph.voice.snapshot.collectAsStateWithLifecycle()
                val audioLevels by AppGraph.voice.audioLevels.collectAsStateWithLifecycle()
                val partialTranscript by AppGraph.voice.partialTranscript.collectAsStateWithLifecycle()
                val speakingMessageId by AppGraph.voice.speakingMessageId.collectAsStateWithLifecycle()
                val cuaMode by AppGraph.cuaOrchestrator.mode.collectAsStateWithLifecycle()
                val cuaLastSummary by AppGraph.cuaOrchestrator.lastSnapshotSummary.collectAsStateWithLifecycle()
                val cuaEastmoneyResult by AppGraph.cuaOrchestrator.eastmoneyResult.collectAsStateWithLifecycle()
                val cuaRunning by AppGraph.cuaOrchestrator.running.collectAsStateWithLifecycle()
                val cuaIndexedApps by AppGraph.cuaOrchestrator.indexedAppCount.collectAsStateWithLifecycle()
                val cuaAppIndexLoaded by AppGraph.cuaOrchestrator.appIndexLoaded.collectAsStateWithLifecycle()
                val accessibilityServiceConnected by XiaoDAccessibilityService.connected.collectAsStateWithLifecycle()
                val permTick = permissionRefreshTick.intValue

                var permissions by remember { mutableStateOf(readPermissionState()) }
                // 无障碍服务异步绑定/解绑或运行时权限弹窗返回时立即重读系统状态，消除 UI-P1-7 enabled/connected 失步。
                LaunchedEffect(accessibilityServiceConnected, permTick) {
                    permissions = readPermissionState()
                }
                val effectivePermissions = permissions.copy(
                    accessibilityEnabled = permissions.accessibilityEnabled || accessibilityServiceConnected,
                    accessibilityConnected = accessibilityServiceConnected,
                )
                var focusExperiment by remember { mutableStateOf(AppGraph.prefs.focusNotificationExperiment) }
                var promotedLiveUpdate by remember { mutableStateOf(AppGraph.prefs.promotedLiveUpdate) }
                var deepSeekConfig by remember { mutableStateOf(readDeepSeekConfig()) }
                var deepSeekTestState by remember { mutableStateOf(DeepSeekTestUiState()) }
                var cuaVisionConfig by remember { mutableStateOf(readCuaVisionConfig()) }
                var cuaVisionTestState by remember { mutableStateOf(DeepSeekTestUiState()) }
                var dotsState by remember { mutableStateOf(AppGraph.prefs.dotsUiState()) }
                val streamUiStatus by VisionStreamRuntimeRegistry.uiStatus.collectAsStateWithLifecycle()
                var streamConsentInFlight by remember { mutableStateOf(false) }
                val uncertainSubmitResetNonce = cardSubmitResetNonce.intValue
                val screenStreamConsentLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartActivityForResult(),
                ) { result ->
                    streamConsentInFlight = false
                    val data = result.data
                    if (result.resultCode == RESULT_OK && data != null) {
                        AppGraph.prefs.cuaVisionCaptureChannel = CuaVisionCaptureChannel.MEDIA_PROJECTION_STREAM
                        // 用户显式授权成功 → 解除隐私阻断；投屏流仅在本机做变化检测，外发图仍只走窗口级核验帧。
                        VisionStreamRuntimeRegistry.unblockImageEgressByExplicitUserOptIn()
                        // 授权 Intent 仅经进程内单次交接盒交给专属前台服务（先 startForeground 后 getMediaProjection）。
                        val accepted = ScreenVisionStreamService.startWithToken(
                            applicationContext,
                            result.resultCode,
                            data,
                            AppGraph.prefs.cuaVisionStreamIntervalMs,
                        )
                        cuaVisionConfig = readCuaVisionConfig()
                        toast(
                            if (accepted) "正在启动高速画面流，实际状态请查看画面流卡片"
                            else "未能启动高速画面流，请查看画面流卡片",
                        )
                    } else {
                        // 用户拒绝录屏授权：不默默改走无障碍继续截屏外发！置隐私阻断并切纯文本树（0 截图外发）。
                        AppGraph.prefs.cuaVisionCaptureChannel = CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW
                        // R3 P2-4：拒绝录屏属显式用户意图，显式全清交接盒内未消费令牌。
                        VisionStreamRuntimeRegistry.clearPendingTokenHandoff()
                        VisionStreamRuntimeRegistry.blockImageEgressForUserRevocation(
                            "未授予屏幕录制权限：已暂停一切截图外发（仅使用纯文本树），重新授权或显式开启窗口视觉后恢复",
                        )
                        runCatching {
                            applicationContext.stopService(
                                Intent(applicationContext, ScreenVisionStreamService::class.java),
                            )
                        }
                        cuaVisionConfig = readCuaVisionConfig()
                        toast("未授予录屏权限：已暂停所有截图外发（仅纯文本）；如需窗口截图请重新点选「无障碍窗口」选项")
                    }
                }
                val cuaPhoneState = CuaPhoneControlUiState(
                    mode = cuaMode,
                    accessibilityEnabled = effectivePermissions.accessibilityEnabled,
                    accessibilityConnected = effectivePermissions.accessibilityConnected,
                    lastSnapshotSummary = cuaLastSummary,
                    eastmoneyResult = cuaEastmoneyResult,
                    indexedAppCount = cuaIndexedApps,
                    running = cuaRunning,
                    appIndexLoaded = cuaAppIndexLoaded,
                    visionEnabled = cuaVisionConfig.enabled,
                    visionCaptureChannel = cuaVisionConfig.captureChannel,
                    streamRunning = streamUiStatus.running,
                    streamSessionActive = streamUiStatus.sessionActive || streamUiStatus.running,
                    streamImageEgressBlocked = streamUiStatus.imageEgressBlocked,
                    streamStatusMessage = streamUiStatus.message,
                )
                val isCuaManagedTask = remember(snapshot.taskId, snapshot.confirmation?.id, cuaRunning) {
                    snapshot.taskId?.let { AppGraph.cuaOrchestrator.managesTask(it) } == true
                }
                val voiceCapability = remember(permissions.microphone) { AppGraph.voice.capability() }

                val lifecycleOwner = LocalLifecycleOwner.current
                DisposableEffect(lifecycleOwner) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_RESUME) {
                            permissions = readPermissionState()
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                }

                MainScreen(
                    snapshot = snapshot,
                    events = events,
                    steps = steps,
                    history = history,
                    chatMessages = chatMessages,
                    usageRecords = usageRecords,
                    themeMode = themeMode,
                    deepSeekConfig = deepSeekConfig,
                    deepSeekTestState = deepSeekTestState,
                    cuaVisionConfig = cuaVisionConfig.copy(
                        streamRunning = streamUiStatus.running,
                        streamSessionActive = streamUiStatus.sessionActive || streamUiStatus.running,
                        streamImageEgressBlocked = streamUiStatus.imageEgressBlocked,
                        streamStatusMessage = streamUiStatus.message,
                    ),
                    cuaVisionTestState = cuaVisionTestState,
                    voiceState = voiceState,
                    audioLevels = audioLevels,
                    partialTranscript = partialTranscript,
                    speakingMessageId = speakingMessageId,
                    voiceCapability = voiceCapability,
                    dotsState = dotsState,
                    permissions = effectivePermissions,
                    cuaPhoneState = cuaPhoneState,
                    isCuaManagedTask = isCuaManagedTask,
                    onOpenAccessibilitySettings = { openAccessibilitySettings() },
                    onOpenAppInfoSettings = { openAppInfoSettings() },
                    onSetCuaMode = { mode ->
                        when {
                            AppGraph.cuaOrchestrator.running.value -> {
                                toast("手机操控执行中，请先停止后再切换模式")
                            }
                            mode == com.xiaod.agent.core.cua.ExecutionMode.LIVE &&
                                (!isAccessibilityServiceEnabled() || !XiaoDAccessibilityService.isConnected()) -> {
                                toast("无障碍服务未连接，暂不可切换为实操模式")
                            }
                            else -> AppGraph.cuaOrchestrator.setMode(mode)
                        }
                    },
                    onCuaEmergencyStop = { AppGraph.cuaOrchestrator.emergencyStop() },
                    onCuaObservePage = { AppGraph.cuaOrchestrator.observeCurrentPageSummary() },
                    onCuaEastmoneyRead = { AppGraph.cuaOrchestrator.runEastmoneyQuickCheck() },
                    onRefreshCuaAppIndex = { AppGraph.cuaOrchestrator.refreshInstalledAppIndexAsync() },
                    highlightedTaskId = highlightedTaskId.value,
                    focusExperiment = focusExperiment,
                    promotedLiveUpdate = promotedLiveUpdate,
                    onSelectTheme = { mode ->
                        AppGraph.prefs.themeMode = mode
                        themeMode = mode
                    },
                    onRequestNotification = ::requestNotifications,
                    onOpenNotificationSettings = ::openNotificationSettings,
                    onOpenPromotedSettings = ::openPromotedSettings,
                    onToggleFocus = { enabled ->
                        AppGraph.prefs.focusNotificationExperiment = enabled
                        focusExperiment = enabled
                        com.xiaod.agent.service.VoiceStandbyService.redrawVoice(AppGraph.voice.snapshot.value)
                        if (snapshot.listening || snapshot.phase.isActive) {
                            AppGraph.notifications.render(snapshot)
                        }
                    },
                    onTogglePromoted = { enabled ->
                        AppGraph.prefs.promotedLiveUpdate = enabled
                        promotedLiveUpdate = enabled
                        com.xiaod.agent.service.VoiceStandbyService.redrawVoice(AppGraph.voice.snapshot.value)
                        if (snapshot.listening || snapshot.phase.isActive) {
                            AppGraph.notifications.render(snapshot)
                        }
                    },
                    onDemoAction = ::handleDemoAction,
                    onSubmitMessage = { prompt ->
                        AppGraph.init(applicationContext)
                        AppGraph.engine.submitUserMessage(prompt)
                    },
                    onStartTaskWithPrompt = { prompt ->
                        AppGraph.init(applicationContext)
                        AppGraph.engine.startDemoTask(prompt)
                    },
                    onResolveAction = ::resolveTaskAction,
                    onCancelTask = {
                        AppGraph.init(applicationContext)
                        AppGraph.engine.cancelActiveTask(ActionSource.DIALOG_RECOVERY)
                    },
                    uncertainSubmitResetNonce = uncertainSubmitResetNonce,
                    onResolveUncertain = { verifiedSucceeded, taskId, confirmationId ->
                        AppGraph.init(applicationContext)
                        AppGraph.engine.resolveUncertainRecovery(
                            taskId = taskId,
                            confirmationId = confirmationId,
                            verifiedSucceeded = verifiedSucceeded,
                            source = ActionSource.DIALOG_RECOVERY,
                            onResult = { applied ->
                                if (!applied) {
                                    runOnUiThread {
                                        cardSubmitResetNonce.intValue += 1
                                        toast("本次核对未生效：卡片或任务状态可能已变化，未执行任何动作；可重试或点「中止并取消」结束核对")
                                    }
                                }
                            },
                        )
                    },
                    onNewChat = {
                        AppGraph.init(applicationContext)
                        AppGraph.voice.stopReadAloud()
                        AppGraph.engine.startNewConversation()
                    },
                    onSelectHistoryTask = { taskId ->
                        AppGraph.init(applicationContext)
                        AppGraph.voice.stopReadAloud()
                        AppGraph.engine.selectHistoryTask(taskId)
                    },
                    onMicClick = ::onInputBarMicClick,
                    onCancelDictation = ::cancelDictationOnly,
                    onMicLongClick = ::toggleVoiceStandby,
                    onCommitVoice = { prefix, onSubmitted ->
                        AppGraph.voice.commitCurrentCommand(prefix, onSubmitted)
                    },
                    onStopVoiceToDraft = { onResult ->
                        AppGraph.voice.stopCommandToDraft(onResult)
                    },
                    onToggleSpeakMessage = { messageId, content ->
                        AppGraph.voice.toggleReadAloud(messageId, content)
                    },
                    onSingleTurnVoice = ::listenOnceVoice,
                    onToggleVoiceStandby = ::setVoiceStandby,
                    onRequestMicrophone = ::requestMicrophoneForStandby,
                    onOpenMicrophoneSettings = ::openMicrophoneSettings,
                    onGoHome = ::goHome,
                    onSaveDeepSeek = save@{ key, baseUrl, model, offline ->
                        val currentConfig = AppGraph.prefs.deepSeekConfig()
                        val decision = DeepSeekEndpointPolicy.evaluateSave(
                            currentBaseUrl = AppGraph.prefs.deepSeekBaseUrl,
                            newBaseUrl = baseUrl,
                            newModel = model,
                            newKeyInput = key,
                            hasKey = currentConfig.hasKey,
                        )
                        if (!decision.allowed) {
                            // 校验失败不写任何 prefs、不清旧状态，UI 保留 Key 草稿。
                            toast(decision.error ?: "DeepSeek 配置不合法")
                            return@save false
                        }
                        // 原子顺序：先加密保存新 Key（失败即止，不写 URL），再写 Base URL / 模型 / 离线开关。
                        val saveError = runCatching {
                            if (decision.keyMustBeSaved) {
                                AppGraph.prefs.saveDeepSeekKey(
                                    decision.effectiveKey,
                                    boundBaseUrl = decision.normalizedBaseUrl,
                                )
                            }
                            AppGraph.prefs.deepSeekBaseUrl = decision.normalizedBaseUrl
                            AppGraph.prefs.deepSeekModel = decision.normalizedModel
                            AppGraph.prefs.deepSeekOfflineMode = offline
                        }.exceptionOrNull()
                        deepSeekTestSeq++
                        deepSeekConfig = readDeepSeekConfig()
                        deepSeekTestState = DeepSeekTestUiState()
                        if (saveError == null) {
                            AppGraph.engine.onProviderConfigChanged()
                            toast("DeepSeek 配置已保存")
                            true
                        } else {
                            toast("DeepSeek 配置保存失败：${saveError.javaClass.simpleName}")
                            false
                        }
                    },
                    onClearDeepSeekKey = {
                        val clearError = runCatching { AppGraph.prefs.clearDeepSeekKey() }.exceptionOrNull()
                        if (clearError == null) {
                            deepSeekTestSeq++
                            deepSeekConfig = readDeepSeekConfig()
                            deepSeekTestState = DeepSeekTestUiState()
                            AppGraph.engine.onProviderConfigChanged()
                            toast("已清空 DeepSeek API Key")
                        } else {
                            toast("清空 API Key 失败，请重试")
                        }
                    },
                    onTestDeepSeek = {
                        val seq = ++deepSeekTestSeq
                        deepSeekTestState = DeepSeekTestUiState(testing = true)
                        AppGraph.engine.testDeepSeekConnection { result ->
                            runOnUiThread {
                                if (isDestroyed || isFinishing) return@runOnUiThread
                                if (seq != deepSeekTestSeq) return@runOnUiThread
                                deepSeekTestState = DeepSeekTestUiState(
                                    testing = false,
                                    success = result.success,
                                    message = result.message,
                                    latencyMs = result.latencyMs,
                                )
                            }
                        }
                    },
                    onToggleOfflineMode = { offline ->
                        AppGraph.prefs.deepSeekOfflineMode = offline
                        deepSeekTestSeq++
                        deepSeekConfig = readDeepSeekConfig()
                        deepSeekTestState = DeepSeekTestUiState()
                        AppGraph.engine.onProviderConfigChanged()
                        toast(if (offline) "已切换为离线模拟模式" else "已关闭离线模拟模式")
                    },
                    onToggleCrossTaskContext = { allowed ->
                        AppGraph.prefs.allowCrossTaskContext = allowed
                        deepSeekConfig = readDeepSeekConfig()
                    },
                    onToggleCuaVision = { enabled ->
                        AppGraph.prefs.cuaVisionEnabled = enabled
                        if (enabled) {
                            // 用户显式开启视觉开关 → 明确知情同意窗口级脱敏图像采集，解除隐私阻断。
                            VisionStreamRuntimeRegistry.unblockImageEgressByExplicitUserOptIn(
                                "已显式开启视觉模型（窗口级脱敏图像）",
                            )
                        } else {
                            ScreenVisionStreamService.stop(
                                applicationContext,
                                "视觉模型已关闭，高速画面流已停止并释放授权",
                            )
                        }
                        cuaVisionTestSeq++
                        cuaVisionConfig = readCuaVisionConfig()
                        cuaVisionTestState = DeepSeekTestUiState()
                        // 立即中止在途 CUA 视觉任务与待确认续跑，防止切换开关后继续使用旧凭据或旧视觉状态。
                        AppGraph.cuaOrchestrator.emergencyStop()
                        toast(
                            if (enabled) {
                                "已启用视觉 / 快脑模型；请确认 Base URL、模型名与 API Key 已保存并测试"
                            } else {
                                "已关闭视觉 / 快脑模型，仅使用无障碍树与 DeepSeek"
                            },
                        )
                    },
                    onSaveCuaVision = save@{ preset, key, baseUrl, model ->
                        val current = AppGraph.prefs.cuaVisionConfig()
                        val decision = CuaVisionSettingsPolicy.evaluateSave(current, baseUrl, model, key)
                        if (!decision.allowed) {
                            toast(decision.error?.message ?: "视觉模型配置不合法")
                            return@save false
                        }
                        val saveError = runCatching {
                            if (decision.keyMustBeSaved) {
                                AppGraph.prefs.saveCuaVisionKey(decision.effectiveKey, decision.normalizedBaseUrl)
                            }
                            AppGraph.prefs.cuaVisionPreset = preset
                            AppGraph.prefs.cuaVisionBaseUrl = decision.normalizedBaseUrl
                            AppGraph.prefs.cuaVisionModel = decision.normalizedModel
                        }.exceptionOrNull()
                        cuaVisionTestSeq++
                        cuaVisionConfig = readCuaVisionConfig()
                        cuaVisionTestState = DeepSeekTestUiState()
                        if (saveError == null) {
                            AppGraph.cuaOrchestrator.emergencyStop()
                            toast("视觉模型配置已保存")
                            true
                        } else {
                            toast("视觉模型配置保存失败：${saveError.javaClass.simpleName}")
                            false
                        }
                    },
                    onClearCuaVisionKey = {
                        val clearError = runCatching { AppGraph.prefs.clearCuaVisionKey() }.exceptionOrNull()
                        if (clearError == null) {
                            cuaVisionTestSeq++
                            cuaVisionConfig = readCuaVisionConfig()
                            cuaVisionTestState = DeepSeekTestUiState()
                            AppGraph.cuaOrchestrator.emergencyStop()
                            toast("已清空视觉模型 API Key")
                        } else {
                            toast("清空视觉模型 API Key 失败，请重试")
                        }
                    },
                    onTestCuaVision = {
                        val seq = ++cuaVisionTestSeq
                        cuaVisionTestState = DeepSeekTestUiState(testing = true)
                        AppGraph.engine.testCuaVisionConnection { result ->
                            runOnUiThread {
                                if (isDestroyed || isFinishing) return@runOnUiThread
                                if (seq != cuaVisionTestSeq) return@runOnUiThread
                                cuaVisionTestState = DeepSeekTestUiState(
                                    testing = false,
                                    success = result.success,
                                    message = result.message,
                                    latencyMs = result.latencyMs,
                                )
                            }
                        }
                    },
                    onSetCuaVisionTriggerMode = { triggerMode ->
                        AppGraph.prefs.cuaVisionTriggerMode = triggerMode
                        cuaVisionConfig = readCuaVisionConfig()
                        toast(
                            if (triggerMode == com.xiaod.agent.core.cua.CuaVisionTriggerMode.ALWAYS_VISION) {
                                "已开启每步附图（直连）：敏感/截断/受保护页仍强制拦截"
                            } else {
                                "已切回按需兜底触发策略"
                            },
                        )
                    },
                    onSetCuaVisionCaptureChannel = { channel ->
                        AppGraph.prefs.cuaVisionCaptureChannel = channel
                        if (channel == CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW) {
                            // 用户显式点选无障碍窗口通道：停高速流，同时按显式选择解除隐私阻断（允许窗口级核验截屏）。
                            ScreenVisionStreamService.stop(
                                applicationContext,
                                "已切回无障碍窗口通道，高速画面流已停止",
                            )
                            VisionStreamRuntimeRegistry.unblockImageEgressByExplicitUserOptIn(
                                "已显式选择无障碍窗口（350ms）采集通道",
                            )
                            toast("已切回无障碍窗口（350ms）采集通道")
                        } else if (!streamUiStatus.running) {
                            // 无有效高速流授权时不自动弹窗，诚实告知本地变化检测未启动。
                            toast("已选择高速画面流；请点击「开启高速画面流授权」，未授权前不会自动开启本地变化检测")
                        }
                        cuaVisionConfig = readCuaVisionConfig()
                    },
                    onRequestStreamAuthorization = {
                        // P2-4：会话存活但画面暂不可见（running=false, sessionActive=true）时，若用户显式重新授权，服务会以新令牌完整重启接管；
                        // 此处只防并发重复弹授权框，不再因 running=false 放行后又静默吞令牌。
                        when {
                            streamConsentInFlight -> Unit
                            else -> {
                                val manager = getSystemService(MediaProjectionManager::class.java)
                                if (manager == null) {
                                    toast("系统不支持屏幕录制授权，已保持无障碍窗口通道")
                                } else {
                                    streamConsentInFlight = true
                                    runCatching {
                                        screenStreamConsentLauncher.launch(manager.createScreenCaptureIntent())
                                    }.onFailure { error ->
                                        streamConsentInFlight = false
                                        toast("调起系统录屏授权失败（${error.javaClass.simpleName}），请稍后重试")
                                    }
                                }
                            }
                        }
                    },
                    onStopScreenStream = {
                        // 用户主动点「停止画面流」：停流并置隐私阻断，绝不默默改走无障碍继续截屏外发。
                        // R3 P2-4：显式用户停止 → 显式全清交接盒内未消费令牌。
                        VisionStreamRuntimeRegistry.clearPendingTokenHandoff()
                        VisionStreamRuntimeRegistry.blockImageEgressForUserRevocation(
                            "你已停止画面共享：重新授权或显式开启窗口视觉前，不再外发任何截图（仅使用纯文本树）",
                        )
                        runCatching {
                            applicationContext.stopService(
                                Intent(applicationContext, ScreenVisionStreamService::class.java),
                            )
                        }
                        cuaVisionConfig = readCuaVisionConfig()
                        toast("已停止画面共享，并暂停后续一切截图外发（重新授权或显式选窗口通道后恢复）")
                    },
                    onToggleDotsPause = { paused ->
                        AppGraph.prefs.dotsPaused = paused
                        dotsState = AppGraph.prefs.dotsUiState()
                        toast(if (paused) "已全局暂停小 D Dots（记忆已保留）" else "已恢复小 D Dots 运行")
                    },
                    onToggleDotsSchedule = { id, enabled ->
                        val updated = AppGraph.prefs.dotsSchedules().map { item ->
                            if (item.id == id) {
                                item.copy(
                                    enabled = enabled,
                                    lastRunSummary = if (enabled) "已启用 · 等待下一次调度" else "已关闭 · 可随时启用",
                                )
                            } else {
                                item
                            }
                        }
                        AppGraph.prefs.saveDotsSchedules(updated)
                        dotsState = AppGraph.prefs.dotsUiState()
                    },
                    onAddDotsSchedule = { title, cadence, brief, budgetMinutes ->
                        val existing = AppGraph.prefs.dotsSchedules()
                        val newItem = DotsScheduleItem(
                            id = "sched_${System.currentTimeMillis()}",
                            title = title,
                            cadence = cadence,
                            brief = brief,
                            enabled = true,
                            budgetMinutes = budgetMinutes,
                            lastRunSummary = "已创建 · 等待接入 VPS 调度",
                        )
                        AppGraph.prefs.saveDotsSchedules(listOf(newItem) + existing)
                        dotsState = AppGraph.prefs.dotsUiState()
                        toast("已添加定时任务：$title")
                    },
                    onDeleteDotsSchedule = { id ->
                        val remaining = AppGraph.prefs.dotsSchedules().filterNot { it.id == id }
                        AppGraph.prefs.saveDotsSchedules(remaining)
                        dotsState = AppGraph.prefs.dotsUiState()
                        toast("已删除定时任务")
                    },
                    onSaveDotsServer = saveDots@{ enabled, mode, url, token, maxMinutes, maxSteps, sandboxOnDemand ->
                        val validation = DotsEndpointPolicy.validate(url, mode)
                        if (!validation.valid) {
                            toast(validation.error ?: "VPS 地址不合法")
                            return@saveDots false
                        }
                        val err = runCatching {
                            if (token != null) {
                                AppGraph.prefs.saveDotsToken(token)
                            }
                            AppGraph.prefs.dotsServerEnabled = enabled
                            AppGraph.prefs.dotsConnectionMode = mode
                            AppGraph.prefs.dotsServerUrl = validation.normalized
                            AppGraph.prefs.dotsMaxRunMinutes = maxMinutes
                            AppGraph.prefs.dotsMaxStepBudget = maxSteps
                            AppGraph.prefs.dotsBrowserSandboxOnDemand = sandboxOnDemand
                        }.exceptionOrNull()
                        dotsState = AppGraph.prefs.dotsUiState()
                        if (err == null) {
                            toast("VPS Dots 配置已保存")
                            true
                        } else {
                            toast("VPS 配置保存失败：${err.javaClass.simpleName}")
                            false
                        }
                    },
                    onClearDotsToken = {
                        runCatching { AppGraph.prefs.clearDotsToken() }
                            .onSuccess {
                                dotsState = AppGraph.prefs.dotsUiState()
                                toast("已清空 VPS 配对密钥")
                            }
                            .onFailure {
                                toast("清空配对密钥失败")
                            }
                    },
                    onSaveDotsMemory = { standingBrief, userNotes ->
                        AppGraph.prefs.dotsStandingBrief = standingBrief
                        AppGraph.prefs.dotsUserNotes = userNotes
                        dotsState = AppGraph.prefs.dotsUiState()
                        toast("已保存长期委托与记忆设定")
                    },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        AppGraph.init(applicationContext)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        AppGraph.init(applicationContext)
        permissionRefreshTick.intValue += 1
        AppGraph.engine.ensureBackgroundService()
        AppGraph.voice.onMicrophonePermissionChanged(hasMicrophonePermission())
        AppGraph.voice.onUserPresent()
        // 配置变更重建后，若暂存的待执行语音动作仍在且权限已具备，消费一次并清空。
        val restoredAction = pendingVoiceAction
        if (restoredAction != null && hasMicrophonePermission()) {
            pendingVoiceAction = null
            executePendingVoiceAction(restoredAction)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingVoiceAction?.let { outState.putString(KEY_PENDING_VOICE_ACTION, it.toPersistedKey()) }
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) {
            AppGraph.voice.stopReadAloud()
        }
        super.onDestroy()
    }

    private fun handleIntent(intent: Intent?) {
        val rawExtra = runCatching { intent?.getStringExtra(EXTRA_TASK_ID) }.getOrNull()
        val dataString = runCatching { intent?.data?.toString() }.getOrNull()
        val reopenNonce = runCatching { intent?.getStringExtra(VoiceReopenNonce.EXTRA) }.getOrNull()
        when (val route = parseMainRoute(intent?.action, dataString, rawExtra)) {
            MainRoute.ReopenVoice -> {
                if (VoiceReopenNonce.isValid(reopenNonce)) {
                    handleVoiceReopenRoute()
                } else {
                    android.util.Log.w(TAG, "拒绝缺少本进程合法凭据的语音重开意图")
                }
            }
            MainRoute.VoiceCurrent -> Unit
            is MainRoute.OpenTask -> openTaskFromRoute(route.taskId)
            MainRoute.DefaultOpen -> Unit
        }
    }

    private fun handleVoiceReopenRoute() {
        AppGraph.init(applicationContext)
        if (isKeyguardLocked()) {
            toast("设备已锁定，请解锁后继续语音待命")
            return
        }
        ensureMicrophone(PendingVoiceActionType.VOICE_REOPEN)
    }

    private fun openTaskFromRoute(taskId: String) {
        AppGraph.init(applicationContext)
        highlightJob?.cancel()
        highlightJob = lifecycleScope.launch {
            val selected = try {
                AppGraph.engine.selectHistoryTaskAwait(taskId)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                false
            }
            if (!selected) {
                if (highlightedTaskId.value == taskId) highlightedTaskId.value = null
                toast("未找到该任务，可能已被清理")
                return@launch
            }
            highlightedTaskId.value = taskId
            delay(HIGHLIGHT_CLEAR_DELAY_MS)
            if (highlightedTaskId.value == taskId) highlightedTaskId.value = null
        }
    }

    private fun isKeyguardLocked(): Boolean =
        runCatching { getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true }
            .getOrDefault(false)

    private fun executePendingVoiceAction(type: PendingVoiceActionType?) {
        when (type) {
            PendingVoiceActionType.VOICE_STANDBY,
            PendingVoiceActionType.VOICE_REOPEN,
            -> AppGraph.voice.startStandby()

            PendingVoiceActionType.SINGLE_TURN_VOICE -> AppGraph.voice.listenOnce()
            null -> Unit
        }
    }

    private fun hasMicrophonePermission(): Boolean =
        com.xiaod.agent.core.voice.SherpaOnnxVoiceEngine.hasMicrophonePermission(this)

    private fun ensureMicrophone(type: PendingVoiceActionType) {
        if (hasMicrophonePermission()) {
            executePendingVoiceAction(type)
            return
        }
        pendingVoiceAction = type
        requestAudioPermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun onInputBarMicClick() {
        val state = AppGraph.voice.snapshot.value.state
        if (state == VoiceStandbyState.LISTENING_COMMAND || state == VoiceStandbyState.WAKE_ACK) {
            AppGraph.voice.cancelCurrentCommand()
        } else {
            listenOnceVoice()
        }
    }

    /** 录音胶囊左侧 `×` 专用取消入口：永远只中止收音/清理模拟在听状态，绝不反向拉起真实麦克风采集（UI-P1-8）。 */
    private fun cancelDictationOnly() {
        AppGraph.voice.cancelCurrentCommand()
        if (AppGraph.repository.snapshot.value.listening) {
            lifecycleScope.launch {
                if (AppGraph.repository.awaitReadySafely()) {
                    AppGraph.repository.setListening(false)
                }
            }
        }
    }

    private fun toggleVoiceStandby() {
        val state = AppGraph.voice.snapshot.value.state
        val running = when (state) {
            VoiceStandbyState.STARTING,
            VoiceStandbyState.STANDBY,
            VoiceStandbyState.WAKE_ACK,
            VoiceStandbyState.LISTENING_COMMAND,
            VoiceStandbyState.PROCESSING,
            VoiceStandbyState.AWAITING_CONFIRM_SPEAKING,
            -> true

            else -> false
        }
        if (running) {
            AppGraph.voice.stopStandby()
        } else {
            ensureMicrophone(PendingVoiceActionType.VOICE_STANDBY)
        }
    }

    private fun setVoiceStandby(enabled: Boolean) {
        if (enabled) {
            ensureMicrophone(PendingVoiceActionType.VOICE_STANDBY)
        } else {
            AppGraph.voice.stopStandby()
        }
    }

    private fun requestMicrophoneForStandby() {
        ensureMicrophone(PendingVoiceActionType.VOICE_STANDBY)
    }

    private fun listenOnceVoice() {
        val state = AppGraph.voice.snapshot.value.state
        if (state == VoiceStandbyState.STARTING ||
            state == VoiceStandbyState.PROCESSING ||
            state == VoiceStandbyState.AWAITING_CONFIRM_SPEAKING ||
            state == VoiceStandbyState.WAKE_ACK ||
            state == VoiceStandbyState.LISTENING_COMMAND
        ) {
            toast("当前语音交互还没结束，请稍候")
            return
        }
        ensureMicrophone(PendingVoiceActionType.SINGLE_TURN_VOICE)
    }

    private fun openMicrophoneSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            "package:$packageName".toUri(),
        )
        startActivitySafely(intent)
    }

    private fun readDeepSeekConfig(): DeepSeekUiConfig {
        val config = AppGraph.prefs.deepSeekConfig()
        return DeepSeekUiConfig(
            hasKey = config.hasKey,
            maskedKey = config.maskedKey,
            baseUrl = config.normalizedBaseUrl,
            model = config.normalizedModel,
            offlineMode = config.offlineMode,
            allowCrossTaskContext = AppGraph.prefs.allowCrossTaskContext,
            urlValid = config.urlValid,
            bindingValid = config.bindingValid,
        )
    }

    private fun readCuaVisionConfig(): CuaVisionUiConfig {
        val config = AppGraph.prefs.cuaVisionConfig()
        return CuaVisionUiConfig(
            enabled = config.enabled,
            preset = config.preset,
            hasKey = config.hasKey,
            maskedKey = config.maskedKey,
            baseUrl = config.normalizedBaseUrl,
            model = config.normalizedModel,
            urlValid = config.urlValid,
            bindingValid = config.bindingValid,
            captureChannel = config.captureChannel,
            triggerMode = config.triggerMode,
            streamIntervalMs = config.normalizedStreamIntervalMs,
            streamRunning = VisionStreamRuntimeRegistry.uiStatus.value.running,
            streamSessionActive = VisionStreamRuntimeRegistry.uiStatus.value.sessionActive ||
                VisionStreamRuntimeRegistry.uiStatus.value.running,
            streamImageEgressBlocked = VisionStreamRuntimeRegistry.uiStatus.value.imageEgressBlocked,
            streamStatusMessage = VisionStreamRuntimeRegistry.uiStatus.value.message,
        )
    }

    private fun readPermissionState(): PermissionState {
        val notifications = NotificationManagerCompat.from(this).areNotificationsEnabled()
        val promotedAvailable = Build.VERSION.SDK_INT >= 36
        val promotedGranted = if (promotedAvailable) {
            runCatching {
                getSystemService(NotificationManager::class.java)?.canPostPromotedNotifications() == true
            }.getOrDefault(false)
        } else {
            false
        }
        return PermissionState(
            notifications = notifications,
            promotedSettingsAvailable = promotedAvailable,
            promotedGranted = promotedGranted,
            microphone = hasMicrophonePermission(),
            accessibilityEnabled = isAccessibilityServiceEnabled(),
            accessibilityConnected = com.xiaod.agent.core.cua.XiaoDAccessibilityService.isConnected(),
        )
    }

    /** 真实检测系统无障碍启用列表里是否包含小 D 的服务（兼容全路径与 `.Sub` 短组件名，如 HyperOS）。 */
    private fun isAccessibilityServiceEnabled(): Boolean {
        val serviceClass = com.xiaod.agent.core.cua.XiaoDAccessibilityService::class.java.name
        val enabled = runCatching {
            Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        }.getOrNull().orEmpty()
        return enabled.split(':').any { entry ->
            com.xiaod.agent.core.cua.AccessibilityEnabledMatcher.matches(entry, packageName, serviceClass)
        }
    }

    private fun openAccessibilitySettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private fun openAppInfoSettings() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(android.net.Uri.fromParts("package", packageName, null))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    private fun requestNotifications() {
        val needsRuntimePermission = Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        if (needsRuntimePermission) {
            if (isNotificationPermissionPermanentlyDenied()) {
                openNotificationSettings()
            } else {
                uiPrefs.edit { putBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, true) }
                requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        } else {
            openNotificationSettings()
        }
    }

    /** Android 13+ 非首次询问且系统不再展示 rationale：视为永久拒绝/不再询问，直接跳系统通知设置。 */
    private fun isNotificationPermissionPermanentlyDenied(): Boolean {
        if (Build.VERSION.SDK_INT < 33) return false
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) return false
        val askedBefore = uiPrefs.getBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, false)
        return askedBefore &&
            !ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun openNotificationSettings() {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        }
        startActivitySafely(intent)
    }

    private fun openPromotedSettings() {
        if (Build.VERSION.SDK_INT < 36) {
            toast("当前系统不支持 Live Update 提升设置")
            return
        }
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        }
        runCatching { startActivity(intent) }
            .onFailure {
                toast("系统没有提供 Live Update 提升设置页")
                openNotificationSettings()
            }
    }

    private fun handleDemoAction(action: DemoAction) {
        AppGraph.init(applicationContext)
        when (action) {
            DemoAction.START -> AppGraph.engine.startDemoTask()
            DemoAction.START_TEST_SINGLE -> AppGraph.engine.startTestScenario(twoActions = false)
            DemoAction.START_TEST_TWO_ACTIONS -> AppGraph.engine.startTestScenario(twoActions = true)
            DemoAction.ADVANCE -> AppGraph.engine.advanceOneStep()
            DemoAction.REQUEST_CONFIRM -> AppGraph.engine.requestDemoConfirmation()
            DemoAction.WAKE -> AppGraph.engine.simulateWakeWord()
            DemoAction.COMPLETE -> AppGraph.engine.completeDemo()
            DemoAction.FAIL -> AppGraph.engine.failDemo()
            DemoAction.CANCEL -> AppGraph.engine.cancelDemo()
            DemoAction.RESET -> AppGraph.engine.resetDemo()
            DemoAction.SIMULATE_INTERRUPT -> AppGraph.engine.simulateExternalInterruption()
            DemoAction.COMPACT_CONTEXT -> AppGraph.engine.compactContext()
        }
    }

    private fun resolveTaskAction(
        action: TaskAction,
        taskId: String,
        confirmationId: String,
        expectedFingerprint: String,
    ) {
        // P1-2：CUA 手动确认后给出明确切回目标应用指引（若当前就在目标前台则立即核对执行，无需切换）。
        val isCuaConfirm = action == TaskAction.CONFIRM &&
            runCatching { AppGraph.cuaOrchestrator.managesTask(taskId) }.getOrDefault(false)
        AppGraph.engine.resolveTaskAction(
            action = action,
            taskId = taskId,
            confirmationId = confirmationId,
            source = ActionSource.IN_APP,
            expectedFingerprint = expectedFingerprint,
            onResult = { applied ->
                // R3 P3-02：普通确认卡 resolveConfirmation 返回未生效（或异常）时同样复位 submitting，
                // 避免「确认执行 / 暂不执行」永久禁用直到卡片重建。
                if (!applied) {
                    runOnUiThread {
                        cardSubmitResetNonce.intValue += 1
                        toast("本次操作未生效：卡片或任务状态可能已变化，未执行任何动作；可重试或点「取消任务」")
                    }
                }
            },
        )
        if (isCuaConfirm) {
            val timeoutSec = com.xiaod.agent.core.cua.CuaTurnOrchestrator.DEFAULT_CONFIRM_RETURN_TIMEOUT_MS / 1_000L
            toast("确认已提交：若未自动执行，请在 ${timeoutSec} 秒内切回目标应用（用最近任务键切回，从目标页直接打开小 D 时按返回键亦可），核对未变后自动执行一次")
        }
    }

    private fun goHome() {
        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        runCatching { startActivity(intent) }
    }

    private fun startActivitySafely(intent: Intent) {
        runCatching { startActivity(intent) }
            .onFailure {
                toast("没有找到对应的系统设置页")
                val details = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    "package:$packageName".toUri(),
                )
                runCatching { startActivity(details) }
            }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    companion object {
        const val EXTRA_TASK_ID = "com.xiaod.agent.extra.OPEN_TASK_ID"
        private const val KEY_PENDING_VOICE_ACTION = "pending_voice_action"
        private const val HIGHLIGHT_CLEAR_DELAY_MS = 4_000L
        private const val KEY_NOTIFICATION_PERMISSION_REQUESTED = "notification_permission_requested"
        private const val TAG = "XiaoDMain"
    }
}
