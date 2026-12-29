package com.xiaod.agent.core.cua

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Skydive 阶段 C 高速画面流纯 Kotlin 核心（本文件刻意零 `android.*` 导入，100% 可 JVM 单测与压测）。
 *
 * 包含：
 * - 最新 1 帧原子所有权槽 + 引用计数租约（零泄漏、零双重释放、读者无 use-after-recycle）+ 清帧代际栅栏；
 * - MediaProjection 平台硬契约启动状态机（先 FGS 后 getMediaProjection、单次令牌、先 registerCallback 后 createVirtualDisplay）；
 * - 帧间隔节流、600ms TTL 新鲜度、全屏 vs 单应用共享几何解析、帧时间戳与无障碍窗口事件同步校验；
 * - 端侧 <1ms dHash 采样与动作后 dHash 驱动稳定等待判定；
 * - 双通道 `CompositeVisionFrameProvider` 与进程级运行句柄注册表（支持 UI 状态流、急停/切配置毫秒级清帧与停服）。
 */

/** 高速流帧元数据（只含单调时间戳 / dHash / 单调序号 / 最近画面变化时间，绝不含像素或位图引用）。 */
data class StreamFrameMeta(
    val capturedAtElapsedMs: Long,
    val dHash: Long,
    val frameSeq: Long,
    val lastVisualChangeAtElapsedMs: Long = capturedAtElapsedMs,
)

internal class RefCountedStreamResource<T>(
    val value: T,
    private val onDestroy: (T) -> Unit,
) {
    private val refs = java.util.concurrent.atomic.AtomicInteger(1)

    fun retain(): Boolean {
        while (true) {
            val current = refs.get()
            if (current <= 0) return false
            if (refs.compareAndSet(current, current + 1)) return true
        }
    }

    fun release() {
        while (true) {
            val current = refs.get()
            if (current <= 0) return
            if (refs.compareAndSet(current, current - 1)) {
                if (current == 1) onDestroy(value)
                return
            }
        }
    }
}

/** 最新帧读取租约：使用期间底层帧保证不被 recycle；用完必须 `close()`（幂等）。 */
class StreamFrameLease<T> internal constructor(
    private val resource: RefCountedStreamResource<T>,
    val meta: StreamFrameMeta,
    val generation: Long,
) {
    private val closed = AtomicBoolean(false)

    val value: T get() = resource.value

    fun close() {
        if (closed.compareAndSet(false, true)) {
            resource.release()
        }
    }

    override fun toString(): String = "StreamFrameLease(capturedAt=${meta.capturedAtElapsedMs}, " +
        "dHash=${meta.dHash}, seq=${meta.frameSeq}, closed=${closed.get()})"
}

/**
 * 最新 1 帧原子所有权槽（容量 1 的环形最新槽，Zero-Leak / Zero-Disk）。
 *
 * 并发契约（代次与缓冲引用收进**同一不可变 SlotState**，由单个 `AtomicReference` 一次 CAS 原子切换）：
 * - 任何读/写看到的 `(entry, generation, closed)` 三元组永远是同一时刻的一致快照，绝无两个独立原子变量之间的撕裂窗口；
 * - `offer` 写入新帧时原子替换旧帧并立即释放槽对旧帧的引用；若读者正持有旧帧租约，则旧帧推迟到读者 `close()` 后释放；
 * - 槽 `closed == true` 后，所有迟到 `offer` 的帧立即在 `offer` 内释放并返回 false；
 * - `clear()`（保留开放状态）与 `close()` 都在同一个 SlotState 内推进 `generation`，clear 前取出的租约可通过
 *   [isGenerationCurrent] 100% 识别为清帧前代次并丢弃；
 * - `onRelease` 对每个被槽接管过的资源**恰好执行一次**（引用计数严格归零一次）。
 */
class StreamFrameRingSlot<T>(
    private val onRelease: (T) -> Unit,
    private val clockMs: () -> Long,
) {
    private class SlotEntry<T>(
        val resource: RefCountedStreamResource<T>,
        val meta: StreamFrameMeta,
    )

    private class SlotState<T>(
        val entry: SlotEntry<T>?,
        val generation: Long,
        val closed: Boolean,
    )

    private val stateRef = AtomicReference(SlotState<T>(entry = null, generation = 0L, closed = false))
    private val seqCounter = AtomicLong(0L)

    /**
     * 写入新帧。若传入 [expectedGeneration]（通常在复制像素前读取的 [currentGeneration]），
     * 则当槽在复制期间经历过 `clear()`/`close()` 时在同一状态快照内拒收并立即释放本帧。
     * 返回值 false 表示槽已释放本帧，调用方严禁再次释放。
     */
    fun offer(
        value: T,
        capturedAtElapsedMs: Long,
        dHash: Long,
        expectedGeneration: Long? = null,
        lastVisualChangeAtElapsedMs: Long = capturedAtElapsedMs,
    ): Boolean {
        val resource = RefCountedStreamResource(value, onRelease)
        while (true) {
            val current = stateRef.get()
            if (current.closed || (expectedGeneration != null && current.generation != expectedGeneration)) {
                resource.release()
                return false
            }
            val meta = StreamFrameMeta(
                capturedAtElapsedMs = capturedAtElapsedMs,
                dHash = dHash,
                frameSeq = seqCounter.incrementAndGet(),
                lastVisualChangeAtElapsedMs = lastVisualChangeAtElapsedMs,
            )
            val next = SlotState(SlotEntry(resource, meta), current.generation, closed = false)
            if (stateRef.compareAndSet(current, next)) {
                current.entry?.resource?.release()
                return true
            }
        }
    }

    /**
     * 获取最新且新鲜（age ∈ [0, maxAgeMs]）的帧租约；无帧或过期或竞争超限返回 null（fail-closed）。
     * `retain` 之后以引用相等 `nowState === current` 原子复核同一不可变快照（代次与槽内容不可能撕裂）。
     */
    fun acquireLatest(maxAgeMs: Long = CuaVisionStreamTuning.MAX_FRAME_TTL_MS): StreamFrameLease<T>? {
        val ttl = maxAgeMs.coerceAtLeast(0L)
        repeat(MAX_ACQUIRE_ATTEMPTS) {
            val current = stateRef.get()
            if (current.closed) return null
            val entry = current.entry ?: return null
            val age = clockMs() - entry.meta.capturedAtElapsedMs
            if (age < 0L || age > ttl) {
                // 过期帧顺手从槽中驱逐（同时推进代次），CAS 失败说明已有更新状态则重试读最新状态。
                val evicted = SlotState<T>(entry = null, generation = current.generation + 1L, closed = false)
                if (stateRef.compareAndSet(current, evicted)) {
                    entry.resource.release()
                    return null
                }
                return@repeat
            }
            if (!entry.resource.retain()) return@repeat
            val stillFresh = (clockMs() - entry.meta.capturedAtElapsedMs) in 0L..ttl
            if (stateRef.get() === current && stillFresh) {
                return StreamFrameLease(entry.resource, entry.meta, current.generation)
            }
            entry.resource.release()
        }
        return null
    }

    /** 只读最新鲜帧元数据（用于本机 dHash 状态读取，不持有也不触碰位图对象）。 */
    fun snapshotMeta(maxAgeMs: Long = CuaVisionStreamTuning.MAX_FRAME_TTL_MS): StreamFrameMeta? {
        val ttl = maxAgeMs.coerceAtLeast(0L)
        val current = stateRef.get()
        val entry = current.entry ?: return null
        val age = clockMs() - entry.meta.capturedAtElapsedMs
        return if (age in 0L..ttl) entry.meta else null
    }

    /** 当前清帧代次（单次原子读）。 */
    val currentGeneration: Long get() = stateRef.get().generation

    /** 单次原子读取同一 SlotState 同时判断 closed 与 generation。 */
    fun isGenerationCurrent(generation: Long): Boolean {
        val s = stateRef.get()
        return !s.closed && s.generation == generation
    }

    fun isClosed(): Boolean = stateRef.get().closed

    /** 槽内是否仍驻留帧（clear 返回后立即可断言毫秒级清空）。 */
    fun hasBufferedFrame(): Boolean = stateRef.get().entry != null

    /** 毫秒级清空缓冲并保持开放（代次在同一个 SlotState 内递增）。 */
    fun clear() {
        while (true) {
            val current = stateRef.get()
            if (current.closed) return
            val next = SlotState<T>(entry = null, generation = current.generation + 1L, closed = false)
            if (stateRef.compareAndSet(current, next)) {
                current.entry?.resource?.release()
                return
            }
        }
    }

    /** 终态关闭槽：清空并永久拒收后续帧。幂等。 */
    fun close() {
        while (true) {
            val current = stateRef.get()
            if (current.closed) return
            val next = SlotState<T>(entry = null, generation = current.generation + 1L, closed = true)
            if (stateRef.compareAndSet(current, next)) {
                current.entry?.resource?.release()
                return
            }
        }
    }

    override fun toString(): String = "StreamFrameRingSlot(closed=${isClosed()}, buffered=${hasBufferedFrame()})"

    private companion object {
        const val MAX_ACQUIRE_ATTEMPTS = 16
    }
}

