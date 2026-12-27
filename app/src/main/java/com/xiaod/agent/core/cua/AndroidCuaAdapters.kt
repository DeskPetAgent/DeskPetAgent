package com.xiaod.agent.core.cua

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import com.xiaod.agent.core.state.TaskStateRepository

/**
 * 统一回收无障碍节点副本：API 33+ 虽把 recycle 标记为废弃，但低版本仍必须显式回收避免 native 泄漏。
 */
@Suppress("DEPRECATION")
internal fun recycleNodeQuietly(node: AccessibilityNodeInfo) {
    runCatching { node.recycle() }
}

/**
 * Android 侧包查询实现（Android 11+ 受 `<queries>` 可见性约束）。
 *
 * - `isInstalled` 查单包；`installedLaunchableApps` 通过 `ACTION_MAIN + CATEGORY_LAUNCHER` `<queries>`
 *   查询本机全部可启动桌面应用（排除自身、按包名去重、提取本地化桌面名、带 30s 短时缓存与显式刷新）；
 * - 热门短别名仅附加给「本机真实已装在目录里」的包名，绝不注入未安装应用或虚构别名。
 */
class AndroidPackageResolver(context: Context) : PackageResolver {
    private val appContext = context.applicationContext
    private val packageManager = appContext.packageManager
    private val ownPackageName = appContext.packageName
    private val cacheLock = Any()

    private data class CacheSnapshot(
        val apps: List<AppTarget>,
        val loadedElapsedMs: Long,
    )

    @Volatile
    private var cache: CacheSnapshot? = null

    override fun isInstalled(packageName: String): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0)
        }
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    override fun installedLaunchableApps(): List<AppTarget> {
        val now = SystemClock.elapsedRealtime()
        val snap = cache
        if (snap != null && now - snap.loadedElapsedMs in 0L until CACHE_TTL_MS) {
            return snap.apps
        }
        return synchronized(cacheLock) {
            val lockedNow = SystemClock.elapsedRealtime()
            val lockedSnap = cache
            if (lockedSnap != null && lockedNow - lockedSnap.loadedElapsedMs in 0L until CACHE_TTL_MS) {
                return@synchronized lockedSnap.apps
            }
            refreshLocked()
        }
    }

    override fun refreshInstalledLaunchableApps(): List<AppTarget> = synchronized(cacheLock) {
        refreshLocked()
    }

    private fun refreshLocked(): List<AppTarget> {
        val apps = queryLaunchableAppsOrNull()
        if (apps == null) {
            // 瞬时 Binder/PackageManager 异常时不把已有有效缓存覆写为 30 秒空表。
            return cache?.apps.orEmpty()
        }
        cache = CacheSnapshot(apps = apps, loadedElapsedMs = SystemClock.elapsedRealtime())
        return apps
    }

    private fun queryLaunchableAppsOrNull(): List<AppTarget>? {
        val intent = Intent(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
        val resolved: List<ResolveInfo> = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                packageManager.queryIntentActivities(intent, 0)
            }
        } catch (e: RuntimeException) {
            return null
        }

        val byPackage = LinkedHashMap<String, String>()
        resolved.forEach { info ->
            val pkg = info.activityInfo?.packageName?.trim().orEmpty()
            if (pkg.isEmpty() || pkg == ownPackageName || byPackage.containsKey(pkg)) return@forEach
            val label = runCatching { info.loadLabel(packageManager)?.toString()?.trim() }
                .getOrNull()
                .orEmpty()
            byPackage[pkg] = label.ifBlank { pkg }
        }

        return byPackage.entries
            .map { (pkg, label) ->
                val extraAliases = POPULAR_ALIASES[pkg].orEmpty()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && !it.equals(label, ignoreCase = true) }
                    .distinctBy { it.lowercase() }
                AppTarget(displayName = label, packageName = pkg, aliases = extraAliases)
            }
            .sortedWith(compareBy({ it.displayName.lowercase() }, { it.packageName }))
    }

    companion object {
        const val CACHE_TTL_MS = 30_000L

        /** 仅为无歧义热门 App 提供短别名；仅在对应包真实存在于本机桌面目录时附加。 */
        val POPULAR_ALIASES: Map<String, List<String>> = mapOf(
            "tv.danmaku.bili" to listOf("B站", "哔哩哔哩"),
            "com.autonavi.minimap" to listOf("高德", "高德地图"),
            "com.ss.android.ugc.aweme" to listOf("抖音"),
            "com.xingin.xhs" to listOf("小红书"),
            "com.baidu.BaiduMap" to listOf("百度", "百度地图"),
            "com.tencent.mobileqq" to listOf("QQ"),
            "com.taobao.taobao" to listOf("淘宝"),
            "com.sina.weibo" to listOf("微博"),
            "com.netease.cloudmusic" to listOf("网易云音乐"),
            "com.tencent.qqlive" to listOf("腾讯视频"),
            "com.qiyi.video" to listOf("爱奇艺"),
            "com.zhihu.android" to listOf("知乎"),
            "com.alibaba.android.rimet" to listOf("钉钉"),
        )
    }
}

/** 真实 `startActivity` 驱动：拿不到启动入口或抛异常都交给 [AppLaunchExecutor] 转结构化失败。 */
class AndroidAppLaunchDriver(context: Context) : AppLaunchDriver {
    private val appContext = context.applicationContext

    override fun hasLaunchIntent(packageName: String): Boolean =
        appContext.packageManager.getLaunchIntentForPackage(packageName) != null

    override fun start(packageName: String) {
        val intent = appContext.packageManager.getLaunchIntentForPackage(packageName)
            ?: throw IllegalStateException("launch_intent_missing")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        appContext.startActivity(intent)
    }
}

/** 前台包名探针：统一调无障碍服务 `currentForegroundPackage()`（多级回退且临时节点副本用完即回收）。 */
class AccessibilityForegroundProbe : ForegroundProbe {
    override suspend fun currentPackage(): String? =
        XiaoDAccessibilityService.current()?.currentForegroundPackage()
}

/**
 * 台账落账适配：把 [CuaLedgerSink] 转调 [TaskStateRepository] 的
 * `reserveExternalAction` / `markLedgerSucceeded` / `markLedgerFailed` / `markLedgerUnknown`。
 */
class RepositoryCuaLedgerSink(
    private val repository: TaskStateRepository,
) : CuaLedgerSink {
    override suspend fun reserve(
        taskId: String,
        stepId: String,
        confirmationId: String,
        actionType: String,
        actionId: String,
        actionTarget: String,
        actionContent: String,
        actionFingerprint: String,
    ): CuaLedgerReservation {
        val reservation = repository.reserveExternalAction(
            taskId = taskId,
            stepId = stepId,
            confirmationId = confirmationId,
            actionType = actionType,
            actionId = actionId,
            actionTarget = actionTarget,
            actionContent = actionContent,
            actionFingerprint = actionFingerprint,
        )
        return CuaLedgerReservation(
            created = reservation.created,
            ledgerId = reservation.ledger?.id,
        )
    }

    override suspend fun markSucceeded(ledgerId: String, summary: String) {
        repository.markLedgerSucceeded(ledgerId, summary)
    }

    override suspend fun markFailed(ledgerId: String, summary: String) {
        repository.markLedgerFailed(ledgerId, summary)
    }

    override suspend fun markUnknown(ledgerId: String, summary: String) {
        repository.markLedgerUnknown(ledgerId, summary)
    }
}
