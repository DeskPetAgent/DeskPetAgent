package com.xiaod.agent.core.cua

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Skydive 阶段 C 新增 JVM 测试类 1：200ms 高速画面流环形槽并发/零泄漏压测、TTL 600ms fail-closed、
 * 清帧代际栅栏、Android 14–17 MediaProjection 平台契约状态机、摄入节流与运行句柄注册表 CAS。
 */
class CuaMediaProjectionStreamTest {

    private class BoxedFrame(val id: Int)

    /** 按自增 ID 精确统计每个对象被释放的次数，任何泄漏(0次)或双重释放(>=2次)都会失败。 */
    private class ReleaseTracker {
        private val nextId = AtomicInteger(0)
        private val counts = java.util.concurrent.atomic.AtomicIntegerArray(MAX_TRACKED_FRAMES)

        val onRelease: (BoxedFrame) -> Unit = { frame ->
            counts.incrementAndGet(frame.id)
        }

        fun newFrame(): BoxedFrame {
            val id = nextId.incrementAndGet()
            require(id < MAX_TRACKED_FRAMES) { "test tracker capacity exceeded" }
            return BoxedFrame(id)
        }

        val createdCount: Int get() = nextId.get()

        fun assertEveryCreatedReleasedExactlyOnce() {
            val total = createdCount
            for (id in 1..total) {
                val c = counts.get(id)
                assertEquals("帧 id=$id 释放次数必须为 1（0=泄漏，>1=双重释放）", 1, c)
            }
        }

        fun countOf(id: Int): Int = counts.get(id)
    }

    private fun newSlot(
        tracker: ReleaseTracker,
        clock: () -> Long,
    ): StreamFrameRingSlot<BoxedFrame> = StreamFrameRingSlot(tracker.onRelease, clock)

    @Test
    fun `ring slot retains only latest frame and recycles replaced frames once`() {
        val tracker = ReleaseTracker()
        var now = 10_000L
        val slot = newSlot(tracker, { now })
        val f1 = tracker.newFrame()
        val f2 = tracker.newFrame()
        val f3 = tracker.newFrame()

        assertTrue(slot.offer(f1, now, dHash = 11L))
        now += 10L
        assertTrue(slot.offer(f2, now, dHash = 12L))
        assertEquals("旧帧被新帧替换后必须立即释放一次", 1, tracker.countOf(f1.id))
        assertEquals(0, tracker.countOf(f2.id))

        // 持有 f2 租约期间新帧 f3 到达：读者租约内的 f2 不会被回收（无 use-after-recycle），close 租约后立即释放。
        val lease = slot.acquireLatest()
        assertNotNull(lease)
        assertEquals(f2.id, lease!!.value.id)
        now += 10L
        assertTrue(slot.offer(f3, now, dHash = 13L))
        assertEquals("读者仍持租约时旧帧不得提前 recycle", 0, tracker.countOf(f2.id))
        lease.close()
        lease.close() // 幂等 close 不得二次释放。
        assertEquals(1, tracker.countOf(f2.id))

        val lease3 = slot.acquireLatest()
        assertEquals(f3.id, lease3!!.value.id)
        lease3.close()
        slot.clear()
        assertFalse(slot.hasBufferedFrame())
        assertEquals(1, tracker.countOf(f3.id))
        tracker.assertEveryCreatedReleasedExactlyOnce()
    }

    @Test
    fun `ring slot TTL 600ms and negative clock skew fail closed and evict stale frame`() {
        val tracker = ReleaseTracker()
        var now = 50_000L
        val slot = newSlot(tracker, { now })
        val f1 = tracker.newFrame()
        assertTrue(slot.offer(f1, capturedAtElapsedMs = 50_000L, dHash = 1L))

        // 边界 age == 600ms 仍属新鲜。
        now = 50_600L
        assertTrue(CuaStreamPolicy.isStreamFrameFresh(50_000L, 50_600L))
        val atBoundary = slot.acquireLatest()
        assertNotNull("TTL=600ms 边界仍应可取", atBoundary)
        atBoundary!!.close()

        // age = 601ms 超过 TTL → 拒发且顺手驱逐释放槽内旧帧。
        now = 50_601L
        assertFalse(CuaStreamPolicy.isStreamFrameFresh(50_000L, 50_601L))
        assertNull(slot.acquireLatest())
        assertFalse("过期帧被 fail-closed 拒绝后不应继续滞留槽内", slot.hasBufferedFrame())
        assertEquals(1, tracker.countOf(f1.id))

        // 时钟倒退（age < 0）同样 fail-closed 拒发。
        val future = tracker.newFrame()
        assertTrue(slot.offer(future, capturedAtElapsedMs = now + 50L, dHash = 2L))
        assertNull("时钟偏移负 age 帧严禁发出", slot.acquireLatest())
        assertEquals(1, tracker.countOf(future.id))
        tracker.assertEveryCreatedReleasedExactlyOnce()
    }

