package com.xiaod.agent.core.data

import com.xiaod.agent.core.model.ChatMessage
import com.xiaod.agent.core.model.ChatRole
import com.xiaod.agent.core.model.ConfirmationActionType
import com.xiaod.agent.core.model.ConfirmationRequest
import com.xiaod.agent.core.model.ConfirmationStatus
import com.xiaod.agent.core.model.ExecutionLedger
import com.xiaod.agent.core.model.LedgerStatus
import com.xiaod.agent.core.model.StepStatus
import com.xiaod.agent.core.model.TaskEvent
import com.xiaod.agent.core.model.TaskEventKind
import com.xiaod.agent.core.model.TaskPhase
import com.xiaod.agent.core.model.TaskRecord
import com.xiaod.agent.core.model.TaskSnapshot
import com.xiaod.agent.core.model.TaskStep
import com.xiaod.agent.core.model.TimelineEvent

internal fun TaskEntity.toDomain(): TaskRecord = TaskRecord(
    id = id,
    title = title,
    prompt = prompt,
    phase = phase.toTaskPhase(),
    progress = progress,
    currentStepIndex = currentStepIndex,
    stepCount = stepCount,
    completedStepCount = completedStepCount,
    headline = headline,
    detail = detail,
    activeConfirmationId = activeConfirmationId,
    createdAt = createdAt,
    updatedAt = updatedAt,
    finishedAt = finishedAt,
    interruptionReason = interruptionReason,
    isTestTask = isTestTask,
)

internal fun TaskRecord.toEntity(): TaskEntity = TaskEntity(
    id = id,
    title = title,
    prompt = prompt,
    phase = phase.name,
    progress = progress,
    currentStepIndex = currentStepIndex,
    stepCount = stepCount,
    completedStepCount = completedStepCount,
    headline = headline,
    detail = detail,
    activeConfirmationId = activeConfirmationId,
    createdAt = createdAt,
    updatedAt = updatedAt,
    finishedAt = finishedAt,
    interruptionReason = interruptionReason,
    isTestTask = isTestTask,
)

internal fun TaskStepEntity.toDomain(): TaskStep = TaskStep(
    id = id,
    taskId = taskId,
    index = stepIndex,
    title = title,
    detail = detail,
    status = status.toStepStatus(),
    externalAction = externalAction,
    actionSummary = actionSummary,
    actionDetail = actionDetail,
    actionType = runCatching { ConfirmationActionType.valueOf(actionType) }
        .getOrDefault(ConfirmationActionType.EXTERNAL_ACTION),
    startedAt = startedAt,
    finishedAt = finishedAt,
)

internal fun TaskStep.toEntity(): TaskStepEntity = TaskStepEntity(
    id = id,
    taskId = taskId,
    stepIndex = index,
    title = title,
    detail = detail,
    status = status.name,
    externalAction = externalAction,
    actionSummary = actionSummary,
    actionDetail = actionDetail,
    actionType = actionType.name,
    startedAt = startedAt,
    finishedAt = finishedAt,
)

internal fun ConfirmationEntity.toDomain(): ConfirmationRequest = ConfirmationRequest(
    id = id,
    taskId = taskId,
    stepId = stepId,
    actionId = actionId,
    toolCallId = toolCallId,
    title = title,
    actionSummary = actionSummary,
    detail = detail,
    actionType = runCatching { ConfirmationActionType.valueOf(actionType) }
        .getOrDefault(ConfirmationActionType.EXTERNAL_ACTION),
    actionTarget = actionTarget,
    actionContent = actionContent,
    actionFingerprint = actionFingerprint,
    uncertainRecovery = uncertainRecovery,
    // 未知确认状态 fail-closed 回退 EXPIRED：绝不让脏数据被当成 PENDING 继续可确认。
    status = runCatching { ConfirmationStatus.valueOf(status) }
        .getOrDefault(ConfirmationStatus.EXPIRED),
    createdAt = createdAt,
    resolvedAt = resolvedAt,
    supersededBy = supersededBy,
)

