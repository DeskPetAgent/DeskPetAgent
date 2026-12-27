package com.xiaod.agent.core.cua

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Skydive 阶段 B 整改新增纯 JVM 覆盖：
 * P1-1 选窗禁跨包 fallback、P2-2 几何/外发闸门纯评估、错误码 6/3 分流、
 * P2-6 缓冲所有权槽取消竞态模型、视觉 RIL 输出有效性。
 */
class CuaVisionCapturePolicyTest {

    private fun plan(
        pkg: String = "com.demo.app",
        nodes: List<UiNodeItem> = listOf(
            UiNodeItem(id = 1, text = "首页", clickable = true, bounds = IntBounds(0, 0, 200, 100)),
        ),
    ) = AndroidSecureMask.sanitizeScreen(
        UiScreenSnapshot(
            packageName = pkg,
            screenRevision = ScreenRevision(1L),
            nodes = nodes,
            screenWidth = 1080,
            screenHeight = 2400,
        ),
    )

    private fun candidate(
        id: Int,
        pkg: String,
        isActive: Boolean = true,
        isApp: Boolean = true,
        bounds: IntBounds = IntBounds(0, 0, 1080, 2400),
    ) = VisionWindowCandidate(
        id = id,
        packageName = pkg,
        bounds = bounds,
        isActive = isActive,
        isApplication = isApp,
    )

    @Test
    fun `window selector never falls back to another package or blank package`() {
        val otherB = candidate(id = 1, pkg = "com.other.b")
        val blankPkg = candidate(id = 2, pkg = "")
        val permissionPkg = candidate(id = 3, pkg = "com.android.permissioncontroller")
        val targetA = candidate(id = 4, pkg = "com.demo.app")

        // 即使其它窗口排在前面，也只选期望包窗口。
        assertEquals(
            4,
            selectTargetVisionWindow(listOf(otherB, blankPkg, permissionPkg, targetA), "com.demo.app")?.id,
        )
        // 期望包不在活跃窗口中：返回 null，绝不返回 otherB / 权限窗口 / 空白包窗口。
        assertNull(selectTargetVisionWindow(listOf(otherB, blankPkg, permissionPkg), "com.demo.app"))
        // root 读不到包名（pkg=""）的期望窗口也拒绝。
        val blankExpectedWindow = candidate(id = 5, pkg = "")
        assertNull(selectTargetVisionWindow(listOf(blankExpectedWindow), "com.demo.app"))
        // expected 为空一律 null。
        assertNull(selectTargetVisionWindow(listOf(otherB, targetA), ""))
        assertNull(selectTargetVisionWindow(listOf(otherB), "  "))
        // 非 active / 非应用窗口 / 空 bounds 拒绝。
        assertNull(selectTargetVisionWindow(listOf(candidate(6, "com.demo.app", isActive = false)), "com.demo.app"))
        assertNull(selectTargetVisionWindow(listOf(candidate(7, "com.demo.app", isApp = false)), "com.demo.app"))
        assertNull(
            selectTargetVisionWindow(
                listOf(candidate(8, "com.demo.app", bounds = IntBounds(0, 0, 0, 0))),
                "com.demo.app",
            ),
        )
        // 分屏/双活跃时同名窗口不成立但权限窗口活跃：绝不选权限窗口当 expected。
        assertNull(
            selectTargetVisionWindow(
                listOf(permissionPkg, candidate(9, "com.other")),
                "com.demo.app",
            ),
        )
        // v5 多窗口安全：同包存在多个活跃应用窗口（如弹窗/子浮层）时 fail-closed 返回 null，防错选窗口。
        assertNull(
            selectTargetVisionWindow(
                listOf(candidate(10, "com.demo.app"), candidate(11, "com.demo.app")),
                "com.demo.app",
            ),
        )
    }

