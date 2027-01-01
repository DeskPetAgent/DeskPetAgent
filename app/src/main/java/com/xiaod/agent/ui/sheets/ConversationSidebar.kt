package com.xiaod.agent.ui.sheets

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.xiaod.agent.R
import com.xiaod.agent.core.model.TaskPhase
import com.xiaod.agent.core.model.TaskRecord
import com.xiaod.agent.ui.ChartGlyph
import com.xiaod.agent.ui.ChevronGlyph
import com.xiaod.agent.ui.CloseGlyph
import com.xiaod.agent.ui.DewdropAvatarBadge
import com.xiaod.agent.ui.EditComposeGlyph
import com.xiaod.agent.ui.FlaskGlyph
import com.xiaod.agent.ui.HistoryGlyph
import com.xiaod.agent.ui.PhoneControlGlyph
import com.xiaod.agent.ui.SearchMagnifierGlyph
import com.xiaod.agent.ui.SettingsGearIcon
import com.xiaod.agent.ui.historyPhaseColor
import com.xiaod.agent.ui.pressScale
import com.xiaod.agent.ui.rememberPressSource
import com.xiaod.agent.ui.theme.LocalXiaoDPalette
import com.xiaod.agent.ui.theme.XiaoDHitTarget
import com.xiaod.agent.ui.theme.XiaoDMotion
import com.xiaod.agent.ui.theme.XiaoDRadius
import com.xiaod.agent.ui.theme.XiaoDType

/**
 * UI V2.0 扁平原生侧栏（严格按 ChatGPT 移动端层级）：
 * - 顶部：48dp 搜索框 + 单枚新建对话图标
 * - 工具区：缓存与用量、执行轨迹、实验室、手机操控（预留禁用行，显示「未开放」）
 * - 历史区：进行中、今天、7 天内、更早（选中行仅用 12dp 圆角 selectedSurface，无竖条）
 * - 测试区：联调测试记录折叠入口
 * - 底部：56dp 设置入口（保留小 D 品牌头像）
 */
