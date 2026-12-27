package com.xiaod.agent.core.engine

import com.xiaod.agent.core.model.ActionIdentity
import com.xiaod.agent.core.model.ActionSource
import com.xiaod.agent.core.model.ConfirmationActionType
import com.xiaod.agent.core.model.ConfirmationRequest
import com.xiaod.agent.core.model.ConfirmationStatus
import com.xiaod.agent.core.model.ExecutionLedger
import com.xiaod.agent.core.model.LedgerStatus
import com.xiaod.agent.core.model.StepStatus
import com.xiaod.agent.core.model.TaskAction
import com.xiaod.agent.core.model.TaskPhase
import com.xiaod.agent.core.model.TaskRecord
import com.xiaod.agent.core.model.TaskStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Step 2 的幂等 / 旧确认 / 取消不重放 / 中断核对纯逻辑单测。
 * 生产环境还有 Room 的唯一索引与 mutex 双重兜底。
 */
class AgentStateMachineTest {

    @Test
    fun `old confirmation is invalid after task switch`() {
        val newTask = task(id = "T2", activeConfirmationId = "C1")
        val oldConfirmation = confirmation(taskId = "T1")

        val decision = AgentStateMachine.decideConfirmation(
            task = newTask,
            confirmation = oldConfirmation,
            action = TaskAction.CONFIRM,
            ledger = null,
            source = ActionSource.IN_APP,
        )

        assertEquals(ConfirmationDecision.TASK_MISMATCH, decision)
    }

    @Test
    fun `confirmation is invalid after task cancelled`() {
        val cancelled = task(phase = TaskPhase.CANCELLED)
        val decision = AgentStateMachine.decideConfirmation(
            task = cancelled,
            confirmation = confirmation(),
            action = TaskAction.CONFIRM,
            ledger = null,
            source = ActionSource.IN_APP,
        )

        assertEquals(ConfirmationDecision.WRONG_PHASE, decision)
    }

    @Test
    fun `duplicate click on a resolved confirmation is rejected`() {
        val resolved = confirmation(status = ConfirmationStatus.CONFIRMED)
        val decision = AgentStateMachine.decideConfirmation(
            task = task(),
            confirmation = resolved,
            action = TaskAction.CONFIRM,
            ledger = ledger(LedgerStatus.SUCCEEDED),
            source = ActionSource.IN_APP,
        )

        assertEquals(ConfirmationDecision.ALREADY_RESOLVED, decision)
    }

    @Test
    fun `ledger conflict blocks a second execution`() {
        val gate = IdempotencyLedgerGate()
        assertTrue(gate.tryReserve("confirm:C1:S3:SEND_MESSAGE"))
        assertFalse(gate.tryReserve("confirm:C1:S3:SEND_MESSAGE"))

        val startedDecision = AgentStateMachine.decideConfirmation(
            task = task(),
            confirmation = confirmation(),
            action = TaskAction.CONFIRM,
            ledger = ledger(LedgerStatus.STARTED),
            source = ActionSource.IN_APP,
        )
        assertEquals(ConfirmationDecision.UNCERTAIN_LEDGER_BLOCKED, startedDecision)

        val succeededDecision = AgentStateMachine.decideConfirmation(
            task = task(),
            confirmation = confirmation(),
            action = TaskAction.CONFIRM,
            ledger = ledger(LedgerStatus.SUCCEEDED),
            source = ActionSource.IN_APP,
        )
        assertEquals(ConfirmationDecision.LEDGER_ALREADY_EXISTS, succeededDecision)
    }

