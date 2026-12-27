package com.xiaod.agent.core.cua

/**
 * CUA 生命周期硬停状态机（纯 Kotlin，可 JVM 单测）。
 *
 * 触发源：XiaoDAccessibilityService 的 `onUnbind` / `onInterrupt`、系统 `Intent.ACTION_SCREEN_OFF`
 * 广播、用户点击急停、任务取消。
 *
 * 硬停必须做到零残留、零泄露：
 * - 立即取消活跃 CUA 协程循环；
 * - 清空 RIL 缓冲与待执行队列；
 * - 调用 [CuaGuideRenderer.clearImmediately]（幂等、线程安全）移除落点高亮，杜绝 WindowLeaked；
 * - 安全收口运行状态，**不得遗留卡死的 RUNNING_BACKGROUND**。
 */
class CuaLifecycleGuard(
    private val guide: CuaGuideRenderer,
    private val turnBuffer: CuaTurnBuffer,
    private val loopCanceller: () -> Unit,
) {
    enum class Trigger(val label: String) {
        ON_UNBIND("无障碍服务解绑"),
        ON_INTERRUPT("无障碍服务被打断"),
        SCREEN_OFF("系统息屏"),
        EMERGENCY_STOP("用户急停"),
        TASK_CANCELLED("任务取消"),
    }

    data class HardStopReport(
        val trigger: Trigger,
        val loopCancelled: Boolean,
        val clearedPendingCount: Int,
        val guideCleared: Boolean,
        val runningAfter: Boolean,
    )

    private val lock = Any()
    private val pendingQueue = ArrayList<RilAction>()

    @Volatile
    var running: Boolean = false
        private set

    fun start() = synchronized(lock) {
        running = true
    }

    fun enqueue(action: RilAction) = synchronized(lock) {
        pendingQueue.add(action)
    }

    fun pendingCount(): Int = synchronized(lock) { pendingQueue.size }

    /** 幂等且线程安全：重复触发安全收口，不会重复取消或抛异常。 */
    fun hardStop(trigger: Trigger): HardStopReport {
        val cleared: Int
        val shouldCancel: Boolean
        synchronized(lock) {
            cleared = pendingQueue.size
            pendingQueue.clear()
            turnBuffer.reset()
            shouldCancel = running
            running = false
        }
        if (shouldCancel) {
            loopCanceller()
        }
        guide.clearImmediately()
        return HardStopReport(
            trigger = trigger,
            loopCancelled = shouldCancel,
            clearedPendingCount = cleared,
            guideCleared = true,
            runningAfter = false,
        )
    }
}
