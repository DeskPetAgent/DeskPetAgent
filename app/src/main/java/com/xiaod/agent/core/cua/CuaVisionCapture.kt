package com.xiaod.agent.core.cua

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.hardware.HardwareBuffer
import android.os.Build
import android.util.Base64
import androidx.annotation.RequiresApi
import androidx.core.graphics.get
import androidx.core.graphics.scale
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.floor

/**
 * 已端侧脱敏的视觉帧（唯一允许交给视觉模型的图像载体）。
 *
 * `toString()` 刻意脱敏，绝不输出 `jpegBase64`；图像数据只允许存在于内存并随请求外发，
 * 严禁写入磁盘、Room、Logcat、异常文案或聊天消息。
 */
data class SanitizedVisionFrame(
    val jpegBase64: String,
    val bitmapWidth: Int,
    val bitmapHeight: Int,
    val captureBounds: IntBounds,
    val screenWidth: Int,
    val screenHeight: Int,
    val maskedRegionCount: Int,
    val dHash: Long,
    val jpegBytesSize: Int,
    /** 只在内存中传到 HTTP 写入点，撤销再授权也不可复用上一代图像。 */
    val egressEpoch: Long = VisionStreamRuntimeRegistry.imageEgressEpoch(),
) {
    override fun toString(): String = "SanitizedVisionFrame(bitmap=${bitmapWidth}x${bitmapHeight}, " +
        "captureBounds=$captureBounds, screen=${screenWidth}x$screenHeight, " +
        "maskedRegions=$maskedRegionCount, dHash=$dHash, jpegBytes=$jpegBytesSize, jpegBase64=***)"
}

/**
 * 按需截屏结果：成功帧 / OS 级敏感窗口拦截（必须 R2 交还）/ 临时不可用（退回纯文本树）。
 * `Ready.freshPlan` 与 `Ready.freshTruncated` 为截屏完成后重新采样并与涂黑完全同源的最新脱敏计划，
 * 供编排器拼装与截图同帧的脱敏树 Prompt（避免「旧树 + 新图」错位）；默认 null 兼容纯帧构造。
 */
sealed interface VisionCaptureResult {
    data class Ready(
        val frame: SanitizedVisionFrame,
        val freshPlan: AndroidSecureMask.MaskPlan? = null,
        val freshTruncated: Boolean = false,
        /** 实际产出本帧的通道（默认无障碍窗口，保证既有构造/相等断言零变化；高速流回落窗口帧时如实标窗口）。 */
        val sourceChannel: CuaVisionCaptureChannel = CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW,
    ) : VisionCaptureResult

    /** 命中 OS FLAG_SECURE（ERROR_TAKE_SCREENSHOT_SECURE_WINDOW=6）或全黑帧 → 必须触发 R2 交还真人，绝不降级盲点。 */
    data class SecureWindowBlocked(val reason: String) : VisionCaptureResult

    /** 临时不可用（API < 34、间隔过短、超时、服务未连、窗口/前台竞态变化、编码超限等）→ fail-closed 拒发截图。 */
    data class Unavailable(val reason: String) : VisionCaptureResult
}

/**
 * 窗口级按需截屏提供者（默认空实现 fail-closed 返回 Unavailable）。
 * Android 侧由 [XiaoDAccessibilityService] 实现并经 [CuaRuntimeBridge] 桥接；JVM 单测可注入假实现。
 */
interface CuaVisionFrameProvider {
    suspend fun captureSanitizedFrame(
        plan: AndroidSecureMask.MaskPlan,
        expectedPackageName: String,
    ): VisionCaptureResult = VisionCaptureResult.Unavailable("vision_capture_not_supported")
}

/** 默认空实现：服务未连接 / 未实现时严格 fail-closed。 */
object NoopVisionFrameProvider : CuaVisionFrameProvider

