package com.xiaod.agent.ui

import android.content.ClipData
import android.os.Build
import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.xiaod.agent.R
import com.xiaod.agent.core.model.ChatMessage
import com.xiaod.agent.core.model.ChatRole
import com.xiaod.agent.core.model.ConfirmationActionType
import com.xiaod.agent.core.model.ConfirmationRequest
import com.xiaod.agent.core.model.StepStatus
import com.xiaod.agent.core.model.TaskPhase
import com.xiaod.agent.core.model.TaskSnapshot
import com.xiaod.agent.core.model.TaskStep
import com.xiaod.agent.core.voice.VoiceSnapshot
import com.xiaod.agent.core.voice.VoiceStandbyState
import com.xiaod.agent.core.voice.VoiceWaveformBuffer
import com.xiaod.agent.ui.theme.LocalXiaoDPalette
import com.xiaod.agent.ui.theme.XiaoDHitTarget
import com.xiaod.agent.ui.theme.XiaoDMotion
import com.xiaod.agent.ui.theme.XiaoDRadius
import com.xiaod.agent.ui.theme.XiaoDSpace
import com.xiaod.agent.ui.theme.XiaoDType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 系统侧可信的手机操控确认标题白名单（非模型可控，防标题欺骗并还原操作类型差异，UI-P1-2）。 */
internal val TRUSTED_CUA_CONFIRMATION_TITLES: Set<String> = setOf(
    "视觉定位点击 · 待手动确认",
    "坐标点击 · 待手动确认",
    "切换应用 · 待手动确认",
    "按文本点击 · 待手动确认",
    "系统导航 · 待手动确认",
    "页面外部操作 · 待手动确认",
    "输入文本 · 待手动确认",
    "手机操控动作 · 待手动确认",
    "手机操控 · 待手动确认",
)

internal val TRUSTED_CONFIRMATION_TITLES: Set<String> =
    TRUSTED_CUA_CONFIRMATION_TITLES + setOf("发送消息 · 待手动确认")

private fun Modifier.softFloatingPillShadow(shape: Shape, isDark: Boolean): Modifier =
    if (isDark) {
        this
    } else {
        this.shadow(
            elevation = 4.dp,
            shape = shape,
            clip = false,
            ambientColor = Color(0x0D000000),
            spotColor = Color(0x16000000),
        )
    }

private fun crispPillBorder(isDark: Boolean): BorderStroke =
    BorderStroke(
        width = if (isDark) 0.75.dp else 1.dp,
        color = if (isDark) Color(0xFF3A3A3A) else Color(0xFFE7E7E7),
    )

/**
 * UI V2.1 悬浮圆形顶栏（对齐 ChatGPT Android TopBarIconButton.js）：
 * - 左：44dp 悬浮圆形菜单按钮（48dp 热区，浅色纯白 + 轻柔阴影，深色 #303030 + 0.75dp 微描边）
 * - 中：页面标题 + 仅必要时出现的单行 13sp 状态文字
 * - 右：悬浮双按钮胶囊（语音待命快捷开关 + 新建对话；非对话页仅显示设置按钮）
 */
@Composable
fun TopChatBar(
    snapshot: TaskSnapshot,
    voiceState: VoiceSnapshot,
    elevated: Boolean = false,
    titleOverride: String? = null,
    showChatActions: Boolean = true,
    onOpenSidebar: () -> Unit,
    onToggleVoiceStandby: () -> Unit = {},
    onNewChat: () -> Unit,
    onOpenSettings: () -> Unit = {},
) {
    val palette = LocalXiaoDPalette.current
    val standbyActive = voiceState.enabled && voiceState.state.isOperational
    // 严格按优先级：中断核对 > 待手动确认 > 正在听 > 正在识别 > 任务执行中 > 语音待命 > 空白
    val statusPair: Pair<String, Color>? = when {
        snapshot.phase == TaskPhase.INTERRUPTED_VERIFYING -> "中断核对" to palette.danger
        snapshot.needsConfirmation ||
            voiceState.state == VoiceStandbyState.AWAITING_CONFIRM_SPEAKING -> "待手动确认" to palette.warning
        voiceState.state == VoiceStandbyState.LISTENING_COMMAND ||
            voiceState.state == VoiceStandbyState.WAKE_ACK ||
            snapshot.listening -> "正在听" to palette.textPrimary
        voiceState.state == VoiceStandbyState.PROCESSING -> "正在识别" to palette.textPrimary
        snapshot.phase.isBusy || snapshot.phase == TaskPhase.CREATED -> "任务执行中" to palette.textSecondary
        standbyActive && voiceState.state == VoiceStandbyState.STANDBY -> "语音待命" to palette.textMuted
        else -> null
    }

    val dividerAlphaState = animateFloatAsState(
        targetValue = if (elevated) 1f else 0f,
        animationSpec = XiaoDMotion.state,
        label = "topBarDivider",
    )
    val hairlineColor = palette.hairline
    val sidebarDesc = stringResource(R.string.cd_open_sidebar)
    val newChatDesc = stringResource(R.string.cd_new_chat)
    val voiceToggleDesc = stringResource(R.string.cd_voice_standby_toggle)
    val pillBorder = crispPillBorder(palette.isDark)
    val capsuleShape = RoundedCornerShape(XiaoDRadius.pill)

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind {
                val a = dividerAlphaState.value.coerceIn(0f, 1f)
                if (a > 0.01f) {
                    val strokePx = 1.dp.toPx()
                    drawLine(
                        color = hairlineColor.copy(alpha = hairlineColor.alpha * a),
                        start = Offset(0f, size.height - strokePx / 2f),
                        end = Offset(size.width, size.height - strokePx / 2f),
                        strokeWidth = strokePx,
                    )
                }
            },
        color = palette.background,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 58.dp)
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FloatingTopCircleButton(
                contentDesc = sidebarDesc,
                border = pillBorder,
                onClick = onOpenSidebar,
            ) {
                SidebarMenuGlyph(tint = palette.textPrimary, size = 21.dp)
            }

            Spacer(modifier = Modifier.width(12.dp))

            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = titleOverride ?: stringResource(R.string.app_name),
                    style = XiaoDType.topBarTitle,
                    color = palette.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (statusPair != null && titleOverride == null) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = statusPair.first,
                        style = XiaoDType.meta,
                        color = statusPair.second,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (showChatActions) {
                // 悬浮双图标胶囊（对齐截图右上角浮层胶囊：语音待命 + 新建对话）
                Surface(
                    modifier = Modifier.softFloatingPillShadow(capsuleShape, palette.isDark),
                    shape = capsuleShape,
                    color = palette.surfaceElevated,
                    border = pillBorder,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    Row(
                        modifier = Modifier.height(XiaoDHitTarget.floatingCircle),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val voicePress = rememberPressSource()
                        val voiceToggleStateDesc = if (standbyActive) {
                            "$voiceToggleDesc（已开启）"
                        } else {
                            "$voiceToggleDesc（未开启）"
                        }
                        Box(
                            modifier = Modifier
                                .size(width = XiaoDHitTarget.standard, height = XiaoDHitTarget.floatingCircle)
                                .clip(CircleShape)
                                .clickable(
                                    interactionSource = voicePress,
                                    indication = null,
                                    role = Role.Button,
                                    onClick = onToggleVoiceStandby,
                                )
                                .pressScale(voicePress)
                                .semantics(mergeDescendants = true) { contentDescription = voiceToggleStateDesc },
                            contentAlignment = Alignment.Center,
                        ) {
                            VoiceWaveGlyph(
                                tint = if (standbyActive) palette.accentBlue else palette.textPrimary,
                                size = 20.dp,
                            )
                        }

                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .height(18.dp)
                                .background(palette.hairline),
                        )

                        val newChatPress = rememberPressSource()
                        Box(
                            modifier = Modifier
                                .size(width = XiaoDHitTarget.standard, height = XiaoDHitTarget.floatingCircle)
                                .clip(CircleShape)
                                .clickable(
                                    interactionSource = newChatPress,
                                    indication = null,
                                    role = Role.Button,
                                    onClick = onNewChat,
                                )
                                .pressScale(newChatPress)
                                .semantics(mergeDescendants = true) { contentDescription = newChatDesc },
                            contentAlignment = Alignment.Center,
                        ) {
                            EditComposeGlyph(tint = palette.textPrimary, size = 20.dp)
                        }
                    }
                }
            } else {
                FloatingTopCircleButton(
                    contentDesc = "打开设置",
                    border = pillBorder,
                    onClick = onOpenSettings,
                ) {
                    SettingsGearIcon(tint = palette.textPrimary, size = 20.dp)
                }
            }
        }
    }
}