    @Test
    fun `changed action target or content breaks fingerprint binding`() {
        val fpOriginal = ActionIdentity.fingerprint("T1", "T1-S4", "SEND_MESSAGE", "妈妈", "吃过了")
        val fpChangedBody = ActionIdentity.fingerprint("T1", "T1-S4", "SEND_MESSAGE", "妈妈", "不吃了")
        val conf = confirmation().copy(
            actionId = "T1-S4",
            actionTarget = "妈妈",
            actionContent = "吃过了",
            actionFingerprint = fpOriginal,
        )

        val mismatchDecision = AgentStateMachine.decideConfirmation(
            task = task(),
            confirmation = conf,
            action = TaskAction.CONFIRM,
            ledger = null,
            expectedFingerprint = fpChangedBody,
            source = ActionSource.IN_APP,
        )
        assertEquals(ConfirmationDecision.ACTION_FINGERPRINT_MISMATCH, mismatchDecision)

        val blankExpectedDecision = AgentStateMachine.decideConfirmation(
            task = task(),
            confirmation = conf,
            action = TaskAction.CONFIRM,
            ledger = null,
            expectedFingerprint = "",
            source = ActionSource.IN_APP,
        )
        assertEquals(ConfirmationDecision.ACTION_FINGERPRINT_MISMATCH, blankExpectedDecision)

        val blankConfFpDecision = AgentStateMachine.decideConfirmation(
            task = task(),
            confirmation = conf.copy(actionFingerprint = ""),
            action = TaskAction.CONFIRM,
            ledger = null,
            expectedFingerprint = fpOriginal,
            source = ActionSource.IN_APP,
        )
        assertEquals(ConfirmationDecision.ACTION_FINGERPRINT_MISMATCH, blankConfFpDecision)
    }

    @Test
    fun `reconfirmation after uncertain crash still blocks plain confirm`() {
        val actionId = "ACT-MUM-1"
        val recoveryConf = confirmation(id = "C2").copy(
            actionId = actionId,
            uncertainRecovery = true,
        )
        val priorStartedLedger = ledger(LedgerStatus.STARTED).copy(
            actionId = actionId,
            confirmationId = "C1",
        )

        val decision = AgentStateMachine.decideConfirmation(
            task = task(activeConfirmationId = "C2"),
            confirmation = recoveryConf,
            action = TaskAction.CONFIRM,
            ledger = priorStartedLedger,
            source = ActionSource.IN_APP,
        )
        assertEquals(ConfirmationDecision.UNCERTAIN_LEDGER_BLOCKED, decision)
    }

    @Test
    fun `reject and cancel map to safe terminal phases`() {
        assertEquals(TaskPhase.REJECTED, AgentStateMachine.phaseAfter(TaskAction.REJECT))
        assertEquals(TaskPhase.CANCELLED, AgentStateMachine.phaseAfter(TaskAction.CANCEL))
        assertEquals(TaskPhase.RUNNING_BACKGROUND, AgentStateMachine.phaseAfter(TaskAction.CONFIRM))
    }

    @Test
    fun `unknown started ledger requires re-confirmation and never auto resumes`() {
        val decision = InterruptionVerifier.verify(
            task = task(phase = TaskPhase.RUNNING_BACKGROUND),
            steps = listOf(externalStep()),
            activeConfirmation = null,
            ledger = ledger(LedgerStatus.STARTED),
        )

        assertTrue(decision is RecoveryDecision.RequireReconfirmation)
        val reconfirm = decision as RecoveryDecision.RequireReconfirmation
        assertTrue(reconfirm.reason.contains("二次确认"))
        assertTrue(reconfirm.reason.contains("不会自动重放"))
    }

    @Test
    fun `succeeded ledger resumes safely after interruption`() {
        val decision = InterruptionVerifier.verify(
            task = task(phase = TaskPhase.RUNNING_BACKGROUND),
            steps = listOf(externalStep()),
            activeConfirmation = null,
            ledger = ledger(LedgerStatus.SUCCEEDED),
        )

        assertTrue(decision is RecoveryDecision.Resume)
    }