// ---------------------------------------------------------------------------
// MediaProjection 平台硬契约启动/运行状态机（纯 Kotlin）
// ---------------------------------------------------------------------------

/**
 * Android 14–17 MediaProjection 状态机门卫：
 * - 必须先 [onForegroundEntered]（服务已完成 mediaProjection FGS `startForeground`）才能 [consumeTokenForProjection]；
 * - [consumeTokenForProjection] 原子单次推进，任何第二次 `getMediaProjection` 企图都会被拒绝（返回 false）；
 * - 必须先 [onCallbackRegistered] 才能 [onVirtualDisplayReady]（确保 `registerCallback` 先于 `createVirtualDisplay`）；
 * - `onCapturedContentVisibilityChanged(false)` 切入暂停态且 [canDeliverFrames] 立即为 false；
 * - [stop] 为不可逆终态，进入后任何状态推进均拒绝。
 */
class ScreenVisionStreamSessionGuard {
    enum class State {
        CREATED,
        FOREGROUND_ENTERED,
        PROJECTION_ACQUIRED,
        CALLBACK_REGISTERED,
        RUNNING,
        PAUSED_CONTENT_HIDDEN,
        STOPPED,
    }

    private val lock = Any()
    private var state: State = State.CREATED
    private var earlyResize: Pair<Int, Int>? = null

    fun currentState(): State = synchronized(lock) { state }

    fun onForegroundEntered(): Boolean = synchronized(lock) {
        if (state == State.CREATED) {
            state = State.FOREGROUND_ENTERED
            true
        } else {
            false
        }
    }

    fun consumeTokenForProjection(): Boolean = synchronized(lock) {
        if (state == State.FOREGROUND_ENTERED) {
            state = State.PROJECTION_ACQUIRED
            true
        } else {
            false
        }
    }

    fun onCallbackRegistered(): Boolean = synchronized(lock) {
        if (state == State.PROJECTION_ACQUIRED) {
            state = State.CALLBACK_REGISTERED
            true
        } else {
            false
        }
    }

    /** 创建显示时 Binder 可能已通知首个尺寸。记录本会话最后一次通知，显示就绪前不启动防抖计时。 */
    internal fun deferInitialResize(width: Int, height: Int): Boolean = synchronized(lock) {
        when (state) {
            State.RUNNING, State.PAUSED_CONTENT_HIDDEN -> false
            State.STOPPED -> true
            else -> {
                earlyResize = width to height
                true
            }
        }
    }

    internal fun takeInitialResize(): Pair<Int, Int>? = synchronized(lock) {
        if (state != State.RUNNING && state != State.PAUSED_CONTENT_HIDDEN) return null
        earlyResize.also { earlyResize = null }
    }

    fun onVirtualDisplayReady(): Boolean = synchronized(lock) {
        if (state == State.CALLBACK_REGISTERED) {
            state = State.RUNNING
            true
        } else {
            false
        }
    }

    /** 旋转/尺寸变化原子重建 VirtualDisplay+ImageReader 完成后恢复可投递态（若处于 RUNNING 或 PAUSED 均记录）。 */
    fun onResizeRebuildCompleted(): Boolean = synchronized(lock) {
        when (state) {
            State.RUNNING -> true
            State.PAUSED_CONTENT_HIDDEN -> false
            else -> false
        }
    }

    fun onContentVisibilityChanged(isVisible: Boolean): Boolean = synchronized(lock) {
        when {
            !isVisible && state == State.RUNNING -> {
                state = State.PAUSED_CONTENT_HIDDEN
                true
            }
            isVisible && state == State.PAUSED_CONTENT_HIDDEN -> {
                state = State.RUNNING
                true
            }
            state == State.RUNNING || state == State.PAUSED_CONTENT_HIDDEN -> true
            else -> false
        }
    }

    fun canDeliverFrames(): Boolean = synchronized(lock) { state == State.RUNNING }

    fun isTerminalStopped(): Boolean = synchronized(lock) { state == State.STOPPED }

    fun stop(): Boolean = synchronized(lock) {
        if (state == State.STOPPED) {
            false
        } else {
            earlyResize = null
            state = State.STOPPED
            true
        }
    }
}

// ---------------------------------------------------------------------------
// 纯策略：节流、新鲜度 TTL、几何解析、时间戳同步、dHash 采样与稳定等待
// ---------------------------------------------------------------------------

object CuaStreamPolicy {
    const val STREAM_FRAME_TTL_MS = CuaVisionStreamTuning.MAX_FRAME_TTL_MS

    /** 硬件侧接收节流：距上次接收不足 intervalMs（钳制 100..1000ms）的中间帧立即丢弃并 `image.close()`。 */
    fun shouldAcceptStreamFrameAt(
        nowElapsedMs: Long,
        lastAcceptedElapsedMs: Long?,
        intervalMs: Long,
    ): Boolean {
        val interval = CuaVisionStreamTuning.clampIntervalMs(intervalMs)
        if (lastAcceptedElapsedMs == null) return true
        val delta = nowElapsedMs - lastAcceptedElapsedMs
        return delta in interval..Long.MAX_VALUE
    }

