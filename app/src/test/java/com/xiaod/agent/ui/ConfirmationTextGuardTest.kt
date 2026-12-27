package com.xiaod.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfirmationTextGuardTest {

    @Test
    fun `normal multiline text with tabs and punctuation is not flagged`() {
        val result = ConfirmationTextGuard.inspect(
            "妈妈",
            "吃过了，晚上七点到家。\n\t带了水果\r\n一切正常！",
        )
        assertFalse(result.isSuspicious)
        assertEquals(0, result.suspiciousCount)
    }

    @Test
    fun `unicode bidi override is detected without mutating original content`() {
        val spoofed = "安全链接\u202Egpj.exe"
        val result = ConfirmationTextGuard.inspect(spoofed)
        assertTrue(result.isSuspicious)
        assertTrue(result.hasBidi)
        assertFalse(result.hasControl)
        assertEquals(1, result.suspiciousCount)
        assertTrue(result.codepoints.contains("U+202E"))
    }

    @Test
    fun `ascii control characters are detected alongside bidi isolates`() {
        val input = "正常\u0007提示\u2066伪装\u2069"
        val result = ConfirmationTextGuard.inspect(input)
        assertTrue(result.isSuspicious)
        assertTrue(result.hasBidi)
        assertTrue(result.hasControl)
        assertEquals(3, result.suspiciousCount)
        assertTrue(result.codepoints.contains("U+0007"))
        assertTrue(result.codepoints.contains("U+2066"))
    }

    @Test
    fun `zero width space bom and soft hyphen flagged while emoji zwj allowed`() {
        assertTrue(ConfirmationTextGuard.inspect("paypa\u200Bl.com").isSuspicious)
        assertTrue(ConfirmationTextGuard.inspect("\uFEFFadmin").isSuspicious)
        assertTrue(ConfirmationTextGuard.inspect("pass\u00ADword").isSuspicious)
        assertTrue(ConfirmationTextGuard.inspect("line\u0085break").isSuspicious)
        assertFalse(ConfirmationTextGuard.inspect("👩\u200D💻 家庭聚会").isSuspicious)
        assertFalse(ConfirmationTextGuard.inspect("می\u200Cخواهم").isSuspicious)
    }
}
