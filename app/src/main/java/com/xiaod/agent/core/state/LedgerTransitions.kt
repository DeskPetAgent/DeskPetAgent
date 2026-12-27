package com.xiaod.agent.core.state

import com.xiaod.agent.core.model.LedgerStatus

/**
 * 台账状态单调迁移规则：终态 SUCCEEDED / FAILED 不可被迟到写覆盖，
 * 进行中（STARTED / UNKNOWN）可以推进到任意终态或保持 UNKNOWN。
 */
fun LedgerStatus.canTransitionTo(target: LedgerStatus): Boolean = when (this) {
    LedgerStatus.STARTED, LedgerStatus.UNKNOWN ->
        target == LedgerStatus.STARTED ||
            target == LedgerStatus.UNKNOWN ||
            target == LedgerStatus.SUCCEEDED ||
            target == LedgerStatus.FAILED

    LedgerStatus.SUCCEEDED, LedgerStatus.FAILED -> false
}
