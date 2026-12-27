package com.xiaod.agent.core.cua

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * 小 D 无障碍服务（薄 Android 适配层）。
 *
 * 职责边界：
 * - 从 `rootInActiveWindow` 安全提取可见 [RawUiNode]（过滤不可见节点、防环引用、防超大树 OOM、
 *   处理 IllegalStateException / 空 root，**不保留过期 AccessibilityNodeInfo 引用**）；
 * - 仅记录窗口变化事件时间戳用于防抖稳定等待（不缓存/不打印任何事件文本载荷）；
 * - 把压缩后的快照交给纯 Kotlin 的 [AccessibilityTreeCompressor]；
 * - 作为 [CuaScreenProvider] / [CuaActionDriver] 的真实实现（优先无障碍点击/滚动，降级真实手势并挂起等回调）；
 * - 生命周期硬停：onUnbind / onInterrupt / ACTION_SCREEN_OFF 立即回调上层编排器停循环、清缓冲、
 *   调用 [GuideOverlayRenderer.clearImmediately]。
 *
 * 说明：本服务默认读取无障碍文本树；仅在视觉开关开启且通过脱敏/安全闸门（[CuaVisionEgressGate]）时按需截取窗口核验帧。
 * `UiScreenSnapshot.isSecureWindow` 在真实截屏黑帧/受保护回调时置 true，文本树下的密码框/支付页/权限弹窗由 [AndroidSecureMask] 与权限包策略判定交还。
 */
class XiaoDAccessibilityService : AccessibilityService(), CuaScreenProvider, CuaActionDriver, CuaVisionFrameProvider {

    private val revisionCounter = AtomicLong(0L)
    private val lastWindowEventElapsedMs = AtomicLong(0L)
    private val visionCaptureThrottle = CuaVisionFrameThrottle()