    @Test
    fun `geometry consistency and window bounds tolerance checks`() {
        assertTrue(isCaptureGeometryConsistent(1080, 2400, 1080, 2400))
        assertTrue(isCaptureGeometryConsistent(535, 1190, 540, 1200))
        // 作用于降采样前的 OS 原始窗口截图：0.4x 缩放尺寸（432x960）不再是合法原始截图尺寸，线性尺寸校验拒绝。
        assertFalse(isCaptureGeometryConsistent(432, 960, 1080, 2400))
        assertFalse(isCaptureGeometryConsistent(1080, 2400, 2400, 1080))
        assertFalse(isCaptureGeometryConsistent(500, 1200, 1080, 2400))
        assertFalse(isCaptureGeometryConsistent(0, 1200, 1080, 2400))
        assertFalse(isCaptureGeometryConsistent(1080, 2400, 0, 2400))
        // 同纵横比（交叉相乘差 0.038% < 2%）但线性尺寸差 20px（> max(2, 10.8)）→ 仅靠比例会放行，线性校验必须拦截。
        assertFalse(isCaptureGeometryConsistent(520, 1156, 540, 1200))
        // v5 几何漂移硬上限 16px（2400px 高屏 2% 原本为 48px，超过 16px 涂黑边距）：20px 偏差必须拦截。
        assertFalse(isCaptureGeometryConsistent(1080, 2380, 1080, 2400))
        assertTrue(isCaptureGeometryConsistent(1080, 2384, 1080, 2400))

        val a = IntBounds(0, 1000, 1080, 2200)
        assertTrue(sameCaptureBounds(a, a.copy(top = 1002, bottom = 2202), tolerancePx = 2))
        assertFalse(sameCaptureBounds(a, a.copy(top = 1003), tolerancePx = 2))
        // v5 32 位减法防溢出：Int.MIN_VALUE 与 Int.MAX_VALUE 比较不得溢出误判为相等。
        assertFalse(
            sameCaptureBounds(
                IntBounds(Int.MIN_VALUE, 0, 100, 100),
                IntBounds(Int.MAX_VALUE, 0, 100, 100),
                tolerancePx = 2,
            ),
        )
        // v5 空矩形不得被 expandMaskBounds 膨胀成非空假黑块，且极值坐标不发生 Int 溢出。
        val expanded = expandMaskBounds(
            bounds = listOf(
                IntBounds(50, 50, 50, 100),
                IntBounds(Int.MIN_VALUE, Int.MIN_VALUE, 10, 10),
            ),
            marginPx = 16,
            screenWidth = 1080,
            screenHeight = 2400,
        )
        assertEquals(1, expanded.size)
        assertEquals(IntBounds(0, 0, 26, 26), expanded.single())
    }

    @Test
    fun `union of pre and post scroll mask bounds keeps old position black with margin and clamp`() {
        // T0 截屏时卡号矩形 oldBounds，T1 重采树时同包列表滚动 200px 后矩形变为 newBounds。
        val oldBounds = IntBounds(100, 500, 260, 600)
        val newBounds = IntBounds(100, 300, 260, 400)
        val edgeBounds = IntBounds(0, 0, 40, 40)
        val merged = effectiveMaskBounds(
            planMaskBounds = listOf(newBounds, edgeBounds),
            extraMaskBounds = listOf(oldBounds),
            maskMarginPx = CuaVisionFrameSanitizer.MASK_MARGIN_PX,
            screenWidth = 540,
            screenHeight = 960,
        )
        assertEquals(3, merged.size)
        // 1:1 屏幕→位图映射（transform valid）下，每个外扩矩形的框内点全部被涂黑覆盖、框外留白。
        val transform = AndroidSecureMask.ScreenToBitmapTransform(
            sourceWidth = 540,
            sourceHeight = 960,
            bitmapWidth = 540,
            bitmapHeight = 960,
            captureLeft = 0,
            captureTop = 0,
            captureWidth = 540,
            captureHeight = 960,
        )
        assertTrue(transform.valid)
        val bitmapRects = merged.mapNotNull { AndroidSecureMask.mapScreenBoundsToBitmap(it, transform) }
        assertEquals(3, bitmapRects.size)
        fun covered(px: Int, py: Int): Boolean = bitmapRects.any { px in it.left until it.right && py in it.top until it.bottom }
        // 新位置像素中心 (180,350) 与旧位置像素中心 (180,550)（T0 截图真实敏感像素所在处）均落入涂黑范围。
        assertTrue("新位置敏感像素必须被覆盖", covered(180, 350))
        assertTrue("旧位置（截屏 T0）敏感像素必须被覆盖", covered(180, 550))
        assertTrue("外扩边缘 (86,286) 覆盖", covered(86, 286))
        assertTrue("顶部越界矩形已 clamp 到屏幕内", merged.contains(IntBounds(0, 0, 56, 56)))
        // 两块黑框之间间隔带 (180,450) 与远处 (40,350) 不被涂黑。
        assertFalse("间隔带不得被误涂黑", covered(180, 450))
        assertFalse("远处背景不得被误涂黑", covered(40, 350))
    }

