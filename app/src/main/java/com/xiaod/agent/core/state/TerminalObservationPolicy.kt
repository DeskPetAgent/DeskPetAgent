package com.xiaod.agent.core.state

import com.xiaod.agent.core.model.TaskPhase

/** 一次终态观测的处理决策（纯数据，供 JVM 单测）。 */
data class TerminalObservationDecision(
    val renderTaskNotification: Boolean,
    val promoteTerminal: Boolean,
    val scheduleDemote: Boolean,
    val stopTaskService: Boolean,
)

/**
 * 浏览任务（UI currentTaskId）与活跃执行任务解耦策略：
 * - 后台仍有活跃执行任务时，浏览任何历史终态任务都不 promote、不启动 6s 收口、不停 FGS；
 * - 只有本次会话确实活跃过（knownActive）的任务转入终态，才 promote 一次；
 * - 6s 延迟后仅在「已无任何活跃执行任务」且目标任务仍为终态时才停 FGS。
 */
object TerminalObservationPolicy {

    fun onSnapshot(
        snapshotTaskId: String?,
        snapshotPhase: TaskPhase,
        knownActiveTaskIds: Set<String>,
        hasActiveExecutionTask: Boolean,
    ): TerminalObservationDecision {
        val knownActive = snapshotTaskId != null && snapshotTaskId in knownActiveTaskIds
        val terminalPromotion = snapshotPhase.isTerminal && knownActive && !hasActiveExecutionTask
        return when {
            hasActiveExecutionTask && !knownActive -> TerminalObservationDecision(
                renderTaskNotification = false,
                promoteTerminal = false,
                scheduleDemote = false,
                stopTaskService = false,
            )

            hasActiveExecutionTask -> TerminalObservationDecision(
                renderTaskNotification = true,
                promoteTerminal = false,
                scheduleDemote = false,
                stopTaskService = false,
            )

            terminalPromotion -> TerminalObservationDecision(
                renderTaskNotification = true,
                promoteTerminal = true,
                scheduleDemote = true,
                stopTaskService = false,
            )

            else -> TerminalObservationDecision(
                renderTaskNotification = true,
                promoteTerminal = false,
                scheduleDemote = false,
                stopTaskService = false,
            )
        }
    }

    fun shouldDemoteAndStop(
        finishedTaskId: String,
        finishedPhase: TaskPhase,
        activeTaskId: String?,
    ): Boolean = finishedTaskId.isNotBlank() && finishedPhase.isTerminal && activeTaskId == null

    /** 从已跟踪活跃集合中筛出本次已离开活跃集合的任务 ID（调用方需同步用当前 activeIds 收缩集合）。 */
    fun finishedKnownIds(knownActiveIds: Set<String>, currentActiveIds: Set<String>): Set<String> =
        knownActiveIds - currentActiveIds

    /**
     * 单步推进活跃跟踪状态：输入上一次观测到的活跃集合与本次活跃集合，
     * 返回「本次离开活跃集合的任务 ID 集合」到「下一次应保存的上一次活跃集合」。
     * 纯函数、无副作用，不依赖外部可变集合写入。
     */
    fun advanceActiveTracking(
        previousActiveIds: Set<String>,
        currentActiveIds: Set<String>,
    ): Pair<Set<String>, Set<String>> =
        finishedKnownIds(previousActiveIds, currentActiveIds) to currentActiveIds
}
