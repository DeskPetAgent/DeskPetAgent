package com.xiaod.agent.core.llm

import org.json.JSONObject

/**
 * 显式区分 JSON null 与缺键：AOSP 的 `optString(key)` 对 JSONObject.NULL 返回字面 "null"，
 * 而 Maven org.json 返回 ""；统一用 isNull 判定避免两端行为分叉。
 */
internal fun JSONObject.optNonNullString(key: String, fallback: String = ""): String =
    if (isNull(key)) fallback else optString(key, fallback)

/** OpenAI 兼容响应解析；纯函数，便于单测覆盖 usage 与 tool_calls。 */
object DeepSeekResponseParser {

    fun parse(body: String): DeepSeekResponse {
        val root = JSONObject(body)
        val choices = root.optJSONArray("choices")
            ?: throw IllegalArgumentException("响应缺少 choices")
        if (choices.length() == 0) throw IllegalArgumentException("响应 choices 为空")
        val choice = choices.getJSONObject(0)
        val message = choice.optJSONObject("message") ?: JSONObject()

        val content = if (message.has("content") && !message.isNull("content")) {
            message.optString("content")
        } else {
            null
        }

        val toolCalls = ArrayList<DeepSeekToolCall>()
        val calls = message.optJSONArray("tool_calls")
        if (calls != null) {
            for (index in 0 until calls.length()) {
                val call = calls.optJSONObject(index) ?: continue
                val function = call.optJSONObject("function") ?: continue
                val id = call.optNonNullString("id")
                val name = function.optNonNullString("name")
                if (id.isBlank() || name.isBlank()) continue
                toolCalls += DeepSeekToolCall(
                    id = id,
                    name = name,
                    argumentsJson = function.optNonNullString("arguments", "{}"),
                )
            }
        }

        return DeepSeekResponse(
            content = content,
            toolCalls = toolCalls,
            usage = parseUsage(root.optJSONObject("usage")),
            finishReason = choice.optNonNullString("finish_reason").takeIf { it.isNotBlank() },
        )
    }

    fun parseUsage(usage: JSONObject?): DeepSeekUsage {
        if (usage == null) return DeepSeekUsage()
        val prompt = usage.optInt("prompt_tokens", 0)
        val completion = usage.optInt("completion_tokens", 0)
        val hit = usage.optInt(
            "prompt_cache_hit_tokens",
            usage.optJSONObject("prompt_tokens_details")?.optInt("cached_tokens", 0) ?: 0,
        )
        val miss = if (usage.has("prompt_cache_miss_tokens") && !usage.isNull("prompt_cache_miss_tokens")) {
            usage.optInt("prompt_cache_miss_tokens", 0)
        } else {
            (prompt - hit).coerceAtLeast(0)
        }
        return DeepSeekUsage(
            promptTokens = prompt,
            completionTokens = completion,
            cacheHitTokens = hit,
            cacheMissTokens = miss,
        )
    }

    /**
     * 只提取错误描述；默认先做一次通用脱敏，供独立调用方使用。
     * `DeepSeekClient.httpError` 可传 `redact = false` 交由 `sanitizeMessage` 按
     * 「图像 data URI 整体抹除 → 凭据与通用秘密脱敏」的正确顺序一次性清洗，避免 `sk-****` 切碎内嵌 base64。
     */
    fun errorMessage(body: String?, redact: Boolean = true): String? {
        if (body.isNullOrBlank()) return null
        return runCatching {
            val error = JSONObject(body).optJSONObject("error")
            val message = error?.optNonNullString("message").orEmpty()
            if (message.isBlank()) return@runCatching null
            if (redact) {
                redactSecrets(DeepSeekClient.redactImageDataUris(message)).takeIf { it.isNotBlank() }
            } else {
                message
            }
        }.getOrNull()
    }
}
