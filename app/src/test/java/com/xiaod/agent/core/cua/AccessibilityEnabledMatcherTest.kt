package com.xiaod.agent.core.cua

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P1 回归：无障碍开启检测必须兼容全路径与 HyperOS 常见的 `.Sub` 短组件名。
 */
class AccessibilityEnabledMatcherTest {

    private val pkg = "com.xiaod.agent"
    private val cls = "com.xiaod.agent.core.cua.XiaoDAccessibilityService"

    @Test
    fun `matches full component name`() {
        assertTrue(AccessibilityEnabledMatcher.matches("$pkg/$cls", pkg, cls))
    }

    @Test
    fun `matches short dot prefixed component name written by hyperos`() {
        assertTrue(
            AccessibilityEnabledMatcher.matches(
                "com.xiaod.agent/.core.cua.XiaoDAccessibilityService",
                pkg,
                cls,
            ),
        )
    }

    @Test
    fun `trims whitespace around entry`() {
        assertTrue(
            AccessibilityEnabledMatcher.matches(
                "  $pkg/.core.cua.XiaoDAccessibilityService ",
                pkg,
                cls,
            ),
        )
    }

    @Test
    fun `rejects other packages classes and malformed entries`() {
        assertFalse(AccessibilityEnabledMatcher.matches("com.other.app/.core.cua.XiaoDAccessibilityService", pkg, cls))
        assertFalse(AccessibilityEnabledMatcher.matches("$pkg/.core.cua.OtherService", pkg, cls))
        assertFalse(AccessibilityEnabledMatcher.matches("$pkg/", pkg, cls))
        assertFalse(AccessibilityEnabledMatcher.matches("", pkg, cls))
        assertFalse(AccessibilityEnabledMatcher.matches("no-slash-entry", pkg, cls))
    }
}