    /** 最大新鲜度 TTL=600ms 判定：age ∈ [0, 600] 为新鲜，超时或时钟倒退一律 fail-closed。 */
    fun isStreamFrameFresh(
        capturedAtElapsedMs: Long,
        nowElapsedMs: Long,
        ttlMs: Long = STREAM_FRAME_TTL_MS,
    ): Boolean = (nowElapsedMs - capturedAtElapsedMs) in 0L..ttlMs.coerceAtLeast(0L)

    /**
     * 帧像素时间戳与无障碍窗口事件时间戳同步核验：
     * - 提取与脱敏前后窗口事件时间戳未变化（`eventTsBefore == eventTsAfter`，防截后处理期页面滚动）；
     * - 窗口最近事件时间戳不晚于本帧采集时间（树状态不比图像新，避免「旧像素 + 新坐标」错位）；
     * - 时间戳非负且单调合法。
     */
    fun isStreamFrameTreeSynchronized(
        capturedAtElapsedMs: Long,
        lastWindowEventElapsedMs: Long,
        eventTsBefore: Long,
        eventTsAfter: Long,
    ): Boolean {
        if (capturedAtElapsedMs < 0L || lastWindowEventElapsedMs < 0L) return false
        if (eventTsBefore != eventTsAfter) return false
        return lastWindowEventElapsedMs <= capturedAtElapsedMs
    }

    /** 高速流采集上下文所需的最新无障碍树快照（纯 Kotlin 数据）。 */
    data class StreamTreeContext(
        val plan: AndroidSecureMask.MaskPlan,
        val truncated: Boolean,
        val lastWindowEventElapsedMs: Long,
        val targetWindowBounds: IntBounds?,
        val screenWidth: Int,
        val screenHeight: Int,
        val foregroundPackage: String,
    )

    enum class ShareMode { FULL_SCREEN, SINGLE_APP_WINDOW }

    data class CaptureBoundsResolution(
        val captureBounds: IntBounds?,
        val shareMode: ShareMode,
        val error: String? = null,
    )

    /**
     * 单应用共享 vs 整屏共享几何解析（纯函数）：
     * - 注意：[bitmapWidth] / [bitmapHeight] 为**未降采样的原始捕获帧像素尺寸**（即 ImageReader 原始帧位图宽高），
     *   与 [isCaptureGeometryConsistent] 比较窗口屏幕像素 bounds 的语义一致；降采样在后续 `processSoftwareBitmap` 进行；
     * - `captureBounds` 表示「本原始帧描绘的是全屏哪个区域」，使 `ScreenToBitmapTransform` 涂黑与视觉坐标回映射统一准确；
     * - 几何一致性复用 [isCaptureGeometryConsistent]（纵横比 ≤2% 且原始帧与窗口线性差 ≤16px 硬上限），超差一律 fail-closed 返回 null；
     * - `transform.valid` 另保证 `captureBounds` 完整落在 `[0, screenWidth]×[0, screenHeight]` 内。
     */
    fun resolveStreamCaptureBounds(
        bitmapWidth: Int,
        bitmapHeight: Int,
        screenWidth: Int,
        screenHeight: Int,
        targetWindowBounds: IntBounds?,
    ): CaptureBoundsResolution {
        if (bitmapWidth <= 0 || bitmapHeight <= 0 || screenWidth <= 0 || screenHeight <= 0) {
            return CaptureBoundsResolution(null, ShareMode.FULL_SCREEN, "stream_size_invalid")
        }
        val fullBounds = IntBounds(0, 0, screenWidth, screenHeight)
        val fullMatches = isCaptureGeometryConsistent(bitmapWidth, bitmapHeight, screenWidth, screenHeight)
        val wb = targetWindowBounds?.takeIf { b ->
            !b.isEmpty &&
                b.left >= 0 &&
                b.top >= 0 &&
                b.right.toLong() <= screenWidth.toLong() &&
                b.bottom.toLong() <= screenHeight.toLong()
        }

        return if (wb != null && isCaptureGeometryConsistent(bitmapWidth, bitmapHeight, wb.width, wb.height)) {
            val windowBounds = wb
            val windowIsFullScreen =
                sameCaptureBounds(windowBounds, fullBounds, tolerancePx = MAX_LINEAR_GEOMETRY_TOLERANCE_PX)
            if (fullMatches && windowIsFullScreen) {
                CaptureBoundsResolution(fullBounds, ShareMode.FULL_SCREEN)
            } else {
                CaptureBoundsResolution(windowBounds, ShareMode.SINGLE_APP_WINDOW)
            }
        } else if (fullMatches) {
            // Bitmap 确认为整屏构图（目标窗非全屏时可能用户选择了整屏共享）：按全屏 bounds 精确映射。
            CaptureBoundsResolution(fullBounds, ShareMode.FULL_SCREEN)
        } else {
            CaptureBoundsResolution(null, ShareMode.FULL_SCREEN, "bitmap_window_size_mismatch")
        }
    }

    /**
     * 高速流专用快速 dHash（64-bit）：每格取 2×2 微均值，全帧仅读 256 个像素点（远低于 1ms 预算），
     * 位布局复用 [VisionFrameHash.fromGrayGrid]，与既有 8×8 dHash 汉明距离语义一致。
     */
    fun computeFastDHash(width: Int, height: Int, pixelAt: (Int, Int) -> Int): Long {
        require(width > 0 && height > 0) { "invalid_dimensions" }
        val gridSize = VisionFrameHash.GRID_SIZE
        val grid = Array(gridSize) { IntArray(gridSize) }
        val gridL = gridSize.toLong()
        val widthL = width.toLong()
        val heightL = height.toLong()
        for (row in 0 until gridSize) {
            val yStart = ((row.toLong() * heightL) / gridL).toInt()
            val yEnd = maxOf(yStart + 1, (((row + 1).toLong() * heightL) / gridL).toInt()).coerceAtMost(height)
            for (col in 0 until gridSize) {
                val xStart = ((col.toLong() * widthL) / gridL).toInt()
                val xEnd = maxOf(xStart + 1, (((col + 1).toLong() * widthL) / gridL).toInt()).coerceAtMost(width)
                // 每格固定取 4 个代表像素（2×2 点位），全图恒为 256 次采样、零内层数组分配，严格控制在 1ms 预算内。
                val spanX = xEnd - xStart
                val spanY = yEnd - yStart
                val x1 = (xStart + spanX / 4).coerceIn(0, width - 1)
                val x2 = (xStart + (3 * spanX) / 4).coerceIn(0, width - 1)
                val y1 = (yStart + spanY / 4).coerceIn(0, height - 1)
                val y2 = (yStart + (3 * spanY) / 4).coerceIn(0, height - 1)
                val p11 = pixelAt(x1, y1)
                val p12 = pixelAt(x2, y1)
                val p21 = pixelAt(x1, y2)
                val p22 = pixelAt(x2, y2)
                val graySum = luminanceOf(p11) + luminanceOf(p12) + luminanceOf(p21) + luminanceOf(p22)
                grid[row][col] = (graySum / 4L).toInt()
            }
        }
        return VisionFrameHash.fromGrayGrid(grid)
    }

