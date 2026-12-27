package com.xiaod.agent.core.state

import com.xiaod.agent.core.model.ConfirmationActionType
import com.xiaod.agent.core.model.StepStatus
import com.xiaod.agent.core.model.TaskStep

/** 追问重开后的单个通用步骤种子（不含上一轮具体收件人/正文）。 */
data class FollowUpStepSeed(
    val index: Int,
    val title: String,
    val detail: String,
    val externalAction: Boolean = false,
    val actionSummary: String? = null,
    val actionDetail: String? = null,
    val actionType: ConfirmationActionType = ConfirmationActionType.EXTERNAL_ACTION,
)

data class FollowUpResetPlan(
    val steps: List<FollowUpStepSeed>,
    val progress: Int = 0,
    val completedStepCount: Int = 0,
    val currentStepIndex: Int = 0,
)

/**
 * 追问重开的纯计划：复用通用 DeepSeek 步骤模板，彻底清掉上一轮残留的
 * 「给妈妈发送吃过了」等具体文案与全部旧状态，所有步骤回到 PENDING。
 */
object FollowUpResetPlanBuilder {

    val genericDeepSeekSteps: List<FollowUpStepSeed> = listOf(
        FollowUpStepSeed(
            index = 0,
            title = "检查本地上下文",
            detail = "DeepSeek 可调用 inspect_workspace_context 读取近期任务；该工具只读、无需确认。",
        ),
        FollowUpStepSeed(
            index = 1,
            title = "执行外部动作",
            detail = "由 DeepSeek 决定是否调用 execute_external_action；一旦调用必须先经你确认。",
            externalAction = true,
            actionSummary = "等待 DeepSeek 提出外部动作",
            actionDetail = "模型调用 execute_external_action 后，小 D 会暂停并点亮原生超级岛确认卡。",
            actionType = ConfirmationActionType.EXTERNAL_ACTION,
        ),
        FollowUpStepSeed(
            index = 2,
            title = "生成最终总结",
            detail = "把工具结果追加回 DeepSeek，生成最终答复并持久化用量。",
        ),
    )

    fun build(@Suppress("UNUSED_PARAMETER") existingSteps: List<TaskStep>): FollowUpResetPlan =
        FollowUpResetPlan(steps = genericDeepSeekSteps)

    fun resetStatus(@Suppress("UNUSED_PARAMETER") current: StepStatus): StepStatus = StepStatus.PENDING
}
