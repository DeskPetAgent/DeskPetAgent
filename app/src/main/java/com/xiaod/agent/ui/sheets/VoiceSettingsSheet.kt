package com.xiaod.agent.ui.sheets

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.xiaod.agent.core.voice.VoiceCapability
import com.xiaod.agent.core.voice.VoiceSnapshot
import com.xiaod.agent.core.voice.VoiceStandbyState
import com.xiaod.agent.ui.theme.LocalXiaoDPalette
import com.xiaod.agent.ui.theme.XiaoDHitTarget
import com.xiaod.agent.ui.theme.XiaoDRadius
import com.xiaod.agent.ui.theme.XiaoDType

@Composable
internal fun VoiceSettingsSection(
    voiceState: VoiceSnapshot,
    capability: VoiceCapability,
    microphoneGranted: Boolean,
    onToggleVoiceStandby: (Boolean) -> Unit,
    onSingleTurnVoice: () -> Unit,
    onRequestMicrophone: () -> Unit,
    onOpenMicrophoneSettings: () -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    val statusColor = when {
        voiceState.state == VoiceStandbyState.STOPPED_PERMISSION_REVOKED ||
            voiceState.state == VoiceStandbyState.STOPPED_UNAVAILABLE ||
            voiceState.state == VoiceStandbyState.ERROR -> palette.danger

        voiceState.state == VoiceStandbyState.PAUSED_LOCKED ||
            voiceState.state == VoiceStandbyState.STOPPED_BACKGROUND_RESTRICTED -> palette.warning

        voiceState.state.isCapturing -> palette.textPrimary
        else -> palette.textMuted
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        PermissionRow(
            title = "麦克风权限",
            subtitle = if (microphoneGranted) {
                "已授权 · ${capability.summary}"
            } else {
                "语音待命和单轮说话都需要麦克风；未授权时不会启动前台服务"
            },
            granted = microphoneGranted,
            buttonLabel = if (microphoneGranted) "查看设置" else "去授权",
            onClick = if (microphoneGranted) onOpenMicrophoneSettings else onRequestMicrophone,
        )
        SettingSwitchRow(
            title = "亮屏语音待命",
            subtitle = "说「小 D 小 D」跨应用唤醒；确认只能手动点击，锁屏、熄屏或撤权立即停止采集",
            checked = voiceState.enabled,
            onCheckedChange = onToggleVoiceStandby,
        )

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(XiaoDRadius.code),
            color = palette.surfaceSoft,
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(statusColor),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = voiceState.state.label,
                        style = XiaoDType.helper,
                        fontWeight = FontWeight.Medium,
                        color = palette.textPrimary,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = if (voiceState.state.isCapturing) "采集中" else "未采集",
                        style = XiaoDType.meta,
                        color = statusColor,
                    )
                }
                if (voiceState.message.isNotBlank()) {
                    Text(
                        text = voiceState.message,
                        style = XiaoDType.meta,
                        color = palette.textSecondary,
                    )
                }
                Text(
                    text = "识别能力：${capability.summary}",
                    style = XiaoDType.meta,
                    color = if (capability.usable) palette.success else palette.danger,
                )
                if (!capability.usable) {
                    Text(
                        text = "未检测到可用的端侧离线模型或系统端侧识别服务；小 D 不会回退到云端上传环境声。",
                        style = XiaoDType.meta,
                        color = palette.warning,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = onSingleTurnVoice,
                        enabled = microphoneGranted,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = XiaoDHitTarget.standard),
                        shape = RoundedCornerShape(XiaoDRadius.action),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.actionPrimary,
                            contentColor = palette.onActionPrimary,
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Text("直接说话", style = XiaoDType.helper, fontWeight = FontWeight.Medium)
                    }
                    Button(
                        onClick = onOpenMicrophoneSettings,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = XiaoDHitTarget.standard),
                        shape = RoundedCornerShape(XiaoDRadius.action),
                        elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.surfacePressed,
                            contentColor = palette.textPrimary,
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Text("系统设置", style = XiaoDType.helper, fontWeight = FontWeight.Medium)
                    }
                }

                Text(
                    text = "底栏麦克风：点按直接说话（免唤醒词），长按开关「小 D 小 D」跨应用待命。待确认动作仅支持手动点击卡片确认，不支持语音确认。",
                    style = XiaoDType.meta,
                    color = palette.textMuted,
                )
            }
        }
    }
}
