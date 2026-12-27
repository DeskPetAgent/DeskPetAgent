package com.xiaod.agent.core.llm

import androidx.room.withTransaction
import com.xiaod.agent.core.data.LlmMessageEntity
import com.xiaod.agent.core.data.LlmSessionEntity
import com.xiaod.agent.core.data.LlmUsageEntity
import com.xiaod.agent.core.data.XiaoDDatabase
import com.xiaod.agent.core.data.toDomain
import com.xiaod.agent.core.model.TaskRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * DeepSeek 会话、消息与用量的持久化仓库。
 *
 * 静态 System Prompt + Tool Schema 不落库、不参与压缩；这里只保存动态的
 * user / assistant(tool_calls) / tool 消息和结构化摘要。
 */
class LlmRepository(
    private val database: XiaoDDatabase,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val dao = database.llmDao()
    private val agentDao = database.agentDao()
    private val mutex = Mutex()

    /** 供同模块的跨仓库原子事务按固定锁序（repo.mutex → llm.mutex）获取。 */
    internal val lock: Mutex get() = mutex

    /**
     * 仅供 TaskStateRepository 在「已持 repo.mutex 与 llm.lock，且已开启外层 Room 事务」时调用：
     * 不抢锁、不自开事务，只插入 user 追问消息并清空待执行工具游标。
     */
    internal suspend fun appendUserFollowUpLocked(taskId: String, content: String, now: Long): Boolean {
        val session = dao.session(taskId) ?: return false
        insertMessageLocked(
            taskId = taskId,
            role = "user",
            content = content,
            toolCallsJson = null,
            toolCallId = null,
            name = null,
        )
        dao.updateSession(
            session.copy(
                pendingToolCallsJson = null,
                pendingToolIndex = 0,
                pendingConfirmationId = null,
                updatedAt = now,
            ),
        )
        return true
    }

    private val _usageRecords = MutableStateFlow<List<LlmUsageRecord>>(emptyList())
    val usageRecords: StateFlow<List<LlmUsageRecord>> = _usageRecords.asStateFlow()

    fun start() {
        scope.launch {
            dao.observeUsage().collect { rows ->
                _usageRecords.value = rows.map { it.toDomain() }
            }
        }
    }

    suspend fun createSession(
        taskId: String,
        model: String,
        baseUrl: String,
        credentialFingerprint: String,
        initialPrompt: String,
        contextSummary: String? = null,
        postCompactionPending: Boolean = false,
        retainedTail: List<LlmMessage> = emptyList(),
    ) {
        mutex.withLock {
            val now = clock()
            val session = LlmSessionEntity(
                taskId = taskId,
                mode = LlmMode.DEEPSEEK.name,
                model = model,
                baseUrl = baseUrl,
                credentialFingerprint = credentialFingerprint,
                roundIndex = if (retainedTail.isEmpty()) 0 else 1,
                pendingToolCallsJson = null,
                pendingToolIndex = 0,
                pendingConfirmationId = null,
                contextSummary = contextSummary,
                lastCompactedAt = if (contextSummary != null) now else null,
                postCompactionPending = postCompactionPending,
                createdAt = now,
                updatedAt = now,
            )
            database.withTransaction {
                dao.insertSession(session)
                var nextSeq = 1
                retainedTail.forEach { msg ->
                    dao.insertMessage(
                        LlmMessageEntity(
                            taskId = taskId,
                            seq = nextSeq++,
                            role = msg.role,
                            content = msg.content,
                            toolCallsJson = msg.toolCallsJson,
                            toolCallId = msg.toolCallId,
                            name = msg.name,
                            compacted = false,
                            createdAt = now,
                        ),
                    )
                }
                dao.insertMessage(
                    LlmMessageEntity(
                        taskId = taskId,
                        seq = nextSeq,
                        role = "user",
                        content = initialPrompt,
                        toolCallsJson = null,
                        toolCallId = null,
                        name = null,
                        compacted = false,
                        createdAt = now,
                    ),
                )
            }
        }
    }

    suspend fun session(taskId: String): LlmSession? = dao.session(taskId)?.toDomain()

    suspend fun activeMessages(taskId: String): List<LlmMessage> =
        dao.activeMessages(taskId).map { it.toDomain() }

    suspend fun allMessages(taskId: String): List<LlmMessage> =
        dao.messages(taskId).map { it.toDomain() }

    suspend fun hasToolResult(taskId: String, toolCallId: String): Boolean {
        val afterSeq = dao.latestToolAssistantSeq(taskId) ?: 0
        return dao.toolResultCount(taskId, toolCallId, afterSeq) > 0
    }

    suspend fun appendUserFollowUp(taskId: String, content: String): LlmSession? = mutex.withLock {
        val session = dao.session(taskId) ?: return@withLock null
        val now = clock()
        database.withTransaction {
            insertMessageLocked(
                taskId = taskId,
                role = "user",
                content = content,
                toolCallsJson = null,
                toolCallId = null,
                name = null,
            )
            dao.updateSession(
                session.copy(
                    pendingToolCallsJson = null,
                    pendingToolIndex = 0,
                    pendingConfirmationId = null,
                    updatedAt = now,
                ),
            )
        }
        dao.session(taskId)?.toDomain()
    }

    suspend fun appendAssistantFinal(taskId: String, content: String): LlmSession? = mutex.withLock {
        val session = dao.session(taskId) ?: return@withLock null
        val now = clock()
        database.withTransaction {
            insertMessageLocked(
                taskId = taskId,
                role = "assistant",
                content = content,
                toolCallsJson = null,
                toolCallId = null,
                name = null,
            )
            dao.updateSession(
                session.copy(
                    roundIndex = session.roundIndex + 1,
                    pendingToolCallsJson = null,
                    pendingToolIndex = 0,
                    pendingConfirmationId = null,
                    postCompactionPending = false,
                    updatedAt = now,
                ),
            )
        }
        dao.session(taskId)?.toDomain()
    }

    suspend fun saveAssistantToolCalls(
        taskId: String,
        content: String?,
        toolCallsJson: String,
    ): LlmSession? = mutex.withLock {
        val session = dao.session(taskId) ?: return@withLock null
        val now = clock()
        database.withTransaction {
            insertMessageLocked(
                taskId = taskId,
                role = "assistant",
                content = content,
                toolCallsJson = toolCallsJson,
                toolCallId = null,
                name = null,
            )
            dao.updateSession(
                session.copy(
                    roundIndex = session.roundIndex + 1,
                    pendingToolCallsJson = toolCallsJson,
                    pendingToolIndex = 0,
                    pendingConfirmationId = null,
                    postCompactionPending = false,
                    updatedAt = now,
                ),
            )
        }
        dao.session(taskId)?.toDomain()
    }

    suspend fun appendToolResult(
        taskId: String,
        toolCallId: String,
        name: String,
        content: String,
    ): Boolean = mutex.withLock {
        val afterSeq = dao.latestToolAssistantSeq(taskId) ?: 0
        if (dao.toolResultCount(taskId, toolCallId, afterSeq) > 0) return@withLock false
        database.withTransaction {
            insertMessageLocked(
                taskId = taskId,
                role = "tool",
                content = content,
                toolCallsJson = null,
                toolCallId = toolCallId,
                name = name,
            )
        }
        true
    }

    suspend fun setPendingToolIndex(
        taskId: String,
        index: Int,
        totalCalls: Int,
        pendingConfirmationId: String? = null,
    ) {
        mutex.withLock {
            val session = dao.session(taskId) ?: return@withLock
            val cleared = index >= totalCalls
            dao.updateSession(
                session.copy(
                    pendingToolCallsJson = if (cleared) null else session.pendingToolCallsJson,
                    pendingToolIndex = if (cleared) 0 else index,
                    pendingConfirmationId = if (cleared) null else pendingConfirmationId,
                    updatedAt = clock(),
                ),
            )
        }
    }

    suspend fun setPendingConfirmation(taskId: String, confirmationId: String) {
        mutex.withLock {
            val session = dao.session(taskId) ?: return@withLock
            dao.updateSession(
                session.copy(
                    pendingConfirmationId = confirmationId,
                    updatedAt = clock(),
                ),
            )
        }
    }

    /**
     * 清空待执行工具游标，并在同一事务内为没有对应 tool 结果的 tool_call 补一条
     * `{"status":"cancelled"}` 合成 tool 消息，建立 DB 级不变量：
     * `session.pendingToolCallsJson == null` ⇒ activeMessages 中不存在无应答的 assistant(tool_calls)。
     */
    suspend fun clearPendingTools(taskId: String) {
        mutex.withLock {
            val session = dao.session(taskId) ?: return@withLock
            val now = clock()
            database.withTransaction {
                val pending = parsePendingToolCalls(session.pendingToolCallsJson)
                if (pending.isNotEmpty()) {
                    val answered = dao.activeMessages(taskId)
                        .asSequence()
                        .filter { it.role == "tool" }
                        .mapNotNull { it.toolCallId }
                        .toSet()
                    pending.forEach { (callId, name) ->
                        if (callId.isNotBlank() && callId !in answered) {
                            insertMessageLocked(
                                taskId = taskId,
                                role = "tool",
                                content = """{"status":"cancelled"}""",
                                toolCallsJson = null,
                                toolCallId = callId,
                                name = name,
                            )
                        }
                    }
                }
                dao.updateSession(
                    session.copy(
                        pendingToolCallsJson = null,
                        pendingToolIndex = 0,
                        pendingConfirmationId = null,
                        updatedAt = now,
                    ),
                )
            }
        }
    }

    /** 解析 pendingToolCallsJson 为 (id, name) 列表；畸形 JSON 安全忽略，不阻塞游标清理。 */
    private fun parsePendingToolCalls(json: String?): List<Pair<String, String>> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = org.json.JSONArray(json)
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val id = obj.optNonNullString("id")
                    if (id.isBlank()) continue
                    val name = obj.optJSONObject("function")?.optNonNullString("name").orEmpty()
                    add(id to name)
                }
            }
        }.getOrDefault(emptyList())
    }

    /**
     * 压缩旧消息：只标记 compacted，保留近期消息；摘要写入 session。
     * 静态 System/Tool 前缀不在 messages 中，因此不会被改动。
     */
    suspend fun compact(taskId: String, cutoffSeq: Int, summary: String): Boolean = mutex.withLock {
        val session = dao.session(taskId) ?: return@withLock false
        if (session.pendingToolCallsJson != null) return@withLock false
        val now = clock()
        val mergedSummary = if (session.contextSummary.isNullOrBlank()) {
            summary
        } else {
            "【此前压缩摘要】\n${session.contextSummary}\n\n【本轮新增压缩】\n$summary"
        }
        database.withTransaction {
            dao.markCompactedUpTo(taskId, cutoffSeq)
            dao.updateSession(
                session.copy(
                    contextSummary = mergedSummary,
                    lastCompactedAt = now,
                    postCompactionPending = true,
                    updatedAt = now,
                ),
            )
        }
        true
    }

    suspend fun recordUsage(
        taskId: String?,
        model: String,
        roundIndex: Int,
        stage: UsageStage,
        usage: DeepSeekUsage,
        latencyMs: Long,
        finishReason: String?,
        note: String? = null,
    ) {
        val entity = LlmUsageEntity(
            taskId = taskId,
            createdAt = clock(),
            model = model,
            roundIndex = roundIndex,
            stageTag = stage.name,
            promptTokens = usage.promptTokens,
            completionTokens = usage.completionTokens,
            cacheHitTokens = usage.cacheHitTokens,
            cacheMissTokens = usage.cacheMissTokens,
            latencyMs = latencyMs,
            compacted = stage == UsageStage.POST_COMPACTION,
            finishReason = finishReason,
            note = note,
        )
        dao.insertUsage(entity)
    }

    suspend fun usageForTask(taskId: String): List<LlmUsageRecord> =
        dao.usageForTask(taskId).map { it.toDomain() }

    suspend fun nonOfflineDeepSeekTasks(
        limit: Int = 8,
        baseUrl: String,
        credentialFingerprint: String,
    ): List<TaskRecord> =
        agentDao.recentDeepSeekTasks(limit, baseUrl, credentialFingerprint).map { it.toDomain() }

    suspend fun recentTasks(limit: Int = 8): List<TaskRecord> =
        agentDao.recentTasks(limit).map { it.toDomain() }

    private suspend fun insertMessageLocked(
        taskId: String,
        role: String,
        content: String?,
        toolCallsJson: String?,
        toolCallId: String?,
        name: String?,
    ) {
        val seq = dao.maxSeq(taskId) + 1
        dao.insertMessage(
            LlmMessageEntity(
                taskId = taskId,
                seq = seq,
                role = role,
                content = content,
                toolCallsJson = toolCallsJson,
                toolCallId = toolCallId,
                name = name,
                compacted = false,
                createdAt = clock(),
            ),
        )
    }
}

