package com.xiaod.agent.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.xiaod.agent.R
import com.xiaod.agent.core.llm.LlmUsageRecord
import com.xiaod.agent.core.llm.UsageSummary
import com.xiaod.agent.core.model.TaskRecord
import com.xiaod.agent.core.model.TaskSnapshot
import com.xiaod.agent.ui.theme.LocalXiaoDPalette
import com.xiaod.agent.ui.theme.XiaoDHitTarget
import com.xiaod.agent.ui.theme.XiaoDMotion
import com.xiaod.agent.ui.theme.XiaoDRadius
import com.xiaod.agent.ui.theme.XiaoDSpace
import com.xiaod.agent.ui.theme.XiaoDType

enum class MainTab {
    CHAT,
    DOTS,
    EXPLORE,
}

/**
 * UI V2.1 底部三 Tab 极简导航栏（对齐 ChatGPT 移动端三图标分布）：
 * - 左：首页对话（HomeTabGlyph）
 * - 中：小 D Dots 常驻个人 Bot（方案 D 灵动微倾滴 XiaoDDotGlyph，随运行/暂停/待审批动态切眼神）
 * - 右：探索与工具空间（ExploreGridGlyph 四圆格）
 */
@Composable
fun XiaoDBottomTabBar(
    currentTab: MainTab,
    dotVisualState: DotVisualState,
    onSelectTab: (MainTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalXiaoDPalette.current
    val chatDesc = stringResource(R.string.cd_tab_chat)
    val dotsDesc = stringResource(R.string.cd_tab_dots)
    val exploreDesc = stringResource(R.string.cd_tab_explore)

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = palette.background,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .height(54.dp)
                .padding(horizontal = 24.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BottomTabItem(
                selected = currentTab == MainTab.CHAT,
                contentDesc = chatDesc,
                onClick = { onSelectTab(MainTab.CHAT) },
            ) { tint, isSelected ->
                HomeTabGlyph(tint = tint, selected = isSelected, size = 22.dp)
            }

            BottomTabItem(
                selected = currentTab == MainTab.DOTS,
                contentDesc = dotsDesc,
                onClick = { onSelectTab(MainTab.DOTS) },
            ) { tint, isSelected ->
                XiaoDDotGlyph(
                    state = dotVisualState,
                    tint = tint,
                    badgeColor = palette.warning,
                    size = 23.dp,
                    strokeWidth = if (isSelected) 2.0.dp else 1.75.dp,
                )
            }

            BottomTabItem(
                selected = currentTab == MainTab.EXPLORE,
                contentDesc = exploreDesc,
                onClick = { onSelectTab(MainTab.EXPLORE) },
            ) { tint, isSelected ->
                ExploreGridGlyph(tint = tint, selected = isSelected, size = 22.dp)
            }
        }
    }
}

@Composable
private fun BottomTabItem(
    selected: Boolean,
    contentDesc: String,
    onClick: () -> Unit,
    icon: @Composable (Color, Boolean) -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    val press = rememberPressSource()
    val pillColor by animateColorAsState(
        targetValue = if (selected) palette.selectedSurface else Color.Transparent,
        animationSpec = XiaoDMotion.stateColor,
        label = "tabPillBg",
    )
    val iconColor by animateColorAsState(
        targetValue = if (selected) palette.textPrimary else palette.textSecondary,
        animationSpec = XiaoDMotion.stateColor,
        label = "tabIconTint",
    )
    // 选中时图标轻微放大回弹，给「切到了」一个明确的视觉确认
    val iconScale by animateFloatAsState(
        targetValue = if (selected) 1.08f else 1f,
        animationSpec = XiaoDMotion.capsule,
        label = "tabIconScale",
    )

    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = 64.dp, minHeight = XiaoDHitTarget.standard)
            .clip(RoundedCornerShape(XiaoDRadius.pill))
            .clickable(
                interactionSource = press,
                indication = null,
                role = Role.Tab,
                onClick = onClick,
            )
            .pressScale(press)
            .semantics(mergeDescendants = true) {
                contentDescription = contentDesc
                this.selected = selected
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(width = 60.dp, height = 36.dp)
                .clip(RoundedCornerShape(XiaoDRadius.pill))
                .background(pillColor),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier.graphicsLayer {
                    scaleX = iconScale
                    scaleY = iconScale
                },
                contentAlignment = Alignment.Center,
            ) {
                icon(iconColor, selected)
            }
        }
    }
}

