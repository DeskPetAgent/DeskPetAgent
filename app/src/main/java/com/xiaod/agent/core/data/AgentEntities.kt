package com.xiaod.agent.core.data

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "tasks",
    indices = [Index("updatedAt"), Index("phase")],
)
data class TaskEntity(
    @PrimaryKey val id: String,
    val title: String,
    val prompt: String,
    val phase: String,
    val progress: Int,
    val currentStepIndex: Int,
    val stepCount: Int,
    val completedStepCount: Int,
    val headline: String,
    val detail: String,
    val activeConfirmationId: String?,
    val createdAt: Long,
    val updatedAt: Long,
    val finishedAt: Long?,
    val interruptionReason: String?,
    val isTestTask: Boolean = false,
)

@Entity(
    tableName = "task_steps",
    foreignKeys = [
        ForeignKey(
            entity = TaskEntity::class,
            parentColumns = ["id"],
            childColumns = ["taskId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["taskId", "stepIndex"], unique = true),
        Index("taskId"),
    ],
)
data class TaskStepEntity(
    @PrimaryKey val id: String,
    val taskId: String,
    val stepIndex: Int,
    val title: String,
    val detail: String,
    val status: String,
    val externalAction: Boolean,
    val actionSummary: String?,
    val actionDetail: String?,
    val actionType: String,
    val startedAt: Long?,
    val finishedAt: Long?,
)

@Entity(
    tableName = "confirmations",
    foreignKeys = [
        ForeignKey(
            entity = TaskEntity::class,
            parentColumns = ["id"],
            childColumns = ["taskId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("taskId"), Index(value = ["taskId", "status"])],
)
data class ConfirmationEntity(
    @PrimaryKey val id: String,
    val taskId: String,
    val stepId: String?,
    val actionId: String = "",
    val toolCallId: String? = null,
    val title: String,
    val actionSummary: String,
    val detail: String,
    val actionType: String,
    val actionTarget: String = "",
    val actionContent: String = "",
    val actionFingerprint: String = "",
    val uncertainRecovery: Boolean = false,
    val status: String,
    val createdAt: Long,
    val resolvedAt: Long?,
    val supersededBy: String?,
)

@Entity(
    tableName = "task_events",
    indices = [Index("at"), Index("taskId")],
)
data class TaskEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val taskId: String?,
    val at: Long,
    val phase: String,
    val kind: String,
    val message: String,
    val payload: String? = null,
)

@Entity(
    tableName = "execution_ledger",
    indices = [
        Index(value = ["idempotencyKey"], unique = true),
        Index("taskId"),
        Index("stepId"),
        Index(value = ["taskId", "actionId"]),
    ],
)
data class ExecutionLedgerEntity(
    @PrimaryKey val id: String,
    val idempotencyKey: String,
    val taskId: String,
    val stepId: String?,
    val confirmationId: String?,
    val actionId: String = "",
    val toolCallId: String? = null,
    val actionFingerprint: String = "",
    val actionType: String,
    val status: String,
    val summary: String?,
    val startedAt: Long,
    val finishedAt: Long?,
)

@Entity(
    tableName = "chat_messages",
    indices = [Index("createdAt"), Index("taskId")],
)
data class ChatMessageEntity(
    @PrimaryKey val id: String,
    val taskId: String?,
    val role: String,
    val content: String,
    val createdAt: Long,
)
