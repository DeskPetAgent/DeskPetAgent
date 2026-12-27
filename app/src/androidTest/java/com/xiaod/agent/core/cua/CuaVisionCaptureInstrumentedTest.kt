package com.xiaod.agent.core.cua

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.hardware.HardwareBuffer
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Skydive 阶段 B 截屏脱敏管线 Android 仪器测试。
 *
 * 离线修复阶段**仅编译（assembleDebugAndroidTest）**；上机执行须用户书面授权并按 S-00/S-01 前置核对。
 * 不实例化包私有构造的 `ScreenshotResult`（避免 hidden API 反射），而是直接对解耦后的
 * `CuaVisionFrameSanitizer.processSoftwareBitmap` 注入真实合成软件 Bitmap 验证像素级脱敏与外发闸门。
 */
@RunWith(AndroidJUnit4::class)
class CuaVisionCaptureInstrumentedTest {

    private fun solidBitmap(width: Int, height: Int, color: Int): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    private fun plan(
        pkg: String = "com.demo.app",
        nodes: List<UiNodeItem>,
        title: String = "订单详情",
        screenWidth: Int = 1080,
        screenHeight: Int = 2400,
    ) = AndroidSecureMask.sanitizeScreen(
        UiScreenSnapshot(
            packageName = pkg,
            screenRevision = ScreenRevision(1L),
            nodes = nodes,
            windowTitle = title,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
        ),
    )

    private fun assertPixelRed(
        bitmap: Bitmap,
        x: Int,
        y: Int,
        predicate: (Int) -> Boolean,
        label: String,
    ) {
        val red = Color.red(bitmap.getPixel(x, y))
        assertTrue("$label at ($x,$y) red=$red", predicate(red))
    }

    @Test
    fun windowSelectorAndOsErrorCodeMappingOnDevice() {
        val other = VisionWindowCandidate(1, "com.other.app", IntBounds(0, 0, 1080, 2400), true, true)
        val expected = VisionWindowCandidate(2, "com.demo.app", IntBounds(0, 0, 1080, 2400), true, true)
        assertNull(selectTargetVisionWindow(listOf(other), "com.demo.app"))
        assertEquals(2, selectTargetVisionWindow(listOf(other, expected), "com.demo.app")?.id)
        assertEquals(
            VisionCaptureResult.SecureWindowBlocked("os_flag_secure_window"),
            mapScreenshotFailureCode(6),
        )
        assertEquals(
            VisionCaptureResult.Unavailable("interval_too_short"),
            mapScreenshotFailureCode(3),
        )
    }

    @Test
    fun realHardwareBufferClosesIdempotently() {
        val usage = HardwareBuffer.USAGE_CPU_READ_OFTEN or HardwareBuffer.USAGE_CPU_WRITE_OFTEN
        Assume.assumeTrue(
            "device must support RGBA_8888 hardware buffer for test",
            HardwareBuffer.isSupported(32, 32, HardwareBuffer.RGBA_8888, 1, usage),
        )
        val direct = HardwareBuffer.create(32, 32, HardwareBuffer.RGBA_8888, 1, usage)
        try {
            assertFalse(direct.isClosed)
            closeHardwareBufferQuietly(direct)
            assertTrue(direct.isClosed)
            // 幂等二次调用不得抛异常。
            closeHardwareBufferQuietly(direct)
        } finally {
            direct.close()
        }

        val viaSlot = HardwareBuffer.create(32, 32, HardwareBuffer.RGBA_8888, 1, usage)
        val slot = FrameOwnershipSlot<HardwareBuffer> { closeHardwareBufferQuietly(it) }
        assertTrue(slot.offer(viaSlot, isActive = true))
        slot.releaseFromSlot()
        assertTrue(viaSlot.isClosed)
        assertNull(slot.claim())
        // 槽进入 CLOSED 后迟到 offer 必须被拒并立即释放传入缓冲（不滞留）。
        val lateAfterClose = HardwareBuffer.create(32, 32, HardwareBuffer.RGBA_8888, 1, usage)
        assertFalse(slot.offer(lateAfterClose, isActive = true))
        assertTrue(lateAfterClose.isClosed)
    }

