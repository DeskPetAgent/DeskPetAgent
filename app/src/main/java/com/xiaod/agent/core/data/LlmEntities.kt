package com.xiaod.agent.core.data

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * DeepSeek 会话状态。独立表避免污染 Step 2 的 tasks 表；迁移只新增表。
 */
@Entity(
    tableName = "llm_sessions",
    foreignKeys = [
        ForeignKey(
            entity = TaskEntity::class,
            parentColumns = ["id"],
            childColumns = ["taskId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("taskId")],
)
data class LlmSessionEntity(
    @PrimaryKey val taskId: String,
    val mode: String,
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
)

@Entity(
    tableName = "llm_messages",
    foreignKeys = [
        ForeignKey(
            entity = TaskEntity::class,
            parentColumns = ["id"],
            childColumns = ["taskId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index("taskId"),
        Index(value = ["taskId", "seq"], unique = true),
        Index("toolCallId"),
    ],
)
data class LlmMessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val taskId: String,
    val seq: Int,
    val role: String,
    val content: String?,
    val toolCallsJson: String?,
    val toolCallId: String?,
    val name: String?,
    val compacted: Boolean,
    val createdAt: Long,
)

@Entity(
    tableName = "llm_usage_records",
    indices = [Index("createdAt"), Index("taskId"), Index("stageTag")],
)
data class LlmUsageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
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
)
