package com.xiaod.agent.core.cua

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xiaod.agent.service.AgentTaskService
import com.xiaod.agent.service.MediaProjectionTokenHandoff
import com.xiaod.agent.service.ScreenVisionStreamService
import com.xiaod.agent.service.VoiceStandbyService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Skydive 阶段 C 新增仪器契约测试（本轮仅离线编译 `:app:assembleDebugAndroidTest`，**不上机执行**）。
 *
 * 覆盖：
 * - `ScreenVisionStreamService` 在 AndroidManifest 中的 FGS 类型、exported / stopWithTask / 权限契约；
 * - 权限最小增量（声明 `FOREGROUND_SERVICE_MEDIA_PROJECTION`，无 `SYSTEM_ALERT_WINDOW`）与既有服务 FGS 类型隔离；
 * - `MediaProjectionTokenHandoff` 单次令牌原子交接（仅内存、第二次 take 为 null）；
 * - 纯内存 Provider 契约编译探针（不弹录屏窗、不调 MediaProjection 实体）。
 */
@RunWith(AndroidJUnit4::class)
class ScreenVisionStreamContractInstrumentedTest {

    private fun serviceInfoOf(context: Context, cls: Class<*>): ServiceInfo? {
        val pm = context.packageManager
        val cn = ComponentName(context, cls)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getServiceInfo(cn, PackageManager.ComponentInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getServiceInfo(cn, 0)
        }
    }

    private fun packageInfoWithPermissions(context: Context): PackageInfo? {
        val pm = context.packageManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        }
    }

    @Test
    fun manifestMediaProjectionFgsContractAndIsolation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val streamInfo = serviceInfoOf(context, ScreenVisionStreamService::class.java)
        assertNotNull("清单必须声明 ScreenVisionStreamService", streamInfo)
        streamInfo!!
        assertFalse(streamInfo.exported)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, streamInfo.foregroundServiceType)
        assertTrue(
            "stopWithTask 必须为 true",
            (streamInfo.flags and ServiceInfo.FLAG_STOP_WITH_TASK) != 0,
        )

        // 既有服务不得被塞进 mediaProjection 类型（最小独立隔离）。
        val agentTaskInfo = serviceInfoOf(context, AgentTaskService::class.java)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, agentTaskInfo?.foregroundServiceType)
        val voiceInfo = serviceInfoOf(context, VoiceStandbyService::class.java)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, voiceInfo?.foregroundServiceType)

        val pkgInfo = packageInfoWithPermissions(context)
        val permissions = pkgInfo?.requestedPermissions?.toSet().orEmpty()
        assertTrue(permissions.contains("android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION"))
        assertFalse(permissions.contains("android.permission.SYSTEM_ALERT_WINDOW"))
    }

    @Test
    fun tokenHandoffIsSingleUseAndProjectionIntentFactoryCompiles() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        MediaProjectionTokenHandoff.clear()
        assertFalse(MediaProjectionTokenHandoff.hasPendingToken())
        assertNull(MediaProjectionTokenHandoff.take())

        val grantData = Intent("android.intent.action.VIEW")
        MediaProjectionTokenHandoff.offer(Activity.RESULT_OK, grantData)
        assertTrue(MediaProjectionTokenHandoff.hasPendingToken())
        val taken = MediaProjectionTokenHandoff.take()
        assertNotNull(taken)
        assertEquals(Activity.RESULT_OK, taken!!.first)
        // 第二次 take 必须为 null：单次令牌绝不复用。
        assertNull(MediaProjectionTokenHandoff.take())
        assertFalse(MediaProjectionTokenHandoff.hasPendingToken())

        val mpm = context.getSystemService(MediaProjectionManager::class.java)
        assertNotNull(mpm)
        val consentIntent = mpm?.createScreenCaptureIntent()
        assertNotNull(consentIntent)
        assertTrue(ScreenVisionStreamService.ACTION_STOP.isNotBlank())

        // 纯 JVM 安全的降级策略编译探针（不执行任何截屏/上机动作）。
        assertEquals(350L, CuaVisionFrameThrottle.MIN_INTERVAL_MS)
        assertEquals("always_direct", CuaVisionFallbackPolicy.TriggerReason.ALWAYS_DIRECT.wire)
    }
}
