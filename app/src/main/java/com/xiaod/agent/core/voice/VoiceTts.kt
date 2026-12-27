package com.xiaod.agent.core.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 系统 TTS 封装（严格按需发声，仅响应用户手动点击「朗读」菜单项触发）。
 *
 * 支持懒加载冷启动排队（未提前开启语音待命时点「朗读」也能在引擎就绪后立刻开读），
 * 并按文本长度动态设置超时上限，避免长回复播报中途被固定短超时截断。
 */
class VoiceTts(context: Context) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val tracker = UtteranceTracker()
    @Volatile
    private var engine: TextToSpeech? = null
    @Volatile
    private var ready = false
    @Volatile
    private var initGeneration = 0
    private var activeCallback: ((Boolean) -> Unit)? = null
    private var timeoutRunnable: Runnable? = null
    private var pendingAfterInit: Pair<String, (Boolean) -> Unit>? = null

    fun initialize() {
        if (engine != null) return
        val generation = ++initGeneration
        var created: TextToSpeech? = null
        created = runCatching {
            TextToSpeech(appContext) { status ->
                mainHandler.post {
                    val tts = created ?: return@post
                    // 迟到的旧 onInit 不得在 shutdown/重新初始化后把 ready 置 true。
                    if (generation != initGeneration || engine !== tts) return@post
                    if (status != TextToSpeech.SUCCESS) {
                        ready = false
                        drainPendingFailure()
                        return@post
                    }
                    val languageResult = runCatching {
                        tts.language = Locale.SIMPLIFIED_CHINESE
                    }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
                    ready = languageResult != TextToSpeech.LANG_MISSING_DATA &&
                        languageResult != TextToSpeech.LANG_NOT_SUPPORTED
                    if (ready) {
                        runCatching { tts.setSpeechRate(0.96f) }
                        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) = Unit

                            override fun onDone(utteranceId: String?) {
                                mainHandler.post { finish(utteranceId, true) }
                            }

                            @Suppress("OVERRIDE_DEPRECATION")
                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String?) {
                                mainHandler.post { finish(utteranceId, false) }
                            }

                            override fun onError(utteranceId: String?, errorCode: Int) {
                                mainHandler.post { finish(utteranceId, false) }
                            }
                        })
                        val pending = pendingAfterInit
                        pendingAfterInit = null
                        if (pending != null) {
                            speak(pending.first, pending.second)
                        }
                    } else {
                        drainPendingFailure()
                    }
                }
            }
        }.getOrNull()
        if (generation != initGeneration) {
            runCatching { created?.shutdown() }
            return
        }
        engine = created
        if (created == null) {
            drainPendingFailure()
        }
    }

    val isReady: Boolean get() = ready

    /** 若引擎已就绪直接播报；否则懒初始化并在就绪后立即播报，绝不因未开语音待命而静默失败。 */
    fun speakOrQueueAfterInit(text: String, onDone: (Boolean) -> Unit) {
        if (ready && engine != null) {
            speak(text, onDone)
            return
        }
        drainPendingFailure()
        pendingAfterInit = text to onDone
        if (engine == null) {
            initialize()
        }
    }

    fun speak(text: String, onDone: (Boolean) -> Unit) {
        val tts = engine
        if (!ready || tts == null) {
            onDone(false)
            return
        }
        drainPendingFailure()
        cancelActiveCallback()
        val utteranceId = "xiaod-voice-${UUID.randomUUID()}"
        tracker.begin(utteranceId)
        val done = AtomicBoolean(false)
        activeCallback = { success ->
            if (done.compareAndSet(false, true)) {
                onDone(success)
            }
        }
        val timeoutMs = maxOf(MIN_TTS_TIMEOUT_MS, text.length * MS_PER_CHAR_TIMEOUT)
            .coerceAtMost(MAX_TTS_TIMEOUT_MS)
        val timeout = Runnable {
            runCatching { engine?.stop() }
            finish(utteranceId, false)
        }
        timeoutRunnable = timeout
        mainHandler.postDelayed(timeout, timeoutMs)
        val result = runCatching {
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        }.getOrDefault(TextToSpeech.ERROR)
        if (result != TextToSpeech.SUCCESS) {
            finish(utteranceId, false)
        }
    }

    fun stop() {
        drainPendingFailure()
        runCatching { engine?.stop() }
        cancelActiveCallback()
    }

    fun shutdown() {
        initGeneration += 1
        ready = false
        drainPendingFailure()
        cancelActiveCallback()
        val current = engine
        engine = null
        runCatching { current?.stop() }
        runCatching { current?.shutdown() }
    }

    private fun drainPendingFailure() {
        val pending = pendingAfterInit ?: return
        pendingAfterInit = null
        pending.second(false)
    }

    private fun finish(utteranceId: String?, success: Boolean) {
        // 空 utteranceId 与过期 utteranceId 一律忽略，避免旧回调干扰新播报。
        if (!tracker.matches(utteranceId)) return
        timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        timeoutRunnable = null
        tracker.clear()
        val callback = activeCallback
        activeCallback = null
        callback?.invoke(success)
    }

    private fun cancelActiveCallback() {
        timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        timeoutRunnable = null
        tracker.clear()
        activeCallback = null
    }

    private companion object {
        const val MIN_TTS_TIMEOUT_MS = 15_000L
        const val MS_PER_CHAR_TIMEOUT = 450L
        const val MAX_TTS_TIMEOUT_MS = 300_000L
    }
}
