package com.xiaod.agent.core.cua

import com.xiaod.agent.core.llm.DeepSeekToolPolicy
import com.xiaod.agent.core.llm.LlmMessage
import com.xiaod.agent.core.model.TaskPhase

/**
 * CUA 任务的持久化识别标记（不改 Room schema：用创建时固定的标题 + 单步骤标题双重判定）。
 *
 * 背景：CUA 任务没有 `llm_session`，若恢复/服务启动路径（[com.xiaod.agent.core.AgentEngine.ensureExecution]）
 * 按「无会话 → 模拟执行器」处理，会把这些任务交给 [com.xiaod.agent.core.engine.SimulatedAgentExecutor]
 * 在约 1.2 秒后强行「全部步骤已完成」假完成。标题与步骤标题在 [CuaTurnOrchestrator] 侧由本对象常量统一提供。
 */
object CuaTaskMarker {
    const val TITLE_DIRECT_OPEN_PREFIX = "打开应用："
    const val TITLE_EASTMONEY = "东方财富今日盈亏只读核对"
    const val TITLE_PHONE_PREFIX = "手机操控："

    const val STEP_DIRECT_OPEN = "L0 直达打开应用"
    const val STEP_EASTMONEY_READ = "只读读取持仓盈亏"
    const val STEP_PHONE_TURN = "脱敏页面观察与动作规划"
    val STEP_TITLES: Set<String> = setOf(STEP_DIRECT_OPEN, STEP_EASTMONEY_READ, STEP_PHONE_TURN)

    /** 标题命中 CUA 三类前缀之一，且恰好 1 个步骤、步骤标题属于 CUA 三类（防普通聊天标题巧合误判）。 */
    fun isCuaTask(title: String, stepTitles: List<String>): Boolean {
        val titleMatch = title.startsWith(TITLE_DIRECT_OPEN_PREFIX) ||
            title == TITLE_EASTMONEY ||
            title.startsWith(TITLE_PHONE_PREFIX)
        return titleMatch && stepTitles.size == 1 && stepTitles.single() in STEP_TITLES
    }
}

/**
 * 恢复 / 服务启动路径对 CUA 任务的处置决策（纯函数，可 JVM 单测）。
 */
object CuaTaskRecoveryPolicy {
    enum class Action {
        /** 编排器受管 Job 正在执行该任务：恢复路径不得接管。 */
        OWNED_BY_ORCHESTRATOR,

        /** CUA 任务正在等待用户点确认卡（登记表有活凭证）：保持等待，不得取消或交给模拟器。 */
        KEEP_WAITING_CONFIRMATION,

        /** 重启/上下文丢失的 CUA 任务：诚实取消，绝不交给 SimulatedAgentExecutor 假完成。 */
        CANCEL_STALE_CUA,

        /** R3 P2-1：恢复建出的人工核对卡（uncertainRecovery=true）：原地保留等待用户手动核实/中止，不取消、不塞 grant。 */
        KEEP_UNCERTAIN_VERIFICATION,

        /** 非 CUA 任务：走既有 DeepSeek / 模拟执行器恢复逻辑。 */
        FALLBACK_NORMAL,
    }

    fun decide(
        isCuaTask: Boolean,
        orchestratorActiveForTask: Boolean,
        phase: TaskPhase,
        hasLiveCuaPending: Boolean,
    ): Action = when {
        orchestratorActiveForTask -> Action.OWNED_BY_ORCHESTRATOR
        !isCuaTask -> Action.FALLBACK_NORMAL
        phase == TaskPhase.WAITING_CONFIRMATION && hasLiveCuaPending -> Action.KEEP_WAITING_CONFIRMATION
        else -> Action.CANCEL_STALE_CUA
    }

    /**
     * R3 P2-1：冷启动恢复 / `ensureExecution` 决策入口（`AgentEngine.resumeExecutorForLocked` 直接调用）。
     * 中断恢复建出的人工核对卡（`uncertainRecovery=true`）按设计不写入内存 `CuaConfirmationRegistry`，
     * 必须单独拦截为 [Action.KEEP_UNCERTAIN_VERIFICATION] 原地保留，绝不能按阶段 A「无内存凭证 CUA 卡一律取消」误取消；
     * 普通无凭证 CUA 卡仍按 [decide] 走 [Action.CANCEL_STALE_CUA]（阶段 A 安全策略不变）。
     */
    fun decideResume(
        phase: TaskPhase,
        isCuaTask: Boolean,
        orchestratorActiveForTask: Boolean,
        hasLiveCuaPending: Boolean,
        activeConfirmationUncertainRecovery: Boolean,
    ): Action = when {
        activeConfirmationUncertainRecovery -> Action.KEEP_UNCERTAIN_VERIFICATION
        else -> decide(
            isCuaTask = isCuaTask,
            orchestratorActiveForTask = orchestratorActiveForTask,
            phase = phase,
            hasLiveCuaPending = hasLiveCuaPending,
        )
    }