@Composable
private fun FloatingTopCircleButton(
    contentDesc: String,
    border: BorderStroke,
    onClick: () -> Unit,
    icon: @Composable () -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    val press = rememberPressSource()
    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = XiaoDHitTarget.standard, minHeight = XiaoDHitTarget.standard)
            .clickable(
                interactionSource = press,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .pressScale(press)
            .semantics(mergeDescendants = true) { contentDescription = contentDesc },
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier
                .size(XiaoDHitTarget.floatingCircle)
                .softFloatingPillShadow(CircleShape, palette.isDark),
            shape = CircleShape,
            color = palette.surfaceElevated,
            border = border,
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
        ) {
            Box(contentAlignment = Alignment.Center) {
                icon()
            }
        }
    }
}

/** 轻量无描边权限提示行：未授权通知或系统实时更新时出现，保留直达授权入口。 */
@Composable
fun PermissionPromptStrip(
    permissions: PermissionState,
    onGrantNotification: () -> Unit,
    onGrantPromoted: () -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    val needsNotif = !permissions.notifications
    val actionTint = if (needsNotif) palette.danger else palette.warning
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
                .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (needsNotif) "需要开启通知权限" else "建议开启系统实时更新",
                    style = XiaoDType.helper,
                    fontWeight = FontWeight.Medium,
                    color = palette.textPrimary,
                )
                Text(
                    text = if (needsNotif) {
                        "切到其他应用时可从通知栏查看进度与确认"
                    } else {
                        "开启后可优先通过系统原生超级岛展示进度"
                    },
                    style = XiaoDType.meta,
                    color = palette.textSecondary,
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            TextButton(
                onClick = if (needsNotif) onGrantNotification else onGrantPromoted,
                modifier = Modifier.defaultMinSize(minHeight = XiaoDHitTarget.standard),
            ) {
                Text(
                    text = "去开启",
                    style = XiaoDType.helper,
                    fontWeight = FontWeight.Medium,
                    color = actionTint,
                )
            }
        }
    }
}