    private fun luminanceOf(pixel: Int): Long {
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        return (r * 299L + g * 587L + b * 114L) / 1000L
    }
}

/** 动作后高速流 dHash 驱动稳定等待策略（每 100ms 轮询、变化后连续 150ms 无抖动即放行、兜底上限 ≤1200ms）。 */
object StreamDHashStabilityPolicy {
    const val POLL_INTERVAL_MS = 100L
    const val QUIET_AFTER_CHANGE_MS = 150L
    const val MAX_WAIT_MS = 1_200L
    const val MIN_WAIT_MS = 100L

    data class WaitState(
        val lastSeenHash: Long? = null,
        val lastChangeAtElapsedMs: Long = 0L,
    )

    data class Decision(
        val release: Boolean,
        val nextState: WaitState,
    )

    /**
     * 单次轮询纯决策：
     * - 到达上限 `min(maxWaitMs, 1200ms)` 必放行（超时兜底绝不超过 1200ms）；
     * - 尚无新鲜帧（`latestMeta == null`）时只继续等待，不提前放行；
     * - 帧相对基线已发生变化且自最近一次 dHash 抖动起已静默 ≥ [quietWindowMs]（150ms）时提前放行。
     */
    fun evaluate(
        startElapsedMs: Long,
        nowElapsedMs: Long,
        baselineHash: Long?,
        state: WaitState,
        latestMeta: StreamFrameMeta?,
        quietWindowMs: Long = QUIET_AFTER_CHANGE_MS,
        maxWaitMs: Long = MAX_WAIT_MS,
    ): Decision {
        val elapsed = (nowElapsedMs - startElapsedMs).coerceAtLeast(0L)
        val cappedMaxWait = maxWaitMs.coerceIn(MIN_WAIT_MS, MAX_WAIT_MS)
        if (elapsed >= cappedMaxWait) {
            val lastH = latestMeta?.dHash ?: state.lastSeenHash
            return Decision(true, WaitState(lastH, state.lastChangeAtElapsedMs))
        }
        if (latestMeta == null) {
            return Decision(false, state)
        }
        val h = latestMeta.dHash
        val changedNow = state.lastSeenHash == null || state.lastSeenHash != h
        val lastChangeAt = if (changedNow) nowElapsedMs else state.lastChangeAtElapsedMs
        val nextState = WaitState(lastSeenHash = h, lastChangeAtElapsedMs = lastChangeAt)
        val changedFromBaseline = baselineHash != null && h != baselineHash
        val quietFor = (nowElapsedMs - lastChangeAt).coerceAtLeast(0L)
        val quietEnough = quietWindowMs <= 0L || quietFor >= quietWindowMs
        val release = changedFromBaseline && elapsed >= MIN_WAIT_MS && quietEnough
        return Decision(release, nextState)
    }
}

// ---------------------------------------------------------------------------
// 双通道 Provider 与进程级运行句柄注册表
// ---------------------------------------------------------------------------

/** 暴露高速流实时状态与清帧/停服能力的可组合接口（编排器按 `is` 检测，非高速流实现 0 行为变化）。 */
interface StreamAwareVisionProvider {
    fun isStreamActiveNow(config: CuaVisionConfig): Boolean
    fun latestStreamMeta(): StreamFrameMeta?
    fun clearStreamFramesNow(reason: String)
    fun stopStreamSession(reason: String)

    /** 显式急停入口：停流并同步作废此次急停前已签发的待领取授权令牌（默认回落 [stopStreamSession]）。 */
    fun emergencyStopStreamSession(reason: String) {
        stopStreamSession(reason)
    }
}

/**
 * 双通道视觉协调 Provider（落实主理人/安全复核裁定）：
 * - **高速 MediaProjection 画面流只做本机 200ms dHash 变化检测与稳定等待**（整屏含输入法/悬浮横幅/分屏另一侧，
 *   无法用单窗口无障碍树完整涂黑，故整屏投屏像素**绝不外发给视觉模型**）；
 * - **真正外发给视觉模型的图像一律来自 [accessibilityProvider]**（`XiaoDAccessibilityService` 目标窗口级
 *   `takeScreenshotOfWindow`：可验证窗口归属 + OS FLAG_SECURE=6 回调 + 同帧 `freshPlan` 双重脱敏 + 350ms 节流）；
 * - **隐私阻断**：当用户拒绝录屏授权、主动停止画面流或系统 `onStop()` 收回共享后，
 *   [VisionStreamRuntimeRegistry.isImageEgressBlockedByUser] 为 true 时**两个图像 Provider 都不调用**，
 *   直接返回 `Unavailable("image_egress_blocked_by_user")` 让编排器走纯文本树（0 截图外发），绝不「换个 API 继续截屏外发」；
 * - 窗口通道命中 `SecureWindowBlocked` 时原样上交触发 R2 停机交还真人；`CancellationException` 原样透传。
 */
