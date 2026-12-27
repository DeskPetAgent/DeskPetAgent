package com.xiaod.agent.core.llm

import com.xiaod.agent.core.model.TaskPhase

sealed interface CompactPrecheckDecision {
    data class SkipTooShort(val count: Int) : CompactPrecheckDecision
    data class SkipAllActiveToolPairs(val count: Int) : CompactPrecheckDecision
    data class Proceed(
        val old: List<LlmMessage>,
        val cutoffSeq: Int,
        val retainedCount: Int,
    ) : CompactPrecheckDecision
}

/**
 * 显式压缩（compactNow）的纯预检：消息太短 / 全是活跃工具对时直接跳过，
 * 不取消当前运行 loop、不发 HTTP、不重启任何东西。
 */
object CompactPrecheck {
    fun decide(messages: List<LlmMessage>, keepRecent: Int = 2): CompactPrecheckDecision {
        if (messages.size <= 3) return CompactPrecheckDecision.SkipTooShort(messages.size)
        val compactCount = ContextCompactor.safeCompactCount(messages, messages.size - keepRecent)
        val old = if (compactCount > 0) messages.take(compactCount) else emptyList()
        if (old.isEmpty()) return CompactPrecheckDecision.SkipAllActiveToolPairs(messages.size)
        return CompactPrecheckDecision.Proceed(
            old = old,
            cutoffSeq = old.last().seq,
            retainedCount = messages.size - old.size,
        )
    }

    /** 压缩完成后是否允许恢复 loop：代次一致、任务仍活跃可执行、且游标无 pending tool。 */
    fun shouldResumeLoop(
        currentGeneration: Long,
        expectedGeneration: Long,
        phase: TaskPhase,
        hasPendingTools: Boolean,
    ): Boolean {
        if (currentGeneration != expectedGeneration) return false
        if (hasPendingTools) return false
        return phase == TaskPhase.CREATED ||
            phase == TaskPhase.PLANNING ||
            phase == TaskPhase.RUNNING_BACKGROUND
    }

    /** 可取消的兜底包装：CancellationException 必须原样重抛，其余异常才交给 onFailure。 */
    suspend fun <T> withFallback(
        onFailure: (Exception) -> T,
        block: suspend () -> T,
    ): T = try {
        block()
    } catch (ce: kotlinx.coroutines.CancellationException) {
        throw ce
    } catch (e: Exception) {
        onFailure(e)
    }
}