/** 纯 Kotlin 窗口候选模型，供选窗逻辑 100% JVM 单测。 */
data class VisionWindowCandidate(
    val id: Int,
    val packageName: String,
    val bounds: IntBounds,
    val isActive: Boolean,
    val isApplication: Boolean,
)

/**
 * 选窗纯函数（P1-1 / 红队 P1-5 fail-closed）：
 * - `expectedPackageName` 为空或窗口包名为空时一律返回 null；
 * - 严格只接受 `isActive && isApplication && packageName == expectedPackageName` 且非空 bounds 的**唯一**窗口；
 * - 找不到期望包窗口或存在多个同包活跃窗口（无法确定与 `rootInActiveWindow` 归属同一窗）时一律返回 null，
 *   绝不跨包 fallback 或在多窗间盲选。
 */
fun selectTargetVisionWindow(
    candidates: List<VisionWindowCandidate>,
    expectedPackageName: String,
): VisionWindowCandidate? {
    val expected = expectedPackageName.trim()
    if (expected.isEmpty()) return null
    val matches = candidates.filter { candidate ->
        candidate.id >= 0 &&
            candidate.isActive &&
            candidate.isApplication &&
            candidate.packageName.isNotBlank() &&
            candidate.packageName == expected &&
            !candidate.bounds.isEmpty
    }
    return matches.singleOrNull()
}

/** 两次采样窗口 bounds 是否一致（允许 ±[tolerancePx] 像素微抖，使用 Long 防 32-bit 减法溢出）。 */
fun sameCaptureBounds(a: IntBounds, b: IntBounds, tolerancePx: Int = 2): Boolean {
    val tol = tolerancePx.coerceAtLeast(0).toLong()
    return kotlin.math.abs(a.left.toLong() - b.left.toLong()) <= tol &&
        kotlin.math.abs(a.top.toLong() - b.top.toLong()) <= tol &&
        kotlin.math.abs(a.right.toLong() - b.right.toLong()) <= tol &&
        kotlin.math.abs(a.bottom.toLong() - b.bottom.toLong()) <= tol
}

/**
 * 截图 Bitmap 尺寸与窗口 bounds 一致性检查（纵横比 + 线性尺寸差双重校验，纯函数）。
 * 线性容差封顶在 `MAX_LINEAR_GEOMETRY_TOLERANCE_PX`（16px，避免大屏 2% 达到 48px 超过 16px 遮罩安全边距），
 * 同时 `processSoftwareBitmap` 会把实际像素差并入遮罩边距，双重消除错位漏遮。
 */
fun isCaptureGeometryConsistent(
    bitmapWidth: Int,
    bitmapHeight: Int,
    captureWidth: Int,
    captureHeight: Int,
    maxRelativeTolerance: Double = 0.02,
): Boolean {
    if (bitmapWidth <= 0 || bitmapHeight <= 0 || captureWidth <= 0 || captureHeight <= 0) return false
    val leftProduct = bitmapWidth.toDouble() * captureHeight.toDouble()
    val rightProduct = bitmapHeight.toDouble() * captureWidth.toDouble()
    val baseline = maxOf(leftProduct, rightProduct).coerceAtLeast(1.0)
    if (kotlin.math.abs(leftProduct - rightProduct) / baseline > maxRelativeTolerance) return false
    val widthTol = maxOf(2.0, minOf(MAX_LINEAR_GEOMETRY_TOLERANCE_PX.toDouble(), captureWidth * maxRelativeTolerance))
    val heightTol = maxOf(2.0, minOf(MAX_LINEAR_GEOMETRY_TOLERANCE_PX.toDouble(), captureHeight * maxRelativeTolerance))
    return kotlin.math.abs(bitmapWidth.toLong() - captureWidth.toLong()) <= widthTol &&
        kotlin.math.abs(bitmapHeight.toLong() - captureHeight.toLong()) <= heightTol
}

const val MAX_LINEAR_GEOMETRY_TOLERANCE_PX = 16