    @Test
    fun `clear and expectedGeneration fence block pre-clear in-flight frames from re-entering slot`() {
        val tracker = ReleaseTracker()
        val now = 20_000L
        val slot = newSlot(tracker, { now })
        val epochBefore = slot.currentGeneration
        val oldFrame = tracker.newFrame()

        // 模拟 clear 前已在复制像素但在 clear 之后才完成 offer 的在途帧。
        slot.clear()
        assertFalse(slot.isGenerationCurrent(epochBefore))
        assertFalse(slot.offer(oldFrame, now, dHash = 1L, expectedGeneration = epochBefore))
        assertFalse("clear 完成后清帧前旧像素严禁重新入槽", slot.hasBufferedFrame())
        assertEquals(1, tracker.countOf(oldFrame.id))

        // clear 之后的新一代次新帧正常接收。
        val epochAfter = slot.currentGeneration
        assertTrue(epochAfter > epochBefore)
        val freshFrame = tracker.newFrame()
        assertTrue(slot.offer(freshFrame, now, dHash = 2L, expectedGeneration = epochAfter))
        assertTrue(slot.isGenerationCurrent(epochAfter))
        slot.clear()
        tracker.assertEveryCreatedReleasedExactlyOnce()
    }

    @Test
    fun `concurrent 3 threads 100k write read and clear ops release every frame exactly once with zero leak`() {
        val tracker = ReleaseTracker()
        val slot = newSlot(tracker) { 10_000L }
        val ops = 100_000
        val startGun = CountDownLatch(1)
        // P3-24：子线程断言/异常统一收集到 AtomicReference，在主线程 rethrow，绝不裸抛在子线程被 JUnit 漏掉。
        val workerFailure = AtomicReference<Throwable?>(null)

        val writer = Thread({
            try {
                startGun.await()
                repeat(ops) {
                    val frame = tracker.newFrame()
                    slot.offer(frame, capturedAtElapsedMs = 10_000L, dHash = it.toLong())
                }
            } catch (t: Throwable) {
                workerFailure.compareAndSet(null, t)
            }
        }, "stream-stress-writer")

        val reader = Thread({
            try {
                startGun.await()
                repeat(ops) {
                    val lease = slot.acquireLatest()
                    if (lease != null) {
                        // 读取像素标识模拟短暂处理窗口，与并发写/清帧充分交错。
                        val idCopy = lease.value.id
                        assertTrue(idCopy > 0)
                        lease.close()
                    }
                }
            } catch (t: Throwable) {
                workerFailure.compareAndSet(null, t)
            }
        }, "stream-stress-reader")

        val clearer = Thread({
            try {
                startGun.await()
                repeat(ops) { i ->
                    if (i % 5 == 0) {
                        slot.clear()
                    } else {
                        slot.acquireLatest()?.close()
                    }
                }
            } catch (t: Throwable) {
                workerFailure.compareAndSet(null, t)
            }
        }, "stream-stress-clearer")

        writer.start()
        reader.start()
        clearer.start()
        startGun.countDown()

        writer.join(20_000L)
        reader.join(20_000L)
        clearer.join(20_000L)
        assertFalse("压测线程不得死锁超时", writer.isAlive || reader.isAlive || clearer.isAlive)
        workerFailure.get()?.let { throw AssertionError("并发压测子线程异常", it) }

        slot.close()
        slot.close() // 重复 close 幂等，不得二次释放。
        slot.clear() // close 后 clear 同样无操作。
        assertTrue(slot.isClosed())
        assertFalse(slot.hasBufferedFrame())

        // 槽关闭后迟到的 offer 立即拒收并恰好释放一次。
        val late = tracker.newFrame()
        assertFalse(slot.offer(late, capturedAtElapsedMs = 10_000L, dHash = 0L))
        assertEquals(1, tracker.countOf(late.id))

        // 10 万次写入 + 10 万次读取 + 10 万次混合清帧/读取后，每个创建过的对象释放计数精确为 1。
        tracker.assertEveryCreatedReleasedExactlyOnce()
    }

