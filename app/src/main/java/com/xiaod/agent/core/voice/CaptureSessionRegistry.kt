package com.xiaod.agent.core.voice

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** 单次采集会话不可变 token：stopped 由控制侧取消置位，finishRequested 由听写收尾置位，finished 由采集线程 CAS 置位。 */
class CaptureSession(val id: Long) {
    val stopped = AtomicBoolean(false)
    val finishRequested = AtomicBoolean(false)
    val finished = AtomicBoolean(false)
}

/**
 * 采集会话 token 注册表（纯 Kotlin，无 Android 依赖）。
 *
 * 解决跨线程竞态：旧会话 A 的 finish 绝不能杀掉新会话 B；
 * 过期 Partial/Final/Error 投递到 Main 时通过 `shouldDeliverToMain` 校验丢弃。
 */
class CaptureSessionRegistry {
    private val nextId = AtomicLong(0L)

    @Volatile
    private var active: CaptureSession? = null

    @Synchronized
    fun start(): CaptureSession {
        active?.stopped?.set(true)
        val session = CaptureSession(nextId.incrementAndGet())
        active = session
        return session
    }

    @Synchronized
    fun stopActive(): CaptureSession? {
        val current = active
        current?.stopped?.set(true)
        return current
    }

    /** 手动听写收尾：置 finishRequested（不置 stopped），以便采集线程刷新尾音并投递 Final。 */
    @Synchronized
    fun requestFinishActive(): CaptureSession? {
        val current = active ?: return null
        if (current.stopped.get() || current.finished.get()) return null
        current.finishRequested.set(true)
        return current
    }

    fun activeSession(): CaptureSession? = active

    /** 后台采集线程 finish 幂等：已 stopped 或已 finish 过返回 false，只对本 token 生效。 */
    fun tryFinish(session: CaptureSession): Boolean {
        if (session.stopped.get()) return false
        return session.finished.compareAndSet(false, true)
    }

    /** 采集循环继续收音判定：仍是当前会话、未 stop、未请求收尾、未 finish。 */
    fun isCollecting(session: CaptureSession): Boolean {
        val current = active
        return current === session &&
            !session.stopped.get() &&
            !session.finishRequested.get() &&
            !session.finished.get()
    }

    /** Main 消费终态回调判定：仍是当前会话且未 stop（故意不检查 finished）。 */
    fun shouldDeliverToMain(session: CaptureSession): Boolean {
        val current = active
        return current === session && !session.stopped.get()
    }

    /** isListening 语义：当前会话既未 stopped 也未 finished。 */
    val isListening: Boolean
        get() {
            val current = active ?: return false
            return !current.stopped.get() && !current.finished.get()
        }

    @Synchronized
    fun clear() {
        active?.stopped?.set(true)
        active = null
    }
}
