package com.xiaod.agent.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.xiaod.agent.R
import com.xiaod.agent.core.model.StepStatus
import com.xiaod.agent.core.model.TaskPhase
import com.xiaod.agent.core.model.TaskSnapshot
import com.xiaod.agent.core.model.TaskStep
import com.xiaod.agent.ui.CheckGlyph
import com.xiaod.agent.ui.ChevronGlyph
import com.xiaod.agent.ui.ShimmeringMonoText
import com.xiaod.agent.ui.SpinnerArc
import com.xiaod.agent.ui.pressScale
import com.xiaod.agent.ui.rememberPressSource
import com.xiaod.agent.ui.theme.LocalXiaoDPalette
import com.xiaod.agent.ui.theme.XiaoDHitTarget
import com.xiaod.agent.ui.theme.XiaoDMotion
import com.xiaod.agent.ui.theme.XiaoDRadius
import com.xiaod.agent.ui.theme.XiaoDType

/** 轻量无框卡片文字操作（满足 48dp 热区，允许在 FlowRow 内自然换行）。 */
@Composable
private fun CardTextAction(
    label: String,
    tint: Color,
    onClick: () -> Unit,
    expanded: Boolean? = null,
    contentDescription: String = label,
) {
    val press = rememberPressSource()
    Row(
        modifier = Modifier
            .semantics(mergeDescendants = true) {
                this.contentDescription = contentDescription
                role = Role.Button
            }
            .clip(RoundedCornerShape(XiaoDRadius.xs))
            .clickable(
                interactionSource = press,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .pressScale(press)
            .defaultMinSize(minHeight = XiaoDHitTarget.standard)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = XiaoDType.helper,
            color = tint,
        )
        if (expanded != null) {
            Spacer(modifier = Modifier.width(3.dp))
            ChevronGlyph(tint = tint, expanded = expanded, size = 14.dp)
        }
    }
}

