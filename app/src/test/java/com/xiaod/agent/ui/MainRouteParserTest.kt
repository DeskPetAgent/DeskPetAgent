package com.xiaod.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class MainRouteParserTest {

    @Test
    fun `voice reopen action always maps to ReopenVoice even with reopen data uri`() {
        val route = parseMainRoute(
            action = ACTION_VOICE_REOPEN_ROUTE,
            dataString = "xiaod://voice/reopen",
            rawTaskExtra = "task-should-not-win",
        )
        assertEquals(MainRoute.ReopenVoice, route)
    }

    @Test
    fun `voice reopen action with null extras maps to ReopenVoice`() {
        assertEquals(MainRoute.ReopenVoice, parseMainRoute(ACTION_VOICE_REOPEN_ROUTE, null, null))
    }

    @Test
    fun `string extra task id is trimmed and opens task`() {
        assertEquals(
            MainRoute.OpenTask("t123"),
            parseMainRoute(null, null, "  t123  "),
        )
    }

    @Test
    fun `extra takes priority over data uri`() {
        assertEquals(
            MainRoute.OpenTask("from-extra"),
            parseMainRoute(null, "xiaod://task/from-data", "from-extra"),
        )
    }

    @Test
    fun `non string extra types are ignored without throwing`() {
        assertEquals(MainRoute.DefaultOpen, parseMainRoute(null, null, 12345))
        assertEquals(MainRoute.DefaultOpen, parseMainRoute(null, null, true))
        assertEquals(MainRoute.DefaultOpen, parseMainRoute(null, null, listOf("x")))
    }

    @Test
    fun `blank or oversized extra is ignored`() {
        assertEquals(MainRoute.DefaultOpen, parseMainRoute(null, null, ""))
        assertEquals(MainRoute.DefaultOpen, parseMainRoute(null, null, "   "))
        assertEquals(MainRoute.DefaultOpen, parseMainRoute(null, null, "a".repeat(129)))
        assertEquals(
            MainRoute.OpenTask("a".repeat(128)),
            parseMainRoute(null, null, "a".repeat(128)),
        )
        assertEquals(
            MainRoute.OpenTask("b".repeat(127)),
            parseMainRoute(null, null, "b".repeat(127)),
        )
    }

    @Test
    fun `task uri last segment opens task`() {
        assertEquals(MainRoute.OpenTask("t123"), parseMainRoute(null, "xiaod://task/t123", null))
        assertEquals(MainRoute.OpenTask("t123"), parseMainRoute(null, "xiaod://task/t123/", null))
        assertEquals(MainRoute.OpenTask("abc"), parseMainRoute(null, "xiaod://task/abc", null))
    }

    @Test
    fun `voice current uri returns VoiceCurrent and does not open task`() {
        assertEquals(MainRoute.VoiceCurrent, parseMainRoute(null, "xiaod://voice/current", null))
    }

    @Test
    fun `reopen path segment is never treated as task id`() {
        assertEquals(MainRoute.DefaultOpen, parseMainRoute(null, "xiaod://voice/reopen", null))
    }

    @Test
    fun `uri segment longer than 128 is ignored`() {
        assertEquals(MainRoute.DefaultOpen, parseMainRoute(null, "xiaod://task/${"c".repeat(129)}", null))
        assertEquals(
            MainRoute.OpenTask("d".repeat(128)),
            parseMainRoute(null, "xiaod://task/${"d".repeat(128)}", null),
        )
    }

    @Test
    fun `malformed uri does not throw`() {
        assertEquals(MainRoute.DefaultOpen, parseMainRoute(null, "http://[invalid", null))
        assertEquals(MainRoute.DefaultOpen, parseMainRoute(null, "%%%not a uri%%%", null))
        assertEquals(MainRoute.DefaultOpen, parseMainRoute(null, "", null))
    }

    @Test
    fun `null action and null data returns DefaultOpen`() {
        assertEquals(MainRoute.DefaultOpen, parseMainRoute(null, null, null))
    }
}
