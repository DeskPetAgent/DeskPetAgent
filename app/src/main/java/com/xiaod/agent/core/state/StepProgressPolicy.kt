package com.xiaod.agent.core.state

import com.xiaod.agent.core.model.StepStatus
import com.xiaod.agent.core.model.TaskStep

/** `completeStep` 的状态迁移结果（纯数据，便于 JVM 单测）。 */
data class StepCompletionPlan(
    val apply: Boolean,
    val doneCount: Int,
    val totalCount: Int,
    val progress: Int,
    val nextPendingIndex: Int?,
    val taskCompleted: Boolean,
)

/**
 * 步骤完成与确认重置的纯策略：
 * - 已 DONE / SKIPPED 的步骤幂等不逆转；
 * - `autoCompleteWhenAllDone=false` 时即使全部步骤 DONE 也不把任务置为 COMPLETED；
 * - 请求确认时不把已 DONE / SKIPPED 的步骤打回 WAITING_CONFIRMATION。
 */
object StepProgressPolicy {

    fun decideCompletion(
        steps: List<TaskStep>,
        targetStepId: String,
        autoCompleteWhenAllDone: Boolean,
    ): StepCompletionPlan {
        val target = steps.firstOrNull { it.id == targetStepId }
        if (target == null || target.status == StepStatus.DONE || target.status == StepStatus.SKIPPED) {
            val done = steps.count { it.status == StepStatus.DONE }
            return StepCompletionPlan(
                apply = false,
                doneCount = done,
                totalCount = steps.size,
                progress = progressForSteps(steps.size, done),
                nextPendingIndex = null,
                taskCompleted = false,
            )
        }
        val updated = steps.map {
            if (it.id == targetStepId) it.copy(status = StepStatus.DONE) else it
        }
        val done = updated.count { it.status == StepStatus.DONE }
        val allDone = steps.isNotEmpty() && done == steps.size
        return StepCompletionPlan(
            apply = true,
            doneCount = done,
            totalCount = steps.size,
            progress = progressForSteps(steps.size, done),
            nextPendingIndex = updated.firstOrNull { it.status == StepStatus.PENDING }?.index,
            taskCompleted = allDone && autoCompleteWhenAllDone,
        )
    }

    fun statusAfterConfirmationRequest(current: StepStatus): StepStatus = when (current) {
        StepStatus.DONE, StepStatus.SKIPPED -> current
        else -> StepStatus.WAITING_CONFIRMATION
    }

    private fun progressForSteps(total: Int, completed: Int): Int {
        if (total <= 0) return 0
        return ((completed.toFloat() / total.toFloat()) * 100f).toInt().coerceIn(0, 100)
    }
}