class CompositeVisionFrameProvider(
    private val accessibilityProvider: CuaVisionFrameProvider,
    private val channelSelector: () -> CuaVisionCaptureChannel,
    private val streamActiveChecker: () -> Boolean = { VisionStreamRuntimeRegistry.isStreamActive() },
    private val onTrace: (String) -> Unit = {},
) : CuaVisionFrameProvider, StreamAwareVisionProvider {

    @Volatile
    var lastCaptureChannel: CuaVisionCaptureChannel = CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW
        private set

    /** 最近一次本地高速流最新 dHash（供本地诊断观测，不参与外发）。 */
    @Volatile
    var lastLocalStreamDHash: Long? = null
        private set

    private val streamTraceEmitted = AtomicBoolean(false)
    private val revokeTraceEmitted = AtomicBoolean(false)

    override suspend fun captureSanitizedFrame(
        plan: AndroidSecureMask.MaskPlan,
        expectedPackageName: String,
    ): VisionCaptureResult {
        // 1) 隐私阻断最高优先：拒绝录屏授权 / 用户停止共享 / 系统 onStop 后，严禁悄悄改用无障碍截屏继续外发。
        if (VisionStreamRuntimeRegistry.isImageEgressBlockedByUser()) {
            lastCaptureChannel = CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW
            if (revokeTraceEmitted.compareAndSet(false, true)) {
                runCatching { onTrace("屏幕共享已被拒绝或停止：隐私阻断生效中，本回合不做任何截图外发，仅使用纯无障碍文本树") }
            }
            return VisionCaptureResult.Unavailable("image_egress_blocked_by_user")
        }

        val channel = runCatching { channelSelector() }
            .getOrDefault(CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW)
        val streamActive = channel == CuaVisionCaptureChannel.MEDIA_PROJECTION_STREAM &&
            runCatching { streamActiveChecker() }.getOrDefault(false)
        if (streamActive) {
            revokeTraceEmitted.set(false)
            lastLocalStreamDHash = VisionStreamRuntimeRegistry.latestStreamFrameMeta()?.dHash
            if (streamTraceEmitted.compareAndSet(false, true)) {
                runCatching {
                    onTrace("高速画面流在本机做 200ms dHash 变化检测；外发视觉图仍只取可验证归属的目标窗口帧（无障碍 350ms 通道）")
                }
            }
        } else {
            streamTraceEmitted.set(false)
        }

        // 2) 外发模型图像唯一出口：可验证目标窗口归属的无障碍窗口截屏（含完整 precheck、同帧 freshPlan、全黑/遮罩闸门）。
        val outcome = try {
            accessibilityProvider.captureSanitizedFrame(plan, expectedPackageName)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            VisionCaptureResult.Unavailable("accessibility_capture_exception:${e.javaClass.simpleName}")
        }
        lastCaptureChannel = CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW
        // P2-1 在途 TOCTOU 出口复核：若窗口截屏在途期间用户拒绝/停止共享置了隐私阻断锁，立即弃帧（绝不返回 Ready）。
        if (outcome is VisionCaptureResult.Ready && VisionStreamRuntimeRegistry.isImageEgressBlockedByUser()) {
            return VisionCaptureResult.Unavailable("image_egress_blocked_by_user")
        }
        return when (outcome) {
            is VisionCaptureResult.Ready -> outcome.copy(
                sourceChannel = CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW,
            )
            is VisionCaptureResult.SecureWindowBlocked -> outcome
            is VisionCaptureResult.Unavailable -> outcome
        }
    }

    override fun isStreamActiveNow(config: CuaVisionConfig): Boolean =
        isStreamActiveNow(enabled = config.enabled, channel = config.captureChannel)

    /** 轻量轮询重载：只读开关与通道枚举，不触发 `AppPreferences.cuaVisionConfig()` 的 Keystore AES 解密（P3-17）。 */
    fun isStreamActiveNow(enabled: Boolean, channel: CuaVisionCaptureChannel): Boolean =
        enabled &&
            channel == CuaVisionCaptureChannel.MEDIA_PROJECTION_STREAM &&
            !VisionStreamRuntimeRegistry.isImageEgressBlockedByUser() &&
            runCatching { streamActiveChecker() }.getOrDefault(false)

    override fun latestStreamMeta(): StreamFrameMeta? = VisionStreamRuntimeRegistry.latestStreamFrameMeta()

    override fun clearStreamFramesNow(reason: String) {
        VisionStreamRuntimeRegistry.clearStreamFramesNow(reason)
    }

    override fun stopStreamSession(reason: String) {
        VisionStreamRuntimeRegistry.stopStreamAndReleaseProjection(reason)
    }

    override fun emergencyStopStreamSession(reason: String) {
        VisionStreamRuntimeRegistry.emergencyStopStreamAndRevokePendingTokens(reason)
    }
}

/** 高速流进程内运行句柄（由 `ScreenVisionStreamService` 在 RUNNING 时注册，销毁时仅自身注销）。 */
interface CuaStreamRuntimeHandle {
    fun isStreamSessionActive(): Boolean
    fun latestStreamFrameMeta(): StreamFrameMeta?
    fun clearStreamFramesNow(reason: String)
    fun stopStreamAndReleaseProjection(reason: String)
}

/**
 * R2 P2-2 跨会话 MediaProjection 回调身份门卫（纯 Kotlin，无 android 依赖，可 JVM 直接测试）：
 * 每个会话创建独立的 `MediaProjection.Callback` 闭包实例，捕获本局 `callbackGuard` 与 `callbackProjection`；
 * 只有当前服务字段中的 guard 与 projection 仍与回调捕获对象严格引用相等（`===`）、服务未销毁且当前 guard 未 STOPPED 时才处理。
 * 重授权重启后旧会话排在队列里的迟到 `onStop` / `onCapturedContentResize` / 可见性回调一律忽略，
 * 绝不误停刚重授权的新流或误置隐私阻断。
 */
object StreamCallbackIdentityGuard {
    fun shouldIgnore(
        destroyed: Boolean,
        currentGuard: Any,
        callbackGuard: Any,
        currentProjection: Any?,
        callbackProjection: Any?,
        currentGuardStopped: Boolean,
    ): Boolean =
        destroyed || currentGuard !== callbackGuard || currentProjection !== callbackProjection || currentGuardStopped
}

/**
 * R3 P2-5：跨线程停服释放闭包的对象归属调度（纯 Kotlin，可 JVM 单测）。
 *
 * [detachAndSchedule] 在 [lock] 内**同步**摘出旧会话快照（源槽位立即清空），随后把「只释放该快照」的闭包投递给 [post]；
 * 闭包只捕获 [release] 与快照，绝不回读共享槽位——因此旧释放闭包即使排在新会话重授权之后才执行，也只会关旧对象、碰不到新会话。
 * 返回是否摘到旧对象（false 表示槽位原本为空，无需投递）。
 */
object DeferredReleaseScheduler {
    fun <T : Any> detachAndSchedule(
        lock: Any,
        detach: () -> T?,
        release: (T) -> Unit,
        onCurrentThread: Boolean,
        post: ((() -> Unit) -> Unit)?,
    ): Boolean {
        val snapshot = synchronized(lock) { detach() } ?: return false
        if (onCurrentThread || post == null) {
            release(snapshot)
        } else {
            post { release(snapshot) }
        }
        return true
    }
}

/**
 * R3-FINAL-P2-02：统一锁边界下的「锁外构造局部资源 + 锁内复核会话归属发布 + 未发布就地释放」协调器（纯 Kotlin）。
 * `ScreenVisionStreamService.createImageReaderAndDisplayLocked` 直接调用本协调器，避免异锁发布导致停服摘取漏释放半组资源。
 */
object StreamSessionDisplayPublisher {
    fun <R : Any, D : Any> createAndPublish(
        lock: Any,
        isEligibleBeforeCreate: () -> Boolean,
        createReader: () -> R,
        createDisplay: (R) -> D?,
        tryPublishLocked: (R, D) -> Boolean,
        releaseReader: (R) -> Unit,
        releaseDisplay: (D) -> Unit,
    ): Boolean {
        val eligible = synchronized(lock) { isEligibleBeforeCreate() }
        if (!eligible) throw IllegalStateException("callback_not_registered")
        val reader = createReader()
        var display: D? = null
        var published = false
        try {
            val createdDisplay = createDisplay(reader)
                ?: throw IllegalStateException("virtual_display_null")
            display = createdDisplay
            published = synchronized(lock) { tryPublishLocked(reader, createdDisplay) }
            return published
        } finally {
            if (!published) {
                display?.let { d -> runCatching { releaseDisplay(d) } }
                runCatching { releaseReader(reader) }
            }
        }
    }
}

/**
 * UI 可见的高速流运行状态（只含状态布尔、生效帧间隔、隐私阻断标志与中文状态说明，不含任何图像或令牌）。
 * - [sessionActive]：MediaProjection / 前台服务会话仍存活（即便 `PAUSED_CONTENT_HIDDEN` 画面暂不可见也为 true，保证「停止画面流」入口常显）；
 * - [running]：当前正在摄入本机变化检测帧（可取帧）。
 */
