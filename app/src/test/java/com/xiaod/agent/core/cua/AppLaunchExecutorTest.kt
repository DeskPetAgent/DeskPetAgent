package com.xiaod.agent.core.cua

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** §3.4 App 启动解析与边界：任何失败都必须结构化返回，不得崩溃、不得谎报成功。 */
class AppLaunchExecutorTest {

    private class FakeResolver(
        private val installed: Boolean = true,
        private val throwOnQuery: Boolean = false,
    ) : PackageResolver {
        override fun isInstalled(packageName: String): Boolean {
            if (throwOnQuery) throw IllegalStateException("query_failed")
            return installed
        }
    }

    private class FakeDriver(
        private val hasIntent: Boolean = true,
        private val throwOnStart: Boolean = false,
    ) : AppLaunchDriver {
        var startCount = 0

        override fun hasLaunchIntent(packageName: String): Boolean = hasIntent

        override fun start(packageName: String) {
            startCount++
            if (throwOnStart) throw IllegalStateException("start_failed")
        }
    }

    private class FakeProbe(private val pkg: String?) : ForegroundProbe {
        override suspend fun currentPackage(): String? = pkg
    }

    private fun executor(
        resolver: PackageResolver,
        driver: AppLaunchDriver,
        probe: ForegroundProbe,
    ) = AppLaunchExecutor(
        resolver = resolver,
        driver = driver,
        probe = probe,
        timeoutMs = 0L,
        pollIntervalMs = 1L,
        sleeper = {},
    )

    private fun launch(
        executor: AppLaunchExecutor,
        query: String,
        origin: LaunchOrigin,
        confirmed: Boolean = false,
    ): AppLaunchOutcome = runBlocking { executor.launch(query, origin, confirmed) }

    @Test
    fun `user explicit launch succeeds after foreground is confirmed`() {
        val driver = FakeDriver()
        val outcome = launch(
            executor(FakeResolver(), driver, FakeProbe("com.sankuai.meituan")),
            "打开美团",
            LaunchOrigin.USER_EXPLICIT,
        )
        assertTrue(outcome is AppLaunchOutcome.Launched)
        assertEquals(1, driver.startCount)
    }

    @Test
    fun `model planned launch never starts activity before confirmation`() {
        val driver = FakeDriver()
        val outcome = launch(
            executor(FakeResolver(), driver, FakeProbe("com.sankuai.meituan")),
            "美团",
            LaunchOrigin.MODEL_PLANNED,
        )
        assertTrue(outcome is AppLaunchOutcome.ConfirmationRequired)
        assertEquals("确认前 startActivity 计数必须为 0", 0, driver.startCount)
    }

    @Test
    fun `model planned launch proceeds only after explicit confirmation`() {
        val driver = FakeDriver()
        val outcome = launch(
            executor(FakeResolver(), driver, FakeProbe("com.sankuai.meituan")),
            "美团",
            LaunchOrigin.MODEL_PLANNED,
            confirmed = true,
        )
        assertTrue(outcome is AppLaunchOutcome.Launched)
        assertEquals(1, driver.startCount)
    }

    @Test
    fun `not installed returns structured failure`() {
        val driver = FakeDriver()
        val outcome = launch(
            executor(FakeResolver(installed = false), driver, FakeProbe("com.sankuai.meituan")),
            "美团",
            LaunchOrigin.USER_EXPLICIT,
        )
        assertTrue(outcome is AppLaunchOutcome.Failed)
        assertEquals("app_not_installed", (outcome as AppLaunchOutcome.Failed).reason)
        assertEquals(0, driver.startCount)
    }

    @Test
    fun `resolver exception returns structured failure`() {
        val driver = FakeDriver()
        val outcome = launch(
            executor(FakeResolver(throwOnQuery = true), driver, FakeProbe("com.sankuai.meituan")),
            "美团",
            LaunchOrigin.USER_EXPLICIT,
        )
        assertTrue(outcome is AppLaunchOutcome.Failed)
        assertTrue((outcome as AppLaunchOutcome.Failed).reason.startsWith("package_query_failed"))
        assertEquals(0, driver.startCount)
    }

    @Test
    fun `missing launch intent returns structured failure`() {
        val driver = FakeDriver(hasIntent = false)
        val outcome = launch(
            executor(FakeResolver(), driver, FakeProbe("com.sankuai.meituan")),
            "美团",
            LaunchOrigin.USER_EXPLICIT,
        )
        assertTrue(outcome is AppLaunchOutcome.Failed)
        assertEquals("launch_intent_missing", (outcome as AppLaunchOutcome.Failed).reason)
        assertEquals(0, driver.startCount)
    }

    @Test
    fun `start activity exception returns structured failure without crash`() {
        val driver = FakeDriver(throwOnStart = true)
        val outcome = launch(
            executor(FakeResolver(), driver, FakeProbe("com.sankuai.meituan")),
            "美团",
            LaunchOrigin.USER_EXPLICIT,
        )
        assertTrue(outcome is AppLaunchOutcome.Failed)
        assertTrue((outcome as AppLaunchOutcome.Failed).reason.startsWith("start_activity_failed"))
    }

    @Test
    fun `foreground not switched within timeout returns timeout failure`() {
        val driver = FakeDriver()
        val outcome = launch(
            executor(FakeResolver(), driver, FakeProbe("com.other.app")),
            "美团",
            LaunchOrigin.USER_EXPLICIT,
        )
        assertTrue(outcome is AppLaunchOutcome.Failed)
        assertTrue((outcome as AppLaunchOutcome.Failed).reason.startsWith("foreground_timeout"))
        assertEquals(1, driver.startCount)
    }

    @Test
    fun `invalid and unsupported queries return structured failure`() {
        val driver = FakeDriver()
        val exec = executor(FakeResolver(), driver, FakeProbe("com.sankuai.meituan"))
        assertTrue(launch(exec, "   ", LaunchOrigin.USER_EXPLICIT) is AppLaunchOutcome.Failed)
        assertTrue(launch(exec, "随便什么应用", LaunchOrigin.USER_EXPLICIT) is AppLaunchOutcome.Failed)
        assertEquals(0, driver.startCount)
    }
}