/**
 * UI V2.0 安静空态首页：
 * - 删除光晕头像与五阶段错峰动画，空闲及静默待命零无限动画
 * - 居中偏上展示「有什么可以帮你的？」+ 三行无框建议 + 低强调语音文字操作
 * - 离线模拟态始终保留清晰提示，不因极简而隐藏
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WelcomeEmptyState(
    hasKeyConfigured: Boolean,
    voiceState: VoiceSnapshot,
    viewportHeight: Dp,
    onSelectStarter: (String) -> Unit,
    onVoiceHint: () -> Unit,
    onSingleTurnVoice: () -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    val standbyOn = voiceState.enabled && voiceState.state.isOperational
    val standbyLabel = when {
        standbyOn -> "语音待命：开"
        voiceState.state == VoiceStandbyState.STOPPED_PERMISSION_REVOKED -> "语音待命：需权限"
        voiceState.state == VoiceStandbyState.STOPPED_BACKGROUND_RESTRICTED -> "语音待命：需重开"
        voiceState.state == VoiceStandbyState.STOPPED_UNAVAILABLE -> "语音待命：不可用"
        else -> "语音待命：关"
    }
    val standbyColor = when {
        voiceState.state == VoiceStandbyState.STOPPED_PERMISSION_REVOKED ||
            voiceState.state == VoiceStandbyState.STOPPED_UNAVAILABLE ||
            voiceState.state == VoiceStandbyState.ERROR -> palette.danger
        voiceState.state == VoiceStandbyState.STOPPED_BACKGROUND_RESTRICTED ||
            voiceState.state == VoiceStandbyState.PAUSED_LOCKED -> palette.warning
        standbyOn -> palette.textPrimary
        else -> palette.textSecondary
    }

    val starters: List<Triple<String, String, @Composable (Color) -> Unit>> = listOf(
        Triple("整理今日待办", "整理今天的会议纪要与待办", { tint -> ListTodoGlyph(tint, size = 20.dp) }),
        Triple("模拟回复妈妈", "帮我给妈妈发微信，说吃过了", { tint -> MessageBubbleGlyph(tint, size = 20.dp) }),
        Triple("聊一聊", "你好，请用三句话介绍你的协作方式", { tint -> ChatSparkGlyph(tint, size = 20.dp) }),
    )

    // 标题自然落在可用内容区约 35%–40% 位置，小屏与大字体下自动退让可滚动
    val topSpacer = if (viewportHeight > 0.dp) {
        ((viewportHeight - 320.dp) * 0.36f).coerceIn(28.dp, 152.dp)
    } else {
        72.dp
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = topSpacer, bottom = 24.dp),
        horizontalAlignment = Alignment.Start,
    ) {
        Text(
            text = stringResource(R.string.welcome_headline),
            style = XiaoDType.emptyTitle,
            color = palette.textPrimary,
            modifier = Modifier.fillMaxWidth(),
        )

        if (!hasKeyConfigured) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.notice_offline_simulation),
                style = XiaoDType.meta,
                color = palette.warning,
            )
        }

        Spacer(modifier = Modifier.height(24.dp))

        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            starters.forEach { (title, prompt, glyph) ->
                val press = rememberPressSource()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = XiaoDHitTarget.standard)
                        .clip(RoundedCornerShape(XiaoDRadius.sm))
                        .clickable(
                            interactionSource = press,
                            indication = null,
                            role = Role.Button,
                            onClick = { onSelectStarter(prompt) },
                        )
                        .pressScale(press)
                        .padding(horizontal = 4.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    glyph(palette.textSecondary)
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = title,
                        style = XiaoDType.listItem,
                        color = palette.textSecondary,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // 低强调语音文字操作：保留单轮说话与长按待命切换两条真实链路
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val directPress = rememberPressSource()
            Row(
                modifier = Modifier
                    .defaultMinSize(minHeight = XiaoDHitTarget.standard)
                    .clip(RoundedCornerShape(XiaoDRadius.xs))
                    .clickable(
                        interactionSource = directPress,
                        indication = null,
                        role = Role.Button,
                        onClick = onSingleTurnVoice,
                    )
                    .pressScale(directPress)
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MicIcon(tint = palette.textSecondary, size = 18.dp)
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "直接说话",
                    style = XiaoDType.helper,
                    color = palette.textSecondary,
                )
            }

            val standbyPress = rememberPressSource()
            Row(
                modifier = Modifier
                    .defaultMinSize(minHeight = XiaoDHitTarget.standard)
                    .clip(RoundedCornerShape(XiaoDRadius.xs))
                    .clickable(
                        interactionSource = standbyPress,
                        indication = null,
                        role = Role.Button,
                        onClick = onVoiceHint,
                    )
                    .pressScale(standbyPress)
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(if (standbyOn) palette.textPrimary else standbyColor.copy(alpha = 0.65f)),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = standbyLabel,
                    style = XiaoDType.helper,
                    color = standbyColor,
                )
            }
        }

        if (voiceState.message.isNotBlank()) {
            val voiceMsgColor = when (voiceState.state) {
                VoiceStandbyState.STOPPED_PERMISSION_REVOKED,
                VoiceStandbyState.STOPPED_UNAVAILABLE,
                VoiceStandbyState.ERROR,
                -> palette.danger

                VoiceStandbyState.PAUSED_LOCKED,
                VoiceStandbyState.STOPPED_BACKGROUND_RESTRICTED,
                -> palette.warning

                else -> palette.textMuted
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = voiceState.message,
                style = XiaoDType.meta,
                color = voiceMsgColor,
            )
        }
    }
}

/**
 * UI V2.0 对话消息项：
 * - 用户消息：右对齐 82% 最大宽度、四角一致 22dp 无描边圆润气泡、16/24sp，常态隐藏时间（长按菜单提供复制与时间）
 * - 助手消息：删除头像与 36dp 占位，整行全宽文章排版（16/26sp），SelectionContainer 支持局部划选，下方提供 48dp 复制与更多按钮
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun ChatMessageItem(
    message: ChatMessage,
    modifier: Modifier = Modifier,
    isSpeaking: Boolean = false,
    onToggleSpeak: () -> Unit = {},
) {
    val palette = LocalXiaoDPalette.current
    val isFresh = remember(message.id) {
        System.currentTimeMillis() - message.createdAt < 1500L
    }
    var appeared by remember(message.id) { mutableStateOf(!isFresh) }
    LaunchedEffect(message.id) { if (isFresh) appeared = true }
    val enterAlpha by animateFloatAsState(
        targetValue = if (appeared) 1f else 0f,
        animationSpec = XiaoDMotion.enter,
        label = "msgEnterAlpha",
    )
    // 新消息入场：除淡入外带 10dp 上浮，落地有「被接住」的重量感；旧消息直接就位不重播
    val enterRisePx = with(LocalDensity.current) { 10.dp.toPx() }
    val enterRise by animateFloatAsState(
        targetValue = if (appeared) 0f else enterRisePx,
        animationSpec = XiaoDMotion.enter,
        label = "msgEnterRise",
    )
    val enterScale by animateFloatAsState(
        targetValue = if (appeared) 1f else 0.97f,
        animationSpec = XiaoDMotion.capsule,
        label = "msgEnterScale",
    )

    if (message.role == ChatRole.SYSTEM) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .graphicsLayer {
                    alpha = enterAlpha.coerceIn(0f, 1f)
                    translationY = enterRise
                }
                .padding(vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = message.content,
                style = XiaoDType.meta,
                color = palette.textMuted,
                textAlign = TextAlign.Center,
            )
        }
        return
    }

    val clipboard = LocalClipboard.current
    val clipboardScope = rememberCoroutineScope()
    val context = LocalContext.current

    fun copyText(text: String, onCopied: () -> Unit = {}) {
        clipboardScope.launch {
            runCatching {
                clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("message", text)))
            }.onSuccess {
                onCopied()
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
                }
            }.onFailure {
                Toast.makeText(context, "复制失败", Toast.LENGTH_SHORT).show()
            }
        }
    }

    if (message.role == ChatRole.USER) {
        val haptics = LocalHapticFeedback.current
        var menuExpanded by remember(message.id) { mutableStateOf(false) }

        BoxWithConstraints(
            modifier = modifier
                .fillMaxWidth()
                .graphicsLayer {
                    alpha = enterAlpha.coerceIn(0f, 1f)
                    translationY = enterRise
                    scaleX = enterScale
                    scaleY = enterScale
                    transformOrigin = TransformOrigin(1f, 1f)
                },
            contentAlignment = Alignment.CenterEnd,
        ) {
            val bubbleMaxWidth = maxWidth * 0.78f
            Box {
                Surface(
                    shape = RoundedCornerShape(XiaoDRadius.bubble),
                    color = palette.userBubble,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                    modifier = Modifier
                        .widthIn(max = bubbleMaxWidth)
                        .clip(RoundedCornerShape(XiaoDRadius.bubble))
                        .combinedClickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onLongClickLabel = "消息操作",
                            onClick = {},
                            onLongClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                menuExpanded = true
                            },
                        ),
                ) {
                    Text(
                        text = message.content,
                        style = XiaoDType.userBody,
                        color = palette.textPrimary,
                        modifier = Modifier.padding(horizontal = 15.dp, vertical = 9.dp),
                    )
                }

                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                    containerColor = palette.surface,
                ) {
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = "复制消息",
                                style = XiaoDType.helper,
                                color = palette.textPrimary,
                            )
                        },
                        onClick = {
                            menuExpanded = false
                            copyText(message.content)
                        },
                    )
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = "发送于 ${formatClock(message.createdAt)}",
                                style = XiaoDType.metaNumeric,
                                color = palette.textMuted,
                            )
                        },
                        enabled = false,
                        onClick = {},
                    )
                }
            }
        }
        return
    }

    // 助手回复：全宽无框阅读流 + 局部可选 + 底部轻量复制/更多操作栏
    var copied by remember(message.id) { mutableStateOf(false) }
    var moreExpanded by remember(message.id) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1800)
            copied = false
        }
    }
    val copyDesc = stringResource(R.string.cd_copy_message)
    val moreDesc = stringResource(R.string.cd_more_actions)
    val stopReadAloudDesc = stringResource(R.string.cd_stop_read_aloud)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .graphicsLayer {
                alpha = enterAlpha.coerceIn(0f, 1f)
                translationY = enterRise
            },
    ) {
        SelectionContainer {
            SimpleMarkdownText(
                text = message.content,
                style = XiaoDType.assistantBody,
                color = palette.textPrimary,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        Row(
            verticalAlignment = Alignment.Top,
        ) {
            val copyPress = rememberPressSource()
            Box(
                modifier = Modifier
                    .size(XiaoDHitTarget.standard)
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = copyPress,
                        indication = null,
                        role = Role.Button,
                    ) { copyText(message.content) { copied = true } }
                    .pressScale(copyPress)
                    .semantics(mergeDescendants = true) { contentDescription = copyDesc },
                contentAlignment = Alignment.TopStart,
            ) {
                Box(modifier = Modifier.padding(start = 2.dp, top = 8.dp)) {
                    if (copied) {
                        CheckGlyph(tint = palette.textSecondary, size = 18.dp)
                    } else {
                        CopyGlyph(tint = palette.textMuted, size = 18.dp)
                    }
                }
            }

            Box {
                val morePress = rememberPressSource()
                Box(
                    modifier = Modifier
                        .size(XiaoDHitTarget.standard)
                        .clip(CircleShape)
                        .clickable(
                            interactionSource = morePress,
                            indication = null,
                            role = Role.Button,
                        ) { moreExpanded = true }
                        .pressScale(morePress)
                        .semantics(mergeDescendants = true) { contentDescription = moreDesc },
                    contentAlignment = Alignment.TopStart,
                ) {
                    Box(modifier = Modifier.padding(start = 2.dp, top = 8.dp)) {
                        MoreDotsGlyph(
                            tint = if (isSpeaking) palette.accentBlue else palette.textMuted,
                            size = 18.dp,
                        )
                    }
                }
                DropdownMenu(
                    expanded = moreExpanded,
                    onDismissRequest = { moreExpanded = false },
                    containerColor = palette.surface,
                ) {
                    DropdownMenuItem(
                        leadingIcon = {
                            if (isSpeaking) {
                                StopSquareIcon(tint = palette.accentBlue, size = 12.dp)
                            } else {
                                SpeakerGlyph(tint = palette.textPrimary, size = 18.dp)
                            }
                        },
                        text = {
                            Text(
                                text = if (isSpeaking) "停止朗读" else "朗读这条回复",
                                style = XiaoDType.helper,
                                color = if (isSpeaking) palette.accentBlue else palette.textPrimary,
                            )
                        },
                        onClick = {
                            moreExpanded = false
                            onToggleSpeak()
                        },
                    )
                    DropdownMenuItem(
                        leadingIcon = { CopyGlyph(tint = palette.textPrimary, size = 17.dp) },
                        text = {
                            Text(
                                text = "复制全文",
                                style = XiaoDType.helper,
                                color = palette.textPrimary,
                            )
                        },
                        onClick = {
                            moreExpanded = false
                            copyText(message.content) { copied = true }
                        },
                    )
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = "回复于 ${formatClock(message.createdAt)}",
                                style = XiaoDType.metaNumeric,
                                color = palette.textMuted,
                            )
                        },
                        enabled = false,
                        onClick = {},
                    )
                }
            }

            // 仅当用户主动从三个点选择朗读后才出现一键停止入口；平时完全静默隐藏
            AnimatedVisibility(
                visible = isSpeaking,
                enter = fadeIn(XiaoDMotion.enter),
                exit = fadeOut(XiaoDMotion.exit),
            ) {
                val stopReadPress = rememberPressSource()
                Box(
                    modifier = Modifier
                        .heightIn(min = XiaoDHitTarget.standard)
                        .clip(RoundedCornerShape(XiaoDRadius.pill))
                        .clickable(
                            interactionSource = stopReadPress,
                            indication = null,
                            role = Role.Button,
                            onClick = onToggleSpeak,
                        )
                        .pressScale(stopReadPress)
                        .semantics(mergeDescendants = true) { contentDescription = stopReadAloudDesc }
                        .padding(start = 2.dp, end = 8.dp, top = 7.dp),
                    contentAlignment = Alignment.TopStart,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        SpeakerGlyph(tint = palette.accentBlue, size = 16.dp)
                        Text(
                            text = "朗读中 · 点此停止",
                            style = XiaoDType.meta,
                            color = palette.accentBlue,
                        )
                    }
                }
            }
        }
    }
}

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

/**
 * UI V2.0 安全确认卡（全应用最重要的阅读与审批区域）：
 * - 单层 surfaceSoft + 18dp 圆角 + 16dp 内边距 + 1dp 中性 border（无嵌套内卡、无彩色粗框）
 * - 目标与完整正文 100% 原样完整展示：禁止折叠、截断、省略号、高度上限或 Markdown 重解释
 * - 普通确认与中断核对（uncertainRecovery）严格互斥分支，保留提交防连点锁与参数指纹绑定
 */
