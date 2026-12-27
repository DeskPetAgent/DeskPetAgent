package com.xiaod.agent.core.cua

/** 已安装包查询接口：Android 侧用 PackageManager 实现，JVM 单测注入假实现。 */
interface PackageResolver {
    fun isInstalled(packageName: String): Boolean

    /**
     * 本机所有可启动桌面应用目录（已排除小 D 自身并按包名去重）。
     * 默认返回空列表以保持既有 JVM 单测与旧实现零破坏；Android 侧由 `AndroidPackageResolver` 动态提供。
     */
    fun installedLaunchableApps(): List<AppTarget> = emptyList()

    /** 显式绕过短时缓存刷新本机应用目录（供面板「刷新应用索引」与权限变更后重查）。 */
    fun refreshInstalledLaunchableApps(): List<AppTarget> = installedLaunchableApps()
}

/** 指令来源：只有用户原始指令里明确点名 App 才允许 L0 直达；模型计划/中途切换必须 R1 确认。 */
enum class LaunchOrigin {
    USER_EXPLICIT,
    MODEL_PLANNED,
}

data class AppTarget(
    val displayName: String,
    val packageName: String,
    val aliases: List<String> = emptyList(),
)

sealed interface LaunchResolution {
    /** 用户明确点名且已安装：L0 直接打开，不需要再询问。 */
    data class Ready(val target: AppTarget) : LaunchResolution

    /** 模型计划/任务中途切换：即使已安装也必须走 R1 手动确认，不得直接拉起。 */
    data class ConfirmationRequired(val target: AppTarget) : LaunchResolution

    /** 明确点名但未安装：如实说明，不猜测替代 App。 */
    data class NotInstalled(val target: AppTarget) : LaunchResolution

    /** 包查询本身失败（如 Android 11+ 包可见性限制）；不谎报未安装、不外抛异常。 */
    data class QueryFailed(val target: AppTarget, val reason: String) : LaunchResolution

    /** 命中多个候选应用：如实列出候选让用户明确选择，绝不猜测其一。 */
    data class Ambiguous(val query: String, val candidates: List<AppTarget>) : LaunchResolution

    /** 不在已知映射中，也不像包名：不猜，交回上层处理。 */
    data class Unsupported(val query: String) : LaunchResolution

    /** 空指令、超长或含非法字符。 */
    data class Invalid(val reason: String) : LaunchResolution
}

/**
 * L0 本地直达：处理用户明确点名的 App（内置常用 App + 本机动态可启动应用目录 + 合法包名）。
 *
 * 任务中途切换到未点名 App 属于 R1，必须由 CuaRiskGate 挂起确认卡；`resolve` 强制传入
 * [LaunchOrigin]，`MODEL_PLANNED` 永远不会返回免确认的 [LaunchResolution.Ready]。
 */
object AppLauncherTool {
    val KNOWN_APPS: List<AppTarget> = listOf(
        AppTarget("美团", "com.sankuai.meituan"),
        AppTarget("京东", "com.jingdong.app.mall", aliases = listOf("京东商城")),
        AppTarget("微信", "com.tencent.mm"),
        AppTarget("东方财富", "com.eastmoney.android.berlin", aliases = listOf("东方财富网")),
    )

    private val POLITE_PREFIXES = listOf("请帮我", "麻烦你", "帮我", "麻烦", "请")
    private val VERB_PREFIXES = listOf("打开", "启动", "进入", "运行")
    private val APP_SUFFIX = Regex("""(?i)(?:app|应用|客户端)$""")
    private val TRAILING_PUNCT = Regex("""[\s。.!！?？,，;；~～]+$""")
    private val PACKAGE_RE = Regex("""^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+$""")
    private val PACKAGE_ANY_CASE_RE = Regex("""(?i)^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+$""")
    private const val MAX_QUERY_CHARS = 60

    /** 去掉「请帮我 / 打开」等固定前缀、尾部标点与 App 后缀；纯包名不被剥坏。 */
    fun normalizeQuery(raw: String): String {
        var text = TRAILING_PUNCT.replace(raw.trim().take(MAX_QUERY_CHARS), "").trim()
        while (true) {
            val prefix = POLITE_PREFIXES.firstOrNull { text.startsWith(it) } ?: break
            text = text.removePrefix(prefix).trimStart(' ', '　', ':', '：')
        }
        val verb = VERB_PREFIXES.firstOrNull { text.startsWith(it) }
        if (verb != null) {
            text = text.removePrefix(verb).trimStart(' ', '　', ':', '：')
            if (text.startsWith("一下")) {
                text = text.removePrefix("一下").trimStart(' ', '　', ':', '：')
            }
        }
        text = TRAILING_PUNCT.replace(text, "").trim()
        if (PACKAGE_RE.matches(text)) return text
        val withoutSuffix = APP_SUFFIX.replace(text, "").trim()
        if (withoutSuffix.isNotEmpty()) text = withoutSuffix
        return TRAILING_PUNCT.replace(text, "").trim()
    }

