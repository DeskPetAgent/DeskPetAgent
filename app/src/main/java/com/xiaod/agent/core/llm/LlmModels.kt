package com.xiaod.agent.core.llm

import com.xiaod.agent.core.model.ActionIdentity
import com.xiaod.agent.core.model.ConfirmationActionType
import org.json.JSONObject

enum class LlmMode {
    SIMULATED,
    DEEPSEEK,
}

data class LlmSession(
    val taskId: String,
    val mode: LlmMode,
    val model: String,
    val baseUrl: String,
    val credentialFingerprint: String = "",
    val roundIndex: Int,
    val pendingToolCallsJson: String?,
    val pendingToolIndex: Int,
    val pendingConfirmationId: String?,
    val contextSummary: String?,
    val lastCompactedAt: Long?,
    val postCompactionPending: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
) {
    val hasPendingToolCalls: Boolean get() = !pendingToolCallsJson.isNullOrBlank()
}

data class LlmMessage(
    val id: Long,
    val taskId: String,
    val seq: Int,
    val role: String,
    val content: String?,
    val toolCallsJson: String?,
    val toolCallId: String?,
    val name: String?,
    val compacted: Boolean,
    val createdAt: Long,
) {
    fun toDeepSeekMessage(): DeepSeekMessage = DeepSeekMessage(
        role = role,
        content = content,
        toolCallsJson = toolCallsJson,
        toolCallId = toolCallId,
        name = name,
    )
}

/**
 * 统计「当前这次用户提问之后」已发生的工具提议轮数（assistant 且带 tool_calls）。
 * 用于 MAX_ROUNDS 单回合上限：多轮追问累计的 session.roundIndex 不再误杀新回合。
 */
fun countToolRoundsSinceLastUser(messages: List<LlmMessage>): Int {
    val lastUserIndex = messages.indexOfLast { it.role == "user" }
    val start = if (lastUserIndex >= 0) lastUserIndex + 1 else 0
    return messages.drop(start).count { it.role == "assistant" && !it.toolCallsJson.isNullOrBlank() }
}

data class LlmUsageRecord(
    val id: Long,
    val taskId: String?,
    val createdAt: Long,
    val model: String,
    val roundIndex: Int,
    val stageTag: String,
    val promptTokens: Int,
    val completionTokens: Int,
    val cacheHitTokens: Int,
    val cacheMissTokens: Int,
    val latencyMs: Long,
    val compacted: Boolean,
    val finishReason: String?,
    val note: String?,
) {
    val cacheTotal: Int get() = cacheHitTokens + cacheMissTokens
    val hitRate: Double
        get() = if (cacheTotal <= 0) 0.0 else cacheHitTokens.toDouble() / cacheTotal
    val stage: UsageStage
        get() = runCatching { UsageStage.valueOf(stageTag) }.getOrDefault(UsageStage.MULTI_TURN)
}

/** 主对话 `operate_phone` 确认后的派发请求（纯数据模型，不含任何敏感凭据）。 */
data class PhoneControlToolRequest(
    val taskId: String,
    val toolCallId: String,
    val goal: String,
    val appQuery: String? = null,
)

/** 主对话移交真实手机操控流水线的结果：区分「已真实派发托管」与「未派发拒绝」，绝不混用模拟成功。 */
sealed interface PhoneControlDispatchResult {
    data class Dispatched(val summary: String) : PhoneControlDispatchResult
    data class Rejected(val code: String, val userMessage: String) : PhoneControlDispatchResult
}

object DeepSeekToolPolicy {
    const val INSPECT_CONTEXT = "inspect_workspace_context"
    const val EXTERNAL_ACTION = "execute_external_action"
    const val LIST_INSTALLED_APPS = "list_installed_apps"
    const val OPERATE_PHONE = "operate_phone"

    fun isInternal(name: String): Boolean =
        name == INSPECT_CONTEXT || name == LIST_INSTALLED_APPS

    fun isExternal(name: String): Boolean =
        name == EXTERNAL_ACTION || name == OPERATE_PHONE

    fun isPhoneControl(name: String): Boolean = name == OPERATE_PHONE

    /**
     * P2-8：精确白名单映射动作风险类型（消除 `reopen_ticket` 含 `open` 误判 `OPEN_APP`、`send_report` 误判 `SEND_MESSAGE` 的子串歧义）。
     * 非白名单动作一律归为 `EXTERNAL_ACTION`（保守默认外部动作确认类）。
     */
    fun actionType(args: JSONObject): ConfirmationActionType {
        val action = args.optNonNullString("action").trim().lowercase()
        return when (action) {
            "open_app", "launch_app" -> ConfirmationActionType.OPEN_APP
            "send_message", "reply_message" -> ConfirmationActionType.SEND_MESSAGE
            else -> ConfirmationActionType.EXTERNAL_ACTION
        }
    }