    @Test
    fun `concurrent close racing with writers and readers leaks nothing and never double recycles`() {
        val tracker = ReleaseTracker()
        val slot = newSlot(tracker) { 30_000L }
        val startGun = CountDownLatch(1)
        val closeTriggered = CountDownLatch(1)
        val firstWrite = CountDownLatch(1)
        // R3 P3-20：第二条并发压测同样把子线程异常统一收集到主线程 rethrow，避免 writer 提前死亡时 reader 空转到超时、堆栈失真。
        val workerFailure = AtomicReference<Throwable?>(null)

        val writer1 = Thread({
            try {
                startGun.await()
                repeat(50_000) {
                    slot.offer(tracker.newFrame(), capturedAtElapsedMs = 30_000L, dHash = 1L)
                    if (it == 0) firstWrite.countDown()
                }
            } catch (t: Throwable) {
                workerFailure.compareAndSet(null, t)
            } finally {
                closeTriggered.countDown()
            }
        }, "race-writer-1")

        val writer2 = Thread({
            try {
                startGun.await()
                repeat(50_000) {
                    slot.offer(tracker.newFrame(), capturedAtElapsedMs = 30_000L, dHash = 2L)
                    if (it == 0) firstWrite.countDown()
                }
            } catch (t: Throwable) {
                workerFailure.compareAndSet(null, t)
            } finally {
                closeTriggered.countDown()
            }
        }, "race-writer-2")

        val reader = Thread({
            try {
                startGun.await()
                while (closeTriggered.count > 0L) {
                    slot.acquireLatest()?.let { lease ->
                        lease.value.id
                        lease.close()
                    }
                }
            } catch (t: Throwable) {
                workerFailure.compareAndSet(null, t)
            }
        }, "race-reader")

        writer1.start()
        writer2.start()
        reader.start()
        startGun.countDown()
        // R3 P3-20：用首写闩锁替代固定 2ms 睡眠对齐碰撞窗口（至多等 5s 防异常线程导致主线程空等）。
        firstWrite.await(5, TimeUnit.SECONDS)
        slot.close() // 模拟用户急停/会话终止与在途并发写读正面碰撞。

        writer1.join(20_000L)
        writer2.join(20_000L)
        reader.join(20_000L)
        assertFalse(writer1.isAlive || writer2.isAlive || reader.isAlive)
        workerFailure.get()?.let { throw AssertionError("close 碰撞压测子线程异常", it) }

        assertEquals(100_000, tracker.createdCount)
        tracker.assertEveryCreatedReleasedExactlyOnce()
    }

    @Test
    fun `session guard enforces foreground before projection single token and callback before virtual display`() {
        val guard = ScreenVisionStreamSessionGuard()
        assertFalse(guard.canDeliverFrames())

        // 未完成前台化就调用 getMediaProjection / 提前注册回调或创建虚拟显示：全部拒绝。
        assertFalse("FGS 前台化之前严禁调用 getMediaProjection", guard.consumeTokenForProjection())
        assertFalse(guard.onCallbackRegistered())
        assertFalse(guard.onVirtualDisplayReady())

        assertTrue(guard.onForegroundEntered())
        assertFalse("重复进入前台状态推进非法", guard.onForegroundEntered())

        // 消费令牌后仍未注册回调时，严禁创建 VirtualDisplay。
        assertTrue(guard.consumeTokenForProjection())
        assertFalse("单次令牌严禁第二次调用 getMediaProjection", guard.consumeTokenForProjection())
        assertFalse("registerCallback 之前严禁 createVirtualDisplay", guard.onVirtualDisplayReady())

        assertTrue(guard.onCallbackRegistered())
        assertFalse("令牌消费后重入回调注册阶段应拒绝非法倒退", guard.consumeTokenForProjection())
        assertTrue(guard.onVirtualDisplayReady())
        assertTrue(guard.canDeliverFrames())

        // onCapturedContentVisibilityChanged(false) 立即暂停投递，true 恢复。
        assertTrue(guard.onContentVisibilityChanged(false))
        assertFalse(guard.canDeliverFrames())
        assertEquals(ScreenVisionStreamSessionGuard.State.PAUSED_CONTENT_HIDDEN, guard.currentState())
        assertTrue(guard.onContentVisibilityChanged(true))
        assertTrue(guard.canDeliverFrames())

        // onStop / 终态不可逆。
        assertTrue(guard.stop())
        assertFalse(guard.stop())
        assertTrue(guard.isTerminalStopped())
        assertFalse(guard.canDeliverFrames())
        assertFalse(guard.onContentVisibilityChanged(true))
        assertFalse(guard.onForegroundEntered())
        assertFalse(guard.consumeTokenForProjection())
    }

