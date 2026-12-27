package com.xiaod.agent.core.llm

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class UsageStageStat(
    val stage: UsageStage,
    val calls: Int,
    val hitTokens: Int,
    val missTokens: Int,
    val promptTokens: Int,
    val completionTokens: Int,
    val latencyMs: Long,
) {
    val cacheTotal: Int get() = hitTokens + missTokens
    val hitRate: Double
        get() = if (cacheTotal <= 0) 0.0 else hitTokens.toDouble() / cacheTotal
    val averageLatencyMs: Long
        get() = if (calls <= 0) 0 else latencyMs / calls
}

data class UsageTotals(
    val calls: Int,
    val hitTokens: Int,
    val missTokens: Int,
    val promptTokens: Int,
    val completionTokens: Int,
) {
    val cacheTotal: Int get() = hitTokens + missTokens
    val hitRate: Double
        get() = if (cacheTotal <= 0) 0.0 else hitTokens.toDouble() / cacheTotal
}

object UsageSummary {
    private val coreStages = listOf(
        UsageStage.SERVER_COLD_START,
        UsageStage.TASK_FIRST_TURN,
        UsageStage.TOOL_LOOP_TURN,
        UsageStage.FOLLOW_UP_TURN,
        UsageStage.COMPACTION_CALL,
        UsageStage.POST_COMPACTION,
    )

    private val legacyStages = listOf(
        UsageStage.COLD_START,
        UsageStage.MULTI_TURN,
    )

    fun totals(records: List<LlmUsageRecord>): UsageTotals {
        val real = records.filter { it.stageTag != UsageStage.CONNECTIVITY_TEST.name }
        return UsageTotals(
            calls = real.size,
            hitTokens = real.sumOf { it.cacheHitTokens },
            missTokens = real.sumOf { it.cacheMissTokens },
            promptTokens = real.sumOf { it.promptTokens },
            completionTokens = real.sumOf { it.completionTokens },
        )
    }

    fun stageStats(records: List<LlmUsageRecord>): List<UsageStageStat> {
        val primary = coreStages.map { stage -> buildStat(stage, records) }
        val historical = legacyStages
            .map { stage -> buildStat(stage, records) }
            .filter { it.calls > 0 }
        return primary + historical
    }

    private fun buildStat(stage: UsageStage, records: List<LlmUsageRecord>): UsageStageStat {
        val rows = records.filter { it.stageTag == stage.name }
        return UsageStageStat(
            stage = stage,
            calls = rows.size,
            hitTokens = rows.sumOf { it.cacheHitTokens },
            missTokens = rows.sumOf { it.cacheMissTokens },
            promptTokens = rows.sumOf { it.promptTokens },
            completionTokens = rows.sumOf { it.completionTokens },
            latencyMs = rows.sumOf { it.latencyMs },
        )
    }

    fun percent(value: Double): String = String.format(Locale.US, "%.1f%%", value * 100.0)

    /** Markdown 表格单元格转义：竖线替换为实体，换行折叠为空格，空值显示 "-"。 */
    internal fun escapeCell(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return "-"
        return text
            .replace("\r\n", " ")
            .replace('\n', ' ')
            .replace('\r', ' ')
            .replace("|", "&#124;")
    }

    fun markdown(records: List<LlmUsageRecord>, generatedAt: Long): String {
        val totals = totals(records)
        val formatter = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        return buildString {
            appendLine("# 小 D · DeepSeek KV Cache 实测摘要")
            appendLine()
            appendLine("- 生成时间：${formatter.format(Date(generatedAt))}")
            appendLine("- 总调用：${totals.calls} 次")
            appendLine("- 累计 cache hit：${totals.hitTokens} tokens")
            appendLine("- 累计 cache miss：${totals.missTokens} tokens")
            appendLine("- 总命中率：${percent(totals.hitRate)}")
            appendLine("- prompt tokens：${totals.promptTokens}")
            appendLine("- completion tokens：${totals.completionTokens}")
            appendLine()
            appendLine("## 分阶段")
            appendLine("| 阶段 | 调用 | hit | miss | 命中率 | 平均耗时 |")
            appendLine("| --- | ---: | ---: | ---: | ---: | ---: |")
            stageStats(records).forEach { stat ->
                appendLine(
                    "| ${stat.stage.label} | ${stat.calls} | ${stat.hitTokens} | ${stat.missTokens} | " +
                        "${percent(stat.hitRate)} | ${stat.averageLatencyMs}ms |",
                )
            }
            appendLine()
            appendLine("## 请求明细")
            appendLine("| 时间 | 任务 | 阶段 | 轮次 | 模型 | hit | miss | prompt | completion | 命中率 | 耗时 | finish |")
            appendLine("| --- | --- | --- | ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: | --- |")
            val detailRows = records
                .filter { it.stageTag != UsageStage.CONNECTIVITY_TEST.name }
                .sortedWith(
                    compareByDescending<LlmUsageRecord> { it.createdAt }.thenByDescending { it.id },
                )
            detailRows.forEach { row ->
                appendLine(
                    "| ${formatter.format(Date(row.createdAt))} | ${escapeCell(row.taskId)} | ${escapeCell(row.stage.label)} | " +
                        "${row.roundIndex} | ${escapeCell(row.model)} | ${row.cacheHitTokens} | ${row.cacheMissTokens} | " +
                        "${row.promptTokens} | ${row.completionTokens} | ${percent(row.hitRate)} | " +
                        "${row.latencyMs}ms | ${escapeCell(row.finishReason)} |",
                )
            }
            appendLine()
            appendLine("> 本摘要只包含 token 用量与阶段标签，不包含 API Key、请求正文或用户隐私内容。")
        }.trim()
    }
}
