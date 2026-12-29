package com.xiaod.agent.core.llm

import com.xiaod.agent.core.cua.VisionStreamRuntimeRegistry
import org.json.JSONArray
import org.json.JSONObject

enum class UsageStage {
    SERVER_COLD_START,
    TASK_FIRST_TURN,
    TOOL_LOOP_TURN,
    FOLLOW_UP_TURN,
    COMPACTION_CALL,
    POST_COMPACTION,
    CONNECTIVITY_TEST,
    COLD_START,
    MULTI_TURN,
    ;

    val label: String
        get() = when (this) {
            SERVER_COLD_START -> "服务端真冷启动"
            TASK_FIRST_TURN -> "新任务首轮"
            TOOL_LOOP_TURN -> "模型↔工具回合"
            FOLLOW_UP_TURN -> "同会话追问"
            COMPACTION_CALL -> "压缩摘要调用"
            POST_COMPACTION -> "压缩后首轮"
            CONNECTIVITY_TEST -> "连通性测试"
            COLD_START -> "冷启动（历史基线）"
            MULTI_TURN -> "连续多轮（历史基线）"
        }
}

/** OpenAI 多模态消息内容分片（纯数据，可 JVM 单测）。 */
sealed interface LlmContentPart {
    data class Text(val text: String) : LlmContentPart

    /** `data:image/<mime>;base64,<base64Data>`；`toString` 刻意脱敏，绝不输出图像载荷。 */
    data class ImageDataUrl(
        val mimeType: String,
        val base64Data: String,
        val detail: String = "low",
        /** 本地授权标记，禁止写入 JSON 或诊断文本。 */
        val egressEpoch: Long = VisionStreamRuntimeRegistry.imageEgressEpoch(),
    ) : LlmContentPart {
        override fun toString(): String =
            "ImageDataUrl(mimeType=$mimeType, detail=$detail, base64Data=***)"
    }
}

data class DeepSeekMessage(
    val role: String,
    val content: String? = null,
    val toolCallsJson: String? = null,
    val toolCallId: String? = null,
    val name: String? = null,
    /**
     * 可选多模态内容分片；为 null 时 `toJson()` 与原纯文本实现逐字节完全等价，
     * 绝不影响主对话 DeepSeek 静态前缀与 KV Cache 命中率。
     */
    val contentParts: List<LlmContentPart>? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("role", role)
        if (contentParts != null) {
            put("content", JSONArray().also { array ->
                contentParts.forEach { part ->
                    when (part) {
                        is LlmContentPart.Text -> array.put(
                            JSONObject().apply {
                                put("type", "text")
                                put("text", part.text)
                            },
                        )

                        is LlmContentPart.ImageDataUrl -> array.put(
                            JSONObject().apply {
                                put("type", "image_url")
                                put(
                                    "image_url",
                                    JSONObject().apply {
                                        put("url", "data:${part.mimeType};base64,${part.base64Data}")
                                        put("detail", part.detail)
                                    },
                                )
                            },
                        )
                    }
                }
            })
        } else if (content != null) {
            put("content", content)
        } else if (toolCallsJson != null) {
            // OpenAI / DeepSeek 的 assistant(tool_calls) 示例使用 content:null。
            put("content", JSONObject.NULL)
        }
        toolCallsJson?.let { put("tool_calls", JSONArray(it)) }
        toolCallId?.let { put("tool_call_id", it) }
        name?.let { put("name", it) }
    }
}

data class DeepSeekToolCall(
    val id: String,
    val name: String,
    val argumentsJson: String,
)

data class DeepSeekUsage(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val cacheHitTokens: Int = 0,
    val cacheMissTokens: Int = 0,
) {
    val cacheTotal: Int get() = cacheHitTokens + cacheMissTokens
    val hitRate: Double
        get() = if (cacheTotal <= 0) 0.0 else cacheHitTokens.toDouble() / cacheTotal
}

data class DeepSeekResponse(
    val content: String?,
    val toolCalls: List<DeepSeekToolCall>,
    val usage: DeepSeekUsage,
    val finishReason: String?,
) {
    val hasToolCalls: Boolean get() = toolCalls.isNotEmpty()
}

data class DeepSeekRequest(
    val model: String,
    val messages: List<DeepSeekMessage>,
    val temperature: Double = 0.2,
    val maxTokens: Int = 1_200,
    val toolsJson: String? = DeepSeekPrompt.TOOLS_JSON,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("model", model)
        put("messages", JSONArray().also { array -> messages.forEach { array.put(it.toJson()) } })
        if (!toolsJson.isNullOrBlank()) {
            put("tools", JSONArray(toolsJson))
            put("tool_choice", "auto")
        }
        put("temperature", temperature)
        put("max_tokens", maxTokens)
        put("stream", false)
    }

    fun toJsonString(): String = toJson().toString()
}

class DeepSeekApiException(
    val statusCode: Int,
    val userMessage: String,
    cause: Throwable? = null,
) : Exception(userMessage, cause)

class DeepSeekNetworkException(
    val userMessage: String,
    cause: Throwable? = null,
) : Exception(userMessage, cause)

data class DeepSeekTestResult(
    val success: Boolean,
    val latencyMs: Long,
    val model: String,
    val message: String,
    val usage: DeepSeekUsage? = null,
)