internal fun LlmSessionEntity.toDomain(): LlmSession = LlmSession(
    taskId = taskId,
    mode = runCatching { LlmMode.valueOf(mode) }.getOrDefault(LlmMode.SIMULATED),
    model = model,
    baseUrl = baseUrl,
    credentialFingerprint = credentialFingerprint,
    roundIndex = roundIndex,
    pendingToolCallsJson = pendingToolCallsJson,
    pendingToolIndex = pendingToolIndex,
    pendingConfirmationId = pendingConfirmationId,
    contextSummary = contextSummary,
    lastCompactedAt = lastCompactedAt,
    postCompactionPending = postCompactionPending,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

internal fun LlmMessageEntity.toDomain(): LlmMessage = LlmMessage(
    id = id,
    taskId = taskId,
    seq = seq,
    role = role,
    content = content,
    toolCallsJson = toolCallsJson,
    toolCallId = toolCallId,
    name = name,
    compacted = compacted,
    createdAt = createdAt,
)

internal fun LlmUsageEntity.toDomain(): LlmUsageRecord = LlmUsageRecord(
    id = id,
    taskId = taskId,
    createdAt = createdAt,
    model = model,
    roundIndex = roundIndex,
    stageTag = stageTag,
    promptTokens = promptTokens,
    completionTokens = completionTokens,
    cacheHitTokens = cacheHitTokens,
    cacheMissTokens = cacheMissTokens,
    latencyMs = latencyMs,
    compacted = compacted,
    finishReason = finishReason,
    note = note,
)
