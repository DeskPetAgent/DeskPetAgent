package com.xiaod.agent.ui.sheets

import android.content.ClipData
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xiaod.agent.core.llm.LlmUsageRecord
import com.xiaod.agent.core.llm.UsageSummary
import com.xiaod.agent.core.model.TaskPhase
import com.xiaod.agent.core.model.TaskSnapshot
import com.xiaod.agent.core.model.TimelineEvent
import com.xiaod.agent.ui.ArrowRightGlyph
import com.xiaod.agent.ui.DemoAction
import com.xiaod.agent.ui.formatDateTime
import com.xiaod.agent.ui.formatTime
import com.xiaod.agent.ui.historyPhaseColor
import com.xiaod.agent.ui.theme.LocalXiaoDPalette
import com.xiaod.agent.ui.theme.XiaoDHitTarget
import com.xiaod.agent.ui.theme.XiaoDMotion
import com.xiaod.agent.ui.theme.XiaoDRadius
import com.xiaod.agent.ui.theme.XiaoDType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * UI V2.0 实验室抽屉：彩色 LabChip 改为分组操作行，始终保留仅测试任务隔离提示与禁用条件。
 */
@Composable
fun LabDrawerContent(
    snapshot: TaskSnapshot,
    onDemoAction: (DemoAction) -> Unit,
    onClose: () -> Unit,
    onBack: (() -> Unit)? = null,
) {
    val palette = LocalXiaoDPalette.current
    val isTestActive = snapshot.isTestTask && snapshot.phase.isActive
    val canAdvanceTest = snapshot.isTestTask && (
        snapshot.phase == TaskPhase.CREATED ||
            snapshot.phase == TaskPhase.PLANNING ||
            snapshot.phase == TaskPhase.RUNNING_BACKGROUND
        )
    val canResolveTestTerminal = snapshot.isTestTask && snapshot.phase.isActive

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding(),
    ) {
        DrawerHeaderBar(
            title = "实验室",
            subtitle = "严格隔离，仅可作用于测试任务",
            subtitleColor = palette.warning,
            onBack = onBack,
            onDone = onClose,
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(XiaoDRadius.code),
                color = palette.surfaceSoft,
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
            ) {
                Text(
                    text = if (snapshot.isTestTask) {
                        "当前任务「${snapshot.title}」为测试任务（isTestTask=true），可使用下列联调操作。"
                    } else if (snapshot.isIdle) {
                        "当前为空闲态，请先点击下方测试任务启动入口。"
                    } else {
                        "当前任务为普通用户会话（isTestTask=false），强杀与手工状态改写已自动拦截。"
                    },
                    style = XiaoDType.meta,
                    color = palette.textSecondary,
                    modifier = Modifier.padding(14.dp),
                )
            }

            SectionTitle("测试任务入口")
            LabActionGroup {
                LabActionRow(
                    label = "启动测试：回妈妈（单动作）",
                    enabled = true,
                    onClick = {
                        onDemoAction(DemoAction.START_TEST_SINGLE)
                        onClose()
                    },
                )
                HorizontalDivider(color = palette.hairline)
                LabActionRow(
                    label = "启动测试：甲/乙双动作",
                    enabled = true,
                    onClick = {
                        onDemoAction(DemoAction.START_TEST_TWO_ACTIONS)
                        onClose()
                    },
                )
                HorizontalDivider(color = palette.hairline)
                LabActionRow(
                    label = "模拟唤醒在听",
                    enabled = true,
                    onClick = { onDemoAction(DemoAction.WAKE) },
                )
                HorizontalDivider(color = palette.hairline)
                LabActionRow(
                    label = "压缩上下文实测",
                    enabled = true,
                    onClick = {
                        onDemoAction(DemoAction.COMPACT_CONTEXT)
                        onClose()
                    },
                )
            }

            SectionTitle("测试态控制（仅测试任务可用）")
            LabActionGroup {
                LabActionRow(
                    label = "推进一步",
                    enabled = canAdvanceTest,
                    onClick = { onDemoAction(DemoAction.ADVANCE) },
                )
                HorizontalDivider(color = palette.hairline)
                LabActionRow(
                    label = "请求待确认",
                    enabled = canAdvanceTest,
                    onClick = { onDemoAction(DemoAction.REQUEST_CONFIRM) },
                )
                HorizontalDivider(color = palette.hairline)
                LabActionRow(
                    label = "模拟强杀中断",
                    enabled = snapshot.isTestTask && snapshot.needsConfirmation,
                    destructive = true,
                    onClick = { onDemoAction(DemoAction.SIMULATE_INTERRUPT) },
                )
                HorizontalDivider(color = palette.hairline)
                LabActionRow(
                    label = "标记完成",
                    enabled = canResolveTestTerminal,
                    onClick = { onDemoAction(DemoAction.COMPLETE) },
                )
                HorizontalDivider(color = palette.hairline)
                LabActionRow(
                    label = "标记失败",
                    enabled = canResolveTestTerminal,
                    destructive = true,
                    onClick = { onDemoAction(DemoAction.FAIL) },
                )
                HorizontalDivider(color = palette.hairline)
                LabActionRow(
                    label = "取消当前测试",
                    enabled = isTestActive,
                    destructive = true,
                    onClick = { onDemoAction(DemoAction.CANCEL) },
                )
                HorizontalDivider(color = palette.hairline)
                LabActionRow(
                    label = "重置首页视图",
                    enabled = true,
                    onClick = {
                        onDemoAction(DemoAction.RESET)
                        onClose()
                    },
                )
            }
        }
    }
}