/**
 * 中间 Tab：小 D Dots（常驻后台个人 Bot 主场，严格按 Dots 四支柱构建）
 * 1. 顶部伴侣卡片 + 全局 Pause/Resume 开关（停循环但不丢记忆）
 * 2. 待审批收件箱（Approval Inbox）：当前存在待确认操作时直接浮现，点按跳转核对卡
 * 3. Bento 资料卡简报网格（24dp 圆角，1 宽 + 2 半宽）
 * 4. 定时任务面板（Scheduled Dashboard）：单条开关、预算标识、试跑与新建定时委托
 * 5. 长期记忆摘要与绝对安全禁区（Hard Boundaries）
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DotsWorkspaceScreen(
    snapshot: TaskSnapshot,
    dotsState: DotsUiState,
    dotVisualState: DotVisualState,
    usageRecords: List<LlmUsageRecord>,
    contentHorizontal: Dp,
    onTogglePause: (Boolean) -> Unit,
    onToggleSchedule: (String, Boolean) -> Unit,
    onAddSchedule: (title: String, cadence: String, brief: String, budgetMinutes: Int) -> Unit,
    onDeleteSchedule: (String) -> Unit,
    onRunScheduleBrief: (String) -> Unit,
    onJumpToApproval: () -> Unit,
    onOpenVpsSettings: () -> Unit,
    onOpenMemorySettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalXiaoDPalette.current
    val totals = remember(usageRecords) { UsageSummary.totals(usageRecords) }
    val enabledSchedules = remember(dotsState.schedules) { dotsState.schedules.count { it.enabled } }
    var showAddSchedule by remember { mutableStateOf(false) }
    var newTitle by remember { mutableStateOf("") }
    var newCadence by remember { mutableStateOf("每天 09:00") }
    var newBrief by remember { mutableStateOf("") }
    var schedulePendingDelete by remember { mutableStateOf<DotsScheduleItem?>(null) }

    val pendingDelete = schedulePendingDelete
    if (pendingDelete != null) {
        AlertDialog(
            onDismissRequest = { schedulePendingDelete = null },
            containerColor = palette.surfaceElevated,
            titleContentColor = palette.textPrimary,
            textContentColor = palette.textSecondary,
            title = { Text("删除定时任务？", style = XiaoDType.cardTitle) },
            text = {
                Text(
                    "确定删除定时任务「${pendingDelete.title}」吗？删除后无法恢复。",
                    style = XiaoDType.helper,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val id = pendingDelete.id
                        schedulePendingDelete = null
                        onDeleteSchedule(id)
                    },
                ) {
                    Text("确认删除", style = XiaoDType.button, color = palette.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { schedulePendingDelete = null }) {
                    Text("取消", style = XiaoDType.button, color = palette.textPrimary)
                }
            },
        )
    }

    val cardBorder = if (palette.isDark) BorderStroke(0.5.dp, palette.border) else BorderStroke(0.5.dp, palette.hairline)
    val cardBg = if (palette.isDark) palette.surface else palette.surfaceElevated

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = contentHorizontal,
            end = contentHorizontal,
            top = 10.dp,
            bottom = 24.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // 1. 常驻搭档头卡（方案 D 纯线条 Dot + 全局暂停/恢复）
        item(key = "dots_hero") {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(XiaoDRadius.bento),
                color = cardBg,
                border = cardBorder,
                tonalElevation = 0.dp,
                shadowElevation = if (palette.isDark) 0.dp else 1.dp,
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(52.dp)
                                .clip(CircleShape)
                                .background(palette.surfaceSoft),
                            contentAlignment = Alignment.Center,
                        ) {
                            XiaoDDotGlyph(
                                state = dotVisualState,
                                tint = palette.textPrimary,
                                badgeColor = palette.warning,
                                size = 30.dp,
                                strokeWidth = 2.0.dp,
                            )
                        }
                        Spacer(modifier = Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "小 D · 常驻搭档",
                                style = XiaoDType.topBarTitle,
                                color = palette.textPrimary,
                            )
                            val statusText = when {
                                dotsState.paused -> "已暂停 · 记忆与日程已保留"
                                dotsState.serverConfig.configured -> "已配置 VPS 节点 · 预算护栏生效"
                                else -> "本机预览模式 · 待连接 VPS 服务端"
                            }
                            Text(
                                text = statusText,
                                style = XiaoDType.meta,
                                color = if (dotsState.paused) palette.warning else palette.textSecondary,
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Button(
                            onClick = { onTogglePause(!dotsState.paused) },
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = XiaoDHitTarget.standard),
                            shape = RoundedCornerShape(XiaoDRadius.pill),
                            elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (dotsState.paused) palette.actionPrimary else palette.surfaceSoft,
                                contentColor = if (dotsState.paused) palette.onActionPrimary else palette.textPrimary,
                            ),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        ) {
                            if (dotsState.paused) {
                                PlayGlyph(tint = palette.onActionPrimary, size = 15.dp)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("恢复运行", style = XiaoDType.button)
                            } else {
                                PauseGlyph(tint = palette.textPrimary, size = 15.dp)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("全局暂停", style = XiaoDType.button)
                            }
                        }

                        Button(
                            onClick = onOpenVpsSettings,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = XiaoDHitTarget.standard),
                            shape = RoundedCornerShape(XiaoDRadius.pill),
                            elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = palette.surfaceSoft,
                                contentColor = palette.textPrimary,
                            ),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        ) {
                            ServerGlyph(tint = palette.textPrimary, size = 16.dp)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (dotsState.serverConfig.configured) "VPS 节点" else "连接 VPS",
                                style = XiaoDType.button,
                            )
                        }
                    }
                }
            }
        }

        // 2. 待审批收件箱（Approval Inbox）：中断核对态显式使用 danger 语义与专属标题（UI-P2-10）
        if (snapshot.needsConfirmation && snapshot.confirmation != null) {
            item(key = "dots_approval_inbox") {
                val conf = snapshot.confirmation
                val inboxTint = if (conf.uncertainRecovery) palette.danger else palette.warning
                val inboxHeading = if (conf.uncertainRecovery) "中断核对交回 · 1 条" else "待你手动审批 · 1 条"
                Surface(
                    onClick = onJumpToApproval,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(XiaoDRadius.bento),
                    color = if (conf.uncertainRecovery) palette.dangerSoft else palette.surfaceSoft,
                    border = BorderStroke(1.dp, inboxTint.copy(alpha = 0.55f)),
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        LockGlyph(tint = inboxTint, size = 18.dp)
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = inboxHeading,
                                style = XiaoDType.cardTitle,
                                color = inboxTint,
                            )
                            Text(
                                text = conf.actionSummary,
                                style = XiaoDType.helper,
                                color = palette.textPrimary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        ArrowRightGlyph(tint = palette.textSecondary, size = 16.dp)
                    }
                }
            }
        }

        // 3. Bento 资料卡网格（1 宽 + 2 半宽，对齐 ChatGPT Bento 24dp 卡片体系）
        item(key = "dots_bento_grid") {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "状态与资料卡",
                    style = XiaoDType.cardTitle,
                    color = palette.textPrimary,
                    modifier = Modifier.padding(horizontal = 2.dp),
                )

                // 宽卡：常驻委托简报
                Surface(
                    onClick = onOpenMemorySettings,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(XiaoDRadius.bento),
                    color = cardBg,
                    border = cardBorder,
                    tonalElevation = 0.dp,
                    shadowElevation = if (palette.isDark) 0.dp else 1.dp,
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "长期委托（Standing Brief）",
                                style = XiaoDType.meta,
                                color = palette.textMuted,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = "编辑",
                                style = XiaoDType.meta,
                                color = palette.accentBlue,
                            )
                        }
                        Text(
                            text = dotsState.memory.standingBrief.ifBlank { "暂未填写长期委托，点此设定小 D 的主动巡检目标。" },
                            style = XiaoDType.helper,
                            color = palette.textPrimary,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                // 两张半宽 Bento 指标卡
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    BentoMetricCard(
                        title = "定时调度",
                        value = "$enabledSchedules / ${dotsState.schedules.size}",
                        footnote = "单次 ≤ ${dotsState.serverConfig.maxRunMinutes} 分钟 · ${dotsState.serverConfig.maxStepBudget} 步",
                        cardBg = cardBg,
                        cardBorder = cardBorder,
                        modifier = Modifier.weight(1f),
                    )
                    BentoMetricCard(
                        title = "沙箱护栏",
                        value = if (dotsState.serverConfig.browserSandboxOnDemand) "按需拉起" else "纯轻量",
                        footnote = if (totals.calls > 0) "缓存命中 ${UsageSummary.percent(totals.hitRate)}" else "2G VPS 内存保护",
                        cardBg = cardBg,
                        cardBorder = cardBorder,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // 4. 定时任务面板（Scheduled Dashboard）
        item(key = "dots_schedules_header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "定时任务（Scheduled）",
                    style = XiaoDType.cardTitle,
                    color = palette.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = { showAddSchedule = !showAddSchedule },
                    modifier = Modifier.defaultMinSize(minHeight = XiaoDHitTarget.standard),
                ) {
                    Text(
                        text = if (showAddSchedule) "收起" else "+ 新建委托",
                        style = XiaoDType.helper,
                        fontWeight = FontWeight.Medium,
                        color = palette.textPrimary,
                    )
                }
            }
        }

        item(key = "dots_add_schedule") {
            AnimatedVisibility(
                visible = showAddSchedule,
                enter = fadeIn(XiaoDMotion.enter) + expandVertically(XiaoDMotion.enterSize),
                exit = fadeOut(XiaoDMotion.exit) + shrinkVertically(XiaoDMotion.exitSize),
            ) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(XiaoDRadius.bento),
                    color = cardBg,
                    border = cardBorder,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text("新建定时巡检委托", style = XiaoDType.cardTitle, color = palette.textPrimary)
                        InlineMinimalField(
                            value = newTitle,
                            placeholder = "标题，如：每日持仓与新闻简报",
                            onValueChange = { newTitle = it },
                        )
                        InlineMinimalField(
                            value = newCadence,
                            placeholder = "频率，如：每天 08:30 / 每周一 09:00",
                            onValueChange = { newCadence = it },
                        )
                        InlineMinimalField(
                            value = newBrief,
                            placeholder = "具体任务说明（仅只读整理，外部动作会停下等你手动审批）",
                            onValueChange = { newBrief = it },
                            singleLine = false,
                        )
                        Button(
                            onClick = {
                                val t = newTitle.trim()
                                val b = newBrief.trim().ifBlank { t }
                                if (t.isNotEmpty()) {
                                    onAddSchedule(
                                        t,
                                        newCadence.trim().ifBlank { "每天 09:00" },
                                        b,
                                        dotsState.serverConfig.maxRunMinutes,
                                    )
                                    newTitle = ""
                                    newBrief = ""
                                    showAddSchedule = false
                                }
                            },
                            enabled = newTitle.isNotBlank(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = XiaoDHitTarget.standard),
                            shape = RoundedCornerShape(XiaoDRadius.pill),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = palette.actionPrimary,
                                contentColor = palette.onActionPrimary,
                            ),
                        ) {
                            Text("保存到定时列表", style = XiaoDType.button)
                        }
                    }
                }
            }
        }

        if (dotsState.schedules.isEmpty()) {
            item(key = "dots_schedules_empty") {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(XiaoDRadius.bento),
                    color = palette.surfaceSoft,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    Text(
                        text = "还没有定时任务，点右上角「+ 新建委托」添加。",
                        style = XiaoDType.helper,
                        color = palette.textMuted,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        } else {
            items(dotsState.schedules, key = { it.id }) { item ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(XiaoDRadius.bento),
                    color = cardBg,
                    border = cardBorder,
                    tonalElevation = 0.dp,
                    shadowElevation = if (palette.isDark) 0.dp else 1.dp,
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.title,
                                    style = XiaoDType.cardTitle,
                                    color = palette.textPrimary,
                                )
                                Text(
                                    text = "${item.cadence} · 预算 ≤ ${item.budgetMinutes} 分钟",
                                    style = XiaoDType.metaNumeric,
                                    color = palette.textSecondary,
                                )
                            }
                            // UI-P2-10：全局暂停时不擦除单条 item.enabled 视觉勾选状态（只禁用切换并标注「全局暂停」），并补充读屏标签。
                            Switch(
                                checked = item.enabled,
                                enabled = !dotsState.paused,
                                onCheckedChange = { onToggleSchedule(item.id, it) },
                                modifier = Modifier.semantics {
                                    contentDescription = "定时任务「${item.title}」开关"
                                },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = palette.onActionPrimary,
                                    checkedTrackColor = palette.actionPrimary,
                                    uncheckedThumbColor = palette.textSecondary,
                                    uncheckedTrackColor = palette.surfacePressed,
                                    uncheckedBorderColor = Color.Transparent,
                                ),
                            )
                        }
                        if (item.brief.isNotBlank()) {
                            Text(
                                text = item.brief,
                                style = XiaoDType.helper,
                                color = palette.textSecondary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = if (dotsState.paused && item.enabled) {
                                    "已全局暂停（恢复后继续）"
                                } else {
                                    item.lastRunSummary
                                },
                                style = XiaoDType.meta,
                                color = if (dotsState.paused && item.enabled) palette.warning else palette.textMuted,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val canTrialRun = !dotsState.paused && item.enabled
                            TextButton(
                                onClick = { onRunScheduleBrief(item.brief.ifBlank { item.title }) },
                                enabled = canTrialRun,
                                modifier = Modifier.defaultMinSize(minHeight = XiaoDHitTarget.standard),
                            ) {
                                Text(
                                    text = "立即试跑",
                                    style = XiaoDType.meta,
                                    fontWeight = FontWeight.Medium,
                                    color = if (canTrialRun) palette.textPrimary else palette.textMuted,
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .size(XiaoDHitTarget.standard)
                                    .clip(CircleShape)
                                    .clickable(role = Role.Button) { schedulePendingDelete = item }
                                    .semantics(mergeDescendants = true) {
                                        contentDescription = "删除定时任务「${item.title}」"
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                TrashGlyph(tint = palette.textMuted, size = 16.dp)
                            }
                        }
                    }
                }
            }
        }

        // 5. 绝对安全禁区（Hard Boundaries）
        item(key = "dots_hard_boundaries") {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(XiaoDRadius.bento),
                color = palette.surfaceSoft,
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ShieldGlyph(tint = palette.textPrimary, size = 18.dp)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "安全禁区（不可被云端绕过）",
                            style = XiaoDType.cardTitle,
                            color = palette.textPrimary,
                        )
                    }
                    dotsState.memory.hardBoundaries.forEach { rule ->
                        Text(
                            text = "· $rule",
                            style = XiaoDType.meta,
                            color = palette.textSecondary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BentoMetricCard(
    title: String,
    value: String,
    footnote: String,
    cardBg: Color,
    cardBorder: BorderStroke,
    modifier: Modifier = Modifier,
) {
    val palette = LocalXiaoDPalette.current
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(XiaoDRadius.bento),
        color = cardBg,
        border = cardBorder,
        tonalElevation = 0.dp,
        shadowElevation = if (palette.isDark) 0.dp else 1.dp,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(text = title, style = XiaoDType.meta, color = palette.textMuted)
            Text(
                text = value,
                style = XiaoDType.topBarTitle.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.SemiBold,
                color = palette.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = footnote,
                style = XiaoDType.metaNumeric,
                color = palette.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun InlineMinimalField(
    value: String,
    placeholder: String,
    onValueChange: (String) -> Unit,
    singleLine: Boolean = true,
) {
    val palette = LocalXiaoDPalette.current
    Surface(
        shape = RoundedCornerShape(XiaoDRadius.sm),
        color = palette.surfaceSoft,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = singleLine,
            maxLines = if (singleLine) 1 else 3,
            textStyle = XiaoDType.helper.copy(color = palette.textPrimary),
            cursorBrush = SolidColor(palette.textPrimary),
            decorationBox = { inner ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 44.dp)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (value.isEmpty()) {
                        Text(
                            text = placeholder,
                            style = XiaoDType.helper,
                            color = palette.textMuted,
                        )
                    }
                    inner()
                }
            },
        )
    }
}

/**
 * 右侧 Tab：探索与工具空间（对齐 ChatGPT Explore 两列 24dp 卡片 + 资料空间会话快选）。
 */
