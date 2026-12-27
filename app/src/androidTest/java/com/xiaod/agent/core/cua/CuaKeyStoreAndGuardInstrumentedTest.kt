package com.xiaod.agent.core.cua

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xiaod.agent.core.security.SecureKeyStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * C 类仪器测试：双槽位 SecureKeyStore 隔离读写 + 黑帧/敏感屏 fail-closed。
 *
 * Phase A 仅编译通过，**严禁装机运行**；留待用户授权后上小米 18 Pro 执行。
 */
@RunWith(AndroidJUnit4::class)
class CuaKeyStoreAndGuardInstrumentedTest {

    private fun store(): SecureKeyStore =
        SecureKeyStore(InstrumentationRegistry.getInstrumentation().targetContext)

    private val allSlots = listOf(
        SecureKeyStore.Slot.DEEPSEEK,
        SecureKeyStore.Slot.CUA_VISION,
        SecureKeyStore.Slot.DOTS_TOKEN,
    )

    /**
     * P2-A：仪器测试直接操作真机 targetContext 的真实加密偏好，必须在 finally 里把三个槽位
     * 备份的原值完整恢复，绝不能在授权上机后抹掉用户真实的 DeepSeek / 视觉 / Dots 凭据。
     */
    private fun withKeyStoreBackup(block: (SecureKeyStore) -> Unit) {
        val keyStore = store()
        val original = allSlots.associateWith { slot -> runCatching { keyStore.load(slot) }.getOrNull() }
        try {
            block(keyStore)
        } finally {
            allSlots.forEach { slot ->
                val value = original[slot]
                runCatching {
                    if (value.isNullOrBlank()) keyStore.clear(slot) else keyStore.save(value, slot)
                }
            }
        }
    }

    @Test
    fun threeSlotsAreIsolatedAndDoNotOverwriteEachOther() {
        withKeyStoreBackup { keyStore ->
            keyStore.clear(SecureKeyStore.Slot.DEEPSEEK)
            keyStore.clear(SecureKeyStore.Slot.CUA_VISION)
            keyStore.clear(SecureKeyStore.Slot.DOTS_TOKEN)

            keyStore.save("deepseek-secret-value", SecureKeyStore.Slot.DEEPSEEK)
            keyStore.save("cua-vision-secret-value", SecureKeyStore.Slot.CUA_VISION)
            keyStore.save("dots-token-secret-value", SecureKeyStore.Slot.DOTS_TOKEN)

            assertEquals("deepseek-secret-value", keyStore.load(SecureKeyStore.Slot.DEEPSEEK))
            assertEquals("cua-vision-secret-value", keyStore.load(SecureKeyStore.Slot.CUA_VISION))
            assertEquals("dots-token-secret-value", keyStore.load(SecureKeyStore.Slot.DOTS_TOKEN))

            keyStore.clear(SecureKeyStore.Slot.CUA_VISION)
            assertNull(keyStore.load(SecureKeyStore.Slot.CUA_VISION))
            assertEquals("清空一个槽位不得影响其它槽位", "deepseek-secret-value", keyStore.load(SecureKeyStore.Slot.DEEPSEEK))
            assertEquals("dots-token-secret-value", keyStore.load(SecureKeyStore.Slot.DOTS_TOKEN))

            keyStore.clear(SecureKeyStore.Slot.DEEPSEEK)
            keyStore.clear(SecureKeyStore.Slot.DOTS_TOKEN)
        }
    }

    @Test
    fun overwritingOneSlotDoesNotLeakIntoAnother() {
        withKeyStoreBackup { keyStore ->
            keyStore.clear(SecureKeyStore.Slot.DEEPSEEK)
            keyStore.clear(SecureKeyStore.Slot.CUA_VISION)

            keyStore.save("first", SecureKeyStore.Slot.DEEPSEEK)
            keyStore.save("second", SecureKeyStore.Slot.CUA_VISION)
            keyStore.save("third", SecureKeyStore.Slot.DEEPSEEK)

            assertEquals("third", keyStore.load(SecureKeyStore.Slot.DEEPSEEK))
            assertEquals("second", keyStore.load(SecureKeyStore.Slot.CUA_VISION))
            assertNotEquals(keyStore.load(SecureKeyStore.Slot.DEEPSEEK), keyStore.load(SecureKeyStore.Slot.CUA_VISION))

            keyStore.clear(SecureKeyStore.Slot.DEEPSEEK)
            keyStore.clear(SecureKeyStore.Slot.CUA_VISION)
        }
    }

    @Test
    fun blankValueClearsOnlyThatSlot() {
        withKeyStoreBackup { keyStore ->
            keyStore.clear(SecureKeyStore.Slot.DOTS_TOKEN)
            keyStore.save("token", SecureKeyStore.Slot.DOTS_TOKEN)
            keyStore.save("   ", SecureKeyStore.Slot.DOTS_TOKEN)
            assertNull(keyStore.load(SecureKeyStore.Slot.DOTS_TOKEN))
        }
    }

    @Test
    fun blackFrameIsRejectedByEgressGate() {
        val plan = AndroidSecureMask.sanitizeScreen(
            UiScreenSnapshot(
                packageName = "com.demo.shop",
                screenRevision = ScreenRevision(1L),
                nodes = listOf(
                    UiNodeItem(id = 1, text = "查看详情", bounds = IntBounds(0, 0, 100, 50)),
                ),
                windowTitle = "首页",
                screenWidth = 400,
                screenHeight = 800,
            ),
        )
        val transform = AndroidSecureMask.ScreenToBitmapTransform(
            sourceWidth = 400,
            sourceHeight = 800,
            bitmapWidth = 400,
            bitmapHeight = 800,
        )
        val decision = CuaVisionEgressGate.decide(
            plan = plan,
            transform = transform,
            frameAvailable = true,
            frameAllBlack = true,
        )
        assertTrue(decision is CuaVisionEgressGate.EgressDecision.Reject)
        assertEquals("black_frame", (decision as CuaVisionEgressGate.EgressDecision.Reject).reason)
    }

    @Test
    fun sensitiveScreenIsRejectedByEgressGate() {
        val plan = AndroidSecureMask.sanitizeScreen(
            UiScreenSnapshot(
                packageName = "com.demo.shop",
                screenRevision = ScreenRevision(1L),
                nodes = listOf(
                    UiNodeItem(id = 1, text = "请输入密码", bounds = IntBounds(0, 0, 100, 50)),
                ),
                windowTitle = "支付密码",
                isSecureWindow = true,
                screenWidth = 400,
                screenHeight = 800,
            ),
        )
        val transform = AndroidSecureMask.ScreenToBitmapTransform(
            sourceWidth = 400,
            sourceHeight = 800,
            bitmapWidth = 400,
            bitmapHeight = 800,
        )
        val decision = CuaVisionEgressGate.decide(
            plan = plan,
            transform = transform,
            frameAvailable = true,
            frameAllBlack = false,
        )
        assertTrue(decision is CuaVisionEgressGate.EgressDecision.Reject)
    }

    @Test
    fun captureFailClosedMarksSecureWindowWhenFlagCannotBeConfirmed() {
        assertTrue(
            CuaCaptureFailClosed.resolveIsSecureWindow(
                blackFrame = false,
                captureFailed = false,
                flagSecureConfirmed = false,
                flagSecure = false,
            ),
        )
    }
}