    @Test
    fun `waiting confirmation without ledger is kept for the user`() {
        val decision = InterruptionVerifier.verify(
            task = task(phase = TaskPhase.WAITING_CONFIRMATION),
            steps = listOf(externalStep(status = StepStatus.WAITING_CONFIRMATION)),
            activeConfirmation = confirmation(),
            ledger = null,
        )

        assertTrue(decision is RecoveryDecision.KeepWaiting)
    }

    @Test
    fun `interrupted task with pending confirmation keeps waiting`() {
        val decision = InterruptionVerifier.verify(
            task = task(phase = TaskPhase.INTERRUPTED_VERIFYING),
            steps = listOf(externalStep(status = StepStatus.WAITING_CONFIRMATION)),
            activeConfirmation = confirmation(),
            ledger = null,
        )

        assertTrue(decision is RecoveryDecision.KeepWaiting)
    }

    @Test
    fun `waiting external step without confirmation requires reconfirmation`() {
        val decision = InterruptionVerifier.verify(
            task = task(phase = TaskPhase.INTERRUPTED_VERIFYING),
            steps = listOf(externalStep(status = StepStatus.WAITING_CONFIRMATION)),
            activeConfirmation = null,
            ledger = null,
        )

        assertTrue(decision is RecoveryDecision.RequireReconfirmation)
    }

    @Test
    fun `running task without external ledger resumes`() {
        val decision = InterruptionVerifier.verify(
            task = task(phase = TaskPhase.RUNNING_BACKGROUND),
            steps = listOf(externalStep()),
            activeConfirmation = null,
            ledger = null,
        )

        assertTrue(decision is RecoveryDecision.Resume)
    }

    @Test
    fun `failed ledger stops the task`() {
        val decision = InterruptionVerifier.verify(
            task = task(phase = TaskPhase.RUNNING_BACKGROUND),
            steps = listOf(externalStep()),
            activeConfirmation = null,
            ledger = ledger(LedgerStatus.FAILED),
        )

        assertTrue(decision is RecoveryDecision.Fail)
    }

    @Test
    fun `voice source is unconditionally forbidden from confirming`() {
        val conf = confirmation().let {
            it.copy(
                actionFingerprint = ActionIdentity.fingerprint(
                    taskId = it.taskId,
                    actionId = it.resolvedActionId,
                    actionType = it.actionType.name,
                    target = it.actionTarget,
                    content = it.actionContent,
                ),
            )
        }
        val voiceDecision = AgentStateMachine.decideConfirmation(
            task = task(),
            confirmation = conf,
            action = TaskAction.CONFIRM,
            ledger = null,
            expectedFingerprint = conf.actionFingerprint,
            source = ActionSource.VOICE,
        )
        assertEquals(ConfirmationDecision.VOICE_CONFIRM_FORBIDDEN, voiceDecision)

        for (manualSource in listOf(
            ActionSource.IN_APP,
            ActionSource.NOTIFICATION,
            ActionSource.ISLAND,
            ActionSource.DIALOG_RECOVERY,
        )) {
            assertEquals(
                ConfirmationDecision.ALLOW,
                AgentStateMachine.decideConfirmation(
                    task = task(),
                    confirmation = conf,
                    action = TaskAction.CONFIRM,
                    ledger = null,
                    expectedFingerprint = conf.actionFingerprint,
                    source = manualSource,
                ),
            )
        }

        assertEquals(
            ConfirmationDecision.ALLOW,
            AgentStateMachine.decideConfirmation(
                task = task(),
                confirmation = conf,
                action = TaskAction.REJECT,
                ledger = null,
                expectedFingerprint = conf.actionFingerprint,
                source = ActionSource.VOICE,
            ),
        )
    }

