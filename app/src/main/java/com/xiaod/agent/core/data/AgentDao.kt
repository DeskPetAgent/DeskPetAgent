package com.xiaod.agent.core.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface AgentDao {

    @Query("SELECT * FROM tasks ORDER BY updatedAt DESC LIMIT 1")
    suspend fun latestTask(): TaskEntity?

    @Query("SELECT * FROM tasks ORDER BY updatedAt DESC")
    fun observeTasks(): Flow<List<TaskEntity>>

    @Query("SELECT * FROM tasks ORDER BY updatedAt DESC LIMIT :limit")
    suspend fun recentTasks(limit: Int): List<TaskEntity>

    @Query(
        "SELECT t.* FROM tasks t INNER JOIN llm_sessions s ON t.id = s.taskId " +
            "WHERE s.mode = 'DEEPSEEK' AND t.isTestTask = 0 " +
            "AND s.baseUrl = :baseUrl AND s.credentialFingerprint = :credentialFingerprint " +
            "ORDER BY t.updatedAt DESC LIMIT :limit",
    )
    suspend fun recentDeepSeekTasks(
        limit: Int,
        baseUrl: String,
        credentialFingerprint: String,
    ): List<TaskEntity>

    @Query("SELECT * FROM tasks WHERE id = :taskId")
    suspend fun task(taskId: String): TaskEntity?

    @Query(
        "SELECT * FROM tasks WHERE phase NOT IN ('COMPLETED','REJECTED','CANCELLED','FAILED') " +
            "ORDER BY updatedAt DESC",
    )
    suspend fun activeTasks(): List<TaskEntity>

    @Query(
        "SELECT * FROM tasks WHERE phase NOT IN ('COMPLETED','REJECTED','CANCELLED','FAILED') " +
            "ORDER BY updatedAt DESC",
    )
    fun observeActiveTasks(): Flow<List<TaskEntity>>

    @Query(
        "SELECT * FROM tasks WHERE phase NOT IN ('COMPLETED','REJECTED','CANCELLED','FAILED') " +
            "ORDER BY updatedAt DESC LIMIT 1",
    )
    suspend fun latestActiveTask(): TaskEntity?

    @Query("SELECT * FROM task_steps WHERE taskId = :taskId ORDER BY stepIndex ASC")
    suspend fun steps(taskId: String): List<TaskStepEntity>

    @Query("DELETE FROM task_steps WHERE taskId = :taskId")
    suspend fun deleteSteps(taskId: String)

    @Query("SELECT * FROM task_steps WHERE id = :stepId")
    suspend fun step(stepId: String): TaskStepEntity?

    @Query(
        "SELECT * FROM task_steps WHERE taskId = :taskId AND status = 'PENDING' " +
            "ORDER BY stepIndex ASC LIMIT 1",
    )
    suspend fun nextPendingStep(taskId: String): TaskStepEntity?

    @Query(
        "SELECT * FROM task_steps WHERE taskId = :taskId AND status IN ('PENDING','RUNNING') " +
            "ORDER BY stepIndex ASC LIMIT 1",
    )
    suspend fun nextActionableStep(taskId: String): TaskStepEntity?

    @Query("SELECT * FROM confirmations WHERE stepId = :stepId ORDER BY createdAt DESC LIMIT 1")
    suspend fun latestConfirmationForStep(stepId: String): ConfirmationEntity?

    @Query(
        "SELECT * FROM confirmations WHERE taskId = :taskId AND actionId = :actionId " +
            "ORDER BY createdAt DESC LIMIT 1",
    )
    suspend fun latestConfirmationForAction(taskId: String, actionId: String): ConfirmationEntity?

    @Query("SELECT * FROM confirmations WHERE id = :confirmationId")
    suspend fun confirmation(confirmationId: String): ConfirmationEntity?

    @Query(
        "SELECT * FROM confirmations WHERE taskId = :taskId AND status = 'PENDING' " +
            "ORDER BY createdAt DESC LIMIT 1",
    )
    suspend fun pendingConfirmation(taskId: String): ConfirmationEntity?

    @Query("SELECT * FROM confirmations WHERE taskId = :taskId ORDER BY createdAt DESC LIMIT 1")
    suspend fun latestConfirmation(taskId: String): ConfirmationEntity?

    /** 批量关闭同任务全部 PENDING 确认（收口/替换用，绝不伪造 REJECTED）。 */
    @Query(
        "UPDATE confirmations SET status = :targetStatus, resolvedAt = :now " +
            "WHERE taskId = :taskId AND status = 'PENDING'",
    )
    suspend fun closePendingConfirmations(taskId: String, targetStatus: String, now: Long): Int

    /** 批量关闭除保留卡之外的同任务 PENDING 确认（KeepWaiting 收口用）。 */
    @Query(
        "UPDATE confirmations SET status = :targetStatus, resolvedAt = :now " +
            "WHERE taskId = :taskId AND status = 'PENDING' AND id != :keepId",
    )
    suspend fun closeOtherPendingConfirmations(
        taskId: String,
        keepId: String,
        targetStatus: String,
        now: Long,
    ): Int

    /** 台账单调条件更新：仅进行中（STARTED/UNKNOWN）允许推进，终态返回 0 行。 */
    @Query(
        "UPDATE execution_ledger SET status = :targetStatus, summary = :summary, finishedAt = :finishedAt " +
            "WHERE id = :id AND status IN ('STARTED','UNKNOWN')",
    )
    suspend fun updateLedgerStatusIfInProgress(
        id: String,
        targetStatus: String,
        summary: String,
        finishedAt: Long,
    ): Int

    @Query("SELECT content FROM chat_messages WHERE taskId = :taskId AND role = 'ASSISTANT'")
    suspend fun assistantChatContents(taskId: String): List<String>

    @Query("SELECT * FROM execution_ledger WHERE idempotencyKey = :idempotencyKey")
    suspend fun ledgerByKey(idempotencyKey: String): ExecutionLedgerEntity?

    @Query("SELECT * FROM execution_ledger WHERE id = :ledgerId")
    suspend fun ledger(ledgerId: String): ExecutionLedgerEntity?

    @Query(
        "SELECT * FROM execution_ledger WHERE confirmationId = :confirmationId " +
            "ORDER BY startedAt DESC LIMIT 1",
    )
    suspend fun ledgerByConfirmation(confirmationId: String): ExecutionLedgerEntity?

    @Query(
        "SELECT * FROM execution_ledger WHERE stepId = :stepId " +
            "ORDER BY startedAt DESC LIMIT 1",
    )
    suspend fun latestLedgerForStep(stepId: String): ExecutionLedgerEntity?

    @Query(
        "SELECT * FROM execution_ledger WHERE taskId = :taskId AND actionId = :actionId " +
            "ORDER BY startedAt DESC LIMIT 1",
    )
    suspend fun ledgerByAction(taskId: String, actionId: String): ExecutionLedgerEntity?

    @Query("SELECT * FROM execution_ledger WHERE taskId = :taskId ORDER BY startedAt DESC")
    suspend fun ledgerForTask(taskId: String): List<ExecutionLedgerEntity>

    @Query("SELECT * FROM task_events ORDER BY at DESC, id DESC LIMIT 160")
    fun observeEvents(): Flow<List<TaskEventEntity>>

    /** 低频清理 task_events，仅保留最新 [keep] 行，防止长期无限增长。 */
    @Query(
        "DELETE FROM task_events WHERE id NOT IN " +
            "(SELECT id FROM task_events ORDER BY at DESC, id DESC LIMIT :keep)",
    )
    suspend fun pruneEvents(keep: Int): Int

    @Query("SELECT * FROM chat_messages ORDER BY createdAt ASC")
    fun observeChatMessages(): Flow<List<ChatMessageEntity>>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertTask(task: TaskEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertSteps(steps: List<TaskStepEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertConfirmation(confirmation: ConfirmationEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertLedger(ledger: ExecutionLedgerEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertChatMessage(message: ChatMessageEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertEvent(event: TaskEventEntity): Long

    @Update
    suspend fun updateTask(task: TaskEntity)

    @Update
    suspend fun updateStep(step: TaskStepEntity)

    @Update
    suspend fun updateConfirmation(confirmation: ConfirmationEntity)

    @Update
    suspend fun updateLedger(ledger: ExecutionLedgerEntity)
}