data class ScreenStreamUiStatus(
    val running: Boolean = false,
    val intervalMs: Long = CuaVisionStreamTuning.DEFAULT_STREAM_INTERVAL_MS,
    val message: String = "高速画面流未授权（待机，模型图仍走窗口核验帧）",
    val imageEgressBlocked: Boolean = false,
    val sessionActive: Boolean = false,
)

/** 前台服务通知栏「停止画面流」按钮（`ACTION_STOP`）置隐私阻断时的固定中文原因。 */
const val STREAM_NOTIFICATION_STOP_REASON = "用户通过通知停止了画面流：已暂停图像外发，转纯文本模式"

/**
 * `ScreenVisionStreamService` `ACTION_STOP` 分支唯一调用的策略入口（抽出以便纯 JVM 测试验证置锁后两图像源 0 调用）。
 * 必须先置隐私阻断（内部同时停流释放投影），绝不只停流却留窗口截屏继续外发。
 */
fun handleScreenVisionStreamNotificationStop(
    blockAndStop: (String) -> Unit = { VisionStreamRuntimeRegistry.blockImageEgressForUserRevocation(it) },
) {
    blockAndStop(STREAM_NOTIFICATION_STOP_REASON)
}

/**
 * 进程级高速流句柄注册表（纯 Kotlin 单例，不持有 Context / Activity / Intent）：
 * - 进程冷启动默认 `handle == null`（未授权待机）且隐私阻断默认 false，绝不自动弹系统录屏授权窗；
 * - **拒绝录屏授权 / 用户主动停止画面流（App 内或通知栏按钮）/ 系统 `MediaProjection.Callback.onStop()`** 时置
 *   `imageEgressBlockedByUser` = true：在重新获得用户显式同意前，任何通道都不得截屏外发给模型；
 * - 阻断状态通过可注入的纯 KV 读写回调持久化（生产绑定 `AppPreferences` 普通布尔与原因字符串，不存敏感信息），进程重启后仍生效；
 * - 每次置锁/显式解除都会推进 [imageEgressEpoch] 图像授权代次，供编排器与视觉客户端在发 HTTP 前复核在途 TOCTOU；
 * - 注销采用 CAS 仅注销自身句柄，防旧服务实例迟到 `onDestroy` 误清新实例状态。
 */
object VisionStreamRuntimeRegistry {
    private val lifecycleLock = Any()
    private val activeHandle = AtomicReference<CuaStreamRuntimeHandle?>(null)
    private val imageEgressBlockedByUser = AtomicBoolean(false)
    private val imageEgressEpoch = AtomicLong(0L)
    private val emergencyStopGeneration = AtomicLong(0L)
    private val _uiStatus = MutableStateFlow(ScreenStreamUiStatus())
    val uiStatus: StateFlow<ScreenStreamUiStatus> = _uiStatus.asStateFlow()

    @Volatile
    private var blockStateLoader: (() -> Pair<Boolean, String?>?)? = null

    @Volatile
    private var blockStateWriter: ((Boolean, String?) -> Unit)? = null

    @Volatile
    private var tokenHandoffClearer: (() -> Unit)? = null

    /** 绑定持久化读写（生产由 `AppGraph.init` 注入 `AppPreferences` 普通 SharedPreferences 键，纯只读/写布尔与原因码）。 */
    fun attachBlockPersistence(
        loader: () -> Pair<Boolean, String?>?,
        writer: (Boolean, String?) -> Unit,
    ) {
        blockStateLoader = loader
        blockStateWriter = writer
        val persisted = runCatching { loader() }.getOrNull()
        if (persisted?.first == true && imageEgressBlockedByUser.compareAndSet(false, true)) {
            imageEgressEpoch.incrementAndGet()
            _uiStatus.value = ScreenStreamUiStatus(
                running = false,
                intervalMs = _uiStatus.value.intervalMs,
                message = persisted.second?.takeIf { it.isNotBlank() } ?: imageEgressBlockedMessage(),
                imageEgressBlocked = true,
                sessionActive = false,
            )
        }
    }

    /**
     * 显式用户停止/拒绝/急停路径全清令牌交接盒（生产由 Android 壳注入 `{ MediaProjectionTokenHandoff.clearAllExplicitUserStop() }`，
     * 保持本文件零 android 依赖）。R3 P2-4：清帧与本地异常停流绝不调用本方法，避免误删用户刚授权的新令牌。
     */
    fun setTokenHandoffClearer(clearer: (() -> Unit)?) {
        tokenHandoffClearer = clearer
    }

    /** 仅显式用户停止/拒绝/急停意图路径调用：全清交接盒内未消费令牌。 */
    fun clearPendingTokenHandoff() {
        tokenHandoffClearer?.let { clearer -> runCatching { clearer() } }
    }

    /** 当前图像授权代次（任何置锁或显式解除阻断都会单调递增，用于发 HTTP 前检测授权状态变化）。 */
    fun imageEgressEpoch(): Long = imageEgressEpoch.get()

    /** 显式急停单调代次：每次 `EMERGENCY_STOP` 递增，用于界定急停前已签发或已领取但未注册的投屏令牌失效边界。 */
    fun emergencyStopGeneration(): Long = emergencyStopGeneration.get()

    // 令牌的读代次与入盒必须和急停的递增、清盒串行，防止旧 offer 在急停后覆盖新授权。
    internal fun <T> issueProjectionToken(issue: (Long, Long) -> T): T = synchronized(lifecycleLock) {
        issue(emergencyStopGeneration.get(), imageEgressEpoch.get())
    }

    fun isImageEgressBlockedByUser(): Boolean = synchronized(lifecycleLock) {
        if (imageEgressBlockedByUser.get()) return true
        val persisted = blockStateLoader?.let { loader -> runCatching { loader() }.getOrNull() }
        if (persisted?.first == true) {
            imageEgressBlockedByUser.set(true)
            return true
        }
        false
    }

    fun registerActive(handle: CuaStreamRuntimeHandle, intervalMs: Long, message: String) {
        registerActiveIfCurrent(handle, intervalMs, message, emergencyStopGeneration())
    }

    /** 最后一次资格检查与发布共用锁。不得在该锁内调用服务句柄（服务持有 captureLock 时也会注册）。 */
    fun registerActiveIfCurrent(
        handle: CuaStreamRuntimeHandle,
        intervalMs: Long,
        message: String,
        expectedEmergencyStopGen: Long,
        expectedEgressEpoch: Long = imageEgressEpoch(),
        running: Boolean = true,
    ): Boolean = synchronized(lifecycleLock) {
        if (emergencyStopGeneration.get() != expectedEmergencyStopGen ||
            imageEgressEpoch.get() != expectedEgressEpoch || isImageEgressBlockedByUser()
        ) {
            return false
        }
        activeHandle.set(handle)
        _uiStatus.value = ScreenStreamUiStatus(
            running = running,
            intervalMs = CuaVisionStreamTuning.clampIntervalMs(intervalMs),
            message = message,
            imageEgressBlocked = false,
            sessionActive = true,
        )
        true
    }

