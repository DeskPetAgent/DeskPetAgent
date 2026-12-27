package com.xiaod.agent.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.graphics.PixelFormat
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import androidx.core.content.ContextCompat
import com.xiaod.agent.R
import com.xiaod.agent.core.cua.CuaStreamPolicy
import com.xiaod.agent.core.cua.CuaStreamRuntimeHandle
import com.xiaod.agent.core.cua.CuaVisionStreamTuning
import com.xiaod.agent.core.cua.DeferredReleaseScheduler
import com.xiaod.agent.core.cua.STREAM_NOTIFICATION_STOP_REASON
import com.xiaod.agent.core.cua.ScreenVisionStreamSessionGuard
import com.xiaod.agent.core.cua.StreamCallbackIdentityGuard
import com.xiaod.agent.core.cua.StreamFrameMeta
import com.xiaod.agent.core.cua.VisionStreamRuntimeRegistry
import com.xiaod.agent.core.cua.handleScreenVisionStreamNotificationStop
import com.xiaod.agent.ui.MainActivity
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * MediaProjection 录屏授权 Intent 的进程内单次交接盒。
 *
 * 安全契约：
 * - 只存于内存 `AtomicReference`，绝不写 SharedPreferences / 文件 / Room / 日志，也不放进 Service Intent extras；
 * - [take] / [takeEntry] 通过原子 `getAndSet(null)` 取出后立即丢弃盒内引用，任何第二次 take 都得到 null；
 * - 进程重启 / 冷启动后盒内必为 null → 高速流授权状态默认「未授权/待机」，绝不自动弹录屏授权窗或重复调用 `getMediaProjection`；
 * - R3 P2-4 归属化：每次 [offer] 分配单调递增的 [Entry.offerSeq] 与签发时刻 [Entry.offeredAtElapsedMs]；
 *   本地旧会话异常停流只允许 [clearBefore]（只清序号 ≤ 本局已消费序号的旧残留），**绝不清掉用户刚重新授权的新令牌**；
 *   只有显式用户停止/拒绝/急停路径才可 [clearAllExplicitUserStop] 全清；未取走条目超过 [TOKEN_TTL_MS] 自动作废。
 */
object MediaProjectionTokenHandoff {
    data class Entry(
        val resultCode: Int,
        val data: Intent,
        val offerSeq: Long,
        val offeredAtElapsedMs: Long,
    )

    /** 未取走令牌的最长有效驻留时间（毫秒）：超过后 [take]/[takeEntry]/[hasPendingToken] 一律视作无效。 */
    const val TOKEN_TTL_MS = 30_000L

    private val pending = java.util.concurrent.atomic.AtomicReference<Entry?>(null)
    private val seqGenerator = java.util.concurrent.atomic.AtomicLong(0L)

    /** 时钟源（生产为 `SystemClock.elapsedRealtime()`；JVM 单测可注入假时钟验证过期语义）。 */
    @Volatile
    internal var clockElapsedMs: () -> Long = { SystemClock.elapsedRealtime() }

    /** 签发新令牌并返回单调递增的归属序号；每次用户显式授权调用一次。 */
    fun offer(resultCode: Int, data: Intent): Long {
        val seq = seqGenerator.incrementAndGet()
        pending.set(Entry(resultCode, data, seq, clockElapsedMs()))
        return seq
    }

    /** 取出并移除；不存在或已过期返回 null（过期条目自动作废）。 */
    fun take(): Pair<Int, Intent>? {
        val entry = takeEntry() ?: return null
        return entry.resultCode to entry.data
    }

    /** 取出并移除带归属序号的完整条目；不存在或已过期返回 null。 */
    fun takeEntry(): Entry? {
        val entry = pending.getAndSet(null) ?: return null
        if (isExpired(entry)) return null
        return entry
    }

    /**
     * 只清「比 [seqExclusive] 更旧」的残留令牌（`offerSeq < seqExclusive`）：
     * 本地旧会话异常停流只允许清本局及更早批次（传 `sessionStartOfferSeq + 1`），
     * 序号更大的新授权令牌（用户刚同意、AMS 尚未投递 onStartCommand）必须原样保留。
     */
    fun clearBefore(seqExclusive: Long) {
        while (true) {
            val current = pending.get() ?: return
            if (current.offerSeq < seqExclusive) {
                if (pending.compareAndSet(current, null)) return
            } else {
                return
            }
        }
    }

    /** 仅用户显式停止/拒绝录屏/急停等显式用户意图路径可全清交接盒。 */
    fun clearAllExplicitUserStop() {
        pending.set(null)
    }

    /** 兼容旧调用名：等价于 [clearAllExplicitUserStop]（调用方必须确认处于显式用户停止/拒绝/启动失败路径）。 */
    fun clear() {
        clearAllExplicitUserStop()
    }

    fun hasPendingToken(): Boolean {
        val entry = pending.get() ?: return false
        return !isExpired(entry)
    }

    private fun isExpired(entry: Entry): Boolean =
        clockElapsedMs() - entry.offeredAtElapsedMs > TOKEN_TTL_MS
}

