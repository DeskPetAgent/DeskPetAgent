package com.xiaod.agent.core.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsageSummaryTest {

    @Test
    fun `stage stats separate cold start tool loop follow up compaction and post compaction`() {
        val records = listOf(
            record(1, UsageStage.SERVER_COLD_START, hit = 0, miss = 100),
            record(2, UsageStage.TASK_FIRST_TURN, hit = 50, miss = 50),
            record(3, UsageStage.TOOL_LOOP_TURN, hit = 80, miss = 20),
            record(4, UsageStage.FOLLOW_UP_TURN, hit = 90, miss = 10),
            record(5, UsageStage.COMPACTION_CALL, hit = 0, miss = 40),
            record(6, UsageStage.POST_COMPACTION, hit = 40, miss = 60),
            record(7, UsageStage.CONNECTIVITY_TEST, hit = 0, miss = 5),
        )

        val stats = UsageSummary.stageStats(records)
        assertEquals(6, stats.size)
        assertEquals(0.0, stats[0].hitRate, 0.0001)
        assertEquals(0.5, stats[1].hitRate, 0.0001)
        assertEquals(0.8, stats[2].hitRate, 0.0001)
        assertEquals(0.9, stats[3].hitRate, 0.0001)
        assertEquals(0.0, stats[4].hitRate, 0.0001)
        assertEquals(0.4, stats[5].hitRate, 0.0001)

        val totals = UsageSummary.totals(records)
        assertEquals(6, totals.calls)
        assertEquals(260, totals.hitTokens)
        assertEquals(280, totals.missTokens)
    }

    @Test
    fun `markdown export contains evidence including legacy baseline without secrets`() {
        val records = listOf(
            record(1, UsageStage.COLD_START, hit = 0, miss = 100),
            record(2, UsageStage.MULTI_TURN, hit = 80, miss = 20),
        )

        val markdown = UsageSummary.markdown(records, 1_700_000_000_000L)

        assertTrue(markdown.contains("KV Cache"))
        assertTrue(markdown.contains("冷启动"))
        assertTrue(markdown.contains("连续多轮"))
        assertTrue(markdown.contains("命中率"))
        assertFalse(markdown.contains("sk-"))
    }

    @Test
    fun `markdown detail excludes connectivity test rows and keeps totals unchanged`() {
        val records = listOf(
            record(1, UsageStage.COLD_START, hit = 0, miss = 100),
            record(2, UsageStage.CONNECTIVITY_TEST, hit = 0, miss = 5),
            record(3, UsageStage.MULTI_TURN, hit = 80, miss = 20),
        )

        val markdown = UsageSummary.markdown(records, 1_700_000_000_000L)

        assertFalse(markdown.contains("连通性测试"))
        assertTrue(markdown.contains("- 总调用：2 次"))
        assertTrue(markdown.contains("- 累计 cache hit：80 tokens"))
        assertTrue(markdown.contains("- 累计 cache miss：120 tokens"))
    }

    @Test
    fun `markdown escapes pipe and newline in cells and keeps table column count`() {
        val base = record(1, UsageStage.COLD_START, hit = 10, miss = 90)
        val records = listOf(
            base.copy(
                taskId = "T|1",
                model = "model|pro\nnext-line",
                finishReason = "stop|reason\nmore",
            ),
        )

        val markdown = UsageSummary.markdown(records, 1_700_000_000_000L)

        assertFalse(markdown.contains("model|pro"))
        assertTrue(markdown.contains("model&#124;pro next-line"))
        assertTrue(markdown.contains("stop&#124;reason more"))
        val detailRow = markdown.lines().first { it.contains("model&#124;pro next-line") }
        // 12 列对应 13 个分隔竖线，转义后不应多出列
        assertEquals(13, detailRow.count { it == '|' })
        assertEquals(14, detailRow.split("|").size)
    }

    @Test
    fun `markdown detail rows are sorted stably by createdAt desc then id desc`() {
        val records = listOf(
            record(1, UsageStage.COLD_START, hit = 0, miss = 10).copy(
                taskId = "OLD",
                createdAt = 1_000L,
            ),
            record(2, UsageStage.MULTI_TURN, hit = 5, miss = 5).copy(
                taskId = "NEW",
                createdAt = 3_000L,
            ),
            record(3, UsageStage.MULTI_TURN, hit = 5, miss = 5).copy(
                taskId = "MID-A",
                createdAt = 2_000L,
            ),
            record(4, UsageStage.MULTI_TURN, hit = 5, miss = 5).copy(
                taskId = "MID-B",
                createdAt = 2_000L,
            ),
        )

        val markdown = UsageSummary.markdown(records, 1_700_000_000_000L)
        val detailLines = markdown.lines().filter { it.startsWith("| ") && it.contains("deepseek-chat") }
        assertEquals(4, detailLines.size)
        assertTrue(detailLines[0].contains("NEW"))
        assertTrue(detailLines[1].contains("MID-B"))
        assertTrue(detailLines[2].contains("MID-A"))
        assertTrue(detailLines[3].contains("OLD"))
    }

    private fun record(
        id: Long,
        stage: UsageStage,
        hit: Int,
        miss: Int,
    ) = LlmUsageRecord(
        id = id,
        taskId = "T1",
        createdAt = 1_700_000_000_000L + id,
        model = "deepseek-chat",
        roundIndex = id.toInt(),
        stageTag = stage.name,
        promptTokens = hit + miss,
        completionTokens = 10,
        cacheHitTokens = hit,
        cacheMissTokens = miss,
        latencyMs = 1_000L,
        compacted = stage == UsageStage.POST_COMPACTION,
        finishReason = "stop",
        note = null,
    )
}
