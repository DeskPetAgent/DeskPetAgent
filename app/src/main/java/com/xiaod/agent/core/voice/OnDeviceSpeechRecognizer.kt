package com.xiaod.agent.core.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

data class VoiceCapability(
    val apiSupported: Boolean,
    val recognitionAvailable: Boolean,
    val onDeviceAvailable: Boolean,
    val embeddedOfflineAvailable: Boolean = false,
    val systemOnDeviceAvailable: Boolean = false,
) {
    val usable: Boolean
        get() = embeddedOfflineAvailable || (apiSupported && recognitionAvailable && onDeviceAvailable)

    val summary: String
        get() = when {
            embeddedOfflineAvailable -> "端侧离线可用 · 内嵌 Sherpa KWS+ASR（零静默上传）"
            apiSupported && recognitionAvailable && onDeviceAvailable -> "系统端侧识别可用 · 零静默上传"
            !apiSupported -> "Android 13 以下且离线引擎未就绪，已禁止云端回退"
            !recognitionAvailable -> "系统没有语音识别服务且离线引擎未就绪，已禁止云端回退"
            else -> "系统与内嵌端侧识别均不可用，已禁止云端回退"
        }
}

object VoiceCapabilityProbe {
    fun probe(context: Context): VoiceCapability {
        val embeddedOfflineAvailable = SherpaOnnxVoiceEngine.isAvailable(context)
        val apiSupported = Build.VERSION.SDK_INT >= 33
        val systemRecognitionAvailable = runCatching {
            SpeechRecognizer.isRecognitionAvailable(context)
        }.getOrDefault(false)
        val systemOnDeviceAvailable = if (apiSupported) {
            runCatching {
                SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
            }.getOrDefault(false)
        } else {
            false
        }
        return VoiceCapability(
            apiSupported = apiSupported || embeddedOfflineAvailable,
            recognitionAvailable = embeddedOfflineAvailable || systemRecognitionAvailable,
            onDeviceAvailable = embeddedOfflineAvailable || systemOnDeviceAvailable,
            embeddedOfflineAvailable = embeddedOfflineAvailable,
            systemOnDeviceAvailable = systemOnDeviceAvailable,
        )
    }
}

enum class VoiceListenMode {
    STANDBY,
    COMMAND,
    DICTATION,
}

sealed interface VoiceSpeechEvent {
    data object Ready : VoiceSpeechEvent
    data class Partial(val text: String) : VoiceSpeechEvent
    data class Final(val text: String) : VoiceSpeechEvent
    data class Error(val code: Int, val message: String) : VoiceSpeechEvent
}

sealed interface VoiceStartResult {
    data object Started : VoiceStartResult
    data class Failed(val reason: String) : VoiceStartResult
}

/**
 * 严格端侧语音识别封装。
 *
 * 优先使用内嵌 Sherpa-ONNX 本地 KWS + 离线流式 Zipformer ASR（零云端、零静音窃取焦点）；
 * 仅在离线引擎缺失时回落 Android 13+ createOnDeviceSpeechRecognizer，绝不回退云端。
 * stop()/destroy() 会立即停止底层采集并释放硬件录音句柄。
 */
