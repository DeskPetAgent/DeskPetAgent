package com.xiaod.agent.core.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager

/**
 * 唤醒应声/确认复述/确认收音期间短暂占用音频焦点。
 *
 * 这会让正在播放的视频暂停或压低，既保证用户能听清复述，也避免视频里的
 * 「发吧 / 确认」在确认窗内被麦克风收进来。焦点拿不到时，确认解析器切换
 * 到 strict 模式，要求目标/正文或唤醒前缀，绝不静默放宽。
 */
class VoiceAudioFocus(context: Context) {
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private var request: AudioFocusRequest? = null

    @Volatile
    var granted: Boolean = false
        private set

    fun request(): Boolean {
        if (granted) return true
        val manager = audioManager ?: return false
        val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setOnAudioFocusChangeListener { change ->
                granted = change == AudioManager.AUDIOFOCUS_GAIN ||
                    change == AudioManager.AUDIOFOCUS_GAIN_TRANSIENT ||
                    change == AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            }
            .build()
        request = focusRequest
        val result = runCatching { manager.requestAudioFocus(focusRequest) }
            .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        granted = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        return granted
    }

    fun abandon() {
        val manager = audioManager ?: return
        request?.let { runCatching { manager.abandonAudioFocusRequest(it) } }
        request = null
        granted = false
    }

    /**
     * 音频焦点已拿到但媒体仍在响时，说明 OEM 只压低未暂停。此时确认词必须带
     * 目标/正文或唤醒前缀，避免视频台词「发吧」被当成用户确认。
     */
    fun isOtherAudioActive(): Boolean =
        runCatching { audioManager?.isMusicActive == true }.getOrDefault(false)
}
