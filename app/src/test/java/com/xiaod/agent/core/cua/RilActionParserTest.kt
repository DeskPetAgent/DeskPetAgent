package com.xiaod.agent.core.cua

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RilActionParserTest {

    private fun ok(line: String): RilAction {
        val outcome = RilActionParser.parseLine(line)
        assertTrue("expected success: $line -> $outcome", outcome is RilParseOutcome.Success)
        return (outcome as RilParseOutcome.Success).action
    }

    private fun fail(line: String): RilParseError {
        val outcome = RilActionParser.parseLine(line)
        assertTrue("expected failure: $line -> $outcome", outcome is RilParseOutcome.Failure)
        return (outcome as RilParseOutcome.Failure).error
    }

    @Test
    fun `parses all documented compact actions`() {
        assertEquals(RilAction.TapNode(14), ok("«tap#14»"))
        assertEquals(RilAction.TapPoint(511, 413), ok("«tap@511,413»"))
        assertEquals(RilAction.Scroll(ScrollDirection.DOWN, 0.6f), ok("«scroll!down,0.6»"))
        assertEquals(RilAction.Back, ok("«back»"))
        assertEquals(RilAction.TypeText(7, "吃过了"), ok("«type#7!\"吃过了\"»"))
        assertEquals(RilAction.Read("今日持仓盈亏 +1,284.50 元"), ok("«read!\"今日持仓盈亏 +1,284.50 元\"»"))
        assertEquals(
            RilAction.ConfirmSend(target = "妈妈", content = "吃过了"),
            ok("«confirm!send_message|妈妈|吃过了»"),
        )
        assertEquals(RilAction.Handoff("payment_page"), ok("«handoff!payment_page»"))
        assertEquals(RilAction.OpenApp("com.sankuai.meituan"), ok("«open!com.sankuai.meituan»"))
    }

    @Test
    fun `supports whitespace escapes nfc and chinese payloads`() {
        assertEquals(RilAction.TapNode(3), ok("  « tap#3 »  "))
        val typed = ok("«type#7!\"他说\\\"吃过了\\\"\"»") as RilAction.TypeText
        assertEquals("他说\"吃过了\"", typed.text)
        val backslash = ok("«type#7!\"C:\\\\tmp\"»") as RilAction.TypeText
        assertEquals("C:\\tmp", backslash.text)
        val confirm = ok("«confirm!send_message|妈妈|今天 18:30 到家，帮我留门\"»") as RilAction.ConfirmSend
        assertEquals("妈妈", confirm.target)
        assertEquals("今天 18:30 到家，帮我留门\"", confirm.content)
        assertEquals(RilAction.TapPoint(0, 1000), ok("«tap@0,1000»"))
        assertEquals(RilAction.Scroll(ScrollDirection.LEFT, 1f), ok("«scroll!left,1.0»"))
        assertEquals(RilAction.TypeText(1, "é"), ok("«type#1!\"e\u0301\"»"))
    }

    @Test
    fun `parses valid multiline batch and reports line numbers on errors`() {
        val valid = RilActionParser.parse(
            "«tap#14»\n\n  «read!\"今日持仓盈亏 +1,284.50 元\"»\r\n«back»",
        )
        assertTrue(valid.ok)
        assertEquals(3, valid.actions.size)
        assertEquals(RilAction.TapNode(14), valid.actions[0])
        assertEquals(RilAction.Read("今日持仓盈亏 +1,284.50 元"), valid.actions[1])
        assertEquals(RilAction.Back, valid.actions[2])

        val mixed = RilActionParser.parse(
            "«tap#14»\n\n  «read!\"今日持仓盈亏 +1,284.50 元\"»\r\n«tap#oops»\n«back»",
        )
        assertFalse(mixed.ok)
        assertTrue("strict batch must not return partial actions", mixed.actions.isEmpty())
        assertEquals(1, mixed.errors.size)
        assertEquals(4, mixed.errors[0].line)
        assertEquals(RilActionParser.ERR_BAD_ARGS, mixed.errors[0].code)
    }

    @Test
    fun `rejects malformed injected and unsafe unicode instructions`() {
        val cases = listOf(
            "tap#14" to RilActionParser.ERR_NOT_WRAPPED,
            "«tap#14" to RilActionParser.ERR_UNTERMINATED,
            "«»" to RilActionParser.ERR_BAD_ARGS,
            "«tap#0»" to RilActionParser.ERR_OUT_OF_RANGE,
            "«tap#abc»" to RilActionParser.ERR_BAD_ARGS,
            "«tap#100000»" to RilActionParser.ERR_OUT_OF_RANGE,
            "«tap@1001,10»" to RilActionParser.ERR_OUT_OF_RANGE,
            "«tap@1,2,3»" to RilActionParser.ERR_BAD_ARGS,
            "«tap@-1,2»" to RilActionParser.ERR_BAD_ARGS,
            "«scroll!sideways,0.5»" to RilActionParser.ERR_BAD_ARGS,
            "«scroll!down,0»" to RilActionParser.ERR_OUT_OF_RANGE,
            "«scroll!down,1.5»" to RilActionParser.ERR_OUT_OF_RANGE,
            "«scroll!down,-0.2»" to RilActionParser.ERR_OUT_OF_RANGE,
            "«scroll!down,NaN»" to RilActionParser.ERR_BAD_ARGS,
            "«scroll!down»" to RilActionParser.ERR_BAD_ARGS,
            "«back!x»" to RilActionParser.ERR_BAD_ARGS,
            "«type#7!吃过了»" to RilActionParser.ERR_BAD_QUOTED,
            "«type#7!\"unterminated»" to RilActionParser.ERR_BAD_QUOTED,
            "«type#7!\"a\"b\"»" to RilActionParser.ERR_TRAILING_GARBAGE,
            "«type#7!\"bad\\q\"»" to RilActionParser.ERR_INVALID_ESCAPE,
            "«type#7!\"好的\\n\"»" to RilActionParser.ERR_CONTROL_CHAR,
            "«type#7!\"好的\\t\"»" to RilActionParser.ERR_CONTROL_CHAR,
            "«type#7!\"a«b\"»" to RilActionParser.ERR_MARKER_INJECTION,
            "«confirm!send_message|妈妈»" to RilActionParser.ERR_BAD_ARGS,
            "«confirm!send_message||吃过了»" to RilActionParser.ERR_BAD_ARGS,
            "«confirm!send_message|张|三|你好»" to RilActionParser.ERR_BAD_ARGS,
            "«confirm!send_message|妈妈|好|就这样»" to RilActionParser.ERR_BAD_ARGS,
            "«confirm!transfer_money|妈妈|100»" to RilActionParser.ERR_UNSUPPORTED_CONFIRM,
            "«confirm!send_message|妈\u200B妈|吃过了»" to RilActionParser.ERR_UNSAFE_UNICODE,
            "«confirm!send_message|妈妈|\u202Egnp.exe\u202C»" to RilActionParser.ERR_UNSAFE_UNICODE,
            "«confirm!send_message|妈妈|第一行\u2028第二行»" to RilActionParser.ERR_UNSAFE_UNICODE,
            "«read!\"a\u0085b\"»" to RilActionParser.ERR_UNSAFE_UNICODE,
            "«handoff!»" to RilActionParser.ERR_BAD_ARGS,
            "«handoff!payment page»" to RilActionParser.ERR_BAD_ARGS,
            "«open!not a package»" to RilActionParser.ERR_BAD_ARGS,
            "«open!com»" to RilActionParser.ERR_BAD_ARGS,
            "«tap#14»«tap#15»" to RilActionParser.ERR_MARKER_INJECTION,
            "«unknown!x»" to RilActionParser.ERR_UNKNOWN_ACTION,
            "«type#7!\"a\u0000b\"»" to RilActionParser.ERR_CONTROL_CHAR,
        )
        cases.forEach { (line, expected) ->
            val error = fail(line)
            assertEquals("line=$line", expected, error.code)
            assertTrue("error message must not echo payload: $line", !error.message.contains("吃过了"))
        }
    }

    @Test
    fun `enforces length batch and error limits without echoing secrets`() {
        val longText = "«type#7!\"" + "a".repeat(RilActionParser.MAX_TEXT_CHARS + 1) + "\"»"
        assertEquals(RilActionParser.ERR_TOO_LONG, fail(longText).code)

        val longLine = "«read!\"" + "a".repeat(RilActionParser.MAX_LINE_CHARS) + "\"»"
        assertEquals(RilActionParser.ERR_TOO_LONG, fail(longLine).code)

        val secretLine = "«confirm!send_message|妈妈|secret-body-xyz"
        val secretError = fail(secretLine)
        assertFalse(secretError.message.contains("secret-body-xyz"))
        assertFalse(secretError.message.contains("妈妈"))

        val many = (1..(RilActionParser.MAX_ACTIONS + 3)).joinToString("\n") { "«back»" }
        val batch = RilActionParser.parse(many)
        assertTrue(batch.actions.isEmpty())
        assertTrue(batch.errors.any { it.code == RilActionParser.ERR_TOO_MANY_ACTIONS })

        val flood = RilActionParser.parse("«bad»\n".repeat(20_000))
        assertTrue(flood.actions.isEmpty())
        assertTrue(flood.errors.size <= RilActionParser.MAX_ERRORS + 1)
        assertTrue(flood.errors.any { it.code == RilActionParser.ERR_TOO_MANY_ERRORS })
    }

    @Test
    fun `stream parser is all-or-nothing bounded and resets per round`() {
        val parser = RilActionParser.StreamParser()
        val first = parser.feed("«tap#14»\n«scr")
        assertEquals(listOf(RilAction.TapNode(14)), first.actions)
        assertTrue(first.errors.isEmpty())

        val second = parser.feed("oll!down,0.6»\n\n«confirm!send_message|妈妈|吃过了»\n")
        assertEquals(2, second.actions.size)
        assertEquals(RilAction.Scroll(ScrollDirection.DOWN, 0.6f), second.actions[0])
        assertEquals(RilAction.ConfirmSend("妈妈", "吃过了"), second.actions[1])
        val done = parser.finish()
        assertTrue(done.actions.isEmpty())
        assertTrue(done.errors.isEmpty())

        // 同一回合内坏行会让本批合法动作一并作废（全或无）。
        val mixed = RilActionParser.StreamParser().feed("«read!\"x»\n«confirm!send_message|别人|你好»\n")
        assertTrue(mixed.actions.isEmpty())
        assertEquals(listOf(RilActionParser.ERR_BAD_QUOTED), mixed.errors.map { it.code })

        // finish 后重置：下一回合重新拥有完整配额。
        val round = RilActionParser.StreamParser()
        val batch1 = round.feed((1..20).joinToString("\n") { "«back»" } + "\n")
        assertEquals(20, batch1.actions.size)
        round.finish()
        val batch2 = round.feed((1..20).joinToString("\n") { "«back»" } + "\n")
        assertEquals(20, batch2.actions.size)
        assertTrue(batch2.errors.isEmpty())

        val dangling = RilActionParser.StreamParser()
        assertTrue(dangling.feed("«tap#1").actions.isEmpty())
        val tail = dangling.finish()
        assertEquals(RilActionParser.ERR_UNTERMINATED, tail.errors.single().code)

        val overflow = RilActionParser.StreamParser(maxBufferChars = 16)
        val overflowResult = overflow.feed("«" + "a".repeat(24))
        assertEquals(RilActionParser.ERR_TOO_LONG, overflowResult.errors.single().code)

        val flood = RilActionParser.StreamParser().feed("«bad»\n".repeat(20_000))
        assertTrue(flood.actions.isEmpty())
        assertTrue(flood.errors.size <= RilActionParser.MAX_ERRORS + 1)
    }
}
