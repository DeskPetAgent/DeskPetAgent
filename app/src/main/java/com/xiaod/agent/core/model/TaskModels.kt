package com.xiaod.agent.core.model

import java.security.MessageDigest
import java.util.Locale

enum class ThemeMode(val label: String) {
    SYSTEM("跟随系统"),
    LIGHT("暖昼浅色"),
    DARK("深空暗夜"),
}

/** 稳定的动作指纹：把动作身份、动作类型、目标与完整正文绑定成单一摘要。 */
object ActionIdentity {
    fun fingerprint(
        taskId: String,
        actionId: String,
        actionType: String,
        target: String,
        content: String,
    ): String {
        val canonical = buildString {
            append(taskId.trim())
            append('\n')
            append(actionId.trim())
            append('\n')
            append(actionType.trim().uppercase(Locale.ROOT))
            append('\n')
            append(target.trim())
            append('\n')
            append(content.trim())
        }
        return sha256Hex(canonical).take(24)
    }

    fun sha256Hex(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { String.format(Locale.ROOT, "%02x", it) }
    }
}

/**
 * 方向一的任务状态机。
 *
 * [IDLE] 只是「当前没有任务」的 UI 哨兵，不会写入 Room；持久化的 TaskRecord
 * 只会使用其余 9 个状态。
 */
enum class TaskPhase(val label: String, val shortLabel: String) {
    IDLE("待命中", "待命"),
    CREATED("已创建", "已创建"),
    PLANNING("正在规划", "规划中"),
    RUNNING_BACKGROUND("后台执行中", "执行中"),
    WAITING_CONFIRMATION("等待你确认", "待确认"),
    INTERRUPTED_VERIFYING("核对中断", "核对中"),
    COMPLETED("已完成", "完成"),
    FAILED("执行失败", "失败"),
    REJECTED("已拒绝", "已拒绝"),
    CANCELLED("已取消", "已取消"),
    ;

    val isActive: Boolean
        get() = this == CREATED ||
            this == PLANNING ||
            this == RUNNING_BACKGROUND ||
            this == WAITING_CONFIRMATION ||
            this == INTERRUPTED_VERIFYING

    val isBusy: Boolean
        get() = this == PLANNING || this == RUNNING_BACKGROUND

    val isTerminal: Boolean
        get() = this == COMPLETED || this == FAILED || this == REJECTED || this == CANCELLED

    /** 是否是需要落库的真实任务状态。 */
    val isPersisted: Boolean
        get() = this != IDLE
}

enum class TaskAction {
    CONFIRM,
    REJECT,
    CANCEL,
}

/** 确认/取消/核对动作的调用来源；语音通道永远禁止触发 CONFIRM。 */
enum class ActionSource(val label: String, val allowsConfirmation: Boolean) {
    IN_APP("应用内", allowsConfirmation = true),
    NOTIFICATION("通知栏", allowsConfirmation = true),
    ISLAND("超级岛", allowsConfirmation = true),
    DIALOG_RECOVERY("对话界面", allowsConfirmation = true),
    VOICE("语音通道", allowsConfirmation = false),
}

enum class StepStatus {
    PENDING,
    RUNNING,
    DONE,
    SKIPPED,
    FAILED,
    WAITING_CONFIRMATION,
    ;

    val isFinished: Boolean
        get() = this == DONE || this == SKIPPED || this == FAILED
}

enum class ConfirmationStatus {
    PENDING,
    CONFIRMED,
    REJECTED,
    CANCELLED,
    EXPIRED,
    SUPERSEDED,
}

enum class LedgerStatus {
    STARTED,
    SUCCEEDED,
    FAILED,
    UNKNOWN,
    ;

    /** 外部动作是否可能已经发生、但结果尚未确认。 */
    val isUncertain: Boolean
        get() = this == STARTED || this == UNKNOWN
}

enum class TaskEventKind {
    SYSTEM,
    STATE,
    STEP,
    CONFIRMATION,
    EXECUTION,
    CHAT,
}

enum class ChatRole {
    USER,
    ASSISTANT,
    SYSTEM,
}

enum class ConfirmationActionType {
    SEND_MESSAGE,
    OPEN_APP,
    EXTERNAL_ACTION,
}

/** 模拟 Agent 规划出的单个步骤。 */
data class PlannedStep(
    val title: String,
    val detail: String,
    val externalAction: Boolean = false,
    val actionId: String = "",
    val actionSummary: String = detail,
    val actionDetail: String = detail,
    val actionType: ConfirmationActionType = ConfirmationActionType.EXTERNAL_ACTION,
    val actionTarget: String = "",
    val actionContent: String = "",
)

