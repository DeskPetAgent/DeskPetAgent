package com.xiaod.agent.core.cua

/**
 * N-06 整回合 RIL 缓冲。
 *
 * 防半回合脏执行：消费 [RilActionParser.StreamParser] 时，必须把一个模型回合内所有
 * `feed(chunk)` 产出的 actions 与 errors **全量缓冲**，直到 `finish()` 返回且整回合
 * `errors.isEmpty()` 后，才允许把动作列表送入 [CuaRiskGate] 与执行管线。
 *
 * 硬约束：
 * - 只要任意一块 `feed` 或最终 `finish()` 存在任意解析错误（包括未闭合 `«`），
 *   整回合执行计数严格为 0，[CuaTurnResult.actions] 一律为空；
 * - 错误只暴露 **行号 + 错误码**（[CuaTurnError]），严禁回显原始载荷。
 */
class CuaTurnBuffer(
    private val parser: RilActionParser.StreamParser = RilActionParser.StreamParser(),
) {
    private val bufferedActions = ArrayList<RilAction>()
    private val bufferedErrors = ArrayList<CuaTurnError>()
    private var poisoned = false
    private var finished = false

    /** 追加一块流式输出；返回本回合当前是否仍健康（false 即已污染，后续不再产出动作）。 */
    fun feed(chunk: String): Boolean {
        check(!finished) { "turn_already_finished" }
        val result = parser.feed(chunk)
        absorb(result)
        return !poisoned
    }

    /** 结束本回合；只有整回合零错误且动作数严格在 1..3 时才返回可执行动作列表（否则整回合 0 动作拒收）。 */
    fun finish(): CuaTurnResult {
        check(!finished) { "turn_already_finished" }
        finished = true
        absorb(parser.finish())
        // P1-1：单回合动作数严格统一 1..3（0 条或 ≥4 条均判整回合不合法，绝不放行超量连发）。
        if (!poisoned && bufferedActions.size !in MIN_ACTIONS_PER_TURN..MAX_ACTIONS_PER_TURN) {
            poisoned = true
            bufferedErrors.add(
                CuaTurnError(
                    line = maxOf(1, bufferedActions.size),
                    code = ERR_ACTION_COUNT_OUT_OF_RANGE,
                ),
            )
        }
        return if (poisoned) {
            CuaTurnResult(actions = emptyList(), errors = bufferedErrors.toList(), ok = false)
        } else {
            CuaTurnResult(actions = bufferedActions.toList(), errors = emptyList(), ok = true)
        }
    }

    fun reset() {
        parser.reset()
        bufferedActions.clear()
        bufferedErrors.clear()
        poisoned = false
        finished = false
    }

    companion object {
        const val MAX_ACTIONS_PER_TURN = 3
        const val MIN_ACTIONS_PER_TURN = 1
        const val ERR_ACTION_COUNT_OUT_OF_RANGE = "action_count_out_of_1_3"
    }

    private fun absorb(result: RilParseResult) {
        if (result.errors.isNotEmpty()) {
            poisoned = true
            result.errors.forEach { error ->
                // 只保留行号与错误码：解析错误消息可能携带原始载荷片段，一律不外传。
                bufferedErrors.add(CuaTurnError(line = error.line, code = error.code))
            }
        }
        if (!poisoned) {
            bufferedActions.addAll(result.actions)
        }
    }
}

/** 回合级错误：只含行号与错误码，不含任何原始载荷。 */
data class CuaTurnError(
    val line: Int,
    val code: String,
)

data class CuaTurnResult(
    val actions: List<RilAction>,
    val errors: List<CuaTurnError>,
    val ok: Boolean,
) {
    /** 整回合零错误且 `finish()` 之后才允许进入风险门与执行管线。 */
    val executable: Boolean get() = ok && errors.isEmpty()
}