    fun resolve(rawQuery: String, resolver: PackageResolver, origin: LaunchOrigin): LaunchResolution {
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty()) {
            return LaunchResolution.Invalid("指令为空")
        }
        if (trimmed.length > MAX_QUERY_CHARS) {
            return LaunchResolution.Invalid("指令过长")
        }
        if (trimmed.any { it.code < 0x20 || it.code == 0x7f } || trimmed.any { it in "/\\|<>\"'" }) {
            return LaunchResolution.Invalid("指令包含非法字符")
        }
        val query = normalizeQuery(trimmed)
        if (query.isEmpty()) {
            return LaunchResolution.Invalid("缺少要打开的应用名")
        }
        val lower = query.lowercase()
        // 1) 先查内置 KNOWN_APPS 精确名称/别名（保持向后兼容与既有确认语义）。
        val known = KNOWN_APPS.firstOrNull { target ->
            target.displayName.equals(query, ignoreCase = true) ||
                target.displayName.lowercase() == lower ||
                target.aliases.any { it.equals(query, ignoreCase = true) || it.lowercase() == lower }
        }
        if (known != null) return resolveInstalledPackage(known, resolver, origin)

        // 2) 合法显式包名（小写）：按包名查安装状态；动态目录里能拿到真实桌面名时一并附上。
        if (PACKAGE_RE.matches(query)) {
            val dynamicLabel = queryInstalledApps(resolver)
                .firstOrNull { it.packageName == query }
                ?.displayName
                ?.takeIf { it.isNotBlank() }
            return resolveInstalledPackage(
                AppTarget(displayName = dynamicLabel ?: query, packageName = query),
                resolver,
                origin,
            )
        }
        if (PACKAGE_ANY_CASE_RE.matches(query)) {
            return LaunchResolution.Invalid("包名必须使用小写字母")
        }

        // 3) 本机动态可启动应用目录：精确匹配优先，其次唯一前缀/包含匹配，多候选如实 Ambiguous。
        val installedApps = queryInstalledApps(resolver)
        if (installedApps.isEmpty()) {
            return LaunchResolution.Unsupported(query.take(40))
        }
        val exact = installedApps.filter { app -> app.matchesExact(query) }
            .distinctBy { it.packageName }
        when (exact.size) {
            1 -> return targetResolution(exact.single(), origin)
            in 2..Int.MAX_VALUE -> return LaunchResolution.Ambiguous(query.take(40), exact.take(MAX_CANDIDATES))
        }

        if (query.length >= MIN_FUZZY_QUERY_CHARS) {
            val candidates = installedApps.filter { app -> app.matchesFuzzy(query) }
                .distinctBy { it.packageName }
            when (candidates.size) {
                1 -> return targetResolution(candidates.single(), origin)
                in 2..Int.MAX_VALUE ->
                    return LaunchResolution.Ambiguous(query.take(40), candidates.take(MAX_CANDIDATES))
            }
        }
        return LaunchResolution.Unsupported(query.take(40))
    }

    private const val MIN_FUZZY_QUERY_CHARS = 2
    private const val MAX_CANDIDATES = 8

    private fun queryInstalledApps(resolver: PackageResolver): List<AppTarget> =
        runCatching { resolver.installedLaunchableApps() }.getOrDefault(emptyList())
            .filter { it.packageName.isNotBlank() && it.displayName.isNotBlank() }

    private fun AppTarget.matchesExact(query: String): Boolean {
        val folded = foldAppKey(query)
        if (folded.isEmpty()) return false
        return foldAppKey(displayName) == folded || aliases.any { foldAppKey(it) == folded }
    }

    private fun foldAppKey(raw: String): String = raw.trim().replace(" ", "").lowercase()

    private fun AppTarget.matchesFuzzy(query: String): Boolean =
        displayName.contains(query, ignoreCase = true) ||
            aliases.any { it.isNotBlank() && it.contains(query, ignoreCase = true) }

    private fun resolveInstalledPackage(
        target: AppTarget,
        resolver: PackageResolver,
        origin: LaunchOrigin,
    ): LaunchResolution {
        val installed = runCatching { resolver.isInstalled(target.packageName) }
            .getOrElse { error ->
                return LaunchResolution.QueryFailed(
                    target = target,
                    reason = "package_query_failed:${error.javaClass.simpleName}",
                )
            }
        if (!installed) return LaunchResolution.NotInstalled(target)
        return targetResolution(target, origin)
    }

    private fun targetResolution(target: AppTarget, origin: LaunchOrigin): LaunchResolution =
        when (origin) {
            LaunchOrigin.USER_EXPLICIT -> LaunchResolution.Ready(target)
            LaunchOrigin.MODEL_PLANNED -> LaunchResolution.ConfirmationRequired(target)
        }
}