@Composable
fun InlineToolConfirmationCard(
    confirmation: ConfirmationRequest,
    onConfirm: () -> Unit,
    onReject: () -> Unit,
    onCancel: () -> Unit,
    onResolveUncertain: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    offlineSimulated: Boolean = false,
    submitResetNonce: Int = 0,
) {
    val palette = LocalXiaoDPalette.current
    val confirmHaptics = LocalHapticFeedback.current
    val typeLabel = when (confirmation.actionType) {
        ConfirmationActionType.SEND_MESSAGE -> "发送消息"
        ConfirmationActionType.OPEN_APP -> "打开应用"
        ConfirmationActionType.EXTERNAL_ACTION -> "外部操作"
    }
    val headerIconTint = if (confirmation.uncertainRecovery) palette.danger else palette.warning
    val resolvedCardTitle = when {
        confirmation.uncertainRecovery -> "中断核对交回"
        confirmation.title in TRUSTED_CONFIRMATION_TITLES -> confirmation.title
        else -> "$typeLabel · 待手动确认"
    }

    // 防连点（UI-P2-2）+ P2-7 防永久锁死：卡片 status 变化（已落库解决）或外部失败回调递增 submitResetNonce 时复位 submitting；
    // 「中止并取消」始终可用，普通卡超时后同样恢复「取消任务」可用。
    var submitting by remember(confirmation.id) { mutableStateOf(false) }
    var submitSlow by remember(confirmation.id) { mutableStateOf(false) }
    LaunchedEffect(confirmation.id, confirmation.status, submitResetNonce) {
        if (!confirmation.isPending || submitResetNonce > 0) {
            submitting = false
            submitSlow = false
        }
    }
    LaunchedEffect(confirmation.id, submitting) {
        if (submitting) {
            delay(2000)
            submitSlow = true
        } else {
            submitSlow = false
        }
    }

    // 确认卡入场：短正文走淡入 + 12dp 上浮；超长正文（>600 字）跳过 offscreen alpha 图层，
    // 防止 Adreno GPU 超出 GL_MAX_TEXTURE_SIZE 导致超长确认正文整卡丢绘（UI-P2-2）。
    val allowEnterFade = confirmation.actionContent.length <= 600
    var appeared by rememberSaveable(confirmation.id) { mutableStateOf(!allowEnterFade) }
    LaunchedEffect(confirmation.id) { appeared = true }
    val enterAlpha by animateFloatAsState(
        targetValue = if (!allowEnterFade || appeared) 1f else 0f,
        animationSpec = XiaoDMotion.enter,
        label = "confirmEnterAlpha",
    )
    val enterRisePx = with(LocalDensity.current) { 12.dp.toPx() }
    val enterRise by animateFloatAsState(
        targetValue = if (!allowEnterFade || appeared) 0f else enterRisePx,
        animationSpec = XiaoDMotion.enter,
        label = "confirmEnterRise",
    )

    val cardLayerModifier = if (allowEnterFade && (enterAlpha < 0.999f || enterRise > 0.5f)) {
        Modifier.graphicsLayer {
            alpha = enterAlpha.coerceIn(0f, 1f)
            translationY = enterRise
        }
    } else {
        Modifier
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .then(cardLayerModifier),
        shape = RoundedCornerShape(XiaoDRadius.confirm),
        color = palette.surfaceSoft,
        border = BorderStroke(1.dp, palette.border),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 1. 18dp 锁形图标 + 可信操作类型 · 待手动确认
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LockGlyph(tint = headerIconTint, size = 18.dp)
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = resolvedCardTitle,
                    style = XiaoDType.cardTitle,
                    color = if (confirmation.uncertainRecovery) palette.danger else palette.textPrimary,
                    modifier = Modifier.weight(1f),
                )
            }

            // 2. 操作摘要、完整动作标识、全字段防视觉欺骗检测与离线模拟标识（UI-P2-1）
            val textInspection = remember(
                confirmation.actionTarget,
                confirmation.actionContent,
                confirmation.actionSummary,
                confirmation.detail,
            ) {
                ConfirmationTextGuard.inspect(
                    confirmation.actionTarget,
                    confirmation.actionContent,
                    confirmation.actionSummary,
                    confirmation.detail,
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = confirmation.actionSummary,
                    style = XiaoDType.cardTitle,
                    color = palette.textPrimary,
                )
                Text(
                    text = "#${confirmation.resolvedActionId}",
                    style = XiaoDType.meta.copy(fontFamily = FontFamily.Monospace),
                    color = palette.textMuted,
                    softWrap = true,
                )
                if (offlineSimulated) {
                    Text(
                        text = "离线模拟（未真实外发）",
                        style = XiaoDType.meta,
                        color = palette.warning,
                    )
                }
            }

            if (textInspection.isSuspicious) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(XiaoDRadius.sm),
                    color = palette.dangerSoft,
                    border = BorderStroke(1.dp, palette.danger.copy(alpha = 0.45f)),
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = "安全警告：检测到 ${textInspection.suspiciousCount} 个${ConfirmationTextGuard.warningTypeLabel(textInspection)}",
                            style = XiaoDType.helper,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.danger,
                        )
                        Text(
                            text = "此类字符可能伪装目标、摘要或正文视觉顺序，请逐字核对后再决定（码点：${textInspection.codepoints.joinToString(", ")}）。",
                            style = XiaoDType.meta,
                            color = palette.danger,
                        )
                    }
                }
            }

            // 3. 目标（完整无截断；含纯空白/控制符字段亦如实展示，不因 isNotBlank 静默隐藏）
            if (confirmation.actionTarget.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "目标",
                        style = XiaoDType.meta,
                        color = palette.textMuted,
                    )
                    Text(
                        text = confirmation.actionTarget,
                        style = XiaoDType.confirmBody,
                        color = palette.textPrimary,
                        softWrap = true,
                        maxLines = Int.MAX_VALUE,
                    )
                    if (confirmation.actionTarget.isBlank()) {
                        Text(
                            text = "（此字段仅含空白或不可见字符，共 ${confirmation.actionTarget.length} 个字符）",
                            style = XiaoDType.meta,
                            color = palette.warning,
                        )
                    }
                }
            }

            // 4. 完整正文（原样展示：保留空行、换行、特殊字符，禁止 Markdown 重解释或折叠）
            if (confirmation.actionContent.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "完整正文",
                        style = XiaoDType.meta,
                        color = palette.textMuted,
                    )
                    Text(
                        text = confirmation.actionContent,
                        style = XiaoDType.confirmBody,
                        color = palette.textPrimary,
                        softWrap = true,
                        maxLines = Int.MAX_VALUE,
                    )
                    if (confirmation.actionContent.isBlank()) {
                        Text(
                            text = "（此字段仅含空白或不可见字符，共 ${confirmation.actionContent.length} 个字符）",
                            style = XiaoDType.meta,
                            color = palette.warning,
                        )
                    }
                }
            }

            // 5. 补充说明 + 极淡分割线
            if (confirmation.detail.isNotBlank()) {
                Text(
                    text = confirmation.detail,
                    style = XiaoDType.helper,
                    color = palette.textSecondary,
                    softWrap = true,
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(palette.hairline),
            )

            // 6. 仅手动点击安全声明（始终明确展示）
            Text(
                text = stringResource(R.string.notice_manual_confirm_only),
                style = XiaoDType.meta,
                color = palette.textMuted,
            )
            if (submitting) {
                Text(
                    text = if (submitSlow) {
                        "提交结果尚未返回，请勿重复点确认；若卡片仍未消失可点「中止并取消 / 取消任务」结束。"
                    } else {
                        "正在提交确认结果…"
                    },
                    style = XiaoDType.meta,
                    color = if (submitSlow) palette.warning else palette.textSecondary,
                )
            }

            // 7. 互斥操作分支：中断核对态绝不渲染普通「确认执行」按钮
            if (confirmation.uncertainRecovery) {
                val uncertainNotice = if (confirmation.actionFingerprint.startsWith("legacy:")) {
                    "旧版待确认动作缺少完整参数指纹（${confirmation.resolvedActionId}），已锁定防重，无法直接确认。若此前已在外部执行请先核实；否则请中止并重新发起："
                } else {
                    "中断前该动作已提交且结果未知，系统已按原身份（${confirmation.resolvedActionId}）锁定防重，不会通过重启或普通确认重跑。请手工核实后再决定："
                }
                Text(
                    text = uncertainNotice,
                    style = XiaoDType.helper,
                    color = palette.danger,
                    softWrap = true,
                )
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            if (!submitting) {
                                submitting = true
                                onResolveUncertain(true)
                            }
                        },
                        enabled = !submitting,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = XiaoDHitTarget.standard),
                        shape = RoundedCornerShape(XiaoDRadius.action),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.actionPrimary,
                            contentColor = palette.onActionPrimary,
                        ),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.action_verified_continue),
                            style = XiaoDType.button,
                            textAlign = TextAlign.Center,
                        )
                    }
                    TextButton(
                        onClick = {
                            // R2 P2-1：enabled=true 视觉始终可点（已核实失败并复位 submitting=false 后随时可点中止）；
                            // 本次点击提交瞬间若 submitting=true 则防连点，避免重复并发提交触发非未决拒绝。
                            // R3 P2-3：2s 慢提交（submitSlow）后必须放行「中止并取消」，与卡面黄字提示一致；
                            // 否则 submitting 仍为 true 时点击被吞掉，核对卡中止按钮假死无出路。
                            if (!submitting || submitSlow) {
                                submitSlow = false
                                submitting = true
                                onResolveUncertain(false)
                            }
                        },
                        enabled = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = XiaoDHitTarget.standard),
                        shape = RoundedCornerShape(XiaoDRadius.action),
                        colors = ButtonDefaults.textButtonColors(contentColor = palette.danger),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.action_abort_cancel),
                            style = XiaoDType.button,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            if (!submitting) {
                                submitting = true
                                confirmHaptics.performHapticFeedback(HapticFeedbackType.Confirm)
                                onConfirm()
                            }
                        },
                        enabled = !submitting,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = XiaoDHitTarget.standard),
                        shape = RoundedCornerShape(XiaoDRadius.action),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.actionPrimary,
                            contentColor = palette.onActionPrimary,
                        ),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.action_confirm_execute),
                            style = XiaoDType.button,
                            textAlign = TextAlign.Center,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = {
                                if (!submitting) {
                                    submitting = true
                                    confirmHaptics.performHapticFeedback(HapticFeedbackType.Reject)
                                    onReject()
                                }
                            },
                            enabled = !submitting,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = XiaoDHitTarget.standard),
                            shape = RoundedCornerShape(XiaoDRadius.action),
                            elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = palette.surfacePressed,
                                contentColor = palette.textPrimary,
                            ),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.action_reject_now),
                                style = XiaoDType.button,
                                textAlign = TextAlign.Center,
                            )
                        }
                        TextButton(
                            onClick = {
                                if (!submitting || submitSlow) {
                                    onCancel()
                                }
                            },
                            enabled = !submitting || submitSlow,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = XiaoDHitTarget.standard),
                            shape = RoundedCornerShape(XiaoDRadius.action),
                            colors = ButtonDefaults.textButtonColors(contentColor = palette.danger),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.action_cancel_task),
                                style = XiaoDType.button,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 实时 40 柱点状声纹（对齐 ChatGPT Android AudioWaveform.js）：
 * - 40 根 2.2dp 宽全圆头柱，静默时呈完美圆润点状虚线，说话时按 25Hz 自适应电平平滑拉伸至 26dp；
 * - 颜色按电平强度在浅灰点与主色柱之间平滑插值，自然有呼吸感；
 * - 零无限循环动画：仅在真实收音时随 audioLevels 重绘，空闲零耗电。
 */
