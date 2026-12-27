package com.xiaod.agent.core.cua

import java.util.Collections

/**
 * CUA 待确认动作登记处。
 *
 * 作用：让 [com.xiaod.agent.core.AgentEngine] 在收到 `TaskAction.CONFIRM` 时，
 * 能凭 `confirmationId` 判定该确认是否属于 CUA 流程，从而路由到真实执行分支，
 * **绝不落入** DeepSeekAgentExecutor 的模拟工具回调或 SimulatedAgentExecutor 的 delay 假写 SUCCEEDED。
 *
 * [take] 取出即移除：重复点击确认不会重放（执行计数保持不变）。
 */
object CuaConfirmationRegistry {
    data class Pending(
        val action: RilAction,
        val grant: ConfirmationGrant,
        val expectedPackageName: String,
        val taskId: String,
        val stepId: String,
        val mode: ExecutionMode,
        val goal: String = "",
        val nextTurnIndex: Int = 1,
        val historyTrace: List<String> = emptyList(),
        val resumeEastmoneyReadOnly: Boolean = false,
        /** 手动确认目标锚点（TapNode / TypeText 签发时记录；纯文本树模式下用于确认后重新定位目标）。 */
        val targetAnchor: CuaTargetAnchor? = null,
    )

    private val pending = Collections.synchronizedMap(HashMap<String, Pending>())

    fun register(confirmationId: String, value: Pending) {
        pending[confirmationId] = value
    }

    /** 取出并移除；不存在返回 null。 */
    fun take(confirmationId: String?): Pending? {
        if (confirmationId.isNullOrBlank()) return null
        return pending.remove(confirmationId)
    }

    /** 只读查看（不移除）；不存在返回 null。R3 P3-01：确认路由预判专用，避免 DB 写入前误消费一次性凭证。 */
    fun get(confirmationId: String?): Pending? {
        if (confirmationId.isNullOrBlank()) return null
        return pending[confirmationId]
    }

    fun contains(confirmationId: String?): Boolean =
        !confirmationId.isNullOrBlank() && pending.containsKey(confirmationId)

    /** 拒绝 / 取消 / 硬停时清理，避免遗留悬挂登记。 */
    fun discard(confirmationId: String?) {
        if (confirmationId.isNullOrBlank()) return
        pending.remove(confirmationId)
    }

    /** 任务取消 / 新建对话 / 息屏硬停时按 taskId 清理全部待确认项。 */
    fun discardForTask(taskId: String) {
        synchronized(pending) {
            val iterator = pending.entries.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().value.taskId == taskId) {
                    iterator.remove()
                }
            }
        }
    }

    fun clear() {
        pending.clear()
    }

    fun size(): Int = pending.size

    /** 当前登记表中全部待确认任务 ID 快照（硬停收口用，只读）。 */
    fun taskIdsSnapshot(): Set<String> = synchronized(pending) {
        pending.values.mapTo(mutableSetOf()) { it.taskId }
    }

    /** CUA 确认卡以 `cua_` 前缀的 stepId 持久化标记；重启/硬停后内存登记表丢失仍可凭 DB 卡识别。 */
    fun isCuaStepId(stepId: String?): Boolean = stepId?.startsWith("cua_") == true
}

/** 确认卡路由决策（纯函数，供 AgentEngine 与 JVM 单测共用，必须先于 `resolveConfirmation` 调用）。 */
sealed interface CuaConfirmRoute {
    /** 正常 CUA 确认：凭证存在、属于当前任务且管线可用 → 走真实 CUA 执行分支。 */
    data class RunRealCua(val pending: CuaConfirmationRegistry.Pending) : CuaConfirmRoute

    /** CUA 卡但凭证已失效（硬停/重启丢登记表、任务不匹配、管线未装配）→ 取消任务，绝不回退普通执行分支。 */
    data class CancelOrphanCua(val reason: String) : CuaConfirmRoute

    /** 普通非 CUA 确认卡 → 保持既有 DeepSeek / 模拟执行流程。 */
    data object PassToNormalEngine : CuaConfirmRoute
}

/**
 * 判定一张待确认卡的归属路由。
 *
 * @param pending 已从 [CuaConfirmationRegistry] 原子取出的待确认项（无则 null）
 * @param pipelineAvailable CUA 执行管线与编排器均已装配
 * @param registryContains 该 confirmationId 是否在登记表中（通常等价于 pending != null）
 */
fun decideConfirmRoute(
    taskId: String,
    confirmationId: String?,
    stepId: String?,
    pending: CuaConfirmationRegistry.Pending?,
    pipelineAvailable: Boolean,
    registryContains: Boolean = pending != null,
): CuaConfirmRoute {
    val isCua = CuaConfirmationRegistry.isCuaStepId(stepId) || registryContains || pending != null
    if (!isCua) return CuaConfirmRoute.PassToNormalEngine
    if (confirmationId.isNullOrBlank() || pending == null) {
        return CuaConfirmRoute.CancelOrphanCua("cua_confirmation_credential_missing")
    }
    if (pending.taskId != taskId) {
        return CuaConfirmRoute.CancelOrphanCua("cua_confirmation_task_mismatch")
    }
    if (!pipelineAvailable) {
        return CuaConfirmRoute.CancelOrphanCua("cua_pipeline_unavailable")
    }
    return CuaConfirmRoute.RunRealCua(pending)
}
