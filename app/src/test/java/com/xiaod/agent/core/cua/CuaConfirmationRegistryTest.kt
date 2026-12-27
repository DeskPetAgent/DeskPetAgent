package com.xiaod.agent.core.cua

import com.xiaod.agent.core.model.ActionSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * B2：残留 CUA 确认卡路由决策纯函数单测（硬停/重启丢登记表后绝不回退普通执行分支）。
 */
class CuaConfirmationRegistryTest {

    @Before
    fun setUp() {
        CuaConfirmationRegistry.clear()
    }

    @After
    fun tearDown() {
        CuaConfirmationRegistry.clear()
    }

    private fun pending(taskId: String, stepId: String = "cua_turn_0"): CuaConfirmationRegistry.Pending {
        val snapshot = UiScreenSnapshot(
            packageName = "com.demo.shop",
            screenRevision = ScreenRevision(1L),
            nodes = listOf(UiNodeItem(id = 1, text = "发送", clickable = true, bounds = IntBounds(0, 0, 200, 100))),
            screenWidth = 1080,
            screenHeight = 2400,
        )
        val action = RilAction.TapNode(1)
        val ctx = RiskContext(
            screen = snapshot,
            expectedRevision = snapshot.screenRevision,
            expectedPackageName = snapshot.normalizedPackage,
            mode = ExecutionMode.LIVE,
        )
        val grant = requireNotNull(
            CuaRiskGate.issueConfirmationGrant(CuaRiskGate.assess(action, ctx), action, ctx, ActionSource.IN_APP),
        )
        return CuaConfirmationRegistry.Pending(
            action = action,
            grant = grant,
            expectedPackageName = snapshot.normalizedPackage,
            taskId = taskId,
            stepId = stepId,
            mode = ExecutionMode.LIVE,
        )
    }

    @Test
    fun `isCuaStepId recognizes only cua prefixed step ids`() {
        assertTrue(CuaConfirmationRegistry.isCuaStepId("cua_turn_0"))
        assertTrue(CuaConfirmationRegistry.isCuaStepId("cua_open_eastmoney"))
        assertFalse(CuaConfirmationRegistry.isCuaStepId("step_1"))
        assertFalse(CuaConfirmationRegistry.isCuaStepId(""))
        assertFalse(CuaConfirmationRegistry.isCuaStepId(null))
    }

    @Test
    fun `orphan cua card after hard stop or restart is cancelled instead of falling back to normal engine`() {
        // isCuaStepId=true 但登记表已丢（硬停/重启）：必须 CancelOrphanCua，绝不 PassToNormalEngine。
        val route = decideConfirmRoute(
            taskId = "T1",
            confirmationId = "CFM-1",
            stepId = "cua_turn_0",
            pending = null,
            pipelineAvailable = true,
        )
        assertTrue(route is CuaConfirmRoute.CancelOrphanCua)
        assertEquals("cua_confirmation_credential_missing", (route as CuaConfirmRoute.CancelOrphanCua).reason)
    }

    @Test
    fun `cua card whose pending belongs to another task is cancelled`() {
        val route = decideConfirmRoute(
            taskId = "T-CURRENT",
            confirmationId = "CFM-1",
            stepId = "cua_turn_0",
            pending = pending(taskId = "T-OTHER"),
            pipelineAvailable = true,
        )
        assertTrue(route is CuaConfirmRoute.CancelOrphanCua)
        assertEquals("cua_confirmation_task_mismatch", (route as CuaConfirmRoute.CancelOrphanCua).reason)
    }

    @Test
    fun `cua card when pipeline is unavailable is cancelled`() {
        val route = decideConfirmRoute(
            taskId = "T1",
            confirmationId = "CFM-1",
            stepId = "cua_turn_0",
            pending = pending(taskId = "T1"),
            pipelineAvailable = false,
        )
        assertTrue(route is CuaConfirmRoute.CancelOrphanCua)
        assertEquals("cua_pipeline_unavailable", (route as CuaConfirmRoute.CancelOrphanCua).reason)
    }

    @Test
    fun `matching cua card routes to real cua execution`() {
        val p = pending(taskId = "T1")
        val route = decideConfirmRoute(
            taskId = "T1",
            confirmationId = "CFM-1",
            stepId = "cua_turn_0",
            pending = p,
            pipelineAvailable = true,
        )
        assertTrue(route is CuaConfirmRoute.RunRealCua)
        assertEquals(p, (route as CuaConfirmRoute.RunRealCua).pending)
    }

    @Test
    fun `normal non cua confirmation card still passes to normal engine`() {
        val route = decideConfirmRoute(
            taskId = "T1",
            confirmationId = "CFM-2",
            stepId = "step_1",
            pending = null,
            pipelineAvailable = true,
        )
        assertEquals(CuaConfirmRoute.PassToNormalEngine, route)
    }

    @Test
    fun `task id snapshot lists every pending task id`() {
        CuaConfirmationRegistry.register("CFM-A", pending(taskId = "T-A"))
        CuaConfirmationRegistry.register("CFM-B", pending(taskId = "T-B"))
        CuaConfirmationRegistry.register("CFM-A2", pending(taskId = "T-A"))
        assertEquals(setOf("T-A", "T-B"), CuaConfirmationRegistry.taskIdsSnapshot())
        CuaConfirmationRegistry.clear()
        assertEquals(0, CuaConfirmationRegistry.size())
        assertTrue(CuaConfirmationRegistry.taskIdsSnapshot().isEmpty())
    }
}
