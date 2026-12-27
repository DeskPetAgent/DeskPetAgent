package com.xiaod.agent.core.state

import com.xiaod.agent.core.model.ConfirmationRequest
import com.xiaod.agent.core.model.ConfirmationStatus
import com.xiaod.agent.core.model.ExecutionLedger
import com.xiaod.agent.core.model.LedgerStatus
import com.xiaod.agent.core.model.StepStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoveryPlanTest {

    @Test
    fun `call_2 never borrows call_1 ledger of the same step`() {
        val ledgers = listOf(
            ledger(id = "L1", actionId = "call_1", stepId = "S2", confirmationId = "cfm-1", startedAt = 100),
        )
        val confirmation = confirmation(id = "cfm-2", actionId = "call_2", stepId = "S2")
        assertNull(RecoveryPlan.selectLedgerForRecovery(ledgers, confirmation, "S2"))
    }

    @Test
    fun `matching action id or legacy blank action id ledger is selected`() {
        val matching = listOf(
            ledger(id = "L1", actionId = "call_1", stepId = "S2", confirmationId = "cfm-1", startedAt = 100),
            ledger(id = "L2", actionId = "call_2", stepId = "S2", confirmationId = "cfm-2", startedAt = 200),
        )
        val confirmation = confirmation(id = "cfm-2", actionId = "call_2", stepId = "S2")
        assertEquals("L2", RecoveryPlan.selectLedgerForRecovery(matching, confirmation, "S2")?.id)

        val legacy = listOf(
            ledger(id = "L-legacy", actionId = "", stepId = "S2", confirmationId = "cfm-x", startedAt = 300),
        )
        assertEquals("L-legacy", RecoveryPlan.selectLedgerForRecovery(legacy, confirmation, "S2")?.id)

        // 无确认归属的遗留场景才允许按 stepId 兜底（取该 step 最新台账）。
        assertEquals("L2", RecoveryPlan.selectLedgerForRecovery(matching, null, "S2")?.id)
    }

    @Test
    fun `terminal shortcut marks unused steps skipped and keeps done`() {
        assertEquals(StepStatus.SKIPPED, RecoveryPlan.terminalStepStatus(StepStatus.PENDING))
        assertEquals(StepStatus.SKIPPED, RecoveryPlan.terminalStepStatus(StepStatus.RUNNING))
        assertEquals(StepStatus.SKIPPED, RecoveryPlan.terminalStepStatus(StepStatus.WAITING_CONFIRMATION))
        assertEquals(StepStatus.DONE, RecoveryPlan.terminalStepStatus(StepStatus.DONE))
        assertEquals(StepStatus.SKIPPED, RecoveryPlan.terminalStepStatus(StepStatus.SKIPPED))
        assertEquals(StepStatus.FAILED, RecoveryPlan.terminalStepStatus(StepStatus.FAILED))
    }

    @Test
    fun `assistant bubble dedupe avoids duplicate restore bubbles`() {
        val reply = "已经把结果整理好并写入待办，你可以随时查看。"
        assertTrue(RecoveryPlan.shouldAppendAssistantBubble(emptyList(), reply))
        assertFalse(RecoveryPlan.shouldAppendAssistantBubble(listOf(reply), reply))
        assertFalse(
            RecoveryPlan.shouldAppendAssistantBubble(
                listOf("任务完成：$reply"),
                reply,
            ),
        )
        assertTrue(RecoveryPlan.shouldAppendAssistantBubble(listOf("其他回复"), reply))
        assertFalse(RecoveryPlan.shouldAppendAssistantBubble(listOf(reply), "   "))
    }

    private fun ledger(
        id: String,
        actionId: String,
        stepId: String,
        confirmationId: String?,
        startedAt: Long,
    ): ExecutionLedger = ExecutionLedger(
        id = id,
        idempotencyKey = "key-$id",
        taskId = "T1",
        stepId = stepId,
        confirmationId = confirmationId,
        actionId = actionId,
        actionType = "DEEPSEEK_SEND_MESSAGE",
        status = LedgerStatus.STARTED,
        startedAt = startedAt,
    )

    private fun confirmation(id: String, actionId: String, stepId: String): ConfirmationRequest =
        ConfirmationRequest(
            id = id,
            taskId = "T1",
            stepId = stepId,
            actionId = actionId,
            title = "确认",
            actionSummary = "向「妈妈」发送「吃过了」",
            detail = "详情",
            status = ConfirmationStatus.PENDING,
            createdAt = 1,
        )
}