@Composable
fun ExploreWorkspaceScreen(
    history: List<TaskRecord>,
    usageRecords: List<LlmUsageRecord>,
    eventCount: Int,
    dotsState: DotsUiState,
    contentHorizontal: Dp,
    onOpenVpsSettings: () -> Unit,
    onOpenMemorySettings: () -> Unit,
    onOpenUsage: () -> Unit,
    onOpenTimeline: () -> Unit,
    onOpenLab: () -> Unit,
    onOpenSettings: () -> Unit,
    onSelectHistoryTask: (String) -> Unit,
    modifier: Modifier = Modifier,
    onOpenPhoneControl: () -> Unit = {},
    phoneControlSubtitle: String = "待开启无障碍权限",
) {
    val palette = LocalXiaoDPalette.current
    val density = LocalDensity.current
    val totals = remember(usageRecords) { UsageSummary.totals(usageRecords) }
    val recentNormal = remember(history) { history.filter { !it.isTestTask }.take(6) }
    val cardBorder = if (palette.isDark) BorderStroke(0.5.dp, palette.border) else BorderStroke(0.5.dp, palette.hairline)
    val cardBg = if (palette.isDark) palette.surface else palette.surfaceElevated

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        // UI-P2-9：大字号（2.0x）或窄屏 1.3x 自动切单列，防止卡片标题与双行副标题挤压截断。
        val singleColumn = density.fontScale >= 2.0f || (density.fontScale >= 1.3f && maxWidth < 400.dp)
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = contentHorizontal,
                end = contentHorizontal,
                top = 10.dp,
                bottom = 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "explore_grid_1") {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = "能力与工具",
                        style = XiaoDType.cardTitle,
                        color = palette.textPrimary,
                        modifier = Modifier.padding(horizontal = 2.dp),
                    )
                    ExploreTilePair(
                        singleColumn = singleColumn,
                        first = { tileMod ->
                            ExploreTileCard(
                                title = "VPS Dots 节点",
                                subtitle = if (dotsState.serverConfig.configured) "已配好地址与密钥" else "配置吉隆坡自托管",
                                cardBg = cardBg,
                                cardBorder = cardBorder,
                                glyph = { tint -> ServerGlyph(tint = tint, size = 20.dp) },
                                onClick = onOpenVpsSettings,
                                modifier = tileMod,
                            )
                        },
                        second = { tileMod ->
                            ExploreTileCard(
                                title = "缓存与用量",
                                subtitle = if (totals.calls > 0) "${totals.calls} 次 · ${UsageSummary.percent(totals.hitRate)}" else "KV Cache 统计",
                                cardBg = cardBg,
                                cardBorder = cardBorder,
                                glyph = { tint -> ChartGlyph(tint = tint, size = 20.dp) },
                                onClick = onOpenUsage,
                                modifier = tileMod,
                            )
                        },
                    )
                    ExploreTilePair(
                        singleColumn = singleColumn,
                        first = { tileMod ->
                            ExploreTileCard(
                                title = "执行轨迹",
                                subtitle = if (eventCount > 0) "$eventCount 条状态记录" else "幂等与恢复审计",
                                cardBg = cardBg,
                                cardBorder = cardBorder,
                                glyph = { tint -> HistoryGlyph(tint = tint, size = 20.dp) },
                                onClick = onOpenTimeline,
                                modifier = tileMod,
                            )
                        },
                        second = { tileMod ->
                            ExploreTileCard(
                                title = "记忆与禁区",
                                subtitle = "长期委托与隐私规则",
                                cardBg = cardBg,
                                cardBorder = cardBorder,
                                glyph = { tint -> ShieldGlyph(tint = tint, size = 20.dp) },
                                onClick = onOpenMemorySettings,
                                modifier = tileMod,
                            )
                        },
                    )
                    ExploreTilePair(
                        singleColumn = singleColumn,
                        first = { tileMod ->
                            ExploreTileCard(
                                title = "手机操控",
                                subtitle = phoneControlSubtitle,
                                cardBg = cardBg,
                                cardBorder = cardBorder,
                                glyph = { tint -> PhoneControlGlyph(tint = tint, size = 20.dp) },
                                onClick = onOpenPhoneControl,
                                modifier = tileMod,
                            )
                        },
                        second = { tileMod ->
                            ExploreTileCard(
                                title = "实验室",
                                subtitle = "仅测试任务隔离联调",
                                cardBg = cardBg,
                                cardBorder = cardBorder,
                                glyph = { tint -> FlaskGlyph(tint = tint, size = 20.dp) },
                                onClick = onOpenLab,
                                modifier = tileMod,
                            )
                        },
                    )
                }
            }

        // 资料空间（最近任务/对话记录）
        item(key = "explore_spaces_header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "资料空间与最近记录",
                    style = XiaoDType.cardTitle,
                    color = palette.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = onOpenSettings,
                    modifier = Modifier.defaultMinSize(minHeight = XiaoDHitTarget.standard),
                ) {
                    Text("全部设置", style = XiaoDType.meta, color = palette.textSecondary)
                }
            }
        }

        if (recentNormal.isEmpty()) {
            item(key = "explore_spaces_empty") {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(XiaoDRadius.bento),
                    color = palette.surfaceSoft,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    Text(
                        text = "发起对话或后台任务后，生成的摘要与记录会沉淀在这里。",
                        style = XiaoDType.helper,
                        color = palette.textMuted,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        } else {
            item(key = "explore_spaces_list") {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(XiaoDRadius.bento),
                    color = cardBg,
                    border = cardBorder,
                    tonalElevation = 0.dp,
                    shadowElevation = if (palette.isDark) 0.dp else 1.dp,
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        recentNormal.forEachIndexed { idx, task ->
                            val title = task.prompt.trim().lineSequence().firstOrNull()
                                ?.takeIf { it.isNotBlank() } ?: task.title
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .defaultMinSize(minHeight = XiaoDHitTarget.settingsRow)
                                    .clickable(role = Role.Button) { onSelectHistoryTask(task.id) }
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = title,
                                        style = XiaoDType.listItem,
                                        color = palette.textPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = "${task.phase.shortLabel} · ${formatDateTime(task.updatedAt)}",
                                        style = XiaoDType.metaNumeric,
                                        color = palette.textMuted,
                                    )
                                }
                                ArrowRightGlyph(tint = palette.textMuted, size = 16.dp)
                            }
                            if (idx < recentNormal.lastIndex) {
                                HorizontalDivider(
                                    color = palette.hairline,
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
    }
}

@Composable
private fun ExploreTilePair(
    singleColumn: Boolean,
    first: @Composable (Modifier) -> Unit,
    second: @Composable (Modifier) -> Unit,
) {
    if (singleColumn) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            first(Modifier.fillMaxWidth())
            second(Modifier.fillMaxWidth())
        }
    } else {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            first(Modifier.weight(1f))
            second(Modifier.weight(1f))
        }
    }
}

@Composable
private fun ExploreTileCard(
    title: String,
    subtitle: String,
    cardBg: Color,
    cardBorder: BorderStroke,
    glyph: @Composable (Color) -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val palette = LocalXiaoDPalette.current
    val press = rememberPressSource()
    val tint = if (enabled) palette.textPrimary else palette.textMuted
    Surface(
        onClick = onClick,
        enabled = enabled,
        interactionSource = press,
        modifier = modifier
            .heightIn(min = 120.dp)
            .pressScale(press, enabled = enabled),
        shape = RoundedCornerShape(XiaoDRadius.bento),
        color = cardBg,
        border = cardBorder,
        tonalElevation = 0.dp,
        shadowElevation = if (palette.isDark || !enabled) 0.dp else 1.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            glyph(tint)
            Spacer(modifier = Modifier.height(14.dp))
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = XiaoDType.cardTitle,
                    color = tint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = XiaoDType.meta,
                    color = palette.textMuted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
