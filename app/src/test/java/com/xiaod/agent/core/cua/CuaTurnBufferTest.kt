package com.xiaod.agent.core.cua

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** §3.5 N-06 整回合 RIL 缓冲：任何一块出错，整回合执行计数严格为 0。 */
class CuaTurnBufferTest {

    @Test
    fun `clean turn buffers all chunks and only exposes actions after finish`() {
        val buffer = CuaTurnBuffer()
        assertTrue(buffer.feed("«tap#14»\n"))
        assertTrue(buffer.feed("«read!\"今日持仓盈亏 +1,284.50 元\"»\n"))
        val result = buffer.finish()

        assertTrue(result.ok)
        assertTrue(result.executable)
        assertEquals(2, result.actions.size)
        assertEquals(RilAction.TapNode(14), result.actions[0])
        assertTrue(result.errors.isEmpty())
    }

    @Test
    fun `error in later chunk poisons whole turn and yields zero actions`() {
        val buffer = CuaTurnBuffer()
        assertTrue(buffer.feed("«tap#14»\n"))
        // 后块报错：未闭合 »
        assertFalse(buffer.feed("«tap#15\n"))
        val result = buffer.finish()

        assertFalse(result.ok)
        assertFalse(result.executable)
        assertTrue("整回合执行计数必须为 0", result.actions.isEmpty())
        assertTrue(result.errors.isNotEmpty())
    }

    @Test
    fun `unterminated tail at finish poisons whole turn`() {
        val buffer = CuaTurnBuffer()
        assertTrue(buffer.feed("«tap#14»\n"))
        val result = buffer.finishWithTail("«tap#15")

        assertFalse(result.executable)
        assertTrue(result.actions.isEmpty())
        assertTrue(result.errors.any { it.code == RilActionParser.ERR_UNTERMINATED })
    }

    @Test
    fun `errors expose only line and code and never echo payload`() {
        val secretPayload = "«type#7!\"妈妈的验证码 482910\""
        val buffer = CuaTurnBuffer()
        buffer.feed(secretPayload)
        val result = buffer.finish()

        assertFalse(result.executable)
        assertTrue(result.errors.isNotEmpty())
        result.errors.forEach { error ->
            assertTrue(error.line > 0)
            assertTrue(error.code.isNotBlank())
        }
        val rendered = result.errors.joinToString(" ") { "${it.line}:${it.code}" }
        assertFalse("错误信息不得回显原始载荷", rendered.contains("482910"))
        assertFalse(rendered.contains("验证码"))
    }

    @Test
    fun `reset clears poisoned state`() {
        val buffer = CuaTurnBuffer()
        buffer.feed("«tap#bad»\n")
        assertFalse(buffer.finish().executable)
        buffer.reset()

        assertTrue(buffer.feed("«tap#14»\n"))
        val result = buffer.finish()
        assertTrue(result.executable)
        assertEquals(1, result.actions.size)
    }

    @Test
    fun `marker injection in a chunk poisons the turn`() {
        val buffer = CuaTurnBuffer()
        buffer.feed("«tap#14»\n«tap#15»«tap#16»\n")
        val result = buffer.finish()
        assertFalse(result.executable)
        assertTrue(result.actions.isEmpty())
    }

    private fun CuaTurnBuffer.finishWithTail(tail: String): CuaTurnResult {
        feed(tail)
        return finish()
    }
}