    fun targetOf(args: JSONObject): String =
        args.optNonNullString("target").trim()
            .ifBlank { args.optNonNullString("app").trim() }
            .ifBlank {
                if (args.optNonNullString("goal").isNotBlank()) {
                    "当前手机界面（手机操控流水线）"
                } else {
                    "未指定"
                }
            }

    fun contentOf(args: JSONObject): String =
        args.optNonNullString("content").trim()
            .ifBlank { args.optNonNullString("goal").trim() }

    fun confirmationSummary(args: JSONObject): String {
        val fallbackAction = if (args.optNonNullString("goal").isNotBlank()) OPERATE_PHONE else "external_action"
        val action = args.optNonNullString("action").ifBlank { fallbackAction }
        val target = targetOf(args).take(40)
        val content = contentOf(args).take(120)
        return if (content.isBlank()) {
            "外部动作：$action · $target"
        } else {
            "外部动作：$action · 向「$target」执行「$content」"
        }
    }

    fun confirmationDetail(args: JSONObject): String = buildString {
        append("模型提议：")
        val fallbackAction = if (args.optNonNullString("goal").isNotBlank()) OPERATE_PHONE else "external_action"
        append(args.optNonNullString("action").ifBlank { fallbackAction }.take(60))
        append("\n目标：")
        val targetFull = targetOf(args)
        append(targetFull.take(120))
        if (targetFull.length > 120) append("…（完整见上方详情）")
        val contentFull = contentOf(args)
        val content = contentFull.take(600)
        if (content.isNotBlank()) {
            append("\n正文：")
            append(content)
            if (contentFull.length > 600) append("…（完整见上方详情）")
        }
        val reason = args.optNonNullString("reason").take(300)
        if (reason.isNotBlank()) {
            append("\n原因：")
            append(reason)
        }
        append("\n确认后只会执行一次；拒绝、取消或中断后不会自动重放。")
    }

    /**
     * `list_installed_apps` 只读结果 JSON 序列化（纯函数，结果整项受 [maxItems] 上限约束，不半项截断）。
     * 仅出现在消息尾部的 tool 结果里，绝不拼入 System Prompt 或静态 Tool Schema。
     */
    fun listInstalledAppsResultJson(
        apps: List<com.xiaod.agent.core.cua.AppTarget>,
        query: String = "",
        maxItems: Int = 120,
    ): String {
        val cleanQuery = query.trim()
        val all = apps
            .filter { it.packageName.isNotBlank() && it.displayName.isNotBlank() }
            .distinctBy { it.packageName }
            .sortedWith(compareBy({ it.displayName.lowercase() }, { it.packageName }))
        val filtered = if (cleanQuery.isEmpty()) {
            all
        } else {
            all.filter { app ->
                app.displayName.contains(cleanQuery, ignoreCase = true) ||
                    app.packageName.contains(cleanQuery, ignoreCase = true) ||
                    app.aliases.any { it.contains(cleanQuery, ignoreCase = true) }
            }
        }
        val limit = maxItems.coerceAtLeast(0)
        val returned = filtered.take(limit)
        val appsJson = org.json.JSONArray()
        returned.forEach { app ->
            val aliasArray = org.json.JSONArray()
            app.aliases.take(4).forEach { aliasArray.put(it) }
            appsJson.put(
                JSONObject()
                    .put("name", app.displayName)
                    .put("packageName", app.packageName)
                    .put("aliases", aliasArray),
            )
        }
        return JSONObject()
            .put("status", "ok")
            .put("readOnly", true)
            .put("totalIndexed", all.size)
            .put("totalMatched", filtered.size)
            .put("returned", returned.size)
            .put("truncated", filtered.size > returned.size)
            .put("apps", appsJson)
            .put(
                "note",
                if (all.isEmpty()) {
                    "本机动态应用索引为空，可能是国产 ROM 未授予「获取应用列表」权限；可建议用户在「空间与工具 → 手机操控」刷新索引或前往「应用信息 → 权限管理 → 获取应用列表」开启。"
                } else {
                    "以上为本机真实已索引可启动应用目录（只读查询，未执行任何手机操作）。需要真实操控界面时请调用 operate_phone。"
                },
            )
            .toString()
    }

