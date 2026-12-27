package com.xiaod.agent.core.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.PermissionChecker
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * 内嵌 Sherpa-ONNX 离线语音引擎（KWS 唤醒词 + 流式 Zipformer 中文 ASR）。
 *
 * 严格本地运行：
 * - 不联网、不调用任何云端识别服务；
 * - AudioRecord 仅在非锁屏且用户授权状态下按需采集，stop()/destroy() 立即释放硬件录音句柄；
 * - 所有对上层状态的回调统一切回 Main Looper，与系统 SpeechRecognizer 回调线程语义一致。
 */
internal class SherpaOnnxVoiceEngine(
    context: Context,
    private val onEvent: (VoiceSpeechEvent) -> Unit,
    private val onAudioLevel: (Float) -> Unit = {},
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessionRegistry = CaptureSessionRegistry()
    private val recorderLock = Any()
    @Volatile
    private var activeRecorder: AudioRecord? = null

    val isListening: Boolean get() = sessionRegistry.isListening

    fun start(mode: VoiceListenMode): VoiceStartResult {
        if (!hasMicrophonePermission(appContext)) {
            return VoiceStartResult.Failed("麦克风权限未授权或被系统禁止")
        }
        if (!isAvailable(appContext)) {
            return VoiceStartResult.Failed("端侧语音模型未就绪，已禁止云端回退")
        }
        val session = sessionRegistry.start()
        stopActiveRecorderOnly()
        captureExecutor.execute {
            runSession(session, mode)
        }
        return VoiceStartResult.Started
    }

    fun stop() {
        sessionRegistry.stopActive()
        stopActiveRecorderOnly()
    }

    /** 手动听写收尾：打断录音阻塞并保留会话，让采集线程补齐尾音静音帧后输出最终文本。 */
    fun finishActive() {
        sessionRegistry.requestFinishActive()
        stopActiveRecorderOnly()
    }

    fun destroy() {
        stop()
    }

    private fun stopActiveRecorderOnly() {
        synchronized(recorderLock) {
            val recorder = activeRecorder ?: return
            activeRecorder = null
            runCatching { recorder.stop() }
        }
    }

    private fun isSessionCollecting(session: CaptureSession): Boolean =
        sessionRegistry.isCollecting(session)

    // Checked via hasMicrophonePermission() before start(), via AppOpsManager.OnOpChangedListener,
    // and re-verified periodically inside the audio read loop; any revoke exits cleanly.
    @SuppressLint("MissingPermission")
    private fun runSession(session: CaptureSession, mode: VoiceListenMode) {
        if (!isSessionCollecting(session)) {
            if (mode == VoiceListenMode.DICTATION &&
                session.finishRequested.get() &&
                !session.stopped.get()
            ) {
                finishWithFinal(session, "")
            }
            return
        }

        val sampleRate = SAMPLE_RATE
        val minBufBytes = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBufBytes <= 0) {
            finishWithError(session, SpeechRecognizer.ERROR_AUDIO, "无法获取录音缓冲区")
            return
        }

        val frameSamples = when (mode) {
            VoiceListenMode.STANDBY -> 1600 // 100ms（后台省电 KWS）
            VoiceListenMode.COMMAND,
            VoiceListenMode.DICTATION,
            -> 640 // 40ms = 25Hz（丝滑点状声纹 + 低延迟首字识别）
        }
        val bufferBytes = max(minBufBytes * 2, frameSamples * 4)

        // 冷加载 ONNX 权重可能耗时数百毫秒：必须先加载模型并确认可用，再构造 AudioRecord，
        // 避免在权重加载窗口里过早持有麦克风录音句柄。
        val kwsSpotter = if (mode == VoiceListenMode.STANDBY) {
            SherpaModelHolder.getOrCreateKws(appContext)
        } else {
            null
        }
        val asrRecognizer = if (mode != VoiceListenMode.STANDBY) {
            SherpaModelHolder.getOrCreateAsr(appContext)
        } else {
            null
        }
        if ((mode == VoiceListenMode.STANDBY && kwsSpotter == null) ||
            (mode != VoiceListenMode.STANDBY && asrRecognizer == null)
        ) {
            finishWithError(session, SpeechRecognizer.ERROR_CLIENT, "端侧识别模型加载失败")
            return
        }

        val stream = try {
            if (mode == VoiceListenMode.STANDBY) {
                kwsSpotter!!.createStream("")
            } else {
                asrRecognizer!!.createStream("")
            }
        } catch (t: Throwable) {
            finishWithError(session, SpeechRecognizer.ERROR_CLIENT, "创建识别流失败")
            return
        }

        var recorder: AudioRecord? = null
        try {
            // 录音发布临界区：与 stopActiveRecorderOnly() 完全互斥。
            synchronized(recorderLock) {
                // 模型/识别流加载期间可能已锁屏、撤权或点击收尾：拿到 recorderLock 后再复检，
                // 只有仍应采集且有权限时才构造 AudioRecord 并立即 startRecording()。
                if (!isSessionCollecting(session) || !hasMicrophonePermission(appContext)) {
                    if (mode == VoiceListenMode.DICTATION &&
                        session.finishRequested.get() &&
                        !session.stopped.get()
                    ) {
                        finishWithFinal(session, "")
                    }
                    return
                }
                val created = try {
                    AudioRecord(
                        MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufferBytes,
                    )
                } catch (se: SecurityException) {
                    finishWithError(
                        session,
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
                        "麦克风权限被拒绝",
                    )
                    return
                } catch (t: Throwable) {
                    finishWithError(
                        session,
                        SpeechRecognizer.ERROR_AUDIO,
                        "初始化录音失败：${t.javaClass.simpleName}",
                    )
                    return
                }
                if (created.state != AudioRecord.STATE_INITIALIZED) {
                    runCatching { created.release() }
                    finishWithError(session, SpeechRecognizer.ERROR_AUDIO, "录音器初始化未就绪")
                    return
                }
                recorder = created
                activeRecorder = created
                created.startRecording()
            }
            val activeRecorderForSession = recorder ?: return
            if (activeRecorderForSession.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                finishWithError(session, SpeechRecognizer.ERROR_AUDIO, "无法开启麦克风采集")
                return
            }
            if (!isSessionCollecting(session)) {
                if (mode == VoiceListenMode.DICTATION &&
                    session.finishRequested.get() &&
                    !session.stopped.get()
                ) {
                    finishWithFinal(session, "")
                }
                return
            }
            postEvent(session, VoiceSpeechEvent.Ready)

            val pcm = ShortArray(frameSamples)
            val floats = FloatArray(frameSamples)
            val zeroReadWatchdog = ZeroReadWatchdog()
            val levelMeter = VoiceAdaptiveLevelMeter()
            val committedSegments = ArrayList<String>()
            var lastPartial = ""
            var permissionCheckTicks = 0

            while (isSessionCollecting(session)) {
                val read = activeRecorderForSession.read(pcm, 0, pcm.size)
                if (!isSessionCollecting(session)) break

                if (read < 0) {
                    if (!hasMicrophonePermission(appContext)) {
                        finishWithError(
                            session,
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
                            "麦克风权限已被撤回",
                        )
                    } else {
                        finishWithError(session, SpeechRecognizer.ERROR_AUDIO, "麦克风读取中断 ($read)")
                    }
                    return
                }

                // 权限周期检查移到 read==0 continue 之前，确保 read==0 期间也照常查权限。
                permissionCheckTicks += 1
                if (permissionCheckTicks >= 5) {
                    permissionCheckTicks = 0
                    if (!hasMicrophonePermission(appContext)) {
                        finishWithError(
                            session,
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
                            "麦克风权限或 AppOps 已被禁止",
                        )
                        return
                    }
                }
                if (read == 0) {
                    if (zeroReadWatchdog.onRead(0)) {
                        finishWithError(session, SpeechRecognizer.ERROR_AUDIO, "麦克风持续无数据（看门狗超时）")
                        return
                    }
                    continue
                }
                zeroReadWatchdog.onRead(read)

                for (i in 0 until read) {
                    floats[i] = pcm[i] / 32768.0f
                }
                if (mode == VoiceListenMode.COMMAND || mode == VoiceListenMode.DICTATION) {
                    onAudioLevel(levelMeter.processFrame(pcm, read))
                }
                val chunk = if (read == floats.size) floats else floats.copyOf(read)
                stream.acceptWaveform(chunk, sampleRate)

                if (mode == VoiceListenMode.STANDBY) {
                    val spotter = kwsSpotter!!
                    while (spotter.isReady(stream)) {
                        spotter.decode(stream)
                    }
                    val keyword = spotter.getResult(stream).keyword.trim()
                    if (keyword.isNotEmpty()) {
                        spotter.reset(stream)
                        Log.i(TAG, "KWS detected keyword=$keyword")
                        finishWithPartial(session, keyword)
                        return
                    }
                } else {
                    val recognizer = asrRecognizer!!
                    while (recognizer.isReady(stream)) {
                        recognizer.decode(stream)
                    }
                    val text = recognizer.getResult(stream).text.trim()
                    if (mode == VoiceListenMode.DICTATION) {
                        val combined = VoiceDictationAccumulator.join(committedSegments, text)
                        if (combined.isNotEmpty() && combined != lastPartial) {
                            lastPartial = combined
                            postEvent(session, VoiceSpeechEvent.Partial(combined))
                        }
                        // 应用内听写模式：句间静音绝不自动发送！仅分段累计并重置流，等用户手动点 ■ 或 ↑。
                        if (recognizer.isEndpoint(stream)) {
                            if (text.isNotEmpty()) {
                                committedSegments.add(text)
                            }
                            recognizer.reset(stream)
                        }
                    } else {
                        // 跨应用「小 D 小 D」唤醒后的免提指令：保留端侧自动端点收口
                        if (text.isNotEmpty() && text != lastPartial) {
                            lastPartial = text
                            postEvent(session, VoiceSpeechEvent.Partial(text))
                        }
                        if (recognizer.isEndpoint(stream)) {
                            if (text.isNotEmpty()) {
                                Log.i(TAG, "ASR endpoint ($mode) finalLen=${text.length}")
                                finishWithFinal(session, text)
                                return
                            } else {
                                recognizer.reset(stream)
                                lastPartial = ""
                            }
                        }
                    }
                }
            }

            // 手动点击 ■（填入输入框）或 ↑（发送）触发收尾：补 0.25s 尾音零帧，避免最后一个字被截断。
            if (mode == VoiceListenMode.DICTATION &&
                session.finishRequested.get() &&
                !session.stopped.get()
            ) {
                val recognizer = asrRecognizer!!
                stream.acceptWaveform(FloatArray(sampleRate / 4), sampleRate)
                while (recognizer.isReady(stream)) {
                    recognizer.decode(stream)
                }
                val tailText = recognizer.getResult(stream).text.trim()
                val finalText = VoiceDictationAccumulator.join(committedSegments, tailText)
                Log.i(TAG, "Dictation manually finished finalLen=${finalText.length}")
                finishWithFinal(session, finalText)
            }
        } catch (se: SecurityException) {
            finishWithError(
                session,
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
                "麦克风权限受限",
            )
        } catch (t: Throwable) {
            if (isSessionCollecting(session)) {
                Log.w(TAG, "Capture session failed cleanly", t)
                finishWithError(session, SpeechRecognizer.ERROR_AUDIO, "端侧识别中断")
            }
        } finally {
            synchronized(recorderLock) {
                val currentRecorder = recorder
                if (currentRecorder != null && activeRecorder === currentRecorder) {
                    activeRecorder = null
                    runCatching { currentRecorder.stop() }
                }
            }
            recorder?.let { runCatching { it.release() } }
            runCatching { stream.release() }
        }
    }

    private fun postEvent(session: CaptureSession, event: VoiceSpeechEvent) {
        mainHandler.post {
            if (isSessionCollecting(session)) {
                onEvent(event)
            }
        }
    }

    private fun finishWithPartial(session: CaptureSession, text: String) {
        if (!sessionRegistry.tryFinish(session)) return
        mainHandler.post {
            if (sessionRegistry.shouldDeliverToMain(session)) {
                onEvent(VoiceSpeechEvent.Partial(text))
            }
        }
    }

    private fun finishWithFinal(session: CaptureSession, text: String) {
        if (!sessionRegistry.tryFinish(session)) return
        mainHandler.post {
            if (sessionRegistry.shouldDeliverToMain(session)) {
                onEvent(VoiceSpeechEvent.Final(text))
            }
        }
    }

    private fun finishWithError(session: CaptureSession, code: Int, message: String) {
        if (!sessionRegistry.tryFinish(session)) return
        mainHandler.post {
            if (sessionRegistry.shouldDeliverToMain(session)) {
                onEvent(VoiceSpeechEvent.Error(code, message))
            }
        }
    }

    internal object SherpaModelHolder {
        private val lock = Any()
        @Volatile
        private var kwsSpotter: KeywordSpotter? = null
        @Volatile
        private var asrRecognizer: OnlineRecognizer? = null
        private val kwsWarmScheduled = AtomicBoolean(false)
        private val asrWarmScheduled = AtomicBoolean(false)

        fun getOrCreateKws(context: Context): KeywordSpotter? {
            kwsSpotter?.let { return it }
            return synchronized(lock) {
                kwsSpotter ?: runCatching {
                    val config = KeywordSpotterConfig(
                        featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80, dither = 0f),
                        modelConfig = OnlineModelConfig(
                            transducer = OnlineTransducerModelConfig(
                                encoder = "$KWS_ASSET_DIR/encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx",
                                decoder = "$KWS_ASSET_DIR/decoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx",
                                joiner = "$KWS_ASSET_DIR/joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx",
                            ),
                            tokens = "$KWS_ASSET_DIR/tokens.txt",
                            numThreads = 2,
                            debug = false,
                        ),
                        maxActivePaths = 4,
                        keywordsFile = "$KWS_ASSET_DIR/keywords.txt",
                        keywordsScore = 1.2f,
                        keywordsThreshold = 0.25f,
                        numTrailingBlanks = 1,
                    )
                    KeywordSpotter(context.assets, config).also {
                        kwsSpotter = it
                    }
                }.onFailure { error ->
                    Log.e(TAG, "Failed to initialize Sherpa KeywordSpotter", error)
                }.getOrNull()
            }
        }

        fun getOrCreateAsr(context: Context): OnlineRecognizer? {
            asrRecognizer?.let { return it }
            return synchronized(lock) {
                asrRecognizer ?: runCatching {
                    val config = OnlineRecognizerConfig(
                        featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80, dither = 0f),
                        modelConfig = OnlineModelConfig(
                            transducer = OnlineTransducerModelConfig(
                                encoder = "$ASR_ASSET_DIR/encoder-epoch-99-avg-1.int8.onnx",
                                decoder = "$ASR_ASSET_DIR/decoder-epoch-99-avg-1.onnx",
                                joiner = "$ASR_ASSET_DIR/joiner-epoch-99-avg-1.int8.onnx",
                            ),
                            tokens = "$ASR_ASSET_DIR/tokens.txt",
                            numThreads = 2,
                            debug = false,
                            modelType = "zipformer",
                        ),
                        endpointConfig = EndpointConfig(
                            rule1 = EndpointRule(false, 8.0f, 0f),
                            rule2 = EndpointRule(true, 0.85f, 0f),
                            rule3 = EndpointRule(false, 0f, 18.0f),
                        ),
                        enableEndpoint = true,
                        decodingMethod = "greedy_search",
                    )
                    OnlineRecognizer(context.assets, config).also {
                        asrRecognizer = it
                    }
                }.onFailure { error ->
                    Log.e(TAG, "Failed to initialize Sherpa OnlineRecognizer", error)
                }.getOrNull()
            }
        }

        fun warmUp(context: Context, kwsOnly: Boolean = false) {
            val app = context.applicationContext
            if (!isAvailable(app)) return
            // 按模型去重：同一模型已在加载/已加载时不重复入队阻塞采集线程。
            val needKws = kwsSpotter == null && kwsWarmScheduled.compareAndSet(false, true)
            val needAsr = !kwsOnly && asrRecognizer == null && asrWarmScheduled.compareAndSet(false, true)
            if (!needKws && !needAsr) return
            captureExecutor.execute {
                if (needKws) {
                    try {
                        getOrCreateKws(app)
                    } finally {
                        kwsWarmScheduled.set(false)
                    }
                }
                if (needAsr) {
                    try {
                        getOrCreateAsr(app)
                    } finally {
                        asrWarmScheduled.set(false)
                    }
                }
            }
        }

        fun releaseIfIdle(hasActiveCapture: () -> Boolean) {
            captureExecutor.execute {
                if (hasActiveCapture()) return@execute
                synchronized(lock) {
                    runCatching { kwsSpotter?.release() }
                    kwsSpotter = null
                    runCatching { asrRecognizer?.release() }
                    asrRecognizer = null
                }
            }
        }
    }

    companion object {
        private const val TAG = "SherpaVoiceEngine"
        private const val SAMPLE_RATE = 16_000
        private const val KWS_ASSET_DIR = "sherpa-voice/kws"
        private const val ASR_ASSET_DIR = "sherpa-voice/asr"

        private val REQUIRED_ASSETS = listOf(
            "$KWS_ASSET_DIR/encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx",
            "$KWS_ASSET_DIR/decoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx",
            "$KWS_ASSET_DIR/joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx",
            "$KWS_ASSET_DIR/tokens.txt",
            "$KWS_ASSET_DIR/keywords.txt",
            "$ASR_ASSET_DIR/encoder-epoch-99-avg-1.int8.onnx",
            "$ASR_ASSET_DIR/decoder-epoch-99-avg-1.onnx",
            "$ASR_ASSET_DIR/joiner-epoch-99-avg-1.int8.onnx",
            "$ASR_ASSET_DIR/tokens.txt",
        )

        private val captureExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "xiaod-voice-capture").apply { isDaemon = true }
        }

        @Volatile
        private var verifiedAvailable = false

        fun hasMicrophonePermission(context: Context): Boolean =
            PermissionChecker.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PermissionChecker.PERMISSION_GRANTED

        fun isAvailable(context: Context): Boolean {
            if (verifiedAvailable) return true
            val ready = computeAvailability(context)
            if (ready) {
                verifiedAvailable = true
            }
            return ready
        }

        fun warmUpAsync(context: Context, kwsOnly: Boolean = false) {
            SherpaModelHolder.warmUp(context, kwsOnly)
        }

        fun releaseModelsAsync(hasActiveCapture: () -> Boolean) {
            SherpaModelHolder.releaseIfIdle(hasActiveCapture)
        }

        private fun computeAvailability(context: Context): Boolean {
            val hasSupportedAbi = Build.SUPPORTED_ABIS.any { it == "arm64-v8a" }
            if (!hasSupportedAbi) return false
            val assetsOk = runCatching {
                val manager = context.assets ?: return false
                REQUIRED_ASSETS.all { path ->
                    manager.open(path).use { true }
                }
            }.getOrDefault(false)
            if (!assetsOk) return false
            return runCatching {
                System.loadLibrary("sherpa-onnx-jni")
                true
            }.getOrDefault(false)
        }
    }
}
