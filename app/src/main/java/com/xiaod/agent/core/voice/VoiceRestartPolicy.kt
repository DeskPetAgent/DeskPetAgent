package com.xiaod.agent.core.voice

/**
 * 语音识别启动/收音失败退避策略（纯 Kotlin）。
 *
 * 退避序列 420ms → 1s → 2s → 4s 封顶；连续失败达到 [maxFailures] 次仍无 Ready/有效 PCM
 * 则返回 null，调用方转入非 OFF 的停止/受限提示态，杜绝 420ms 死循环。
 */
class VoiceRestartPolicy(
    private val maxFailures: Int = 5,
    private val delaysMs: List<Long> = listOf(420L, 1_000L, 2_000L, 4_000L),
) {
    var failCount: Int = 0
        private set

    val isExhausted: Boolean get() = failCount >= maxFailures

    /** 记录一次失败；返回下一次重试延迟（毫秒），耗尽时返回 null。 */
    fun onFailure(): Long? {
        failCount += 1
        if (failCount >= maxFailures) return null
        return delaysMs[(failCount - 1).coerceAtMost(delaysMs.lastIndex)]
    }

    /** 收到引擎 Ready 或读到有效非零 PCM 后清零。 */
    fun onReadyOrValidPcm() {
        failCount = 0
    }
}
