package com.xiaod.agent.core.cua

import com.xiaod.agent.core.llm.DeepSeekApiException
import com.xiaod.agent.core.llm.DeepSeekClient
import com.xiaod.agent.core.llm.DeepSeekConfig
import com.xiaod.agent.core.llm.DeepSeekMessage
import com.xiaod.agent.core.llm.DeepSeekNetworkException
import com.xiaod.agent.core.llm.DeepSeekRequest
import com.xiaod.agent.core.llm.DeepSeekResponse
import com.xiaod.agent.core.llm.DeepSeekResponseParser
import com.xiaod.agent.core.llm.DeepSeekUsage
import com.xiaod.agent.core.llm.LlmContentPart
import com.xiaod.agent.core.llm.redactSecrets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Skydive 阶段 B 交付三：多模态消息零破坏扩展、视觉快脑独立凭据隔离、
 * 快慢双脑路由/降级/取消透传与图像载荷脱敏单测。
 */
class CuaVisionRilClientTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private class FakeDeepSeekClient(
        private val handler: (DeepSeekConfig, DeepSeekRequest) -> DeepSeekResponse = { _, _ ->
            visionResponse("«tap@500,600»")
        },
    ) : DeepSeekClient(serviceLabel = "视觉模型") {
        var calls = 0
        var lastConfig: DeepSeekConfig? = null
        var lastRequest: DeepSeekRequest? = null
        var lastTimeoutMs: Long = 0L
        override suspend fun chat(
            config: DeepSeekConfig,
            request: DeepSeekRequest,
            totalTimeoutMs: Long,
        ): DeepSeekResponse {
            calls += 1
            lastConfig = config
            lastRequest = request
            lastTimeoutMs = totalTimeoutMs
            return handler(config, request)
        }
    }

    private class FakeRilClient(
        private val responder: suspend (
            goal: String,
            maskedTreePrompt: String,
            historyTrace: List<String>,
            visionFrame: SanitizedVisionFrame?,
        ) -> Result<List<String>>,
    ) : CuaRilModelClient {
        var calls = 0
        val seenFrames = ArrayList<SanitizedVisionFrame?>()
        override suspend fun generateTurnChunks(
            goal: String,
            maskedTreePrompt: String,
            historyTrace: List<String>,
        ): Result<List<String>> {
            calls += 1
            seenFrames.add(null)
            return responder(goal, maskedTreePrompt, historyTrace, null)
        }

        override suspend fun generateTurnChunks(
            goal: String,
            maskedTreePrompt: String,
            historyTrace: List<String>,
            visionFrame: SanitizedVisionFrame?,
        ): Result<CuaRilTurnOutput> {
            calls += 1
            seenFrames.add(visionFrame)
            return responder(goal, maskedTreePrompt, historyTrace, visionFrame).map { chunks ->
                CuaRilTurnOutput(chunks = chunks, usedVision = visionFrame != null)
            }
        }
    }

    private fun visionConfig(
        enabled: Boolean = true,
        baseUrl: String = "https://vision.example.com/v1",
        apiKey: String = "sk-vision-key-123456",
        model: String = "glm-4v-flash",
        bind: Boolean = true,
    ): CuaVisionConfig {
        val draft = CuaVisionConfig(enabled = enabled, apiKey = apiKey, baseUrl = baseUrl, model = model)
        return draft.copy(boundCredentialFingerprint = if (bind) draft.credentialFingerprint else null)
    }

    private fun frame(base64: String = "QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVo="): SanitizedVisionFrame =
        SanitizedVisionFrame(
            jpegBase64 = base64,
            bitmapWidth = 540,
            bitmapHeight = 960,
            captureBounds = IntBounds(0, 0, 1080, 2400),
            screenWidth = 1080,
            screenHeight = 2400,
            maskedRegionCount = 1,
            dHash = 123456789L,
            jpegBytesSize = 64,
        )

    /** 基线提交 6bc5361 的 `DeepSeekMessage.toJson()` 逐行复刻，用于验证 `contentParts == null` 时输出逐字节一致。 */
    private fun legacyToJson(message: DeepSeekMessage): JSONObject = JSONObject().apply {
        put("role", message.role)
        if (message.content != null) {
            put("content", message.content)
        } else if (message.toolCallsJson != null) {
            put("content", JSONObject.NULL)
        }
        message.toolCallsJson?.let { put("tool_calls", JSONArray(it)) }
        message.toolCallId?.let { put("tool_call_id", it) }
        message.name?.let { put("name", it) }
    }

    @Test
    fun `deepseek message toJson stays byte identical when contentParts is null`() {
        val messages = listOf(
            DeepSeekMessage("user", "hello"),
            DeepSeekMessage("assistant", toolCallsJson = """[{"id":"c1","type":"function"}]"""),
            DeepSeekMessage("tool", content = "ok", toolCallId = "c1", name = "operate_phone"),
            DeepSeekMessage("system", "sys"),
            DeepSeekMessage("assistant", content = null),
        )
        messages.forEach { message ->
            val legacy = legacyToJson(message).toString()
            val actual = message.toJson().toString()
            assertEquals("message=$message", legacy, actual)
            assertFalse(actual.contains("contentParts"))
        }
        assertEquals("""{"role":"user","content":"hello"}""", DeepSeekMessage("user", "hello").toJson().toString())
    }

    @Test
    fun `contentParts serializes standard openai vision image_url data uri`() {
        val message = DeepSeekMessage(
            role = "user",
            contentParts = listOf(
                LlmContentPart.Text("看看这张图"),
                LlmContentPart.ImageDataUrl("image/jpeg", "QUJDRA=="),
            ),
        )
        val json = message.toJson()
        val content = json.getJSONArray("content")
        assertEquals(2, content.length())
        assertEquals("text", content.getJSONObject(0).getString("type"))
        assertEquals("看看这张图", content.getJSONObject(0).getString("text"))
        val imagePart = content.getJSONObject(1)
        assertEquals("image_url", imagePart.getString("type"))
        val imageUrl = imagePart.getJSONObject("image_url")
        assertEquals("data:image/jpeg;base64,QUJDRA==", imageUrl.getString("url"))
        assertEquals("low", imageUrl.getString("detail"))

        val explicitDetail = DeepSeekMessage(
            role = "user",
            contentParts = listOf(LlmContentPart.ImageDataUrl("image/png", "QUJD", detail = "high")),
        ).toJson().getJSONArray("content").getJSONObject(0).getJSONObject("image_url")
        assertEquals("high", explicitDetail.getString("detail"))
        assertEquals("data:image/png;base64,QUJD", explicitDetail.getString("url"))
    }

    @Test
    fun `vision client uses isolated base url key and model and sends image frame`() = runBlocking {
        val fake = FakeDeepSeekClient()
        val providerConfig = visionConfig()
        val client = VisionCuaRilClient(fake) { providerConfig }
        val visionFrame = frame()

        val result = client.generateTurnChunks("点开视频", "脱敏节点树", listOf("step"), visionFrame)

        assertTrue(result.isSuccess)
        assertTrue(result.getOrThrow().usedVision)
        assertEquals(listOf("«tap@500,600»\n"), result.getOrThrow().chunks)
        assertEquals(1, fake.calls)
        val sentConfig = requireNotNull(fake.lastConfig)
        assertEquals("sk-vision-key-123456", sentConfig.apiKey)
        assertEquals("https://vision.example.com/v1", sentConfig.baseUrl)
        assertEquals("glm-4v-flash", sentConfig.model)
        assertFalse(sentConfig.offlineMode)
        assertFalse("严禁把 DeepSeek 默认地址用于视觉请求", sentConfig.baseUrl.contains("deepseek"))
        assertEquals(VisionCuaRilClient.TURN_TIMEOUT_MS, fake.lastTimeoutMs)

        val request = requireNotNull(fake.lastRequest)
        assertEquals("glm-4v-flash", request.model)
        assertTrue(request.toolsJson == null)
        assertEquals(2, request.messages.size)
        assertEquals("system", request.messages[0].role)
        assertEquals(CuaPromptFormatter.VISION_SYSTEM_PROMPT, request.messages[0].content)
        val userMessage = request.messages[1]
        assertEquals("user", userMessage.role)
        val parts = requireNotNull(userMessage.contentParts)
        assertEquals(2, parts.size)
        assertEquals(LlmContentPart.Text("脱敏节点树"), parts[0])
        val imagePart = parts[1] as LlmContentPart.ImageDataUrl
        assertEquals("image/jpeg", imagePart.mimeType)
        assertEquals(visionFrame.jpegBase64, imagePart.base64Data)
        assertEquals("low", imagePart.detail)
        val wire = request.toJsonString()
        assertTrue(wire.contains("data:image/jpeg;base64,${visionFrame.jpegBase64}"))
        assertTrue(wire.contains("\"type\":\"image_url\""))
    }

    @Test
    fun `vision client refuses to send when config unusable or frame missing`() = runBlocking {
        val fake = FakeDeepSeekClient()
        val disabled = VisionCuaRilClient(fake) { visionConfig(enabled = false) }
        val disabledResult = disabled.generateTurnChunks("目标", "树", emptyList(), frame())
        assertTrue(disabledResult.isFailure)
        assertEquals("vision_unavailable_or_incomplete", disabledResult.exceptionOrNull()?.message)
        assertEquals(0, fake.calls)

        val badBinding = VisionCuaRilClient(fake) { visionConfig(bind = false) }
        val badBindingResult = badBinding.generateTurnChunks("目标", "树", emptyList(), frame())
        assertTrue(badBindingResult.isFailure)
        assertEquals("vision_unavailable_or_incomplete", badBindingResult.exceptionOrNull()?.message)
        assertEquals(0, fake.calls)

        val missingFrame = disabled.generateTurnChunks("目标", "树", emptyList(), null)
        assertTrue(missingFrame.isFailure)
        assertEquals("vision_frame_missing", missingFrame.exceptionOrNull()?.message)
        assertEquals(0, fake.calls)

        // 三参数方法对视觉客户端不适用，拒绝发网。
        val threeArg = disabled.generateTurnChunks("目标", "树", emptyList())
        assertTrue(threeArg.isFailure)
        assertEquals(0, fake.calls)
    }

    @Test
    fun `hybrid routes to vision brain when frame present and config usable`() = runBlocking {
        val visionFake = FakeDeepSeekClient { _, _ -> visionResponse("«tap@500,600»") }
        val textFake = FakeRilClient { _, _, _, _ -> Result.success(listOf("«read!\"文本\"»\n")) }
        val logs = ArrayList<String>()
        val providerConfig = visionConfig()
        val hybrid = HybridCuaRilClient(
            visionClient = VisionCuaRilClient(visionFake) { providerConfig },
            textClient = textFake,
            visionConfigProvider = { providerConfig },
            onFallback = { logs.add(it) },
        )

        val result = hybrid.generateTurnChunks("点图标", "树", emptyList(), frame())

        assertTrue(result.getOrThrow().usedVision)
        assertEquals(listOf("«tap@500,600»\n"), result.getOrThrow().chunks)
        assertEquals(1, visionFake.calls)
        assertEquals(0, textFake.calls)
        assertTrue(logs.isEmpty())
    }

    @Test
    fun `hybrid skips vision when frame null or config unusable`() = runBlocking {
        val visionFake = FakeDeepSeekClient()
        val textFake = FakeRilClient { _, _, _, _ -> Result.success(listOf("«read!\"文本\"»\n")) }
        val providerConfig = visionConfig()
        val hybrid = HybridCuaRilClient(
            visionClient = VisionCuaRilClient(visionFake) { providerConfig },
            textClient = textFake,
            visionConfigProvider = { providerConfig },
        )

        val noFrameOutput = hybrid.generateTurnChunks("目标", "树", emptyList(), null).getOrThrow()
        assertEquals(listOf("«read!\"文本\"»\n"), noFrameOutput.chunks)
        assertFalse(noFrameOutput.usedVision)
        assertEquals(0, visionFake.calls)
        assertEquals(1, textFake.calls)

        val disabledConfig = visionConfig(enabled = false)
        val hybridDisabled = HybridCuaRilClient(
            visionClient = VisionCuaRilClient(visionFake) { disabledConfig },
            textClient = textFake,
            visionConfigProvider = { disabledConfig },
        )
        val disabledOutput = hybridDisabled.generateTurnChunks("目标", "树", emptyList(), frame()).getOrThrow()
        assertEquals(listOf("«read!\"文本\"»\n"), disabledOutput.chunks)
        assertFalse(disabledOutput.usedVision)
        assertEquals(0, visionFake.calls)
        assertEquals(2, textFake.calls)
    }

    @Test
    fun `hybrid falls back to text brain on non cancellation vision failures with sanitized log`() = runBlocking {
        val failures = listOf(
            DeepSeekApiException(429, "请求过于频繁，请稍后再试"),
            DeepSeekApiException(500, "视觉模型 服务暂时不可用（HTTP 500）"),
            DeepSeekApiException(401, "视觉模型 API Key 无效或已过期，请在设置中更新"),
            DeepSeekNetworkException("请求 视觉模型 超时（超过单轮总时长上限）"),
            DeepSeekNetworkException("响应不是合法的 JSON"),
        )
        val visionKey = "sk-vision-key-123456"
        val framePayload = "QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVo="
        failures.forEach { failure ->
            val visionFake = FakeDeepSeekClient { _, _ -> throw failure }
            val textFake = FakeRilClient { _, _, _, _ -> Result.success(listOf("«read!\"文本兜底\"»\n")) }
            val logs = ArrayList<String>()
            val providerConfig = visionConfig(apiKey = visionKey)
            val hybrid = HybridCuaRilClient(
                visionClient = VisionCuaRilClient(visionFake) { providerConfig },
                textClient = textFake,
                visionConfigProvider = { providerConfig },
                onFallback = { logs.add(it) },
            )

            val result = hybrid.generateTurnChunks("点右上角叉号", "树", emptyList(), frame(framePayload))

            assertEquals("failure=$failure", listOf("«read!\"文本兜底\"»\n"), result.getOrThrow().chunks)
            assertFalse("降级文本结果 usedVision 必须为 false", result.getOrThrow().usedVision)
            assertEquals(1, visionFake.calls)
            assertEquals(1, textFake.calls)
            assertEquals(1, logs.size)
            val log = logs.single()
            assertTrue("日志必须说明已降级: $log", log.contains("降级"))
            assertFalse("日志绝不能泄露视觉 Key", log.contains(visionKey))
            assertFalse("日志绝不能泄露图像载荷", log.contains(framePayload))
            assertFalse("日志绝不能泄露 base64 标记", log.contains("base64"))
            assertFalse("日志绝不能回显视觉模型异常文案", log.contains("API Key 无效"))
        }
    }

    @Test
    fun `hybrid rethrows cancellation exception and never falls back`() = runBlocking {
        val textFake = FakeRilClient { _, _, _, _ -> Result.success(listOf("«read!\"文本\"»\n")) }
        val logs = ArrayList<String>()
        val providerConfig = visionConfig()

        val throwingVision = FakeRilClient { _, _, _, _ -> throw CancellationException("emergency_stop") }
        val hybridThrow = HybridCuaRilClient(
            visionClient = throwingVision,
            textClient = textFake,
            visionConfigProvider = { providerConfig },
            onFallback = { logs.add(it) },
        )
        try {
            hybridThrow.generateTurnChunks("目标", "树", emptyList(), frame())
            fail("CancellationException must be rethrown")
        } catch (ce: CancellationException) {
            assertEquals("emergency_stop", ce.message)
        }
        assertEquals(0, textFake.calls)
        assertTrue(logs.isEmpty())

        val failingVision = FakeRilClient { _, _, _, _ -> Result.failure(CancellationException("wrapped_cancel")) }
        val hybridFailure = HybridCuaRilClient(
            visionClient = failingVision,
            textClient = textFake,
            visionConfigProvider = { providerConfig },
            onFallback = { logs.add(it) },
        )
        try {
            hybridFailure.generateTurnChunks("目标", "树", emptyList(), frame())
            fail("Wrapped CancellationException must be rethrown")
        } catch (ce: CancellationException) {
            assertEquals("wrapped_cancel", ce.message)
        }
        assertEquals(0, textFake.calls)
        assertTrue(logs.isEmpty())
    }

    @Test
    fun `sanitized frame and image part toString never leak base64 payload`() {
        val payload = "QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVo="
        val text = frame(payload).toString()
        assertFalse(text.contains(payload))
        assertTrue(text.contains("jpegBase64=***"))
        assertTrue(text.contains("540x960"))
        assertTrue(text.contains("maskedRegions=1"))

        val partText = LlmContentPart.ImageDataUrl("image/jpeg", payload).toString()
        assertFalse(partText.contains(payload))
        assertTrue(partText.contains("base64Data=***"))
    }

    @Test
    fun `deepseek client redacts image data uri and key echoed in error body`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"error":{"message":"bad data:image/jpeg;base64,QUJDREVGRw== leaked sk-vision-secret-key-9999"}}""",
                ),
        )
        val key = "sk-vision-secret-key-9999"
        val config = DeepSeekConfig(
            apiKey = key,
            baseUrl = server.url("/").toString().trimEnd('/'),
            model = "vision-model",
            offlineMode = false,
        )
        val request = DeepSeekRequest(
            model = "vision-model",
            messages = listOf(DeepSeekMessage("user", "ping")),
            toolsJson = null,
        )
        var caught: DeepSeekApiException? = null
        try {
            runBlocking { DeepSeekClient(serviceLabel = "视觉模型").chat(config, request) }
        } catch (e: DeepSeekApiException) {
            caught = e
        }
        val error = requireNotNull(caught) { "expected DeepSeekApiException" }
        assertTrue(error.userMessage.contains("[REDACTED_IMAGE_DATA]"))
        assertFalse(error.userMessage.contains("QUJDREVGRw"))
        assertFalse(error.userMessage.contains(key))
    }

    @Test
    fun `real http client sends openai vision content array over wire`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"choices":[{"message":{"role":"assistant","content":"«tap@500,600»"},"finish_reason":"stop"}]}""",
                ),
        )
        val config = DeepSeekConfig(
            apiKey = "sk-wire-test-123456",
            baseUrl = server.url("/").toString().trimEnd('/'),
            model = "vision-model",
            offlineMode = false,
        )
        val request = DeepSeekRequest(
            model = "vision-model",
            messages = listOf(
                DeepSeekMessage("system", "sys"),
                DeepSeekMessage(
                    role = "user",
                    contentParts = listOf(
                        LlmContentPart.Text("节点树"),
                        LlmContentPart.ImageDataUrl("image/jpeg", "QUJDRA==", detail = "low"),
                    ),
                ),
            ),
            temperature = 0.0,
            maxTokens = 768,
            toolsJson = null,
        )

        val response = DeepSeekClient(serviceLabel = "视觉模型").chat(config, request)
        assertEquals("«tap@500,600»", response.content)

        val recorded = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(recorded)
        val body = JSONObject(recorded!!.body.readUtf8())
        assertEquals("vision-model", body.getString("model"))
        val sentMessages = body.getJSONArray("messages")
        val userContent = sentMessages.getJSONObject(1).getJSONArray("content")
        assertEquals(2, userContent.length())
        assertEquals("节点树", userContent.getJSONObject(0).getString("text"))
        val imageUrl = userContent.getJSONObject(1).getJSONObject("image_url")
        assertEquals("data:image/jpeg;base64,QUJDRA==", imageUrl.getString("url"))
        assertEquals("low", imageUrl.getString("detail"))
        assertFalse(body.has("tools"))
    }

    @Test
    fun `vision system prompt pins window coordinates masked secret handoff and max three actions`() {
        val prompt = CuaPromptFormatter.VISION_SYSTEM_PROMPT
        assertTrue(prompt.contains("«tap@x,y»"))
        assertTrue(prompt.contains("0..1000"))
        assertTrue(prompt.contains("所附截图窗口区域"))
        assertTrue(prompt.contains("[MASKED_SECRET]"))
        assertTrue(prompt.contains("«handoff!masked_privacy»"))
        assertTrue(prompt.contains("最多 3 条"))
        assertTrue(prompt.contains("黑色遮罩"))
        assertTrue(prompt.contains("«tap#编号»"))
        assertTrue(prompt.contains("«tap_text!\"...\"»"))
    }

    private val FALLBACK_LOG_REGEX = Regex(
        """^视觉模型调用失败（[A-Za-z0-9_${'$'}]+(:HTTP [1-5][0-9]{2})?），已降级为纯文本规划$""",
    )

    @Test
    fun `hybrid falls back on vision empty plain text markdown and over three actions`() = runBlocking {
        val invalidContents = listOf(
            "",
            "抱歉，我无法识别这张图片",
            "好的，我帮你点：\n```\n«tap@500,600»\n```",
            "«back»\n«back»\n«back»\n«back»\n",
        )
        invalidContents.forEach { content ->
            val visionFake = FakeDeepSeekClient { _, _ -> visionResponse(content) }
            val textFake = FakeRilClient { _, _, _, _ -> Result.success(listOf("«read!\"文本结果\"»\n")) }
            val logs = ArrayList<String>()
            val providerConfig = visionConfig()
            val hybrid = HybridCuaRilClient(
                visionClient = VisionCuaRilClient(visionFake) { providerConfig },
                textClient = textFake,
                visionConfigProvider = { providerConfig },
                onFallback = { logs.add(it) },
            )

            val output = hybrid.generateTurnChunks("点图标", "树", emptyList(), frame()).getOrThrow()

            assertFalse("内容 $content 不应再被误判为视觉成功", output.usedVision)
            assertEquals(listOf("«read!\"文本结果\"»\n"), output.chunks)
            assertEquals(1, visionFake.calls)
            assertEquals(1, textFake.calls)
            assertEquals(1, logs.size)
            assertTrue("降级日志须匹配白名单格式: ${logs.single()}", FALLBACK_LOG_REGEX.matches(logs.single()))
        }

        // 防御性：外部 visionClient 自报 Result.success 但 chunks 为空或非 RIL 时，Hybrid 同样降级文本。
        val fakeSelfReportedVision = object : CuaRilModelClient {
            override suspend fun generateTurnChunks(
                goal: String,
                maskedTreePrompt: String,
                historyTrace: List<String>,
            ): Result<List<String>> = Result.success(emptyList())

            override suspend fun generateTurnChunks(
                goal: String,
                maskedTreePrompt: String,
                historyTrace: List<String>,
                visionFrame: SanitizedVisionFrame?,
            ): Result<CuaRilTurnOutput> =
                Result.success(CuaRilTurnOutput(chunks = listOf("非 RIL 文本"), usedVision = true))
        }
        val textFake = FakeRilClient { _, _, _, _ -> Result.success(listOf("«read!\"文本结果\"»\n")) }
        val logs = ArrayList<String>()
        val providerConfig = visionConfig()
        val hybrid = HybridCuaRilClient(
            visionClient = fakeSelfReportedVision,
            textClient = textFake,
            visionConfigProvider = { providerConfig },
            onFallback = { logs.add(it) },
        )
        val defended = hybrid.generateTurnChunks("点图标", "树", emptyList(), frame()).getOrThrow()
        assertFalse(defended.usedVision)
        assertEquals(listOf("«read!\"文本结果\"»\n"), defended.chunks)
        assertEquals(1, textFake.calls)
        assertEquals(1, logs.size)
        assertTrue(FALLBACK_LOG_REGEX.matches(logs.single()))
    }

    @Test
    fun `vision client rejects invalid ril directly for non hybrid callers`() = runBlocking {
        val fake = FakeDeepSeekClient { _, _ -> visionResponse("请执行：\n```\n«tap@1,2»\n```") }
        val client = VisionCuaRilClient(fake) { visionConfig() }
        val result = client.generateTurnChunks("点图标", "树", emptyList(), frame())
        assertTrue(result.isFailure)
        assertEquals("vision_invalid_or_empty_response", result.exceptionOrNull()?.message)
        assertFalse(result.exceptionOrNull()?.message.orEmpty().contains("点图标"))
    }

    @Test
    fun `sanitizeMessage order and regex protect non sk keys and multiple or param data uris`() = runBlocking {
        val b64A = "QUJDREVGR0hJSktMTU5PQU=="
        val b64B = "QUJDREVGR0hJSktMTU5PUFFS"
        val urlSafeB64 = "Qr-_uvWxyz01-_"
        val cases = listOf(
            Triple(
                "9b7a6c5d-4e3f-4a1b-8c9d-0e1f2a3b4c5d",
                "bad data:image/jpeg;base64,$b64A leaked 9b7a6c5d-4e3f-4a1b-8c9d-0e1f2a3b4c5d",
                listOf(b64A.take(20)),
            ),
            Triple(
                "abc123def456.xyz789uvw",
                "fail abc123def456.xyz789uvw then data:image/png;base64,$b64B and again data:image/jpeg;base64,$b64A tail",
                listOf(b64A.take(20), b64B.take(20)),
            ),
            Triple(
                "my_custom-key_987654321",
                "err data:image/jpeg;base64,$b64A\nmy_custom-key_987654321",
                listOf(b64A.take(20)),
            ),
            Triple(
                "dot.key-2026_xyz789",
                "head DATA:IMAGE/JPEG;CHARSET=UTF-8;BASE64,$urlSafeB64 mid dot.key-2026_xyz789 tail",
                listOf(urlSafeB64, b64A.take(20)),
            ),
        )
        cases.forEach { (key, bodyMessage, payloads) ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(400)
                    .setHeader("Content-Type", "application/json")
                    .setBody(JSONObject().put("error", JSONObject().put("message", bodyMessage)).toString()),
            )
            val config = DeepSeekConfig(
                apiKey = key,
                baseUrl = server.url("/").toString().trimEnd('/'),
                model = "vision-model",
                offlineMode = false,
            )
            var caught: DeepSeekApiException? = null
            try {
                runBlocking {
                    DeepSeekClient(serviceLabel = "视觉模型").chat(
                        config,
                        DeepSeekRequest(model = "vision-model", messages = listOf(DeepSeekMessage("user", "ping")), toolsJson = null),
                    )
                }
            } catch (e: DeepSeekApiException) {
                caught = e
            }
            val msg = requireNotNull(caught) { "case $key expected error" }.userMessage
            assertFalse("异常消息不得回显 base64 参数名: $msg", msg.contains("base64", ignoreCase = true))
            assertFalse("异常消息不得回显 data:image: $msg", msg.contains("data:image", ignoreCase = true))
            payloads.forEach { fragment ->
                assertFalse("残留图像片段 $fragment 于 $msg", msg.contains(fragment))
            }
            assertFalse("完整 Key 不得残留: $msg", msg.contains(key))
            assertFalse("Key 末 12 位片段不得残留: $msg", msg.contains(key.takeLast(12)))
            key.split('-', '_', '.').filter { it.length >= 4 }.forEach { part ->
                assertFalse("Key 分段 $part 不得残留于 $msg", msg.contains(part))
            }
        }

        // 视觉设置页「测试连接」路径同样走 sanitizeMessage，断言 UI 展示文案无 Key 尾段残留。
        val uiKey = "ui-test.key-44556677"
        val uiB64 = "QUJDREVGR0hJSktMTU5PQU=="
        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"error":{"message":"bad data:image/jpeg;base64,$uiB64 with $uiKey"}}""",
                ),
        )
        val uiResult = DeepSeekClient(serviceLabel = "视觉模型").testConnection(
            DeepSeekConfig(
                apiKey = uiKey,
                baseUrl = server.url("/").toString().trimEnd('/'),
                model = "vision-model",
                offlineMode = false,
            ),
        )
        assertFalse(uiResult.success)
        assertFalse(uiResult.message.contains("44556677"))
        assertFalse(uiResult.message.contains(uiB64.take(16)))
        assertFalse(uiResult.message.contains("base64", ignoreCase = true))
    }

    @Test
    fun `v3 sanitizeMessage blocks all 8 adversarial data uri variants across chat and testConnection`() = runBlocking {
        val b64 = "A".repeat(60) + "QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVo".repeat(3) + "wxyz9876" + "B".repeat(60)
        val folded = b64.chunked(64).joinToString("\n")
        val vectors = listOf(
            // ① 双引号 MIME 参数
            Quadruple("k-secret-987654", "bad data:image/png;charset=\"utf-8\";base64,$b64", true, b64),
            // ② 单引号 MIME 参数
            Quadruple("k-secret-987654", "bad data:image/png;charset='utf-8';base64,$b64", true, b64),
            // ③ 参数值含 +
            Quadruple("k-secret-987654", "bad data:image/png;charset=utf+8;base64,$b64", true, b64),
            // ④ 无值参数
            Quadruple("k-secret-987654", "bad data:image/png;foo;base64,$b64", true, b64),
            // ⑤ base64, 后带空格
            Quadruple("k-secret-987654", "bad data:image/jpeg;base64,   $b64", true, b64),
            // ⑥ 64 列 MIME 折行
            Quadruple("k-secret-987654", "bad data:image/png;base64,\n$folded", true, b64),
            // ⑦ 零分隔相邻双 URI（`...==data:image/...` 不得吞掉后图）
            Quadruple("k-secret-987654", "data:image/png;base64,${b64.take(40)}==data:image/png;base64,$b64", true, b64),
            // ⑧a 短纯字母数字 Key 嵌入 base64 中段
            Quadruple("AbC", "data:image/png;base64,${"A".repeat(40)}AbC${"Q".repeat(80)}tail", true, "AbC${"Q".repeat(12)}"),
            // ⑧b 32 位纯 hex Key 嵌入 base64 中段
            Quadruple(
                "0123456789abcdef0123456789abcdef",
                "data:image/png;base64,${"A".repeat(40)}0123456789abcdef0123456789abcdef${"Q".repeat(80)}end",
                true,
                "0123456789ab".takeLast(12) + "0123456789ab",
            ),
            // 补充：含 `.` 非 base64 字符的 Key 嵌在 base64 中段（平行 X 填充串定位完整区间）
            Quadruple("dot.key-2026_xyz789", "data:image/png;base64,${"A".repeat(40)}dot.key-2026_xyz789${"Q".repeat(80)}end", true, "xyz789${"Q".repeat(12)}"),
            // 补充：参数名与等号两侧带空白
            Quadruple("k-secret-987654", "data:image/png; charset = \"utf-8\" ; base64 , $b64", true, b64),
            // 原有 R2 非 sk- Key 紧邻空格 / 换行用例
            Quadruple("SuperSecretToken99", "auth failed for key SuperSecretToken99 rest", false, "SuperSecretToken99"),
            Quadruple("SuperSecretToken99", "echo SuperSecretToken99\nnext line", false, "SuperSecretToken99"),
        )
        val base64RunRegex = Regex("[A-Za-z0-9+/=_-]{20,}")

        vectors.forEachIndexed { index, vector ->
            val key = vector.first
            val bodyMessage = vector.second
            val expectImagePlaceholder = vector.third
            val extraTailMarker = vector.fourth
            val requestBody = JSONObject()
                .put("error", JSONObject().put("message", bodyMessage))
                .toString()

            // 路径 A：chat 抛 DeepSeekApiException.userMessage
            server.enqueue(MockResponse().setResponseCode(400).setHeader("Content-Type", "application/json").setBody(requestBody))
            val config = DeepSeekConfig(
                apiKey = key,
                baseUrl = server.url("/").toString().trimEnd('/'),
                model = "vision-model",
                offlineMode = false,
            )
            val error = try {
                DeepSeekClient(serviceLabel = "视觉模型").chat(
                    config,
                    DeepSeekRequest(model = "vision-model", messages = listOf(DeepSeekMessage("user", "ping")), toolsJson = null),
                )
                fail("vector $index expected DeepSeekApiException")
                error("unreachable")
            } catch (e: DeepSeekApiException) {
                e
            }
            // 路径 B：设置页「测试连接」UI message
            server.enqueue(MockResponse().setResponseCode(400).setHeader("Content-Type", "application/json").setBody(requestBody))
            val uiResult = DeepSeekClient(serviceLabel = "视觉模型").testConnection(config)
            assertFalse("vector $index testConnection 400 不得成功", uiResult.success)

            listOf("chat" to error.userMessage, "ui" to uiResult.message).forEach { (path, msg) ->
                val label = "vector #$index ($path) msg=$msg"
                assertFalse("$label 不得含完整 Key", msg.contains(key))
                assertFalse("$label 不得含 Key 尾 12 位", msg.contains(key.takeLast(12)))
                if (key.length >= 4) {
                    key.windowed(4).distinct().forEach { seg ->
                        assertFalse("$label 不得含 >=4 字 Key 分段 $seg", msg.contains(seg))
                    }
                }
                assertFalse("$label 不得残留 takeLast(12)/尾部标记", msg.contains(extraTailMarker.takeLast(12)))
                assertFalse("$label 不得回显 base64 头", msg.contains("base64", ignoreCase = true))
                assertFalse("$label 不得回显 data:image 头", msg.contains("data:image", ignoreCase = true))
                assertFalse("$label 不得残留 :image/", msg.contains(":image/"))
                if (expectImagePlaceholder) {
                    assertTrue("$label 应包含图像脱敏占位符", msg.contains("[REDACTED_IMAGE_DATA]"))
                    val withoutPlaceholder = msg.replace("[REDACTED_IMAGE_DATA]", "")
                    val longRuns = base64RunRegex.findAll(withoutPlaceholder).map { it.value }.toList()
                    assertTrue("$label 不得残留 >=20 连续 base64 字符段: $longRuns", longRuns.isEmpty())
                }
            }
        }

        // P3-10：HTTP 200 测试连接成功文案同样必须过脱敏（sk- Key 与 data:image 载荷不得直显）。
        val okKey = "sk-oksecret123456789"
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"pong sk-liveABCDEFGH12345678 data:image/png;base64,${"Q".repeat(120)}"},"finish_reason":"stop"}]}"""),
        )
        val okResult = DeepSeekClient(serviceLabel = "视觉模型").testConnection(
            DeepSeekConfig(
                apiKey = okKey,
                baseUrl = server.url("/").toString().trimEnd('/'),
                model = "vision-model",
                offlineMode = false,
            ),
        )
        assertTrue(okResult.success)
        assertFalse(okResult.message.contains("sk-liveABCDEFGH12345678"))
        assertFalse(okResult.message.contains("QQQQQQQQQQQQ"))
        assertFalse(okResult.message.contains("base64", ignoreCase = true))
    }

    @Test
    fun `v4 linear scanner prevents StackOverflowError on 256KB stack for huge params and folded lines`() {
        val b64 = "QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVo0NTY3ODkwMTIzNDU2Nzg5MA=="
        val hugeParams = "bad data:image/png" + ";a=1".repeat(12_000) + ";base64,$b64 tail"
        val hugeFolded = "bad data:image/png;base64,\n" + (1..20_000).joinToString("\n") { "  QUJDREVGR0hJ" } + "\n\ntail"
        val unclosedQuote = "data:image/png;a=\"" + "data:image/png;".repeat(20_000)
        val nestedUnquoted = "data:image/png;a=".repeat(20_000)

        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val worker = Thread(
            null,
            {
                try {
                    val client = DeepSeekClient(serviceLabel = "视觉模型")
                    val r1 = client.sanitizeMessage(hugeParams, "k-secret-987654")
                    assertEquals("bad [REDACTED_IMAGE_DATA] tail", r1)

                    val r2 = client.sanitizeMessage(hugeFolded, "k-secret-987654")
                    assertTrue("折行 2 万行后必须整段脱敏且保留空行后正文: $r2", r2.startsWith("bad [REDACTED_IMAGE_DATA]"))
                    assertTrue("空行后正文应保留: $r2", r2.endsWith("\n\ntail"))
                    assertFalse(r2.contains("QUJDREVGR0hJ"))

                    // 恶意未闭合引号与嵌套未命中头必须在毫秒级 O(n) 结束，不 SOE、不卡死。
                    val t0 = System.nanoTime()
                    assertTrue(DeepSeekClient.findImageDataUriRanges(unclosedQuote).isEmpty())
                    assertTrue(DeepSeekClient.findImageDataUriRanges(nestedUnquoted).isEmpty())
                    val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
                    assertTrue("线性扫描器不应退化为 O(n²)，实际耗时=${elapsedMs}ms", elapsedMs < 3_000L)
                } catch (t: Throwable) {
                    failure.set(t)
                }
            },
            "v4-small-stack-scanner",
            256L * 1024L,
        )
        worker.start()
        worker.join(15_000L)
        assertFalse("小栈测试线程超时未结束", worker.isAlive)
        failure.get()?.let { throw AssertionError("256KB 小栈下扫描器异常: ${it.javaClass.name}: ${it.message}", it) }
    }

    @Test
    fun `v4 linear scanner blocks whitespace before semicolon, mime folding, and embedded sk key without splitting base64`() = runBlocking {
        val b64 = "QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVo".repeat(6) + "9876543210=="
        val foldedIndented = b64.chunked(64).joinToString("\r\n  ")
        val vectors = listOf(
            // ① 分号前空格（旧正则漏洗 200+ 字符 base64）
            Triple("k-secret-987654", "err data:image/png ;charset=utf-8;base64,$b64 end", b64),
            // ② 分号与逗号前 Tab
            Triple("k-secret-987654", "err data:image/svg+xml\t;charset=utf-8\t;\tbase64\t,\t$b64 end", b64),
            // ③ MIME 头部与载荷折行空白（\r\n + 缩进空格）
            Triple("k-secret-987654", "err data:image/jpeg;\r\n charset=\"utf-8\";\r\n base64,\r\n  $foldedIndented\r\n\r\nafter", b64),
            // ④ 参数名恰好为 base64=1 再接 ;base64,
            Triple("k-secret-987654", "err data:image/png;base64=1;base64,$b64 end", b64),
            // ⑤ 引号参数内含转义引号
            Triple("k-secret-987654", "err data:image/png;name=\"a\\\"b\";base64,$b64 end", b64),
            // ⑥ base64 中段含 sk-12345678+QQQQ...（修复 errorMessage 预洗 sk-**** 切碎 base64 导致后段漏洗）
            Triple(
                "sk-12345678",
                "err data:image/png;base64,${"A".repeat(40)}sk-12345678+${"Q".repeat(80)} end",
                "Q".repeat(24),
            ),
            // ⑦ 连续空分号 MIME 参数 `;;base64,` 与 `; ;base64,`（审计 P2 修复）
            Triple("k-secret-987654", "err data:image/jpeg;;base64,$b64 end", b64),
            Triple("k-secret-987654", "err data:image/png; ;base64,$b64 end", b64),
        )
        val base64RunRegex = Regex("[A-Za-z0-9+/=_-]{20,}")

        vectors.forEachIndexed { idx, (key, rawMsg, leakMarker) ->
            val requestBody = JSONObject()
                .put("error", JSONObject().put("message", rawMsg))
                .toString()
            val config = DeepSeekConfig(
                apiKey = key,
                baseUrl = server.url("/").toString().trimEnd('/'),
                model = "vision-model",
                offlineMode = false,
            )
            server.enqueue(MockResponse().setResponseCode(400).setHeader("Content-Type", "application/json").setBody(requestBody))
            val err = try {
                DeepSeekClient(serviceLabel = "视觉模型").chat(
                    config,
                    DeepSeekRequest(model = "vision-model", messages = listOf(DeepSeekMessage("user", "ping")), toolsJson = null),
                )
                fail("v4 vector $idx expected DeepSeekApiException")
                error("unreachable")
            } catch (e: DeepSeekApiException) {
                e
            }
            server.enqueue(MockResponse().setResponseCode(400).setHeader("Content-Type", "application/json").setBody(requestBody))
            val uiRes = DeepSeekClient(serviceLabel = "视觉模型").testConnection(config)
            assertFalse(uiRes.success)

            listOf("chat" to err.userMessage, "ui" to uiRes.message).forEach { (path, msg) ->
                val tag = "v4 #$idx ($path) msg=$msg"
                assertTrue("$tag 应包含 [REDACTED_IMAGE_DATA]", msg.contains("[REDACTED_IMAGE_DATA]"))
                assertFalse("$tag 不得残留 data:image", msg.contains("data:image", ignoreCase = true))
                assertFalse("$tag 不得残留 base64", msg.contains("base64", ignoreCase = true))
                assertFalse("$tag 不得残留尾部标记", msg.contains(leakMarker.takeLast(12)))
                assertFalse("$tag 不得残留 Key", msg.contains(key))
                val withoutPlaceholder = msg.replace("[REDACTED_IMAGE_DATA]", "")
                val runs = base64RunRegex.findAll(withoutPlaceholder).map { it.value }.toList()
                assertTrue("$tag 不得残留 >=20 连续 base64 段: $runs", runs.isEmpty())
            }
        }

        // 端到端 HTTP 400 超长参数 + 折行压测：900KB 响应体内 5000 个参数 + 4000 行折行不得 SOE、不得漏 base64。
        val hugeErrorMsg = "err data:image/png" + ";p=1".repeat(5_000) + ";base64,\n" +
            (1..4_000).joinToString("\n") { "QUJDREVGR0hJ" }
        val hugeJson = JSONObject().put("error", JSONObject().put("message", hugeErrorMsg)).toString()
        val config = DeepSeekConfig(
            apiKey = "k-secret-987654",
            baseUrl = server.url("/").toString().trimEnd('/'),
            model = "vision-model",
            offlineMode = false,
        )
        server.enqueue(MockResponse().setResponseCode(400).setHeader("Content-Type", "application/json").setBody(hugeJson))
        val hugeResult = DeepSeekClient(serviceLabel = "视觉模型").testConnection(config)
        assertFalse(hugeResult.success)
        assertTrue(hugeResult.message.contains("[REDACTED_IMAGE_DATA]"))
        assertFalse(hugeResult.message.contains("QUJDREVGR0hJ"))
    }

    @Test
    fun `v4 testConnection catches unexpected Throwable with fixed message while rethrowing CancellationException`() = runBlocking {
        val throwingClient = object : DeepSeekClient(serviceLabel = "视觉模型") {
            override suspend fun chat(
                config: DeepSeekConfig,
                request: DeepSeekRequest,
                totalTimeoutMs: Long,
            ): DeepSeekResponse {
                throw AssertionError("internal sk-never-leak-1234567890")
            }
        }
        val config = DeepSeekConfig(
            apiKey = "sk-never-leak-1234567890",
            baseUrl = "https://example.com/v1",
            model = "vision-model",
            offlineMode = false,
        )
        val res = throwingClient.testConnection(config)
        assertFalse(res.success)
        assertEquals("测试失败（内部异常）", res.message)
        assertFalse(res.message.contains("sk-never-leak"))

        val cancellingClient = object : DeepSeekClient(serviceLabel = "视觉模型") {
            override suspend fun chat(
                config: DeepSeekConfig,
                request: DeepSeekRequest,
                totalTimeoutMs: Long,
            ): DeepSeekResponse {
                throw CancellationException("user_stop")
            }
        }
        var cancelled = false
        try {
            cancellingClient.testConnection(config)
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue("CancellationException 必须原样透传", cancelled)
    }

    @Test
    fun `v41 sanitizeMessage redacts full dotted or colon sk and Bearer keys without leaking suffix and clears JSONException cause`() = runBlocking {
        val cases = listOf(
            Triple("sk-proj12345678.secretTail9999", "invalid key sk-proj12345678.secretTail9999", listOf("secretTail9999", "proj1234")),
            Triple("id123456.sk-abcdef123456.tailSecret", "bad id123456.sk-abcdef123456.tailSecret here", listOf("id123456", "tailSecret", "abcdef12")),
            Triple("mykey_12345678:secretPart9999", "rejected Bearer mykey_12345678:secretPart9999", listOf("secretPart9999", "mykey_1234")),
        )
        cases.forEachIndexed { idx, (key, rawMsg, forbiddenFragments) ->
            val body = JSONObject().put("error", JSONObject().put("message", rawMsg)).toString()
            val config = DeepSeekConfig(
                apiKey = key,
                baseUrl = server.url("/").toString().trimEnd('/'),
                model = "vision-model",
                offlineMode = false,
            )
            server.enqueue(MockResponse().setResponseCode(400).setHeader("Content-Type", "application/json").setBody(body))
            val err = try {
                DeepSeekClient(serviceLabel = "视觉模型").chat(
                    config,
                    DeepSeekRequest(model = "vision-model", messages = listOf(DeepSeekMessage("user", "ping")), toolsJson = null),
                )
                fail("v41 case $idx expected DeepSeekApiException")
                error("unreachable")
            } catch (e: DeepSeekApiException) {
                e
            }
            server.enqueue(MockResponse().setResponseCode(400).setHeader("Content-Type", "application/json").setBody(body))
            val uiRes = DeepSeekClient(serviceLabel = "视觉模型").testConnection(config)
            assertFalse(uiRes.success)
            listOf("chat" to err.userMessage, "ui" to uiRes.message).forEach { (path, msg) ->
                assertFalse("v41 #$idx ($path) 不得残留完整 Key: $msg", msg.contains(key))
                forbiddenFragments.forEach { frag ->
                    assertFalse("v41 #$idx ($path) 不得残留尾段 $frag: $msg", msg.contains(frag))
                }
                assertTrue("v41 #$idx ($path) 应脱敏为 ****: $msg", msg.contains("****"))
            }
        }

        // JSONException 固定文案兜底不附带原始 cause（避免异常链残留原始 HTML/JSON 片段）。
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/html").setBody("<html>SECRET_RAW_BODY</html>"))
        val jsonErr = try {
            DeepSeekClient(serviceLabel = "视觉模型").chat(
                DeepSeekConfig(
                    apiKey = "k-secret-987654",
                    baseUrl = server.url("/").toString().trimEnd('/'),
                    model = "vision-model",
                    offlineMode = false,
                ),
                DeepSeekRequest(model = "vision-model", messages = listOf(DeepSeekMessage("user", "ping")), toolsJson = null),
            )
            fail("expected DeepSeekNetworkException")
            error("unreachable")
        } catch (e: DeepSeekNetworkException) {
            e
        }
        assertEquals("响应不是合法的 JSON", jsonErr.userMessage)
        assertTrue("JSONException 兜底不得附带原始 cause", jsonErr.cause == null)
    }

    @Test
    fun `v5 redactSecrets prevents ReDoS on 500KB http prefix storm and still strips url credentials`() {
        val storm = "http://".repeat(70_000)
        val t0 = System.nanoTime()
        val out = redactSecrets(storm)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("redactSecrets 必须为线性时间（实际 ${elapsedMs}ms）", elapsedMs < 1_500L)
        assertEquals(storm, out)

        val credUrl = "connect failed https://alice:superSecretPass123@proxy.example.com:8443/v1?api_key=abc12345"
        val redacted = redactSecrets(credUrl)
        assertFalse(redacted.contains("superSecretPass123"))
        assertFalse(redacted.contains("alice"))
        assertFalse(redacted.contains("abc12345"))
        assertTrue("redacted=$redacted", redacted.contains("https://***@proxy.example.com:8443/v1"))
    }

    @Test
    fun `v5 scanner blocks json escaped slash, percent encoded jpeg, rfc2397 empty wildcard subtype, rfc5987, overlapping key, and crlf api key`() = runBlocking {
        val b64 = "9j/4AAQSkZJRgABAQAAAQABAAD".repeat(4) + "=="
        val jsonEscaped = """err data:image\/jpeg;base64,\/9j\/4AAQSkZJRgABAQAAAQABAAD\/2wBDAA== tail"""
        val pctEncoded = "err data%3Aimage%2Fjpeg%3Bbase64%2C%2F9j%2F4AAQSkZJRgABAQAAAQABAAD%2B%2F%3D%3D tail"
        val emptySubtype = "err data:image/;base64,$b64 tail"
        val wildcardSubtype = "err data:image/*;base64,$b64 tail"
        val rfc5987 = "err data:image/png;filename*=utf-8''a.png;base64,$b64 tail"
        val client = DeepSeekClient(serviceLabel = "视觉模型")

        listOf(jsonEscaped, pctEncoded, emptySubtype, wildcardSubtype, rfc5987).forEachIndexed { idx, raw ->
            val sanitized = client.sanitizeMessage(raw, "k-secret-987654")
            assertTrue("v5 #$idx 应脱敏为占位符: $sanitized", sanitized.contains("[REDACTED_IMAGE_DATA]"))
            assertFalse("v5 #$idx 不得残留 JPEG 头片段: $sanitized", sanitized.contains("4AAQSkZJRg"))
            assertFalse("v5 #$idx 不得残留 base64 标记: $sanitized", sanitized.contains("base64", ignoreCase = true))
        }

        // 含与 data:image/ 重叠字样的 API Key 不能截断后续 base64 脱敏区间。
        val overlapRaw = "err data:image/jpeg;base64,$b64 end"
        val overlapSanitized = client.sanitizeMessage(overlapRaw, "data:image/jpeg")
        assertFalse("重叠 Key 不得残留 base64 载荷: $overlapSanitized", overlapSanitized.contains("4AAQSkZJRg"))
        assertFalse("重叠 Key 不得残留原文: $overlapSanitized", overlapSanitized.contains("data:image/jpeg"))

        // DeepSeekResponseParser.errorMessage 独立调用同样脱敏图像载荷。
        val parsedErr = requireNotNull(
            DeepSeekResponseParser.errorMessage(
                JSONObject().put("error", JSONObject().put("message", emptySubtype)).toString(),
            ),
        )
        assertTrue(parsedErr.contains("[REDACTED_IMAGE_DATA]"))
        assertFalse(parsedErr.contains("4AAQSkZJRg"))

        // 含 CR/LF 控制字符的 API Key 必须在发网前被拒绝，且不附带原始 cause。
        val crlfErr = try {
            client.chat(
                DeepSeekConfig(
                    apiKey = "sk-good1234\r\nX-Injected: evil",
                    baseUrl = server.url("/").toString().trimEnd('/'),
                    model = "vision-model",
                    offlineMode = false,
                ),
                DeepSeekRequest(model = "vision-model", messages = listOf(DeepSeekMessage("user", "ping")), toolsJson = null),
            )
            fail("CRLF apiKey must be rejected")
            error("unreachable")
        } catch (e: DeepSeekApiException) {
            e
        }
        assertTrue(crlfErr.cause == null)
        assertEquals(0, server.requestCount)
    }

    private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
}

private fun visionResponse(content: String): DeepSeekResponse = DeepSeekResponse(
    content = content,
    toolCalls = emptyList(),
    usage = DeepSeekUsage(),
    finishReason = "stop",
)
