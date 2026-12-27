package com.xiaod.agent.core.cua

/**
 * 真实 `startActivity` 的薄抽象：Android 侧用 PackageManager/Context 实现，JVM 单测注入假实现。
 */
interface AppLaunchDriver {
    /** 等价于 `getLaunchIntentForPackage(pkg) != null`；返回 false 表示无启动入口。 */
    fun hasLaunchIntent(packageName: String): Boolean

    /** 真实拉起；抛出的异常由 [AppLaunchExecutor] 转成结构化失败，绝不外抛、绝不谎报成功。 */
    fun start(packageName: String)
}

/** 前台包名探针：Android 侧由无障碍窗口事件提供。 */
interface ForegroundProbe {
    suspend fun currentPackage(): String?
}

/** 启动结果：只有真正拉起并确认前台已切换才算成功。 */
sealed interface AppLaunchOutcome {
    data class Launched(val target: AppTarget) : AppLaunchOutcome

    /** 模型计划 / 任务中途跨 App：必须先过 R1 手动确认卡；此时 `startActivity` 调用计数严格为 0。 */
    data class ConfirmationRequired(val target: AppTarget) : AppLaunchOutcome

    /** 命中多个候选应用：未拉起任何 App，交由上层列出候选供用户明确选择。 */
    data class Ambiguous(val query: String, val candidates: List<AppTarget>) : AppLaunchOutcome

    /** 结构化失败：未安装 / 查询失败 / 无启动入口 / startActivity 抛异常 / 前台超时未切换。 */
    data class Failed(val reason: String, val target: AppTarget? = null) : AppLaunchOutcome
}

/**
 * App 启动协调器（纯 Kotlin，可 JVM 单测）。
 *
 * 强制边界：
 * - [LaunchOrigin.USER_EXPLICIT] 才可能 L0 直达；[LaunchOrigin.MODEL_PLANNED] 恒返回
 *   [AppLaunchOutcome.ConfirmationRequired]，**确认前 `startActivity` 调用计数严格为 0**；
 * - `getLaunchIntentForPackage == null` 或 `startActivity` 抛异常 → 结构化失败，不崩溃、不谎报成功；
 * - 启动成功后必须在超时窗口内核对前台包名确实变为目标包名，超时如实返回超时失败。
 */
class AppLaunchExecutor(
    private val resolver: PackageResolver,
    private val driver: AppLaunchDriver,
    private val probe: ForegroundProbe,
    private val timeoutMs: Long = DEFAULT_FOREGROUND_TIMEOUT_MS,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val sleeper: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
) {
    /**
     * @param confirmed 是否已取得用户手动确认（仅对 [LaunchOrigin.MODEL_PLANNED] 有意义）。
     */
    suspend fun launch(
        query: String,
        origin: LaunchOrigin,
        confirmed: Boolean = false,
    ): AppLaunchOutcome {
        val resolution = AppLauncherTool.resolve(query, resolver, origin)
        val target = when (resolution) {
            is LaunchResolution.Ready -> resolution.target
            is LaunchResolution.ConfirmationRequired -> {
                if (!confirmed) return AppLaunchOutcome.ConfirmationRequired(resolution.target)
                resolution.target
            }

            is LaunchResolution.NotInstalled ->
                return AppLaunchOutcome.Failed("app_not_installed", resolution.target)

            is LaunchResolution.QueryFailed ->
                return AppLaunchOutcome.Failed(resolution.reason, resolution.target)

            is LaunchResolution.Ambiguous ->
                return AppLaunchOutcome.Ambiguous(resolution.query, resolution.candidates)

            is LaunchResolution.Unsupported ->
                return AppLaunchOutcome.Failed("app_unsupported")

            is LaunchResolution.Invalid ->
                return AppLaunchOutcome.Failed("app_invalid_query:${resolution.reason}")
        }

        val hasIntent = runCatching { driver.hasLaunchIntent(target.packageName) }
            .getOrElse { error ->
                return AppLaunchOutcome.Failed(
                    "launch_intent_query_failed:${error.javaClass.simpleName}",
                    target,
                )
            }
        if (!hasIntent) {
            return AppLaunchOutcome.Failed("launch_intent_missing", target)
        }

        val started = runCatching { driver.start(target.packageName) }
        if (started.isFailure) {
            val error = started.exceptionOrNull()
            return AppLaunchOutcome.Failed(
                "start_activity_failed:${error?.javaClass?.simpleName ?: "unknown"}",
                target,
            )
        }

        val deadline = timeoutMs
        var waited = 0L
        var lastSeen: String? = null
        while (waited <= deadline) {
            // F6-5：探针取消（CE）必须原样重抛，不得被 runCatching 吞成 null 继续轮询。
            val current = try {
                probe.currentPackage()
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                null
            }
            lastSeen = current
            if (current?.trim() == target.packageName) {
                return AppLaunchOutcome.Launched(target)
            }
            if (waited == deadline) break
            sleeper(pollIntervalMs)
            waited += pollIntervalMs
        }
        return AppLaunchOutcome.Failed("foreground_timeout:$lastSeen", target)
    }

    companion object {
        /** 冷启动前台核对窗口：放宽到 8s 以兼容大 App 冷启动开屏广告与国产 ROM 后台拉起。 */
        const val DEFAULT_FOREGROUND_TIMEOUT_MS = 8_000L
        const val DEFAULT_POLL_INTERVAL_MS = 100L
    }
}
