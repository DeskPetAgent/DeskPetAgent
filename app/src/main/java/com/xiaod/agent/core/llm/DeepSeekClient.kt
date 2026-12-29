package com.xiaod.agent.core.llm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import org.json.JSONException
import java.io.IOException
import com.xiaod.agent.core.cua.VisionStreamRuntimeRegistry
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 精简的 OpenAI 兼容客户端：HttpURLConnection + org.json，不引入额外网络库。
 * 明文 Key 仅存在于 Authorization 请求头；阻塞 IO 运行于独立守护线程池，协程取消或超时时
 * 立即脱出挂起并异步在 IO 线程断开底层连接（永不在主线程调用 disconnect），杜绝假死或迟到回调污染。
 */
open class DeepSeekClient(
    private val connectTimeoutMs: Int = 20_000,
    private val readTimeoutMs: Int = 60_000,
    private val serviceLabel: String = "DeepSeek",
) {
    open suspend fun chat(
        config: DeepSeekConfig,
        request: DeepSeekRequest,
        totalTimeoutMs: Long = DEFAULT_CHAT_TOTAL_TIMEOUT_MS,
    ): DeepSeekResponse = coroutineScope {
        val apiKey = config.apiKey?.trim().orEmpty()
        if (apiKey.isBlank()) {
            throw DeepSeekApiException(401, "尚未配置 ${serviceLabel} API Key")
        }
        if (apiKey.any { it.code < 0x20 || it.code == 0x7F }) {
            throw DeepSeekApiException(401, "${serviceLabel} API Key 格式无效，请重新填写")
        }
        val body = request.toJsonString().toByteArray(Charsets.UTF_8)
        val activeConn = AtomicReference<HttpURLConnection?>(null)
        val futureRef = AtomicReference<Future<*>?>(null)
        try {
            withTimeout(totalTimeoutMs) {
                suspendCancellableCoroutine { cont ->
                    cont.invokeOnCancellation {
                        futureRef.getAndSet(null)?.cancel(true)
                        val conn = activeConn.getAndSet(null)
                        if (conn != null) {
                            // 绝不在主线程或取消发起线程同步调用 disconnect()（防 NetworkOnMainThreadException / TLS 锁阻塞）。
                            runCatching { IO_EXECUTOR.execute { runCatching { conn.disconnect() } } }
                        }
                    }
                    val submitted = try {
                        IO_EXECUTOR.submit {
                            if (!cont.isActive) return@submit
                            val connection = try {
                                openConnection(
                                    baseUrl = config.normalizedBaseUrl,
                                    apiKey = apiKey,
                                ).apply {
                                    doOutput = true
                                    setFixedLengthStreamingMode(body.size)
                                }.also { conn ->
                                    activeConn.set(conn)
                                    // 建连与 set 之间若协程已取消，立即断开并终止，避免继续写入/读取。
                                    if (!cont.isActive) {
                                        activeConn.compareAndSet(conn, null)
                                        runCatching { conn.disconnect() }
                                        return@submit
                                    }
                                }
                            } catch (e: CancellationException) {
                                return@submit
                            } catch (e: Exception) {
                                if (cont.isActive) {
                                    cont.resumeWithException(
                                        DeepSeekNetworkException(
                                            "Base URL 无效或无法建立连接：${sanitizeMessage(e.message.orEmpty(), apiKey)}",
                                            cause = null,
                                        ),
                                    )
                                }
                                return@submit
                            } catch (t: Throwable) {
                                if (cont.isActive) {
                                    cont.resumeWithException(
                                        DeepSeekNetworkException("请求 ${serviceLabel} 失败（内部异常）", cause = null),
                                    )
                                }
                                return@submit
                            }
                            try {
                                connection.outputStream.use { output ->
                                    if (!cont.isActive) return@submit
                                    request.writeAuthorizedBody(output, body)
                                }
                                val code = connection.responseCode
                                val responseBody = readBody(
                                    if (code in 200..299) connection.inputStream else connection.errorStream,
                                )
                                if (!cont.isActive) return@submit
                                if (code !in 200..299) {
                                    cont.resumeWithException(httpError(code, responseBody, apiKey))
                                } else {
                                    cont.resume(DeepSeekResponseParser.parse(responseBody))
                                }
                            } catch (e: CancellationException) {
                                return@submit
                            } catch (e: DeepSeekApiException) {
                                if (cont.isActive) cont.resumeWithException(e)
                            } catch (e: DeepSeekNetworkException) {
                                if (cont.isActive) cont.resumeWithException(e)
                            } catch (e: SocketTimeoutException) {
                                if (cont.isActive) {
                                    cont.resumeWithException(
                                        DeepSeekNetworkException("请求 ${serviceLabel} 超时，请检查网络或 Base URL", cause = null),
                                    )
                                }
                            } catch (e: IOException) {
                                if (cont.isActive) {
                                    val message = if (e.message == RESPONSE_TOO_LARGE) {
                                        "响应过大（超过大小上限）"
                                    } else {
                                        "网络连接失败：${sanitizeMessage(e.message.orEmpty(), apiKey)}"
                                    }
                                    cont.resumeWithException(DeepSeekNetworkException(message, cause = null))
                                }
                            } catch (e: JSONException) {
                                if (cont.isActive) {
                                    // 固定文案且不附带原始 cause：绝不复述 e.message（可能带原始 HTML/JSON 片段或敏感数据）。
                                    cont.resumeWithException(DeepSeekNetworkException("响应不是合法的 JSON", cause = null))
                                }
                            } catch (e: Exception) {
                                if (cont.isActive) {
                                    cont.resumeWithException(
                                        DeepSeekNetworkException(
                                            "请求异常：${sanitizeMessage(e.message.orEmpty(), apiKey).take(200)}",
                                            cause = null,
                                        ),
                                    )
                                }
                            } catch (t: Throwable) {
                                // 固定文案兜底且不附带原始 cause：绝不二次调用 sanitizeMessage 或回显异常体，且保证协程恢复不假死。
                                if (cont.isActive) {
                                    cont.resumeWithException(
                                        DeepSeekNetworkException("请求 ${serviceLabel} 失败（内部异常）", cause = null),
                                    )
                                }
                            } finally {
                                activeConn.set(null)
                                runCatching { connection.disconnect() }
                            }
                        }
                    } catch (t: Throwable) {
                        if (cont.isActive) {
                            cont.resumeWithException(
                                DeepSeekNetworkException("请求 ${serviceLabel} 失败（内部异常）", cause = null),
                            )
                        }
                        return@suspendCancellableCoroutine
                    }
                    futureRef.set(submitted)
                    if (!cont.isActive) {
                        futureRef.getAndSet(null)?.cancel(true)
                    }
                }
            }
        } catch (te: TimeoutCancellationException) {
            // 只有外层协程仍处于活跃状态时，才是本层 withTimeout 触发的超时；外层取消原样透传。
            if (!currentCoroutineContext().isActive) throw te
            throw DeepSeekNetworkException("请求 ${serviceLabel} 超时（超过单轮总时长上限）", cause = null)
        }
    }

    /** DSH 式上下文压缩请求（独立计入 COMPACTION_CALL 阶段）；失败时调用方安全回退本地摘要。 */
    suspend fun summarizeCompaction(
        config: DeepSeekConfig,
        messagesToCompact: List<DeepSeekMessage>,
    ): DeepSeekResponse {
        val compactPrompt = buildString {
            appendLine("请把以下历史对话和工具结果压缩为简洁的结构化中文摘要（保留用户目标、已执行的动作结果、待办约束和关键实体）：")
            messagesToCompact.forEach { m ->
                appendLine("- [${m.role}${m.name?.let { ":$it" }.orEmpty()}] ${m.content ?: m.toolCallsJson.orEmpty().take(240)}")
            }
        }
        val request = DeepSeekRequest(
            model = config.normalizedModel,
            messages = listOf(
                DeepSeekMessage(
                    role = "system",
                    content = "你是对话上下文压缩器。只输出结构化客观摘要，不编造动作，不执行工具，不输出任何密钥。",
                ),
                DeepSeekMessage(role = "user", content = compactPrompt.take(8_000)),
            ),
            temperature = 0.1,
            maxTokens = 450,
            toolsJson = null,
        )
        return chat(config, request, totalTimeoutMs = COMPACTION_TOTAL_TIMEOUT_MS)
    }

    suspend fun testConnection(config: DeepSeekConfig): DeepSeekTestResult {
        val started = System.currentTimeMillis()
        val model = config.normalizedModel
        return try {
            val request = DeepSeekRequest(
                model = model,
                messages = listOf(
                    DeepSeekMessage("system", "你是连通性测试助手，只回复 pong。"),
                    DeepSeekMessage("user", "ping"),
                ),
                temperature = 0.0,
                maxTokens = 8,
                toolsJson = null,
            )
            val response = chat(config, request)
            val latency = System.currentTimeMillis() - started
            DeepSeekTestResult(
                success = true,
                latencyMs = latency,
                model = model,
                message = response.content?.let { sanitizeMessage(it, config.apiKey.orEmpty()) }?.take(80)?.ifBlank { "连接成功" } ?: "连接成功",
                usage = response.usage,
            )
        } catch (e: DeepSeekApiException) {
            DeepSeekTestResult(
                success = false,
                latencyMs = System.currentTimeMillis() - started,
                model = model,
                message = e.userMessage,
            )
        } catch (e: DeepSeekNetworkException) {
            DeepSeekTestResult(
                success = false,
                latencyMs = System.currentTimeMillis() - started,
                model = model,
                message = e.userMessage,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            DeepSeekTestResult(
                success = false,
                latencyMs = System.currentTimeMillis() - started,
                model = model,
                message = "测试失败：${sanitizeMessage(e.message.orEmpty(), config.apiKey.orEmpty().trim()).take(200)}",
            )
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            DeepSeekTestResult(
                success = false,
                latencyMs = System.currentTimeMillis() - started,
                model = model,
                message = "测试失败（内部异常）",
            )
        }
    }

    private fun openConnection(baseUrl: String, apiKey: String): HttpURLConnection {
        val endpoint = URL("$baseUrl/chat/completions")
        return (endpoint.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            doInput = true
            useCaches = false
            instanceFollowRedirects = false
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("User-Agent", "XiaoD-Android/0.3")
        }
    }

    private fun readBody(stream: java.io.InputStream?): String {
        if (stream == null) return ""
        return stream.use { input ->
            val buffer = ByteArray(8_192)
            val output = java.io.ByteArrayOutputStream()
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_BODY_BYTES) throw IOException(RESPONSE_TOO_LARGE)
                output.write(buffer, 0, read)
            }
            output.toString(Charsets.UTF_8.name())
        }
    }

    private fun httpError(code: Int, body: String, apiKey: String): DeepSeekApiException {
        // 关键顺序：取未预洗原文先整体抹除图像 data URI（防 `sk-****` 切碎内嵌 base64），再按完整 Key 与线性字段扫描脱敏；
        // R3-FINAL-P2-03：若敏感字段引号/结构边界无法确认（例如被截断或畸形嵌套引号），直接省略上游诊断正文，只保留固定状态文案。
        val apiMessage = DeepSeekResponseParser.errorMessage(body, redact = false)
            ?.let { raw ->
                val report = sanitizeMessageWithReport(raw, apiKey)
                if (report.hadAmbiguousBoundary) null else report.text.take(240)
            }
        val userMessage = when (code) {
            400 -> "请求参数错误${apiMessage?.let { "：$it" } ?: ""}"
            401 -> "${serviceLabel} API Key 无效或已过期，请在设置中更新"
            402 -> "${serviceLabel} 余额不足或账户受限${apiMessage?.let { "：$it" } ?: ""}"
            403 -> "当前 API Key 无权访问该模型"
            404 -> "Base URL、接口路径或模型名称不正确"
            429 -> "请求过于频繁，请稍后再试"
            in 300..399 -> "${serviceLabel} Base URL 返回重定向（HTTP $code），已按安全策略拒绝跟随，请核对服务地址路径"
            in 500..599 -> "${serviceLabel} 服务暂时不可用（HTTP $code）"
            else -> "${serviceLabel} 请求失败（HTTP $code）${apiMessage?.let { "：$it" } ?: ""}"
        }
        return DeepSeekApiException(code, sanitizeMessage(userMessage, apiKey))
    }

    /**
     * 响应体可能回显任意格式 Key（非 sk- 前缀 / URL 编码 / 跨越 data:image 边界）或图像 data URI。
     *
     * 图像与 Key 清洗互不割裂，且全程采用纯线性游标扫描（O(n) 时间、O(1) 栈深度，零正则递归，杜绝 StackOverflowError）：
     * 1. 在原串上扫描所有图像 data URI 区间（含 `data:image/`、JSON 转义 `data:image\/`、百分号编码 `data%3Aimage%2F`、
     *    无 subtype/通配 subtype、分号前与 MIME 折行空白、连续空分号、折行/`\/`/`%xx` base64、零分隔相邻双 URI）；
     *    若 Key（或其 URL 编码形式）含非 base64 字符嵌在 base64 中段，再在「等长 X 填充替换 Key」的平行串上跑同一扫描器；
     *    同时吸收与任意图像区间重叠的 Key 出现跨度（防尾字母 `d`/`data` 重叠切碎 Key 前缀），取并集一次性抹除；
     * 2. 先按完整 Key（及其 URL 编码形式）字面替换为 `****`，再跑通用 O(n) `redactSecretsWithReport` 完整替换敏感字段并兜底。
     */
    internal fun sanitizeMessage(raw: String, apiKey: String): String =
        sanitizeMessageWithReport(raw, apiKey).text

    private fun sanitizeMessageWithReport(raw: String, apiKey: String): RedactionReport {
        val k = apiKey.trim()
        val encodedKey = if (k.length >= 3) {
            runCatching { URLEncoder.encode(k, Charsets.UTF_8.name()) }.getOrNull()?.takeIf { it != k }
        } else {
            null
        }
        val keyVariants = buildList {
            if (k.length >= 3) add(k)
            if (encodedKey != null && encodedKey.length >= 3) add(encodedKey)
        }
        val ranges = ArrayList<IntRange>()
        ranges.addAll(findImageDataUriRanges(raw))
        keyVariants.forEach { variant ->
            if (raw.contains(variant)) {
                val parallel = raw.replace(variant, "X".repeat(variant.length))
                // 等长替换保证平行串与原串索引一一对应。
                ranges.addAll(findImageDataUriRanges(parallel))
            }
        }
        // 若某个 Key 与已命中的图像区间边界重叠（例如 Key 以 `d`/`data` 结尾紧贴 `data:image/`），扩展区间吸收整个 Key，绝不切半漏前缀。
        val expandedRanges = if (ranges.isNotEmpty() && keyVariants.isNotEmpty()) {
            expandRangesForOverlappingKeys(raw, ranges, keyVariants)
        } else {
            ranges
        }
        val imageRedacted = replaceRanges(raw, expandedRanges, REDACTED_IMAGE_DATA)
        // 必须先按完整 Key 字面替换为 `****`，再跑通用 redactSecrets：
        // 否则带 `.`/`:` 的 `sk-` Key 或 `Bearer <key>` 会被正则先截断前缀，导致后续 `.replace(k, "****")` 失效并漏出尾段。
        var keyRedacted = imageRedacted
        keyVariants.forEach { variant ->
            keyRedacted = keyRedacted.replace(variant, "****")
        }
        return redactSecretsWithReport(keyRedacted)
    }

    private fun expandRangesForOverlappingKeys(
        raw: String,
        ranges: List<IntRange>,
        keys: List<String>,
    ): List<IntRange> {
        val merged = mergeRanges(ranges)
        val out = ArrayList<IntRange>(merged.size + 4)
        out.addAll(merged)
        keys.forEach { key ->
            var idx = raw.indexOf(key, 0)
            while (idx >= 0) {
                val keyEnd = idx + key.length
                val overlaps = merged.any { r -> idx < r.last && keyEnd > r.first }
                if (overlaps) out.add(idx..keyEnd)
                idx = raw.indexOf(key, idx + 1)
            }
        }
        return out
    }

    internal companion object {
        const val MAX_BODY_BYTES = 1_000_000
        const val RESPONSE_TOO_LARGE = "response_too_large"
        const val DEFAULT_CHAT_TOTAL_TIMEOUT_MS = 90_000L
        const val COMPACTION_TOTAL_TIMEOUT_MS = 45_000L
        const val REDACTED_IMAGE_DATA = "[REDACTED_IMAGE_DATA]"
        private val DATA_IMAGE_PREFIX_CHARS = charArrayOf('d', 'a', 't', 'a', ':', 'i', 'm', 'a', 'g', 'e', '/')
        private const val MIN_PREFIX_LEN = 11
        private const val CROSS_SPACE_MIN_TOKENS = 24
        private val IO_THREAD_SEQ = AtomicInteger(0)
        private val IO_EXECUTOR = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "XiaoD-HttpIO-${IO_THREAD_SEQ.incrementAndGet()}").apply { isDaemon = true }
        }

        internal fun redactImageDataUris(source: String): String {
            val ranges = findImageDataUriRanges(source)
            return replaceRanges(source, ranges, REDACTED_IMAGE_DATA)
        }

        /**
         * 注意：本扫描器所有 `IntRange` 均作**半开区间容器 `[first, last)`** 使用（`last` 是排他的 endExclusive，不是闭区间末字符下标！）。
         * 切勿对 `.last` 做 `.last + 1` 或按闭区间语义改写。
         */
        private fun mergeRanges(ranges: List<IntRange>): List<IntRange> {
            if (ranges.isEmpty()) return emptyList()
            val sorted = ranges.sortedBy { it.first }
            val merged = ArrayList<IntRange>(sorted.size)
            for (r in sorted) {
                val last = merged.lastOrNull()
                if (last != null && r.first <= last.last) {
                    merged[merged.lastIndex] = last.first..maxOf(last.last, r.last)
                } else {
                    merged.add(r)
                }
            }
            return merged
        }

        /**
         * 半开区间 `[start, end)` 合并重叠/相邻区间后统一替换，保持原文其余部分逐字不变。
         * 入参 `IntRange` 编码约定为 `startInclusive..endExclusive`（`.last` 即排他结束位置，非闭区间包含位）。
         */
        internal fun replaceRanges(source: String, ranges: List<IntRange>, replacement: String): String {
            if (ranges.isEmpty()) return source
            val merged = mergeRanges(ranges)
            val sb = StringBuilder(source.length)
            var cursor = 0
            for (r in merged) {
                val start = r.first.coerceIn(0, source.length)
                val end = r.last.coerceIn(start, source.length)
                if (start > cursor) sb.append(source, cursor, start)
                sb.append(replacement)
                cursor = end
            }
            if (cursor < source.length) sb.append(source, cursor, source.length)
            return sb.toString()
        }

        // 纯 Kotlin 线性游标扫描器（O(n) 时间、O(1) 栈深度、零正则递归）：
        // 支持标准 `data:image/`、JSON 转义 `data:image\/`、百分号编码 `data%3Aimage%2F` 及逐字符 `%XX` 混合编码（如 `data:image%2F`、`%64ata:`）；
        // 覆盖无 subtype/通配 subtype、MIME 折行与空格、`image/` 后空白、连续空分号、以及 `\/`/`\n`/`%2F`/`%2B`/`%3D` 与水平空白/NUL 分隔 base64 载荷。
        // 返回的 `IntRange` 统一采用 `first = startInclusive, last = endExclusive` 半开区间编码（勿按闭区间 `.last` 理解）。
        internal fun findImageDataUriRanges(source: String): List<IntRange> {
            val n = source.length
            if (n < MIN_PREFIX_LEN) return emptyList()
            val ranges = ArrayList<IntRange>()
            var searchFrom = 0
            // 记忆已确认无闭合引号的边界，防止恶意未闭合引号导致外层退化为 O(n²)。
            var noDoubleQuoteUntil = -1
            var noSingleQuoteUntil = -1
            // R3 P3-08：记忆已确认「从此分号位置出发解析不到 ;base64,」的失败位置，保证跳过畸形参数时仍严格 O(n)。
            val deadHeaderSemi = BooleanArray(n)

            while (searchFrom < n) {
                val match = findNextDataImagePrefix(source, searchFrom) ?: break
                val start = match.first
                val prefixLen = match.second
                var pos = start + prefixLen
                // M41：容忍 `data:image/` 与 subtype 之间的空白（最终仍须命中 `;base64,` 才成段，普通说明文本不会误判）。
                pos = skipHeaderWs(source, pos)

                // RFC 2397 允许空 subtype（`data:image/;base64,`）与通配符（`data:image/*;base64,`）。
                while (pos < n && isSubtypeChar(source[pos])) {
                    pos += 1
                }

                // 线性扫描 MIME 参数列表与 `; base64 ,`（容忍 `;`/`%3B`、`=`/`%3D`、`,`/`%2C` 与任意空白/折行）。
                // R3 P3-08：无引号参数值允许含逗号（`;foo=bar,baz;base64,`）；畸形参数（`;=bar`/`;@`/`;foo:bar`/值后接空白再续普通参数）
                // 跳过到下一个 `;` 继续解析，绝不 break 放弃整个参数头导致后续 `;base64,` 与整段载荷漏洗；
                // 失败路径用 deadHeaderSemi 记忆，避免重复解析造成 O(n²)。
                var payloadStart = -1
                val visitedSemis = ArrayList<Int>()
                while (pos < n) {
                    val semi = skipHeaderWs(source, pos)
                    if (semi < n && deadHeaderSemi[semi]) break
                    val afterSemi = matchHeaderDelim(source, semi, ';', "%3b")
                    if (afterSemi < 0) break
                    visitedSemis.add(semi)
                    var p = skipHeaderWs(source, afterSemi)

                    if (p + 6 <= n && source.regionMatches(p, "base64", 0, 6, ignoreCase = true)) {
                        val commaPos = skipHeaderWs(source, p + 6)
                        val afterComma = matchHeaderDelim(source, commaPos, ',', "%2c")
                        if (afterComma >= 0) {
                            payloadStart = afterComma
                            break
                        }
                    }

                    // 跳过连续空 MIME 分号参数（如 `;;base64,` 或 `; ;base64,`），保证严格 O(n) 前进。
                    if (matchHeaderDelim(source, p, ';', "%3b") >= 0) {
                        pos = p
                        continue
                    }

                    val nameStart = p
                    while (p < n && isParamNameChar(source[p])) {
                        p += 1
                    }
                    if (p == nameStart) {
                        // 畸形参数名（如 `;=bar` / `;@`）：跳到下一个 `;` 继续解析参数头。
                        val nextSemi = findNextHeaderSemicolon(source, p)
                        if (nextSemi < 0) break
                        pos = nextSemi
                        continue
                    }

                    val eqPos = skipHeaderWs(source, p)
                    val afterEq = matchHeaderDelim(source, eqPos, '=', "%3d")
                    if (afterEq >= 0) {
                        var v = skipHeaderWs(source, afterEq)
                        if (v < n && (source[v] == '"' || source[v] == '\'')) {
                            val quote = source[v]
                            val blockedUntil = if (quote == '"') noDoubleQuoteUntil else noSingleQuoteUntil
                            if (v < blockedUntil) break
                            v += 1
                            var closed = false
                            while (v < n) {
                                val ch = source[v]
                                if (ch == quote) {
                                    v += 1
                                    closed = true
                                    break
                                }
                                if (ch == '\\' && v + 1 < n) {
                                    v += 2
                                    continue
                                }
                                v += 1
                            }
                            if (!closed) {
                                if (quote == '"') {
                                    if (v > noDoubleQuoteUntil) noDoubleQuoteUntil = v
                                } else {
                                    if (v > noSingleQuoteUntil) noSingleQuoteUntil = v
                                }
                                break
                            }
                            pos = v
                        } else {
                            // 无引号参数值：逗号/`%2C` 视为值的一部分，仅以空白、`;`/`%3B` 或下一个 `data:image/` 为界。
                            while (v < n &&
                                !source[v].isWhitespace() &&
                                matchHeaderDelim(source, v, ';', "%3b") < 0 &&
                                !startsWithDataImage(source, v)
                            ) {
                                v += 1
                            }
                            pos = v
                            // 值以空白结束后若后续不是分号（如 `;foo=bar baz;base64,`），跳到下一个 `;` 继续解析。
                            val afterValue = skipHeaderWs(source, v)
                            if (afterValue < n &&
                                matchHeaderDelim(source, afterValue, ';', "%3b") < 0 &&
                                !startsWithDataImage(source, afterValue)
                            ) {
                                val nextSemi = findNextHeaderSemicolon(source, afterValue)
                                if (nextSemi < 0) break
                                pos = nextSemi
                            }
                        }
                    } else {
                        // 缺 `=` 的参数（如 `;foo:bar`）：跳到下一个 `;` 继续解析参数头。
                        val nextSemi = findNextHeaderSemicolon(source, p)
                        if (nextSemi < 0) break
                        pos = nextSemi
                    }
                }

                if (payloadStart < 0) {
                    for (dead in visitedSemis) deadHeaderSemi[dead] = true
                    searchFrom = start + prefixLen
                    continue
                }

                // 线性扫描 base64 载荷：支持逗号后空白/多换行/转义换行、`\/`、百分号编码 `%2F`/`%2B`/`%3D`、
                // 64/76 列多行折行（`\r\n`/`\n`/`\r` + 缩进空白），并在零分隔相邻双 URI 边界精准截断。
                var end = skipHorizWs(source, payloadStart)
                // 逗号后允许一至多段换行/空白再开始 base64 载荷
                var probe = end
                while (probe < n) {
                    val afterBreak = skipAnyLineBreakAndHorizWs(source, probe)
                    if (afterBreak > probe) {
                        probe = afterBreak
                    } else {
                        break
                    }
                }
                if (probe > end && probe < n && isPayloadTokenStart(source, probe) && !startsWithDataImage(source, probe)) {
                    end = probe
                }

                while (end < n) {
                    while (end < n && !startsWithDataImage(source, end)) {
                        val nextEnd = advancePayloadToken(source, end)
                        if (nextEnd > end) {
                            end = nextEnd
                        } else {
                            break
                        }
                    }
                    // 仅当下一行首为合法载荷 token 且非新 `data:image/` 头时才续接折行，避免误吞空行后的正常段落。
                    val lineTail = skipHorizWs(source, end)
                    val nextLine = skipAnyLineBreakAndHorizWs(source, lineTail)
                    if (nextLine > lineTail &&
                        nextLine < n &&
                        isPayloadTokenStart(source, nextLine) &&
                        !startsWithDataImage(source, nextLine)
                    ) {
                        end = nextLine
                        continue
                    }
                    // P3-20 + R2 P3-06：水平空白 / C0 控制符（含空格、Tab、NUL）以及空行（\n\n）分隔的 base64 残段，
                    // 仅当分隔符之后紧跟 ≥ CROSS_SPACE_MIN_TOKENS 个连续逻辑 base64 token 且非新 URI 头时才跨分隔续接；
                    // 普通英文短词（如空行后的 `tail`，<24 token）不跨空行吞入，阶段 B `\n\ntail` 原文完整保留。
                    if (end < n && isPayloadSeparatorAnyWs(source[end])) {
                        var sepEnd = end
                        while (sepEnd < n &&
                            isPayloadSeparatorAnyWs(source[sepEnd]) &&
                            !startsWithDataImage(source, sepEnd)
                        ) {
                            sepEnd += 1
                        }
                        if (sepEnd > end &&
                            sepEnd < n &&
                            !startsWithDataImage(source, sepEnd) &&
                            hasMinPayloadTokenRun(source, sepEnd, CROSS_SPACE_MIN_TOKENS)
                        ) {
                            end = sepEnd
                            continue
                        }
                    }
                    break
                }

                ranges.add(start..end)
                searchFrom = end
            }
            return ranges
        }

        private fun findNextDataImagePrefix(source: String, fromIndex: Int): Pair<Int, Int>? {
            val n = source.length
            var idx = fromIndex.coerceAtLeast(0)
            while (idx < n) {
                val c = source[idx]
                // `data` 首字母 `d` 可能是字面 d/D，也可能是百分号编码 %64。
                if (c == 'd' || c == 'D' || c == '%') {
                    val len = dataImagePrefixLengthAt(source, idx)
                    if (len > 0) return idx to len
                }
                idx += 1
            }
            return null
        }

        /**
         * 逐字符比对 `"data:image/"` 的 11 个字符：每个字符允许字面（忽略大小写）或 `%XX` 百分号编码，
         * `'/'` 另允许 JSON 转义 `\/`。固定 11 步 O(1) 无回溯，覆盖 `data:image%2F`、`data%3Aimage/png`、`%64ata:` 等混合变体。
         * 返回实际消费的字符数（前缀区间长度），不匹配返回 0。
         */
        private fun dataImagePrefixLengthAt(source: String, index: Int): Int {
            if (index < 0 || index >= source.length) return 0
            var pos = index
            for (ch in DATA_IMAGE_PREFIX_CHARS) {
                val next = matchPrefixChar(source, pos, ch)
                if (next < 0) return 0
                pos = next
            }
            return pos - index
        }

        private fun matchPrefixChar(source: String, pos: Int, expected: Char): Int {
            val n = source.length
            if (pos < 0 || pos >= n) return -1
            val c = source[pos]
            if (c.equals(expected, ignoreCase = true)) return pos + 1
            if (expected == '/' && c == '\\' && pos + 1 < n && source[pos + 1] == '/') return pos + 2
            if (c == '%' && pos + 2 < n) {
                val hi = hexDigitValue(source[pos + 1])
                val lo = hexDigitValue(source[pos + 2])
                if (hi >= 0 && lo >= 0 && ((hi shl 4) or lo) == expected.code) return pos + 3
            }
            return -1
        }

        private fun hexDigitValue(c: Char): Int = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> -1
        }

        /** 载荷段间空白分隔符：水平空白（空格/Tab/NBSP/\u3000/\f）或 C0 控制符（含 NUL、`\r`、`\n`）。 */
        private fun isPayloadSeparatorAnyWs(c: Char): Boolean = isHorizWs(c) || c.code < 0x20

        /** 固定上界计数器：从 [index] 起统计连续逻辑载荷 token 数，数到 [minTokens] 立即短路返回 true，严格 O(1)。 */
        private fun hasMinPayloadTokenRun(source: String, index: Int, minTokens: Int): Boolean {
            val n = source.length
            var p = index
            var count = 0
            while (p < n && count < minTokens) {
                if (startsWithDataImage(source, p)) return false
                val next = advancePayloadToken(source, p)
                if (next <= p) return false
                p = next
                count += 1
            }
            return count >= minTokens
        }

        private fun startsWithDataImage(source: String, index: Int): Boolean =
            dataImagePrefixLengthAt(source, index) > 0

        private fun matchHeaderDelim(source: String, index: Int, literal: Char, pctEncoded: String): Int {
            if (index >= source.length) return -1
            if (source[index] == literal) return index + 1
            if (index + pctEncoded.length <= source.length &&
                source.regionMatches(index, pctEncoded, 0, pctEncoded.length, ignoreCase = true)
            ) {
                return index + pctEncoded.length
            }
            return -1
        }

        /** R3 P3-08：从 [fromIndex] 起向后找下一个 `;` / `%3B` 的起始下标；找不到返回 -1。 */
        private fun findNextHeaderSemicolon(source: String, fromIndex: Int): Int {
            val n = source.length
            var i = fromIndex
            while (i < n) {
                val c = source[i]
                if (c == ';' || c == '%') {
                    if (matchHeaderDelim(source, i, ';', "%3b") >= 0) return i
                }
                i += 1
            }
            return -1
        }

        private fun isSubtypeChar(c: Char): Boolean =
            c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '.' || c == '+' || c == '-' || c == '*'

        private fun isParamNameChar(c: Char): Boolean =
            c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' ||
                c == '!' || c == '#' || c == '$' || c == '&' || c == '\'' ||
                c == '*' || c == '+' || c == '-' || c == '.' || c == '^' ||
                c == '_' || c == '`' || c == '|' || c == '~'

        private fun isBase64PayloadChar(c: Char): Boolean =
            c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' ||
                c == '+' || c == '/' || c == '=' || c == '_' || c == '-'

        private fun isHexDigit(c: Char): Boolean =
            c in '0'..'9' || c in 'A'..'F' || c in 'a'..'f'

        private fun advancePayloadToken(source: String, index: Int): Int {
            val n = source.length
            if (index >= n) return index
            val c = source[index]
            if (isBase64PayloadChar(c)) return index + 1
            // JSON 字符串转义 `\/` / `\r` / `\n`（JPEG base64 以 `/9j/4AAQ` 开头，常被转义为 `\/9j\/4AAQ`）。
            if (c == '\\' && index + 1 < n) {
                val next = source[index + 1]
                if (next == '/' || next == 'r' || next == 'n') return index + 2
            }
            // URL 百分号编码（如 `%2F` `/`、`%2B` `+`、`%3D` `=`、`%0A` 换行）。
            if (c == '%' && index + 2 < n && isHexDigit(source[index + 1]) && isHexDigit(source[index + 2])) {
                return index + 3
            }
            return index
        }

        private fun isPayloadTokenStart(source: String, index: Int): Boolean =
            advancePayloadToken(source, index) > index

        private fun isHorizWs(c: Char): Boolean =
            c == ' ' || c == '\t' || c == '\u00A0' || c == '\u3000' || c == '\u000C'

        private fun skipHorizWs(source: String, start: Int): Int {
            var i = start
            val n = source.length
            while (i < n && isHorizWs(source[i])) {
                i += 1
            }
            return i
        }

        /** 单次换行（`\r\n` / `\n` / 裸 `\r`）+ 可选水平空白；不匹配时原样返回 `start`。 */
        private fun skipAnyLineBreakAndHorizWs(source: String, start: Int): Int {
            val n = source.length
            if (start >= n) return start
            var i = start
            when (source[i]) {
                '\r' -> {
                    i += 1
                    if (i < n && source[i] == '\n') i += 1
                }
                '\n' -> i += 1
                else -> return start
            }
            return skipHorizWs(source, i)
        }

        /** Header 区空白跳过：所有 Unicode 空白与换行折行（最终仍须命中 `;base64,` 才会成段）。 */
        private fun skipHeaderWs(source: String, start: Int): Int {
            var i = start
            val n = source.length
            while (i < n && (source[i].isWhitespace() || isHorizWs(source[i]))) {
                i += 1
            }
            return i
        }
    }
}

/** 获取连接输出流可能经历排队和 TLS 握手。写第一个字节前重新检查原始帧的授权。 */
internal fun DeepSeekRequest.writeAuthorizedBody(output: java.io.OutputStream, body: ByteArray) {
    messages.forEach { message ->
        message.contentParts?.forEach { part ->
            if (part is LlmContentPart.ImageDataUrl &&
                (VisionStreamRuntimeRegistry.isImageEgressBlockedByUser() ||
                    part.egressEpoch != VisionStreamRuntimeRegistry.imageEgressEpoch())
            ) {
                throw DeepSeekNetworkException("image_egress_blocked_by_user")
            }
        }
    }
    output.write(body)
}
