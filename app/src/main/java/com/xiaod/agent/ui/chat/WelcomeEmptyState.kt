package com.xiaod.agent.ui.chat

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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.xiaod.agent.R
import com.xiaod.agent.core.voice.VoiceSnapshot
import com.xiaod.agent.core.voice.VoiceStandbyState
import com.xiaod.agent.ui.ChatSparkGlyph
import com.xiaod.agent.ui.ListTodoGlyph
import com.xiaod.agent.ui.MessageBubbleGlyph
import com.xiaod.agent.ui.MicIcon
import com.xiaod.agent.ui.PermissionState
import com.xiaod.agent.ui.pressScale
import com.xiaod.agent.ui.rememberPressSource
import com.xiaod.agent.ui.theme.LocalXiaoDPalette
import com.xiaod.agent.ui.theme.XiaoDHitTarget
import com.xiaod.agent.ui.theme.XiaoDRadius
import com.xiaod.agent.ui.theme.XiaoDType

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
