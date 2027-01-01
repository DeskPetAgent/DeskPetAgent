package com.xiaod.agent.ui.sheets

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.xiaod.agent.core.cua.CuaVisionCaptureChannel
import com.xiaod.agent.core.cua.ExecutionMode
import com.xiaod.agent.ui.CuaPhoneControlUiState
import com.xiaod.agent.ui.VisionStreamUiPolicy
import com.xiaod.agent.ui.theme.LocalXiaoDPalette
import com.xiaod.agent.ui.theme.XiaoDHitTarget
import com.xiaod.agent.ui.theme.XiaoDRadius
import com.xiaod.agent.ui.theme.XiaoDType

/**
 * Step 3.2「手机操控」抽屉面板（极简黑白灰，遵循 UI V2.1）。
 *
 * 默认模式强制 [ExecutionMode.DRY_RUN]；切入 LIVE 必须由用户显式操作并展示醒目警示文案。
 * 快照摘要只展示脱敏后的结构信息，严禁回显原始敏感文字。
 */
@Composable
fun PhoneControlDrawerContent(
    state: CuaPhoneControlUiState,
    onClose: () -> Unit,
    onBack: (() -> Unit)? = null,
    onOpenAccessibilitySettings: () -> Unit = {},
    onOpenAppInfoSettings: () -> Unit = {},
    onSetMode: (ExecutionMode) -> Unit = {},
    onEmergencyStop: () -> Unit = {},
    onObservePage: () -> Unit = {},
    onEastmoneyRead: () -> Unit = {},
    onRefreshAppIndex: () -> Unit = {},
    onChangeCuaVisionChannel: (CuaVisionCaptureChannel) -> Unit = {},
    onRequestStreamAuthorization: () -> Unit = {},
    onStopStream: () -> Unit = {},
) {
    val palette = LocalXiaoDPalette.current
    val isLive = state.mode == ExecutionMode.LIVE

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding(),
    ) {
        DrawerHeaderBar(
            title = "手机操控",
            subtitle = state.statusLabel,
            onBack = onBack,
            onDone = onClose,
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // ① 无障碍服务状态 + 跳转入口
            SectionTitle("无障碍服务")
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(XiaoDRadius.code),
                color = palette.surfaceSoft,
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
            ) {
                Text(
                    text = state.statusLabel,
                    style = XiaoDType.meta,
                    color = palette.textSecondary,
                    modifier = Modifier.padding(14.dp),
                )
            }
            TextButton(
                onClick = onOpenAccessibilitySettings,
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = XiaoDHitTarget.standard),
            ) {
                Text("打开无障碍设置", style = XiaoDType.button, color = palette.textPrimary)
            }
            Text(
                text = "小米 HyperOS 侧载安装首次开启若开关置灰：请先点「打开应用信息」→ 右上角 ⋮ → 允许受限设置 → 返回无障碍列表开启「小 D」。",
                style = XiaoDType.helper,
                color = palette.textMuted,
            )
            TextButton(
                onClick = onOpenAppInfoSettings,
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = XiaoDHitTarget.standard),
            ) {
                Text("打开应用信息", style = XiaoDType.button, color = palette.textPrimary)
            }

            // ①b 跨机型本机应用索引与「获取应用列表」权限引导
            SectionTitle("本机应用索引")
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
                    Text(
                        text = state.appIndexLabel,
                        style = XiaoDType.helper,
                        color = palette.textPrimary,
                    )
                    if (state.showAppIndexPermissionHint) {
                        Text(
                            text = state.appIndexPermissionHint,
                            style = XiaoDType.meta,
                            color = palette.textSecondary,
                        )
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(
                    onClick = onRefreshAppIndex,
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = XiaoDHitTarget.standard),
                ) {
                    Text("刷新应用索引", style = XiaoDType.button, color = palette.textPrimary)
                }
                if (state.showAppIndexPermissionHint) {
                    TextButton(
                        onClick = onOpenAppInfoSettings,
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = XiaoDHitTarget.standard),
                    ) {
                        Text("去权限管理", style = XiaoDType.button, color = palette.textPrimary)
                    }
                }
            }

            // ② 干跑 / 实操 分段胶囊切换（UI-P1-5：运行中锁定切换，无障碍未连接禁入实操）
            SectionTitle("执行模式")
            val dryRunEnabled = state.canSwitchMode
            val liveEnabled = state.canSwitchMode && (isLive || state.canEnterLive)
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(XiaoDRadius.pill),
                color = palette.surfaceSoft,
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Surface(
                        onClick = { onSetMode(ExecutionMode.DRY_RUN) },
                        enabled = dryRunEnabled,
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = XiaoDHitTarget.standard),
                        shape = RoundedCornerShape(XiaoDRadius.pill),
                        color = if (!isLive) palette.actionPrimary else Color.Transparent,
                        tonalElevation = 0.dp,
                        shadowElevation = 0.dp,
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (!isLive) "干跑预览（当前）" else "干跑预览",
                                style = XiaoDType.button,
                                color = when {
                                    !isLive -> palette.onActionPrimary
                                    dryRunEnabled -> palette.textSecondary
                                    else -> palette.textMuted
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Surface(
                        onClick = { onSetMode(ExecutionMode.LIVE) },
                        enabled = liveEnabled,
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = XiaoDHitTarget.standard),
                        shape = RoundedCornerShape(XiaoDRadius.pill),
                        color = if (isLive) palette.actionPrimary else Color.Transparent,
                        tonalElevation = 0.dp,
                        shadowElevation = 0.dp,
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (isLive) "实操（当前）" else "实操",
                                style = XiaoDType.button,
                                color = when {
                                    isLive -> palette.onActionPrimary
                                    liveEnabled -> palette.textSecondary
                                    else -> palette.textMuted
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            if (state.running) {
                Text(
                    text = "手机操控执行中，请先点击下方「停止当前操控」后再切换模式。",
                    style = XiaoDType.meta,
                    color = palette.warning,
                )
            } else if (!isLive && !state.canEnterLive) {
                Text(
                    text = "无障碍服务尚未开启或连接，请先开启无障碍权限后再切入实操模式。",
                    style = XiaoDType.meta,
                    color = palette.textMuted,
                )
            }
            if (isLive) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(XiaoDRadius.code),
                    color = palette.surfaceSoft,
                    border = BorderStroke(1.dp, palette.border),
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    Text(
                        text = "仅只读观察与页内滚动/返回自动执行；跨 App、文字输入与外部点击均弹手动确认卡；资金结账、凭据输入及身份核验界面立即停机交还。",
                        style = XiaoDType.helper,
                        color = palette.textPrimary,
                        modifier = Modifier.padding(14.dp),
                    )
                }
            }

            // ②b 画面采集通道最小增量（与设置页同源持久化偏好，高速流授权/停止一键直达）
            SectionTitle("画面采集通道")
            Text(
                text = "说明：高速流仅在本机比对画面变化（200ms 变化检测）、不上传整屏；发给模型的图仍是脱敏后的目标窗口核验截图（干跑开视觉也会外发）。拒绝或停止共享（含通知栏停止按钮）将暂停一切截图外发。",
                style = XiaoDType.meta,
                color = palette.textSecondary,
                modifier = Modifier.padding(bottom = 4.dp),
            )
            VisionOptionSegmentedRow(
                options = listOf(
                    CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW.name to "无障碍窗口（350ms · 免授权窗）",
                    CuaVisionCaptureChannel.MEDIA_PROJECTION_STREAM.name to "高速画面流（200ms · 需系统录屏授权）",
                ),
                selectedKey = state.visionCaptureChannel.name,
                enabled = state.visionEnabled,
                onSelect = { key ->
                    runCatching { CuaVisionCaptureChannel.valueOf(key) }.getOrNull()
                        ?.let(onChangeCuaVisionChannel)
                },
            )
            if (VisionStreamUiPolicy.shouldShowCard(
                    state.visionCaptureChannel,
                    sessionActive = state.streamSessionActive || state.streamRunning,
                    imageEgressBlocked = state.streamImageEgressBlocked,
                )
            ) {
                VisionStreamAuthControls(
                    streamRunning = state.streamRunning,
                    streamSessionActive = state.streamSessionActive || state.streamRunning,
                    imageEgressBlocked = state.streamImageEgressBlocked,
                    streamStatusMessage = state.streamStatusMessage,
                    authEnabled = state.visionEnabled,
                    onRequestStreamAuthorization = onRequestStreamAuthorization,
                    onStopStream = onStopStream,
                    onRecoverWindowVision = { onChangeCuaVisionChannel(CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW) },
                )
            }

            // ③ 最近一次脱敏快照摘要
            SectionTitle("最近一次脱敏快照")
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(XiaoDRadius.code),
                color = palette.surfaceSoft,
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
            ) {
                Text(
                    text = state.lastSnapshotSummary.ifBlank { "尚无采样" },
                    style = XiaoDType.metaNumeric,
                    color = palette.textSecondary,
                    modifier = Modifier.padding(14.dp),
                )
            }

            // ④ 常用只读快捷验证入口（UI-P2-8：无障碍未连接或操控运行中置灰禁用）
            SectionTitle("只读快捷验证")
            val shortcutsEnabled = state.canRunReadOnlyShortcuts
            TextButton(
                onClick = onObservePage,
                enabled = shortcutsEnabled,
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = XiaoDHitTarget.standard),
            ) {
                Text(
                    text = "观察当前页面",
                    style = XiaoDType.button,
                    color = if (shortcutsEnabled) palette.textPrimary else palette.textMuted,
                )
            }
            TextButton(
                onClick = onEastmoneyRead,
                enabled = shortcutsEnabled,
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = XiaoDHitTarget.standard),
            ) {
                Text(
                    text = "东方财富今日盈亏只读核对",
                    style = XiaoDType.button,
                    color = if (shortcutsEnabled) palette.textPrimary else palette.textMuted,
                )
            }
            if (!shortcutsEnabled) {
                Text(
                    text = if (state.running) "操控执行中，请先停止后再发起只读快捷核对。" else "需开启并连接无障碍服务后方可使用只读快捷验证。",
                    style = XiaoDType.meta,
                    color = palette.textMuted,
                )
            }
            if (state.eastmoneyResult.isNotBlank()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(XiaoDRadius.code),
                    color = palette.surfaceSoft,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    Text(
                        text = state.eastmoneyResult,
                        style = XiaoDType.meta,
                        color = palette.textPrimary,
                        modifier = Modifier.padding(14.dp),
                    )
                }
            }
        }

        // UI-P2-8：急停按钮常驻固定于滚动区域之外，操控执行中或实操态随时一触即停，无需滚动寻找。
        HorizontalDivider(color = palette.hairline)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 12.dp),
        ) {
            Button(
                onClick = onEmergencyStop,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = XiaoDHitTarget.standard),
                shape = RoundedCornerShape(XiaoDRadius.pill),
                elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (state.showInlineStrip) palette.dangerSoft else palette.surfaceSoft,
                    contentColor = palette.danger,
                ),
            ) {
                Text(
                    text = if (state.running) "立即停止当前操控" else "停止当前操控",
                    style = XiaoDType.button,
                )
            }
        }
    }
}
