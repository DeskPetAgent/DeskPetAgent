package com.xiaod.agent.core.cua

/**
 * 系统「已启用无障碍服务」列表条目匹配（纯 Kotlin，可 JVM 单测）。
 *
 * Android / 小米 HyperOS 写入 `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` 的组件名既可能是全路径
 * `com.xiaod.agent/com.xiaod.agent.core.cua.XiaoDAccessibilityService`，也可能是短组件名
 * `com.xiaod.agent/.core.cua.XiaoDAccessibilityService`；这里按 `ComponentName.unflattenFromString`
 * 的语义把 `.` 开头的短类名补全为 `包名 + 类名` 后再精确比对，避免真机已开启却被 UI 误判「未授权」。
 */
object AccessibilityEnabledMatcher {
    fun matches(entry: String, packageName: String, serviceClassName: String): Boolean {
        val trimmed = entry.trim()
        if (trimmed.isEmpty()) return false
        val slash = trimmed.indexOf('/')
        if (slash <= 0 || slash >= trimmed.length - 1) return false
        val pkg = trimmed.substring(0, slash).trim()
        var cls = trimmed.substring(slash + 1).trim()
        if (pkg.isEmpty() || cls.isEmpty()) return false
        if (cls.startsWith(".")) cls = pkg + cls
        return pkg == packageName && cls == serviceClassName
    }
}