/** 一次需要用户拍板的外部动作；绑定固定动作身份与完整参数指纹。 */
data class ConfirmationRequest(
    val id: String,
    val taskId: String,
    val stepId: String? = null,
    val actionId: String = "",
    val toolCallId: String? = null,
    val title: String,
    val actionSummary: String,
    val detail: String,
    val actionType: ConfirmationActionType = ConfirmationActionType.EXTERNAL_ACTION,
    val actionTarget: String = "",
    val actionContent: String = "",
    val actionFingerprint: String = "",
    val uncertainRecovery: Boolean = false,
    val status: ConfirmationStatus = ConfirmationStatus.PENDING,
    val createdAt: Long,
    val resolvedAt: Long? = null,
    val supersededBy: String? = null,
) {
    val isPending: Boolean get() = status == ConfirmationStatus.PENDING

    val resolvedActionId: String
        get() = actionId.ifBlank { stepId ?: id }
}

data class TaskStep(
    val id: String,
    val taskId: String,
    val index: Int,
    val title: String,
    val detail: String,
    val status: StepStatus = StepStatus.PENDING,
    val externalAction: Boolean = false,
    val actionSummary: String? = null,
    val actionDetail: String? = null,
    val actionType: ConfirmationActionType = ConfirmationActionType.EXTERNAL_ACTION,
    val startedAt: Long? = null,
    val finishedAt: Long? = null,
)

/** 任务主记录；对应 Room 的 tasks 表。 */
data class TaskRecord(
    val id: String,
    val title: String,
    val prompt: String,
    val phase: TaskPhase,
    val progress: Int = 0,
    val currentStepIndex: Int = 0,
    val stepCount: Int = 0,
    val completedStepCount: Int = 0,
    val headline: String = "",
    val detail: String = "",
    val activeConfirmationId: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
    val finishedAt: Long? = null,
    val interruptionReason: String? = null,
    val isTestTask: Boolean = false,
)

/** 动作幂等台账；idempotencyKey 在数据库里有唯一索引，按动作身份锁定防重。 */
data class ExecutionLedger(
    val id: String,
    val idempotencyKey: String,
    val taskId: String,
    val stepId: String? = null,
    val confirmationId: String? = null,
    val actionId: String = "",
    val toolCallId: String? = null,
    val actionFingerprint: String = "",
    val actionType: String,
    val status: LedgerStatus,
    val summary: String? = null,
    val startedAt: Long,
    val finishedAt: Long? = null,
)

data class TaskEvent(
    val id: Long,
    val taskId: String? = null,
    val at: Long,
    val phase: TaskPhase,
    val kind: TaskEventKind = TaskEventKind.STATE,
    val message: String,
    val payload: String? = null,
)

data class ChatMessage(
    val id: String,
    val taskId: String? = null,
    val role: ChatRole,
    val content: String,
    val createdAt: Long,
)

/** 通知栏 / 超级岛 / 主界面共用的投影；[phase] 为 IDLE 时表示当前没有任务。 */
data class TaskSnapshot(
    val taskId: String? = null,
    val title: String = "小 D 待命中",
    val prompt: String = "",
    val phase: TaskPhase = TaskPhase.IDLE,
    val progress: Int = 0,
    val headline: String = "待命中",
    val detail: String = "在下方告诉小 D 要做什么，任务会持久化并在后台继续执行。",
    val confirmation: ConfirmationRequest? = null,
    val listening: Boolean = false,
    val completedSteps: Int = 0,
    val totalSteps: Int = 0,
    val interruptionReason: String? = null,
    val isTestTask: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis(),
    val sequence: Long = 0L,
) {
    val isIdle: Boolean get() = taskId == null || phase == TaskPhase.IDLE

    val needsConfirmation: Boolean
        get() = phase == TaskPhase.WAITING_CONFIRMATION &&
            confirmation != null &&
            confirmation.isPending

    /** 供通知 short critical text / 超级岛胶囊使用，精简控制在 5 字以内。 */
    fun shortCriticalText(): String = when {
        listening -> "在听"
        phase == TaskPhase.WAITING_CONFIRMATION -> "待确认"
        phase == TaskPhase.INTERRUPTED_VERIFYING -> "核对中"
        phase == TaskPhase.RUNNING_BACKGROUND -> "$progress%"
        phase == TaskPhase.PLANNING -> "规划中"
        phase == TaskPhase.CREATED -> "已创建"
        phase == TaskPhase.COMPLETED -> "完成"
        phase == TaskPhase.FAILED -> "失败"
        phase == TaskPhase.REJECTED -> "已拒绝"
        phase == TaskPhase.CANCELLED -> "已取消"
        else -> "待命"
    }

    fun statusLabel(): String = when {
        listening -> "小 D 在听..."
        needsConfirmation -> "等待确认"
        phase == TaskPhase.IDLE -> "待命"
        else -> phase.label
    }
}

/** 主界面「执行轨迹」使用的轻量时间线投影。 */
data class TimelineEvent(
    val id: Long,
    val at: Long,
    val phase: TaskPhase,
    val message: String,
)