@Composable
fun ConversationSidebarContent(
    history: List<TaskRecord>,
    currentTaskId: String?,
    onSelectTask: (String) -> Unit,
    onNewChat: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    usageSummaryLabel: String? = null,
    eventCount: Int = 0,
    voiceStandbyOn: Boolean = false,
    onOpenUsage: (() -> Unit)? = null,
    onOpenTimeline: (() -> Unit)? = null,
    onOpenLab: (() -> Unit)? = null,
    onOpenPhoneControl: (() -> Unit)? = null,
    phoneControlMeta: String = "未开放",
) {
    val palette = LocalXiaoDPalette.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var searchQuery by remember { mutableStateOf("") }
    var showTestTasks by remember { mutableStateOf(false) }

    val cleanQuery = searchQuery.trim()
    val normalTasks = remember(history) { history.filter { !it.isTestTask } }
    val testTasks = remember(history) { history.filter { it.isTestTask } }
    val groupedNormal = remember(normalTasks) { groupTasksByRecency(normalTasks) }
    val filteredSearch = remember(history, cleanQuery) {
        if (cleanQuery.isBlank()) {
            emptyList()
        } else {
            history.filter {
                it.title.contains(cleanQuery, ignoreCase = true) ||
                    it.prompt.contains(cleanQuery, ignoreCase = true)
            }
        }
    }

    fun dismissSidebarIme() {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
    }
    val focusScrollThreshold = with(LocalDensity.current) { 12.dp.toPx() }
    val clearFocusOnDrag = remember(focusManager, keyboardController, focusScrollThreshold) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && kotlin.math.abs(available.y) > focusScrollThreshold) {
                    focusManager.clearFocus(force = true)
                    keyboardController?.hide()
                }
                return Offset.Zero
            }
        }
    }
    val newChatDesc = stringResource(R.string.cd_new_chat)
    val clearSearchDesc = stringResource(R.string.cd_clear_search)

    Surface(
        modifier = modifier.fillMaxHeight(),
        color = palette.surface,
        contentColor = palette.textPrimary,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
        ) {
            // 顶部：48dp 搜索胶囊 + 新建对话图标
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = XiaoDHitTarget.standard),
                    shape = RoundedCornerShape(XiaoDRadius.pill),
                    // UI-P2-11：浅色侧栏底色为纯白，搜索框用 surfaceSoft (#F4F4F4) 避免白底白框不可见；深色用 surfaceElevated。
                    color = if (palette.isDark) palette.surfaceElevated else palette.surfaceSoft,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 14.dp, end = if (searchQuery.isNotEmpty()) 4.dp else 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SearchMagnifierGlyph(tint = palette.textMuted, size = 18.dp)
                        Spacer(modifier = Modifier.width(10.dp))
                        BasicTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            singleLine = true,
                            textStyle = XiaoDType.listItem.copy(color = palette.textPrimary),
                            cursorBrush = SolidColor(palette.textPrimary),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { dismissSidebarIme() }),
                            decorationBox = { innerTextField ->
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .defaultMinSize(minHeight = XiaoDHitTarget.standard),
                                    contentAlignment = Alignment.CenterStart,
                                ) {
                                    if (searchQuery.isEmpty()) {
                                        Text(
                                            text = "搜索",
                                            style = XiaoDType.listItem,
                                            color = palette.textMuted,
                                            maxLines = 1,
                                        )
                                    }
                                    innerTextField()
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                        if (searchQuery.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .size(XiaoDHitTarget.standard)
                                    .clip(CircleShape)
                                    .clickable(role = Role.Button) { searchQuery = "" }
                                    .semantics(mergeDescendants = true) {
                                        contentDescription = clearSearchDesc
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                CloseGlyph(tint = palette.textMuted, size = 16.dp)
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.width(4.dp))

                val newChatPress = rememberPressSource()
                Box(
                    modifier = Modifier
                        .size(XiaoDHitTarget.standard)
                        .clip(CircleShape)
                        .clickable(
                            interactionSource = newChatPress,
                            indication = null,
                            role = Role.Button,
                        ) {
                            dismissSidebarIme()
                            onNewChat()
                        }
                        .pressScale(newChatPress)
                        .semantics(mergeDescendants = true) { contentDescription = newChatDesc },
                    contentAlignment = Alignment.Center,
                ) {
                    EditComposeGlyph(tint = palette.textPrimary, size = 22.dp)
                }
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .nestedScroll(clearFocusOnDrag)
                    .padding(horizontal = 10.dp),
            ) {
                if (cleanQuery.isNotBlank()) {
                    if (filteredSearch.isEmpty()) {
                        item(key = "empty_search") { SidebarEmptyMessage("没有匹配的会话") }
                    } else {
                        item(key = "search_header") { SidebarSectionHeader("搜索结果 (${filteredSearch.size})") }
                        items(filteredSearch, key = { it.id }) { task ->
                            ConversationSidebarRow(
                                task = task,
                                selected = task.id == currentTaskId,
                                statusColor = historyPhaseColor(task.phase, palette),
                                onClick = {
                                    dismissSidebarIme()
                                    onSelectTask(task.id)
                                },
                            )
                        }
                    }
                } else {
                    // 工具区（扁平单色线性图标行 + 预留手机操控禁用行）
                    if (onOpenUsage != null || onOpenTimeline != null || onOpenLab != null) {
                        item(key = "tools_section") {
                            Column(
                                modifier = Modifier.padding(top = 4.dp, bottom = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                if (onOpenUsage != null) {
                                    SidebarToolRow(
                                        title = "缓存与用量",
                                        meta = usageSummaryLabel,
                                        glyph = { tint -> ChartGlyph(tint = tint, size = 20.dp) },
                                        onClick = {
                                            dismissSidebarIme()
                                            onOpenUsage()
                                        },
                                    )
                                }
                                if (onOpenTimeline != null) {
                                    SidebarToolRow(
                                        title = "执行轨迹",
                                        meta = if (eventCount > 0) "$eventCount" else null,
                                        glyph = { tint -> HistoryGlyph(tint = tint, size = 20.dp) },
                                        onClick = {
                                            dismissSidebarIme()
                                            onOpenTimeline()
                                        },
                                    )
                                }
                                if (onOpenLab != null) {
                                    SidebarToolRow(
                                        title = "实验室",
                                        meta = "测试",
                                        glyph = { tint -> FlaskGlyph(tint = tint, size = 20.dp) },
                                        onClick = {
                                            dismissSidebarIme()
                                            onOpenLab()
                                        },
                                    )
                                }
                                // Step 3.2 手机操控入口：打开统一的极简黑白灰「手机操控」抽屉面板
                                if (onOpenPhoneControl != null) {
                                    SidebarToolRow(
                                        title = "手机操控",
                                        meta = phoneControlMeta,
                                        glyph = { tint -> PhoneControlGlyph(tint = tint, size = 20.dp) },
                                        onClick = {
                                            dismissSidebarIme()
                                            onOpenPhoneControl()
                                        },
                                    )
                                }
                            }
                        }
                    }

                    if (normalTasks.isEmpty() && testTasks.isEmpty()) {
                        item(key = "empty_history") {
                            SidebarEmptyMessage("还没有历史对话")
                        }
                    } else {
                        groupedNormal.forEach { (groupTitle, tasksInGroup) ->
                            item(key = "group_$groupTitle") { SidebarSectionHeader(groupTitle) }
                            items(tasksInGroup, key = { it.id }) { task ->
                                ConversationSidebarRow(
                                    task = task,
                                    selected = task.id == currentTaskId,
                                    statusColor = historyPhaseColor(task.phase, palette),
                                    onClick = {
                                        dismissSidebarIme()
                                        onSelectTask(task.id)
                                    },
                                )
                            }
                        }
                        if (testTasks.isNotEmpty()) {
                            item(key = "test_section") {
                                Column(modifier = Modifier.padding(top = 8.dp)) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .defaultMinSize(minHeight = XiaoDHitTarget.standard)
                                            .clip(RoundedCornerShape(XiaoDRadius.sm))
                                            .clickable(role = Role.Button) { showTestTasks = !showTestTasks }
                                            .padding(horizontal = 12.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = "联调测试记录 (${testTasks.size})",
                                            style = XiaoDType.meta,
                                            color = palette.textMuted,
                                        )
                                        ChevronGlyph(
                                            tint = palette.textMuted,
                                            expanded = showTestTasks,
                                            size = 16.dp,
                                        )
                                    }
                                    AnimatedVisibility(
                                        visible = showTestTasks,
                                        enter = fadeIn(XiaoDMotion.enter) + expandVertically(XiaoDMotion.enterSize),
                                        exit = fadeOut(XiaoDMotion.exit) + shrinkVertically(XiaoDMotion.exitSize),
                                    ) {
                                        Column {
                                            testTasks.forEach { task ->
                                                ConversationSidebarRow(
                                                    task = task,
                                                    selected = task.id == currentTaskId,
                                                    statusColor = historyPhaseColor(task.phase, palette),
                                                    onClick = {
                                                        dismissSidebarIme()
                                                        onSelectTask(task.id)
                                                    },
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

            HorizontalDivider(color = palette.hairline)

            // 底部：56dp 独立设置入口（保留小 D 品牌头像）
            val settingsPress = rememberPressSource()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .clickable(
                        interactionSource = settingsPress,
                        indication = null,
                        role = Role.Button,
                    ) {
                        dismissSidebarIme()
                        onOpenSettings()
                    }
                    .pressScale(settingsPress)
                    .padding(horizontal = 18.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DewdropAvatarBadge(size = 28.dp)
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.app_name),
                        style = XiaoDType.listItem,
                        fontWeight = FontWeight.Medium,
                        color = palette.textPrimary,
                        maxLines = 1,
                    )
                    if (voiceStandbyOn) {
                        Text(
                            text = "语音待命已开启",
                            style = XiaoDType.meta,
                            color = palette.textMuted,
                            maxLines = 1,
                        )
                    }
                }
                SettingsGearIcon(tint = palette.textSecondary, size = 20.dp)
            }
        }
    }
}

@Composable
private fun SidebarToolRow(
    title: String,
    meta: String?,
    glyph: @Composable (Color) -> Unit,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    val palette = LocalXiaoDPalette.current
    val press = rememberPressSource()
    val iconColor = if (enabled) palette.textSecondary else palette.textMuted.copy(alpha = 0.65f)
    val titleColor = if (enabled) palette.textPrimary else palette.textMuted
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = XiaoDHitTarget.standard)
            .clip(RoundedCornerShape(XiaoDRadius.sm))
            .clickable(
                enabled = enabled,
                interactionSource = press,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .pressScale(press, enabled = enabled)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        glyph(iconColor)
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = title,
            style = XiaoDType.listItem,
            color = titleColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (!meta.isNullOrBlank()) {
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = meta,
                style = XiaoDType.metaNumeric,
                color = palette.textMuted,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun SidebarSectionHeader(title: String) {
    val palette = LocalXiaoDPalette.current
    Text(
        text = title,
        style = XiaoDType.meta,
        color = palette.textMuted,
        modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 14.dp, bottom = 6.dp),
    )
}

@Composable
private fun SidebarEmptyMessage(message: String) {
    val palette = LocalXiaoDPalette.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = message,
            style = XiaoDType.helper,
            color = palette.textMuted,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun ConversationSidebarRow(
    task: TaskRecord,
    selected: Boolean,
    statusColor: Color,
    onClick: () -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    val title = remember(task.id, task.prompt, task.title) { displayConversationTitle(task) }
    val showStatusDot = !task.phase.isTerminal
    val press = rememberPressSource()
    Surface(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .pressScale(press),
        interactionSource = press,
        shape = RoundedCornerShape(XiaoDRadius.sm),
        color = if (selected) palette.selectedSurface else Color.Transparent,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = XiaoDHitTarget.standard)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showStatusDot) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(statusColor),
                )
                Spacer(modifier = Modifier.width(8.dp))
            }
            Text(
                text = title,
                style = XiaoDType.listItem.copy(
                    fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                ),
                color = palette.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (task.phase == TaskPhase.WAITING_CONFIRMATION || task.phase == TaskPhase.INTERRUPTED_VERIFYING) {
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = task.phase.shortLabel,
                    style = XiaoDType.meta,
                    color = statusColor,
                    maxLines = 1,
                )
            }
        }
    }
}

private fun displayConversationTitle(task: TaskRecord): String {
    val raw = task.prompt
        .trim()
        .lineSequence()
        .firstOrNull()
        ?.removePrefix("【测试任务】")
        ?.trim()
    return raw?.takeIf { it.isNotBlank() } ?: task.title
}

private fun groupTasksByRecency(tasks: List<TaskRecord>): List<Pair<String, List<TaskRecord>>> {
    if (tasks.isEmpty()) return emptyList()
    val now = java.util.Calendar.getInstance()
    val todayYear = now.get(java.util.Calendar.YEAR)
    val todayDay = now.get(java.util.Calendar.DAY_OF_YEAR)
    val weekCutoff = System.currentTimeMillis() - 7L * 24L * 60L * 60L * 1000L

    val active = mutableListOf<TaskRecord>()
    val today = mutableListOf<TaskRecord>()
    val week = mutableListOf<TaskRecord>()
    val earlier = mutableListOf<TaskRecord>()

    tasks.forEach { task ->
        if (!task.phase.isTerminal) {
            active.add(task)
        } else {
            val cal = java.util.Calendar.getInstance().apply { timeInMillis = task.updatedAt }
            val isToday = cal.get(java.util.Calendar.YEAR) == todayYear &&
                cal.get(java.util.Calendar.DAY_OF_YEAR) == todayDay
            when {
                isToday -> today.add(task)
                task.updatedAt >= weekCutoff -> week.add(task)
                else -> earlier.add(task)
            }
        }
    }
    return buildList {
        if (active.isNotEmpty()) add("进行中" to active)
        if (today.isNotEmpty()) add("今天" to today)
        if (week.isNotEmpty()) add("7 天内" to week)
        if (earlier.isNotEmpty()) add("更早" to earlier)
    }
}