@Composable
private fun LiveDottedAudioWaveform(
    levels: List<Float>,
    barColor: Color,
    activeColor: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(26.dp),
    ) {
        val barCount = VoiceWaveformBuffer.DEFAULT_BAR_COUNT
        val barWidthPx = 2.2.dp.toPx()
        val radius = CornerRadius(barWidthPx / 2f, barWidthPx / 2f)
        val minHeightPx = barWidthPx // 静默时为 2.2dp × 2.2dp 精致圆点
        val maxHeightPx = size.height
        val usableWidth = (size.width - barWidthPx).coerceAtLeast(1f)
        val step = usableWidth / (barCount - 1).coerceAtLeast(1)

        for (i in 0 until barCount) {
            val level = levels.getOrElse(i) { 0f }.coerceIn(0f, VoiceWaveformBuffer.MAX_WAVEFORM_AMPLITUDE)
            val intensity = (level / VoiceWaveformBuffer.MAX_WAVEFORM_AMPLITUDE).coerceIn(0f, 1f)
            val barHeightPx = if (intensity <= 0.005f) {
                minHeightPx
            } else {
                (minHeightPx + (maxHeightPx - minHeightPx) * intensity).coerceIn(minHeightPx, maxHeightPx)
            }
            val x = i * step
            val top = (size.height - barHeightPx) / 2f
            val color = if (intensity <= 0.005f) {
                barColor
            } else {
                lerp(barColor, activeColor, (0.35f + 0.65f * intensity).coerceIn(0f, 1f))
            }
            drawRoundRect(
                color = color,
                topLeft = Offset(x, top),
                size = Size(barWidthPx, barHeightPx),
                cornerRadius = radius,
            )
        }
    }
}