    /**
     * 初始化失败时还没注册句柄，不能靠 unregister 发布原因。若连启动请求都未被系统受理，
     * 只能在交接盒仍持有本次令牌时撤销它、停掉被替换的旧会话。锁内仅执行交接盒 CAS。
     */
    internal fun reportStartFailureIfCurrent(
        message: String,
        expectedEmergencyStopGen: Long,
        expectedEgressEpoch: Long,
        withdrawPending: (() -> Boolean)? = null,
    ): Boolean {
        val old = synchronized(lifecycleLock) {
            // 即使授权版本已变，启动被拒绝时也要丢掉本次尚未消费的 Intent，不能动新令牌。
            if (withdrawPending != null && !withdrawPending()) return false
            if (emergencyStopGeneration.get() != expectedEmergencyStopGen ||
                imageEgressEpoch.get() != expectedEgressEpoch || isImageEgressBlockedByUser() ||
                (withdrawPending == null && activeHandle.get() != null)
            ) return false
            val removed = activeHandle.getAndSet(null)
            _uiStatus.value = ScreenStreamUiStatus(message = message)
            removed
        }
        old?.let { runCatching { it.stopStreamAndReleaseProjection(message) } }
        return true
    }

    fun publishStatus(
        message: String,
        running: Boolean = isStreamActive(),
        sessionActive: Boolean = running || _uiStatus.value.sessionActive,
        intervalMs: Long? = null,
        owner: CuaStreamRuntimeHandle? = null,
    ) = synchronized(lifecycleLock) {
        if (owner != null && activeHandle.get() !== owner) return@synchronized
        val previous = _uiStatus.value
        val blocked = isImageEgressBlockedByUser()
        _uiStatus.value = ScreenStreamUiStatus(
            running = running && !blocked,
            intervalMs = CuaVisionStreamTuning.clampIntervalMs(intervalMs ?: previous.intervalMs),
            message = message,
            imageEgressBlocked = blocked,
            sessionActive = sessionActive,
        )
    }

    fun unregister(handle: CuaStreamRuntimeHandle, message: String) = synchronized(lifecycleLock) {
        if (activeHandle.compareAndSet(handle, null)) {
            val blocked = isImageEgressBlockedByUser()
            _uiStatus.value = ScreenStreamUiStatus(
                running = false,
                intervalMs = CuaVisionStreamTuning.DEFAULT_STREAM_INTERVAL_MS,
                message = if (blocked) imageEgressBlockedMessage() else message,
                imageEgressBlocked = blocked,
                sessionActive = false,
            )
        }
    }

    /**
     * 用户拒绝录屏授权 / 主动停止画面流 / 系统停止共享时调用：置隐私阻断（含持久化与代次推进）并立即停流清帧。
     * 阻断期间 `CompositeVisionFrameProvider` 连无障碍窗口截屏也不调用（纯文本树规划，0 图外发）。
     */
    fun blockImageEgressForUserRevocation(reason: String) {
        revokeImageEgress(reason, expectedEpoch = null)
    }

    /** 系统的旧 onStop 可能晚于新授权。只有原授权仍有效时才允许它更改全局隐私状态。 */
    internal fun revokeImageEgress(reason: String, expectedEpoch: Long?) {
        val old = synchronized(lifecycleLock) {
            if (expectedEpoch != null && expectedEpoch != imageEgressEpoch.get()) return
            imageEgressBlockedByUser.set(true)
            imageEgressEpoch.incrementAndGet()
            clearPendingTokenHandoff()
            val removed = activeHandle.getAndSet(null)
            blockStateWriter?.let { writer -> runCatching { writer(true, reason) } }
            _uiStatus.value = ScreenStreamUiStatus(
                message = reason.ifBlank { imageEgressBlockedMessage() },
                imageEgressBlocked = true,
            )
            removed
        }
        old?.let { runCatching { it.stopStreamAndReleaseProjection(reason) } }
    }

    /** 只在明确的用户操作后解除阻断。持久化写入和代次推进一起排序，避免迟到写入覆盖最新决定。 */
    fun unblockImageEgressByExplicitUserOptIn(message: String = "已按你的选择恢复窗口级视觉采集权限") {
        synchronized(lifecycleLock) {
            imageEgressEpoch.incrementAndGet()
            blockStateWriter?.let { writer -> runCatching { writer(false, null) } }
            imageEgressBlockedByUser.set(false)
            val previous = _uiStatus.value
            _uiStatus.value = if (activeHandle.get() == null) {
                ScreenStreamUiStatus(intervalMs = previous.intervalMs, message = message)
            } else {
                previous.copy(imageEgressBlocked = false)
            }
        }
    }

    private fun imageEgressBlockedMessage(): String =
        "已停止屏幕共享：重新授权或显式开启窗口视觉前，不再外发任何截图（仅使用纯文本树）"

    fun activeHandleOrNull(): CuaStreamRuntimeHandle? {
        val handle = activeHandle.get() ?: return null
        val active = runCatching { handle.isStreamSessionActive() }.getOrDefault(false)
        if (!active) return null
        return handle
    }

    fun isStreamActive(): Boolean = activeHandleOrNull() != null

    fun latestStreamFrameMeta(): StreamFrameMeta? = activeHandleOrNull()?.let { handle ->
        runCatching { handle.latestStreamFrameMeta() }.getOrNull()
    }

    fun clearStreamFramesNow(reason: String) {
        // R3 P2-4：清本机流帧缓存绝不触碰授权令牌交接盒（切干跑/中断类硬停调用本方法时，
        // 用户刚同意、服务尚未取走的新令牌必须原样保留）。
        val handle = activeHandle.get() ?: return
        runCatching { handle.clearStreamFramesNow(reason) }
    }

    fun stopStreamAndReleaseProjection(reason: String) {
        // 先立刻更新 UI 状态与清句柄，确保后续回合同步走回落路径；同时调用句柄停服释放投影令牌。
        // R3 P2-4：本方法同时被系统 onStop 回调链（blockImageEgressForUserRevocation）调用，
        // 不再无归属全清交接盒；显式用户停止路径在全清处单独调用 clearPendingTokenHandoff()。
        val handle: CuaStreamRuntimeHandle?
        synchronized(lifecycleLock) {
            handle = activeHandle.getAndSet(null)
            val previous = _uiStatus.value
            if (handle != null || previous.running || previous.sessionActive || isImageEgressBlockedByUser()) {
                _uiStatus.value = ScreenStreamUiStatus(
                    running = false,
                    intervalMs = CuaVisionStreamTuning.DEFAULT_STREAM_INTERVAL_MS,
                    message = if (isImageEgressBlockedByUser()) imageEgressBlockedMessage() else reason.ifBlank { "高速画面流已停止" },
                    imageEgressBlocked = isImageEgressBlockedByUser(),
                    sessionActive = false,
                )
            }
        }
        if (handle != null) {
            runCatching { handle.stopStreamAndReleaseProjection(reason) }
        }
    }