    /** 仅缓存最近窗口事件的包名（绝不缓存事件 text/contentDescription 等文本载荷）。 */
    @Volatile
    private var lastWindowEventPackage: String? = null
    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                hardStop(CuaLifecycleGuard.Trigger.SCREEN_OFF)
            }
        }
    }

    @Volatile
    private var receiverRegistered = false

    @Volatile
    private var guard: CuaLifecycleGuard? = null

    @Volatile
    private var guide: GuideOverlayRenderer? = null

    @Volatile
    private var turnBuffer: CuaTurnBuffer = CuaTurnBuffer()

    override fun onServiceConnected() {
        super.onServiceConnected()
        val renderer = GuideOverlayRenderer(this)
        guide = renderer
        guard = CuaLifecycleGuard(
            guide = renderer,
            turnBuffer = turnBuffer,
            loopCanceller = { onHardStopListener?.invoke(lastTrigger) },
        )
        runCatching {
            ContextCompat.registerReceiver(
                this,
                screenOffReceiver,
                IntentFilter(Intent.ACTION_SCREEN_OFF),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
        }
        instance = this
        _connected.value = true
    }

    override fun onUnbind(intent: Intent?): Boolean {
        unregisterScreenOffSafely()
        guide?.clearImmediately()
        // F6-2 / 并发 P2-1：仅属于当前活跃实例时才触发全局 hardStop 并清空连接态，
        // 避免旧实例迟到销毁误杀新绑定实例上正在执行的 CUA 任务，也避免 onUnbind+onDestroy 双重触发。
        if (instance === this) {
            hardStop(CuaLifecycleGuard.Trigger.ON_UNBIND)
            instance = null
            _connected.value = false
        }
        return super.onUnbind(intent)
    }

    override fun onInterrupt() {
        hardStop(CuaLifecycleGuard.Trigger.ON_INTERRUPT)
    }

    /**
     * 刻意不读取、不缓存、不打印任何事件文本载荷（绝不触碰事件文本字段）；仅记录窗口变化包名与单调时间戳。
     */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val type = event?.eventType ?: return
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
            type == AccessibilityEvent.TYPE_WINDOWS_CHANGED
        ) {
            val pkg = runCatching { event.packageName?.toString() }.getOrNull()?.trim().orEmpty()
            if (pkg.isNotEmpty()) lastWindowEventPackage = pkg
            lastWindowEventElapsedMs.set(SystemClock.elapsedRealtime())
        }
    }

    /**
     * 冷启动前台包名探针（三级回退）：
     * 1. `rootInActiveWindow?.packageName`（临时根节点用完 recycle）；
     * 2. `windows` 中活跃 `TYPE_APPLICATION` 窗口根节点包名（用完 recycle）；
     * 3. 5 秒内有效的最近窗口事件包名（仅包名，不含任何事件文本）。
     */
    fun currentForegroundPackage(): String? {
        val root = runCatching { rootInActiveWindow }.getOrNull()
        if (root != null) {
            try {
                val pkg = runCatching { root.packageName?.toString()?.trim() }.getOrNull()
                if (!pkg.isNullOrEmpty()) return pkg
            } finally {
                recycleNodeQuietly(root)
            }
        }

        val appWindows = runCatching {
            windows?.filter { it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.orEmpty()
        }.getOrDefault(emptyList())
        for (window in appWindows) {
            val windowRoot = runCatching { window.root }.getOrNull() ?: continue
            try {
                val pkg = runCatching { windowRoot.packageName?.toString()?.trim() }.getOrNull()
                if (!pkg.isNullOrEmpty()) return pkg
            } finally {
                recycleNodeQuietly(windowRoot)
            }
        }

        val lastAt = lastWindowEventElapsedMs.get()
        val age = SystemClock.elapsedRealtime() - lastAt
        if (lastAt > 0L && age in 0L..FOREGROUND_EVENT_MAX_AGE_MS) {
            return lastWindowEventPackage
        }
        return null
    }

    override fun onDestroy() {
        unregisterScreenOffSafely()
        guide?.clearImmediately()
        if (instance === this) {
            hardStop(CuaLifecycleGuard.Trigger.ON_UNBIND)
            instance = null
            _connected.value = false
        }
        super.onDestroy()
    }

    @Volatile
    private var lastTrigger: CuaLifecycleGuard.Trigger = CuaLifecycleGuard.Trigger.EMERGENCY_STOP

    /** 用户急停 / 息屏 / 解绑 / 任务取消时硬停，同步通知上层编排器取消活跃协程与待确认项。 */
    fun hardStop(trigger: CuaLifecycleGuard.Trigger): CuaLifecycleGuard.HardStopReport? {
        lastTrigger = trigger
        val report = guard?.hardStop(trigger)
        // 即使 guard.running 为 false，也通知上层编排器确保活跃协程与待确认注册表被彻底清理。
        onHardStopListener?.invoke(trigger)
        return report
    }

    /** 落点高亮渲染器（仅在服务存活时可用）。 */
    fun guideRenderer(): CuaGuideRenderer? = guide

    private fun unregisterScreenOffSafely() {
        if (!receiverRegistered) return
        receiverRegistered = false
        runCatching { unregisterReceiver(screenOffReceiver) }
    }

    // —— CuaScreenProvider ——

    override suspend fun captureLatest(): UiScreenSnapshot? = capture()

    override suspend fun captureResult(): CompressedScreenResult? = captureCompressedResult()

    override suspend fun awaitWindowStability(quietWindowMs: Long, maxWaitMs: Long) {
        val start = SystemClock.elapsedRealtime()
        val deadline = start + maxWaitMs.coerceAtLeast(quietWindowMs)
        delay(INITIAL_SETTLE_DELAY_MS)
        while (SystemClock.elapsedRealtime() < deadline) {
            val quietFor = SystemClock.elapsedRealtime() - lastWindowEventElapsedMs.get()
            if (quietFor >= quietWindowMs) return
            delay(STABILITY_POLL_MS)
        }
    }

    /** 采样一次当前前台快照；取不到 root 时返回 null（上层 fail-closed）。 */
    fun capture(): UiScreenSnapshot? = captureCompressedResult()?.snapshot

    /** 返回完整压缩结果（含 truncated / droppedNodeCount），供只读核对与摘要使用。 */
    fun captureCompressedResult(): CompressedScreenResult? = captureCompressedResultForWindow(expectedWindowId = null)

    /**
     * 按可选窗口 ID 采集压缩树；当 `expectedWindowId != null` 时强制校验 `root.windowId == expectedWindowId`，
     * 防止同包多活跃窗场景下把 A 窗截图与 B 窗无障碍树错配脱敏（红队 P1-5）。
     */
    private fun captureCompressedResultForWindow(expectedWindowId: Int?): CompressedScreenResult? {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return null
        if (expectedWindowId != null) {
            val rootWinId = runCatching { root.windowId }.getOrDefault(-1)
            if (rootWinId != expectedWindowId) {
                recycleNodeQuietly(root)
                return null
            }
        }
        val pkg = runCatching { root.packageName?.toString().orEmpty() }.getOrDefault("")
        val rawTruncated = booleanArrayOf(false)
        // B6 + 红队 P1-4：无障碍树读取异常直接 fail-closed 返回 null；原始树触达深度/节点上限时明确透传 truncated=true。
        val raw = try {
            runCatching {
                toRawNode(
                    root,
                    depth = 1,
                    visited = identitySet(),
                    isRoot = true,
                    budget = intArrayOf(0),
                    truncatedOut = rawTruncated,
                )
            }.getOrNull()
        } finally {
            recycleNodeQuietly(root)
        } ?: return null
        val imeVisible = runCatching {
            windows?.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } == true
        }.getOrDefault(false)
        val windowTitle = runCatching {
            windows?.firstOrNull { it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                ?.title?.toString().orEmpty()
        }.getOrDefault("")
        val meta = RawScreenMeta(
            packageName = pkg,
            windowTitle = windowTitle,
            screenWidth = screenWidthPx(),
            screenHeight = screenHeightPx(),
            // 纯无障碍树文本采样未截屏；敏感界面/密码键盘/付款页由 AndroidSecureMask.detectSensitiveScreen 判定。
            isSecureWindow = false,
            keyboardVisible = imeVisible,
            keyboardIsPassword = false,
            capturedAtMs = System.currentTimeMillis(),
        )
        val revision = ScreenRevision(revisionCounter.incrementAndGet())
        val compressed = AccessibilityTreeCompressor.compress(raw, meta, revision)
        val result = if (rawTruncated[0] && !compressed.truncated) {
            compressed.copy(truncated = true)
        } else {
            compressed
        }
        if (!CuaScreenSanity.isUsableForModel(
                rawPresent = true,
                nodeCount = result.snapshot.nodes.size,
                packageName = pkg,
            )
        ) {
            return null
        }
        return result
    }

    // —— CuaVisionFrameProvider（API 34+ 窗口级按需截屏 + 严格 fail-closed 脱敏） ——

    override suspend fun captureSanitizedFrame(
        plan: AndroidSecureMask.MaskPlan,
        expectedPackageName: String,
    ): VisionCaptureResult {
        val expected = expectedPackageName.trim()
        // 前置预检：期望包名非空且与 plan 同源；敏感界面 / 系统权限弹窗连截屏 API 都不得触发。
        CuaVisionFrameSanitizer.precheckPlan(plan, expected)?.let { reason ->
            return when (reason) {
                "package_mismatch", "expected_package_blank" ->
                    VisionCaptureResult.Unavailable("target_window_mismatch")

                else -> VisionCaptureResult.SecureWindowBlocked(reason)
            }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // API < 34 无法获得 OS 单窗 FLAG_SECURE 校验回调：直接 fail-closed 退回纯文本树，
            // 放在 collectActiveAppWindowCandidates 之前以避免低版本无效 Binder IPC 与误触发 reobserve。
            return VisionCaptureResult.Unavailable("api_below_34_flag_secure_unconfirmed")
        }
        val screenWidth = screenWidthPx()
        val screenHeight = screenHeightPx()
        if (screenWidth <= 0 || screenHeight <= 0) {
            return VisionCaptureResult.Unavailable("screen_size_invalid")
        }
        // 严格只选期望包名的唯一活跃应用窗口：找不到 / 多同包活跃窗 / 跨包一律返回 null，绝不跨包 fallback。
        val window = selectTargetVisionWindow(collectActiveAppWindowCandidates(), expected)
            ?: return VisionCaptureResult.Unavailable("target_window_mismatch")
        // 选窗后按窗口实际包名再 precheck 一次。
        CuaVisionFrameSanitizer.precheckPlan(plan, window.packageName)?.let { reason ->
            return VisionCaptureResult.SecureWindowBlocked(reason)
        }
        var retryAttempt = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!visionCaptureThrottle.tryAcquire()) {
                return VisionCaptureResult.Unavailable("interval_too_short")
            }
            val outcome = captureWindowScreenshotApi34(window, expected, plan)
            val failureReason = (outcome as? VisionCaptureResult.Unavailable)?.reason
            val backoffMs = if (failureReason != null) {
                CuaIntervalShortBackoffPolicy.nextBackoffDelayMs(failureReason, retryAttempt)
            } else {
                null
            }
            if (backoffMs == null) return outcome
            // 收到系统 ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT(3) 时退避 360ms 后仅重试一次，绝不崩溃。
            retryAttempt += 1
            delay(backoffMs)
            currentCoroutineContext().ensureActive()
        }
    }

    /** 高速画面流帧提取所需的窗口事件单调时间戳（`SystemClock.elapsedRealtime` 同源时钟）。 */
    fun windowEventTimestampMs(): Long = lastWindowEventElapsedMs.get()

    /**
     * 高速画面流同帧无障碍树核验采样（薄封装，复用阶段 B 压缩与敏感遮罩）：
     * 优先按唯一目标窗口 ID 采集压缩树防止同包多窗错配，并附带当前窗口事件时间戳与目标窗屏幕 bounds。
     */
    fun sampleStreamTreeContext(expectedPackageName: String): CuaStreamPolicy.StreamTreeContext? {
        val expected = expectedPackageName.trim()
        if (expected.isEmpty()) return null
        val eventTs = lastWindowEventElapsedMs.get()
        val targetWindow = selectTargetVisionWindow(collectActiveAppWindowCandidates(), expected)
        val fgPkg = currentForegroundPackage().orEmpty()
        val compressed = if (targetWindow != null) {
            captureCompressedResultForWindow(expectedWindowId = targetWindow.id)
        } else {
            captureCompressedResultForWindow(expectedWindowId = null)
        } ?: return null
        val plan = AndroidSecureMask.sanitizeScreen(compressed.snapshot)
        return CuaStreamPolicy.StreamTreeContext(
            plan = plan,
            truncated = compressed.truncated,
            lastWindowEventElapsedMs = eventTs,
            targetWindowBounds = targetWindow?.bounds,
            screenWidth = compressed.snapshot.screenWidth,
            screenHeight = compressed.snapshot.screenHeight,
            foregroundPackage = fgPkg,
        )
    }

    private fun collectActiveAppWindowCandidates(): List<VisionWindowCandidate> {
        val allWindows = runCatching { windows }.getOrNull().orEmpty()
        val candidates = ArrayList<VisionWindowCandidate>(allWindows.size)
        for (window in allWindows) {
            val isApp = runCatching {
                window.type == AccessibilityWindowInfo.TYPE_APPLICATION
            }.getOrDefault(false)
            if (!isApp) continue
            val isActive = runCatching { window.isActive }.getOrDefault(false)
            val rect = Rect()
            runCatching { window.getBoundsInScreen(rect) }
            val windowId = runCatching { window.id }.getOrDefault(-1)
            val root = runCatching { window.root }.getOrNull()
            val pkg = try {
                runCatching { root?.packageName?.toString()?.trim().orEmpty() }.getOrDefault("")
            } finally {
                root?.let { recycleNodeQuietly(it) }
            }
            candidates.add(
                VisionWindowCandidate(
                    id = windowId,
                    packageName = pkg,
                    bounds = IntBounds(rect.left, rect.top, rect.right, rect.bottom),
                    isActive = isActive,
                    isApplication = isApp,
                ),
            )
        }
        return candidates
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private suspend fun captureWindowScreenshotApi34(
        window: VisionWindowCandidate,
        expectedPackageName: String,
        preCapturePlan: AndroidSecureMask.MaskPlan,
    ): VisionCaptureResult {
        // 所有权槽 + invokeOnCancellation：覆盖「onSuccess resume 成功但外层 Job 抢先取消/超时」的交接窗口，
        // 任何未被消费者 claim 的 ScreenshotResult 都由释放路径幂等关闭其 hardwareBuffer。
        // 截屏前记录窗口内容变化时间戳，用于捕获 T0→T0.5→T1 同包高速滚动/瞬态弹窗 TOCTOU（红队 P2-3）。
        val eventTsBefore = lastWindowEventElapsedMs.get()
        val slot = FrameOwnershipSlot<AccessibilityService.ScreenshotResult> { shot ->
            closeHardwareBufferQuietly(runCatching { shot.hardwareBuffer }.getOrNull())
        }
        val screenshot: AccessibilityService.ScreenshotResult
        try {
            val callbackResult: Any? = withTimeoutOrNull(VISION_CAPTURE_TIMEOUT_MS) {
                withContext(Dispatchers.Main.immediate) {
                    suspendCancellableCoroutine<Any> { cont ->
                        cont.invokeOnCancellation { slot.releaseFromSlot() }
                        val callback = object : AccessibilityService.TakeScreenshotCallback {
                            override fun onSuccess(screenshotResult: AccessibilityService.ScreenshotResult) {
                                if (slot.offer(screenshotResult, cont.isActive)) {
                                    cont.resume(screenshotResult)
                                }
                            }

                            override fun onFailure(errorCode: Int) {
                                if (cont.isActive) cont.resume(errorCode)
                            }
                        }
                        val accepted = runCatching {
                            takeScreenshotOfWindow(window.id, mainExecutor, callback)
                        }.isSuccess
                        if (!accepted && cont.isActive) cont.resume(SCREENSHOT_CAPTURE_EXCEPTION_CODE)
                    }
                }
            }
            if (callbackResult == null) return VisionCaptureResult.Unavailable("capture_error:timeout")
            if (callbackResult is Int) return mapScreenshotFailureCode(callbackResult)
            val candidate = callbackResult as? AccessibilityService.ScreenshotResult
                ?: return VisionCaptureResult.Unavailable("capture_error:exception")
            if (slot.claim() !== candidate) {
                closeHardwareBufferQuietly(runCatching { candidate.hardwareBuffer }.getOrNull())
                return VisionCaptureResult.Unavailable("capture_error:cancelled_before_consume")
            }
            screenshot = candidate
        } finally {
            slot.releaseFromSlot()
        }

        return try {
            // 红队 P2-3：截屏期间若发生窗口内容变化（如高速滚动/瞬态弹窗），保守丢弃本帧交编排器稳定后重采。
            if (lastWindowEventElapsedMs.get() != eventTsBefore) {
                return VisionCaptureResult.Unavailable("window_changed")
            }
            // 截屏返回后实时复核窗口 id / 包名 / bounds 未变（防止截到 A 途中切到 B 却用 A 几何涂黑）。
            val currentWindow = selectTargetVisionWindow(
                collectActiveAppWindowCandidates(),
                expectedPackageName,
            ) ?: return VisionCaptureResult.Unavailable("window_changed")
            if (currentWindow.id != window.id) {
                return VisionCaptureResult.Unavailable("window_changed")
            }
            if (!sameCaptureBounds(currentWindow.bounds, window.bounds, tolerancePx = 2)) {
                return VisionCaptureResult.Unavailable("window_bounds_changed")
            }
            // 截屏后按同一 window.id 重采样无障碍树与最新 MaskPlan（红队 P1-5 杜绝同包多窗错配）。
            val freshResult = captureCompressedResultForWindow(expectedWindowId = window.id)
                ?: return VisionCaptureResult.Unavailable("screen_resample_failed")
            val freshSnapshot = freshResult.snapshot
            val freshPkg = freshSnapshot.normalizedPackage
            if (CuaVisionFallbackPolicy.isSystemPermissionPackage(freshPkg)) {
                return VisionCaptureResult.SecureWindowBlocked("system_permission_dialog")
            }
            if (freshPkg != expectedPackageName) {
                return VisionCaptureResult.Unavailable("foreground_package_changed")
            }
            // 红队 P1-4：若树被截断（原始上限或压缩上限），尾部可能丢了敏感节点，fail-closed 拒绝外发截图。
            if (freshResult.truncated) {
                return VisionCaptureResult.Unavailable("screen_truncated")
            }
            val freshPlan = AndroidSecureMask.sanitizeScreen(freshSnapshot)
            CuaVisionFrameSanitizer.precheckPlan(freshPlan, expectedPackageName)?.let { reason ->
                return when (reason) {
                    "package_mismatch", "expected_package_blank" ->
                        VisionCaptureResult.Unavailable("target_window_mismatch")

                    else -> VisionCaptureResult.SecureWindowBlocked(reason)
                }
            }
            // 若截屏前后敏感节点区域出现/消失/位移，说明内容发生滚动或跳变，交编排器稳定后重采。
            if (preCapturePlan.maskBounds != freshPlan.maskBounds) {
                return VisionCaptureResult.Unavailable("window_changed")
            }
            when (
                val sanitized = CuaVisionFrameSanitizer.sanitizeScreenshot(
                    plan = freshPlan,
                    screenshot = screenshot,
                    windowBounds = currentWindow.bounds,
                    screenWidth = freshSnapshot.screenWidth,
                    screenHeight = freshSnapshot.screenHeight,
                    flagSecureConfirmed = true,
                    expectedPackageName = expectedPackageName,
                    // T0 截屏像素与 T1 freshPlan 之间若发生同包滚动：旧树遮罩 ∪ 新树遮罩并外扩 16px 联合涂黑。
                    extraMaskBounds = preCapturePlan.maskBounds,
                    maskMarginPx = CuaVisionFrameSanitizer.MASK_MARGIN_PX,
                )
            ) {
                is VisionCaptureResult.Ready -> sanitized.copy(
                    freshPlan = freshPlan,
                    freshTruncated = freshResult.truncated,
                )

                is VisionCaptureResult.SecureWindowBlocked -> sanitized
                is VisionCaptureResult.Unavailable -> sanitized
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            VisionCaptureResult.Unavailable("capture_error:exception")
        } finally {
            // 幂等兜底：若 sanitizer 已关闭则 isClosed=true 不再操作；否则确保释放。
            closeHardwareBufferQuietly(runCatching { screenshot.hardwareBuffer }.getOrNull())
        }
    }

    // —— CuaActionDriver ——

    override suspend fun click(node: UiNodeItem): CuaDriverResult {
        if (!node.enabled) return CuaDriverResult.Failed("target_node_disabled")
        // P2-F：TapNode 找不到匹配的实时节点必须诚实失败，去掉按旧快照坐标盲点降级（坐标点击只留给 TapPoint）。
        val live = findLiveNode(node) ?: return CuaDriverResult.Failed("target_node_missing")
        return try {
            if (!runCatching { live.isEnabled }.getOrDefault(false)) {
                return CuaDriverResult.Failed("target_node_disabled")
            }
            val performed = runCatching { live.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
            if (performed) {
                CuaDriverResult.Ok
            } else {
                // 实时节点已精准匹配（文案/viewId/bounds 一致）但微信/东财等自定义容器 ACTION_CLICK 返回 false：
                // 仅对该实时节点刚刚重新读取的坐标中心派发手势，绝不用旧快照坐标盲点。
                val rect = Rect()
                runCatching { live.getBoundsInScreen(rect) }
                if (rect.width() <= 0 || rect.height() <= 0) {
                    CuaDriverResult.Failed("click_not_performed")
                } else {
                    tapAt(rect.centerX(), rect.centerY())
                }
            }
        } finally {
            recycleNodeQuietly(live)
        }
    }

    override suspend fun tapPoint(x: Int, y: Int): CuaDriverResult = tapAt(x, y)

    override suspend fun scroll(direction: ScrollDirection, amount: Float): CuaDriverResult {
        val root = runCatching { rootInActiveWindow }.getOrNull()
            ?: return CuaDriverResult.Failed("root_unavailable")
        val vertical = direction == ScrollDirection.UP || direction == ScrollDirection.DOWN
        val candidates = ArrayList<ScrollCandidate>()
        collectScrollableCandidates(root, depth = 1, visited = identitySet(), out = candidates)
        // P2-F：按方向轴筛选滚动容器（up/down 优先竖向、left/right 优先横向），找不到再降级真实滑动手势。
        val preferred = candidates.filter {
            if (vertical) it.bounds.height >= it.bounds.width else it.bounds.width > it.bounds.height
        }
        val chosen = (preferred.ifEmpty { candidates }).maxByOrNull {
            it.bounds.width.toLong() * it.bounds.height.toLong()
        }
        candidates.forEach { candidate ->
            if (candidate !== chosen) recycleNodeQuietly(candidate.node)
        }
        val action = when (direction) {
            ScrollDirection.UP, ScrollDirection.LEFT -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            ScrollDirection.DOWN, ScrollDirection.RIGHT -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        }
        val centerX: Int
        val centerY: Int
        if (chosen != null) {
            centerX = chosen.bounds.centerX
            centerY = chosen.bounds.centerY
            val performed = try {
                runCatching { chosen.node.performAction(action) }.getOrDefault(false)
            } finally {
                recycleNodeQuietly(chosen.node)
            }
            if (performed) return CuaDriverResult.Ok
        } else {
            centerX = screenWidthPx() / 2
            centerY = screenHeightPx() / 2
        }
        // 降级真实滑动手势（适配 Compose LazyColumn / WebView / Flutter / 东方财富等自绘滚动容器）
        return swipeGesture(direction, amount.coerceIn(0.15f, 0.85f), centerX, centerY)
    }

    override suspend fun back(): CuaDriverResult = nav(NavTarget.BACK)

    override suspend fun tapText(node: UiNodeItem): CuaDriverResult = click(node)

    override suspend fun nav(target: NavTarget): CuaDriverResult {
        val action = when (target) {
            NavTarget.HOME -> GLOBAL_ACTION_HOME
            NavTarget.BACK -> GLOBAL_ACTION_BACK
            NavTarget.RECENTS -> GLOBAL_ACTION_RECENTS
        }
        val performed = runCatching { performGlobalAction(action) }.getOrDefault(false)
        return if (performed) {
            CuaDriverResult.Ok
        } else {
            CuaDriverResult.Failed(if (target == NavTarget.BACK) "back_not_performed" else "global_nav_not_performed:${target.wire}")
        }
    }

    override suspend fun typeText(node: UiNodeItem, text: String): CuaDriverResult {
        if (!node.enabled) return CuaDriverResult.Failed("target_node_disabled")
        if (!node.editable) return CuaDriverResult.Failed("target_node_not_editable")
        val live = findLiveNode(node) ?: return CuaDriverResult.Failed("target_node_missing")
        return try {
            if (!runCatching { live.isEnabled }.getOrDefault(false)) {
                return CuaDriverResult.Failed("target_node_disabled")
            }
            if (!runCatching { live.isEditable }.getOrDefault(false)) {
                return CuaDriverResult.Failed("target_node_not_editable")
            }
            val args = android.os.Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            val performed = runCatching {
                live.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }.getOrDefault(false)
            if (performed) CuaDriverResult.Ok else CuaDriverResult.Failed("set_text_not_performed")
        } finally {
            recycleNodeQuietly(live)
        }
    }

    private suspend fun tapAt(x: Int, y: Int): CuaDriverResult {
        if (x < 0 || y < 0) return CuaDriverResult.Failed("invalid_coordinates")
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, TAP_DURATION_MS))
            .build()
        return dispatchAndAwaitGesture(gesture)
    }

    private suspend fun swipeGesture(
        direction: ScrollDirection,
        amount: Float,
        centerX: Int,
        centerY: Int,
    ): CuaDriverResult {
        val width = screenWidthPx()
        val height = screenHeightPx()
        if (width <= 0 || height <= 0) return CuaDriverResult.Failed("screen_size_unknown")
        val cx = centerX.toFloat()
        val cy = centerY.toFloat()
        val dy = (height * 0.60f * amount).coerceAtLeast(80f)
        val dx = (width * 0.60f * amount).coerceAtLeast(80f)
        val (startX, startY, endX, endY) = when (direction) {
            // DOWN = 向下浏览更多内容 → 手指从下往上滑
            ScrollDirection.DOWN -> Quad(cx, (cy + dy / 2f).coerceIn(40f, height - 40f), cx, (cy - dy / 2f).coerceIn(40f, height - 40f))
            // UP = 向上回到顶部 → 手指从上往下滑
            ScrollDirection.UP -> Quad(cx, (cy - dy / 2f).coerceIn(40f, height - 40f), cx, (cy + dy / 2f).coerceIn(40f, height - 40f))
            // RIGHT = 向右看更多 → 手指从右往左滑
            ScrollDirection.RIGHT -> Quad((cx + dx / 2f).coerceIn(40f, width - 40f), cy, (cx - dx / 2f).coerceIn(40f, width - 40f), cy)
            // LEFT = 向左看 → 手指从左往右滑
            ScrollDirection.LEFT -> Quad((cx - dx / 2f).coerceIn(40f, width - 40f), cy, (cx + dx / 2f).coerceIn(40f, width - 40f), cy)
        }
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val duration = (220L + (amount * 180f).roundToInt()).coerceIn(220L, 420L)
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, duration))
            .build()
        return dispatchAndAwaitGesture(gesture)
    }

    private suspend fun dispatchAndAwaitGesture(gesture: GestureDescription): CuaDriverResult {
        val completed = withTimeoutOrNull(GESTURE_TIMEOUT_MS) {
            suspendCancellableCoroutine<Boolean> { cont ->
                val callback = object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                }
                val accepted = runCatching { dispatchGesture(gesture, callback, null) }.getOrDefault(false)
                if (!accepted && cont.isActive) {
                    cont.resume(false)
                }
            }
        }
        return when (completed) {
            true -> CuaDriverResult.Ok
            false -> CuaDriverResult.Failed("gesture_cancelled_or_rejected")
            null -> CuaDriverResult.Failed("gesture_timeout")
        }
    }

    /**
     * 按 bounds 容差（±8px）+ viewId/文案 在当前树重新定位目标节点；
     * 未选中的候选副本在返回前统一 recycle，返回的节点由调用方用完后 recycle。
     */
    private fun findLiveNode(targetNode: UiNodeItem): AccessibilityNodeInfo? {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return null
        val matches = ArrayList<Pair<Int, AccessibilityNodeInfo>>()
        collectMatchingNodes(root, targetNode, depth = 1, visited = identitySet(), out = matches)
        if (matches.isEmpty()) return null
        val best = matches.maxByOrNull { it.first }!!.second
        matches.forEach { (_, node) ->
            if (node !== best) recycleNodeQuietly(node)
        }
        return best
    }

    /** 不匹配的节点副本在递归返回前回收；匹配的节点保留在 out 中由 findLiveNode 统一处理。 */
    private fun collectMatchingNodes(
        node: AccessibilityNodeInfo,
        target: UiNodeItem,
        depth: Int,
        visited: MutableSet<AccessibilityNodeInfo>,
        out: MutableList<Pair<Int, AccessibilityNodeInfo>>,
    ) {
        if (depth > AccessibilityTreeCompressor.MAX_TREE_DEPTH) {
            recycleNodeQuietly(node)
            return
        }
        if (!visited.add(node)) {
            recycleNodeQuietly(node)
            return
        }
        var kept = false
        val rect = Rect()
        runCatching { node.getBoundsInScreen(rect) }
        if (boundsNear(rect, target.bounds)) {
            val strippedId = AccessibilityTreeCompressor.stripViewIdPrefix(node.viewIdResourceName.orEmpty())
            val liveText = node.text?.toString().orEmpty()
            val liveDesc = node.contentDescription?.toString().orEmpty()
            val idOk = target.viewId.isEmpty() || strippedId == target.viewId
            // 可点击容器的 text 是子树聚合文案，与实时节点自身 text 不可直接比对，仅对叶子节点做文案校验。
            val textOk = target.childCount > 0 ||
                ((target.text.isEmpty() || liveText == target.text) &&
                    (target.contentDescription.isEmpty() || liveDesc == target.contentDescription))
            if (idOk && textOk) {
                var score = 1
                if (node.isClickable == target.clickable) score += 4
                if (node.isEditable == target.editable) score += 4
                if (target.viewId.isNotEmpty() && strippedId == target.viewId) score += 6
                if (target.className.isNotEmpty() && node.className?.toString() == target.className) score += 2
                out.add(score to node)
                kept = true
            }
        }
        val childCount = runCatching { node.childCount }.getOrDefault(0)
        for (index in 0 until childCount) {
            val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
            collectMatchingNodes(child, target, depth + 1, visited, out)
        }
        if (!kept) recycleNodeQuietly(node)
    }

    private fun boundsNear(rect: Rect, bounds: IntBounds): Boolean {
        fun close(a: Int, b: Int) = kotlin.math.abs(a - b) <= NODE_MATCH_TOLERANCE_PX
        return close(rect.left, bounds.left) && close(rect.top, bounds.top) &&
            close(rect.right, bounds.right) && close(rect.bottom, bounds.bottom)
    }

    private data class ScrollCandidate(
        val node: AccessibilityNodeInfo,
        val bounds: IntBounds,
    )

    /** 收集可滚动容器候选；非滚动节点副本在遍历完子节点后回收，滚动节点保留给调用方统一处理。 */
    private fun collectScrollableCandidates(
        node: AccessibilityNodeInfo,
        depth: Int,
        visited: MutableSet<AccessibilityNodeInfo>,
        out: MutableList<ScrollCandidate>,
    ) {
        if (depth > AccessibilityTreeCompressor.MAX_TREE_DEPTH) {
            recycleNodeQuietly(node)
            return
        }
        if (!visited.add(node)) {
            recycleNodeQuietly(node)
            return
        }
        val rect = Rect()
        runCatching { node.getBoundsInScreen(rect) }
        val scrollable = runCatching { node.isScrollable && node.isVisibleToUser }.getOrDefault(false)
        if (scrollable) {
            out.add(ScrollCandidate(node, IntBounds(rect.left, rect.top, rect.right, rect.bottom)))
        }
        val childCount = runCatching { node.childCount }.getOrDefault(0)
        for (index in 0 until childCount) {
            val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
            collectScrollableCandidates(child, depth + 1, visited, out)
        }
        if (!scrollable) recycleNodeQuietly(node)
    }

    private fun toRawNode(
        node: AccessibilityNodeInfo,
        depth: Int,
        visited: MutableSet<AccessibilityNodeInfo>,
        isRoot: Boolean,
        budget: IntArray,
        truncatedOut: BooleanArray,
    ): RawUiNode? {
        if (depth > AccessibilityTreeCompressor.MAX_TREE_DEPTH) {
            truncatedOut[0] = true
            return null
        }
        // B6 + 红队 P1-4：原始递归总节点硬上限，触达上限必须标 truncatedOut=true 透传给上层 fail-closed。
        if (budget[0] >= MAX_RAW_NODE_BUDGET) {
            truncatedOut[0] = true
            return null
        }
        if (!visited.add(node)) return null
        budget[0] += 1
        // 丢弃不可见节点（如屏外 Tab、隐藏弹层），但根节点放行以免部分 ROM 根容器漏标 visible。
        if (!isRoot && !runCatching { node.isVisibleToUser }.getOrDefault(true)) return null
        val rect = Rect()
        runCatching { node.getBoundsInScreen(rect) }
        val children = ArrayList<RawUiNode>()
        val childCount = runCatching { node.childCount }.getOrDefault(0)
        for (index in 0 until childCount) {
            val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
            try {
                val raw = toRawNode(
                    child,
                    depth + 1,
                    visited,
                    isRoot = false,
                    budget = budget,
                    truncatedOut = truncatedOut,
                ) ?: continue
                children.add(raw)
            } finally {
                recycleNodeQuietly(child)
            }
        }
        return RawUiNode(
            text = node.text?.toString().orEmpty(),
            contentDescription = node.contentDescription?.toString().orEmpty(),
            viewId = node.viewIdResourceName.orEmpty(),
            className = node.className?.toString().orEmpty(),
            packageName = node.packageName?.toString().orEmpty(),
            bounds = IntBounds(rect.left, rect.top, rect.right, rect.bottom),
            clickable = node.isClickable,
            scrollable = node.isScrollable,
            editable = node.isEditable,
            enabled = node.isEnabled,
            isPassword = node.isPassword,
            children = children,
        )
    }

    private fun identitySet(): MutableSet<AccessibilityNodeInfo> =
        Collections.newSetFromMap(IdentityHashMap<AccessibilityNodeInfo, Boolean>())

    private fun screenWidthPx(): Int = metrics().widthPixels

    private fun screenHeightPx(): Int = metrics().heightPixels

    private fun metrics(): DisplayMetrics {
        val windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            return DisplayMetrics().apply {
                widthPixels = bounds.width()
                heightPixels = bounds.height()
            }
        }
        @Suppress("DEPRECATION")
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        return metrics
    }

    private data class Quad(val x1: Float, val y1: Float, val x2: Float, val y2: Float)

    companion object {
        private const val TAP_DURATION_MS = 60L
        private const val GESTURE_TIMEOUT_MS = 2_000L
        private const val INITIAL_SETTLE_DELAY_MS = 180L
        private const val STABILITY_POLL_MS = 80L
        private const val NODE_MATCH_TOLERANCE_PX = 8
        private const val MAX_RAW_NODE_BUDGET = 2_000
        private const val FOREGROUND_EVENT_MAX_AGE_MS = 5_000L
        private const val VISION_CAPTURE_TIMEOUT_MS = 2_000L

        @Volatile
        private var instance: XiaoDAccessibilityService? = null

        private val _connected = MutableStateFlow(false)

        /** 无障碍服务实例连接状态：onServiceConnected 置 true，onUnbind/onDestroy（仅本实例）置 false。 */
        val connected: StateFlow<Boolean> = _connected.asStateFlow()

        /** 由 AppGraph 装配：收到息屏/解绑/打断/急停时同步取消上层 CUA 编排器活跃循环。 */
        @Volatile
        var onHardStopListener: ((CuaLifecycleGuard.Trigger) -> Unit)? = null

        /** 服务是否实时存活（供权限状态展示与 fail-closed 判定）。 */
        fun isConnected(): Boolean = instance != null

        fun current(): XiaoDAccessibilityService? = instance
    }
}
