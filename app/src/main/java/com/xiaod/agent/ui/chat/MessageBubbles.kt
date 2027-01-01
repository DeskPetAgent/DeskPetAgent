package com.xiaod.agent.ui.chat

import android.content.ClipData
import android.os.Build
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.xiaod.agent.R
import com.xiaod.agent.core.model.ChatMessage
import com.xiaod.agent.core.model.ChatRole
import com.xiaod.agent.ui.CheckGlyph
import com.xiaod.agent.ui.CopyGlyph
import com.xiaod.agent.ui.MoreDotsGlyph
import com.xiaod.agent.ui.SimpleMarkdownText
import com.xiaod.agent.ui.SpeakerGlyph
import com.xiaod.agent.ui.StopSquareIcon
import com.xiaod.agent.ui.formatClock
import com.xiaod.agent.ui.pressScale
import com.xiaod.agent.ui.rememberPressSource
import com.xiaod.agent.ui.theme.LocalXiaoDPalette
import com.xiaod.agent.ui.theme.XiaoDHitTarget
import com.xiaod.agent.ui.theme.XiaoDMotion
import com.xiaod.agent.ui.theme.XiaoDRadius
import com.xiaod.agent.ui.theme.XiaoDType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
