package com.xiaod.agent.core.cua

import com.xiaod.agent.core.model.TaskPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P0 回归：AgentTaskService 恢复/启动路径不得把 CUA 任务交给 SimulatedAgentExecutor 假完成。
 *
 * 纯策略测试：验证 CUA 任务持久化标记与恢复处置决策矩阵（决策由 AgentEngine.resumeExecutorForLocked 直接调用）。
 */
class CuaTaskRecoveryPolicyTest {

    @Test
    fun `marker recognizes the three cua task shapes`() {
        assertTrue(CuaTaskMarker.isCuaTask("打开应用：美团", listOf(CuaTaskMarker.STEP_DIRECT_OPEN)))
        assertTrue(CuaTaskMarker.isCuaTask(CuaTaskMarker.TITLE_EASTMONEY, listOf(CuaTaskMarker.STEP_EASTMONEY_READ)))
        assertTrue(CuaTaskMarker.isCuaTask("手机操控：查看当前页面", listOf(CuaTaskMarker.STEP_PHONE_TURN)))
    }

    @Test
    fun `marker rejects normal chat tasks even with similar title or extra steps`() {
        // 普通聊天标题巧合命中前缀，但步骤不是 CUA 单步骤 → 不得误判
        assertFalse(
            CuaTaskMarker.isCuaTask(
                "打开应用：随便聊聊",
                listOf("准备回复内容", "发送模拟微信回复", "总结执行结果"),
            ),
        )
        assertFalse(CuaTaskMarker.isCuaTask("整理今日待办", listOf("检查本地上下文", "执行外部动作")))
        assertFalse(CuaTaskMarker.isCuaTask(CuaTaskMarker.TITLE_EASTMONEY, emptyList()))
        assertFalse(CuaTaskMarker.isCuaTask("手机操控：x", listOf(CuaTaskMarker.STEP_PHONE_TURN, "多出来的步骤")))
    }

    @Test
    fun `active orchestrator job is never taken over by recovery path`() {
        assertEquals(
            CuaTaskRecoveryPolicy.Action.OWNED_BY_ORCHESTRATOR,
            CuaTaskRecoveryPolicy.decide(
                isCuaTask = true,
                orchestratorActiveForTask = true,
                phase = TaskPhase.RUNNING_BACKGROUND,
                hasLiveCuaPending = false,
            ),
        )
        // 即使不是 CUA 判定，只要有活跃编排 Job 也不得被接管
        assertEquals(
            CuaTaskRecoveryPolicy.Action.OWNED_BY_ORCHESTRATOR,
            CuaTaskRecoveryPolicy.decide(
                isCuaTask = false,
                orchestratorActiveForTask = true,
                phase = TaskPhase.RUNNING_BACKGROUND,
                hasLiveCuaPending = false,
            ),
        )
    }

    @Test
    fun `cua task waiting for live confirmation card keeps waiting instead of being cancelled`() {
        assertEquals(
            CuaTaskRecoveryPolicy.Action.KEEP_WAITING_CONFIRMATION,
            CuaTaskRecoveryPolicy.decide(
                isCuaTask = true,
                orchestratorActiveForTask = false,
                phase = TaskPhase.WAITING_CONFIRMATION,
                hasLiveCuaPending = true,
            ),
        )
    }

    @Test
    fun `stale cua task after restart is cancelled instead of handed to simulated executor`() {
        // 重启后登记表丢失：WAITING_CONFIRMATION 也无活凭证 → 取消，绝不落 FALLBACK_NORMAL（模拟器假完成）
        assertEquals(
            CuaTaskRecoveryPolicy.Action.CANCEL_STALE_CUA,
            CuaTaskRecoveryPolicy.decide(
                isCuaTask = true,
                orchestratorActiveForTask = false,
                phase = TaskPhase.WAITING_CONFIRMATION,
                hasLiveCuaPending = false,
            ),
        )
        // 进程被杀时正在跑（RUNNING_BACKGROUND）→ 重启后取消
        assertEquals(
            CuaTaskRecoveryPolicy.Action.CANCEL_STALE_CUA,
            CuaTaskRecoveryPolicy.decide(
                isCuaTask = true,
                orchestratorActiveForTask = false,
                phase = TaskPhase.RUNNING_BACKGROUND,
                hasLiveCuaPending = false,
            ),
        )
        assertEquals(
            CuaTaskRecoveryPolicy.Action.CANCEL_STALE_CUA,
            CuaTaskRecoveryPolicy.decide(
                isCuaTask = true,
                orchestratorActiveForTask = false,
                phase = TaskPhase.INTERRUPTED_VERIFYING,
                hasLiveCuaPending = false,
            ),
        )
    }

    @Test
    fun `normal tasks keep existing deepseek or simulated recovery`() {
        assertEquals(
            CuaTaskRecoveryPolicy.Action.FALLBACK_NORMAL,
            CuaTaskRecoveryPolicy.decide(
                isCuaTask = false,
                orchestratorActiveForTask = false,
                phase = TaskPhase.RUNNING_BACKGROUND,
                hasLiveCuaPending = false,
            ),
        )
        assertEquals(
            CuaTaskRecoveryPolicy.Action.FALLBACK_NORMAL,
            CuaTaskRecoveryPolicy.decide(
                isCuaTask = false,
                orchestratorActiveForTask = false,
                phase = TaskPhase.WAITING_CONFIRMATION,
                hasLiveCuaPending = true,
            ),
        )
    }
}