    /**
     * B2 进程重启防幻觉守卫（纯函数，可 JVM 单测）：
     * 在 `activeMessages`（按时间正序）最后一条 `role == "user"` 之后（无 user 则查全部），是否存在
     * `role == "tool" && name == operate_phone && content` 含 `"dispatched_to_cua"` 的记录。
     *
     * 覆盖并行工具调用场景：`operate_phone` 移交后 `clearPendingTools` 会为同批后续未应答工具补写
     * `{"status":"cancelled"}` 消息成为最后一条，此时仍须识别为「已移交 CUA、重启后上下文丢失」而诚实取消。
     * 若用户已再次发送新 `user` 消息开启新一轮，则旧 `dispatched_to_cua` 不再误伤新回合。
     */
    fun hasDispatchedPhoneControlSinceLastUser(messages: List<LlmMessage>): Boolean {
        val lastUserIndex = messages.indexOfLast { it.role == "user" }
        val tail = if (lastUserIndex >= 0) messages.drop(lastUserIndex + 1) else messages
        return tail.any { message ->
            message.role == "tool" &&
                message.name == DeepSeekToolPolicy.OPERATE_PHONE &&
                message.content?.contains("\"dispatched_to_cua\"") == true
        }
    }
}

/**
 * R3 P2-2：中断核对「已核实完成·继续」成功后的续跑路由裁决（纯函数，`AgentEngine.resolveUncertainRecovery` 直接调用）。
 *
 * 宽判据：标题/步骤命中 [CuaTaskMarker]、核对卡 `stepId` 为 `cua_` 前缀、或主对话 `operate_phone` 已移交记录
 * （`dispatched_to_cua`）任一成立即视为 CUA 来源任务，一律走 [Route.CUA_HONEST_CLOSE] 诚实收口——
 * 绝不进入游标已清空的 `launchConfirmedTool`（会报「工具调用游标异常」）或 `SimulatedAgentExecutor` 假完成。
 * 仅非 CUA 的普通 DeepSeek 外部动作（仍有完整 `pendingToolCallsJson` 游标）保持原有 `launchConfirmedTool`/`start` 逻辑。
 */
object UncertainRecoveryRouting {
    enum class Route {
        /** CUA 来源（含主对话移交任务）：如实记录核实完成并结束旧任务，不重放、不假装续跑。 */
        CUA_HONEST_CLOSE,

        /** 普通 DeepSeek 外部动作且核对卡仍可读：按既有工具游标恢复执行。 */
        DEEPSEEK_CONFIRMED_TOOL,

        /** 普通 DeepSeek 会话但核对卡缺失：按既有入口重启 DeepSeek 执行器。 */
        DEEPSEEK_START,

        /** 非 DeepSeek 的普通任务：既有模拟执行器恢复。 */
        SIMULATED_START,
    }

    fun decide(
        isCuaMarkerTask: Boolean,
        cardStepIdIsCua: Boolean,
        hasHandoverRecord: Boolean,
        deepSeekSession: Boolean,
        hasConfirmation: Boolean,
    ): Route = when {
        isCuaMarkerTask || cardStepIdIsCua || hasHandoverRecord -> Route.CUA_HONEST_CLOSE
        deepSeekSession && hasConfirmation -> Route.DEEPSEEK_CONFIRMED_TOOL
        deepSeekSession -> Route.DEEPSEEK_START
        else -> Route.SIMULATED_START
    }
}

/**
 * `AgentEngine.submitUserMessage` 同会话追问复开前的强制隔离顺序（纯协程函数，JVM 单测可直接断言调用次序）：
 * 先停模拟执行器、再停 DeepSeek 执行器、然后无条件停掉当前/托管中的活跃 CUA（取消受管 Job、作废 CUA 确认卡与高亮），
 * 最后才执行 `reopen`（`reopenAndAppendFollowUp`），杜绝上一轮手机操控在追问会话里复活或并发写同一任务。
 */
object FollowUpCuaIsolation {
    suspend fun reopenAfterStoppingCua(
        stopSimulated: suspend () -> Unit,
        stopDeepSeek: suspend () -> Unit,
        stopActiveCua: suspend () -> Unit,
        reopen: suspend () -> Boolean,
    ): Boolean {
        stopSimulated()
        stopDeepSeek()
        stopActiveCua()
        return reopen()
    }
}
