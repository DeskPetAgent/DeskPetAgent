package com.xiaod.agent.core.data

import com.xiaod.agent.core.model.ConfirmationStatus
import com.xiaod.agent.core.model.LedgerStatus
import com.xiaod.agent.core.model.TaskPhase
import org.junit.Assert.assertEquals
import org.junit.Test

class MappersTest {

    @Test
    fun `unknown confirmation status falls back to expired`() {
        val entity = ConfirmationEntity(
            id = "C1",
            taskId = "T1",
            stepId = null,
            title = "外部动作",
            actionSummary = "摘要",
            detail = "详情",
            actionType = "SEND_MESSAGE",
            status = "UNKNOWN_X",
            createdAt = 1L,
            resolvedAt = null,
            supersededBy = null,
        )
        assertEquals(ConfirmationStatus.EXPIRED, entity.toDomain().status)
        assertEquals(ConfirmationStatus.PENDING, entity.copy(status = "PENDING").toDomain().status)
        assertEquals(ConfirmationStatus.CONFIRMED, entity.copy(status = "CONFIRMED").toDomain().status)
    }

    @Test
    fun `unknown ledger status falls back to unknown`() {
        val entity = ExecutionLedgerEntity(
            id = "L1",
            idempotencyKey = "key",
            taskId = "T1",
            stepId = null,
            confirmationId = null,
            actionType = "SEND_MESSAGE",
            status = "BOGUS",
            summary = null,
            startedAt = 1L,
            finishedAt = null,
        )
        assertEquals(LedgerStatus.UNKNOWN, entity.toDomain().status)
        assertEquals(LedgerStatus.UNKNOWN, parseLedgerStatus("BOGUS"))
        assertEquals(LedgerStatus.SUCCEEDED, parseLedgerStatus("SUCCEEDED"))
    }

    @Test
    fun `unknown task phase fails closed to failed`() {
        assertEquals(TaskPhase.FAILED, parseTaskPhaseOrFailed("NOPE"))
        assertEquals(TaskPhase.COMPLETED, parseTaskPhaseOrFailed("COMPLETED"))
    }
}