    // —— P0-1 工具参数严格解码：唯一解码对象同时生卡、算指纹、落台账、派发 ——

    const val MAX_PHONE_GOAL_CHARS = 2_000
    const val MAX_EXTERNAL_ACTION_CHARS = 64
    const val MAX_EXTERNAL_TARGET_CHARS = 200
    const val MAX_EXTERNAL_CONTENT_CHARS = 2_000
    const val MAX_EXTERNAL_REASON_CHARS = 500

    /** `operate_phone` 唯一合法参数对象（仅允许 `goal` 与 `app` 两个键，拒绝 `target`/`content` 等混用或未知键）。 */
    data class OperatePhoneArgs(
        val goal: String,
        val appQuery: String?,
    ) {
        val target: String get() = appQuery?.takeIf { it.isNotBlank() } ?: "当前手机界面（手机操控流水线）"
        val content: String get() = goal

        fun canonicalJson(): JSONObject = JSONObject()
            .put("goal", goal)
            .put("app", appQuery.orEmpty())
    }

    /** `execute_external_action` 唯一合法参数对象（仅允许 `action`/`target`/`content`/`reason` 四个键）。 */
    data class ExternalActionArgs(
        val action: String,
        val target: String,
        val content: String,
        val reason: String,
    ) {
        fun canonicalJson(): JSONObject = JSONObject()
            .put("action", action)
            .put("target", target)
            .put("content", content)
            .put("reason", reason)
    }

    private val OPERATE_PHONE_ALLOWED_KEYS = setOf("goal", "app")
    private val EXTERNAL_ACTION_ALLOWED_KEYS = setOf("action", "target", "content", "reason")

    private fun hasStrictAllowedKeysAndStringTypes(args: JSONObject, allowed: Set<String>): Boolean {
        if (args.has("_parse_error")) return false
        val keys = args.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key !in allowed) return false
            val value = args.opt(key)
            if (value != null && value != JSONObject.NULL && value !is String) return false
        }
        return true
    }

    /** 严格解码 `operate_phone`：任何未知键、`target`/`content` 混入、非字符串值、空 goal 或超长 goal 一律返回 null。 */
    fun decodeOperatePhoneArgs(args: JSONObject?): OperatePhoneArgs? {
        if (args == null || !hasStrictAllowedKeysAndStringTypes(args, OPERATE_PHONE_ALLOWED_KEYS)) return null
        val goal = args.optNonNullString("goal").trim()
        if (goal.isBlank() || goal.length > MAX_PHONE_GOAL_CHARS) return null
        val app = args.optNonNullString("app").trim().ifBlank { null }
        return OperatePhoneArgs(goal = goal, appQuery = app)
    }

    /**
     * 严格解码 `execute_external_action`（P2-8 收紧）：
     * - 拒绝未知键与 `goal`/`app` 混入、`_parse_error`、非字符串值；
     * - 拒绝任何显式 `null`（`JSONObject.NULL`）值键（`action`/`target` 必须非空白）；
     * - 强制长度上限：`action ≤ 64`、`target ≤ 200`、`content ≤ 2000`、`reason ≤ 500`（按原始字符串长度计，防空白填充绕过）；
     * - 唯一解码对象生成规范 JSON，卡面、指纹、台账与派发全部同源消费。
     */
    fun decodeExternalActionArgs(args: JSONObject?): ExternalActionArgs? {
        if (args == null || args.has("_parse_error")) return null
        val keys = args.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key !in EXTERNAL_ACTION_ALLOWED_KEYS) return null
            // P2-8：所有出现的键值都必须是非 null 的 String（显式 JSON null 一律拒收）。
            if (args.opt(key) !is String) return null
        }
        val rawAction = args.optNonNullString("action")
        val rawTarget = args.optNonNullString("target")
        val rawContent = args.optNonNullString("content")
        val rawReason = args.optNonNullString("reason")
        if (rawAction.isBlank() || rawTarget.isBlank()) return null
        if (rawAction.length > MAX_EXTERNAL_ACTION_CHARS ||
            rawTarget.length > MAX_EXTERNAL_TARGET_CHARS ||
            rawContent.length > MAX_EXTERNAL_CONTENT_CHARS ||
            rawReason.length > MAX_EXTERNAL_REASON_CHARS
        ) {
            return null
        }
        return ExternalActionArgs(
            action = rawAction.trim(),
            target = rawTarget.trim(),
            content = rawContent.trim(),
            reason = rawReason.trim(),
        )
    }

    fun fingerprintForOperatePhone(
        taskId: String,
        toolCallId: String,
        decoded: OperatePhoneArgs,
    ): String = ActionIdentity.fingerprint(
        taskId = taskId,
        actionId = toolCallId,
        actionType = ConfirmationActionType.EXTERNAL_ACTION.name,
        target = decoded.target,
        content = decoded.content,
    )

    fun fingerprintForExternalAction(
        taskId: String,
        toolCallId: String,
        decoded: ExternalActionArgs,
    ): String = fingerprintForToolCall(taskId, toolCallId, decoded.canonicalJson())

    fun invalidExternalArgumentsToolJson(): String =
        """{"status":"invalid_arguments","simulated":false,"message":"execute_external_action 仅接受字符串键 action（非空≤64字）、target（非空≤200字）、content（≤2000字）、reason（≤500字），拒绝未知键、null 值或混入 goal/app 的参数。"}"""

    fun fingerprintForToolCall(
        taskId: String,
        toolCallId: String,
        args: JSONObject,
    ): String = ActionIdentity.fingerprint(
        taskId = taskId,
        actionId = toolCallId,
        actionType = actionType(args).name,
        target = targetOf(args),
        content = contentOf(args),
    )

    /** 台账按任务 + 动作身份 + 参数指纹唯一锁定，不随重新发卡或重复确认变化。 */
    fun ledgerKey(
        taskId: String,
        actionId: String,
        actionFingerprint: String,
    ): String = "deepseek:$taskId:$actionId:$actionFingerprint"
}

