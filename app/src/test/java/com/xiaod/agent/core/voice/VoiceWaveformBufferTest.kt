package com.xiaod.agent.core.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

class VoiceWaveformBufferTest {

    @Test
    fun `ring buffer keeps 40 bars and shifts oldest out`() {
        val buf = VoiceWaveformBuffer()
        val afterFirst = buf.push(0.2f)
        assertEquals(40, afterFirst.size)
        assertEquals(0f, afterFirst.first(), 1e-6f)
        assertEquals(0.2f, afterFirst.last(), 1e-6f)

        var latest = afterFirst
        repeat(40) { idx ->
            latest = buf.push((idx + 1) / 100f)
        }
        assertEquals(0.01f, latest.first(), 1e-6f)
        assertEquals(0.40f, latest.last(), 1e-6f)

        val reset = buf.reset()
        assertEquals(40, reset.size)
        assertTrue(reset.all { it == 0f })
    }

    @Test
    fun `adaptive meter stays flat on quiet room and responds vividly even on low-gain mic`() {
        // 模拟低增益 VOICE_RECOGNITION 麦克风（极静房间底噪 -70 dBFS，轻声说话仅 -54 dBFS）
        val lowGainMeter = VoiceAdaptiveLevelMeter()
        repeat(5) {
            assertEquals(0f, lowGainMeter.processDbfs(-70f), 1e-6f)
        }
        var softSpeechLevel = 0f
        repeat(3) {
            softSpeechLevel = lowGainMeter.processDbfs(-54f) // +16 dB above floor
        }
        assertTrue(
            "Low-gain soft conversational voice should visibly lift waveform, got $softSpeechLevel",
            softSpeechLevel in 0.14f..0.25f,
        )
        // 说话停顿后平滑回落到 0
        var settled = softSpeechLevel
        repeat(10) {
            settled = lowGainMeter.processDbfs(-70f)
        }
        assertEquals(0f, settled, 1e-6f)
    }

    @Test
    fun `adaptive meter suppresses noisy fan floor while preserving speech contrast`() {
        // 模拟有电脑风扇/空调稳态底噪（-44 dBFS）的房间
        val noisyRoomMeter = VoiceAdaptiveLevelMeter()
        repeat(20) {
            noisyRoomMeter.processDbfs(-44f)
        }
        val idleLevel = noisyRoomMeter.processDbfs(-44f)
        assertTrue("Steady fan noise should stay quiet dots, got $idleLevel", idleLevel <= 0.02f)

        // 正常语音高于风扇 14 dB（-30 dBFS）立刻灵敏跃起
        var speechLevel = 0f
        repeat(3) {
            speechLevel = noisyRoomMeter.processDbfs(-30f)
        }
        assertTrue("Speech over fan noise should pop clearly, got $speechLevel", speechLevel in 0.12f..0.25f)
    }

    @Test
    fun `adaptive meter handles real PCM frames and keeps loud speech bounded`() {
        val meter = VoiceAdaptiveLevelMeter()
        val quiet = ShortArray(640) { 18 }
        repeat(4) {
            assertEquals(0f, meter.processFrame(quiet, quiet.size), 1e-6f)
        }
        val normalSpeech = ShortArray(640) { i -> (sin(i * 0.18) * 650).toInt().toShort() }
        var normalLevel = 0f
        repeat(3) {
            normalLevel = meter.processFrame(normalSpeech, normalSpeech.size)
        }
        assertTrue("Normal PCM speech should reach vivid bar height, got $normalLevel", normalLevel in 0.12f..0.25f)

        val loudSpeech = ShortArray(640) { i -> (sin(i * 0.18) * 14000).toInt().toShort() }
        val loudLevel = meter.processFrame(loudSpeech, loudSpeech.size)
        assertTrue("Loud speech must stay bounded <= 0.25, got $loudLevel", loudLevel in 0.18f..0.25f)
    }

    @Test
    fun `rms dB normalization clamps within waveform amplitude range`() {
        assertEquals(0f, VoiceWaveformBuffer.normalizeRmsDb(-10f), 1e-6f)
        assertEquals(0.25f, VoiceWaveformBuffer.normalizeRmsDb(20f), 1e-6f)
        val mid = VoiceWaveformBuffer.normalizeRmsDb(3f)
        assertTrue(mid in 0.10f..0.16f)
    }

    @Test
    fun `late pcm frames after stopAccepting reset are dropped cleanly`() {
        val buf = VoiceWaveformBuffer()
        buf.startAccepting()
        val active = buf.pushIfAccepting(0.2f)
        assertEquals(0.2f, active!!.last(), 1e-6f)

        val cleared = buf.reset(stopAccepting = true)
        assertTrue(cleared.all { it == 0f })
        assertEquals(null, buf.pushIfAccepting(0.25f))

        buf.startAccepting()
        val resumed = buf.pushIfAccepting(0.15f)
        assertEquals(0.15f, resumed!!.last(), 1e-6f)
        assertEquals(0f, resumed[resumed.size - 2], 1e-6f)
    }

    @Test
    fun `dictation accumulator joins multi-sentence pauses cleanly`() {
        assertEquals("", VoiceDictationAccumulator.join(emptyList(), "   "))
        assertEquals("帮我查一下天气", VoiceDictationAccumulator.join(emptyList(), " 帮我查一下天气 "))
        assertEquals(
            "你好 帮我查一下明天天气 顺便记个待办",
            VoiceDictationAccumulator.join(listOf("你好", " ", "帮我查一下明天天气"), "顺便记个待办"),
        )
    }

    @Test
    fun `requestFinishActive stops collecting while still allowing final delivery`() {
        val registry = CaptureSessionRegistry()
        val session = registry.start()
        assertTrue(registry.isCollecting(session))

        registry.requestFinishActive()
        assertFalse(registry.isCollecting(session))
        assertTrue(session.finishRequested.get())
        assertTrue(registry.tryFinish(session))
        assertTrue(registry.shouldDeliverToMain(session))

        // Cancel via stopActive blocks both tryFinish and main delivery
        val cancelled = registry.start()
        registry.stopActive()
        assertFalse(registry.isCollecting(cancelled))
        assertFalse(registry.tryFinish(cancelled))
        assertFalse(registry.shouldDeliverToMain(cancelled))
    }

    @Test
    fun `stripMarkdownForSpeech cleans formatting tokens and enforces max length`() {
        val raw = "## 标题\n**重点** [链接](https://example.com) `code`\n```kotlin\nval x = 1\n```\n- 第一条"
        val cleaned = VoiceTtsScripts.stripMarkdownForSpeech(raw)
        assertFalse(cleaned.contains("**"))
        assertFalse(cleaned.contains("##"))
        assertFalse(cleaned.contains("https://"))
        assertTrue(cleaned.contains("标题"))
        assertTrue(cleaned.contains("重点"))
        assertTrue(cleaned.contains("链接"))
        assertTrue(cleaned.contains("代码片段略"))

        val huge = "测".repeat(5000)
        assertEquals(3600, VoiceTtsScripts.stripMarkdownForSpeech(huge).length)
    }
}