@Composable
private fun LabActionGroup(content: @Composable () -> Unit) {
    val palette = LocalXiaoDPalette.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(XiaoDRadius.code),
        color = palette.surfaceSoft,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            content()
        }
    }
}

@Composable
private fun LabActionRow(
    label: String,
    enabled: Boolean,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    val contentAlpha by animateFloatAsState(
        targetValue = if (enabled) 1f else 0.42f,
        animationSpec = XiaoDMotion.state,
        label = "labRowAlpha",
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = XiaoDHitTarget.standard)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp)
            .graphicsLayer { alpha = contentAlpha },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = XiaoDType.listItem,
            color = if (destructive && enabled) palette.danger else palette.textPrimary,
            modifier = Modifier.weight(1f),
        )
        ArrowRightGlyph(tint = palette.textMuted, size = 16.dp)
    }
}

/**
 * UI V2.0 执行轨迹抽屉：取消事件独立卡片，改为时间列 + 状态点 + 事件正文的连续列表。
 */
@Composable
fun TimelineDrawerContent(
    events: List<TimelineEvent>,
    onClose: () -> Unit,
    onBack: (() -> Unit)? = null,
) {
    val palette = LocalXiaoDPalette.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding(),
    ) {
        DrawerHeaderBar(
            title = "执行轨迹",
            subtitle = "状态变更、幂等拦截与中断恢复全记录（${events.size} 条）",
            onBack = onBack,
            onDone = onClose,
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
        ) {
            if (events.isEmpty()) {
                Text(
                    text = "暂无轨迹记录。",
                    style = XiaoDType.helper,
                    color = palette.textMuted,
                    modifier = Modifier.padding(vertical = 16.dp),
                )
            } else {
                val visibleEvents = events.take(80)
                visibleEvents.forEachIndexed { idx, event ->
                    val dotColor = historyPhaseColor(event.phase, palette)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Text(
                            text = formatTime(event.at),
                            style = XiaoDType.metaNumeric,
                            color = palette.textMuted,
                            modifier = Modifier.width(64.dp),
                        )
                        Box(
                            modifier = Modifier
                                .padding(top = 6.dp)
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(dotColor),
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = event.message,
                            style = XiaoDType.helper,
                            color = palette.textPrimary,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (idx < visibleEvents.lastIndex) {
                        HorizontalDivider(color = palette.hairline)
                    }
                }
            }
        }
    }
}

