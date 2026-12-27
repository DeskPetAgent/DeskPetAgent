package com.xiaod.agent.core.llm

import com.xiaod.agent.core.model.LedgerStatus
import com.xiaod.agent.core.model.TaskPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepSeekToolDecisionTest {

    @Test
    fun `existing tool result always proceeds regardless of ledger`() {
        LedgerStatus.values().forEach { status ->
            assertEquals(
                LedgerToolAction.ProceedAppendResult,
                DeepSeekToolDecision.classifyLedgerForTool(status, "fp-a", "fp-b", hasToolResult = true),
            )
        }
        assertEquals(
            LedgerToolAction.ProceedAppendResult,
            DeepSeekToolDecision.classifyLedgerForTool(null, "", "", hasToolResult = true),
        )
    }

    @Test
    fun `no ledger requests confirmation`() {
        assertEquals(
            LedgerToolAction.RequestConfirmation,
            DeepSeekToolDecision.classifyLedgerForTool(null, "", "fp", hasToolResult = false),
        )
    }

    @Test
    fun `succeeded ledger with matching or blank fingerprint reuses result and mismatch fails`() {
        assertEquals(
            LedgerToolAction.ProceedAppendResult,
            DeepSeekToolDecision.classifyLedgerForTool(LedgerStatus.SUCCEEDED, "fp", "fp", false),
        )
        assertEquals(
            LedgerToolAction.ProceedAppendResult,
            DeepSeekToolDecision.classifyLedgerForTool(LedgerStatus.SUCCEEDED, "", "fp", false),
        )
        assertEquals(
            LedgerToolAction.FailTask,
            DeepSeekToolDecision.classifyLedgerForTool(LedgerStatus.SUCCEEDED, "fp-old", "fp-new", false),
        )
    }

    @Test
    fun `uncertain ledgers go to review and failed ledger fails without replay`() {
        assertEquals(
            LedgerToolAction.BlockAsUncertainForReview,
            DeepSeekToolDecision.classifyLedgerForTool(LedgerStatus.STARTED, "fp", "fp", false),
        )
        assertEquals(
            LedgerToolAction.BlockAsUncertainForReview,
            DeepSeekToolDecision.classifyLedgerForTool(LedgerStatus.UNKNOWN, "fp", "fp", false),
        )
        assertEquals(
            LedgerToolAction.FailTask,
            DeepSeekToolDecision.classifyLedgerForTool(LedgerStatus.FAILED, "fp", "fp", false),
        )
    }

    @Test
    fun `non terminal task never maps to silent stop across full matrix`() {
        val terminal = listOf(true, false)
        val uncertain = listOf(true, false)
        val failed = listOf(true, false)
        val executed = listOf(true, false)
        val pending = listOf(true, false)
        var nonTerminalCount = 0
        terminal.forEach { isTerminal ->
            uncertain.forEach { u ->
                failed.forEach { f ->
                    executed.forEach { e ->
                        pending.forEach { p ->
                            val disposition = DeepSeekToolDecision.decidePostToolDisposition(
                                taskIsTerminal = isTerminal,
                                isUncertainLedger = u,
                                failed = f,
                                executed = e,
                                hasPendingConfirmation = p,
                            )
                            if (!isTerminal) {
                                nonTerminalCount++
                                assertNotEquals(PostToolDisposition.StopTerminal, disposition)
                                // 未知台账绝不能被映射为抹掉防重的失败。
                                if (u) assertEquals(PostToolDisposition.EnterUncertainVerification, disposition)
                            } else {
                                assertEquals(PostToolDisposition.StopTerminal, disposition)
                            }
                        }
                    }
                }
            }
        }
        assertEquals(16, nonTerminalCount)
    }

    @Test
    fun `only waiting confirmation and interrupted verifying are legal confirm pause phases`() {
        TaskPhase.entries.forEach { phase ->
            val expected = phase == TaskPhase.WAITING_CONFIRMATION ||
                phase == TaskPhase.INTERRUPTED_VERIFYING
            if (expected) {
                assertTrue("phase=$phase should be confirm pause", DeepSeekToolDecision.isConfirmPausePhase(phase))
            } else {
                assertFalse("phase=$phase must not be confirm pause", DeepSeekToolDecision.isConfirmPausePhase(phase))
            }
        }
    }
}