/**
 * UI V2.0 单层中性任务进度卡（16dp 圆角、14dp 内边距、零描边、零扫光、零跳动点）：
 * - 第一行：标题 + 真实百分比（未知时不伪造进度，0% 如实显示 0%）
 * - 第二行：阶段摘要 + 必要测试任务 / 离线模拟标识（含完成态）
 * - 第三行：3dp 单色圆角细进度条
 * - 第四行：查看步骤 / 执行轨迹 / 更多（含看岛）/ 取消任务，窄屏与大字体下 FlowRow 自动换行
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun InlineTaskProgressCard(
    snapshot: TaskSnapshot,
    steps: List<TaskStep>,
    highlightedFromIsland: Boolean,
    onCancelTask: () -> Unit,
    onGoHome: () -> Unit,
    onOpenTimeline: () -> Unit,
    modifier: Modifier = Modifier,
    offlineSimulated: Boolean = false,
) {
    val palette = LocalXiaoDPalette.current
    var expandSteps by remember(snapshot.taskId) { mutableStateOf(false) }
    var moreExpanded by remember(snapshot.taskId) { mutableStateOf(false) }
    val progress by animateFloatAsState(
        targetValue = snapshot.progress.coerceIn(0, 100) / 100f,
        animationSpec = XiaoDMotion.progress,
        label = "taskProgress",
    )

    // 完成态压缩为紧凑行，但测试任务与离线模拟标识始终保持可见
    if (snapshot.phase == TaskPhase.COMPLETED) {
        Surface(
            modifier = modifier.fillMaxWidth(),
            shape = RoundedCornerShape(XiaoDRadius.md),
            color = palette.surfaceSoft,
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Row(
                        modifier = Modifier.defaultMinSize(minHeight = XiaoDHitTarget.standard),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CheckGlyph(tint = palette.success, size = 16.dp)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (snapshot.totalSteps > 0) {
                                "已完成 · ${snapshot.completedSteps}/${snapshot.totalSteps} 步"
                            } else {
                                "已完成"
                            },
                            style = XiaoDType.helper.copy(fontFeatureSettings = "tnum"),
                            color = palette.textPrimary,
                        )
                    }
                    if (snapshot.isTestTask) {
                        Box(
                            modifier = Modifier.defaultMinSize(minHeight = XiaoDHitTarget.standard),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "测试任务",
                                style = XiaoDType.meta,
                                color = palette.textSecondary,
                            )
                        }
                    }
                    if (offlineSimulated) {
                        Box(
                            modifier = Modifier.defaultMinSize(minHeight = XiaoDHitTarget.standard),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "离线模拟",
                                style = XiaoDType.meta,
                                color = palette.warning,
                            )
                        }
                    }
                    if (steps.isNotEmpty()) {
                        CardTextAction(
                            label = if (expandSteps) "收起步骤" else "查看步骤",
                            tint = palette.textSecondary,
                            expanded = expandSteps,
                            onClick = { expandSteps = !expandSteps },
                        )
                    }
                    CardTextAction(
                        label = "轨迹",
                        tint = palette.textSecondary,
                        onClick = onOpenTimeline,
                    )
                }

                AnimatedVisibility(
                    visible = expandSteps && steps.isNotEmpty(),
                    enter = fadeIn(XiaoDMotion.enter) + expandVertically(XiaoDMotion.enterSize),
                    exit = fadeOut(XiaoDMotion.exit) + shrinkVertically(XiaoDMotion.exitSize),
                ) {
                    Column(modifier = Modifier.padding(top = 4.dp)) {
                        steps.forEachIndexed { idx, step ->
                            TaskStepRow(step = step, isLast = idx == steps.lastIndex)
                        }
                    }
                }
            }
        }
        return
    }

    val isFailureTerminal = snapshot.phase == TaskPhase.FAILED ||
        snapshot.phase == TaskPhase.REJECTED ||
        snapshot.phase == TaskPhase.CANCELLED
    val metaColor = when {
        isFailureTerminal || snapshot.phase == TaskPhase.INTERRUPTED_VERIFYING -> palette.danger
        snapshot.needsConfirmation -> palette.warning
        else -> palette.textSecondary
    }
    val hasKnownProgress = snapshot.phase.isActive && snapshot.totalSteps > 0

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(XiaoDRadius.md),
        color = palette.surfaceSoft,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // 第一行：任务标题（运行态启用克制单色文字扫光）+ 真实百分比
            val activeShimmer = snapshot.phase == TaskPhase.CREATED ||
                snapshot.phase == TaskPhase.PLANNING ||
                snapshot.phase == TaskPhase.RUNNING_BACKGROUND
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
            ) {
                if (activeShimmer) {
                    SpinnerArc(
                        color = palette.textSecondary,
                        active = true,
                        diameter = 15.dp,
                        modifier = Modifier.padding(top = 3.dp, end = 8.dp),
                    )
                }
                ShimmeringMonoText(
                    text = snapshot.title,
                    active = activeShimmer,
                    style = XiaoDType.cardTitle,
                    maxLines = 2,
                    modifier = Modifier.weight(1f),
                )
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = if (hasKnownProgress) {
                        "${snapshot.progress.coerceIn(0, 100)}%"
                    } else {
                        snapshot.statusLabel()
                    },
                    style = XiaoDType.metaNumeric,
                    color = metaColor,
                    maxLines = 1,
                )
            }

            // 第二行：状态摘要 + 步数 + 必要标识 + 失败/补充说明
            val stepSummary = if (snapshot.totalSteps > 0) {
                "${snapshot.statusLabel()} · 已完成 ${snapshot.completedSteps}/${snapshot.totalSteps} 步"
            } else {
                snapshot.statusLabel()
            }
            Text(
                text = stepSummary,
                style = XiaoDType.metaNumeric,
                color = metaColor,
            )

            val detailLine = when {
                snapshot.phase == TaskPhase.RUNNING_BACKGROUND && snapshot.headline.isNotBlank() &&
                    snapshot.detail.isNotBlank() && snapshot.detail != snapshot.headline ->
                    "${snapshot.headline} · ${snapshot.detail}"
                snapshot.detail.isNotBlank() -> snapshot.detail
                else -> ""
            }
            if (detailLine.isNotBlank()) {
                Text(
                    text = detailLine,
                    style = XiaoDType.meta,
                    color = if (isFailureTerminal) palette.danger else palette.textSecondary,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (snapshot.isTestTask || offlineSimulated || highlightedFromIsland) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (snapshot.isTestTask) {
                        Text(
                            text = "测试任务",
                            style = XiaoDType.meta,
                            color = palette.textSecondary,
                        )
                    }
                    if (offlineSimulated) {
                        Text(
                            text = "离线模拟（未真实外发）",
                            style = XiaoDType.meta,
                            color = palette.warning,
                        )
                    }
                    if (highlightedFromIsland) {
                        Text(
                            text = "已定位当前任务",
                            style = XiaoDType.meta,
                            color = palette.textSecondary,
                        )
                    }
                }
            }

            // 第三行：3dp 单色圆角细进度条（0% 即 0 宽，不伪造最低进度）
            if (hasKnownProgress) {
                NeutralProgressBar(
                    progress = progress,
                    trackColor = palette.hairline,
                    fillColor = palette.actionPrimary,
                    height = 3.dp,
                )
            }

            // 第四行：文字操作（FlowRow 适配窄屏与 2.0x 大字体，「看岛」收进更多菜单）
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (steps.isNotEmpty()) {
                    CardTextAction(
                        label = if (expandSteps) "收起步骤" else "查看步骤",
                        tint = palette.textPrimary,
                        expanded = expandSteps,
                        onClick = { expandSteps = !expandSteps },
                    )
                }
                CardTextAction(
                    label = "执行轨迹",
                    tint = palette.textSecondary,
                    onClick = onOpenTimeline,
                )
                if (snapshot.phase.isActive) {
                    Box {
                        CardTextAction(
                            label = "更多",
                            tint = palette.textSecondary,
                            onClick = { moreExpanded = true },
                        )
                        DropdownMenu(
                            expanded = moreExpanded,
                            onDismissRequest = { moreExpanded = false },
                            containerColor = palette.surface,
                        ) {
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = "切到桌面看岛",
                                        style = XiaoDType.helper,
                                        color = palette.textPrimary,
                                    )
                                },
                                onClick = {
                                    moreExpanded = false
                                    onGoHome()
                                },
                            )
                        }
                    }
                    CardTextAction(
                        label = stringResource(R.string.action_cancel_task),
                        tint = palette.danger,
                        onClick = onCancelTask,
                    )
                }
            }

            AnimatedVisibility(
                visible = expandSteps && steps.isNotEmpty(),
                enter = fadeIn(XiaoDMotion.enter) + expandVertically(XiaoDMotion.enterSize),
                exit = fadeOut(XiaoDMotion.exit) + shrinkVertically(XiaoDMotion.exitSize),
            ) {
                Column(modifier = Modifier.padding(top = 4.dp)) {
                    steps.forEachIndexed { idx, step ->
                        TaskStepRow(step = step, isLast = idx == steps.lastIndex)
                    }
                }
            }
        }
    }
}

@Composable
private fun NeutralProgressBar(
    progress: Float,
    trackColor: Color,
    fillColor: Color,
    height: Dp = 3.dp,
) {
    val clamped = progress.coerceIn(0f, 1f)
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(height),
    ) {
        val radius = CornerRadius(size.height / 2f, size.height / 2f)
        drawRoundRect(
            color = trackColor,
            size = size,
            cornerRadius = radius,
        )
        if (clamped > 0f) {
            val fillW = (size.width * clamped).coerceAtLeast(size.height)
            drawRoundRect(
                color = fillColor,
                size = Size(fillW.coerceAtMost(size.width), size.height),
                cornerRadius = radius,
            )
        }
    }
}

@Composable
private fun TaskStepRow(
    step: TaskStep,
    isLast: Boolean = false,
) {
    val palette = LocalXiaoDPalette.current
    val stepColor = when (step.status) {
        StepStatus.DONE -> palette.success
        StepStatus.RUNNING -> palette.textPrimary
        StepStatus.WAITING_CONFIRMATION -> palette.warning
        StepStatus.FAILED -> palette.danger
        StepStatus.SKIPPED, StepStatus.PENDING -> palette.textMuted
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min),
    ) {
        Column(
            modifier = Modifier
                .width(20.dp)
                .fillMaxHeight(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier.size(20.dp),
                contentAlignment = Alignment.Center,
            ) {
                when (step.status) {
                    StepStatus.RUNNING -> SpinnerArc(color = stepColor, active = true, diameter = 15.dp)
                    StepStatus.DONE -> CheckGlyph(tint = stepColor, size = 14.dp)
                    StepStatus.FAILED -> Text(
                        text = "!",
                        style = XiaoDType.meta,
                        fontWeight = FontWeight.SemiBold,
                        color = stepColor,
                    )
                    StepStatus.SKIPPED -> Text(
                        text = "–",
                        style = XiaoDType.meta,
                        color = stepColor,
                    )
                    else -> Text(
                        text = "${step.index + 1}",
                        style = XiaoDType.metaNumeric,
                        color = stepColor,
                    )
                }
            }
            if (!isLast) {
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .weight(1f)
                        .heightIn(min = 12.dp)
                        .background(palette.hairline),
                )
            }
        }
        Spacer(modifier = Modifier.width(10.dp))
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(bottom = if (isLast) 0.dp else 10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = step.title,
                    style = XiaoDType.helper,
                    fontWeight = FontWeight.Medium,
                    color = if (step.status == StepStatus.SKIPPED) palette.textMuted else palette.textPrimary,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (step.externalAction) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "需确认",
                        style = XiaoDType.meta,
                        color = palette.warning,
                    )
                }
            }
            if (step.detail.isNotBlank()) {
                Text(
                    text = step.detail,
                    style = XiaoDType.meta,
                    color = palette.textSecondary,
                )
            }
        }
    }
}
