package com.xiaod.agent.core.cua

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLauncherToolTest {

    private class FakeResolver(private val installed: Set<String>) : PackageResolver {
        override fun isInstalled(packageName: String): Boolean = packageName in installed
    }

    private val allInstalled = FakeResolver(
        setOf(
            "com.sankuai.meituan",
            "com.jingdong.app.mall",
            "com.tencent.mm",
            "com.eastmoney.android.berlin",
            "com.example.app",
        ),
    )

    @Test
    fun `resolves explicitly named apps to their packages for explicit user requests`() {
        val cases = listOf(
            "打开美团" to "com.sankuai.meituan",
            "请帮我打开京东。" to "com.jingdong.app.mall",
            "打开微信" to "com.tencent.mm",
            "打开东方财富" to "com.eastmoney.android.berlin",
            "打开美团App" to "com.sankuai.meituan",
            "打开京东商城！" to "com.jingdong.app.mall",
        )
        cases.forEach { (query, pkg) ->
            val result = AppLauncherTool.resolve(query, allInstalled, LaunchOrigin.USER_EXPLICIT)
            assertTrue("query=$query result=$result", result is LaunchResolution.Ready)
            assertEquals(pkg, (result as LaunchResolution.Ready).target.packageName)
        }
    }

    @Test
    fun `model planned or mid task launches never bypass manual confirmation`() {
        val result = AppLauncherTool.resolve("打开美团", allInstalled, LaunchOrigin.MODEL_PLANNED)
        assertTrue(result is LaunchResolution.ConfirmationRequired)
        assertEquals("com.sankuai.meituan", (result as LaunchResolution.ConfirmationRequired).target.packageName)

        val pkg = AppLauncherTool.resolve("com.tencent.mm", allInstalled, LaunchOrigin.MODEL_PLANNED)
        assertTrue(pkg is LaunchResolution.ConfirmationRequired)
        assertEquals("com.tencent.mm", (pkg as LaunchResolution.ConfirmationRequired).target.packageName)

        val missing = AppLauncherTool.resolve("打开京东", FakeResolver(emptySet()), LaunchOrigin.MODEL_PLANNED)
        assertTrue(missing is LaunchResolution.NotInstalled)
    }

    @Test
    fun `reports not installed and resolver failures without crashing or lying`() {
        val resolver = FakeResolver(setOf("com.tencent.mm"))
        val meituan = AppLauncherTool.resolve("打开美团", resolver, LaunchOrigin.USER_EXPLICIT)
        assertTrue(meituan is LaunchResolution.NotInstalled)
        assertEquals("com.sankuai.meituan", (meituan as LaunchResolution.NotInstalled).target.packageName)

        val throwing = object : PackageResolver {
            override fun isInstalled(packageName: String): Boolean = throw SecurityException("package visibility denied")
        }
        val failed = AppLauncherTool.resolve("打开微信", throwing, LaunchOrigin.USER_EXPLICIT)
        assertTrue("resolver exception must be contained: $failed", failed is LaunchResolution.QueryFailed)
        assertEquals("com.tencent.mm", (failed as LaunchResolution.QueryFailed).target.packageName)
        assertTrue(failed.reason.startsWith("package_query_failed"))
    }

    @Test
    fun `supports explicit package names including suffix app and rejects uppercase`() {
        val ready = AppLauncherTool.resolve("打开 com.tencent.mm", allInstalled, LaunchOrigin.USER_EXPLICIT)
        assertTrue(ready is LaunchResolution.Ready)
        assertEquals("com.tencent.mm", (ready as LaunchResolution.Ready).target.packageName)

        val appSuffixPkg = AppLauncherTool.resolve("com.example.app", allInstalled, LaunchOrigin.USER_EXPLICIT)
        assertTrue("package ending in app must not be stripped: $appSuffixPkg", appSuffixPkg is LaunchResolution.Ready)
        assertEquals("com.example.app", (appSuffixPkg as LaunchResolution.Ready).target.packageName)

        val missing = AppLauncherTool.resolve("打开 com.example.unknown", FakeResolver(emptySet()), LaunchOrigin.USER_EXPLICIT)
        assertTrue(missing is LaunchResolution.NotInstalled)
        assertEquals("com.example.unknown", (missing as LaunchResolution.NotInstalled).target.packageName)

        val upper = AppLauncherTool.resolve("COM.TENCENT.MM", allInstalled, LaunchOrigin.USER_EXPLICIT)
        assertTrue("uppercase package should be rejected explicitly: $upper", upper is LaunchResolution.Invalid)
    }

    @Test
    fun `unknown apps malformed queries and oversized prefix input are rejected safely`() {
        assertTrue(AppLauncherTool.resolve("打开拼多多", allInstalled, LaunchOrigin.USER_EXPLICIT) is LaunchResolution.Unsupported)
        assertTrue(AppLauncherTool.resolve("", allInstalled, LaunchOrigin.USER_EXPLICIT) is LaunchResolution.Invalid)
        assertTrue(AppLauncherTool.resolve("打开", allInstalled, LaunchOrigin.USER_EXPLICIT) is LaunchResolution.Invalid)
        assertTrue(AppLauncherTool.resolve("打开../../etc/passwd", allInstalled, LaunchOrigin.USER_EXPLICIT) is LaunchResolution.Invalid)
        assertTrue(AppLauncherTool.resolve("打开美团|rm -rf", allInstalled, LaunchOrigin.USER_EXPLICIT) is LaunchResolution.Invalid)
        assertTrue(AppLauncherTool.resolve("a".repeat(100_000), allInstalled, LaunchOrigin.USER_EXPLICIT) is LaunchResolution.Invalid)
        assertTrue(AppLauncherTool.resolve("打开 com.example.\u0000bad", allInstalled, LaunchOrigin.USER_EXPLICIT) is LaunchResolution.Invalid)

        // 公开 normalizeQuery 不再因超长前缀串触发 StackOverflowError。
        val huge = "麻烦你".repeat(4000)
        val normalized = AppLauncherTool.normalizeQuery(huge)
        assertTrue(normalized.length <= 60)
        assertTrue(AppLauncherTool.resolve(huge, allInstalled, LaunchOrigin.USER_EXPLICIT) is LaunchResolution.Invalid)
    }
}
