package com.xiaod.agent.core.voice

/**
 * 连续 `AudioRecord.read == 0` 看门狗（纯 Kotlin）。
 * 超过 [maxConsecutiveZeros] 次仍无数据即判定异常，避免 100% CPU 自旋。
 */
class ZeroReadWatchdog(private val maxConsecutiveZeros: Int = 50) {
    var consecutiveZeros: Int = 0
        private set

    /** 返回 true 表示看门狗触发，应退出采集循环走失败退避。 */
    fun onRead(bytes: Int): Boolean {
        if (bytes > 0) {
            consecutiveZeros = 0
            return false
        }
        consecutiveZeros += 1
        return consecutiveZeros > maxConsecutiveZeros
    }

    fun reset() {
        consecutiveZeros = 0
    }
}