internal fun ConfirmationRequest.toEntity(): ConfirmationEntity = ConfirmationEntity(
    id = id,
    taskId = taskId,
    stepId = stepId,
    actionId = actionId,
    toolCallId = toolCallId,
    title = title,
    actionSummary = actionSummary,
    detail = detail,
    actionType = actionType.name,
    actionTarget = actionTarget,
    actionContent = actionContent,
    actionFingerprint = actionFingerprint,
    uncertainRecovery = uncertainRecovery,
    status = status.name,
    createdAt = createdAt,
    resolvedAt = resolvedAt,
    supersededBy = supersededBy,
)

internal fun ExecutionLedgerEntity.toDomain(): ExecutionLedger = ExecutionLedger(
    id = id,
    idempotencyKey = idempotencyKey,
    taskId = taskId,
    stepId = stepId,
    confirmationId = confirmationId,
    actionId = actionId,
    toolCallId = toolCallId,
    actionFingerprint = actionFingerprint,
    actionType = actionType,
    status = runCatching { LedgerStatus.valueOf(status) }.getOrDefault(LedgerStatus.UNKNOWN),
    summary = summary,
    startedAt = startedAt,
    finishedAt = finishedAt,
)

internal fun ExecutionLedger.toEntity(): ExecutionLedgerEntity = ExecutionLedgerEntity(
    id = id,
    idempotencyKey = idempotencyKey,
    taskId = taskId,
    stepId = stepId,
    confirmationId = confirmationId,
    actionId = actionId,
    toolCallId = toolCallId,
    actionFingerprint = actionFingerprint,
    actionType = actionType,
    status = status.name,
    summary = summary,
    startedAt = startedAt,
    finishedAt = finishedAt,
)

internal fun TaskEventEntity.toDomain(): TaskEvent = TaskEvent(
    id = id,
    taskId = taskId,
    at = at,
    phase = phase.toTaskPhase(),
    kind = runCatching { TaskEventKind.valueOf(kind) }.getOrDefault(TaskEventKind.STATE),
    message = message,
    payload = payload,
)

internal fun TaskEvent.toTimeline(): TimelineEvent = TimelineEvent(
    id = id,
    at = at,
    phase = phase,
    message = message,
)

internal fun ChatMessageEntity.toDomain(): ChatMessage = ChatMessage(
    id = id,
    taskId = taskId,
    role = runCatching { ChatRole.valueOf(role) }.getOrDefault(ChatRole.SYSTEM),
    content = content,
    createdAt = createdAt,
)

internal fun TaskRecord.toSnapshot(
    confirmation: ConfirmationRequest?,
    steps: List<TaskStep>,
    listening: Boolean,
    sequence: Long,
): TaskSnapshot = TaskSnapshot(
    taskId = id,
    title = title,
    prompt = prompt,
    phase = phase,
    progress = progress,
    headline = headline,
    detail = detail,
    confirmation = confirmation?.takeIf { it.isPending },
    listening = listening,
    completedSteps = steps.count { it.status == StepStatus.DONE },
    totalSteps = steps.size,
    interruptionReason = interruptionReason,
    isTestTask = isTestTask,
    updatedAt = updatedAt,
    sequence = sequence,
)

/** 持久化枚举安全解析：未知值 fail-closed 回退 FAILED，避免非法字符串把协程炸死。 */
internal fun parseTaskPhaseOrFailed(raw: String): TaskPhase =
    runCatching { TaskPhase.valueOf(raw) }.getOrDefault(TaskPhase.FAILED)

/** 台账状态安全解析：未知值回退 UNKNOWN（按结果未知处理，绝不当作已成功）。 */
internal fun parseLedgerStatus(raw: String): LedgerStatus =
    runCatching { LedgerStatus.valueOf(raw) }.getOrDefault(LedgerStatus.UNKNOWN)

private fun String.toTaskPhase(): TaskPhase = parseTaskPhaseOrFailed(this)

private fun String.toStepStatus(): StepStatus = runCatching { StepStatus.valueOf(this) }
    .getOrDefault(StepStatus.PENDING)
