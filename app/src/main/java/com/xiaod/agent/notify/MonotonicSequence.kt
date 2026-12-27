package com.xiaod.agent.notify

import java.util.concurrent.atomic.AtomicLong

/**
 * 超级岛/焦点通知 `sequence` 生成器：严格单调递增且并发下不重复。
 * 以当前毫秒时间为下界，同一毫秒内多次取号通过 `max(prev + 1, now)` 保证递增。
 */
class MonotonicSequence(
    initial: Long = System.currentTimeMillis(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val last = AtomicLong(initial)

    fun next(): Long = last.updateAndGet { prev -> maxOf(prev + 1L, now()) }
}
