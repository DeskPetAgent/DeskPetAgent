package com.xiaod.agent.core.llm

import com.xiaod.agent.core.engine.AgentStateMachine
import com.xiaod.agent.core.engine.ConfirmationDecision
import com.xiaod.agent.core.engine.IdempotencyLedgerGate
import com.xiaod.agent.core.model.ActionIdentity
import com.xiaod.agent.core.model.ActionSource
import com.xiaod.agent.core.model.ConfirmationActionType
import com.xiaod.agent.core.model.ConfirmationRequest
import com.xiaod.agent.core.model.ExecutionLedger
import com.xiaod.agent.core.model.LedgerStatus
import com.xiaod.agent.core.model.TaskAction
import com.xiaod.agent.core.model.TaskPhase
import com.xiaod.agent.core.model.TaskRecord
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepSeekToolPolicyTest {

    @Test
    fun `external tool is sensitive and internal tool is automatic`() {
        assertTrue(DeepSeekToolPolicy.isExternal(DeepSeekToolPolicy.EXTERNAL_ACTION))
        assertFalse(DeepSeekToolPolicy.isExternal(DeepSeekToolPolicy.INSPECT_CONTEXT))
        assertTrue(DeepSeekToolPolicy.isInternal(DeepSeekToolPolicy.INSPECT_CONTEXT))
    }

    @Test
    fun `external tool arguments produce a readable confirmation`() {
        val args = JSONObject()
            .put("action", "send_message")
            .put("target", "妈妈")
            .put("content", "今晚回家吃饭")
            .put("reason", "用户要求回复")
        val summary = DeepSeekToolPolicy.confirmationSummary(args)
        val detail = DeepSeekToolPolicy.confirmationDetail(args)

        assertTrue(summary.contains("妈妈"))
        assertTrue(summary.contains("今晚回家吃饭"))
        assertTrue(detail.contains("确认后只会执行一次"))
        assertEquals(ConfirmationActionType.SEND_MESSAGE, DeepSeekToolPolicy.actionType(args))
    }

    @Test
    fun `confirmation can execute once and ledger key blocks replay`() {
        val task = task()
        val fp = ActionIdentity.fingerprint("T1", "call_1", "SEND_MESSAGE", "妈妈", "今晚回家吃饭")
        val confirmation = confirmation().copy(actionId = "call_1", actionFingerprint = fp)
        val gate = IdempotencyLedgerGate()
        val key = DeepSeekToolPolicy.ledgerKey(
            taskId = "T1",
            actionId = "call_1",
            actionFingerprint = fp,
        )

        val decision = AgentStateMachine.decideConfirmation(
            task = task,
            confirmation = confirmation,
            action = TaskAction.CONFIRM,
            ledger = null,
            expectedFingerprint = fp,
            source = ActionSource.IN_APP,
        )
        assertEquals(ConfirmationDecision.ALLOW, decision)
        assertTrue(gate.tryReserve(key))
        assertFalse("同一 actionId 的第二条台账必须被拒绝", gate.tryReserve(key))

        val withLedger = AgentStateMachine.decideConfirmation(
            task = task,
            confirmation = confirmation,
            action = TaskAction.CONFIRM,
            ledger = ledger(),
            expectedFingerprint = fp,
            source = ActionSource.IN_APP,
        )
        assertEquals(ConfirmationDecision.LEDGER_ALREADY_EXISTS, withLedger)
    }

    @Test
    fun `two distinct external calls produce distinct action ids and fingerprints`() {
        val argsA = JSONObject()
            .put("action", "send_message")
            .put("target", "甲")
            .put("content", "A")
            .put("reason", "测试1")
        val argsB = JSONObject()
            .put("action", "send_message")
            .put("target", "乙")
            .put("content", "B")
            .put("reason", "测试2")

        val fpA = DeepSeekToolPolicy.fingerprintForToolCall("T1", "call_a", argsA)
        val fpB = DeepSeekToolPolicy.fingerprintForToolCall("T1", "call_b", argsB)
        val fpModifiedA = DeepSeekToolPolicy.fingerprintForToolCall(
            "T1",
            "call_a",
            JSONObject(argsA.toString()).put("content", "A2"),
        )

        assertFalse(fpA == fpB)
        assertFalse(fpA == fpModifiedA)
        assertFalse(
            DeepSeekToolPolicy.ledgerKey("T1", "call_a", fpA) ==
                DeepSeekToolPolicy.ledgerKey("T1", "call_b", fpB),
        )
    }

    @Test
    fun `provider config fingerprint changes when base url changes`() {
        val first = DeepSeekConfig(apiKey = "sk-same", baseUrl = "https://api.deepseek.com")
        val switched = DeepSeekConfig(apiKey = "sk-same", baseUrl = "https://evil.example.com")
        assertFalse(first.credentialFingerprint == switched.credentialFingerprint)
    }

    @Test
    fun `rejected task cannot replay the external tool`() {
        val rejected = task().copy(
            phase = TaskPhase.REJECTED,
            activeConfirmationId = null,
        )
        val decision = AgentStateMachine.decideConfirmation(
            task = rejected,
            confirmation = confirmation(),
            action = TaskAction.CONFIRM,
            ledger = null,
            source = ActionSource.IN_APP,
        )

        assertFalse(decision == ConfirmationDecision.ALLOW)
        assertEquals(TaskPhase.REJECTED, rejected.phase)
    }

    private fun task() = TaskRecord(
        id = "T1",
        title = "DeepSeek 外部工具",
        prompt = "发消息给妈妈",
        phase = TaskPhase.WAITING_CONFIRMATION,
        progress = 66,
        stepCount = 3,
        completedStepCount = 2,
        activeConfirmationId = "C1",
        createdAt = 1L,
        updatedAt = 1L,
    )

    private fun confirmation() = ConfirmationRequest(
        id = "C1",
        taskId = "T1",
        stepId = "T1-S2",
        actionId = "call_1",
        title = "DeepSeek 请求执行外部动作",
        actionSummary = "向妈妈发送今晚回家吃饭",
        detail = "模型提议",
        actionType = ConfirmationActionType.SEND_MESSAGE,
        actionFingerprint = "fp-default-1",
        createdAt = 1L,
    )

    private fun ledger() = ExecutionLedger(
        id = "L1",
        idempotencyKey = "confirm:C1:T1-S2:SEND_MESSAGE",
        taskId = "T1",
        stepId = "T1-S2",
        confirmationId = "C1",
        actionType = "DEEPSEEK_SEND_MESSAGE",
        status = LedgerStatus.SUCCEEDED,
        startedAt = 1L,
    )
}