    @Test
    fun `uncertain recovery and legacy fingerprint confirm are blocked even without ledger`() {
        val legacyConf = confirmation().copy(actionFingerprint = "legacy:abc123")
        val legacyDecision = AgentStateMachine.decideConfirmation(
            task = task(),
            confirmation = legacyConf,
            action = TaskAction.CONFIRM,
            ledger = null,
            expectedFingerprint = "legacy:abc123",
            source = ActionSource.IN_APP,
        )
        assertEquals(ConfirmationDecision.UNCERTAIN_LEDGER_BLOCKED, legacyDecision)

        val uncertainNoLedger = confirmation().copy(uncertainRecovery = true)
        val uncertainDecision = AgentStateMachine.decideConfirmation(
            task = task(),
            confirmation = uncertainNoLedger,
            action = TaskAction.CONFIRM,
            ledger = null,
            expectedFingerprint = "whatever",
            source = ActionSource.IN_APP,
        )
        assertEquals(ConfirmationDecision.UNCERTAIN_LEDGER_BLOCKED, uncertainDecision)

        // REJECT / CANCEL 永不拦截。
        assertEquals(
            ConfirmationDecision.ALLOW,
            AgentStateMachine.decideConfirmation(
                task = task(),
                confirmation = uncertainNoLedger,
                action = TaskAction.REJECT,
                ledger = null,
                source = ActionSource.IN_APP,
            ),
        )
        assertEquals(
            ConfirmationDecision.ALLOW,
            AgentStateMachine.decideConfirmation(
                task = task(),
                confirmation = legacyConf,
                action = TaskAction.CANCEL,
                ledger = null,
                source = ActionSource.IN_APP,
            ),
        )

        // 语音 CONFIRM 仍最优先拒绝。
        assertEquals(
            ConfirmationDecision.VOICE_CONFIRM_FORBIDDEN,
            AgentStateMachine.decideConfirmation(
                task = task(),
                confirmation = uncertainNoLedger,
                action = TaskAction.CONFIRM,
                ledger = null,
                source = ActionSource.VOICE,
            ),
        )
    }

    @Test
    fun `terminal task needs no recovery`() {
        val decision = InterruptionVerifier.verify(
            task = task(phase = TaskPhase.COMPLETED),
            steps = emptyList(),
            activeConfirmation = null,
            ledger = null,
        )

        assertEquals(RecoveryDecision.NoTask, decision)
    }

    private fun task(
        id: String = "T1",
        phase: TaskPhase = TaskPhase.WAITING_CONFIRMATION,
        activeConfirmationId: String? = "C1",
    ) = TaskRecord(
        id = id,
        title = "测试任务",
        prompt = "测试",
        phase = phase,
        progress = 60,
        stepCount = 5,
        completedStepCount = 3,
        headline = "测试",
        detail = "测试",
        activeConfirmationId = activeConfirmationId,
        createdAt = 1_000L,
        updatedAt = 1_000L,
    )

    private fun confirmation(
        id: String = "C1",
        taskId: String = "T1",
        status: ConfirmationStatus = ConfirmationStatus.PENDING,
    ) = ConfirmationRequest(
        id = id,
        taskId = taskId,
        stepId = "T1-S4",
        title = "外部动作",
        actionSummary = "打开微信发送消息",
        detail = "发送给妈妈",
        actionType = ConfirmationActionType.SEND_MESSAGE,
        status = status,
        createdAt = 1_000L,
    )

    private fun externalStep(
        status: StepStatus = StepStatus.RUNNING,
    ) = TaskStep(
        id = "T1-S4",
        taskId = "T1",
        index = 3,
        title = "执行外部动作",
        detail = "打开微信发送消息",
        status = status,
        externalAction = true,
        actionSummary = "打开微信发送消息",
        actionDetail = "发送给妈妈",
        actionType = ConfirmationActionType.SEND_MESSAGE,
    )

    private fun ledger(status: LedgerStatus) = ExecutionLedger(
        id = "L1",
        idempotencyKey = "confirm:C1:T1-S4:SEND_MESSAGE",
        taskId = "T1",
        stepId = "T1-S4",
        confirmationId = "C1",
        actionType = "SEND_MESSAGE",
        status = status,
        summary = null,
        startedAt = 1_000L,
    )
}