/**
 * 遮罩矩形向外扩安全边距（全屏像素单位）并 clamp 到 `[0, screenWidth] x [0, screenHeight]`（纯函数，Long 算术防溢出）。
 * 空矩形直接忽略，不凭空膨胀为有效遮罩框。
 */
fun expandMaskBounds(
    bounds: List<IntBounds>,
    marginPx: Int,
    screenWidth: Int,
    screenHeight: Int,
): List<IntBounds> {
    if (screenWidth <= 0 || screenHeight <= 0) return emptyList()
    val margin = marginPx.coerceAtLeast(0).toLong()
    val maxW = screenWidth.toLong()
    val maxH = screenHeight.toLong()
    return bounds.mapNotNull { b ->
        // 直接比较边界大小（不用 b.isEmpty 的 32 位 right - left 减法，防 Int.MIN_VALUE 溢出误判为空）。
        if (b.right <= b.left || b.bottom <= b.top) return@mapNotNull null
        val left = (b.left.toLong() - margin).coerceIn(0L, maxW).toInt()
        val top = (b.top.toLong() - margin).coerceIn(0L, maxH).toInt()
        val right = (b.right.toLong() + margin).coerceIn(0L, maxW).toInt()
        val bottom = (b.bottom.toLong() + margin).coerceIn(0L, maxH).toInt()
        if (right > left && bottom > top) IntBounds(left, top, right, bottom) else null
    }.distinct()
}

/**
 * 计算本轮实际涂黑的有效遮罩集合：`plan.maskBounds` 与 `extraMaskBounds` 取并集并各外扩 `maskMarginPx`。
 * 纯 Kotlin，可在 JVM 上验证「旧位置敏感矩形 + 新位置敏感矩形同时进入最终涂黑坐标」。
 */
fun effectiveMaskBounds(
    planMaskBounds: List<IntBounds>,
    extraMaskBounds: List<IntBounds>,
    maskMarginPx: Int,
    screenWidth: Int,
    screenHeight: Int,
): List<IntBounds> = expandMaskBounds(planMaskBounds + extraMaskBounds, maskMarginPx, screenWidth, screenHeight)

const val SCREENSHOT_ERROR_INTERVAL_TIME_SHORT_CODE = 3
const val SCREENSHOT_ERROR_SECURE_WINDOW_CODE = 6
const val SCREENSHOT_CAPTURE_EXCEPTION_CODE = -1

/** OS `onFailure(errorCode)` 纯映射：6 → SecureWindowBlocked，3 → Unavailable(interval_too_short)，其余 fail-closed。 */
fun mapScreenshotFailureCode(errorCode: Int): VisionCaptureResult = when (errorCode) {
    SCREENSHOT_ERROR_SECURE_WINDOW_CODE ->
        VisionCaptureResult.SecureWindowBlocked("os_flag_secure_window")

    SCREENSHOT_ERROR_INTERVAL_TIME_SHORT_CODE ->
        VisionCaptureResult.Unavailable("interval_too_short")

    SCREENSHOT_CAPTURE_EXCEPTION_CODE ->
        VisionCaptureResult.Unavailable("capture_error:exception")

    else -> VisionCaptureResult.Unavailable("capture_error:$errorCode")
}

/** 幂等关闭 HardwareBuffer（先查 `isClosed`，避免双关异常）。 */
fun closeHardwareBufferQuietly(buffer: HardwareBuffer?) {
    if (buffer == null) return
    runCatching { if (!buffer.isClosed) buffer.close() }
}

/**
 * 截屏缓冲所有权槽（纯 Kotlin 并发容器，可 JVM 单测）：
 * 配合 `CancellableContinuation.invokeOnCancellation` 使用。内部用 `AtomicReference` + `CLOSED` 终态哨兵做 CAS：
 * - `offer` 仅在槽仍为 `EMPTY`（开放且空）且 `isActive` 时 CAS 接管所有权；若槽已 `CLOSED`（取消/超时/已认领），
 *   CAS 失败并立即由 `offer` 自行释放缓冲——消除「`isActive` 预检后、`getAndSet` 前发生取消」的指令级滞留窄口；
 * - `releaseFromSlot()` 与 `claim()` 同样以 CAS 转入 `CLOSED` 终态，任意交错下缓冲最多被释放一次、绝不丢失释放。
 */