    @Test
    fun `intake throttle drops sub-interval frames and clamps interval to 100 to 1000`() {
        assertTrue(CuaStreamPolicy.shouldAcceptStreamFrameAt(nowElapsedMs = 1_000L, lastAcceptedElapsedMs = null, intervalMs = 200L))
        assertFalse("199ms 到达的中间帧应丢弃", CuaStreamPolicy.shouldAcceptStreamFrameAt(1_199L, 1_000L, 200L))
        assertTrue("满 200ms 应接收", CuaStreamPolicy.shouldAcceptStreamFrameAt(1_200L, 1_000L, 200L))

        // 恶意过小值 10ms 钳制到 100ms；恶意超大值 99999ms 钳制到 1000ms。
        assertFalse(CuaStreamPolicy.shouldAcceptStreamFrameAt(1_099L, 1_000L, 10L))
        assertTrue(CuaStreamPolicy.shouldAcceptStreamFrameAt(1_100L, 1_000L, 10L))
        assertFalse(CuaStreamPolicy.shouldAcceptStreamFrameAt(1_999L, 1_000L, 99_999L))
        assertTrue(CuaStreamPolicy.shouldAcceptStreamFrameAt(2_000L, 1_000L, 99_999L))
    }

    @Test
    fun `runtime registry cold start standby CAS unregister protects newer service instance`() {
        // 测试前清干净状态（如果前面测试残留）。
        VisionStreamRuntimeRegistry.stopStreamAndReleaseProjection("测试前置清理")

        class FakeHandle : CuaStreamRuntimeHandle {
            val clearedCount = AtomicInteger(0)
            val stoppedCount = AtomicInteger(0)
            override fun isStreamSessionActive(): Boolean = true
            override fun latestStreamFrameMeta(): StreamFrameMeta = StreamFrameMeta(100L, 42L, 1L)
            override fun clearStreamFramesNow(reason: String) {
                clearedCount.incrementAndGet()
            }
            override fun stopStreamAndReleaseProjection(reason: String) {
                stoppedCount.incrementAndGet()
            }
        }

        val h1 = FakeHandle()
        val h2 = FakeHandle()
        try {
            VisionStreamRuntimeRegistry.registerActive(h1, intervalMs = 200L, message = "h1 running")
            assertTrue(VisionStreamRuntimeRegistry.isStreamActive())
            assertTrue(VisionStreamRuntimeRegistry.uiStatus.value.running)
            assertTrue("registerActive 时会话状态应为 sessionActive=true", VisionStreamRuntimeRegistry.uiStatus.value.sessionActive)

            // 新实例 h2 接管注册后，旧实例 h1 迟到注销不得误清 h2。
            VisionStreamRuntimeRegistry.registerActive(h2, intervalMs = 200L, message = "h2 running")
            VisionStreamRuntimeRegistry.unregister(h1, "old instance late onDestroy")
            assertTrue("旧实例迟到注销不得误杀新实例", VisionStreamRuntimeRegistry.isStreamActive())
            assertEquals(h2, VisionStreamRuntimeRegistry.activeHandleOrNull())
            assertEquals(0, h1.stoppedCount.get())

            VisionStreamRuntimeRegistry.clearStreamFramesNow("急停清帧测试")
            assertEquals(1, h2.clearedCount.get())

            VisionStreamRuntimeRegistry.stopStreamAndReleaseProjection("用户停止")
            assertFalse(VisionStreamRuntimeRegistry.isStreamActive())
            assertFalse(VisionStreamRuntimeRegistry.uiStatus.value.running)
            assertFalse("停流释放后会话状态应为 sessionActive=false", VisionStreamRuntimeRegistry.uiStatus.value.sessionActive)
            assertEquals(1, h2.stoppedCount.get())
            assertNull(VisionStreamRuntimeRegistry.latestStreamFrameMeta())
        } finally {
            VisionStreamRuntimeRegistry.unregister(h2, "cleanup")
            VisionStreamRuntimeRegistry.stopStreamAndReleaseProjection("测试收尾清理")
        }
    }

    @Test
    fun `slot and lease toString never expose pixel payload`() {
        val secretMarker = "SECRET_PIXEL_PATTERN_998877"
        val slot = StreamFrameRingSlot<String>({ }, { 1_000L })
        slot.offer(secretMarker, 1_000L, dHash = 7L)
        assertFalse(slot.toString().contains(secretMarker))
        val lease = slot.acquireLatest()
        assertNotNull(lease)
        assertFalse(lease.toString().contains(secretMarker))
        lease?.close()
        slot.close()
    }

    private companion object {
        const val MAX_TRACKED_FRAMES = 300_000
    }
}
