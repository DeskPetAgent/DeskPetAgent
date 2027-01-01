package com.xiaod.agent.ui.chat

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.xiaod.agent.ui.CuaPhoneControlUiState
import com.xiaod.agent.ui.theme.LocalXiaoDPalette
import com.xiaod.agent.ui.theme.XiaoDHitTarget
import com.xiaod.agent.ui.theme.XiaoDType

/**
 * 主对话极简手机操控态条（仅在实操模式或操控执行中出现）：
 * 中性黑白灰单行胶囊，不引入无限动画；点击右侧即可切换干跑/实操或一键急停。
 */
@Composable
internal fun CuaInlineModeStrip(
    state: CuaPhoneControlUiState,
    onToggleMode: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalXiaoDPalette.current
    val isLive = state.mode == com.xiaod.agent.core.cua.ExecutionMode.LIVE
    val toggleEnabled = state.canSwitchMode && (isLive || state.canEnterLive)
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        shape = RoundedCornerShape(18.dp),
        color = palette.surfaceSoft,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = state.controlStripLabel,
                style = XiaoDType.meta,
                color = palette.textPrimary,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            TextButton(
                onClick = onToggleMode,
                enabled = toggleEnabled,
                modifier = Modifier.defaultMinSize(minHeight = XiaoDHitTarget.standard),
            ) {
                Text(
                    text = if (isLive) "切为干跑" else "切为实操",
                    style = XiaoDType.meta,
                    color = if (toggleEnabled) palette.textSecondary else palette.textMuted,
                    maxLines = 1,
                    softWrap = false,
                )
            }
            TextButton(
                onClick = onStop,
                modifier = Modifier.defaultMinSize(minHeight = XiaoDHitTarget.standard),
            ) {
                Text(
                    text = "停止",
                    style = XiaoDType.meta,
                    color = palette.danger,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}
