package com.xiaod.agent.core.state

import com.xiaod.agent.core.model.TaskPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalObservationPolicyTest {

    @Test
    fun `browsing terminal history while background task is active never promotes or stops fgs`() {
        val decision = TerminalObservationPolicy.onSnapshot(
            snapshotTaskId = "A-history",
            snapshotPhase = TaskPhase.COMPLETED,
            knownActiveTaskIds = setOf("B-running"),
            hasActiveExecutionTask = true,
        )
        assertFalse(decision.promoteTerminal)
        assertFalse(decision.scheduleDemote)
        assertFalse(decision.stopTaskService)
        assertFalse(decision.renderTaskNotification)
    }

    @Test
    fun `active task snapshot renders without promoting`() {
        val decision = TerminalObservationPolicy.onSnapshot(
            snapshotTaskId = "B-running",
            snapshotPhase = TaskPhase.RUNNING_BACKGROUND,
            knownActiveTaskIds = setOf("B-running"),
            hasActiveExecutionTask = true,
        )
        assertTrue(decision.renderTaskNotification)
        assertFalse(decision.promoteTerminal)
        assertFalse(decision.scheduleDemote)
    }

    @Test
    fun `known active task transitioning to terminal promotes exactly once`() {
        val decision = TerminalObservationPolicy.onSnapshot(
            snapshotTaskId = "B",
            snapshotPhase = TaskPhase.COMPLETED,
            knownActiveTaskIds = setOf("B"),
            hasActiveExecutionTask = false,
        )
        assertTrue(decision.renderTaskNotification)
        assertTrue(decision.promoteTerminal)
        assertTrue(decision.scheduleDemote)

        // 移出 knownActive 后再次观测同一历史任务不再 promote。
        val again = TerminalObservationPolicy.onSnapshot(
            snapshotTaskId = "B",
            snapshotPhase = TaskPhase.COMPLETED,
            knownActiveTaskIds = emptySet(),
            hasActiveExecutionTask = false,
        )
        assertFalse(again.promoteTerminal)
        assertFalse(again.scheduleDemote)
    }

    @Test
    fun `history task opened from sidebar never promotes`() {
        val decision = TerminalObservationPolicy.onSnapshot(
            snapshotTaskId = "A-old",
            snapshotPhase = TaskPhase.COMPLETED,
            knownActiveTaskIds = emptySet(),
            hasActiveExecutionTask = false,
        )
        assertFalse(decision.promoteTerminal)
        assertFalse(decision.scheduleDemote)
    }

    @Test
    fun `demote and stop only allowed when no active execution task remains`() {
        assertTrue(
            TerminalObservationPolicy.shouldDemoteAndStop(
                finishedTaskId = "B",
                finishedPhase = TaskPhase.COMPLETED,
                activeTaskId = null,
            ),
        )
        assertFalse(
            TerminalObservationPolicy.shouldDemoteAndStop(
                finishedTaskId = "B",
                finishedPhase = TaskPhase.COMPLETED,
                activeTaskId = "C",
            ),
        )
        assertFalse(
            TerminalObservationPolicy.shouldDemoteAndStop(
                finishedTaskId = "B",
                finishedPhase = TaskPhase.RUNNING_BACKGROUND,
                activeTaskId = null,
            ),
        )
        assertFalse(
            TerminalObservationPolicy.shouldDemoteAndStop(
                finishedTaskId = "",
                finishedPhase = TaskPhase.COMPLETED,
                activeTaskId = null,
            ),
        )
    }

    @Test
    fun `active tracking follows consecutive observed active sets without external remember side effects`() {
        // 完全复刻生产用法：previous 只接收 advanceActiveTracking 返回的 next 分量，测试内绝无自建 addAll。
        var previous: Set<String> = emptySet()
        fun step(current: Set<String>): Set<String> {
            val (finished, next) = TerminalObservationPolicy.advanceActiveTracking(previous, current)
            previous = next
            return finished
        }

        // 1) 常规单任务启动与完成
        assertEquals(emptySet<String>(), step(emptySet()))
        assertEquals(emptySet<String>(), step(setOf("B")))
        assertEquals(setOf("B"), step(emptySet()))

        // 2) [A] -> [B] 直接替换（旧 A 在 B 活跃时查出但不 promote，B 完成时必须产出 {B}）
        assertEquals(emptySet<String>(), step(setOf("A")))
        assertEquals(setOf("A"), step(setOf("B")))
        assertEquals(setOf("B"), step(emptySet()))

        // 3) createTask 两段事务中间夹了瞬时空活跃 [A] -> [] -> [B] -> []：B 在观测到 [B] 后仍被正常跟踪
        assertEquals(emptySet<String>(), step(setOf("A")))
        assertEquals(setOf("A"), step(emptySet()))
        assertEquals(emptySet<String>(), step(setOf("B")))
        assertEquals(setOf("B"), step(emptySet()))

        // 4) 进程重启恢复路径（无任何 rememberActiveTask 预登记，首次观测即为 {R}）→ 完成必须产出 {R}
        val (finStart, nextAfterStart) = TerminalObservationPolicy.advanceActiveTracking(emptySet(), setOf("R"))
        assertEquals(emptySet<String>(), finStart)
        val (finEnd, nextAfterEnd) = TerminalObservationPolicy.advanceActiveTracking(nextAfterStart, emptySet())
        assertEquals(setOf("R"), finEnd)
        assertTrue(nextAfterEnd.isEmpty())
    }

    @Test
    fun `known active task with another active execution still does not promote`() {
        val decision = TerminalObservationPolicy.onSnapshot(
            snapshotTaskId = "A",
            snapshotPhase = TaskPhase.COMPLETED,
            knownActiveTaskIds = setOf("A"),
            hasActiveExecutionTask = true,
        )
        assertTrue(decision.renderTaskNotification)
        assertFalse(decision.promoteTerminal)
        assertFalse(decision.scheduleDemote)
        assertFalse(decision.stopTaskService)
    }
}
