package com.xiaod.agent.core.cua

import com.xiaod.agent.core.llm.DeepSeekApiException
import com.xiaod.agent.core.llm.DeepSeekClient
import com.xiaod.agent.core.llm.DeepSeekMessage
import com.xiaod.agent.core.llm.DeepSeekRequest
import com.xiaod.agent.core.llm.LlmContentPart
import kotlinx.coroutines.CancellationException
import kotlin.math.roundToInt

/**
 * 视觉坐标映射纯函数：把视觉模型输出的「所附截图窗口区域」0..1000 归一化坐标
 * 映射为全屏 0..1000 归一化坐标。
 *
 * - 全屏窗口（captureBounds 恰为整屏）恒等返回 (x, y)；
 * - 分屏 / 小窗时按 captureBounds 在源屏幕中的位置与尺寸精确换算，避免坐标偏移。
 */
fun mapVisionPointToScreenNormalized(
    x: Int,
    y: Int,
    captureBounds: IntBounds,
    screenWidth: Int,
    screenHeight: Int,
): Pair<Int, Int> {
    val clampedX = x.coerceIn(0, 1000)
    val clampedY = y.coerceIn(0, 1000)
    if (screenWidth <= 0 || screenHeight <= 0 || captureBounds.isEmpty) return clampedX to clampedY
    val isFullScreen = captureBounds.left == 0 &&
        captureBounds.top == 0 &&
        captureBounds.width == screenWidth &&
        captureBounds.height == screenHeight
    if (isFullScreen) return clampedX to clampedY
    val screenX = (
        (captureBounds.left.toDouble() * 1000.0 + clampedX.toDouble() * captureBounds.width.toDouble()) /
            screenWidth.toDouble()
        ).roundToInt().coerceIn(0, 1000)
    val screenY = (
        (captureBounds.top.toDouble() * 1000.0 + clampedY.toDouble() * captureBounds.height.toDouble()) /
            screenHeight.toDouble()
        ).roundToInt().coerceIn(0, 1000)
    return screenX to screenY
}

/**
 * 视觉 RIL 输出有效性判定（纯函数）：
 * 必须非空、整回合零解析错误且动作数在 1..3（与提示词「单回合最多 3 条」一致）；
 * 空 content、纯自然语言说明、Markdown 代码块包裹、畸形/截断指令或超量动作均判为无效，交由 Hybrid 降级文本脑。
 */
fun isValidVisionRilOutput(chunks: List<String>): Boolean {
    if (chunks.isEmpty()) return false
    val text = chunks.joinToString("")
    if (text.isBlank()) return false
    val parsed = RilActionParser.parse(text)
    return parsed.ok && parsed.actions.size in 1..MAX_VISION_ACTIONS_PER_TURN
}

const val MAX_VISION_ACTIONS_PER_TURN = 3

/**
 * 安全剥离视觉 RIL 的 Markdown 外层代码围栏（纯函数，线性扫描，零正则 ReDoS 风险）。
 *
 * 仅当 `raw.trim()` 同时满足以下全部条件时返回剥离后的内部 RIL 文本：
 * 1. 首行恰为 ```` ``` ```` 或 ```` ``` ```` + 纯字母语言标记（如 `text` / `ril` / `plain`），后紧跟换行；
 * 2. 末尾以独立换行 + ```` ``` ```` 收尾，前后无任何自然语言说明或多余文字；
 * 3. 内部不含第二个 ```` ``` ```` 子串（防双围栏嵌套/自言自语拼接），非空白；
 * 4. 内部内容经 [isValidVisionRilOutput] 判定为 100% 合法 RIL 且动作数在 1..3（零自然语言杂音）。
 *
 * 其它任何情况（含未包裹的裸 RIL）一律原样返回 `raw`，绝不通过正则从自然语言中捞取 `«...»`。
 */
fun stripMarkdownCodeFence(raw: String): String {
    val text = raw.trim()
    if (text.length < MIN_FENCED_RIL_CHARS || !text.startsWith("```")) return raw
    val firstLf = text.indexOf('\n')
    if (firstLf <= 0) return raw
    val headerLine = text.substring(0, firstLf).removeSuffix("\r")
    if (headerLine != "```") {
        if (!headerLine.startsWith("```")) return raw
        val langTag = headerLine.substring(3)
        if (langTag.isEmpty() || !langTag.all { it in 'a'..'z' || it in 'A'..'Z' }) return raw
    }
    if (!text.endsWith("\n```")) return raw
    val innerEnd = text.length - 4
    if (innerEnd <= firstLf + 1) return raw
    val inner = text.substring(firstLf + 1, innerEnd).trim()
    if (inner.isEmpty() || inner.contains("```")) return raw
    val innerChunks = inner.lines().map { "$it\n" }
    if (!isValidVisionRilOutput(innerChunks)) return raw
    return inner
}