/**
 * UI V2.0 缓存与用量抽屉：取消三张彩色指标卡，改为同一行数字摘要 + 扁平明细列表。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UsageDrawerContent(
    records: List<LlmUsageRecord>,
    onClose: () -> Unit,
    onBack: (() -> Unit)? = null,
) {
    val palette = LocalXiaoDPalette.current
    val clipboard = LocalClipboard.current
    val clipboardScope = rememberCoroutineScope()
    val totals = remember(records) { UsageSummary.totals(records) }
    val stats = remember(records) { UsageSummary.stageStats(records) }
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(2500)
            copied = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding(),
    ) {
        DrawerHeaderBar(
            title = "缓存与用量",
            subtitle = "DeepSeek KV Cache 分阶段实测证据",
            onBack = onBack,
            onDone = onClose,
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 同一行数字摘要（无彩色描边卡）
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(XiaoDRadius.code),
                color = palette.surfaceSoft,
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    UsageSummaryMetric(
                        label = "有效调用",
                        value = "${totals.calls}",
                        modifier = Modifier.weight(1f),
                    )
                    UsageSummaryMetric(
                        label = "整体命中率",
                        value = UsageSummary.percent(totals.hitRate),
                        valueColor = if (totals.calls > 0) palette.success else palette.textPrimary,
                        modifier = Modifier.weight(1f),
                    )
                    UsageSummaryMetric(
                        label = "hit / miss",
                        value = "${totals.hitTokens}/${totals.missTokens}",
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            SectionTitle("分阶段对比")
            Column {
                stats.forEachIndexed { idx, stat ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = stat.stage.label,
                            style = XiaoDType.helper,
                            fontWeight = FontWeight.Medium,
                            color = palette.textPrimary,
                        )
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = "hit ${stat.hitTokens} / miss ${stat.missTokens}",
                                style = XiaoDType.metaNumeric,
                                color = palette.textMuted,
                            )
                            Text(
                                text = "${stat.calls} 次",
                                style = XiaoDType.metaNumeric,
                                color = palette.textPrimary,
                            )
                            Text(
                                text = UsageSummary.percent(stat.hitRate),
                                style = XiaoDType.metaNumeric,
                                color = if (stat.cacheTotal == 0) palette.textMuted else palette.success,
                            )
                            Text(
                                text = "${stat.averageLatencyMs}ms",
                                style = XiaoDType.metaNumeric,
                                color = palette.textMuted,
                            )
                        }
                    }
                    if (idx < stats.lastIndex) {
                        HorizontalDivider(color = palette.hairline)
                    }
                }
            }

            SectionTitle("请求明细")
            if (records.isEmpty()) {
                Text(
                    text = "还没有真实调用记录。配置 DeepSeek Key 并运行对话后会写入明细。",
                    style = XiaoDType.helper,
                    color = palette.textSecondary,
                )
            } else {
                val visibleRecords = records.take(40)
                Column {
                    visibleRecords.forEachIndexed { idx, record ->
                        UsageRecordRow(record)
                        if (idx < visibleRecords.lastIndex) {
                            HorizontalDivider(color = palette.hairline)
                        }
                    }
                }
            }

            Button(
                onClick = {
                    clipboardScope.launch {
                        runCatching {
                            clipboard.setClipEntry(
                                ClipEntry(
                                    ClipData.newPlainText(
                                        "usage_summary",
                                        UsageSummary.markdown(records, System.currentTimeMillis()),
                                    ),
                                ),
                            )
                        }.onSuccess {
                            copied = true
                        }
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = XiaoDHitTarget.standard),
                shape = RoundedCornerShape(XiaoDRadius.action),
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.actionPrimary,
                    contentColor = palette.onActionPrimary,
                ),
            ) {
                Text(
                    text = if (copied) "已复制 Markdown 摘要" else "复制 Markdown 摘要（不含 Key）",
                    style = XiaoDType.button,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun UsageSummaryMetric(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color? = null,
) {
    val palette = LocalXiaoDPalette.current
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = label,
            style = XiaoDType.meta,
            color = palette.textMuted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = value,
            style = XiaoDType.cardTitle.copy(
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                fontFeatureSettings = "tnum",
            ),
            color = valueColor ?: palette.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun UsageRecordRow(record: LlmUsageRecord) {
    val palette = LocalXiaoDPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "${record.stage.label} · round ${record.roundIndex}",
                style = XiaoDType.helper,
                color = palette.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${record.taskId?.takeLast(10) ?: "connectivity"} · ${record.model} · ${formatDateTime(record.createdAt)}",
                style = XiaoDType.metaNumeric,
                color = palette.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(modifier = Modifier.width(10.dp))
        Column(horizontalAlignment = Alignment.End) {
            Text(
                text = "hit ${record.cacheHitTokens} / miss ${record.cacheMissTokens}",
                style = XiaoDType.metaNumeric,
                color = palette.textSecondary,
                maxLines = 1,
            )
            Text(
                text = "prompt ${record.promptTokens} · ${record.latencyMs}ms",
                style = XiaoDType.metaNumeric,
                color = palette.textMuted,
                maxLines = 1,
            )
        }
    }
}