/**
 * 高速画面流专属前台服务（`foregroundServiceType="mediaProjection"`，独立服务，不污染 AgentTaskService / VoiceStandbyService）。
 *
 * 安全与平台硬契约落位：
 * 1. `onStartCommand` 先 `startForeground(..., ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)` →
 *    门卫确认进入前台 → `consumeTokenForProjection()` 单次放行 → 才调 `getMediaProjection`；
 * 2. 先 `mediaProjection.registerCallback(callback, streamHandler)` → 门卫放行 → 才 `createVirtualDisplay(...)`；
 * 3. 本机高速流帧**只在 `streamHandler` 线程直接从 `Image` plane 按行列步长读取 256 个代表点计算 dHash**（P3-15：不做 10MB 整屏 Bitmap 拷贝），
 *    维护 `lastVisualChangeAtElapsedMs` 元数据供动作后本机稳定判断——**不缓存整屏位图、不产生任何整屏流图外发方法**（P3-21 已拆除流图外发引信）；
 * 4. 回调串行在 `HandlerThread("xiaod-vision-stream")` 上执行：
 *    - `onStop`（排除自身主动释放的迟到回调，P3-18）：置隐私阻断（含持久化）并释放投影停服；
 *    - `onCapturedContentVisibilityChanged(false)`：暂停取帧、清空本机元数据，但保留 `sessionActive=true` 与前台投影会话，UI「停止画面流」按钮常显（P2-4）；
 *    - `onCapturedContentResize(w, h)`：120ms 合并防抖 + 同尺寸短路（P3-13），保留唯一 `VirtualDisplay` 用 `resize()` + `setSurface()` 切换新 `ImageReader`，
 *      并输出脱敏 resize 成功/失败计数日志（便于 S-C-01 防止「静默停流 0 崩溃假 PASS」，QA-07）；
 * 5. `onStartCommand` 在非 `CREATED` 态收到用户显式新授权令牌时（P2-4）：完整释放旧投影会话并以新令牌走完整单次契约重启接管，绝不静默吞令牌假报成功。
 */
class ScreenVisionStreamService : Service(), CuaStreamRuntimeHandle {

    @Volatile
    private var sessionGuard = ScreenVisionStreamSessionGuard()

    private val destroyed = AtomicBoolean(false)
    private val androidTeardownDone = AtomicBoolean(false)
    private val intakePaused = AtomicBoolean(true)
    private val lastAcceptedFrameAtMs = AtomicLong(-1L)

    /** R3 P2-4：本会话启动时消费的令牌归属序号（本地异常停流只清 `offerSeq < sessionStartOfferSeq + 1` 的旧残留）。 */
    @Volatile
    private var sessionStartOfferSeq: Long = 0L
    private val captureLock = Any()
    private val resizeSuccessSeq = AtomicLong(0L)

    /** 本机元数据清理代次：clear / 暂停 / resize 递增后，在途帧算完的 dHash 元数据不得回写覆盖清空状态。 */
    private val metaClearEpoch = AtomicLong(0L)

    @Volatile
    private var pendingResizeRunnable: Runnable? = null

    @Volatile
    private var streamIntervalMs: Long = CuaVisionStreamTuning.DEFAULT_STREAM_INTERVAL_MS

    @Volatile
    private var contentVisible = true

    @Volatile
    private var lastAcceptedDHash: Long? = null

    @Volatile
    private var lastVisualChangeAtElapsedMs: Long = 0L

    @Volatile
    private var latestLocalMeta: StreamFrameMeta? = null

    private val localFrameSeq = AtomicLong(0L)

    @Volatile
    private var densityDpi: Int = 1

    @Volatile
    private var captureContentWidth: Int = 0

    @Volatile
    private var captureContentHeight: Int = 0

    @Volatile
    private var mediaProjection: MediaProjection? = null

    @Volatile
    private var imageReader: ImageReader? = null

    @Volatile
    private var virtualDisplay: VirtualDisplay? = null

    private lateinit var streamThread: HandlerThread
    private lateinit var streamHandler: Handler

