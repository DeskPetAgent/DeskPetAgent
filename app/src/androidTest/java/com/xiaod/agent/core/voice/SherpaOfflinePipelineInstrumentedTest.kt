package com.xiaod.agent.core.voice

import android.content.Context
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xiaod.agent.core.engine.TaskIntentParser
import com.xiaod.agent.core.model.ConfirmationActionType
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SherpaOfflinePipelineInstrumentedTest {

    private val targetContext: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private val testContext: Context
        get() = InstrumentationRegistry.getInstrumentation().context

    @Test
    fun deviceReportsEmbeddedSherpaOfflineCapability() {
        val capability = VoiceCapabilityProbe.probe(targetContext)
        Log.i(TAG, "VoiceCapability=$capability")
        assertTrue("Expected embedded Sherpa offline capability", capability.embeddedOfflineAvailable)
        assertTrue("Expected usable capability", capability.usable)
    }

    @Test
    fun bundledKwsRejectsSingleHitsAndDetectsDoubleWakeAcrossVoices() {
        val spotter = SherpaOnnxVoiceEngine.SherpaModelHolder.getOrCreateKws(targetContext)
        requireNotNull(spotter) { "Sherpa KeywordSpotter failed to load from assets" }

        val negativeAssets = listOf(
            "test_probes/01_single_wake_neg.wav",
            "test_probes/06_video_single_wake_confirm.wav",
            "test_probes/07_video_trailing_wake.wav",
            "test_probes/08_negate_confirm.wav",
            "test_probes/03_cmd_mom.wav",
        )
        for (asset in negativeAssets) {
            val hits = detectKeywords(spotter, asset)
            Log.i(TAG, "Negative KWS $asset hits=$hits")
            assertTrue("Non-wake utterance $asset must not trigger KWS: $hits", hits.isEmpty())
        }

        val femaleHits = detectKeywords(spotter, "test_probes/02_wake_yaoyao.wav")
        Log.i(TAG, "Yaoyao KWS hits=$femaleHits")
        assertTrue("Yaoyao double wake missed: $femaleHits", femaleHits.isNotEmpty())
        assertTrue(VoiceCommandParser.hasWakeWord(femaleHits.first()))
        assertNull(VoiceCommandParser.cleanCommand(femaleHits.first()))

        val maleHits = detectKeywords(spotter, "test_probes/02_wake_kangkang.wav")
        Log.i(TAG, "Kangkang KWS hits=$maleHits")
        assertTrue("Kangkang double wake missed: $maleHits", maleHits.isNotEmpty())
        assertTrue(VoiceCommandParser.hasWakeWord(maleHits.first()))
    }

    @Test
    fun bundledZipformerAsrTranscribesCommandAndBlocksUnsafeVoiceConfirmations() {
        val recognizer = SherpaOnnxVoiceEngine.SherpaModelHolder.getOrCreateAsr(targetContext)
        requireNotNull(recognizer) { "Sherpa OnlineRecognizer failed to load from assets" }

        val commandTranscript = recognizeWav(recognizer, "test_probes/03_cmd_mom.wav")
        Log.i(TAG, "ASR cmd transcript='$commandTranscript'")
        val cleaned = VoiceCommandParser.cleanCommand(commandTranscript) ?: commandTranscript
        val parsedIntent = TaskIntentParser.parse(cleaned)
        assertEquals("妈妈", parsedIntent.target)
        assertEquals("吃过了", parsedIntent.content)
        assertEquals(ConfirmationActionType.SEND_MESSAGE, parsedIntent.actionType)

        // Strict bypass probes from real acoustic ASR must not produce CONFIRM
        val singleWakeConfirm = recognizeWav(recognizer, "test_probes/06_video_single_wake_confirm.wav")
        Log.i(TAG, "ASR video_single_wake_confirm='$singleWakeConfirm'")
        assertFalse(
            "Single-wake video dialogue must not confirm under strictContext",
            VoiceCommandParser.parseConfirmation(
                singleWakeConfirm,
                target = "妈妈",
                content = "吃过了",
                strictContext = true,
            ) == VoiceConfirmationIntent.CONFIRM,
        )

        val trailingWakeConfirm = recognizeWav(recognizer, "test_probes/07_video_trailing_wake.wav")
        Log.i(TAG, "ASR video_trailing_wake='$trailingWakeConfirm'")
        assertFalse(
            "Trailing-wake video dialogue must not confirm under strictContext",
            VoiceCommandParser.parseConfirmation(
                trailingWakeConfirm,
                target = "妈妈",
                content = "吃过了",
                strictContext = true,
            ) == VoiceConfirmationIntent.CONFIRM,
        )

        val negatedConfirm = recognizeWav(recognizer, "test_probes/08_negate_confirm.wav")
        Log.i(TAG, "ASR negate_confirm='$negatedConfirm'")
        assertEquals(
            VoiceConfirmationIntent.REJECT,
            VoiceCommandParser.parseConfirmation(negatedConfirm),
        )

        val confirmTranscript = recognizeWav(recognizer, "test_probes/04_confirm.wav")
        Log.i(TAG, "ASR confirm='$confirmTranscript'")
        assertEquals(
            VoiceConfirmationIntent.CONFIRM,
            VoiceCommandParser.parseConfirmation(confirmTranscript, strictContext = false),
        )
        assertEquals(
            VoiceConfirmationIntent.NONE,
            VoiceCommandParser.parseConfirmation(
                confirmTranscript,
                target = "妈妈",
                content = "吃过了",
                strictContext = true,
            ),
        )

        val strictConfirmTranscript = recognizeWav(recognizer, "test_probes/04_confirm_strict.wav")
        Log.i(TAG, "ASR strictConfirm='$strictConfirmTranscript'")
        assertEquals(
            VoiceConfirmationIntent.CONFIRM,
            VoiceCommandParser.parseConfirmation(
                strictConfirmTranscript,
                target = "妈妈",
                content = "吃过了",
                strictContext = true,
            ),
        )

        val rejectTranscript = recognizeWav(recognizer, "test_probes/05_reject.wav")
        Log.i(TAG, "ASR reject='$rejectTranscript'")
        assertEquals(
            VoiceConfirmationIntent.REJECT,
            VoiceCommandParser.parseConfirmation(rejectTranscript),
        )
    }

    private fun detectKeywords(
        spotter: com.k2fsa.sherpa.onnx.KeywordSpotter,
        assetPath: String,
    ): List<String> {
        val samples = readWav16kFloats(assetPath)
        val padded = FloatArray(samples.size + 16_000)
        samples.copyInto(padded)
        val stream = spotter.createStream("")
        val hits = mutableListOf<String>()
        return try {
            var offset = 0
            while (offset < padded.size) {
                val end = minOf(offset + 1600, padded.size)
                stream.acceptWaveform(padded.copyOfRange(offset, end), 16_000)
                while (spotter.isReady(stream)) {
                    spotter.decode(stream)
                }
                val kw = spotter.getResult(stream).keyword.trim()
                if (kw.isNotEmpty()) {
                    hits += kw
                    spotter.reset(stream)
                }
                offset = end
            }
            hits
        } finally {
            stream.release()
        }
    }

    private fun recognizeWav(
        recognizer: com.k2fsa.sherpa.onnx.OnlineRecognizer,
        assetPath: String,
    ): String {
        val samples = readWav16kFloats(assetPath)
        val padded = FloatArray(samples.size + 24_000) // matches production 1600/1280 frame chunking + endpoint silence
        samples.copyInto(padded)
        val stream = recognizer.createStream("")
        return try {
            var offset = 0
            while (offset < padded.size) {
                val end = minOf(offset + 1280, padded.size)
                stream.acceptWaveform(padded.copyOfRange(offset, end), 16_000)
                while (recognizer.isReady(stream)) {
                    recognizer.decode(stream)
                }
                if (recognizer.isEndpoint(stream)) {
                    val resultText = recognizer.getResult(stream).text.trim()
                    if (resultText.isNotEmpty()) {
                        return resultText
                    }
                    recognizer.reset(stream)
                }
                offset = end
            }
            stream.inputFinished()
            while (recognizer.isReady(stream)) {
                recognizer.decode(stream)
            }
            recognizer.getResult(stream).text.trim()
        } finally {
            stream.release()
        }
    }

    private fun readWav16kFloats(assetPath: String): FloatArray {
        val bytes = testContext.assets.open(assetPath).use { it.readBytes() }
        var pos = 12
        var dataStart = 44
        var dataSize = bytes.size - 44
        while (pos + 8 <= bytes.size) {
            val chunkId = String(bytes, pos, 4, Charsets.US_ASCII)
            val chunkSize = ByteBuffer.wrap(bytes, pos + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (chunkId == "data") {
                dataStart = pos + 8
                dataSize = minOf(chunkSize, bytes.size - dataStart)
                break
            }
            pos += 8 + chunkSize + (chunkSize and 1)
        }
        val sampleCount = dataSize / 2
        val shorts = ShortArray(sampleCount)
        ByteBuffer.wrap(bytes, dataStart, sampleCount * 2)
            .order(ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer()
            .get(shorts)
        return FloatArray(sampleCount) { i -> shorts[i] / 32768.0f }
    }

    companion object {
        private const val TAG = "SherpaInstrumentedTest"
    }
}