    @Test
    fun `screenshot failure codes route securely`() {
        assertEquals(
            VisionCaptureResult.SecureWindowBlocked("os_flag_secure_window"),
            mapScreenshotFailureCode(6),
        )
        assertEquals(
            VisionCaptureResult.Unavailable("interval_too_short"),
            mapScreenshotFailureCode(3),
        )
        listOf(1, 2, 4, 5, 99).forEach { code ->
            assertEquals(
                VisionCaptureResult.Unavailable("capture_error:$code"),
                mapScreenshotFailureCode(code),
            )
        }
        assertEquals(
            VisionCaptureResult.Unavailable("capture_error:exception"),
            mapScreenshotFailureCode(SCREENSHOT_CAPTURE_EXCEPTION_CODE),
        )
    }

    @Test
    fun `evaluateEgress never allows black unconfirmed mismatch or sensitive frames`() {
        val benignPlan = plan()
        val transform = AndroidSecureMask.ScreenToBitmapTransform(
            sourceWidth = 1080,
            sourceHeight = 2400,
            bitmapWidth = 432,
            bitmapHeight = 960,
            captureLeft = 0,
            captureTop = 0,
            captureWidth = 1080,
            captureHeight = 2400,
        )
        assertTrue(transform.valid)
        assertNull(
            CuaVisionFrameSanitizer.evaluateEgress(
                plan = benignPlan,
                transform = transform,
                frameAllBlack = false,
                flagSecureConfirmed = true,
                geometryConsistent = true,
            ),
        )

        val geometryReject = CuaVisionFrameSanitizer.evaluateEgress(
            plan = benignPlan,
            transform = transform,
            frameAllBlack = false,
            flagSecureConfirmed = true,
            geometryConsistent = false,
        )
        assertEquals(
            VisionCaptureResult.Unavailable("bitmap_window_size_mismatch"),
            geometryReject,
        )
        assertEquals(
            VisionCaptureResult.SecureWindowBlocked("black_frame_detected"),
            CuaVisionFrameSanitizer.evaluateEgress(benignPlan, transform, frameAllBlack = true, flagSecureConfirmed = true),
        )
        assertEquals(
            VisionCaptureResult.Unavailable("flag_secure_unconfirmed"),
            CuaVisionFrameSanitizer.evaluateEgress(benignPlan, transform, frameAllBlack = false, flagSecureConfirmed = false),
        )

        val badTransform = transform.copy(bitmapWidth = 0)
        assertTrue(
            CuaVisionFrameSanitizer.evaluateEgress(
                benignPlan,
                badTransform,
                frameAllBlack = false,
                flagSecureConfirmed = true,
            ) is VisionCaptureResult.Unavailable,
        )

        val blockedPlan = benignPlan.copy(captureAllowed = false, blackoutRequired = true)
        assertNotNull(
            CuaVisionFrameSanitizer.evaluateEgress(
                blockedPlan,
                transform,
                frameAllBlack = false,
                flagSecureConfirmed = true,
            ),
        )
        assertFalse(CuaVisionFrameSanitizer.shouldReobserveAfterUnavailable("api_below_34_flag_secure_unconfirmed"))
        assertFalse(CuaVisionFrameSanitizer.shouldReobserveAfterUnavailable("interval_too_short"))
        assertTrue(CuaVisionFrameSanitizer.shouldReobserveAfterUnavailable("target_window_mismatch"))
        assertTrue(CuaVisionFrameSanitizer.shouldReobserveAfterUnavailable("window_changed"))
    }

    @Test
    fun `precheck rejects plan package mismatch so old plan cannot certify new package`() {
        val planA = plan(pkg = "com.demo.app")
        assertNull(CuaVisionFrameSanitizer.precheckPlan(planA, "com.demo.app"))
        assertEquals("package_mismatch", CuaVisionFrameSanitizer.precheckPlan(planA, "com.other.b"))
        assertNotNull(CuaVisionFrameSanitizer.precheckPlan(planA, "com.android.permissioncontroller"))
        val permissionPlan = plan(pkg = "com.android.permissioncontroller")
        assertEquals(
            "system_permission_dialog",
            CuaVisionFrameSanitizer.precheckPlan(permissionPlan, "com.android.permissioncontroller"),
        )
    }

    private class FakeBuffer {
        private val counter = java.util.concurrent.atomic.AtomicInteger(0)
        val releaseCount: Int get() = counter.get()
        fun release() {
            counter.incrementAndGet()
        }
    }