    @Volatile
    private var screenOffReceiverRegistered = false

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                stopStreamAndReleaseProjection("系统息屏，已停止高速画面流")
            }
        }
    }

    /** 当前已注册到 `mediaProjection` 上的回调实例（释放时按同一实例 `unregisterCallback`，R2 P2-2 每会话独立实例）。 */
    @Volatile
    private var registeredCallback: MediaProjection.Callback? = null

    /**
     * R2 P2-2 会话身份守卫：闭包捕获本会话的 `expectedGuard` 与 `expectedProjection`，
     * 三者身份与当前字段严格一致（`===`）且未终态才处理；跨会话迟到回调直接忽略（不改变任何状态）。
     */
    private fun shouldIgnoreSessionCallback(
        expectedGuard: ScreenVisionStreamSessionGuard,
        expectedProjection: MediaProjection,
    ): Boolean = StreamCallbackIdentityGuard.shouldIgnore(
        destroyed = destroyed.get(),
        currentGuard = sessionGuard,
        callbackGuard = expectedGuard,
        currentProjection = mediaProjection,
        callbackProjection = expectedProjection,
        currentGuardStopped = sessionGuard.isTerminalStopped(),
    )

    private fun createMediaProjectionCallback(
        expectedGuard: ScreenVisionStreamSessionGuard,
        expectedProjection: MediaProjection,
    ): MediaProjection.Callback = object : MediaProjection.Callback() {
        override fun onStop() {
            // R2 P2-2：同时拦截「自身主动停服的迟到回调」与「重授权前旧会话排队中的迟到回调」（后者旧 guard/旧 projection 与当前字段不等）。
            if (shouldIgnoreSessionCallback(expectedGuard, expectedProjection)) {
                Log.i(TAG, "ignore stale onStop from non-current session callback")
                return
            }
            Log.i(TAG, "MediaProjection onStop from system/user: setting privacy block")
            VisionStreamRuntimeRegistry.blockImageEgressForUserRevocation(
                "屏幕共享已停止：已暂停一切截图外发（仅使用纯文本树），重新授权或显式开启窗口视觉后恢复",
            )
            // 若服务尚未注册进 Registry（启动早期），本地同样确保释放。
            stopStreamAndReleaseProjection("系统收回了屏幕共享，已停止高速画面流并暂停图像外发")
        }

        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            if (shouldIgnoreSessionCallback(expectedGuard, expectedProjection)) return
            contentVisible = isVisible
            expectedGuard.onContentVisibilityChanged(isVisible)
            metaClearEpoch.incrementAndGet()
            latestLocalMeta = null
            lastAcceptedDHash = null
            lastAcceptedFrameAtMs.set(-1L)
            if (!isVisible) {
                // 内容不可见：暂停取帧但保留会话与 FGS（系统共享图标仍在），sessionActive=true 保证「停止画面流」按钮常显（P2-4）。
                intakePaused.set(true)
                VisionStreamRuntimeRegistry.publishStatus(
                    message = "共享画面暂时不可见，已暂停本机取帧（共享会话仍在，可点「停止画面流」彻底结束）",
                    running = false,
                    sessionActive = isProjectionSessionAlive(),
                    intervalMs = streamIntervalMs,
                )
            } else {
                val canIntake = expectedGuard.canDeliverFrames()
                intakePaused.set(!canIntake)
                VisionStreamRuntimeRegistry.publishStatus(
                    message = if (canIntake) runningStatusMessage() else "共享会话恢复中…",
                    running = isStreamSessionActive(),
                    sessionActive = isProjectionSessionAlive(),
                    intervalMs = streamIntervalMs,
                )
            }
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            if (shouldIgnoreSessionCallback(expectedGuard, expectedProjection)) return
            if (width <= 0 || height <= 0) {
                Log.w(TAG, "onCapturedContentResize invalid size ${width}x$height, stopping stream")
                stopStreamAndReleaseProjection("共享画面尺寸异常，高速画面流已安全停止")
                return
            }
            scheduleResizeRebuild(width, height)
        }
    }

    private val onImageAvailableListener = ImageReader.OnImageAvailableListener { reader ->
        onImageArrived(reader)
    }

    override fun onCreate() {
        super.onCreate()
        VisionStreamRuntimeRegistry.setTokenHandoffClearer { MediaProjectionTokenHandoff.clear() }
        densityDpi = resources.displayMetrics.densityDpi.coerceAtLeast(1)
        streamThread = HandlerThread(THREAD_NAME).apply { start() }
        streamHandler = Handler(streamThread.looper)
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // P1-1：前台服务通知栏「停止画面流」与 App 内停止按钮行为一致——先置隐私阻断（持久化+代次推进）再停流。
            // R3 P2-4：通知栏停止属用户显式意图，可显式全清未消费的旧授权令牌。
            MediaProjectionTokenHandoff.clearAllExplicitUserStop()
            handleScreenVisionStreamNotificationStop()
            stopStreamAndReleaseProjection(STREAM_NOTIFICATION_STOP_REASON)
            return START_NOT_STICKY
        }

        val defaultInterval = defaultIntervalFromPrefs()
        val requestedInterval = intent?.getLongExtra(EXTRA_INTERVAL_MS, defaultInterval) ?: defaultInterval
        streamIntervalMs = CuaVisionStreamTuning.clampIntervalMs(requestedInterval)

        if (sessionGuard.currentState() != ScreenVisionStreamSessionGuard.State.CREATED) {
            // P2-4：只原子 take 新令牌，绝不盲 clear() 静默丢弃用户刚授予的新令牌。
            val freshToken = MediaProjectionTokenHandoff.takeEntry()
            if (freshToken != null) {
                Log.i(TAG, "re-auth token received in active session state=${sessionGuard.currentState()}: restarting session cleanly")
                sessionStartOfferSeq = freshToken.offerSeq
                teardownOldSessionForRestart()
                // 重启后沿用本次请求的间隔
                streamIntervalMs = CuaVisionStreamTuning.clampIntervalMs(requestedInterval)
                return startSessionWithToken(freshToken.resultCode, freshToken.data)
            }
            if (sessionGuard.isTerminalStopped()) {
                stopSelf()
                return START_NOT_STICKY
            }
            // 无新令牌的重复启动指令：只更新节流间隔并如实发布当前会话状态（绝不清令牌、不重复 getMediaProjection）。
            publishCurrentStatus("高速画面流会话状态保持：${statusSummaryText()}")
            return START_NOT_STICKY
        }

        val tokenPayload = MediaProjectionTokenHandoff.takeEntry()
        if (tokenPayload == null) {
            // 冷启动/进程重建无有效令牌：保持未授权待机并直接停服，绝不弹窗或调用 getMediaProjection。
            VisionStreamRuntimeRegistry.publishStatus(
                message = "高速画面流未授权（待机）",
                running = false,
                sessionActive = false,
                intervalMs = streamIntervalMs,
            )
            stopSelf()
            return START_NOT_STICKY
        }
        sessionStartOfferSeq = tokenPayload.offerSeq
        return startSessionWithToken(tokenPayload.resultCode, tokenPayload.data)
    }

    /** 单次令牌完整启动契约：startForeground(mediaProjection) → 门卫 → 消费令牌 getMediaProjection → registerCallback → createVirtualDisplay。 */
    private fun startSessionWithToken(resultCode: Int, resultData: Intent): Int {
        var dataRef: Intent? = resultData
        // 1) 先进入 mediaProjection 类型前台服务，再 getMediaProjection（API 34+ SecurityException 红线）。
        try {
            startForeground(
                NOTIFICATION_ID,
                buildForegroundNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } catch (e: Exception) {
            dataRef = null
            Log.w(TAG, "startForeground mediaProjection rejected: ${e.javaClass.simpleName}")
            VisionStreamRuntimeRegistry.publishStatus(
                message = "高速画面流前台服务启动被系统拒绝，已保持纯文本或原窗口状态（未解除任何已有隐私阻断）",
                running = false,
                sessionActive = false,
                intervalMs = streamIntervalMs,
            )
            stopSelf()
            return START_NOT_STICKY
        }

        if (!sessionGuard.onForegroundEntered()) {
            dataRef = null
            stopStreamAndReleaseProjection("高速画面流状态机异常，已安全停止")
            return START_NOT_STICKY
        }
        if (!sessionGuard.consumeTokenForProjection()) {
            dataRef = null
            stopStreamAndReleaseProjection("高速画面流令牌已被消费，拒绝重复调用 getMediaProjection")
            return START_NOT_STICKY
        }

        try {
            val manager = getSystemService(MediaProjectionManager::class.java)
            val dataForCall = dataRef ?: run {
                stopStreamAndReleaseProjection("高速画面流令牌缺失，已安全停止")
                return START_NOT_STICKY
            }
            val projection = manager.getMediaProjection(resultCode, dataForCall)
            // 授权 Intent 严格单次使用，用后立即丢弃引用。
            dataRef = null
            if (projection == null) {
                stopStreamAndReleaseProjection("系统未返回有效 MediaProjection，已停止高速流")
                return START_NOT_STICKY
            }
            mediaProjection = projection

            // 2) 必须先 registerCallback 再 createVirtualDisplay（API 34+ IllegalStateException 红线）；每个会话独立回调实例绑定当前 guard/projection。
            val cb = createMediaProjectionCallback(expectedGuard = sessionGuard, expectedProjection = projection)
            projection.registerCallback(cb, streamHandler)
            registeredCallback = cb
            if (!sessionGuard.onCallbackRegistered()) {
                stopStreamAndReleaseProjection("高速画面流回调注册状态异常，已安全停止")
                return START_NOT_STICKY
            }

            val (screenW, screenH) = currentScreenSizePx()
            captureContentWidth = screenW
            captureContentHeight = screenH
            createImageReaderAndDisplayLocked(projection, screenW, screenH)
            if (!sessionGuard.onVirtualDisplayReady()) {
                stopStreamAndReleaseProjection("高速画面流虚拟显示状态异常，已安全停止")
                return START_NOT_STICKY
            }

            registerScreenOffReceiver()
            contentVisible = true
            intakePaused.set(false)
            lastAcceptedFrameAtMs.set(-1L)
            lastAcceptedDHash = null
            lastVisualChangeAtElapsedMs = 0L
            latestLocalMeta = null
            VisionStreamRuntimeRegistry.registerActive(
                handle = this,
                intervalMs = streamIntervalMs,
                message = runningStatusMessage(),
            )
            Log.i(TAG, "stream session started OK interval=${streamIntervalMs}ms size=${screenW}x$screenH")
            return START_NOT_STICKY
        } catch (e: Exception) {
            dataRef = null
            Log.w(TAG, "stream init failed: ${e.javaClass.simpleName}")
            stopStreamAndReleaseProjection("高速画面流初始化失败（${e.javaClass.simpleName}），已停止高速流")
            return START_NOT_STICKY
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        if (destroyed.compareAndSet(false, true)) {
            teardownResources("高速画面流服务已销毁")
            if (::streamThread.isInitialized) {
                streamThread.quitSafely()
            }
        }
        super.onDestroy()
    }

    // —— CuaStreamRuntimeHandle（仅暴露本机变化检测元数据与停服/清态，不存在任何流像素外发方法） ——

    override fun isStreamSessionActive(): Boolean =
        isProjectionSessionAlive() &&
            sessionGuard.canDeliverFrames() &&
            contentVisible &&
            !intakePaused.get()

    private fun isProjectionSessionAlive(): Boolean =
        !destroyed.get() &&
            !sessionGuard.isTerminalStopped() &&
            mediaProjection != null &&
            virtualDisplay != null

    override fun latestStreamFrameMeta(): StreamFrameMeta? {
        if (!isStreamSessionActive()) return null
        // 本机变化检测元数据不受 600ms 模型外发 TTL 驱逐影响；动作后稳定等待用 maxOf(lastChange, startMs) 计算动作后静默。
        return latestLocalMeta
    }

    override fun clearStreamFramesNow(reason: String) {
        metaClearEpoch.incrementAndGet()
        latestLocalMeta = null
        lastAcceptedDHash = null
        lastAcceptedFrameAtMs.set(-1L)
        VisionStreamRuntimeRegistry.publishStatus(
            message = reason,
            running = isStreamSessionActive(),
            sessionActive = isProjectionSessionAlive(),
            intervalMs = streamIntervalMs,
        )
    }

    override fun stopStreamAndReleaseProjection(reason: String) {
        // R3 P2-4：本地停流（息屏、非法尺寸、resize 失败、系统收回等）只允许清「本局已消费序号及更早」的旧残留令牌，
        // 绝不清掉用户刚重新授权、序号更大的新令牌（此前无归属 clear() 会抹掉新令牌致「授权成功但流没启动」）。
        MediaProjectionTokenHandoff.clearBefore(sessionStartOfferSeq + 1)
        Log.i(TAG, "stopStreamAndReleaseProjection: $reason")
        cancelPendingResize()
        intakePaused.set(true)
        metaClearEpoch.incrementAndGet()
        latestLocalMeta = null
        lastAcceptedDHash = null
        sessionGuard.stop()
        teardownResources(reason)
        stopSelf()
    }

    // —— 内部实现 ——

    private fun runningStatusMessage(): String =
        "高速画面流运行中（${streamIntervalMs}ms 本机变化检测 · 不外发流帧，模型图取窗口核验帧）"

    private fun statusSummaryText(): String = when {
        !isProjectionSessionAlive() -> "投影未存活"
        isStreamSessionActive() -> "取帧中"
        else -> "已暂停取帧"
    }

    private fun publishCurrentStatus(prefix: String) {
        VisionStreamRuntimeRegistry.publishStatus(
            message = "$prefix（模型图仍只取窗口核验帧）",
            running = isStreamSessionActive(),
            sessionActive = isProjectionSessionAlive(),
            intervalMs = streamIntervalMs,
        )
    }

    private fun defaultIntervalFromPrefs(): Long {
        val raw = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getLong(KEY_STREAM_INTERVAL_MS, CuaVisionStreamTuning.DEFAULT_STREAM_INTERVAL_MS)
        return CuaVisionStreamTuning.clampIntervalMs(raw)
    }

    @Synchronized
    private fun createImageReaderAndDisplayLocked(
        projection: MediaProjection,
        width: Int,
        height: Int,
    ) {
        if (width <= 0 || height <= 0) throw IllegalArgumentException("invalid_stream_size")
        if (sessionGuard.currentState() != ScreenVisionStreamSessionGuard.State.CALLBACK_REGISTERED) {
            throw IllegalStateException("callback_not_registered")
        }
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, IMAGE_READER_MAX_IMAGES)
        try {
            reader.setOnImageAvailableListener(onImageAvailableListener, streamHandler)
            val display = projection.createVirtualDisplay(
                VIRTUAL_DISPLAY_NAME,
                width,
                height,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                streamHandler,
            )
            if (display == null) throw IllegalStateException("virtual_display_null")
            imageReader = reader
            virtualDisplay = display
            captureContentWidth = width
            captureContentHeight = height
        } catch (t: Throwable) {
            runCatching { reader.setOnImageAvailableListener(null, null) }
            runCatching { reader.close() }
            throw t
        }
    }

    /** 120ms 合并防抖调度（最后一次尺寸生效，P3-13）。 */
    private fun scheduleResizeRebuild(width: Int, height: Int) {
        val task = Runnable {
            if (!destroyed.get() && !sessionGuard.isTerminalStopped()) {
                rebuildCapturePipeline(width, height)
            }
        }
        synchronized(captureLock) {
            pendingResizeRunnable?.let { streamHandler.removeCallbacks(it) }
            pendingResizeRunnable = task
            streamHandler.postDelayed(task, RESIZE_DEBOUNCE_MS)
        }
    }

    private fun cancelPendingResize() {
        synchronized(captureLock) {
            pendingResizeRunnable?.let { task ->
                if (::streamHandler.isInitialized) streamHandler.removeCallbacks(task)
            }
            pendingResizeRunnable = null
        }
    }

    /**
     * `onCapturedContentResize` 防抖后重建（Android 14+ 严禁对同一 MediaProjection 重复 `createVirtualDisplay`）：
     * - 同尺寸且 `ImageReader`/`VirtualDisplay` 均存活时直接短路跳过（P3-13）；
     * - 保留唯一 `VirtualDisplay`，仅新建匹配新尺寸的 `ImageReader`，通过 `display.resize()` + `display.setSurface()` 切换目标表面；
     * - 输出脱敏整数尺寸成功/失败计数日志（不含任何像素/Key），S-C-01 可据此验证 resize 真触发且成功，杜绝「静默停流 0 崩溃假 PASS」。
     */
    private fun rebuildCapturePipeline(newWidth: Int, newHeight: Int) {
        synchronized(captureLock) {
            pendingResizeRunnable = null
            if (destroyed.get() || sessionGuard.isTerminalStopped()) return
            if (newWidth <= 0 || newHeight <= 0) return
            if (newWidth == captureContentWidth && newHeight == captureContentHeight &&
                imageReader != null && virtualDisplay != null
            ) {
                Log.i(TAG, "resize skipped same-size ${newWidth}x$newHeight")
                return
            }
            val display = virtualDisplay ?: return
            intakePaused.set(true)
            metaClearEpoch.incrementAndGet()
            latestLocalMeta = null

            val oldReader = imageReader
            runCatching { oldReader?.setOnImageAvailableListener(null, null) }
            var newReader: ImageReader? = null
            try {
                val reader = ImageReader.newInstance(newWidth, newHeight, PixelFormat.RGBA_8888, IMAGE_READER_MAX_IMAGES)
                newReader = reader
                reader.setOnImageAvailableListener(onImageAvailableListener, streamHandler)
                display.resize(newWidth, newHeight, densityDpi)
                display.setSurface(reader.surface)

                imageReader = reader
                captureContentWidth = newWidth
                captureContentHeight = newHeight
                newReader = null
                runCatching { oldReader?.close() }

                lastAcceptedFrameAtMs.set(-1L)
                lastAcceptedDHash = null
                if (sessionGuard.canDeliverFrames() && contentVisible) {
                    intakePaused.set(false)
                }
                VisionStreamRuntimeRegistry.publishStatus(
                    message = runningStatusMessage(),
                    running = isStreamSessionActive(),
                    sessionActive = isProjectionSessionAlive(),
                    intervalMs = streamIntervalMs,
                )
                Log.i(TAG, "resize rebuild OK ${newWidth}x$newHeight seq=${resizeSuccessSeq.incrementAndGet()}")
            } catch (e: Exception) {
                runCatching { newReader?.setOnImageAvailableListener(null, null) }
                runCatching { newReader?.close() }
                runCatching { oldReader?.close() }
                Log.w(TAG, "resize rebuild FAILED ${newWidth}x$newHeight (${e.javaClass.simpleName}) -> stopping stream")
                stopStreamAndReleaseProjection("共享画面尺寸更新失败（${e.javaClass.simpleName}），已停止高速流")
            }
        }
    }

    /**
     * 本机 dHash 计算入口：直接在 `Image` plane 缓冲上按固定网格读取 256 个代表像素点，
     * 不做整屏 Bitmap 拷贝（P3-15：1080×2400 下省掉每帧约 10MB 内存分配）；显式按 RGBA_8888 字节顺序 R/G/B 组装颜色，通道顺序与平台字节序无关（P3-16）。
     * 只产出哈希整数与变化时间，不生成、不缓存任何位图。
     */
    private fun computeLocalFrameDHash(image: Image): Long? {
        val plane = image.planes?.firstOrNull() ?: return null
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0 || plane.pixelStride < 3) return null
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val limit = plane.buffer.limit()
        // 缓冲长度不足时 fail-closed 丢弃该帧（绝不越界读）。
        if (rowStride <= 0 ||
            (height - 1).toLong() * rowStride.toLong() + (width - 1).toLong() * pixelStride.toLong() + 3 > limit.toLong()
        ) {
            return null
        }
        val buf = plane.buffer
        return CuaStreamPolicy.computeFastDHash(width, height) { x, y ->
            val idx = y * rowStride + x * pixelStride
            if (idx < 0 || idx + 2 >= limit) {
                0
            } else {
                val r = buf.get(idx).toInt() and 0xFF
                val g = buf.get(idx + 1).toInt() and 0xFF
                val b = buf.get(idx + 2).toInt() and 0xFF
                (r shl 16) or (g shl 8) or b
            }
        }
    }

    private fun onImageArrived(reader: ImageReader) {
        // 抓帧前即记录单调采集时间戳（必须在 acquireLatestImage 与任何像素采样之前）。
        val capturedAt = SystemClock.elapsedRealtime()
        val image: Image = try {
            reader.acquireLatestImage()
        } catch (e: Exception) {
            null
        } ?: return

        try {
            if (destroyed.get() || intakePaused.get() || !isStreamSessionActive()) return
            val interval = streamIntervalMs
            if (!CuaStreamPolicy.shouldAcceptStreamFrameAt(capturedAt, lastAcceptedFrameAtMs.get(), interval)) {
                return
            }
            val epochBefore = metaClearEpoch.get()
            val dHash = computeLocalFrameDHash(image) ?: return
            // 代次栅栏：采样期间发生 clear/暂停/resize/停流则丢弃本次元数据回写。
            if (epochBefore != metaClearEpoch.get() || destroyed.get() || intakePaused.get()) return
            val prevDHash = lastAcceptedDHash
            if (prevDHash == null || prevDHash != dHash) {
                lastVisualChangeAtElapsedMs = capturedAt
                lastAcceptedDHash = dHash
            }
            lastAcceptedFrameAtMs.set(capturedAt)
            latestLocalMeta = StreamFrameMeta(
                capturedAtElapsedMs = capturedAt,
                dHash = dHash,
                frameSeq = localFrameSeq.incrementAndGet(),
                lastVisualChangeAtElapsedMs = lastVisualChangeAtElapsedMs,
            )
        } catch (e: Exception) {
            // 单帧异常不中断整个流：fail-closed 丢弃该帧，下一节流周期自动恢复。
        } finally {
            runCatching { image.close() }
        }
    }

    private fun currentScreenSizePx(): Pair<Int, Int> {
        val wm = getSystemService(WindowManager::class.java)
        if (wm != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val rect = wm.maximumWindowMetrics.bounds
                if (rect.width() > 0 && rect.height() > 0) return rect.width() to rect.height()
            } else {
                @Suppress("DEPRECATION")
                val metrics = DisplayMetrics().apply {
                    @Suppress("DEPRECATION")
                    wm.defaultDisplay.getRealMetrics(this)
                }
                if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                    return metrics.widthPixels to metrics.heightPixels
                }
            }
        }
        val dm = resources.displayMetrics
        return (dm.widthPixels.coerceAtLeast(1)) to (dm.heightPixels.coerceAtLeast(1))
    }

    /** 一次锁内摘出的旧会话投影对象快照（R3 P2-5：后续释放只操作这份局部快照，绝不再读共享字段）。 */
    private class ProjectionObjects(
        val display: VirtualDisplay?,
        val reader: ImageReader?,
        val projection: MediaProjection?,
        val callback: MediaProjection.Callback?,
    )

    /**
     * R3 P2-5：在锁内把当前会话的投影对象整体摘出并立即清空共享字段。
     * 返回的局部快照只属于被摘出的旧会话；即使释放闭包晚于新会话启动才执行，也只会关旧对象、碰不到新会话资源。
     */
    private fun detachProjectionObjectsLocked(): ProjectionObjects = synchronized(captureLock) {
        val snapshot = ProjectionObjects(
            display = virtualDisplay,
            reader = imageReader,
            projection = mediaProjection,
            callback = registeredCallback,
        )
        virtualDisplay = null
        imageReader = null
        mediaProjection = null
        registeredCallback = null
        snapshot
    }

    /** 只释放传入的局部快照对象（VD → Reader → 按同实例 unregisterCallback → projection.stop），不读任何共享字段。 */
    private fun releaseDetachedProjectionObjects(objects: ProjectionObjects) {
        runCatching { objects.display?.release() }
        objects.reader?.let { reader ->
            runCatching { reader.setOnImageAvailableListener(null, null) }
            runCatching { reader.close() }
        }
        objects.projection?.let { projection ->
            objects.callback?.let { cb -> runCatching { projection.unregisterCallback(cb) } }
            runCatching { projection.stop() }
        }
    }

    /** P2-4：同一服务实例收到新显式令牌前的完整旧会话清理（主线程同步执行，重置门卫与释放闸门以全新单次契约接管）。 */
    private fun teardownOldSessionForRestart() {
        cancelPendingResize()
        unregisterScreenOffReceiver()
        intakePaused.set(true)
        metaClearEpoch.incrementAndGet()
        latestLocalMeta = null
        lastAcceptedDHash = null
        sessionGuard.stop()
        VisionStreamRuntimeRegistry.unregister(this, "旧高速画面流会话正在为新的显式授权让位")
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        // 已在 onStartCommand 主线程：锁内摘出旧对象后只释放这份局部快照（R3 P2-5）。
        releaseDetachedProjectionObjects(detachProjectionObjectsLocked())
        androidTeardownDone.set(false)
        sessionGuard = ScreenVisionStreamSessionGuard()
        contentVisible = true
        captureContentWidth = 0
        captureContentHeight = 0
        Log.i(TAG, "old session fully released for explicit re-auth restart")
    }

    private fun teardownResources(reason: String) {
        cancelPendingResize()
        unregisterScreenOffReceiver()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        if (androidTeardownDone.compareAndSet(false, true)) {
            // R3 P2-5：投递前先在锁内把旧对象摘到局部快照并清空共享字段，闭包只关这几个旧对象；
            // 若主线程忙、重授权 onStartCommand 先建好新会话，旧闭包随后执行也只释放旧快照，不会误拆新流（假活流）。
            val onMainThread = Looper.myLooper() == Looper.getMainLooper()
            val mainHandler = if (onMainThread) null else Handler(Looper.getMainLooper())
            DeferredReleaseScheduler.detachAndSchedule(
                lock = captureLock,
                detach = { detachProjectionObjectsLocked() },
                release = { snapshot -> releaseDetachedProjectionObjects(snapshot) },
                onCurrentThread = onMainThread,
                post = mainHandler?.let { handler -> { runnable: () -> Unit -> handler.post(runnable) } },
            )
        }
        VisionStreamRuntimeRegistry.unregister(this, reason)
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "小 D 高速画面流",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "高速画面流本机变化检测前台服务（不缓存或发送整屏画面）"
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildForegroundNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            REQUEST_CODE_OPEN_STREAM,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = Intent(this, ScreenVisionStreamService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(
            this,
            REQUEST_CODE_STOP_STREAM,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopAction = Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_close_24),
            "停止画面流",
            stopPending,
        ).build()
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_xiao_d_notification)
            .setContentTitle("小 D 高速画面流运行中")
            .setContentText("仅本机内存比对画面变化，不发送整屏画面；停止按钮会同时暂停截图外发")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(openPending)
            .addAction(stopAction)
            .build()
    }

    private fun registerScreenOffReceiver() {
        if (screenOffReceiverRegistered) return
        runCatching {
            ContextCompat.registerReceiver(
                this,
                screenOffReceiver,
                IntentFilter(Intent.ACTION_SCREEN_OFF),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            screenOffReceiverRegistered = true
        }
    }

    private fun unregisterScreenOffReceiver() {
        if (!screenOffReceiverRegistered) return
        screenOffReceiverRegistered = false
        runCatching { unregisterReceiver(screenOffReceiver) }
    }

    override fun toString(): String =
        "ScreenVisionStreamService(state=${sessionGuard.currentState()}, active=${isStreamSessionActive()})"

    companion object {
        const val ACTION_STOP = "com.xiaod.agent.action.STOP_SCREEN_VISION_STREAM"
        private const val EXTRA_INTERVAL_MS = "com.xiaod.agent.extra.STREAM_INTERVAL_MS"
        private const val NOTIFICATION_ID = 1004
        private const val CHANNEL_ID = "Channel_Screen_Vision_Stream"
        private const val REQUEST_CODE_OPEN_STREAM = 1006
        private const val REQUEST_CODE_STOP_STREAM = 1007
        private const val IMAGE_READER_MAX_IMAGES = 2
        private const val THREAD_NAME = "xiaod-vision-stream"
        private const val VIRTUAL_DISPLAY_NAME = "XiaoDVisionStream"
        private const val PREFS_NAME = "xiaod_settings"
        private const val KEY_STREAM_INTERVAL_MS = "cua_vision_stream_interval_ms"
        private const val RESIZE_DEBOUNCE_MS = 120L
        private const val TAG = "ScreenVisionStream"

        /**
         * 用户在系统录屏弹窗同意后调用：授权 Intent 仅放进进程内单次交接盒，绝不写入启动 Intent extras。
         * 服务启动后仍须先 `startForeground` 成功才消费该令牌。
         */
        fun startWithToken(context: Context, resultCode: Int, data: Intent, intervalMs: Long) {
            val offerSeq = MediaProjectionTokenHandoff.offer(resultCode, data)
            val serviceIntent = Intent(context, ScreenVisionStreamService::class.java).apply {
                putExtra(
                    EXTRA_INTERVAL_MS,
                    CuaVisionStreamTuning.clampIntervalMs(intervalMs),
                )
            }
            try {
                ContextCompat.startForegroundService(context, serviceIntent)
            } catch (e: Exception) {
                // R3 P2-4：启动失败只清本批次及更早的令牌，不误清并发签发的新授权令牌。
                MediaProjectionTokenHandoff.clearBefore(offerSeq + 1)
                VisionStreamRuntimeRegistry.publishStatus(
                    message = "无法启动高速画面流前台服务（${e.javaClass.simpleName}），未启动本地变化检测",
                    running = false,
                    sessionActive = false,
                )
            }
        }

        /** 停止高速画面流服务并释放投影会话（不隐式置隐私阻断；置阻断请走 `blockImageEgressForUserRevocation`）。 */
        fun stop(context: Context, reason: String = "高速画面流已停止") {
            // 显式停止（用户关闭视觉/切回窗口通道等）：允许全清交接盒内未消费令牌。
            MediaProjectionTokenHandoff.clearAllExplicitUserStop()
            VisionStreamRuntimeRegistry.stopStreamAndReleaseProjection(reason)
            runCatching {
                context.stopService(Intent(context, ScreenVisionStreamService::class.java))
            }
            VisionStreamRuntimeRegistry.publishStatus(
                message = reason,
                running = false,
                sessionActive = false,
            )
        }
    }
}