private const val MIN_FENCED_RIL_CHARS = 8

private fun SanitizedVisionFrame.isAuthorizationCurrent(): Boolean =
    !VisionStreamRuntimeRegistry.isImageEgressBlockedByUser() &&
        egressEpoch == VisionStreamRuntimeRegistry.imageEgressEpoch()

/**
 * 视觉快脑客户端：每次请求读取最新 [CuaVisionConfig]，严格校验 `config.usable`（含 bindingValid 与 urlValid），
 * 使用独立 `DeepSeekClient(serviceLabel = "视觉模型")` 与 `config.toDeepSeekConfig()` 发请求，
 * 绝不混用 DeepSeek 的 Key 或 Base URL。成功结果恒带 `usedVision = true`；空/非 RIL 输出返回 failure。
 */
class VisionCuaRilClient(
    private val client: DeepSeekClient = DeepSeekClient(serviceLabel = SERVICE_LABEL),
    private val visionConfigProvider: () -> CuaVisionConfig,
) : CuaRilModelClient {
    override suspend fun generateTurnChunks(
        goal: String,
        maskedTreePrompt: String,
        historyTrace: List<String>,
    ): Result<List<String>> = Result.failure(IllegalStateException("vision_frame_missing"))

    override suspend fun generateTurnChunks(
        goal: String,
        maskedTreePrompt: String,
        historyTrace: List<String>,
        visionFrame: SanitizedVisionFrame?,
    ): Result<CuaRilTurnOutput> {
        if (visionFrame == null) return Result.failure(IllegalStateException("vision_frame_missing"))
        if (!visionFrame.isAuthorizationCurrent()) {
            return Result.failure(ImageEgressBlockedException())
        }
        val config = runCatching { visionConfigProvider() }.getOrElse {
            return Result.failure(IllegalStateException("vision_config_unavailable"))
        }
        if (!config.usable) return Result.failure(IllegalStateException("vision_unavailable_or_incomplete"))
        return try {
            // buildRequest / toDeepSeekConfig 放入 try 内：任何映射异常都收敛为 Result.failure 供 Hybrid 降级。
            val request = buildRequest(config, maskedTreePrompt, visionFrame)
            // P2-1：HTTP 发出前复核隐私阻断锁与图像授权代次未变（防组请求/写图期间停止共享仍发出带图请求）。
            if (!visionFrame.isAuthorizationCurrent()) {
                return Result.failure(ImageEgressBlockedException())
            }
            val response = client.chat(config.toDeepSeekConfig(), request, totalTimeoutMs = TURN_TIMEOUT_MS)
            // 交付 4：先安全剥离单一纯净围栏，再交严格未改动的 isValidVisionRilOutput 校验；
            // 自然语言混杂、双围栏、空围栏、超 3 条动作一律原样进入校验并被拒收降级文本脑。
            val content = stripMarkdownCodeFence(response.content.orEmpty()).trim()
            if (content.isEmpty()) {
                Result.failure(VisionInvalidOutputException())
            } else {
                val chunks = content.lines().map { "$it\n" }
                // 等待回包或解析期间可能已撤销并重新授权，旧帧的规划不能交给执行器。
                when {
                    !isValidVisionRilOutput(chunks) -> Result.failure(VisionInvalidOutputException())
                    !visionFrame.isAuthorizationCurrent() -> Result.failure(ImageEgressBlockedException())
                    else -> Result.success(CuaRilTurnOutput(chunks = chunks, usedVision = true))
                }
            }
        } catch (ce: CancellationException) {
            // 急停 / 取消必须毫秒级原样透传，绝不吞成失败去降级文本。
            throw ce
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun buildRequest(
        config: CuaVisionConfig,
        maskedTreePrompt: String,
        visionFrame: SanitizedVisionFrame,
    ): DeepSeekRequest = DeepSeekRequest(
        model = config.normalizedModel,
        messages = listOf(
            DeepSeekMessage(role = "system", content = CuaPromptFormatter.VISION_SYSTEM_PROMPT),
            DeepSeekMessage(
                role = "user",
                content = null,
                contentParts = listOf(
                    LlmContentPart.Text(maskedTreePrompt.take(CuaPromptFormatter.MAX_PROMPT_CHARS)),
                    LlmContentPart.ImageDataUrl(
                        mimeType = CuaVisionFrameSanitizer.JPEG_MIME,
                        base64Data = visionFrame.jpegBase64,
                        detail = "low",
                        egressEpoch = visionFrame.egressEpoch,
                    ),
                ),
            ),
        ),
        temperature = 0.0,
        maxTokens = MAX_RESPONSE_TOKENS,
        toolsJson = null,
    )

    companion object {
        const val SERVICE_LABEL = "视觉模型"
        const val TURN_TIMEOUT_MS = 30_000L
        const val MAX_RESPONSE_TOKENS = 768
    }
}

/**
 * 快慢双脑路由器：
 * - `visionFrame != null && visionConfigProvider().usable` 时优先调用视觉快脑，成功且非空 RIL 时返回 `usedVision = true`；
 * - 视觉模型返回非取消失败或空/非 RIL 内容时记录脱敏系统日志并降级纯文本，文本结果恒带 `usedVision = false`；
 * - `CancellationException` 严禁吞掉，必须原样重抛以保证急停/取消毫秒级中断。
 */
class HybridCuaRilClient(
    private val visionClient: CuaRilModelClient,
    private val textClient: CuaRilModelClient,
    private val visionConfigProvider: () -> CuaVisionConfig,
    private val onFallback: (String) -> Unit = {},
) : CuaRilModelClient {
    override suspend fun generateTurnChunks(
        goal: String,
        maskedTreePrompt: String,
        historyTrace: List<String>,
    ): Result<List<String>> = textClient.generateTurnChunks(goal, maskedTreePrompt, historyTrace)

    override suspend fun generateTurnChunks(
        goal: String,
        maskedTreePrompt: String,
        historyTrace: List<String>,
        visionFrame: SanitizedVisionFrame?,
    ): Result<CuaRilTurnOutput> {
        val visionConfig = runCatching { visionConfigProvider() }.getOrDefault(CuaVisionConfig())
        if (visionFrame != null && visionConfig.usable && visionFrame.isAuthorizationCurrent()) {
            val visionResult: Result<CuaRilTurnOutput> = try {
                visionClient.generateTurnChunks(goal, maskedTreePrompt, historyTrace, visionFrame)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Result.failure(e)
            }
            if (visionResult.isSuccess) {
                val output = visionResult.getOrThrow()
                // 即使替换了视觉客户端，也要在采用规划前独立复核来源帧的授权。
                when {
                    !isValidVisionRilOutput(output.chunks) -> onFallback(INVALID_OUTPUT_FALLBACK_LOG)
                    !visionFrame.isAuthorizationCurrent() -> onFallback(describeFallback(ImageEgressBlockedException()))
                    else -> return Result.success(output.copy(usedVision = true))
                }
            } else {
                val error = visionResult.exceptionOrNull()
                if (error is CancellationException) throw error
                onFallback(describeFallback(error))
            }
        }
        return textClient.generateTurnChunks(goal, maskedTreePrompt, historyTrace).map { chunks ->
            CuaRilTurnOutput(chunks = chunks, usedVision = false)
        }
    }

    /** 脱敏日志文案：只保留异常类名与 HTTP 状态码（或固定原因码），绝不含 Key 或图像数据。 */
    private fun describeFallback(error: Throwable?): String {
        val kind = error?.javaClass?.simpleName?.takeIf { it.isNotBlank() } ?: "UnknownError"
        val statusCode = (error as? DeepSeekApiException)?.statusCode
        val statusPart = if (statusCode != null) ":HTTP $statusCode" else ""
        return "视觉模型调用失败（$kind$statusPart），已降级为纯文本规划"
    }

    private companion object {
        const val INVALID_OUTPUT_FALLBACK_LOG = "视觉模型调用失败（VisionInvalidOutput），已降级为纯文本规划"
    }
}

/** 空或非 RIL 的视觉模型响应异常（消息为固定错误码，绝不携带原始模型文本或图像）。 */
private class VisionInvalidOutputException : IllegalStateException("vision_invalid_or_empty_response")

/** 隐私阻断锁生效或图像授权代次变化时拒发视觉请求（消息为固定码，Hybrid 收到后走纯文本脑降级，0 图外发）。 */
private class ImageEgressBlockedException : IllegalStateException("image_egress_blocked_by_user")
