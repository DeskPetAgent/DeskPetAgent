package com.xiaod.agent.core.voice

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 实时语音点状声纹环形缓冲（40 柱，零额外音频线程、零空闲消耗）。
 */
class VoiceWaveformBuffer(
    private val capacity: Int = DEFAULT_BAR_COUNT,
) {
    private val lock = Any()
    private val samples = FloatArray(capacity)
    private var cursor = 0
    private var accepting = true

    fun startAccepting() = synchronized(lock) {
        accepting = true
    }

    /** 仅在允许接收时推进环形缓冲；停麦后晚到的 PCM 帧返回 null，避免回写鬼影声纹。 */
    fun pushIfAccepting(rawLevel: Float): List<Float>? = synchronized(lock) {
        if (!accepting) return@synchronized null
        pushLocked(rawLevel)
    }

    fun push(rawLevel: Float): List<Float> = synchronized(lock) {
        pushLocked(rawLevel)
    }

    private fun pushLocked(rawLevel: Float): List<Float> {
        val clamped = rawLevel.coerceIn(0f, 1f)
        samples[cursor] = clamped
        cursor = (cursor + 1) % capacity
        val out = ArrayList<Float>(capacity)
        for (i in 0 until capacity) {
            out.add(samples[(cursor + i) % capacity])
        }
        return out
    }

    fun reset(stopAccepting: Boolean = false): List<Float> = synchronized(lock) {
        if (stopAccepting) accepting = false
        samples.fill(0f)
        cursor = 0
        ZERO_LEVELS
    }

    companion object {
        const val DEFAULT_BAR_COUNT = 40
        const val MAX_WAVEFORM_AMPLITUDE = 0.25f
        val ZERO_LEVELS: List<Float> = List(DEFAULT_BAR_COUNT) { 0f }

        /** 计算 16-bit PCM 帧的 RMS+Peak 混合有效幅值（dBFS），突出语语音节起伏又抑制单点毛刺。 */
        fun computeFrameDbfs(pcm: ShortArray, count: Int): Float {
            val len = count.coerceIn(0, pcm.size)
            if (len == 0) return SILENCE_DBFS
            var sumSq = 0.0
            var maxAbs = 0
            for (i in 0 until len) {
                val raw = pcm[i].toInt()
                val absVal = if (raw == Short.MIN_VALUE.toInt()) 32768 else abs(raw)
                if (absVal > maxAbs) maxAbs = absVal
                val norm = raw / 32768.0
                sumSq += norm * norm
            }
            val rms = sqrt(sumSq / len)
            val peak = maxAbs / 32768.0
            val effective = 0.65 * rms + 0.35 * peak
            if (effective <= MIN_RMS_EPSILON) return SILENCE_DBFS
            return (20.0 * log10(effective)).toFloat().coerceIn(SILENCE_DBFS, 0f)
        }

        /** 无状态单帧回退估算（单测/外部调用兼容）。 */
        fun computeNormalizedLevel(pcm: ShortArray, count: Int): Float {
            val dbfs = computeFrameDbfs(pcm, count)
            val normalized = ((dbfs - FALLBACK_MIN_DBFS) / (FALLBACK_MAX_DBFS - FALLBACK_MIN_DBFS))
                .coerceIn(0f, 1f)
            if (normalized <= 0f) return 0f
            return (normalized.pow(0.85f) * MAX_WAVEFORM_AMPLITUDE).coerceIn(0f, MAX_WAVEFORM_AMPLITUDE)
        }

        /** 系统 SpeechRecognizer 回退路径的 dB 电平（通常 -2..10 dB）归一化。 */
        fun normalizeRmsDb(rmsDb: Float): Float {
            val linear = ((rmsDb + 2f) / 10f).coerceIn(0f, 1f)
            return (linear * MAX_WAVEFORM_AMPLITUDE).coerceIn(0f, MAX_WAVEFORM_AMPLITUDE)
        }

        private const val MIN_RMS_EPSILON = 1e-5
        private const val SILENCE_DBFS = -96f
        private const val FALLBACK_MIN_DBFS = -60f
        private const val FALLBACK_MAX_DBFS = -24f
    }
}

/**
 * 自适应环境底噪 + 软自动增益（AGC）实时声纹电平计（纯 Kotlin，适配 40ms/25Hz 音频帧）。
 *
 * 解决 Android `VOICE_RECOGNITION` 关闭硬件 AGC 后各机型原始增益差异极大的问题：
 * 1. 自动贴合当前房间真实环境底噪（无论极静卧室 -72 dBFS 还是风扇空调 -42 dBFS），不说话时严守 0 呈细腻圆点；
 * 2. 超过底噪 +4 dB 门限即起跳，按自适应动态跨度（默认 18 dB）映射到 0.04..0.25，
 *    正常距离轻声说话也能打出灵动饱满的高低波峰，大声说时平滑放宽量程不顶死平削；
 * 3. 快攻慢放包络（attack 0.78 / release 0.48）呈现自然呼吸感。
 */
class VoiceAdaptiveLevelMeter {
    private var initialized = false
    private var noiseFloorDb = INITIAL_NOISE_FLOOR_DB
    private var speechSpanDb = DEFAULT_SPEECH_SPAN_DB
    private var smoothedLevel = 0f

