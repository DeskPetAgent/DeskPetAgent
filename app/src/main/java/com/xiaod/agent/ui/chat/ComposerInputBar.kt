package com.xiaod.agent.ui.chat

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.xiaod.agent.R
import com.xiaod.agent.core.model.TaskPhase
import com.xiaod.agent.core.model.TaskSnapshot
import com.xiaod.agent.core.voice.VoiceSnapshot
import com.xiaod.agent.core.voice.VoiceStandbyState
import com.xiaod.agent.core.voice.VoiceWaveformBuffer
import com.xiaod.agent.ui.CloseGlyph
import com.xiaod.agent.ui.DotVisualState
import com.xiaod.agent.ui.EditComposeGlyph
import com.xiaod.agent.ui.HistoryGlyph
import com.xiaod.agent.ui.MicIcon
import com.xiaod.agent.ui.PlusGlyph
import com.xiaod.agent.ui.SendArrowIcon
import com.xiaod.agent.ui.SpinnerArc
import com.xiaod.agent.ui.StopSquareIcon
import com.xiaod.agent.ui.VoiceWaveGlyph
import com.xiaod.agent.ui.XiaoDDotGlyph
import com.xiaod.agent.ui.pressScale
import com.xiaod.agent.ui.rememberPressSource
import com.xiaod.agent.ui.theme.LocalXiaoDPalette
import com.xiaod.agent.ui.theme.XiaoDHitTarget
import com.xiaod.agent.ui.theme.XiaoDMotion
import com.xiaod.agent.ui.theme.XiaoDRadius
import com.xiaod.agent.ui.theme.XiaoDType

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