    @Test
    fun `frame ownership slot handles cancellation race without leak or double release`() {
        // 竞态 1：offer 后、claim 前被取消/超时清理 → 槽释放 1 次，外层 finally 再释放不重复，迟到 claim 为 null。
        val orphan = FakeBuffer()
        val slot = FrameOwnershipSlot<FakeBuffer> { it.release() }
        assertTrue(slot.offer(orphan, isActive = true))
        slot.releaseFromSlot() // invokeOnCancellation（转入 CLOSED 终态）
        slot.releaseFromSlot() // 外层 finally 幂等
        assertEquals(1, orphan.releaseCount)
        assertNull(slot.claim())

        // 竞态 2：offer 后正常 claim 取得所有权 → 之后取消回调不再触碰，由消费者自行释放 1 次。
        val slot2 = FrameOwnershipSlot<FakeBuffer> { it.release() }
        val owned = FakeBuffer()
        assertTrue(slot2.offer(owned, isActive = true))
        assertEquals(owned, slot2.claim())
        slot2.releaseFromSlot() // 迟到取消回调
        assertEquals(0, owned.releaseCount)
        // claim 后槽已关闭：迟到的第二次 offer 不得覆盖/污染已认领资源，且自身立即释放。
        val lateSecond = FakeBuffer()
        assertFalse(slot2.offer(lateSecond, isActive = true))
        assertEquals(1, lateSecond.releaseCount)
        assertEquals(0, owned.releaseCount)
        owned.release()
        assertEquals(1, owned.releaseCount)

        // 竞态 3：onSuccess 到达时 cont 已不活跃（迟到回调）→ offer 立即释放。
        val slot3 = FrameOwnershipSlot<FakeBuffer> { it.release() }
        val late = FakeBuffer()
        assertFalse(slot3.offer(late, isActive = false))
        assertEquals(1, late.releaseCount)
        assertNull(slot3.claim())

        // 竞态 4（P3-3 指令级窄口）：offer 预检 isActive=true 后、CAS 前发生取消 releaseFromSlot → offer 仍必须释放不滞留。
        val slot4 = FrameOwnershipSlot<FakeBuffer> { it.release() }
        slot4.releaseFromSlot() // 取消回调先于 offer 落槽执行
        val raced = FakeBuffer()
        assertFalse(slot4.offer(raced, isActive = true))
        assertEquals("取消先完成后迟到的 offer 必须立即释放缓冲，绝不滞留到 GC", 1, raced.releaseCount)
        assertNull(slot4.claim())
        assertEquals(1, raced.releaseCount)
    }

    @Test
    fun `frame ownership slot survives 2000 real multi thread offer versus cancel races`() {
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            repeat(2000) { iteration ->
                val buf = FakeBuffer()
                val slot = FrameOwnershipSlot<FakeBuffer> { it.release() }
                val gate = java.util.concurrent.CountDownLatch(1)
                val offerResult = java.util.concurrent.atomic.AtomicBoolean(false)
                val f1 = pool.submit {
                    gate.await()
                    offerResult.set(slot.offer(buf, isActive = true))
                }
                val f2 = pool.submit {
                    gate.await()
                    slot.releaseFromSlot()
                }
                gate.countDown()
                f1.get(5, java.util.concurrent.TimeUnit.SECONDS)
                f2.get(5, java.util.concurrent.TimeUnit.SECONDS)
                // 生产代码中消费者接着 claim：claim 到则归消费者释放，claim 不到则槽负责释放，二者合计恰好 1 次。
                val claimed = slot.claim()
                if (claimed != null) {
                    assertTrue("iteration=$iteration 只有 offer 成功者才能被 claim", offerResult.get())
                    claimed.release()
                }
                slot.releaseFromSlot()
                assertEquals("iteration=$iteration 缓冲必须恰好释放 1 次（0 泄漏 0 双关）", 1, buf.releaseCount)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `vision ril output validator enforces non empty valid and at most three actions`() {
        assertTrue(isValidVisionRilOutput(listOf("«tap@500,600»\n")))
        assertTrue(isValidVisionRilOutput(listOf("«handoff!masked_privacy»\n")))
        assertTrue(isValidVisionRilOutput(listOf("«back»\n", "«scroll!down,0.5»\n", "«read!\"完成\"»\n")))
        assertFalse(isValidVisionRilOutput(emptyList()))
        assertFalse(isValidVisionRilOutput(listOf("")))
        assertFalse(isValidVisionRilOutput(listOf("抱歉无法识别")))
        assertFalse(isValidVisionRilOutput(listOf("```\n«tap@500,600»\n```\n")))
        assertFalse(isValidVisionRilOutput(listOf("«back»\n".repeat(4))))
    }
}