class FrameOwnershipSlot<T>(private val onRelease: (T) -> Unit) {
    private val ref = AtomicReference<Any>(EMPTY)

    @Suppress("UNCHECKED_CAST")
    fun offer(value: T, isActive: Boolean): Boolean {
        if (!isActive) {
            onRelease(value)
            return false
        }
        while (true) {
            val current = ref.get()
            if (current !== EMPTY) {
                onRelease(value)
                return false
            }
            if (ref.compareAndSet(EMPTY, value as Any)) {
                return true
            }
        }
    }

    fun releaseFromSlot() {
        while (true) {
            val current = ref.get()
            if (current === CLOSED) return
            if (ref.compareAndSet(current, CLOSED)) {
                @Suppress("UNCHECKED_CAST")
                if (current !== EMPTY) onRelease(current as T)
                return
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun claim(): T? {
        while (true) {
            val current = ref.get()
            if (current === CLOSED) return null
            if (ref.compareAndSet(current, CLOSED)) {
                return if (current === EMPTY) null else current as T
            }
        }
    }

    private companion object {
        val EMPTY = Any()
        val CLOSED = Any()
    }
}

/**
 * 等比降采样尺寸计算（纯函数）：
 * 短边 <= 540px 且长边 <= 960px；小图不放大；非法尺寸返回 (0, 0)。
 */
fun computeDownsampleSize(
    width: Int,
    height: Int,
    maxShortSide: Int = CuaVisionGeometry.MAX_SHORT_SIDE,
    maxLongSide: Int = CuaVisionGeometry.MAX_LONG_SIDE,
): Pair<Int, Int> {
    if (width <= 0 || height <= 0 || maxShortSide <= 0 || maxLongSide <= 0) return 0 to 0
    val shortSide = minOf(width, height)
    val longSide = maxOf(width, height)
    val scale = minOf(
        1.0,
        maxShortSide.toDouble() / shortSide.toDouble(),
        maxLongSide.toDouble() / longSide.toDouble(),
    )
    if (scale >= 1.0) return width to height
    val scaledWidth = floor(width * scale + 1e-6).toInt().coerceAtLeast(1)
    val scaledHeight = floor(height * scale + 1e-6).toInt().coerceAtLeast(1)
    return scaledWidth to scaledHeight
}

object CuaVisionGeometry {
    const val MAX_SHORT_SIDE = 540
    const val MAX_LONG_SIDE = 960
    const val BLACK_GRID = 12
    const val BLACK_CHANNEL_MAX = 4
    const val BLACK_RATIO_PERCENT = 99
    const val INNER_BLACK_RATIO_PERCENT = 92
}

/**
 * 全黑帧 12×12 均匀网格采样判定（纯 Kotlin，Long 算术防 32-bit 溢出）：
 * - 全屏 144 点中 >= 99% 满足 r/g/b <= 4 即判全黑；
 * - 同时校验剔除四周系统栏/手势条带后的内区 10×10（100 点）内容子网格：若内区 >= 92% 为黑，
 *   也 fail-closed 判为受保护黑帧（防止状态栏/导航条 2 个亮像素或内嵌 `SurfaceView.setSecure(true)` 绕过全黑拦截）。
 */
fun isAllBlackFrame(width: Int, height: Int, pixelAt: (Int, Int) -> Int): Boolean {
    if (width <= 0 || height <= 0) return false
    val grid = CuaVisionGeometry.BLACK_GRID
    val total = grid * grid
    var blackCount = 0
    var innerTotal = 0
    var innerBlackCount = 0
    val grid2L = 2L * grid.toLong()
    for (row in 0 until grid) {
        val y = (((2L * row + 1L) * height.toLong()) / grid2L).toInt().coerceIn(0, height - 1)
        val inInnerRow = row in 1 until (grid - 1)
        for (col in 0 until grid) {
            val x = (((2L * col + 1L) * width.toLong()) / grid2L).toInt().coerceIn(0, width - 1)
            val pixel = pixelAt(x, y)
            val r = (pixel shr 16) and 0xFF
            val g = (pixel shr 8) and 0xFF
            val b = pixel and 0xFF
            val isBlack = r <= CuaVisionGeometry.BLACK_CHANNEL_MAX &&
                g <= CuaVisionGeometry.BLACK_CHANNEL_MAX &&
                b <= CuaVisionGeometry.BLACK_CHANNEL_MAX
            if (isBlack) blackCount += 1
            if (inInnerRow && col in 1 until (grid - 1)) {
                innerTotal += 1
                if (isBlack) innerBlackCount += 1
            }
        }
    }
    val fullBlack = blackCount * 100 >= total * CuaVisionGeometry.BLACK_RATIO_PERCENT
    val innerBlack = innerTotal > 0 && innerBlackCount * 100 >= innerTotal * CuaVisionGeometry.INNER_BLACK_RATIO_PERCENT
    return fullBlack || innerBlack
}

/** ARGB 像素数组版本的全黑帧判定（供 JVM 单测直接调用，Long 乘法防溢出）。 */
fun isAllBlackFrameFromArgb(pixels: IntArray, width: Int, height: Int): Boolean {
    if (width <= 0 || height <= 0 || pixels.size.toLong() < width.toLong() * height.toLong()) return false
    return isAllBlackFrame(width, height) { x, y -> pixels[y * width + x] }
}

object CuaVisionFrameSanitizer {
    const val JPEG_QUALITY_PRIMARY = 75
    const val JPEG_QUALITY_FALLBACK = 55
    const val MAX_JPEG_BYTES = 256 * 1024
    const val JPEG_MIME = "image/jpeg"

    /** 同包滚动期新旧遮罩并集涂黑的全屏像素安全外扩边距。 */
    const val MASK_MARGIN_PX = 16

    /** 返回这些原因时窗口/前台发生了竞态变化，编排器应重新采样而非拿旧树文本调模型。 */
    private val REOBSERVE_REASONS: Set<String> = setOf(
        "target_window_mismatch",
        "window_changed",
        "window_bounds_changed",
        "foreground_package_changed",
        "screen_resample_failed",
        "bitmap_window_size_mismatch",
    )

    fun shouldReobserveAfterUnavailable(reason: String): Boolean = reason in REOBSERVE_REASONS

    /**
     * 前置预检：同时校验期望包名非空、脱敏计划包名与期望包名一致、系统权限包、敏感标志。
     * 返回 null 表示允许继续；非 null 为拒绝原因。
     */
    fun precheckPlan(plan: AndroidSecureMask.MaskPlan, expectedPackageName: String): String? {
        val expected = expectedPackageName.trim()
        if (expected.isEmpty()) return "expected_package_blank"
        val screen = plan.maskedScreen
        if (screen.normalizedPackage != expected) return "package_mismatch"
        // 权限包优先返回固定原因码 system_permission_dialog（保持既有调用方与码值契约不变）；
        // 同时 sanitizeScreen 已将其 requiresHumanTakeover 置 true，使树层与图层同样 0 外发。
        if (CuaVisionFallbackPolicy.isSystemPermissionPackage(expected) ||
            CuaVisionFallbackPolicy.isSystemPermissionPackage(screen.normalizedPackage)
        ) {
            return "system_permission_dialog"
        }
        if (plan.requiresHumanTakeover) {
            return "sensitive_plan:${plan.sensitiveKind?.name?.lowercase() ?: "human_takeover"}"
        }
        if (!plan.captureAllowed) return "capture_not_allowed"
        if (plan.blackoutRequired) return "blackout_required"
        if (screen.isSecureWindow) return "secure_window"
        return null
    }

    /**
     * 纯 Kotlin 外发闸门评估：返回 null 表示 `CuaVisionEgressGate` 放行（且非 fail-closed 黑帧/未确认），
     * 返回非 null 表示必须立即中止并丢弃帧（绝不进入 `renderForModel`）。
     */
    fun evaluateEgress(
        plan: AndroidSecureMask.MaskPlan,
        transform: AndroidSecureMask.ScreenToBitmapTransform,
        frameAllBlack: Boolean,
        flagSecureConfirmed: Boolean,
        geometryConsistent: Boolean = true,
    ): VisionCaptureResult? {
        if (!geometryConsistent) return VisionCaptureResult.Unavailable("bitmap_window_size_mismatch")
        val gate = CuaVisionEgressGate.decide(
            plan = plan,
            transform = transform,
            frameAvailable = true,
            frameAllBlack = frameAllBlack,
            flagSecureConfirmed = flagSecureConfirmed,
        )
        val failClosedSecure = CuaCaptureFailClosed.resolveIsSecureWindow(
            blackFrame = frameAllBlack,
            captureFailed = false,
            flagSecureConfirmed = flagSecureConfirmed,
            flagSecure = false,
        )
        if (failClosedSecure) {
            return if (frameAllBlack) {
                VisionCaptureResult.SecureWindowBlocked("black_frame_detected")
            } else {
                VisionCaptureResult.Unavailable("flag_secure_unconfirmed")
            }
        }
        if (gate is CuaVisionEgressGate.EgressDecision.Reject) {
            return mapGateReject(gate.reason)
        }
        return null
    }

    /**
     * API 34+ 窗口级截屏结果封装：最先进入 `hardwareBuffer` 的 `try/finally` 关闭保护，
     * 包装并复制软件 ARGB_8888 后立即关闭 buffer 并回收硬件包装位图，再交给 [processSoftwareBitmap]。
     */
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    fun sanitizeScreenshot(
        plan: AndroidSecureMask.MaskPlan,
        screenshot: AccessibilityService.ScreenshotResult,
        windowBounds: IntBounds,
        screenWidth: Int,
        screenHeight: Int,
        flagSecureConfirmed: Boolean,
        expectedPackageName: String = plan.maskedScreen.normalizedPackage,
        extraMaskBounds: List<IntBounds> = emptyList(),
        maskMarginPx: Int = 0,
    ): VisionCaptureResult {
        val hardwareBuffer = runCatching { screenshot.hardwareBuffer }.getOrNull()
            ?: return VisionCaptureResult.Unavailable("hardware_buffer_unavailable")
        val colorSpace = runCatching { screenshot.colorSpace }.getOrNull()
        var bufferClosed = false
        var softwareBitmap: Bitmap? = null
        try {
            var hardwareBitmap: Bitmap? = null
            try {
                hardwareBitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, colorSpace)
                    ?: return VisionCaptureResult.Unavailable("wrap_hardware_buffer_failed")
                softwareBitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                    ?: return VisionCaptureResult.Unavailable("bitmap_copy_failed")
            } catch (e: Exception) {
                return VisionCaptureResult.Unavailable("wrap_bitmap_error:${e.javaClass.simpleName}")
            } finally {
                bufferClosed = true
                closeHardwareBufferQuietly(hardwareBuffer)
                recycleQuietly(hardwareBitmap)
            }
            return processSoftwareBitmap(
                plan = plan,
                softwareBitmap = softwareBitmap,
                windowBounds = windowBounds,
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                flagSecureConfirmed = flagSecureConfirmed,
                expectedPackageName = expectedPackageName,
                extraMaskBounds = extraMaskBounds,
                maskMarginPx = maskMarginPx,
            )
        } finally {
            if (!bufferClosed) closeHardwareBufferQuietly(hardwareBuffer)
            recycleQuietly(softwareBitmap)
        }
    }

    /**
     * 软件位图脱敏编码核心（Android 仪器测试可直接注入合成 Bitmap 覆盖）：
     * 调用方负责传入位图的生命周期（本函数不回收 `softwareBitmap`），内部中间位图全部 `finally` 回收。
     * 顺序：precheck → 几何一致性 → 全黑采样 → 缩放 → 用实际缩放后尺寸构造唯一 transform →
     * `evaluateEgress`（内部调 `CuaVisionEgressGate.decide`）放行 → 唯一一次 `renderForModel` 涂黑 → JPEG 75/55 封顶。
     */
    fun processSoftwareBitmap(
        plan: AndroidSecureMask.MaskPlan,
        softwareBitmap: Bitmap,
        windowBounds: IntBounds,
        screenWidth: Int,
        screenHeight: Int,
        flagSecureConfirmed: Boolean,
        expectedPackageName: String = plan.maskedScreen.normalizedPackage,
        extraMaskBounds: List<IntBounds> = emptyList(),
        maskMarginPx: Int = 0,
    ): VisionCaptureResult {
        precheckPlan(plan, expectedPackageName)?.let { reason ->
            return when (reason) {
                "package_mismatch", "expected_package_blank" ->
                    VisionCaptureResult.Unavailable("target_window_mismatch")

                else -> VisionCaptureResult.SecureWindowBlocked(reason)
            }
        }
        if (softwareBitmap.isRecycled) return VisionCaptureResult.Unavailable("bitmap_recycled")
        if (screenWidth <= 0 || screenHeight <= 0) return VisionCaptureResult.Unavailable("screen_size_invalid")
        if (windowBounds.isEmpty) return VisionCaptureResult.Unavailable("window_bounds_invalid")
        val geometryConsistent = isCaptureGeometryConsistent(
            bitmapWidth = softwareBitmap.width,
            bitmapHeight = softwareBitmap.height,
            captureWidth = windowBounds.width,
            captureHeight = windowBounds.height,
        )
        if (!geometryConsistent) return VisionCaptureResult.Unavailable("bitmap_window_size_mismatch")

        var scaledBitmap: Bitmap? = null
        var maskedBitmap: Bitmap? = null
        try {
            val allBlack = isAllBlackFrame(softwareBitmap.width, softwareBitmap.height) { x, y -> softwareBitmap[x, y] }
            val (scaledWidth, scaledHeight) = computeDownsampleSize(softwareBitmap.width, softwareBitmap.height)
            if (scaledWidth <= 0 || scaledHeight <= 0) return VisionCaptureResult.Unavailable("downsample_invalid")
            scaledBitmap = if (softwareBitmap.width == scaledWidth && softwareBitmap.height == scaledHeight) {
                softwareBitmap
            } else {
                softwareBitmap.scale(scaledWidth, scaledHeight, true)
            }
            // 唯一可信 transform：直接使用最终缩放位图实际尺寸与窗口裁切参数，并在 renderForModel 前一次性强校验。
            val transform = AndroidSecureMask.ScreenToBitmapTransform(
                sourceWidth = screenWidth,
                sourceHeight = screenHeight,
                bitmapWidth = scaledBitmap.width,
                bitmapHeight = scaledBitmap.height,
                captureLeft = windowBounds.left,
                captureTop = windowBounds.top,
                captureWidth = windowBounds.width,
                captureHeight = windowBounds.height,
            )
            val rejection = evaluateEgress(
                plan = plan,
                transform = transform,
                frameAllBlack = allBlack,
                flagSecureConfirmed = flagSecureConfirmed,
            )
            if (rejection != null) return rejection
            // 涂黑集合 = 截屏后新树 maskBounds ∪ 截屏前旧树 extraMaskBounds（各外扩安全边距 + 实际几何像素差，防滚动与微小尺寸差漏遮）。
            val geomDelta = maxOf(
                kotlin.math.abs(softwareBitmap.width - windowBounds.width),
                kotlin.math.abs(softwareBitmap.height - windowBounds.height),
            )
            val effectiveMargin = maskMarginPx.coerceAtLeast(0) + geomDelta
            val mergedBounds = effectiveMaskBounds(
                planMaskBounds = plan.maskBounds,
                extraMaskBounds = extraMaskBounds,
                maskMarginPx = effectiveMargin,
                screenWidth = screenWidth,
                screenHeight = screenHeight,
            )
            val renderPlan = if (mergedBounds == plan.maskBounds) plan else plan.copy(maskBounds = mergedBounds)
            maskedBitmap = AndroidSecureMask.renderForModel(renderPlan, scaledBitmap, transform)
            val maskedRegions = mergedBounds.count {
                AndroidSecureMask.mapScreenBoundsToBitmap(it, transform) != null
            }
            val dHash = computeDHash(maskedBitmap)
            val firstJpeg = compressJpeg(maskedBitmap, JPEG_QUALITY_PRIMARY)
                ?: return VisionCaptureResult.Unavailable("jpeg_encode_failed")
            val jpegBytes = if (firstJpeg.size <= MAX_JPEG_BYTES) {
                firstJpeg
            } else {
                val secondJpeg = compressJpeg(maskedBitmap, JPEG_QUALITY_FALLBACK)
                    ?: return VisionCaptureResult.Unavailable("jpeg_encode_failed")
                if (secondJpeg.size <= MAX_JPEG_BYTES) {
                    secondJpeg
                } else {
                    return VisionCaptureResult.Unavailable("jpeg_payload_too_large")
                }
            }
            val base64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
            return VisionCaptureResult.Ready(
                frame = SanitizedVisionFrame(
                    jpegBase64 = base64,
                    bitmapWidth = scaledBitmap.width,
                    bitmapHeight = scaledBitmap.height,
                    captureBounds = windowBounds,
                    screenWidth = screenWidth,
                    screenHeight = screenHeight,
                    maskedRegionCount = maskedRegions,
                    dHash = dHash,
                    jpegBytesSize = jpegBytes.size,
                ),
            )
        } catch (e: Exception) {
            return VisionCaptureResult.Unavailable("sanitize_error:${e.javaClass.simpleName}")
        } finally {
            if (scaledBitmap !== softwareBitmap) recycleQuietly(scaledBitmap)
            recycleQuietly(maskedBitmap)
        }
    }

    private fun mapGateReject(reason: String): VisionCaptureResult = when (reason) {
        "secure_window", "capture_not_allowed", "blackout_required", "can_send_to_model_false" ->
            VisionCaptureResult.SecureWindowBlocked(reason)

        "black_frame" -> VisionCaptureResult.SecureWindowBlocked("black_frame_detected")
        else -> VisionCaptureResult.Unavailable(reason)
    }

    private fun compressJpeg(bitmap: Bitmap, quality: Int): ByteArray? {
        val output = ByteArrayOutputStream()
        val ok = runCatching {
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, output)
        }.getOrDefault(false)
        return if (ok) output.toByteArray() else null
    }

    private fun computeDHash(bitmap: Bitmap): Long {
        val tiny = bitmap.scale(VisionFrameHash.GRID_SIZE, VisionFrameHash.GRID_SIZE, true)
        try {
            val pixels = IntArray(VisionFrameHash.GRID_SIZE * VisionFrameHash.GRID_SIZE)
            tiny.getPixels(pixels, 0, VisionFrameHash.GRID_SIZE, 0, 0, VisionFrameHash.GRID_SIZE, VisionFrameHash.GRID_SIZE)
            return VisionFrameHash.computeDHash(pixels, VisionFrameHash.GRID_SIZE, VisionFrameHash.GRID_SIZE)
        } finally {
            if (tiny !== bitmap) recycleQuietly(tiny)
        }
    }

    private fun recycleQuietly(bitmap: Bitmap?) {
        if (bitmap == null) return
        if (runCatching { bitmap.isRecycled }.getOrDefault(true)) return
        runCatching { bitmap.recycle() }
    }
}
