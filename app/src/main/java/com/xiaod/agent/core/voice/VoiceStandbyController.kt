package com.xiaod.agent.core.voice

import android.app.AppOpsManager
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import com.xiaod.agent.core.AppPreferences
import com.xiaod.agent.core.model.ConfirmationRequest
import com.xiaod.agent.core.model.TaskPhase
import com.xiaod.agent.core.model.TaskSnapshot
import com.xiaod.agent.core.state.TaskStateRepository
import com.xiaod.agent.service.VoiceStandbyService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 亮屏解锁语音待命与直接语音输入控制器。
 *
 * 输入侧优先使用内嵌 Sherpa-ONNX 本地 KWS + 流式 Zipformer 中文 ASR（零云端、零静音窃取焦点），
 * 仅在离线引擎缺失时探测系统 Android 13+ 端侧识别服务，绝不回退云端。
 * 语音只负责唤醒/口述指令并将文字交回 AgentEngine.submitUserMessage；
 * 任务确认严格限定为手动点击屏幕或通知栏卡片，TTS 仅作内容播报与提示，绝不通过语音触发确认。
 */
class VoiceStandbyController(
    private val context: Context,
    private val prefs: AppPreferences,
    private val repository: TaskStateRepository,
    private val submitUserMessage: (String, (String) -> Unit) -> Unit,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val coordinator = VoiceSessionCoordinator(clock)
    private val waveformBuffer = VoiceWaveformBuffer()
    private val _audioLevels = MutableStateFlow(VoiceWaveformBuffer.ZERO_LEVELS)
    val audioLevels: StateFlow<List<Float>> = _audioLevels.asStateFlow()
    private val _partialTranscript = MutableStateFlow("")
    val partialTranscript: StateFlow<String> = _partialTranscript.asStateFlow()
    private val _speakingMessageId = MutableStateFlow<String?>(null)
    val speakingMessageId: StateFlow<String?> = _speakingMessageId.asStateFlow()

    private sealed interface DictationDisposition {
        data class ToDraft(val onResult: (String) -> Unit) : DictationDisposition
        data class Submit(val prefix: String, val onSubmitted: () -> Unit) : DictationDisposition
    }

    private var pendingDictationDisposition: DictationDisposition? = null
    private var dictationFinishFallbackJob: Job? = null
    private val fallbackDictationSegments = mutableListOf<String>()

    private val speech: OnDeviceSpeechRecognizer = OnDeviceSpeechRecognizer(
        context = context,
        onEvent = ::onSpeechEvent,
        onAudioLevel = { level ->
            if (_snapshot.value.state == VoiceStandbyState.LISTENING_COMMAND) {
                waveformBuffer.pushIfAccepting(level)?.let { _audioLevels.value = it }
            }
        },
    )
    private val tts = VoiceTts(context)
    private val audioFocus = VoiceAudioFocus(context)
    private val serviceGate = ServiceGenerationGate<Long>()
    private val restartPolicy = VoiceRestartPolicy()

    private val _snapshot = MutableStateFlow(coordinator.snapshot)
    val snapshot: StateFlow<VoiceSnapshot> = _snapshot.asStateFlow()

    private var receiverRegistered = false
    private var appOpsWatching = false
    private var restartJob: Job? = null
    private var timeoutJob: Job? = null
    private var taskCreationJob: Job? = null

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(receiverContext: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> onScreenOff()
                Intent.ACTION_USER_PRESENT -> onUserPresent()
                Intent.ACTION_SCREEN_ON -> if (!isLocked()) onUserPresent()
            }
        }
    }

    private val appOpsListener = AppOpsManager.OnOpChangedListener { op, packageName ->
        if (packageName == context.packageName && op == AppOpsManager.OPSTR_RECORD_AUDIO) {
            mainHandler.post {
                if (!hasMicrophonePermission() && _snapshot.value.state != VoiceStandbyState.OFF) {
                    onPermissionRevoked()
                }
            }
        }
    }

    init {
        observeTaskState()
    }

    fun capability(): VoiceCapability = VoiceCapabilityProbe.probe(context)

    fun hasMicrophonePermission(): Boolean = SherpaOnnxVoiceEngine.hasMicrophonePermission(context)

    /** 用户在可见页面开启跨应用「小 D 小 D」待命。 */
    fun startStandby() {
        stopReadAloud()
        if (!hasMicrophonePermission()) {
            prefs.voiceStandbyEnabled = false
            syncTransition(VoiceEvent.PERMISSION_REVOKED, "请先在设置中授予麦克风权限", enabled = false)
            return
        }
        val cap = capability()
        if (!cap.usable) {
            prefs.voiceStandbyEnabled = false
            syncTransition(VoiceEvent.UNAVAILABLE, cap.summary, enabled = false)
            return
        }
        if (_snapshot.value.state.isOperational && !coordinator.singleTurnActive) {
            return
        }
        coordinator.resetTaskBinding()
        coordinator.singleTurnActive = false
        coordinator.singleTurnKeepsStandby = false
        coordinator.startFailed = false
        prefs.voiceStandbyEnabled = true
        coordinator.standbyPreferred = true
        coordinator.userStopping = false
        restartPolicy.onReadyOrValidPcm()
        SherpaOnnxVoiceEngine.warmUpAsync(context, kwsOnly = true)
        if (coordinator.serviceActive) {
            // 热服务复用也必须先经 START 同步状态，再从合法 capturing 状态开麦。
            syncTransition(VoiceEvent.START, "正在启动端侧语音待命…")
            if (isLocked()) {
                syncTransition(VoiceEvent.SCREEN_OFF, "锁屏中，解锁后才开始采集")
            } else {
                attemptStandbyCapture()
            }
            return
        }
        syncTransition(VoiceEvent.START, "正在启动端侧语音待命…")
        startVoiceService()
    }

    /** 用户关闭连续待命，或通知栏点按停止。 */
    fun stopStandby(reason: String = "语音待命已关闭") {
        coordinator.userStopping = true
        prefs.voiceStandbyEnabled = false
        coordinator.standbyPreferred = false
        coordinator.singleTurnActive = false
        coordinator.singleTurnKeepsStandby = false
        coordinator.resetTaskBinding()
        restartPolicy.onReadyOrValidPcm()
        shutdownCapture()
        cancelTimers()
        if (_speakingMessageId.value == null) {
            audioFocus.abandon()
            tts.stop()
        }
        syncTransition(VoiceEvent.STOP, reason, enabled = false)
        setRepositoryListening(false)
        coordinator.serviceActive = false
        // 不先 serviceGate.clear()：必须让真实 onDestroy 的 onServiceStopped(token) 通过门卫，
        // 否则它会提前 return，永远跳过 unregisterScreenReceiver/unregisterAppOpsWatcher/tts.shutdown 等清理。
        runCatching { VoiceStandbyService.stop(context) }
        SherpaOnnxVoiceEngine.releaseModelsAsync { speech.isListening }
    }

    /**
     * 应用内输入栏直接点按麦克风：立即开始听指令，无需喊「小 D 小 D」唤醒词。
     * 若连续待命本来开着，说完本次指令后会自动回到连续待命；否则结束并停服务。
     */
    fun listenOnce() {
        stopReadAloud()
        if (!hasMicrophonePermission()) {
            prefs.voiceStandbyEnabled = false
            syncTransition(VoiceEvent.PERMISSION_REVOKED, "请先授予麦克风权限", enabled = false)
            return
        }
        val cap = capability()
        if (!cap.usable) {
            prefs.voiceStandbyEnabled = false
            syncTransition(VoiceEvent.UNAVAILABLE, cap.summary, enabled = false)
            return
        }
        val state = _snapshot.value.state
        if (state == VoiceStandbyState.LISTENING_COMMAND || state == VoiceStandbyState.WAKE_ACK) {
            cancelCurrentCommand()
            return
        }
        coordinator.singleTurnKeepsStandby = coordinator.serviceActive && prefs.voiceStandbyEnabled
        coordinator.standbyPreferred = prefs.voiceStandbyEnabled
        coordinator.singleTurnActive = true
        coordinator.startFailed = false
        restartPolicy.onReadyOrValidPcm()
        if (!coordinator.serviceActive) {
            prefs.voiceStandbyEnabled = false
            coordinator.standbyPreferred = false
            coordinator.userStopping = false
            syncTransition(VoiceEvent.START, "正在启动直接语音输入…", enabled = false)
            startVoiceService()
        } else {
            // 热分支先经 START 让 STOPPED_*/PAUSED_LOCKED 等状态合法化，再走 DIRECT_LISTEN。
            syncTransition(VoiceEvent.START, "正在启动直接语音输入…")
            beginDirectCommandCapture()
        }
    }

    /**
     * 手动点击小蓝圆 ↑：结束本轮录音，刷新尾音并立即提交消息（空内容则安静退回，不发空消息）。
     * 若输入框中原本已有文字，自动拼接后一起发送并回调 [onSubmitted] 清空输入框。
     */
    fun commitCurrentCommand(prefix: String = "", onSubmitted: () -> Unit = {}) {
        if (_snapshot.value.state != VoiceStandbyState.LISTENING_COMMAND) return
        if (coordinator.listeningMode == VoiceListenMode.DICTATION) {
            requestDictationFinish(DictationDisposition.Submit(prefix.trim(), onSubmitted))
            return
        }
        val pending = _partialTranscript.value.trim()
        val combined = VoiceDictationAccumulator.join(listOf(prefix), pending)
        // 明确点 ↑ 时允许发送「不是」等简短回复。只有实际提交时才清除输入框。
        finishCommand(VoiceCommandParser.cleanCommand(combined), onSubmitted)
    }

    /** 手动点击浅灰圆 ■：结束本轮录音并把完整识别文字送回输入框供编辑（绝不自动发送）。 */
    fun stopCommandToDraft(onResult: (String) -> Unit) {
        if (_snapshot.value.state != VoiceStandbyState.LISTENING_COMMAND) {
            onResult("")
            return
        }
        if (coordinator.listeningMode == VoiceListenMode.DICTATION) {
            requestDictationFinish(DictationDisposition.ToDraft(onResult))
            return
        }
        val captured = _partialTranscript.value.trim()
        cancelCurrentCommand()
        onResult(VoiceCommandParser.cleanCommand(captured) ?: captured)
    }

    /** 三个点菜单按需朗读单条回复；默认全局静默，只有用户主动点「朗读」才发声。 */
    fun toggleReadAloud(messageId: String, rawMarkdownText: String) {
        if (_speakingMessageId.value == messageId) {
            stopReadAloud()
            return
        }
        if (_snapshot.value.state == VoiceStandbyState.LISTENING_COMMAND) {
            cancelCurrentCommand()
        }
        val spoken = VoiceTtsScripts.stripMarkdownForSpeech(rawMarkdownText)
        if (spoken.isBlank()) {
            stopReadAloud()
            return
        }
        tts.stop()
        _speakingMessageId.value = messageId
        audioFocus.request()
        tts.speakOrQueueAfterInit(spoken) {
            if (_speakingMessageId.value == messageId) {
                _speakingMessageId.value = null
                audioFocus.abandon()
            }
        }
    }

    fun stopReadAloud() {
        val wasSpeaking = _speakingMessageId.value != null
        _speakingMessageId.value = null
        if (wasSpeaking) {
            tts.stop()
            audioFocus.abandon()
        }
    }

    private fun requestDictationFinish(disposition: DictationDisposition) {
        if (pendingDictationDisposition != null) return
        pendingDictationDisposition = disposition
        cancelTimeout()
        val snapshotPartial = _partialTranscript.value.trim()
        _audioLevels.value = waveformBuffer.reset(stopAccepting = true)
        speech.finishDictation()
        dictationFinishFallbackJob?.cancel()
        dictationFinishFallbackJob = scope.launch {
            delay(DICTATION_FINISH_FALLBACK_MS)
            if (pendingDictationDisposition === disposition) {
                resolveDictationDisposition(disposition, snapshotPartial)
            }
        }
    }

    private fun clearPendingDictation() {
        pendingDictationDisposition = null
        dictationFinishFallbackJob?.cancel()
        dictationFinishFallbackJob = null
        fallbackDictationSegments.clear()
    }

    /** 在直接输入或唤醒听指令途中点按 × 或再次点麦克风，中止本轮收音并丢弃全部录音。 */
    fun cancelCurrentCommand() {
        clearPendingDictation()
        if (!coordinator.serviceActive) return
        shutdownCapture()
        cancelTimers()
        audioFocus.abandon()
        setRepositoryListening(false)
        if (coordinator.singleTurnActive) {
            finishSingleTurn("已停止本轮语音输入")
        } else {
            resumeStandbyOrStop("已取消本轮监听，说「小 D 小 D」唤醒")
        }
    }

    /** Activity 的 ON_RESUME / 权限页返回时调用；只收口或解锁恢复，不从后台擅自拉起。 */
    fun onMicrophonePermissionChanged(granted: Boolean) {
        if (!granted && _snapshot.value.state != VoiceStandbyState.OFF) {
            onPermissionRevoked()
        }
    }

    fun onServiceStarted(token: Long) {
        val previousToken = serviceGate.activeToken()
        val accepted = serviceGate.onStarted(token)
        if (shouldIgnoreRepeatedServiceStarted(accepted, coordinator.serviceActive)) return
        if (previousToken != null && coordinator.serviceActive) {
            // 新实例替换旧 token：不重复注册/不重复起采集；旧实例迟到 onDestroy 会被门卫忽略。
            return
        }
        if (coordinator.serviceActive) return
        coordinator.serviceActive = true
        coordinator.userStopping = false
        coordinator.standbyPreferred = prefs.voiceStandbyEnabled
        restartPolicy.onReadyOrValidPcm()
        registerScreenReceiver()
        registerAppOpsWatcher()
        SherpaOnnxVoiceEngine.warmUpAsync(context)
        if (coordinator.singleTurnActive) {
            beginDirectCommandCapture()
            return
        }
        if (!prefs.voiceStandbyEnabled) {
            syncTransition(VoiceEvent.STOP, "语音待命未开启", enabled = false)
            VoiceStandbyService.stop(context)
            return
        }
        if (isLocked()) {
            syncTransition(VoiceEvent.SCREEN_OFF, "锁屏中，解锁后自动尝试恢复；若系统拦截请打开应用重开")
            return
        }
        if (!hasMicrophonePermission()) {
            onPermissionRevoked()
            return
        }
        attemptStandbyCapture()
    }

    /** 仅当前 active token 的停止回调被接受；旧实例迟到销毁直接忽略且返回 false。 */
    fun onServiceStopped(token: Long): Boolean {
        if (!serviceGate.onStopped(token)) return false
        val terminalStop = _snapshot.value.state.isTerminalStop
        val wasUserStop = coordinator.userStopping
        val failedStart = coordinator.startFailed
        coordinator.serviceActive = false
        unregisterScreenReceiver()
        unregisterAppOpsWatcher()
        shutdownCapture()
        cancelTimers()
        if (_speakingMessageId.value == null) {
            audioFocus.abandon()
            tts.shutdown()
        }
        setRepositoryListening(false)
        coordinator.resetTaskBinding()
        coordinator.singleTurnActive = false
        coordinator.singleTurnKeepsStandby = false
        coordinator.standbyPreferred = false
        prefs.voiceStandbyEnabled = false
        restartPolicy.onReadyOrValidPcm()
        SherpaOnnxVoiceEngine.releaseModelsAsync { speech.isListening }
        if (failedStart) {
            coordinator.startFailed = false
            coordinator.userStopping = false
            return true
        }
        if (terminalStop) {
            // STOPPED_*/ERROR 已退化为普通通知：保留红/琥珀状态给用户看，绝不覆盖成 OFF 或自动复采。
            coordinator.userStopping = false
            return true
        }
        if (!wasUserStop) {
            syncTransition(
                VoiceEvent.STOP,
                "系统已停止语音待命；再次使用时请点击应用内麦克风重开。",
                enabled = false,
            )
        } else if (_snapshot.value.state != VoiceStandbyState.OFF) {
            syncTransition(VoiceEvent.STOP, "语音待命已关闭", enabled = false)
        }
        coordinator.userStopping = false
        return true
    }

    fun onServiceStartFailed(message: String) {
        coordinator.startFailed = true
        prefs.voiceStandbyEnabled = false
        coordinator.standbyPreferred = false
        coordinator.singleTurnActive = false
        coordinator.singleTurnKeepsStandby = false
        coordinator.serviceActive = false
        syncTransition(VoiceEvent.ERROR, message, enabled = false)
    }

    fun onScreenOff() {
        stopReadAloud()
        clearPendingDictation()
        val state = _snapshot.value.state
        if (state == VoiceStandbyState.OFF || state.isTerminalStop) return
        shutdownCapture()
        cancelTimers()
        if (_speakingMessageId.value == null) {
            audioFocus.abandon()
            tts.stop()
        }
        coordinator.cancelAnnouncement()
        setRepositoryListening(false)
        if (coordinator.singleTurnActive) {
            stopStandby("熄屏，本轮语音输入已停止")
            return
        }
        syncTransition(VoiceEvent.SCREEN_OFF, "锁屏/熄屏已停止采集并释放录音句柄")
        // 锁屏期间已停止采集：释放约 23.5 MiB ASR/KWS 权重，解锁后由既有 warmUp 重新加载；亮屏待命不释放。
        SherpaOnnxVoiceEngine.releaseModelsAsync { speech.isListening }
    }

    fun onUserPresent() {
        if (!coordinator.serviceActive || coordinator.singleTurnActive || !prefs.voiceStandbyEnabled) return
        if (isLocked()) return
        val current = _snapshot.value.state
        if (current == VoiceStandbyState.PAUSED_LOCKED) {
            coordinator.standbyPreferred = true
            syncTransition(VoiceEvent.USER_PRESENT, "已解锁，正在恢复端侧待命…")
            attemptStandbyCapture()
        }
        // 解锁后主动重放当前快照，触发锁屏期间被拦下的确认补播（StateFlow 相等值不会重发）。
        val boundTaskId = coordinator.voiceTaskId
        if (boundTaskId != null) {
            scope.launch {
                if (!repository.awaitReadySafely()) return@launch
                val snap = repository.snapshotForTask(boundTaskId)
                if (snap != null) onTaskSnapshot(snap)
            }
        } else {
            onTaskSnapshot(repository.current())
        }
    }

    fun onPermissionRevoked() {
        if (_snapshot.value.state == VoiceStandbyState.OFF) return
        prefs.voiceStandbyEnabled = false
        coordinator.standbyPreferred = false
        coordinator.singleTurnActive = false
        coordinator.singleTurnKeepsStandby = false
        shutdownCapture()
        cancelTimers()
        if (_speakingMessageId.value == null) {
            audioFocus.abandon()
            tts.stop()
        }
        coordinator.cancelAnnouncement()
        restartPolicy.onReadyOrValidPcm()
        syncTransition(
            VoiceEvent.PERMISSION_REVOKED,
            "麦克风权限已被撤回，已立即停止采集；授权后请重新开启",
            enabled = false,
        )
        setRepositoryListening(false)
    }

    private fun observeTaskState() {
        scope.launch {
            if (!repository.awaitReadySafely()) return@launch
            repository.snapshot.collect { snapshot -> onTaskSnapshot(snapshot) }
        }
    }

    private fun onTaskSnapshot(snapshot: TaskSnapshot) {
        val confirmation = coordinator.canAnnounceConfirmation(snapshot)
        if (confirmation != null) {
            // 外放判断必须在 markConfirmationAnnounced / 任何状态转移 / TTS 之前；
            // 不可外放直接 return 且不消费确认 ID（锁屏下完全不 tts.speak，解锁后补播）。
            if (!canSpeakConfirmationAloud(_snapshot.value.state, isLocked(), isInteractive())) {
                return
            }
            if (coordinator.inFlightConfirmationId == confirmation.id) return
            if (confirmation.uncertainRecovery || confirmation.actionFingerprint.isBlank()) {
                coordinator.markConfirmationAnnounced(confirmation.id)
                resumeStandbyOrStop("该动作需在应用内手动核对，语音已退出待命流程")
                return
            }
            announceConfirmationForManualTap(confirmation)
            return
        }

        // N-4：确认已被手动处理/任务收口时，停止确认播报并回到待命（锁屏不自动开麦）。
        if (_snapshot.value.state == VoiceStandbyState.AWAITING_CONFIRM_SPEAKING) {
            val spokenId = _snapshot.value.confirmationId
            val stillPending = snapshot.taskId == coordinator.voiceTaskId &&
                snapshot.needsConfirmation &&
                snapshot.confirmation?.id == spokenId
            if (stillPending) return
            coordinator.cancelAnnouncement()
            cancelTimers()
            tts.stop()
            audioFocus.abandon()
            setRepositoryListening(false)
            val wasSingleTurn = coordinator.singleTurnActive
            coordinator.clearBoundTaskIfFinished(snapshot)
            if (wasSingleTurn) {
                finishSingleTurn("确认已处理，可继续输入")
            } else if (coordinator.serviceActive && prefs.voiceStandbyEnabled &&
                !isLocked() && isInteractive()
            ) {
                resumeStandbyOrStop("确认已处理，可继续说「小 D 小 D」")
            } else if (_snapshot.value.state != VoiceStandbyState.OFF) {
                syncTransition(VoiceEvent.SCREEN_OFF, "确认已处理，锁屏中已暂停采集")
            }
            return
        }

        if (coordinator.clearBoundTaskIfFinished(snapshot)) {
            shutdownCapture()
            if (_speakingMessageId.value == null) {
                audioFocus.abandon()
                tts.stop()
            }
            if (coordinator.singleTurnActive) {
                finishSingleTurn("指令已完成，可继续输入")
            } else if (_snapshot.value.state == VoiceStandbyState.PROCESSING) {
                resumeStandbyOrStop(
                    if (snapshot.isIdle || snapshot.phase.isTerminal) {
                        "当前任务已收口，可继续说「小 D 小 D」"
                    } else {
                        "任务需应用内核对，语音已回到待命"
                    },
                )
            }
        }
    }

    /**
     * 默认严守全局静音：待确认动作仅静默提示用户手动点击卡片确认，
     * 绝不擅自开口自动朗读；发声仅通过助手回复「三个点」菜单手动点选触发。
     */
    private fun announceConfirmationForManualTap(confirmation: ConfirmationRequest) {
        coordinator.markConfirmationAnnounced(confirmation.id)
        cancelTimers()
        setRepositoryListening(false)
        if (coordinator.singleTurnActive) {
            finishSingleTurn("待确认动作已就绪，请手动点击卡片确认")
        } else {
            resumeStandbyOrStop("待确认动作已就绪，请手动点击卡片确认")
        }
    }

    private fun attemptStandbyCapture() {
        if (!coordinator.serviceActive) return
        if (isLocked() || !isInteractive()) {
            syncTransition(VoiceEvent.SCREEN_OFF, "锁屏中，解锁后才开始采集")
            return
        }
        if (!hasMicrophonePermission()) {
            onPermissionRevoked()
            return
        }
        val capability = capability()
        if (!capability.usable) {
            prefs.voiceStandbyEnabled = false
            syncTransition(VoiceEvent.UNAVAILABLE, capability.summary, enabled = false)
            return
        }
        beginStandbyCapture()
    }

    private fun beginStandbyCapture(
        statusMessage: String = "说「小 D 小 D」跨应用唤醒，或在应用内直接点按麦克风",
    ) {
        if (!coordinator.serviceActive) return
        // 统一纯门卫兜底：任何路径进入待命采集前都必须满足服务活跃、解锁且亮屏、有麦克风权限。
        when (evaluateCaptureGate(
            serviceActive = true,
            isKeyguardLocked = isLocked(),
            isInteractive = isInteractive(),
            hasMicPermission = hasMicrophonePermission(),
        )) {
            VoiceCaptureBlock.SERVICE_INACTIVE -> return
            VoiceCaptureBlock.LOCKED, VoiceCaptureBlock.NOT_INTERACTIVE -> {
                cleanupFailedCaptureAttempt()
                syncTransition(VoiceEvent.SCREEN_OFF, "锁屏中，解锁后才开始采集")
                return
            }
            VoiceCaptureBlock.NO_MIC_PERMISSION -> {
                onPermissionRevoked()
                return
            }
            VoiceCaptureBlock.NONE -> Unit
        }
        shutdownCapture()
        cancelTimers()
        audioFocus.abandon()
        coordinator.listeningMode = VoiceListenMode.STANDBY
        syncTransition(VoiceEvent.READY, statusMessage)
        setRepositoryListening(false)
        if (_snapshot.value.state != VoiceStandbyState.STANDBY) {
            cleanupFailedCaptureAttempt()
            return
        }
        startRecognizer(VoiceListenMode.STANDBY)
    }

    private fun resumeStandbyOrStop(message: String) {
        if (!coordinator.serviceActive || !prefs.voiceStandbyEnabled) {
            if (coordinator.singleTurnActive) {
                finishSingleTurn(message)
            } else if (_snapshot.value.state != VoiceStandbyState.OFF) {
                stopStandby(message)
            }
            return
        }
        if (isLocked() || !isInteractive()) {
            shutdownCapture()
            cancelTimers()
            audioFocus.abandon()
            setRepositoryListening(false)
            syncTransition(VoiceEvent.SCREEN_OFF, "锁屏中，解锁后才开始采集")
            return
        }
        if (!hasMicrophonePermission()) {
            onPermissionRevoked()
            return
        }
        beginStandbyCapture(message)
    }

    private fun beginDirectCommandCapture() {
        if (!coordinator.serviceActive) return
        if (isLocked() || !isInteractive()) {
            coordinator.singleTurnActive = false
            cleanupFailedCaptureAttempt()
            syncTransition(VoiceEvent.SCREEN_OFF, "锁屏中，解锁后再试语音输入")
            return
        }
        if (!hasMicrophonePermission()) {
            onPermissionRevoked()
            return
        }
        val capability = capability()
        if (!capability.usable) {
            syncTransition(VoiceEvent.UNAVAILABLE, capability.summary, enabled = false)
            return
        }
        shutdownCapture()
        cancelTimers()
        coordinator.listeningMode = VoiceListenMode.DICTATION
        syncTransition(VoiceEvent.DIRECT_LISTEN, "正在准备麦克风…")
        if (_snapshot.value.state != VoiceStandbyState.LISTENING_COMMAND) {
            cleanupFailedCaptureAttempt()
            return
        }
        // 应用内听写模式绝不因停顿自动发送；由用户手动点击 × / ■ / ↑ 收口。
        startRecognizer(VoiceListenMode.DICTATION)
    }

    /** 返回 true 表示引擎同步接受启动；任何非 capturing 红态一律不得打开 AudioRecord。 */
    private fun startRecognizer(mode: VoiceListenMode): Boolean {
        if (!_snapshot.value.state.isCapturing) {
            cleanupFailedCaptureAttempt()
            return false
        }
        cancelRestart()
        coordinator.listeningMode = mode
        if (mode == VoiceListenMode.COMMAND || mode == VoiceListenMode.DICTATION) {
            waveformBuffer.startAccepting()
        } else {
            _audioLevels.value = waveformBuffer.reset(stopAccepting = true)
        }
        return when (val result = speech.start(mode)) {
            is VoiceStartResult.Started -> true
            is VoiceStartResult.Failed -> {
                handleStartFailure(result.reason, mode)
                false
            }
        }
    }

    private fun handleStartFailure(reason: String, mode: VoiceListenMode?) {
        cleanupFailedCaptureAttempt()
        when {
            reason.contains("后台") || reason.contains("系统限制") -> {
                prefs.voiceStandbyEnabled = false
                coordinator.singleTurnActive = false
                coordinator.singleTurnKeepsStandby = false
                syncTransition(
                    VoiceEvent.BACKGROUND_RESTRICTED,
                    "$reason；请回到应用内点击重新开启",
                    enabled = false,
                )
            }

            reason.contains("权限") -> onPermissionRevoked()
            reason.contains("端侧") || reason.contains("Android 13") -> {
                prefs.voiceStandbyEnabled = false
                coordinator.singleTurnActive = false
                coordinator.singleTurnKeepsStandby = false
                syncTransition(VoiceEvent.UNAVAILABLE, reason, enabled = false)
            }

            reason.contains("忙") -> {
                val delayMs = restartPolicy.onFailure()
                if (delayMs == null) {
                    abandonRestart("连续多次识别器忙，已停止自动重试；请回到应用内重新开启")
                } else {
                    scheduleRestart(delayMs, mode)
                }
            }

            else -> {
                prefs.voiceStandbyEnabled = false
                coordinator.standbyPreferred = false
                syncTransition(VoiceEvent.ERROR, reason, enabled = false)
            }
        }
    }

    private fun onSpeechEvent(event: VoiceSpeechEvent) {
        when (event) {
            VoiceSpeechEvent.Ready -> onSpeechReady()
            is VoiceSpeechEvent.Partial -> {
                if (coordinator.listeningMode == VoiceListenMode.STANDBY &&
                    _snapshot.value.state == VoiceStandbyState.STANDBY &&
                    VoiceCommandParser.hasWakeWord(event.text)
                ) {
                    onWakeDetected()
                } else if ((coordinator.listeningMode == VoiceListenMode.COMMAND ||
                        coordinator.listeningMode == VoiceListenMode.DICTATION) &&
                    _snapshot.value.state == VoiceStandbyState.LISTENING_COMMAND &&
                    event.text.isNotBlank()
                ) {
                    _partialTranscript.value = if (coordinator.listeningMode == VoiceListenMode.DICTATION &&
                        fallbackDictationSegments.isNotEmpty()
                    ) {
                        VoiceDictationAccumulator.join(fallbackDictationSegments, event.text)
                    } else {
                        event.text.trim()
                    }
                }
            }

            is VoiceSpeechEvent.Final -> when (coordinator.listeningMode) {
                VoiceListenMode.STANDBY -> {
                    if (_snapshot.value.state == VoiceStandbyState.STANDBY) {
                        if (VoiceCommandParser.hasWakeWord(event.text)) {
                            onWakeDetected()
                        } else {
                            scheduleRestart(280, VoiceListenMode.STANDBY)
                        }
                    }
                }

                VoiceListenMode.COMMAND -> handleWakeFinal(event.text)
                VoiceListenMode.DICTATION -> handleDictationFinal(event.text)
                null -> Unit
            }

            is VoiceSpeechEvent.Error -> handleSpeechError(event)
        }
    }

    /** 引擎真正 startRecording 成功后：重置退避计数、按模式配置超时并切「正在听」。 */
    private fun onSpeechReady() {
        restartPolicy.onReadyOrValidPcm()
        if (_snapshot.value.state == VoiceStandbyState.LISTENING_COMMAND) {
            audioFocus.request()
            setRepositoryListening(true)
            if (coordinator.listeningMode == VoiceListenMode.DICTATION) {
                scheduleDictationSafetyTimeout()
                _snapshot.value = coordinator.updateMessage("正在听写，说完点右侧按钮暂停或发送")
            } else {
                scheduleCommandTimeout()
                _snapshot.value = coordinator.updateMessage("正在听，可以说「帮我…」或「现在几点」")
            }
        }
    }

    private fun handleSpeechError(event: VoiceSpeechEvent.Error) {
        if (event.code == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
            onPermissionRevoked()
            return
        }
        if (event.code == SpeechRecognizer.ERROR_NETWORK ||
            event.code == SpeechRecognizer.ERROR_NETWORK_TIMEOUT
        ) {
            cleanupFailedCaptureAttempt()
            prefs.voiceStandbyEnabled = false
            coordinator.singleTurnActive = false
            coordinator.singleTurnKeepsStandby = false
            syncTransition(
                VoiceEvent.UNAVAILABLE,
                "端侧识别网络异常；为保护隐私已禁止云端回退",
                enabled = false,
            )
            return
        }
        if (event.code == SpeechRecognizer.ERROR_CLIENT ||
            event.code == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
        ) {
            speech.destroy()
        }
        if (_snapshot.value.state.isCapturing) {
            val mode = coordinator.listeningMode
            val delayMs = restartPolicy.onFailure()
            if (delayMs == null) {
                abandonRestart("连续多次收音失败，已停止自动重试；请回到应用内重新开启")
            } else {
                scheduleRestart(delayMs, mode)
            }
        }
    }

    private fun abandonRestart(message: String) {
        cleanupFailedCaptureAttempt()
        prefs.voiceStandbyEnabled = false
        coordinator.standbyPreferred = false
        coordinator.singleTurnActive = false
        coordinator.singleTurnKeepsStandby = false
        restartPolicy.onReadyOrValidPcm()
        syncTransition(VoiceEvent.BACKGROUND_RESTRICTED, message, enabled = false)
    }

    private fun handleDictationFinal(text: String) {
        val disposition = pendingDictationDisposition
        if (disposition != null) {
            val fullText = if (fallbackDictationSegments.isNotEmpty()) {
                VoiceDictationAccumulator.join(fallbackDictationSegments, text)
            } else {
                text
            }
            resolveDictationDisposition(disposition, fullText)
            return
        }
        // 若系统端侧回退路径在无手动按钮时自行触发 onResults：绝不自动发送，仅累计文本并续录。
        if (_snapshot.value.state != VoiceStandbyState.LISTENING_COMMAND) return
        val trimmed = text.trim()
        if (trimmed.isNotEmpty()) {
            fallbackDictationSegments.add(trimmed)
            _partialTranscript.value = VoiceDictationAccumulator.join(fallbackDictationSegments, "")
        }
        scheduleRestart(120, VoiceListenMode.DICTATION)
    }

    private fun resolveDictationDisposition(disposition: DictationDisposition, rawText: String) {
        cancelTimers()
        val effectiveRaw = rawText.trim().ifEmpty { _partialTranscript.value.trim() }
        shutdownCapture()
        val cleaned = VoiceCommandParser.cleanCommand(effectiveRaw) ?: effectiveRaw
        when (disposition) {
            is DictationDisposition.ToDraft -> {
                audioFocus.abandon()
                setRepositoryListening(false)
                finishSingleTurn("语音文字已填入输入框")
                disposition.onResult(cleaned)
            }

            is DictationDisposition.Submit -> {
                val combined = VoiceDictationAccumulator.join(listOf(disposition.prefix), cleaned)
                if (combined.isBlank()) {
                    audioFocus.abandon()
                    setRepositoryListening(false)
                    finishSingleTurn("没有听到有效内容，已结束")
                } else {
                    disposition.onSubmitted()
                    submitCommand(combined)
                }
            }
        }
    }

    private fun handleWakeFinal(text: String) {
        if (_snapshot.value.state != VoiceStandbyState.LISTENING_COMMAND) return
        if (isLocked() || !isInteractive() || !hasMicrophonePermission()) {
            cancelCurrentCommand()
            return
        }
        // 当前浏览的会话不一定是待确认的会话，免提语音不能抢占核对卡。
        val awaitingReview = repository.current().phase.requiresManualReview ||
            repository.activeTasks.value.any { it.phase.requiresManualReview }
        if (awaitingReview) {
            finishCommand(null, emptyMessage = "有待核对的操作，请手动查看确认卡")
            return
        }
        finishCommand(VoiceCommandParser.automaticCommand(text))
    }

    private val TaskPhase.requiresManualReview: Boolean
        get() = this == TaskPhase.WAITING_CONFIRMATION || this == TaskPhase.INTERRUPTED_VERIFYING

    private fun finishCommand(
        command: String?,
        onSubmitted: (() -> Unit)? = null,
        emptyMessage: String = "未发送。请重新唤醒后说「帮我…」，或点按麦克风听写",
    ) {
        if (_snapshot.value.state != VoiceStandbyState.LISTENING_COMMAND) return
        cancelTimers()
        shutdownCapture()
        if (command == null) {
            audioFocus.abandon()
            setRepositoryListening(false)
            if (coordinator.singleTurnActive) {
                finishSingleTurn("没有听清有效指令，已结束")
            } else {
                resumeStandbyOrStop(emptyMessage)
            }
            return
        }
        onSubmitted?.invoke()
        submitCommand(command)
    }

    private fun onWakeDetected() {
        if (_snapshot.value.state != VoiceStandbyState.STANDBY) return
        cancelTimers()
        shutdownCapture()
        audioFocus.request()
        setRepositoryListening(true)
        // 默认不自动发声：唤醒后直接静默切入听指令，不播报「在呢」也不响提示音。
        syncTransition(VoiceEvent.WAKE, "在呢，请说指令")
        startWakeCommandCapture()
    }

    private fun startWakeCommandCapture() {
        if (!coordinator.serviceActive) return
        if (isLocked() || !isInteractive()) {
            shutdownCapture()
            audioFocus.abandon()
            setRepositoryListening(false)
            syncTransition(VoiceEvent.SCREEN_OFF, "锁屏中，解锁后再试语音输入")
            return
        }
        if (!hasMicrophonePermission()) {
            onPermissionRevoked()
            return
        }
        coordinator.listeningMode = VoiceListenMode.COMMAND
        syncTransition(VoiceEvent.ACK_DONE, "正在准备麦克风…")
        if (_snapshot.value.state != VoiceStandbyState.LISTENING_COMMAND) {
            cleanupFailedCaptureAttempt()
            return
        }
        startRecognizer(VoiceListenMode.COMMAND)
    }

    private fun submitCommand(command: String) {
        audioFocus.abandon()
        setRepositoryListening(false)
        val submissionId = coordinator.beginCommandSubmission()
        syncSnapshot()
        submitUserMessage(command) { boundTaskId ->
            mainHandler.post {
                if (coordinator.onTaskBound(submissionId, boundTaskId)) {
                    syncSnapshot()
                    onTaskSnapshot(repository.current())
                }
            }
        }
        taskCreationJob?.cancel()
        taskCreationJob = scope.launch {
            delay(TASK_BIND_TIMEOUT_MS)
            if (_snapshot.value.state == VoiceStandbyState.PROCESSING) {
                val timeoutMessage = coordinator.shouldBindOnTaskTimeout()
                if (coordinator.singleTurnActive) {
                    finishSingleTurn(timeoutMessage)
                } else {
                    resumeStandbyOrStop(timeoutMessage)
                }
            }
        }
    }

    private fun finishSingleTurn(message: String = "单轮语音已结束") {
        val restoreStandby = coordinator.singleTurnKeepsStandby &&
            coordinator.serviceActive &&
            prefs.voiceStandbyEnabled
        coordinator.singleTurnActive = false
        coordinator.singleTurnKeepsStandby = false
        coordinator.resetTaskBinding()
        taskCreationJob?.cancel()
        taskCreationJob = null
        audioFocus.abandon()
        setRepositoryListening(false)
        if (restoreStandby) {
            resumeStandbyOrStop(message)
        } else {
            stopStandby(message)
        }
    }

    /** 听写模式仅设 3 分钟防忘关麦安全上限，超时静默停止，绝不自动发送。 */
    private fun scheduleDictationSafetyTimeout() {
        cancelTimeout()
        timeoutJob = scope.launch {
            delay(DICTATION_MAX_WINDOW_MS)
            if (_snapshot.value.state != VoiceStandbyState.LISTENING_COMMAND) return@launch
            if (coordinator.listeningMode != VoiceListenMode.DICTATION) return@launch
            cancelCurrentCommand()
        }
    }

    private fun scheduleCommandTimeout() {
        cancelTimeout()
        timeoutJob = scope.launch {
            delay(COMMAND_WINDOW_MS)
            if (_snapshot.value.state != VoiceStandbyState.LISTENING_COMMAND) return@launch
            if (coordinator.listeningMode != VoiceListenMode.COMMAND) return@launch
            // Partial 只供预览和手动提交，可能是上个静音段残留，绝不能代替最终结果。
            finishCommand(null)
        }
    }

    private fun scheduleRestart(
        delayMs: Long,
        mode: VoiceListenMode? = coordinator.listeningMode,
    ) {
        cancelRestart()
        if (!coordinator.serviceActive || !_snapshot.value.state.isCapturing) return
        val targetMode = mode ?: return
        restartJob = scope.launch {
            delay(delayMs)
            if (!coordinator.serviceActive || !_snapshot.value.state.isCapturing) return@launch
            if (speech.isListening) return@launch
            startRecognizer(targetMode)
        }
    }

    private fun cleanupFailedCaptureAttempt() {
        shutdownCapture()
        cancelTimeout()
        audioFocus.abandon()
        setRepositoryListening(false)
        coordinator.listeningMode = null
    }

    private fun shutdownCapture() {
        cancelRestart()
        clearPendingDictation()
        _audioLevels.value = waveformBuffer.reset(stopAccepting = true)
        _partialTranscript.value = ""
        speech.stop()
        speech.destroy()
        coordinator.listeningMode = null
    }

    private fun cancelRestart() {
        restartJob?.cancel()
        restartJob = null
    }

    private fun cancelTimeout() {
        timeoutJob?.cancel()
        timeoutJob = null
    }

    private fun cancelTimers() {
        cancelRestart()
        cancelTimeout()
    }

    private fun startVoiceService() {
        runCatching { VoiceStandbyService.start(context) }
            .onFailure { error ->
                prefs.voiceStandbyEnabled = false
                coordinator.serviceActive = false
                coordinator.singleTurnActive = false
                coordinator.singleTurnKeepsStandby = false
                cleanupFailedCaptureAttempt()
                syncTransition(
                    VoiceEvent.BACKGROUND_RESTRICTED,
                    "系统拒绝从当前状态启动麦克风前台服务：${error.javaClass.simpleName}。请保持应用在前台重试。",
                    enabled = false,
                )
            }
    }

    private fun syncTransition(
        event: VoiceEvent,
        message: String,
        enabled: Boolean = prefs.voiceStandbyEnabled,
        taskId: String? = coordinator.voiceTaskId,
        confirmationId: String? = null,
    ) {
        val next = coordinator.transition(
            event = event,
            message = message,
            enabled = enabled,
            taskId = taskId,
            confirmationId = confirmationId,
        )
        _snapshot.value = next
        if (next.state != VoiceStandbyState.LISTENING_COMMAND) {
            _audioLevels.value = waveformBuffer.reset(stopAccepting = true)
            _partialTranscript.value = ""
        }
    }

    private fun syncSnapshot() {
        _snapshot.value = coordinator.snapshot
    }

    private fun setRepositoryListening(value: Boolean) {
        scope.launch {
            if (!repository.awaitReadySafely()) return@launch
            if (value && !repository.current().isIdle) {
                // 已有任务（尤其待确认/执行中）时，绝不用语音「在听」覆盖任务通知与超级岛。
                return@launch
            }
            repository.setListening(value)
        }
    }

    private fun isLocked(): Boolean =
        runCatching {
            context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        }.getOrDefault(false)

    private fun isInteractive(): Boolean =
        runCatching {
            context.getSystemService(PowerManager::class.java)?.isInteractive ?: true
        }.getOrDefault(true)

    private fun registerScreenReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching {
            ContextCompat.registerReceiver(
                context,
                screenReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
        }
    }

    private fun unregisterScreenReceiver() {
        if (!receiverRegistered) return
        runCatching { context.unregisterReceiver(screenReceiver) }
        receiverRegistered = false
    }

    private fun registerAppOpsWatcher() {
        if (appOpsWatching) return
        runCatching {
            val appOps = context.getSystemService(AppOpsManager::class.java) ?: return
            appOps.startWatchingMode(AppOpsManager.OPSTR_RECORD_AUDIO, context.packageName, appOpsListener)
            appOpsWatching = true
        }
    }

    private fun unregisterAppOpsWatcher() {
        if (!appOpsWatching) return
        runCatching {
            val appOps = context.getSystemService(AppOpsManager::class.java)
            appOps?.stopWatchingMode(appOpsListener)
        }
        appOpsWatching = false
    }

    private companion object {
        // 单次唤醒免提指令最长等待窗（9 秒）：覆盖完整短句「帮我回妈妈，说吃过了」与思考停顿。
        const val COMMAND_WINDOW_MS = 9_000L

        // 应用内手动听写防忘关麦安全上限（3 分钟）：超时安静停止，绝不自动发送。
        const val DICTATION_MAX_WINDOW_MS = 180_000L

        // 点击 ■ / ↑ 刷新尾音时的最大等待兜底（800ms），避免极端驱动异常导致界面卡住。
        const val DICTATION_FINISH_FALLBACK_MS = 800L

        // 任务创建或重开回填最大等待窗（8 秒），超时后提示任务仍在后台推进。
        const val TASK_BIND_TIMEOUT_MS = 8_000L
    }
}
