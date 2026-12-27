package com.xiaod.agent.core.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface LlmDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertSession(session: LlmSessionEntity)

    @Query("SELECT * FROM llm_sessions WHERE taskId = :taskId")
    suspend fun session(taskId: String): LlmSessionEntity?

    @Update
    suspend fun updateSession(session: LlmSessionEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertMessage(message: LlmMessageEntity): Long

    @Query("SELECT * FROM llm_messages WHERE taskId = :taskId ORDER BY seq ASC")
    suspend fun messages(taskId: String): List<LlmMessageEntity>

    @Query("SELECT * FROM llm_messages WHERE taskId = :taskId AND compacted = 0 ORDER BY seq ASC")
    suspend fun activeMessages(taskId: String): List<LlmMessageEntity>

    @Query("SELECT * FROM llm_messages WHERE taskId = :taskId AND compacted = 0 ORDER BY seq DESC LIMIT 1")
    suspend fun latestActiveMessage(taskId: String): LlmMessageEntity?

    @Query("SELECT COALESCE(MAX(seq), 0) FROM llm_messages WHERE taskId = :taskId")
    suspend fun maxSeq(taskId: String): Int

    @Query("UPDATE llm_messages SET compacted = 1 WHERE taskId = :taskId AND seq <= :cutoffSeq")
    suspend fun markCompactedUpTo(taskId: String, cutoffSeq: Int)

    @Query(
        "SELECT COUNT(*) FROM llm_messages WHERE taskId = :taskId AND toolCallId = :toolCallId " +
            "AND role = 'tool' AND compacted = 0 AND seq > :afterSeq",
    )
    suspend fun toolResultCount(taskId: String, toolCallId: String, afterSeq: Int): Int

    /** 当前未压缩消息中最后一条含 tool_calls 的 assistant 消息 seq，用于界定本轮工具配对的 afterSeq。 */
    @Query(
        "SELECT seq FROM llm_messages WHERE taskId = :taskId AND role = 'assistant' " +
            "AND toolCallsJson IS NOT NULL AND compacted = 0 ORDER BY seq DESC LIMIT 1",
    )
    suspend fun latestToolAssistantSeq(taskId: String): Int?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertUsage(usage: LlmUsageEntity): Long

    @Query("SELECT * FROM llm_usage_records ORDER BY createdAt DESC, id DESC")
    fun observeUsage(): Flow<List<LlmUsageEntity>>

    @Query("SELECT * FROM llm_usage_records WHERE taskId = :taskId ORDER BY createdAt ASC")
    suspend fun usageForTask(taskId: String): List<LlmUsageEntity>
}