/**
 * UI V2.1 底部悬浮 52dp 输入胶囊 + `+` 浮层菜单 + 原地变形 40 柱实时点状声纹：
 * - 常态：纯白（浅色）/ #303030（深色）浮层胶囊，左 `+` 快捷菜单、中「询问 小 D」、右 48dp 麦克风与主按钮
 * - 收音态（isListening）：稳态单行 52dp 胶囊（左 `×` 取消 + 中 40 柱 25Hz 自适应声纹 + 右灰圆 `■` 填入输入框 + 最右亮蓝圆 `↑` 立即发送），
 *   绝不因说话停顿自动发送；实时识别文字轻浮于胶囊正上方，不撑跳胶囊高度。
 * - 麦克风严格保留「点按直接说话」无障碍文案，确保真机 verify-voice-device.ps1 零回退。
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun ChatInputBar(
    snapshot: TaskSnapshot,
    voiceState: VoiceSnapshot,
    promptDraft: String,
    onPromptChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onCancelTask: () -> Unit,
    onMicClick: () -> Unit,
    onMicLongClick: () -> Unit,
    modifier: Modifier = Modifier,
    onCancelDictation: () -> Unit = onMicClick,
    anchorAboveExtraPx: Int = 0,
    audioLevels: List<Float> = VoiceWaveformBuffer.ZERO_LEVELS,
    partialTranscript: String = "",
    onCommitVoice: () -> Unit = {},
    onStopVoiceToDraft: () -> Unit = {},
    onNewChat: () -> Unit = {},
    onOpenDots: () -> Unit = {},
    onOpenTimeline: () -> Unit = {},
) {
    val palette = LocalXiaoDPalette.current
    val density = LocalDensity.current
    val isRunning = snapshot.phase.isBusy ||
        snapshot.phase == TaskPhase.CREATED ||
        snapshot.phase == TaskPhase.INTERRUPTED_VERIFYING
    val canSend = promptDraft.isNotBlank() && !isRunning
    val isListening = voiceState.state == VoiceStandbyState.LISTENING_COMMAND ||
        voiceState.state == VoiceStandbyState.WAKE_ACK ||
        snapshot.listening
    val canFinishDictation = voiceState.state == VoiceStandbyState.LISTENING_COMMAND
    val isProcessingVoice = voiceState.state == VoiceStandbyState.PROCESSING
    val standbyOn = voiceState.enabled && voiceState.state.isOperational
    var plusMenuOpen by remember { mutableStateOf(false) }
    var composerHeightPx by remember { mutableIntStateOf(0) }
    LaunchedEffect(isListening) {
        if (isListening) plusMenuOpen = false
    }

    val micTint by animateColorAsState(
        targetValue = when {
            voiceState.state == VoiceStandbyState.STOPPED_PERMISSION_REVOKED ||
                voiceState.state == VoiceStandbyState.STOPPED_UNAVAILABLE ||
                voiceState.state == VoiceStandbyState.ERROR -> palette.danger

            voiceState.state == VoiceStandbyState.PAUSED_LOCKED ||
                voiceState.state == VoiceStandbyState.STOPPED_BACKGROUND_RESTRICTED -> palette.warning

            standbyOn -> palette.textPrimary
            else -> palette.textPrimary
        },
        animationSpec = XiaoDMotion.stateColor,
        label = "micTint",
    )

    val defaultPlaceholder = stringResource(R.string.input_placeholder_default)
    val confirmPlaceholder = stringResource(R.string.input_placeholder_confirm_required)
    val hint = when {
        isProcessingVoice -> "正在识别…"
        snapshot.needsConfirmation -> confirmPlaceholder
        isRunning -> "任务执行中…"
        else -> defaultPlaceholder
    }

    val micPress = rememberPressSource()
    val plusPress = rememberPressSource()
    val haptics = LocalHapticFeedback.current
    val micContentDesc = stringResource(R.string.cd_input_mic)
    val plusDesc = stringResource(R.string.cd_composer_plus)
    val cancelDictationDesc = stringResource(R.string.cd_cancel_dictation)
    val stopDictationDesc = stringResource(R.string.cd_stop_dictation)
    val sendDesc = stringResource(R.string.cd_send_message)
    val stopDesc = stringResource(R.string.cd_stop_task)
    val pillShape = RoundedCornerShape(26.dp)
    val pillBorder = crispPillBorder(palette.isDark)
    val popoverShape = RoundedCornerShape(XiaoDRadius.bento)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .onSizeChanged { composerHeightPx = it.height }
            .background(palette.background)
            .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 8.dp),
    ) {
        if (plusMenuOpen && !isListening) {
            val fallbackHeightPx = with(density) { 62.dp.roundToPx() }
            val extraGapPx = with(density) { 4.dp.roundToPx() }
            val offsetY = -((if (composerHeightPx > 0) composerHeightPx else fallbackHeightPx) + anchorAboveExtraPx + extraGapPx)
            Popup(
                alignment = Alignment.BottomStart,
                offset = IntOffset(0, offsetY),
                onDismissRequest = { plusMenuOpen = false },
                properties = PopupProperties(focusable = true),
            ) {
                Surface(
                    shape = popoverShape,
                    color = palette.surfaceElevated,
                    border = pillBorder,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                    modifier = Modifier
                        .widthIn(min = 210.dp, max = 260.dp)
                        .softFloatingPillShadow(popoverShape, palette.isDark),
                ) {
                    Column(
                        modifier = Modifier.padding(vertical = 8.dp),
                    ) {
                        ComposerPopoverRow(
                            label = "新建对话",
                            glyph = { tint -> EditComposeGlyph(tint = tint, size = 19.dp) },
                            onClick = {
                                plusMenuOpen = false
                                onNewChat()
                            },
                        )
                        ComposerPopoverRow(
                            label = "直接语音指令",
                            glyph = { tint -> MicIcon(tint = tint, size = 19.dp) },
                            onClick = {
                                plusMenuOpen = false
                                onMicClick()
                            },
                        )
                        ComposerPopoverRow(
                            label = if (standbyOn) "关闭语音待命" else "开启跨应用待命",
                            glyph = { tint -> VoiceWaveGlyph(tint = tint, size = 19.dp) },
                            onClick = {
                                plusMenuOpen = false
                                onMicLongClick()
                            },
                        )
                        ComposerPopoverRow(
                            label = "定时与 Dots 搭档",
                            glyph = { tint ->
                                XiaoDDotGlyph(
                                    state = DotVisualState.IDLE,
                                    tint = tint,
                                    size = 19.dp,
                                    strokeWidth = 1.7.dp,
                                )
                            },
                            onClick = {
                                plusMenuOpen = false
                                onOpenDots()
                            },
                        )
                        ComposerPopoverRow(
                            label = "执行轨迹",
                            glyph = { tint -> HistoryGlyph(tint = tint, size = 19.dp) },
                            onClick = {
                                plusMenuOpen = false
                                onOpenTimeline()
                            },
                        )
                    }
                }
            }
        }

        Column(modifier = Modifier.fillMaxWidth()) {
            // 实时识别字幕轻浮于 52dp 录音胶囊正上方，不撑高胶囊也不顶跑底部按钮
            AnimatedVisibility(
                visible = isListening && partialTranscript.isNotBlank(),
                enter = fadeIn(XiaoDMotion.enter) + expandVertically(XiaoDMotion.enterSize),
                exit = fadeOut(XiaoDMotion.exit) + shrinkVertically(XiaoDMotion.exitSize),
            ) {
                Text(
                    text = partialTranscript,
                    style = XiaoDType.meta,
                    color = palette.textSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 6.dp),
                )
            }

            // 严禁在带投影的 Surface 上挂 animateContentSize()（其内部 clipToBounds 会把圆角投影切成灰角方块）
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 52.dp)
                    .softFloatingPillShadow(pillShape, palette.isDark),
                shape = pillShape,
                color = palette.inputSurface,
                border = pillBorder,
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
            ) {
                if (isListening) {
                    // 稳态单行 52dp 录音胶囊（1:1 对齐 ChatGPT Android 录音条）：
                    // 左 × 取消丢弃 + 中 40 柱 25Hz 自适应声纹 + 右灰圆 ■ 停止并填入输入框 + 最右亮蓝圆 ↑ 停止并发送
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 52.dp)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val cancelPress = rememberPressSource()
                        Box(
                            modifier = Modifier
                                .size(XiaoDHitTarget.standard)
                                .clip(CircleShape)
                                .clickable(
                                    interactionSource = cancelPress,
                                    indication = null,
                                    role = Role.Button,
                                    onClick = onCancelDictation,
                                )
                                .pressScale(cancelPress)
                                .semantics(mergeDescendants = true) { contentDescription = cancelDictationDesc },
                            contentAlignment = Alignment.Center,
                        ) {
                            CloseGlyph(tint = palette.textPrimary, size = 20.dp)
                        }

                        LiveDottedAudioWaveform(
                            levels = audioLevels,
                            barColor = if (palette.isDark) Color(0xFF555555) else Color(0xFFC9C9C9),
                            activeColor = palette.textPrimary,
                            modifier = Modifier
                                .weight(1f)
                                .padding(horizontal = 6.dp),
                        )

                        // 灰圆 ■：手动停止录音，将累计识别文字送进输入框供修改（绝不自动发送）
                        val stopVoicePress = rememberPressSource()
                        Box(
                            modifier = Modifier
                                .size(XiaoDHitTarget.standard)
                                .clip(CircleShape)
                                .clickable(
                                    enabled = canFinishDictation,
                                    interactionSource = stopVoicePress,
                                    indication = null,
                                    role = Role.Button,
                                    onClick = onStopVoiceToDraft,
                                )
                                .pressScale(stopVoicePress, enabled = canFinishDictation)
                                .semantics(mergeDescendants = true) { contentDescription = stopDictationDesc },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(palette.surfaceSoft),
                                contentAlignment = Alignment.Center,
                            ) {
                                StopSquareIcon(
                                    tint = if (canFinishDictation) palette.textPrimary else palette.textMuted,
                                    size = 11.dp,
                                )
                            }
                        }

                        // 小蓝圆 ↑：常驻亮蓝，点击后刷新尾音并立即发送（未说话时安静退回不发空消息）
                        val commitPress = rememberPressSource()
                        Box(
                            modifier = Modifier
                                .size(XiaoDHitTarget.standard)
                                .clip(CircleShape)
                                .clickable(
                                    enabled = canFinishDictation,
                                    interactionSource = commitPress,
                                    indication = null,
                                    role = Role.Button,
                                    onClick = onCommitVoice,
                                )
                                .pressScale(commitPress, enabled = canFinishDictation)
                                .semantics(mergeDescendants = true) { contentDescription = sendDesc },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (canFinishDictation) palette.accentBlue else palette.surfacePressed,
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                SendArrowIcon(
                                    tint = if (canFinishDictation) Color.White else palette.textMuted,
                                    size = 18.dp,
                                )
                            }
                        }
                    }
                } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 4.dp, end = 6.dp, top = 2.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.Bottom,
                ) {
                    // 左侧 `+` 按钮（48dp 热区）
                    Box(
                        modifier = Modifier
                            .size(XiaoDHitTarget.standard)
                            .clip(CircleShape)
                            .clickable(
                                interactionSource = plusPress,
                                indication = null,
                                role = Role.Button,
                            ) { plusMenuOpen = !plusMenuOpen }
                            .pressScale(plusPress)
                            .semantics(mergeDescendants = true) { contentDescription = plusDesc },
                        contentAlignment = Alignment.Center,
                    ) {
                        PlusGlyph(tint = palette.textPrimary, size = 21.dp)
                    }

                    BasicTextField(
                        value = promptDraft,
                        onValueChange = onPromptChange,
                        textStyle = XiaoDType.userBody.copy(color = palette.textPrimary),
                        cursorBrush = SolidColor(palette.accentBlue),
                        maxLines = 5,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(
                            onSend = { if (canSend) onSubmit() },
                        ),
                        decorationBox = { innerTextField ->
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .defaultMinSize(minHeight = XiaoDHitTarget.standard)
                                    .padding(horizontal = 4.dp, vertical = 12.dp),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                if (promptDraft.isEmpty()) {
                                    Text(
                                        text = hint,
                                        style = XiaoDType.userBody,
                                        color = palette.textMuted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                innerTextField()
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )

                    if (isProcessingVoice) {
                        Box(
                            modifier = Modifier.size(XiaoDHitTarget.standard),
                            contentAlignment = Alignment.Center,
                        ) {
                            SpinnerArc(color = palette.textPrimary, active = true, diameter = 18.dp)
                        }
                    } else {
                        // 麦克风：48dp 独立热区，严格保留「点按直接说话」无障碍文案
                        Box(
                            modifier = Modifier
                                .size(XiaoDHitTarget.standard)
                                .clip(CircleShape)
                                .combinedClickable(
                                    interactionSource = micPress,
                                    indication = null,
                                    role = Role.Button,
                                    onClick = onMicClick,
                                    onLongClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        onMicLongClick()
                                    },
                                )
                                .pressScale(micPress, haptic = false)
                                .semantics(mergeDescendants = true) {
                                    contentDescription = micContentDesc
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            MicIcon(tint = micTint, size = 21.dp)
                            if (standbyOn) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(top = 10.dp, end = 10.dp)
                                        .size(5.dp)
                                        .clip(CircleShape)
                                        .background(palette.accentBlue),
                                )
                            }
                        }
                    }

                    // 仅在运行中（停止圆）或有文字可发（发送圆）时出现单个实心主按钮。
                    // 出现/消失走弹簧缩放 + 淡入，发送↔停止互换走交叉淡入，不再硬切；
                    // 隐藏时整节点移出组合（不是仅 alpha=0），避免留下看不见但可点的幽灵热区。
                    val showPrimaryAction = isRunning || canSend
                    // 退出动画期间旧按钮仍在树上，必须按「点击那一刻的实时状态」再判一次，
                    // 否则会出现点到一个正在淡出的停止钮 → 幽灵取消一个已结束的任务。
                    val liveIsRunning by rememberUpdatedState(isRunning)
                    val liveCanSend by rememberUpdatedState(canSend)
                    AnimatedVisibility(
                        visible = showPrimaryAction,
                        enter = fadeIn(XiaoDMotion.enter) +
                            expandHorizontally(XiaoDMotion.enterSize) +
                            scaleIn(initialScale = 0.6f, animationSpec = XiaoDMotion.capsule),
                        exit = fadeOut(XiaoDMotion.exit) +
                            shrinkHorizontally(XiaoDMotion.exitSize) +
                            scaleOut(targetScale = 0.6f, animationSpec = XiaoDMotion.exit),
                    ) {
                        AnimatedContent(
                            targetState = isRunning,
                            transitionSpec = {
                                (fadeIn(XiaoDMotion.enter) + scaleIn(initialScale = 0.8f, animationSpec = XiaoDMotion.capsule))
                                    .togetherWith(fadeOut(XiaoDMotion.exit))
                            },
                            label = "primaryActionSwap",
                        ) { running ->
                            if (running) {
                                val stopPress = rememberPressSource()
                                Box(
                                    modifier = Modifier
                                        .size(XiaoDHitTarget.standard)
                                        .clip(CircleShape)
                                        .clickable(
                                            interactionSource = stopPress,
                                            indication = null,
                                            role = Role.Button,
                                            onClick = { if (liveIsRunning) onCancelTask() },
                                        )
                                        .pressScale(stopPress)
                                        .semantics(mergeDescendants = true) { contentDescription = stopDesc },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(34.dp)
                                            .clip(CircleShape)
                                            .background(palette.actionPrimary),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        StopSquareIcon(tint = palette.onActionPrimary, size = 12.dp)
                                    }
                                }
                            } else {
                                val sendPress = rememberPressSource()
                                Box(
                                    modifier = Modifier
                                        .size(XiaoDHitTarget.standard)
                                        .clip(CircleShape)
                                        .clickable(
                                            interactionSource = sendPress,
                                            indication = null,
                                            role = Role.Button,
                                            onClick = { if (!liveIsRunning && liveCanSend) onSubmit() },
                                        )
                                        .pressScale(sendPress)
                                        .semantics(mergeDescendants = true) { contentDescription = sendDesc },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(34.dp)
                                            .clip(CircleShape)
                                            .background(palette.actionPrimary),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        SendArrowIcon(tint = palette.onActionPrimary, size = 18.dp)
                                    }
                                }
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
private fun ComposerPopoverRow(
    label: String,
    glyph: @Composable (Color) -> Unit,
    onClick: () -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    val press = rememberPressSource()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 52.dp)
            .clickable(
                interactionSource = press,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .pressScale(press)
            .padding(horizontal = 14.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(CircleShape)
                .background(palette.surfaceSoft),
            contentAlignment = Alignment.Center,
        ) {
            glyph(palette.textPrimary)
        }
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = label,
            style = XiaoDType.listItem,
            color = palette.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
