package com.xiaod.agent.core.llm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class DeepSeekClientTest {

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

    @Test
    fun `posts stable prefix to chat completions and parses cache usage`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "choices": [{
                        "message": {"role": "assistant", "content": "pong"},
                        "finish_reason": "stop"
                      }],
                      "usage": {
                        "prompt_tokens": 10,
                        "completion_tokens": 2,
                        "prompt_cache_hit_tokens": 4,
                        "prompt_cache_miss_tokens": 6
                      }
                    }
                    """.trimIndent(),
                ),
        )
        val config = config()
        val request = DeepSeekRequest(
            model = "deepseek-chat",
            messages = DeepSeekPrompt.buildMessages(
                history = listOf(DeepSeekMessage("user", "ping")),
                contextSummary = null,
            ),
        )

        val response = DeepSeekClient().chat(config, request)

        assertEquals("pong", response.content)
        assertEquals(4, response.usage.cacheHitTokens)
        assertEquals(6, response.usage.cacheMissTokens)

        val recorded = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/chat/completions", recorded.path)
        assertEquals("Bearer ${config.apiKey}", recorded.getHeader("Authorization"))
        val body = JSONObject(recorded.body.readUtf8())
        val sentMessages = body.getJSONArray("messages")
        assertEquals(DeepSeekPrompt.SYSTEM_PROMPT, sentMessages.getJSONObject(0).getString("content"))
        assertEquals(2, body.getJSONArray("tools").length())
        assertEquals("auto", body.getString("tool_choice"))
    }

    @Test
    fun `maps 401 to a safe error without echoing the key`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"error":{"message":"invalid key sk-secret1234567890"}}"""),
        )
        val config = config()

        val error = assertThrows(DeepSeekApiException::class.java) {
            runBlocking {
                DeepSeekClient().chat(
                    config,
                    DeepSeekRequest(
                        model = "deepseek-chat",
                        messages = listOf(DeepSeekMessage("user", "ping")),
                    ),
                )
            }
        }

        assertEquals(401, error.statusCode)
        assertFalse(error.userMessage.contains("sk-secret1234567890"))
        assertFalse(error.userMessage.contains(config.apiKey!!))
    }

    @Test
    fun `summarizeCompaction sends no tools and parses token usage`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "choices": [{"message": {"role": "assistant", "content": "[压缩摘要] 已完成动作1"}, "finish_reason": "stop"}],
                      "usage": {"prompt_tokens": 120, "completion_tokens": 25, "prompt_cache_hit_tokens": 0, "prompt_cache_miss_tokens": 120}
                    }
                    """.trimIndent(),
                ),
        )
        val response = DeepSeekClient().summarizeCompaction(
            config(),
            listOf(DeepSeekMessage("user", "请帮忙给妈妈发消息")),
        )

        assertEquals("[压缩摘要] 已完成动作1", response.content)
        val recorded = server.takeRequest(5, TimeUnit.SECONDS)!!
        val body = JSONObject(recorded.body.readUtf8())
        assertFalse(body.has("tools"))
        assertEquals(120, response.usage.promptTokens)
    }

    @Test
    fun `cancelling coroutine aborts delayed chat without completing callback`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBodyDelay(2, TimeUnit.SECONDS)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"late"},"finish_reason":"stop"}],"usage":{}}"""),
        )
        var completedNormally = false
        val job = launch {
            try {
                DeepSeekClient(connectTimeoutMs = 5_000, readTimeoutMs = 5_000).chat(
                    config(),
                    DeepSeekRequest("deepseek-chat", listOf(DeepSeekMessage("user", "hi"))),
                )
                completedNormally = true
            } catch (_: CancellationException) {
                // expected cancellation abort
            }
        }
        delay(120)
        job.cancel()
        job.join()
        assertFalse(completedNormally)
    }

    @Test
    fun `rejects missing api key before hitting network`() {
        val noKeyConfig = DeepSeekConfig(
            apiKey = null,
            baseUrl = server.url("/").toString().trimEnd('/'),
            model = "deepseek-chat",
            offlineMode = false,
        )

        val error = assertThrows(DeepSeekApiException::class.java) {
            runBlocking {
                DeepSeekClient().chat(
                    noKeyConfig,
                    DeepSeekRequest(
                        model = "deepseek-chat",
                        messages = listOf(DeepSeekMessage("user", "ping")),
                    ),
                )
            }
        }

        assertEquals(401, error.statusCode)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `maps 402 quota exhaustion and 429 rate limit cleanly`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(402)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"error":{"message":"Insufficient Balance"}}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(429)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"error":{"message":"Rate limit reached"}}"""),
        )
        val config = config()
        val request = DeepSeekRequest(
            model = "deepseek-chat",
            messages = listOf(DeepSeekMessage("user", "ping")),
        )

        val quotaError = assertThrows(DeepSeekApiException::class.java) {
            runBlocking { DeepSeekClient().chat(config, request) }
        }
        val rateError = assertThrows(DeepSeekApiException::class.java) {
            runBlocking { DeepSeekClient().chat(config, request) }
        }

        assertEquals(402, quotaError.statusCode)
        assertFalse(quotaError.userMessage.contains(config.apiKey!!))
        assertEquals(429, rateError.statusCode)
    }

    @Test
    fun `maps socket timeout to DeepSeekNetworkException`() {
        server.enqueue(
            MockResponse()
                .setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE),
        )
        val config = config()
        val client = DeepSeekClient(connectTimeoutMs = 300, readTimeoutMs = 300)

        val error = assertThrows(DeepSeekNetworkException::class.java) {
            runBlocking {
                client.chat(
                    config,
                    DeepSeekRequest(
                        model = "deepseek-chat",
                        messages = listOf(DeepSeekMessage("user", "ping")),
                    ),
                )
            }
        }

        assertFalse(error.userMessage.contains(config.apiKey!!))
    }

    @Test
    fun `config toString and redactSecrets strip url userinfo, query tokens, and api_key forms`() {
        val dirtyConfig = DeepSeekConfig(
            apiKey = "sk-live-secret-998877",
            baseUrl = "https://alice:topsecret@api.example.com/v1?api_key=abc123",
            model = "deepseek-chat",
        )
        val text = dirtyConfig.toString()
        assertFalse(text.contains("alice"))
        assertFalse(text.contains("topsecret"))
        assertFalse(text.contains("abc123"))
        assertFalse(text.contains("sk-live-secret-998877"))

        val redacted = redactSecrets("token=my_secret_999 api_key=abc https://u:p@host.local Authorization: Bearer xyz")
        assertFalse(redacted.contains("my_secret_999"))
        assertFalse(redacted.contains("abc"))
        assertFalse(redacted.contains("u:p@"))
        assertFalse(redacted.contains("Bearer xyz"))
    }

    @Test
    fun `non sk key spanning 240 boundary is fully redacted before truncation`() {
        val customKey = "customKey_1234567890abcdefghij"
        val prefix = "e" + "a".repeat(228)
        val body = JSONObject()
            .put(
                "error",
                JSONObject().put("message", prefix + customKey + " trailing-secret"),
            )
            .toString()
        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setHeader("Content-Type", "application/json")
                .setBody(body),
        )
        val customConfig = DeepSeekConfig(
            apiKey = customKey,
            baseUrl = server.url("/").toString().trimEnd('/'),
            model = "deepseek-chat",
            offlineMode = false,
        )
        val error = assertThrows(DeepSeekApiException::class.java) {
            runBlocking {
                DeepSeekClient().chat(
                    customConfig,
                    DeepSeekRequest("deepseek-chat", listOf(DeepSeekMessage("user", "ping"))),
                )
            }
        }
        assertFalse(error.userMessage.contains(customKey))
        assertFalse(error.userMessage.contains("customKey_1"))
        assertFalse(error.userMessage.contains("customKey_1234"))
        assertTrue(error.userMessage.contains("****"))
    }

    @Test
    fun `redactSecrets covers standalone bearer, query key and quoted json api key`() {
        val bearer = redactSecrets("failed with Bearer abcdef1234567890.xyz in header")
        assertFalse(bearer.contains("abcdef1234567890"))
        assertTrue(bearer.contains("Bearer ****"))

        val query = redactSecrets("https://api.example.com/v1?key=secret123&token=tok456&x=1")
        assertFalse(query.contains("secret123"))
        assertFalse(query.contains("tok456"))

        val quoted = redactSecrets("""{"api_key": "sk-like-quoted-secret", "token": "plain-token-value"}""")
        assertFalse(quoted.contains("sk-like-quoted-secret"))
        assertFalse(quoted.contains("plain-token-value"))
    }

    @Test
    fun `errorMessage keeps long redacted text for caller side truncation`() {
        val long = "x".repeat(400) + " sk-abcdef1234567890"
        val message = DeepSeekResponseParser.errorMessage("""{"error":{"message":"$long"}}""")
        assertTrue(message!!.length > 240)
        assertFalse(message.contains("abcdef1234567890"))
    }

    @Test
    fun `non json 200 body does not echo body into error message`() {
        val marker = "UNIQUE_HTML_MARKER_9F3A"
        val html = "<html><body>" + marker + " " + "z".repeat(50_000) + "</body></html>"
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/html")
                .setBody(html),
        )
        val error = assertThrows(DeepSeekNetworkException::class.java) {
            runBlocking {
                DeepSeekClient().chat(
                    config(),
                    DeepSeekRequest("deepseek-chat", listOf(DeepSeekMessage("user", "ping"))),
                )
            }
        }
        assertFalse(error.userMessage.contains(marker))
        assertTrue(error.userMessage.length < 300)
        assertEquals("响应不是合法的 JSON", error.userMessage)
    }

    @Test
    fun `response over 1mb throws network exception without parsing truncated json`() {
        val huge = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"" +
            "q".repeat(1_100_000) + "\"},\"finish_reason\":\"stop\"}],\"usage\":{}}"
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(huge),
        )
        val error = assertThrows(DeepSeekNetworkException::class.java) {
            runBlocking {
                DeepSeekClient().chat(
                    config(),
                    DeepSeekRequest("deepseek-chat", listOf(DeepSeekMessage("user", "ping"))),
                )
            }
        }
        assertTrue(error.userMessage.contains("响应过大"))
    }

    @Test
    fun `http slow trickle exceeding total timeout throws without hanging`() {
        val body = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"" +
            "w".repeat(4096) + "\"},\"finish_reason\":\"stop\"}],\"usage\":{}}"
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(body)
                .throttleBody(64, 100, TimeUnit.MILLISECONDS),
        )
        val started = System.currentTimeMillis()
        val error = assertThrows(DeepSeekNetworkException::class.java) {
            runBlocking {
                DeepSeekClient(connectTimeoutMs = 5_000, readTimeoutMs = 10_000).chat(
                    config(),
                    DeepSeekRequest("deepseek-chat", listOf(DeepSeekMessage("user", "ping"))),
                    totalTimeoutMs = 500L,
                )
            }
        }
        val elapsed = System.currentTimeMillis() - started
        assertTrue("elapsed=$elapsed", elapsed < 3_000)
        assertTrue(error.userMessage.contains("总时长上限") || error.userMessage.contains("超时"))
    }

    @Test
    fun `inner total timeout converts to DeepSeekNetworkException`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"late"},"finish_reason":"stop"}]}""")
                .setBodyDelay(2, TimeUnit.SECONDS),
        )
        val request = DeepSeekRequest(
            model = "deepseek-chat",
            messages = listOf(DeepSeekMessage("user", "ping")),
        )
        try {
            DeepSeekClient().chat(config(), request, totalTimeoutMs = 200L)
            fail("expected DeepSeekNetworkException on inner timeout")
        } catch (e: DeepSeekNetworkException) {
            assertTrue(e.message.orEmpty().contains("超时"))
        }
    }

    @Test
    fun `outer timeout cancellation is not converted to DeepSeekNetworkException`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"late"},"finish_reason":"stop"}]}""")
                .setBodyDelay(2, TimeUnit.SECONDS),
        )
        val request = DeepSeekRequest(
            model = "deepseek-chat",
            messages = listOf(DeepSeekMessage("user", "ping")),
        )
        try {
            withTimeout(200L) {
                DeepSeekClient().chat(config(), request, totalTimeoutMs = 10_000L)
            }
            fail("expected outer CancellationException")
        } catch (ce: CancellationException) {
            assertFalse(DeepSeekNetworkException::class.java.isInstance(ce))
        }
    }

    private fun config(): DeepSeekConfig = DeepSeekConfig(
        apiKey = "sk-test-12345678",
        baseUrl = server.url("/").toString().trimEnd('/'),
        model = "deepseek-chat",
        offlineMode = false,
    )
}