    @Test
    fun allBlackBitmapIsBlockedBeforeEncoding() {
        // 输入位图与 windowBounds / screen 保持 1:1（540x1200），保证几何线性尺寸校验通过，进入全黑判定。
        val bitmap = solidBitmap(540, 1200, Color.BLACK)
        try {
            val p = plan(
                nodes = listOf(UiNodeItem(id = 1, text = "首页", bounds = IntBounds(0, 0, 200, 80))),
                screenWidth = 540,
                screenHeight = 1200,
            )
            val result = CuaVisionFrameSanitizer.processSoftwareBitmap(
                plan = p,
                softwareBitmap = bitmap,
                windowBounds = IntBounds(0, 0, 540, 1200),
                screenWidth = 540,
                screenHeight = 1200,
                flagSecureConfirmed = true,
                expectedPackageName = "com.demo.app",
            )
            assertTrue("全黑帧必须 SecureWindowBlocked: $result", result is VisionCaptureResult.SecureWindowBlocked)
            assertEquals("black_frame_detected", (result as VisionCaptureResult.SecureWindowBlocked).reason)
            assertFalse(bitmap.isRecycled)
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    @Test
    fun rejectCasesNeverProduceReadyFrame() {
        val bitmap = solidBitmap(540, 1200, Color.WHITE)
        try {
            val p = plan(
                nodes = listOf(UiNodeItem(id = 1, text = "首页", bounds = IntBounds(0, 0, 200, 80))),
                screenWidth = 540,
                screenHeight = 1200,
            )
            val fullWindow = IntBounds(0, 0, 540, 1200)
            val unconfirmed = CuaVisionFrameSanitizer.processSoftwareBitmap(
                p, bitmap, fullWindow, 540, 1200, flagSecureConfirmed = false, expectedPackageName = "com.demo.app",
            )
            assertTrue(unconfirmed is VisionCaptureResult.Unavailable)
            assertEquals("flag_secure_unconfirmed", (unconfirmed as VisionCaptureResult.Unavailable).reason)

            // 纵横比与线性尺寸均不符（540x1200 图配 500x1200 窗）→ Unavailable，不生成外发帧。
            val mismatch = CuaVisionFrameSanitizer.processSoftwareBitmap(
                p,
                bitmap,
                IntBounds(0, 0, 500, 1200),
                540,
                1200,
                flagSecureConfirmed = true,
                expectedPackageName = "com.demo.app",
            )
            assertTrue(mismatch is VisionCaptureResult.Unavailable)
            assertEquals("bitmap_window_size_mismatch", (mismatch as VisionCaptureResult.Unavailable).reason)

            // 用 A 的旧 plan 去截 B 包名 → precheck 直接拒绝，0 Ready。
            val wrongPkg = CuaVisionFrameSanitizer.processSoftwareBitmap(
                p, bitmap, fullWindow, 540, 1200, flagSecureConfirmed = true, expectedPackageName = "com.other.app",
            )
            assertTrue(wrongPkg is VisionCaptureResult.Unavailable)
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    @Test
    fun sensitiveBankCardRegionIsBlackInJpeg() {
        // 19 位卡号命中节点级 BANK_CARD 脱敏，不触发整屏收银台锁定（plan.captureAllowed=true）。
        // 关键：bitmap 540x960 + windowBounds(0,0,540,960) + screen 540x960 → scale=1.0 不触发降采样，期望坐标 1:1。
        val sensitiveBounds = IntBounds(100, 200, 260, 300)
        val bitmap = solidBitmap(540, 960, Color.WHITE)
        var decoded: Bitmap? = null
        try {
            val p = plan(
                nodes = listOf(UiNodeItem(id = 1, text = "6222021234567890123", bounds = sensitiveBounds)),
                screenWidth = 540,
                screenHeight = 960,
            )
            assertTrue("前置确认：普通敏感字段计划允许截屏但需涂黑", p.captureAllowed)
            assertFalse(p.requiresHumanTakeover)
            assertEquals(1, p.maskBounds.size)

            val result = CuaVisionFrameSanitizer.processSoftwareBitmap(
                plan = p,
                softwareBitmap = bitmap,
                windowBounds = IntBounds(0, 0, 540, 960),
                screenWidth = 540,
                screenHeight = 960,
                flagSecureConfirmed = true,
                expectedPackageName = "com.demo.app",
            )
            assertTrue("预期脱敏成功帧，实际为 $result", result is VisionCaptureResult.Ready)
            val frame = (result as VisionCaptureResult.Ready).frame
            assertEquals(540, frame.bitmapWidth)
            assertEquals(960, frame.bitmapHeight)
            assertEquals(1, frame.maskedRegionCount)
            assertTrue(frame.jpegBytesSize in 1..(CuaVisionFrameSanitizer.MAX_JPEG_BYTES))
            assertFalse(frame.toString().contains(frame.jpegBase64))

            val bytes = Base64.decode(frame.jpegBase64, Base64.DEFAULT)
            decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            assertNotNull(decoded)
            val out = decoded!!
            assertEquals(540, out.width)
            assertEquals(960, out.height)
            // 1:1 黑框为 [100,200,260,300]：中心黑 + 框外上下左右 8px（留足 JPEG 压缩过渡余量）白。
            assertPixelRed(out, 180, 250, { it < 20 }, "敏感卡号区域中心必须涂黑")
            assertPixelRed(out, 180, 192, { it > 235 }, "黑框上方框外 8px 必须为白")
            assertPixelRed(out, 180, 308, { it > 235 }, "黑框下方框外 8px 必须为白")
            assertPixelRed(out, 92, 250, { it > 235 }, "黑框左方框外 8px 必须为白")
            assertPixelRed(out, 268, 250, { it > 235 }, "黑框右方框外 8px 必须为白")
        } finally {
            decoded?.let { if (!it.isRecycled) it.recycle() }
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    @Test
    fun oldAndNewMaskBoundsUnionCoversScrolledRegionInJpeg() {
        // 模拟 T0 截屏时卡号在 oldBounds=(100,500,260,600)，T1 重采树时同包页面已上滚 200px 到 newBounds=(100,300,260,400)。
        val oldBounds = IntBounds(100, 500, 260, 600)
        val newBounds = IntBounds(100, 300, 260, 400)
        val bitmap = solidBitmap(540, 960, Color.WHITE)
        var decoded: Bitmap? = null
        try {
            val freshPlan = plan(
                nodes = listOf(UiNodeItem(id = 1, text = "6222021234567890123", bounds = newBounds)),
                screenWidth = 540,
                screenHeight = 960,
            )
            val result = CuaVisionFrameSanitizer.processSoftwareBitmap(
                plan = freshPlan,
                softwareBitmap = bitmap,
                windowBounds = IntBounds(0, 0, 540, 960),
                screenWidth = 540,
                screenHeight = 960,
                flagSecureConfirmed = true,
                expectedPackageName = "com.demo.app",
                extraMaskBounds = listOf(oldBounds),
                maskMarginPx = CuaVisionFrameSanitizer.MASK_MARGIN_PX,
            )
            assertTrue("预期并集涂黑成功帧，实际为 $result", result is VisionCaptureResult.Ready)
            val frame = (result as VisionCaptureResult.Ready).frame
            assertEquals(540, frame.bitmapWidth)
            assertEquals(960, frame.bitmapHeight)
            assertEquals(2, frame.maskedRegionCount)

            val bytes = Base64.decode(frame.jpegBase64, Base64.DEFAULT)
            decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            assertNotNull(decoded)
            val out = decoded!!
            // 外扩 16px 后两块黑框分别为 [84,284,276,416] 与 [84,484,276,616]。
            assertPixelRed(out, 180, 350, { it < 20 }, "新位置（freshPlan）卡号区域中心必须涂黑")
            assertPixelRed(out, 180, 550, { it < 20 }, "旧位置（截屏 T0 像素）卡号区域中心必须同步涂黑")
            assertPixelRed(out, 90, 290, { it < 20 }, "新位置外扩左上内缘必须覆盖")
            assertPixelRed(out, 90, 490, { it < 20 }, "旧位置外扩左上内缘必须覆盖")
            // 两块框中间间隔带（y=450 距两边均 34px）与两侧远处必须为白。
            assertPixelRed(out, 180, 450, { it > 235 }, "两块黑框之间的间隔带不得被误涂黑")
            assertPixelRed(out, 40, 350, { it > 235 }, "新黑框左侧远处必须为白")
            assertPixelRed(out, 310, 350, { it > 235 }, "新黑框右侧远处必须为白")
            assertPixelRed(out, 180, 260, { it > 235 }, "新黑框上方远处必须为白")
            assertPixelRed(out, 180, 640, { it > 235 }, "旧黑框下方远处必须为白")
        } finally {
            decoded?.let { if (!it.isRecycled) it.recycle() }
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }
}
