package com.xiaod.agent.core.cua

import com.xiaod.agent.core.llm.DeepSeekClient
import com.xiaod.agent.core.llm.DeepSeekConfig
import com.xiaod.agent.core.llm.DeepSeekRequest
import com.xiaod.agent.core.llm.DeepSeekResponse
import com.xiaod.agent.core.llm.DeepSeekUsage
import com.xiaod.agent.core.llm.redactSecrets
import com.xiaod.agent.core.llm.redactSecretsWithReport
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class R3LateVisionAndHeaderTest {
    private val registry = VisionStreamRuntimeRegistry
    private val config = CuaVisionConfig(
        enabled = true,
        apiKey = "test-only",
        baseUrl = "https://vision.example.com/v1",
        model = "test-model",
    ).let { it.copy(boundCredentialFingerprint = it.credentialFingerprint) }

    @Before fun setup() = registry.resetForTests()
    @After fun teardown() = registry.resetForTests()

    private fun frame() = SanitizedVisionFrame("QUJD", 8, 8, IntBounds(0, 0, 8, 8), 8, 8, 0, 1L, 3)

    @Test
    fun directClientRejectsReplyFromBeforeReauthorization() = runBlocking {
        var calls = 0
        val http = object : DeepSeekClient() {
            override suspend fun chat(
                config: DeepSeekConfig,
                request: DeepSeekRequest,
                totalTimeoutMs: Long,
            ): DeepSeekResponse {
                if (++calls == 1) {
                    registry.blockImageEgressForUserRevocation("stop during response")
                    registry.unblockImageEgressByExplicitUserOptIn()
                }
                return DeepSeekResponse("«tap@100,200»", emptyList(), DeepSeekUsage(), "stop")
            }
        }
        val client = VisionCuaRilClient(http) { config }
        val old = frame()
        suspend fun plan(input: SanitizedVisionFrame) = client.generateTurnChunks("goal", "tree", emptyList(), input)
        assertEquals("image_egress_blocked_by_user", plan(old).exceptionOrNull()?.message)
        assertTrue(plan(old).isFailure)
        assertEquals(1, calls)
        assertTrue(plan(frame()).getOrThrow().usedVision)
        assertEquals(2, calls)
    }

    @Test
    fun hybridDiscardsLateSuccessAndUsesTextOnce() = runBlocking {
        var textCalls = 0
        var visionCalls = 0
        val text = object : CuaRilModelClient {
            override suspend fun generateTurnChunks(goal: String, maskedTreePrompt: String, historyTrace: List<String>): Result<List<String>> {
                textCalls++
                return Result.success(listOf("«read!\"tree\"»\n"))
            }
        }
        val vision = object : CuaRilModelClient by text {
            override suspend fun generateTurnChunks(
                goal: String,
                maskedTreePrompt: String,
                historyTrace: List<String>,
                visionFrame: SanitizedVisionFrame?,
            ): Result<CuaRilTurnOutput> {
                visionCalls++
                registry.blockImageEgressForUserRevocation("stop")
                return Result.success(CuaRilTurnOutput(listOf("«tap@100,200»\n"), usedVision = true))
            }
        }
        val hybrid = HybridCuaRilClient(vision, text, { config })
        val result = hybrid.generateTurnChunks("goal", "tree", emptyList(), frame()).getOrThrow()
        assertFalse(result.usedVision)
        assertEquals(listOf("«read!\"tree\"»\n"), result.chunks)
        assertEquals(1, visionCalls)
        assertEquals(1, textCalls)
    }

    @Test
    fun schemeOutsideQuotedAndCompoundCredentialsCannotExposeSuffix() {
        val cases = listOf(
            """Authorization: Bearer "prefix TRACE_MARKER" """,
            """authorization=Basic 'a&TRACE_MARKER' """,
            """{"authorization":"Bearer a, TRACE_MARKER"}""",
            """\"token\":Token \"a;TRACE_MARKER\" """,
            """'token': Bearer ['a]','TRACE_MARKER']""",
            """secret=Basic {"next":"}","data":"TRACE_MARKER"}""",
        )
        for (input in cases) {
            val masked = redactSecrets("$input; reason=retry")
            assertFalse(masked.contains("TRACE_MARKER"))
            assertTrue(masked.contains("****"))
            assertTrue(masked.contains("reason=retry"))
        }
        val prose = "The secret token expired before verification"
        assertEquals(prose, redactSecrets(prose))
    }

    @Test
    fun malformedHeaderAndPreMaskedFieldOrSchemeFailClosed() {
        val bad = redactSecretsWithReport("""Authorization: Bearer "open TRACE_MARKER""")
        assertTrue(bad.hadAmbiguousBoundary)
        assertFalse(bad.text.contains("TRACE_MARKER"))
        val http = DeepSeekClient()
        for (key in listOf("token", "Basic")) {
            val masked = http.sanitizeMessage("""token: Basic "a TRACE_MARKER", reason=retry""", key)
            assertFalse(masked.contains("TRACE_MARKER"))
            assertTrue(masked.contains("reason=retry"))
        }
    }
}