/**
 * P1-2 任务级单调工具轮数预算计数器（纯 Kotlin，线程安全）：
 * - 按 `(taskId, 本轮锚点用户消息 seq)` 记录本轮已执行工具轮数；
 * - 上下文压缩折叠旧消息后，即使 `activeMessages` 窗口内工具消息减少甚至锚点 user 消息被折叠（窗口最新 user seq 变小或消失），
 *   计数也**只增不减（`maxOf`）**，绝不会从 7 倒退回 3 导致无限续跑；
 * - 仅当出现严格更新（更大 seq）的用户消息（用户真实发起新一轮追问）时才开启新锚点并重置本轮预算；
 * - 容量上限 LRU 淘汰最旧任务条目，防内存泄漏。
 */
class ToolRoundBudgetTracker(private val maxTrackedTasks: Int = 64) {
    private val lock = Any()
    // P3-01：accessOrder=true 真 LRU（读取也刷新位置），且淘汰时永不移除当前正在推进的 taskId。
    private val entries = LinkedHashMap<String, Pair<Long, Int>>(64, 0.75f, true)

    fun countForTaskTurn(taskId: String, newestUserSeqInWindow: Long, activeWindowCount: Int): Int =
        synchronized(lock) {
            val safeWindowCount = activeWindowCount.coerceAtLeast(0)
            val existing = entries[taskId]
            val next: Pair<Long, Int> = when {
                existing == null -> newestUserSeqInWindow to safeWindowCount
                newestUserSeqInWindow > existing.first -> newestUserSeqInWindow to safeWindowCount
                else -> existing.first to maxOf(existing.second, safeWindowCount)
            }
            entries[taskId] = next
            val cap = maxTrackedTasks.coerceAtLeast(1)
            while (entries.size > cap) {
                val eldest = entries.keys.firstOrNull { it != taskId } ?: break
                entries.remove(eldest)
            }
            next.second
        }

    fun clearTask(taskId: String) = synchronized(lock) {
        entries.remove(taskId)
    }
}

/** 压缩旧轮次，保留近期消息；摘要只进 session，不改静态 System/Tools 前缀。 */
object ContextCompactor {
    const val MAX_ACTIVE_MESSAGES = 14
    const val MAX_ACTIVE_CHARS = 12_000
    const val KEEP_RECENT_MESSAGES = 6

    data class Plan(
        val summary: String,
        val cutoffSeq: Int,
        val compactedCount: Int,
        val retainedCount: Int,
    )

    fun shouldCompact(messages: List<LlmMessage>): Boolean {
        if (messages.size <= KEEP_RECENT_MESSAGES + 2) return false
        val chars = messages.sumOf { (it.content?.length ?: 0) + (it.toolCallsJson?.length ?: 0) }
        return messages.size > MAX_ACTIVE_MESSAGES || chars > MAX_ACTIVE_CHARS
    }

