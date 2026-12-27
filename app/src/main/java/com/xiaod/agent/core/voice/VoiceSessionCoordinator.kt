package com.xiaod.agent.core.voice

import com.xiaod.agent.core.model.ConfirmationRequest
import com.xiaod.agent.core.model.TaskPhase
import com.xiaod.agent.core.model.TaskSnapshot

/**
 * 纯 Kotlin 的语音会话协调器（零 Android 依赖，可独立单测）。
 *
 * 强制约束：
 * 1. 所有状态迁移统一经 [VoiceStateMachine.reduce]，绝不旁路；
 * 2. 确认只能由用户手动点击完成，绝不进入语音确认收音，绝不自动下发 TaskAction.CONFIRM；
 * 3. 任务绑定依赖显式 submissionId + taskId 回填，消除快照监听竞态。
 */
internal class VoiceSessionCoordinator(
    private val clock: () -> Long = System::currentTimeMillis,
) {
    var snapshot: VoiceSnapshot = VoiceSnapshot(updatedAt = clock())
        private set

    var serviceActive: Boolean = false
    var standbyPreferred: Boolean = false
    var userStopping: Boolean = false
    var startFailed: Boolean = false
    var singleTurnActive: Boolean = false
    var singleTurnKeepsStandby: Boolean = false
    var listeningMode: VoiceListenMode? = null

    var pendingSubmissionId: Long = 0L
        private set
    var awaitingTaskBinding: Boolean = false
        private set
    var voiceTaskId: String? = null
        private set
    var lastAnnouncedConfirmationId: String? = null
        private set
    var inFlightConfirmationId: String? = null
        private set
    var echoGuardUntil: Long = 0L
        private set
    var lastTtsEndedAt: Long = 0L
        private set

    fun transition(
        event: VoiceEvent,
        message: String,
        enabled: Boolean = standbyPreferred,
        taskId: String? = voiceTaskId,
        confirmationId: String? = null,
    ): VoiceSnapshot {
        val nextState = VoiceStateMachine.reduce(snapshot.state, event)
        if (event == VoiceEvent.PERMISSION_REVOKED ||
            event == VoiceEvent.UNAVAILABLE ||
            event == VoiceEvent.BACKGROUND_RESTRICTED ||
            event == VoiceEvent.ERROR ||
            event == VoiceEvent.STOP
        ) {
            standbyPreferred = false
        }
        val effectiveEnabled = if (nextState == VoiceStandbyState.OFF || nextState.isTerminalStop) {
            false
        } else {
            enabled
        }
        snapshot = VoiceSnapshot(
            state = nextState,
            enabled = effectiveEnabled,
            message = message,
            taskId = taskId,
            confirmationId = confirmationId,
            updatedAt = clock(),
        )
        return snapshot
    }

    fun resetTaskBinding() {
        awaitingTaskBinding = false
        voiceTaskId = null
        lastAnnouncedConfirmationId = null
        inFlightConfirmationId = null
        echoGuardUntil = 0L
        if (snapshot.taskId != null) {
            snapshot = snapshot.copy(taskId = null, updatedAt = clock())
        }
    }

    fun updateMessage(message: String): VoiceSnapshot {
        snapshot = snapshot.copy(message = message, updatedAt = clock())
        return snapshot
    }

    fun recordTtsFinished(): Long {
        lastTtsEndedAt = clock()
        echoGuardUntil = VoiceEchoGuard.guardUntil(lastTtsEndedAt)
        return echoGuardUntil
    }

    fun beginCommandSubmission(): Long {
        pendingSubmissionId += 1L
        awaitingTaskBinding = true
        voiceTaskId = null
        lastAnnouncedConfirmationId = null
        transition(VoiceEvent.COMMAND_SUBMITTED, "正在处理语音指令…")
        return pendingSubmissionId
    }

    fun onTaskBound(submissionId: Long, boundTaskId: String): Boolean {
        if (submissionId != pendingSubmissionId || !awaitingTaskBinding) return false
        awaitingTaskBinding = false
        voiceTaskId = boundTaskId
        snapshot = snapshot.copy(taskId = boundTaskId, updatedAt = clock())
        return true
    }

    fun canAnnounceConfirmation(taskSnapshot: TaskSnapshot): ConfirmationRequest? {
        val boundId = voiceTaskId ?: return null
        if (taskSnapshot.taskId != boundId || !taskSnapshot.needsConfirmation) return null
        val confirmation = taskSnapshot.confirmation ?: return null
        if (confirmation.id == lastAnnouncedConfirmationId) return null
        return confirmation
    }

    fun markConfirmationAnnounced(confirmationId: String) {
        lastAnnouncedConfirmationId = confirmationId
    }

    /** 开始一次确认播报：同一 confirmationId 正在播报时不重复起播。 */
    fun beginAnnouncement(confirmationId: String): Boolean {
        if (inFlightConfirmationId == confirmationId) return false
        inFlightConfirmationId = confirmationId
        return true
    }

    /** 播报完成/失败：仅成功才正式记账；清理 inFlight 允许失败后重试。 */
    fun completeAnnouncement(confirmationId: String, success: Boolean) {
        if (inFlightConfirmationId == confirmationId) {
            inFlightConfirmationId = null
        }
        if (success) {
            markConfirmationAnnounced(confirmationId)
        }
    }

    fun cancelAnnouncement() {
        inFlightConfirmationId = null
    }

    fun shouldBindOnTaskTimeout(): String {
        val alreadyBound = !awaitingTaskBinding && voiceTaskId != null
        awaitingTaskBinding = false
        return if (alreadyBound) {
            "任务仍在后台处理，可随时在屏幕或通知栏查看"
        } else {
            "暂时没有取到新任务，可点麦克风或再说一次"
        }
    }

    fun clearBoundTaskIfFinished(taskSnapshot: TaskSnapshot): Boolean {
        val boundId = voiceTaskId ?: return false
        if (taskSnapshot.isIdle) {
            clearBoundTask()
            return true
        }
        if (taskSnapshot.taskId != boundId) return false
        if (taskSnapshot.phase.isTerminal || taskSnapshot.phase == TaskPhase.INTERRUPTED_VERIFYING) {
            clearBoundTask()
            return true
        }
        return false
    }

    private fun clearBoundTask() {
        voiceTaskId = null
        lastAnnouncedConfirmationId = null
        inFlightConfirmationId = null
        awaitingTaskBinding = false
        if (snapshot.taskId != null) {
            snapshot = snapshot.copy(taskId = null, updatedAt = clock())
        }
    }
}