    /**
     * R3-FINAL-P2-01：显式 `EMERGENCY_STOP` 专用收口。
     * 在同一 [lifecycleLock] 边界内同步递增 [emergencyStopGeneration]、全清待领取令牌交接盒、
     * 摘除活跃句柄并更新非运行态，随后在锁外停止旧句柄：
     * - 急停前已签发未领取的令牌立即失效；
     * - 已领取但尚未注册为活跃会话的启动将在 [registerActiveIfCurrent] 校验失败并就地释放，绝不发布运行态；
     * - 急停之后用户重新授权的新令牌获得更高代次，可正常领取一次；
     * - 不影响普通清帧、切干跑或旧会话停流保留后续新授权的语义。
     */
    fun emergencyStopStreamAndRevokePendingTokens(reason: String) {
        val handle: CuaStreamRuntimeHandle?
        synchronized(lifecycleLock) {
            emergencyStopGeneration.incrementAndGet()
            clearPendingTokenHandoff()
            handle = activeHandle.getAndSet(null)
            val previous = _uiStatus.value
            if (handle != null || previous.running || previous.sessionActive || isImageEgressBlockedByUser()) {
                _uiStatus.value = ScreenStreamUiStatus(
                    running = false,
                    intervalMs = CuaVisionStreamTuning.DEFAULT_STREAM_INTERVAL_MS,
                    message = if (isImageEgressBlockedByUser()) imageEgressBlockedMessage() else reason.ifBlank { "已触发安全急停，高速画面流已停止" },
                    imageEgressBlocked = isImageEgressBlockedByUser(),
                    sessionActive = false,
                )
            }
        }
        if (handle != null) {
            runCatching { handle.stopStreamAndReleaseProjection(reason) }
        }
    }

    /** 仅测试使用：清空单例全部内存态与注入回调，防跨测试污染。 */
    internal fun resetForTests() {
        synchronized(lifecycleLock) {
            blockStateLoader = null
            blockStateWriter = null
            tokenHandoffClearer = null
            activeHandle.set(null)
            imageEgressBlockedByUser.set(false)
            imageEgressEpoch.incrementAndGet()
            emergencyStopGeneration.set(0L)
            _uiStatus.value = ScreenStreamUiStatus()
        }
    }
}

/**
 * 动作后 dHash 驱动稳定等待挂起循环（纯 Kotlin 协程，时钟与 sleep 可注入以便 `runTest` 虚拟时间精确验证）：
 * - 每 100ms 查一次最新鲜高速流元数据（dHash）；
 * - 一旦 dHash 相对动作前规划基线发生变化且连续 ≥150ms 无进一步抖动 → 立即放行返回 true；
 * - 全程累计等待绝不超过 [maxWaitMs]（钳制 ≤1200ms 上限）；
 * - 等待中途高速流停止/失活（如 `onStop`、切配置）→ 立即返回 false，让调用方回落无障碍窗口稳定等待；
 * - 协程取消（急停）原样透传 `CancellationException`。
 */
suspend fun awaitStreamStabilityDrivenByDHash(
    baselineHash: Long?,
    latestMetaProvider: () -> StreamFrameMeta?,
    isStillActive: () -> Boolean,
    clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    sleeper: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
    maxWaitMs: Long = StreamDHashStabilityPolicy.MAX_WAIT_MS,
): Boolean {
    val startMs = clockMs()
    val effectiveMaxMs = maxWaitMs.coerceIn(
        StreamDHashStabilityPolicy.MIN_WAIT_MS,
        StreamDHashStabilityPolicy.MAX_WAIT_MS,
    )
    var state = StreamDHashStabilityPolicy.WaitState()
    while (true) {
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        val nowMs = clockMs()
        if (nowMs - startMs >= effectiveMaxMs) return true
        if (!isStillActive()) return false
        val meta = latestMetaProvider()
        val decision = StreamDHashStabilityPolicy.evaluate(
            startElapsedMs = startMs,
            nowElapsedMs = nowMs,
            baselineHash = baselineHash,
            state = state,
            latestMeta = meta,
            maxWaitMs = effectiveMaxMs,
        )
        state = decision.nextState
        if (decision.release) return true
        val remainingMs = (effectiveMaxMs - (clockMs() - startMs)).coerceAtLeast(1L)
        sleeper(minOf(StreamDHashStabilityPolicy.POLL_INTERVAL_MS, remainingMs))
    }
}

/**
 * 基于高速流本机连续视觉变化时钟的稳定等待（纯 Kotlin 协程，P2-5 / P3-14 修正版）：
 * 高速流每接受一帧都比对 dHash，实时维护 `lastVisualChangeAtElapsedMs`（最近一次画面 dHash 变化的单调时刻）。
 * 动作执行后（本函数起点 `startMs`）：
 * - 静默基准取 `effectiveLastChange = maxOf(meta.lastVisualChangeAtElapsedMs, startMs)`，即**绝不把动作执行前的历史静默算进动作后静默窗**——
 *   只有从动作下发起重新计满 [quietWindowMs] 且期间无新视觉变化（变化会刷新 `lastVisualChangeAtElapsedMs` 从而重置计时）才返回 `true`；
 * - 全程兜底上限 ≤1200ms，且**超时未确认静默返回 `false`**（不虚报「已稳定」），由调用方回落无障碍窗口稳定等待；
 * - `meta == null`（流已开但从未入帧或元数据已清空）**立即快速返回 `false`** 回落无障碍稳定等待，不空等 1200ms；
 * - 高速流失活或协程取消（急停）时立即返回 `false` 或透传 `CancellationException`。
 * 注意：[clockMs] 必须与 `StreamFrameMeta` 时间戳同源（Android 侧调用时显式传 `SystemClock::elapsedRealtime`）。
 */
suspend fun awaitLocalStreamVisualSettled(
    latestMetaProvider: () -> StreamFrameMeta?,
    isStillActive: () -> Boolean,
    clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    sleeper: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
    quietWindowMs: Long = StreamDHashStabilityPolicy.QUIET_AFTER_CHANGE_MS,
    maxWaitMs: Long = StreamDHashStabilityPolicy.MAX_WAIT_MS,
): Boolean {
    val startMs = clockMs()
    val effectiveMaxMs = maxWaitMs.coerceIn(
        StreamDHashStabilityPolicy.MIN_WAIT_MS,
        StreamDHashStabilityPolicy.MAX_WAIT_MS,
    )
    val quietNeeded = quietWindowMs.coerceAtLeast(1L)
    while (true) {
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        if (!isStillActive()) return false
        val meta = latestMetaProvider() ?: return false
        val nowMs = clockMs()
        val elapsed = nowMs - startMs
        if (elapsed >= effectiveMaxMs) return false
        val effectiveLastChange = maxOf(meta.lastVisualChangeAtElapsedMs, startMs)
        val quietFor = nowMs - effectiveLastChange
        if (quietFor >= quietNeeded) {
            // 仅动作后新计的静默满阈值才放行（绝不 0ms 提前直通）。
            return true
        }
        val remainingMs = (effectiveMaxMs - elapsed).coerceAtLeast(1L)
        sleeper(minOf(StreamDHashStabilityPolicy.POLL_INTERVAL_MS, remainingMs))
    }
}