    fun plan(messages: List<LlmMessage>): Plan? {
        if (!shouldCompact(messages)) return null
        var compactCount = safeCompactCount(messages, messages.size - KEEP_RECENT_MESSAGES)
        if (compactCount <= 0) return null
        val old = messages.take(compactCount)
        val retained = messages.drop(compactCount)
        if (old.isEmpty() || retained.isEmpty()) return null
        return Plan(
            summary = summarize(old),
            cutoffSeq = old.last().seq,
            compactedCount = old.size,
            retainedCount = retained.size,
        )
    }

    /** 保证保留窗口起点不会把 role="tool" 与其前置 assistant(tool_calls) 拆散（否则接口报 400）。 */
    fun safeCompactCount(messages: List<LlmMessage>, preferredCompactCount: Int): Int {
        if (messages.size <= 1) return 0
        var count = preferredCompactCount.coerceIn(0, messages.size - 1)
        while (count > 0 && messages[count].role == "tool") {
            count -= 1
        }
        return count
    }

    /**
     * 生成用于压缩后保留窗口的清洗后消息列表（纯函数）：
     * - 复用 [safeCompactCount] 选切口，避免以 role="tool" 开头；
     * - 保留窗口内每个 assistant(tool_calls) 的全部 tool_call_id 都必须紧随其后有对应 role="tool" 消息；
     * - 半截工具组（含末尾未答复的 assistant(tool_calls)）整组裁掉，孤立 tool 消息丢弃。
     */
    fun buildCompactionSeed(
        messages: List<LlmMessage>,
        keepRecent: Int = KEEP_RECENT_MESSAGES,
    ): List<LlmMessage> {
        if (messages.size <= 1) return messages
        // 先整表清洗（尾部半截工具组、孤立 tool 丢弃），再按 keepRecent 选切口，保证结果配对完整且不超窗口。
        val valid = ArrayList<LlmMessage>(messages.size)
        var i = 0
        while (i < messages.size) {
            val msg = messages[i]
            if (msg.role == "tool") {
                // 孤立 tool 消息（其 assistant 已被裁掉或不存在）直接丢弃。
                i += 1
                continue
            }
            if (msg.role == "assistant" && !msg.toolCallsJson.isNullOrBlank()) {
                val expectedIds = parseToolCallIds(msg.toolCallsJson)
                val group = ArrayList<LlmMessage>()
                var j = i + 1
                while (j < messages.size && messages[j].role == "tool") {
                    group.add(messages[j])
                    j += 1
                }
                val matched = group.filter { it.toolCallId != null && it.toolCallId in expectedIds }
                val answeredIds = matched.mapNotNull { it.toolCallId }.toSet()
                if (expectedIds.isNotEmpty() && expectedIds.all { it in answeredIds }) {
                    valid.add(msg)
                    valid.addAll(matched)
                }
                // 不完整工具组整组丢弃（包括末尾未答复的 assistant）。
                i = j
                continue
            }
            valid.add(msg)
            i += 1
        }
        if (valid.size <= 1) return valid
        val cut = safeCompactCount(valid, valid.size - keepRecent)
        return valid.drop(cut)
    }

    private fun parseToolCallIds(toolCallsJson: String): List<String> = runCatching {
        val array = org.json.JSONArray(toolCallsJson)
        buildList {
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optNonNullString("id")
                if (id.isNotBlank()) add(id)
            }
        }
    }.getOrDefault(emptyList())

    fun summarize(messages: List<LlmMessage>): String = buildString {
        appendLine("[历史摘要]")
        messages.forEach { message ->
            when (message.role) {
                "tool" -> {
                    appendLine(
                        "- 工具结果 ${message.name ?: message.toolCallId ?: ""}：" +
                            clip(message.content, 260),
                    )
                }

                "assistant" -> {
                    val toolSummary = if (!message.toolCallsJson.isNullOrBlank()) {
                        "（提出工具调用）"
                    } else {
                        ""
                    }
                    val text = clip(message.content, 260)
                    if (text.isNotBlank() || toolSummary.isNotBlank()) {
                        appendLine("- 助手$toolSummary：${text.ifBlank { "等待工具结果" }}")
                    }
                }

                "user" -> appendLine("- 用户：${clip(message.content, 260)}")
                else -> appendLine("- ${message.role}：${clip(message.content, 200)}")
            }
        }
        appendLine("[摘要结束]")
        append("以上为较早轮次摘要；近期消息仍按原顺序保留。")
    }.trim()

    private fun clip(text: String?, max: Int): String {
        val value = text?.replace('\n', ' ')?.trim().orEmpty()
        return if (value.length <= max) value else value.take(max) + "…"
    }
}