    fun reset() {
        initialized = false
        noiseFloorDb = INITIAL_NOISE_FLOOR_DB
        speechSpanDb = DEFAULT_SPEECH_SPAN_DB
        smoothedLevel = 0f
    }

    fun processFrame(pcm: ShortArray, count: Int): Float =
        processDbfs(VoiceWaveformBuffer.computeFrameDbfs(pcm, count))

    fun processDbfs(dbfs: Float): Float {
        if (dbfs <= SILENCE_CUTOFF_DB) {
            smoothedLevel = decayToZero(smoothedLevel)
            return smoothedLevel
        }

        if (!initialized) {
            // 首帧立即贴合当前环境底噪；若用户在第 0ms 就已经开口（很高电平），用 -48 dBFS 封顶防止底噪偏高。
            noiseFloorDb = min(dbfs, INITIAL_FLOOR_CAP_DB).coerceIn(MIN_FLOOR_DB, MAX_FLOOR_DB)
            initialized = true
        } else {
            when {
                dbfs < noiseFloorDb -> {
                    // 环境更安静时快速下沉校准
                    noiseFloorDb = (noiseFloorDb * 0.65f + dbfs * 0.35f)
                        .coerceIn(MIN_FLOOR_DB, MAX_FLOOR_DB)
                }

                dbfs < noiseFloorDb + AMBIENT_TRACK_BAND_DB -> {
                    // 稳态背景噪声（空调/风扇）缓慢跟踪吸收，不把说话声吞成底噪
                    noiseFloorDb = (noiseFloorDb * 0.96f + dbfs * 0.04f)
                        .coerceIn(MIN_FLOOR_DB, MAX_FLOOR_DB)
                }
            }
        }

        val aboveGateDb = dbfs - (noiseFloorDb + NOISE_GATE_MARGIN_DB)
        val rawTarget = if (aboveGateDb <= 0f) {
            // 安静期缓慢把量程收回到灵敏默认跨度
            speechSpanDb = (speechSpanDb * 0.992f + DEFAULT_SPEECH_SPAN_DB * 0.008f)
                .coerceIn(MIN_SPAN_DB, MAX_SPAN_DB)
            0f
        } else {
            if (aboveGateDb > speechSpanDb) {
                // 大声说话时平滑扩宽量程，保留波峰起伏层次
                speechSpanDb = (speechSpanDb * 0.75f + aboveGateDb * 0.25f)
                    .coerceIn(MIN_SPAN_DB, MAX_SPAN_DB)
            } else {
                val targetSpan = max(DEFAULT_SPEECH_SPAN_DB, aboveGateDb * 1.15f)
                speechSpanDb = (speechSpanDb * 0.985f + targetSpan * 0.015f)
                    .coerceIn(MIN_SPAN_DB, MAX_SPAN_DB)
            }
            val ratio = (aboveGateDb / speechSpanDb).coerceIn(0f, 1f)
            (MIN_ACTIVE_LEVEL + (VoiceWaveformBuffer.MAX_WAVEFORM_AMPLITUDE - MIN_ACTIVE_LEVEL) * ratio.pow(0.82f))
                .coerceIn(0f, VoiceWaveformBuffer.MAX_WAVEFORM_AMPLITUDE)
        }

        smoothedLevel = if (rawTarget >= smoothedLevel) {
            smoothedLevel * (1f - ATTACK_ALPHA) + rawTarget * ATTACK_ALPHA
        } else if (rawTarget <= 0f) {
            decayToZero(smoothedLevel)
        } else {
            smoothedLevel * (1f - RELEASE_ALPHA) + rawTarget * RELEASE_ALPHA
        }
        return smoothedLevel
    }

    private fun decayToZero(current: Float): Float {
        val next = current * (1f - RELEASE_ALPHA)
        return if (next < ZERO_SNAP_EPSILON) 0f else next
    }

    private companion object {
        const val SILENCE_CUTOFF_DB = -92f
        const val INITIAL_NOISE_FLOOR_DB = -58f
        const val INITIAL_FLOOR_CAP_DB = -48f
        const val MIN_FLOOR_DB = -78f
        const val MAX_FLOOR_DB = -32f
        const val AMBIENT_TRACK_BAND_DB = 7.0f
        const val NOISE_GATE_MARGIN_DB = 4.0f
        const val DEFAULT_SPEECH_SPAN_DB = 18.0f
        const val MIN_SPAN_DB = 15.0f
        const val MAX_SPAN_DB = 36.0f
        const val MIN_ACTIVE_LEVEL = 0.042f
        const val ATTACK_ALPHA = 0.78f
        const val RELEASE_ALPHA = 0.48f
        const val ZERO_SNAP_EPSILON = 0.012f
    }
}

/**
 * 持续听写模式（DICTATION）的多段句间拼接纯逻辑：
 * 说话途中自然停顿不中断、不自动发送，仅将已收口段落与当前流式片段顺序合并。
 */
object VoiceDictationAccumulator {
    fun join(committedSegments: List<String>, currentSegment: String): String {
        val parts = ArrayList<String>(committedSegments.size + 1)
        for (segment in committedSegments) {
            val trimmed = segment.trim()
            if (trimmed.isNotEmpty()) parts.add(trimmed)
        }
        val current = currentSegment.trim()
        if (current.isNotEmpty()) parts.add(current)
        return parts.joinToString(" ")
    }
}
