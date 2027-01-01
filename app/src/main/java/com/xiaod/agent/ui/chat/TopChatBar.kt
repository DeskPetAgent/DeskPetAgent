package com.xiaod.agent.ui.chat

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.xiaod.agent.R
import com.xiaod.agent.core.model.TaskPhase
import com.xiaod.agent.core.model.TaskSnapshot
import com.xiaod.agent.core.voice.VoiceSnapshot
import com.xiaod.agent.core.voice.VoiceStandbyState
import com.xiaod.agent.ui.EditComposeGlyph
import com.xiaod.agent.ui.SettingsGearIcon
import com.xiaod.agent.ui.SidebarMenuGlyph
import com.xiaod.agent.ui.VoiceWaveGlyph
import com.xiaod.agent.ui.pressScale
import com.xiaod.agent.ui.rememberPressSource
import com.xiaod.agent.ui.theme.LocalXiaoDPalette
import com.xiaod.agent.ui.theme.XiaoDHitTarget
import com.xiaod.agent.ui.theme.XiaoDMotion
import com.xiaod.agent.ui.theme.XiaoDRadius
import com.xiaod.agent.ui.theme.XiaoDType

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
