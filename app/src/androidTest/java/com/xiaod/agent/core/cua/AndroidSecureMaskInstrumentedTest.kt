package com.xiaod.agent.core.cua

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith

/**
 * C 类仪器测试：真实 Bitmap 像素涂黑验证。
 *
 * Phase A 仅编译通过，**严禁装机运行**；留待用户授权后上小米 18 Pro 执行。
 */
@RunWith(AndroidJUnit4::class)
class AndroidSecureMaskInstrumentedTest {

    private fun solidBitmap(width: Int, height: Int, color: Int): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    private fun node(id: Int, text: String, bounds: IntBounds) = UiNodeItem(
        id = id,
        text = text,
        packageName = "com.demo.shop",
        bounds = bounds,
    )

    private fun screen(nodes: List<UiNodeItem>, isSecureWindow: Boolean = false) = UiScreenSnapshot(
        packageName = "com.demo.shop",
        screenRevision = ScreenRevision(1L),
        nodes = nodes,
        windowTitle = "首页",
        isSecureWindow = isSecureWindow,
        screenWidth = 400,
        screenHeight = 800,
    )

    @Test
    fun maskBitmapBlacksSensitiveRegionAtOriginalSizeAndKeepsOriginalUntouched() {
        val original = solidBitmap(400, 800, Color.WHITE)
        val plan = AndroidSecureMask.sanitizeScreen(
            screen(listOf(node(1, "验证码", IntBounds(10, 10, 110, 60)), node(2, "482910", IntBounds(120, 10, 220, 60)))),
        )
        val transform = AndroidSecureMask.ScreenToBitmapTransform(
            sourceWidth = 400,
            sourceHeight = 800,
            bitmapWidth = 400,
            bitmapHeight = 800,
        )
        val masked = AndroidSecureMask.maskBitmap(original, plan.maskBounds, transform, blackoutRequired = false)

        assertNotSame("不得修改原图", original, masked)
        assertEquals(400, masked.width)
        assertEquals(800, masked.height)
        assertEquals("原图必须保持白色", Color.WHITE, original.getPixel(5, 5))
        assertEquals("敏感区必须被涂黑", Color.BLACK, masked.getPixel(60, 30))
    }

    @Test
    fun maskBitmapHonoursHalfResolutionDownsample() {
        val original = solidBitmap(200, 400, Color.WHITE)
        val plan = AndroidSecureMask.sanitizeScreen(
            screen(listOf(node(1, "银行卡号", IntBounds(10, 10, 110, 60)), node(2, "6222021234567890123", IntBounds(120, 10, 220, 60)))),
        )
        val transform = AndroidSecureMask.ScreenToBitmapTransform(
            sourceWidth = 400,
            sourceHeight = 800,
            bitmapWidth = 200,
            bitmapHeight = 400,
        )
        val masked = AndroidSecureMask.maskBitmap(original, plan.maskBounds, transform, blackoutRequired = false)
        assertEquals(200, masked.width)
        assertEquals(400, masked.height)
        // 节点 1（"银行卡号" [10..110] → 半分辨率 [5..55]）为普通标签，保持未遮挡；
        // 节点 2（19 位卡号 [120..220] → 半分辨率 [60..110]）命中 BANK_CARD 脱敏规则，必须被涂黑。
        assertEquals("普通文字标签区域不应误涂黑", Color.WHITE, masked.getPixel(30, 15))
        assertEquals("银行卡号区域在半分辨率下必须被准确涂黑", Color.BLACK, masked.getPixel(85, 15))
    }

    @Test
    fun maskBitmapHonoursStatusBarOffsetCrop() {
        val original = solidBitmap(400, 700, Color.WHITE)
        val plan = AndroidSecureMask.sanitizeScreen(
            screen(listOf(node(1, "密码", IntBounds(10, 110, 110, 160)))),
        )
        val transform = AndroidSecureMask.ScreenToBitmapTransform(
            sourceWidth = 400,
            sourceHeight = 800,
            bitmapWidth = 400,
            bitmapHeight = 700,
            captureLeft = 0,
            captureTop = 100,
            captureWidth = 400,
            captureHeight = 700,
        )
        val masked = AndroidSecureMask.maskBitmap(original, plan.maskBounds, transform, blackoutRequired = false)
        assertEquals(Color.BLACK, masked.getPixel(60, 35))
    }

    @Test
    fun sensitiveScreenRendersFullBlackAndNeverSendsToModel() {
        val original = solidBitmap(400, 800, Color.WHITE)
        val plan = AndroidSecureMask.sanitizeScreen(
            screen(listOf(node(1, "请输入密码", IntBounds(10, 10, 110, 60))), isSecureWindow = false),
        )
        assertTrue(plan.blackoutRequired)
        assertFalse(plan.captureAllowed)

        val transform = AndroidSecureMask.ScreenToBitmapTransform(
            sourceWidth = 400,
            sourceHeight = 800,
            bitmapWidth = 400,
            bitmapHeight = 800,
        )
        assertFalse(AndroidSecureMask.canSendToModel(plan, transform))

        val decision = CuaVisionEgressGate.decide(plan, transform, frameAvailable = true, frameAllBlack = false)
        assertTrue(decision is CuaVisionEgressGate.EgressDecision.Reject)

        val rendered = AndroidSecureMask.renderForModel(plan, original, transform)
        assertEquals(Color.BLACK, rendered.getPixel(5, 5))
        assertEquals(Color.BLACK, rendered.getPixel(390, 790))
    }

    @Test
    fun immutableBitmapIsNotMutatedInPlace() {
        val original = solidBitmap(400, 800, Color.WHITE)
        val immutable = original.copy(Bitmap.Config.ARGB_8888, false)
        val plan = AndroidSecureMask.sanitizeScreen(
            screen(listOf(node(1, "验证码", IntBounds(10, 10, 110, 60)))),
        )
        val transform = AndroidSecureMask.ScreenToBitmapTransform(
            sourceWidth = 400,
            sourceHeight = 800,
            bitmapWidth = 400,
            bitmapHeight = 800,
        )
        val masked = AndroidSecureMask.maskBitmap(immutable, plan.maskBounds, transform, blackoutRequired = false)
        assertNotSame(immutable, masked)
        assertEquals(Color.WHITE, immutable.getPixel(5, 5))
    }

    @Test
    fun hardwareConfigBitmapIsHandledWithoutCrash() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(context.resources.displayMetrics.widthPixels > 0)

        val original = solidBitmap(400, 800, Color.WHITE)
        val hardware = runCatching { original.copy(Bitmap.Config.HARDWARE, false) }.getOrNull()
        // 设备支持创建 HARDWARE 位图时必须实测 HARDWARE 路径；不支持则显式跳过，不再静默回退 ARGB 假绿。
        Assume.assumeTrue("当前设备不支持创建 HARDWARE 配置 Bitmap，显式跳过", hardware != null)
        val source = requireNotNull(hardware)
        val plan = AndroidSecureMask.sanitizeScreen(
            screen(listOf(node(1, "验证码", IntBounds(10, 10, 110, 60)))),
        )
        val transform = AndroidSecureMask.ScreenToBitmapTransform(
            sourceWidth = 400,
            sourceHeight = 800,
            bitmapWidth = 400,
            bitmapHeight = 800,
        )
        val masked = AndroidSecureMask.maskBitmap(source, plan.maskBounds, transform, blackoutRequired = false)
        assertEquals(400, masked.width)
    }
}