class OnDeviceSpeechRecognizer(
    private val context: Context,
    private val onEvent: (VoiceSpeechEvent) -> Unit,
    private val onAudioLevel: (Float) -> Unit = {},
) {
    private var sherpaEngine: SherpaOnnxVoiceEngine? = null
    private var recognizer: SpeechRecognizer? = null
    private var active = false

    fun capability(): VoiceCapability = VoiceCapabilityProbe.probe(context)

    fun isAvailable(): Boolean = capability().usable && hasPermission()

    fun start(mode: VoiceListenMode): VoiceStartResult {
        if (!hasPermission()) return VoiceStartResult.Failed("麦克风权限未授权或被系统禁止")
        if (SherpaOnnxVoiceEngine.isAvailable(context)) {
            val engine = sherpaEngine ?: SherpaOnnxVoiceEngine(context, onEvent, onAudioLevel).also {
                sherpaEngine = it
            }
            active = false
            return engine.start(mode)
        }
        if (Build.VERSION.SDK_INT < 33) return VoiceStartResult.Failed("Android 13 以下不支持系统端侧识别")
        val capability = capability()
        if (!capability.onDeviceAvailable) {
            return VoiceStartResult.Failed("系统与内嵌端侧识别均不可用，已禁止云端回退")
        }
        // 系统端侧回退为低频路径：每次启动前先销毁旧实例再新建，避免 cancel() 后迟到的 ERROR_CLIENT 杀掉新会话。
        recognizer?.let { old ->
            recognizer = null
            runCatching { old.cancel() }
            runCatching { old.destroy() }
        }
        val engine = createRecognizer() ?: return VoiceStartResult.Failed("无法创建端侧识别器")
        active = true
        return try {
            engine.startListening(intentFor(mode))
            VoiceStartResult.Started
        } catch (e: SecurityException) {
            active = false
            VoiceStartResult.Failed("系统限制后台麦克风或权限被撤回")
        } catch (e: Exception) {
            active = false
            VoiceStartResult.Failed("端侧识别启动失败：${e.javaClass.simpleName}")
        }
    }

    fun stop() {
        active = false
        sherpaEngine?.stop()
        runCatching { recognizer?.cancel() }
    }

    /** 手动听写收尾：停止继续录音并刷新尾音，将完整识别结果通过 Final 事件回传。 */
    fun finishDictation() {
        sherpaEngine?.finishActive()
        if (active) {
            runCatching { recognizer?.stopListening() }
        }
    }

    fun destroy() {
        active = false
        sherpaEngine?.destroy()
        val engine = recognizer
        recognizer = null
        runCatching { engine?.cancel() }
        runCatching { engine?.destroy() }
    }

    val isListening: Boolean
        get() = sherpaEngine?.isListening == true || active

    private fun createRecognizer(): SpeechRecognizer? {
        if (Build.VERSION.SDK_INT < 31) return null
        return try {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context).also { engine ->
                recognizer = engine
                engine.setRecognitionListener(listenerFor(engine))
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun hasPermission(): Boolean = SherpaOnnxVoiceEngine.hasMicrophonePermission(context)

    private fun intentFor(mode: VoiceListenMode): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "zh-CN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            // 双保险：即使 OEM 实现忽略 createOnDevice 语义，也要求本地识别。
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                when (mode) {
                    VoiceListenMode.STANDBY -> 700L
                    VoiceListenMode.COMMAND -> 1_100L
                    VoiceListenMode.DICTATION -> 60_000L
                },
            )
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                if (mode == VoiceListenMode.DICTATION) 30_000L else 500L,
            )
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 450L)
            putExtra("android.speech.extra.DICTATION_MODE", mode == VoiceListenMode.DICTATION)
            putExtra("android.speech.extra.ORIGIN", "xiaod_voice_standby")
        }

    // cancel/destroy 后系统仍可能交付旧回调。仅检查 active 会把它当成下一轮的指令。
    private fun listenerFor(owner: SpeechRecognizer) = object : RecognitionListener {
        private fun isCurrent() = active && recognizer === owner

        override fun onReadyForSpeech(params: android.os.Bundle?) {
            if (!isCurrent()) return
            onEvent(VoiceSpeechEvent.Ready)
        }

        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) {
            if (isCurrent()) onAudioLevel(VoiceWaveformBuffer.normalizeRmsDb(rmsdB))
        }
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit

        override fun onError(error: Int) {
            if (!isCurrent()) return
            active = false
            onEvent(
                VoiceSpeechEvent.Error(
                    code = error,
                    message = errorMessage(error),
                ),
            )
        }

        override fun onResults(results: android.os.Bundle?) {
            if (!isCurrent()) return
            active = false
            val text = firstResult(results)
            onEvent(VoiceSpeechEvent.Final(text))
        }

        override fun onPartialResults(partialResults: android.os.Bundle?) {
            if (!isCurrent()) return
            val text = firstResult(partialResults)
            if (text.isNotBlank()) onEvent(VoiceSpeechEvent.Partial(text))
        }

        override fun onEvent(eventType: Int, params: android.os.Bundle?) = Unit
    }

    private fun firstResult(bundle: android.os.Bundle?): String {
        val results = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?: return ""
        return results.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    }

    private fun errorMessage(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_AUDIO -> "音频采集错误"
        SpeechRecognizer.ERROR_CLIENT -> "识别客户端错误"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "麦克风权限不足"
        SpeechRecognizer.ERROR_NETWORK,
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
        -> "端侧识别网络异常（不会回退云端）"

        SpeechRecognizer.ERROR_NO_MATCH -> "没有识别到有效语音"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "端侧识别器忙"
        SpeechRecognizer.ERROR_SERVER -> "识别服务异常"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "没有检测到语音"
        else -> "端侧识别错误 $code"
    }
}


