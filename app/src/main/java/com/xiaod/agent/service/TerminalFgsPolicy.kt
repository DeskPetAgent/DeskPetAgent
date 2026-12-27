package com.xiaod.agent.service

import com.xiaod.agent.core.model.TaskPhase

/** 终态 FGS/通知单点收口步骤（纯 Kotlin，便于 JVM 单测步骤顺序）。 */
enum class TerminalFgsStep {
    REMOVE_FOREGROUND,
    CANCEL_TASK_NOTIFICATION,
    DEMOTE_FAILED_ALERT,
    STOP_SELF,
}

object TerminalFgsPolicy {
    /**
     * 终态收口顺序：
     * - 先 `STOP_FOREGROUND_REMOVE` 摘除 FGS 并移除 1001；
     * - 非 FAILED 终态只取消 1001 后停服务；
     * - FAILED 在摘除 FGS/移除 1001 后再发标准提醒 1002，最后停服务。
     */
    fun closeoutSteps(phase: TaskPhase): List<TerminalFgsStep> = when (phase) {
        TaskPhase.FAILED -> listOf(
            TerminalFgsStep.REMOVE_FOREGROUND,
            TerminalFgsStep.CANCEL_TASK_NOTIFICATION,
            TerminalFgsStep.DEMOTE_FAILED_ALERT,
            TerminalFgsStep.STOP_SELF,
        )

        TaskPhase.COMPLETED,
        TaskPhase.REJECTED,
        TaskPhase.CANCELLED,
        -> listOf(
            TerminalFgsStep.REMOVE_FOREGROUND,
            TerminalFgsStep.CANCEL_TASK_NOTIFICATION,
            TerminalFgsStep.STOP_SELF,
        )

        else -> emptyList()
    }

    /** 仅当终态任务仍是当前唯一收口目标时才执行全局 FGS 收口，避免停掉其它活跃任务的后台服务。 */
    fun canCloseoutNow(finishedTaskId: String, finishedPhase: TaskPhase, activeTaskId: String?): Boolean {
        if (!finishedPhase.isTerminal) return false
        return activeTaskId == null || activeTaskId == finishedTaskId
    }
}
