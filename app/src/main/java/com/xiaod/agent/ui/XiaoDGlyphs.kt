package com.xiaod.agent.ui

import android.content.ClipData
import android.os.Build
import android.widget.Toast
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.xiaod.agent.core.model.TaskPhase
import com.xiaod.agent.core.model.TaskSnapshot
import com.xiaod.agent.ui.theme.LocalXiaoDPalette
import com.xiaod.agent.ui.theme.XiaoDHitTarget
import com.xiaod.agent.ui.theme.XiaoDMotion
import com.xiaod.agent.ui.theme.XiaoDPalette
import com.xiaod.agent.ui.theme.XiaoDRadius
import com.xiaod.agent.ui.theme.XiaoDSpace
import com.xiaod.agent.ui.theme.XiaoDType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private val ORDERED_LIST_REGEX = Regex("^(\\d+)\\.\\s+")
private val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT)
private val CLOCK_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
private val DATE_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.ROOT)

private fun DrawScope.u(value: Float): Float = size.minDimension * (value / 24f)

private fun DrawScope.roundStroke(width: Dp): Stroke = Stroke(
    width = width.toPx(),
    cap = StrokeCap.Round,
    join = StrokeJoin.Round,
)

/**
 * 按压缩放反馈：按下收敛至 [XiaoDMotion.pressScale]，松手由弹簧弹回。
 *
 * - 视觉：0.96 在 48dp 热区上肉眼可辨；弹簧带回弹，松手有「弹回」手感而非匀速复位。
 * - 触觉：按下瞬间给一次轻触感（SegmentTick），补齐「点了有反应」的闭环；
 *   需要更强反馈的关键操作（长按、确认/拒绝）由调用方自行用 LongPress / Confirm / Reject。
 */
@Composable
fun Modifier.pressScale(
    interactionSource: MutableInteractionSource,
    enabled: Boolean = true,
    haptic: Boolean = true,
): Modifier {
    val pressed by interactionSource.collectIsPressedAsState()
    val haptics = LocalHapticFeedback.current
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) XiaoDMotion.pressScale else 1f,
        animationSpec = XiaoDMotion.press,
        label = "pressScale",
    )
    LaunchedEffect(pressed, enabled, haptic) {
        if (pressed && enabled && haptic) {
            haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
        }
    }
    return this.graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

/** 记住一个供 [pressScale] 使用的交互源。 */
@Composable
fun rememberPressSource(): MutableInteractionSource = remember { MutableInteractionSource() }

/** Dots 伴侣图标动态状态（基于方案 D 灵动微倾滴轮廓，闲置零无限动画）。 */
enum class DotVisualState {
    IDLE,
    RUNNING,
    PAUSED,
    APPROVAL_PENDING,
}

private fun DrawScope.buildTiltedDropPath(): Path = Path().apply {
    // 方案 D · 灵动微倾滴（24×24 逻辑坐标）
    moveTo(u(14.3f), u(3.4f))
    cubicTo(u(14.9f), u(3.4f), u(15.3f), u(4.0f), u(15.0f), u(4.9f))
    cubicTo(u(14.5f), u(6.1f), u(15.2f), u(7.4f), u(16.4f), u(8.9f))
    cubicTo(u(17.8f), u(10.6f), u(18.6f), u(12.3f), u(18.6f), u(14.1f))
    cubicTo(u(18.6f), u(18.0f), u(15.7f), u(20.8f), u(11.8f), u(20.8f))
    cubicTo(u(7.9f), u(20.8f), u(5.2f), u(18.0f), u(5.2f), u(14.1f))
    cubicTo(u(5.2f), u(9.8f), u(9.0f), u(5.6f), u(13.2f), u(3.7f))
    cubicTo(u(13.6f), u(3.5f), u(14.0f), u(3.4f), u(14.3f), u(3.4f))
    close()
}

/**
 * 方案 D 纯线条「小 D」品牌徽标（Canvas 矢量，彻底取代旧 3D 位图，自动适配浅/深色主题）。
 * 桌面级极简无眼轮廓 + 单道微弧高光线。
 */
@Composable
fun DewdropAvatarBadge(
    size: Dp,
    modifier: Modifier = Modifier,
    tint: Color = LocalXiaoDPalette.current.textPrimary,
) {
    val palette = LocalXiaoDPalette.current
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(palette.surfaceSoft),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(size * 0.72f)) {
            val stroke = roundStroke((size.value * 0.068f).coerceIn(1.5f, 2.4f).dp)
            drawPath(buildTiltedDropPath(), color = tint, style = stroke)
            val glint = Path().apply {
                moveTo(u(8.6f), u(13.9f))
                cubicTo(u(8.6f), u(15.6f), u(9.8f), u(16.8f), u(11.4f), u(17.0f))
            }
            drawPath(
                glint,
                color = tint,
                style = roundStroke((size.value * 0.055f).coerceIn(1.2f, 2.0f).dp),
            )
        }
    }
}

/**
 * 方案 D 纯线条「小 D Dot」伴侣原型（底栏中间图标 + Dots 主页形象）。
 * 直接基于灵动微倾滴轮廓，用极简眼神线条区分 静息 / 巡检中 / 已暂停 / 待审批。
 */
@Composable
fun XiaoDDotGlyph(
    modifier: Modifier = Modifier,
    state: DotVisualState = DotVisualState.IDLE,
    tint: Color = LocalXiaoDPalette.current.textPrimary,
    badgeColor: Color = LocalXiaoDPalette.current.warning,
    size: Dp = 22.dp,
    strokeWidth: Dp = 1.8.dp,
) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = roundStroke(strokeWidth)
        drawPath(buildTiltedDropPath(), color = tint, style = stroke)

        val eyeStroke = strokeWidth.toPx()
        val eyeY = 14.1f
        val leftX = 9.7f
        val rightX = 13.9f
        when (state) {
            DotVisualState.IDLE, DotVisualState.APPROVAL_PENDING -> {
                drawLine(tint, Offset(u(leftX), u(eyeY - 1.1f)), Offset(u(leftX), u(eyeY + 1.0f)), eyeStroke, StrokeCap.Round)
                drawLine(tint, Offset(u(rightX), u(eyeY - 1.1f)), Offset(u(rightX), u(eyeY + 1.0f)), eyeStroke, StrokeCap.Round)
            }

            DotVisualState.RUNNING -> {
                val leftArc = Path().apply {
                    moveTo(u(leftX - 1.0f), u(eyeY + 0.5f))
                    quadraticTo(u(leftX), u(eyeY - 1.3f), u(leftX + 1.0f), u(eyeY + 0.5f))
                }
                val rightArc = Path().apply {
                    moveTo(u(rightX - 1.0f), u(eyeY + 0.5f))
                    quadraticTo(u(rightX), u(eyeY - 1.3f), u(rightX + 1.0f), u(eyeY + 0.5f))
                }
                drawPath(leftArc, tint, style = roundStroke((strokeWidth.value * 0.96f).dp))
                drawPath(rightArc, tint, style = roundStroke((strokeWidth.value * 0.96f).dp))
            }

            DotVisualState.PAUSED -> {
                drawLine(tint, Offset(u(leftX - 1.0f), u(eyeY)), Offset(u(leftX + 1.0f), u(eyeY)), eyeStroke, StrokeCap.Round)
                drawLine(tint, Offset(u(rightX - 1.0f), u(eyeY)), Offset(u(rightX + 1.0f), u(eyeY)), eyeStroke, StrokeCap.Round)
            }
        }

        if (state == DotVisualState.APPROVAL_PENDING) {
            drawCircle(
                color = badgeColor,
                radius = u(2.3f),
                center = Offset(u(19.2f), u(5.4f)),
            )
        }
    }
}

/**
 * 单色文字扫光（借鉴 ShimmeringText：textSecondary → textPrimary → textSecondary，1400ms 周期）。
 * 仅在 active == true 且未开启系统减少动效时启动动画，静息态与无障碍减动效下零动画。
 */
@Composable
fun ShimmeringMonoText(
    text: String,
    active: Boolean,
    style: TextStyle,
    modifier: Modifier = Modifier,
    maxLines: Int = 2,
) {
    val palette = LocalXiaoDPalette.current
    val shouldAnimate = active && !XiaoDMotion.isReducedMotionEnabled()
    if (!shouldAnimate) {
        Text(
            text = text,
            style = style,
            color = palette.textPrimary,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier,
        )
        return
    }
    val fallbackWidthPx = with(LocalDensity.current) { 200.dp.toPx() }
    var textWidthPx by remember { mutableFloatStateOf(0f) }
    val widthPx = if (textWidthPx > 0f) textWidthPx else fallbackWidthPx
    val transition = rememberInfiniteTransition(label = "monoShimmer")
    val phase by transition.animateFloat(
        initialValue = -0.35f,
        targetValue = 1.35f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1400, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "shimmerPhase",
    )
    val brush = Brush.linearGradient(
        colors = listOf(
            palette.textSecondary,
            palette.textPrimary,
            palette.textSecondary,
        ),
        start = Offset(x = (phase - 0.3f) * widthPx, y = 0f),
        end = Offset(x = (phase + 0.3f) * widthPx, y = 0f),
    )
    Text(
        text = text,
        style = style.copy(brush = brush),
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.onSizeChanged { textWidthPx = it.width.toFloat() },
    )
}

private sealed interface MarkdownBlock {
    data class Heading(val level: Int, val text: String) : MarkdownBlock
    data class CodeBlock(val language: String, val code: String) : MarkdownBlock
    data class BlockQuote(val text: String) : MarkdownBlock
    data class OrderedItem(val number: String, val text: String) : MarkdownBlock
    data class UnorderedItem(val text: String) : MarkdownBlock
    data class Paragraph(val text: String) : MarkdownBlock
    data object Divider : MarkdownBlock
}

private fun parseMarkdownBlocks(text: String): List<MarkdownBlock> {
    val lines = text.trimEnd().lines()
    val blocks = mutableListOf<MarkdownBlock>()
    var i = 0
    while (i < lines.size) {
        val rawLine = lines[i]
        val trimmed = rawLine.trimStart()

        if (trimmed.isBlank()) {
            i++
            continue
        }

        // 围栏代码块
        if (trimmed.startsWith("```")) {
            val lang = trimmed.removePrefix("```").trim()
            val codeLines = mutableListOf<String>()
            i++
            while (i < lines.size && !lines[i].trimStart().startsWith("```")) {
                codeLines.add(lines[i])
                i++
            }
            if (i < lines.size) i++ // 跳过收尾围栏
            blocks.add(MarkdownBlock.CodeBlock(language = lang, code = codeLines.joinToString("\n")))
            continue
        }

        // 分隔线
        if (trimmed == "---" || trimmed == "***" || trimmed == "___") {
            blocks.add(MarkdownBlock.Divider)
            i++
            continue
        }

        // 标题分级
        val headingLevel = when {
            trimmed.startsWith("### ") -> 3
            trimmed.startsWith("## ") -> 2
            trimmed.startsWith("# ") -> 1
            else -> 0
        }
        if (headingLevel > 0) {
            val content = when (headingLevel) {
                3 -> trimmed.removePrefix("### ")
                2 -> trimmed.removePrefix("## ")
                else -> trimmed.removePrefix("# ")
            }
            blocks.add(MarkdownBlock.Heading(headingLevel, content))
            i++
            continue
        }

        // 引用块：合并相邻引用行
        if (trimmed.startsWith("> ")) {
            val quoteLines = mutableListOf<String>()
            while (i < lines.size && lines[i].trimStart().startsWith("> ")) {
                quoteLines.add(lines[i].trimStart().removePrefix("> "))
                i++
            }
            blocks.add(MarkdownBlock.BlockQuote(quoteLines.joinToString("\n")))
            continue
        }

        // 有序列表
        val orderedMatch = ORDERED_LIST_REGEX.find(trimmed)
        if (orderedMatch != null) {
            blocks.add(
                MarkdownBlock.OrderedItem(
                    number = orderedMatch.groupValues[1],
                    text = trimmed.substring(orderedMatch.value.length),
                ),
            )
            i++
            continue
        }

        // 无序列表
        if (trimmed.startsWith("- ") || trimmed.startsWith("* ")) {
            blocks.add(MarkdownBlock.UnorderedItem(trimmed.drop(2)))
            i++
            continue
        }

        // 普通段落：合并相邻普通行，不再对每个原始换行机械叠加 Spacer
        val paraLines = mutableListOf<String>()
        while (i < lines.size) {
            val nextRaw = lines[i]
            val nextTrim = nextRaw.trimStart()
            val isBlockBoundary = nextTrim.isBlank() ||
                nextTrim.startsWith("```") ||
                nextTrim == "---" || nextTrim == "***" || nextTrim == "___" ||
                nextTrim.startsWith("# ") || nextTrim.startsWith("## ") || nextTrim.startsWith("### ") ||
                nextTrim.startsWith("> ") ||
                nextTrim.startsWith("- ") || nextTrim.startsWith("* ") ||
                ORDERED_LIST_REGEX.containsMatchIn(nextTrim)
            if (isBlockBoundary) break
            paraLines.add(nextRaw)
            i++
        }
        if (paraLines.isNotEmpty()) {
            blocks.add(MarkdownBlock.Paragraph(paraLines.joinToString("\n")))
        }
    }
    return blocks
}

/**
 * UI V2.0 Markdown 阅读渲染：
 * - 按段落合并普通行，标题前 20dp、标题后 8dp、段落间 12dp
 * - 有序序号与无序圆点使用正文色，引用竖线为中性灰 2dp
 * - 代码块使用单层 surfaceSoft、14dp 圆角，顶部含语言名与独立复制按钮，各自持有横向滚动状态
 */
@Composable
fun SimpleMarkdownText(
    text: String,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
) {
    val palette = LocalXiaoDPalette.current
    val blocks = remember(text) { parseMarkdownBlocks(text) }

    Column(modifier = modifier) {
        blocks.forEachIndexed { idx, block ->
            val prev = blocks.getOrNull(idx - 1)
            if (prev != null) {
                val gap = when {
                    block is MarkdownBlock.Heading -> XiaoDSpace.beforeHeadingGap
                    prev is MarkdownBlock.Heading -> XiaoDSpace.afterHeadingGap
                    (prev is MarkdownBlock.OrderedItem || prev is MarkdownBlock.UnorderedItem) &&
                        (block is MarkdownBlock.OrderedItem || block is MarkdownBlock.UnorderedItem) -> 6.dp
                    else -> XiaoDSpace.paragraphGap
                }
                Spacer(modifier = Modifier.height(gap))
            }

            when (block) {
                is MarkdownBlock.Heading -> {
                    val headingStyle = when (block.level) {
                        1 -> XiaoDType.markdownH1
                        2 -> XiaoDType.markdownH2
                        else -> XiaoDType.markdownH3
                    }
                    Text(
                        text = parseInlineMarkdown(block.text, palette.surfaceSoft),
                        style = headingStyle,
                        color = color,
                    )
                }

                is MarkdownBlock.CodeBlock -> {
                    key("code_${idx}_${block.code.hashCode()}") {
                        MarkdownCodeBlock(
                            language = block.language,
                            code = block.code,
                            textColor = color,
                        )
                    }
                }

                is MarkdownBlock.Divider -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(palette.hairline),
                    )
                }

                is MarkdownBlock.BlockQuote -> {
                    val barColor = palette.border
                    Text(
                        text = parseInlineMarkdown(block.text, palette.surfaceSoft),
                        style = style,
                        color = palette.textSecondary,
                        modifier = Modifier
                            .fillMaxWidth()
                            .drawBehind {
                                val barW = 2.dp.toPx()
                                drawRoundRect(
                                    color = barColor,
                                    topLeft = Offset(0f, 3.dp.toPx()),
                                    size = Size(barW, (size.height - 6.dp.toPx()).coerceAtLeast(barW)),
                                    cornerRadius = CornerRadius(barW / 2f, barW / 2f),
                                )
                            }
                            .padding(start = 14.dp),
                    )
                }

                is MarkdownBlock.OrderedItem -> {
                    Row(verticalAlignment = Alignment.Top) {
                        Text(
                            text = "${block.number}.",
                            style = style.copy(fontFeatureSettings = "tnum"),
                            color = color,
                            maxLines = 1,
                            modifier = Modifier
                                .widthIn(min = 24.dp)
                                .padding(end = 6.dp),
                        )
                        Text(
                            text = parseInlineMarkdown(block.text, palette.surfaceSoft),
                            style = style,
                            color = color,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                is MarkdownBlock.UnorderedItem -> {
                    Row(verticalAlignment = Alignment.Top) {
                        Text(
                            text = "•",
                            style = style,
                            color = color,
                            modifier = Modifier.padding(end = 10.dp),
                        )
                        Text(
                            text = parseInlineMarkdown(block.text, palette.surfaceSoft),
                            style = style,
                            color = color,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                is MarkdownBlock.Paragraph -> {
                    Text(
                        text = parseInlineMarkdown(block.text, palette.surfaceSoft),
                        style = style,
                        color = color,
                    )
                }
            }
        }
    }
}

@Composable
private fun MarkdownCodeBlock(
    language: String,
    code: String,
    textColor: Color,
) {
    val palette = LocalXiaoDPalette.current
    val codeScrollState = rememberScrollState()
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var copied by remember { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1800)
            copied = false
        }
    }

    Surface(
        shape = RoundedCornerShape(XiaoDRadius.code),
        color = palette.surfaceSoft,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            DisableSelection {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 14.dp, end = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = language.ifBlank { "代码" },
                        style = XiaoDType.meta,
                        color = palette.textMuted,
                        maxLines = 1,
                    )
                    val copyPress = rememberPressSource()
                    Row(
                        modifier = Modifier
                            .defaultMinSize(minWidth = XiaoDHitTarget.standard, minHeight = XiaoDHitTarget.standard)
                            .clip(RoundedCornerShape(XiaoDRadius.xs))
                            .clickable(
                                interactionSource = copyPress,
                                indication = null,
                                role = Role.Button,
                            ) {
                                scope.launch {
                                    runCatching {
                                        clipboard.setClipEntry(
                                            ClipEntry(ClipData.newPlainText("code", code)),
                                        )
                                    }.onSuccess {
                                        copied = true
                                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                                            Toast.makeText(context, "已复制代码", Toast.LENGTH_SHORT).show()
                                        }
                                    }.onFailure {
                                        Toast.makeText(context, "复制失败", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                            .pressScale(copyPress)
                            .padding(horizontal = 8.dp)
                            .semantics(mergeDescendants = true) {
                                contentDescription = if (copied) "已复制代码" else "复制代码"
                            },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        if (copied) {
                            CheckGlyph(tint = palette.textSecondary, size = 15.dp)
                        } else {
                            CopyGlyph(tint = palette.textSecondary, size = 15.dp)
                        }
                        Text(
                            text = if (copied) "已复制" else "复制",
                            style = XiaoDType.meta,
                            color = palette.textSecondary,
                            maxLines = 1,
                        )
                    }
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(palette.hairline),
            )
            Text(
                text = code,
                style = XiaoDType.codeBlock,
                color = textColor,
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(codeScrollState)
                    .padding(14.dp),
            )
        }
    }
}

private fun parseInlineMarkdown(line: String, codeBg: Color): AnnotatedString = buildAnnotatedString {
    var i = 0
    while (i < line.length) {
        when {
            line.startsWith("**", i) -> {
                val close = line.indexOf("**", i + 2)
                if (close > i + 2) {
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                        append(line.substring(i + 2, close))
                    }
                    i = close + 2
                } else {
                    append("**")
                    i += 2
                }
            }

            line[i] == '`' -> {
                val close = line.indexOf('`', i + 1)
                if (close > i + 1) {
                    withStyle(
                        SpanStyle(
                            fontFamily = FontFamily.Monospace,
                            background = codeBg,
                        ),
                    ) {
                        append(line.substring(i + 1, close))
                    }
                    i = close + 1
                } else {
                    append('`')
                    i += 1
                }
            }

            else -> {
                append(line[i])
                i += 1
            }
        }
    }
}

// ============================================================================
// 统一 24×24 逻辑坐标 Canvas 图标族（Round Cap / Round Join，统一线宽层级）
// - 顶栏导航 / 新建：22dp / 1.8dp
// - 麦克风 / 工具入口：20~21dp / 1.7dp
// - 复制 / 更多 / 警告：18dp / 1.6dp
// - 辅助箭头 / 锁 / 步骤：16dp / 1.5dp
// - 发送箭头：20dp / 2.0dp
// ============================================================================

/** 双横线菜单图标（22dp / 1.8dp）。 */
@Composable
fun SidebarMenuGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 22.dp) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = 1.8.dp.toPx()
        drawLine(
            color = tint,
            start = Offset(u(3.5f), u(8.5f)),
            end = Offset(u(20.5f), u(8.5f)),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = tint,
            start = Offset(u(3.5f), u(15.5f)),
            end = Offset(u(15.5f), u(15.5f)),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
    }
}

/** 编辑新建对话图标（22dp / 1.8dp）。 */
@Composable
fun EditComposeGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 22.dp) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = roundStroke(1.8.dp)
        val boxPath = Path().apply {
            moveTo(u(11f), u(4.5f))
            lineTo(u(6.5f), u(4.5f))
            quadraticTo(u(4f), u(4.5f), u(4f), u(7f))
            lineTo(u(4f), u(17.5f))
            quadraticTo(u(4f), u(20f), u(6.5f), u(20f))
            lineTo(u(17f), u(20f))
            quadraticTo(u(19.5f), u(20f), u(19.5f), u(17.5f))
            lineTo(u(19.5f), u(13f))
        }
        drawPath(boxPath, tint, style = stroke)
        val penPath = Path().apply {
            moveTo(u(16.8f), u(4.2f))
            lineTo(u(19.8f), u(7.2f))
            lineTo(u(12.2f), u(14.8f))
            lineTo(u(9f), u(15f))
            lineTo(u(9.2f), u(11.8f))
            close()
        }
        drawPath(penPath, tint, style = stroke)
    }
}

/** 搜索放大镜（20dp / 1.7dp）。 */
@Composable
fun SearchMagnifierGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 20.dp) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = roundStroke(1.7.dp)
        drawCircle(
            color = tint,
            radius = u(6.2f),
            center = Offset(u(10.5f), u(10.5f)),
            style = stroke,
        )
        drawLine(
            color = tint,
            start = Offset(u(15.2f), u(15.2f)),
            end = Offset(u(20f), u(20f)),
            strokeWidth = 1.7.dp.toPx(),
            cap = StrokeCap.Round,
        )
    }
}

/** 麦克风线性图标（21dp / 1.7dp）。 */
@Composable
fun MicIcon(tint: Color, modifier: Modifier = Modifier, size: Dp = 21.dp) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = roundStroke(1.7.dp)
        drawRoundRect(
            color = tint,
            topLeft = Offset(u(8.5f), u(3f)),
            size = Size(u(7f), u(11f)),
            cornerRadius = CornerRadius(u(3.5f), u(3.5f)),
            style = stroke,
        )
        drawArc(
            color = tint,
            startAngle = 15f,
            sweepAngle = 150f,
            useCenter = false,
            topLeft = Offset(u(5.2f), u(7.5f)),
            size = Size(u(13.6f), u(10f)),
            style = stroke,
        )
        drawLine(
            color = tint,
            start = Offset(u(12f), u(17.6f)),
            end = Offset(u(12f), u(21f)),
            strokeWidth = 1.7.dp.toPx(),
            cap = StrokeCap.Round,
        )
    }
}

/** 发送向上箭头（20dp / 2.0dp）。 */
@Composable
fun SendArrowIcon(tint: Color, modifier: Modifier = Modifier, size: Dp = 20.dp) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = roundStroke(2.0.dp)
        drawLine(
            color = tint,
            start = Offset(u(12f), u(18.5f)),
            end = Offset(u(12f), u(5.5f)),
            strokeWidth = 2.0.dp.toPx(),
            cap = StrokeCap.Round,
        )
        val head = Path().apply {
            moveTo(u(6.5f), u(11f))
            lineTo(u(12f), u(5.5f))
            lineTo(u(17.5f), u(11f))
        }
        drawPath(head, tint, style = stroke)
    }
}

/** 停止实心圆角方块（13dp）。 */
@Composable
fun StopSquareIcon(tint: Color, modifier: Modifier = Modifier, size: Dp = 13.dp) {
    Canvas(modifier = modifier.size(size)) {
        drawRoundRect(
            color = tint,
            topLeft = Offset(u(2f), u(2f)),
            size = Size(u(20f), u(20f)),
            cornerRadius = CornerRadius(u(4.5f), u(4.5f)),
        )
    }
}

/** 时钟 / 轨迹（20dp / 1.7dp）。 */
@Composable
fun HistoryGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 20.dp) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = roundStroke(1.7.dp)
        drawCircle(
            color = tint,
            radius = u(8.5f),
            center = Offset(u(12f), u(12f)),
            style = stroke,
        )
        val hand = Path().apply {
            moveTo(u(12f), u(7.2f))
            lineTo(u(12f), u(12f))
            lineTo(u(15.6f), u(14f))
        }
        drawPath(hand, tint, style = stroke)
    }
}

/** 柱状图 / 缓存与用量（20dp / 1.7dp）。 */
@Composable
fun ChartGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 20.dp) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = 1.7.dp.toPx()
        drawLine(tint, Offset(u(6f), u(19f)), Offset(u(6f), u(12.5f)), stroke, StrokeCap.Round)
        drawLine(tint, Offset(u(12f), u(19f)), Offset(u(12f), u(5.5f)), stroke, StrokeCap.Round)
        drawLine(tint, Offset(u(18f), u(19f)), Offset(u(18f), u(10f)), stroke, StrokeCap.Round)
    }
}

/** 烧瓶 / 实验室（20dp / 1.7dp）。 */
@Composable
fun FlaskGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 20.dp) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = roundStroke(1.7.dp)
        val path = Path().apply {
            moveTo(u(9.5f), u(4f))
            lineTo(u(9.5f), u(10f))
            lineTo(u(5f), u(18.5f))
            quadraticTo(u(4.4f), u(19.8f), u(5.8f), u(19.8f))
            lineTo(u(18.2f), u(19.8f))
            quadraticTo(u(19.6f), u(19.8f), u(19f), u(18.5f))
            lineTo(u(14.5f), u(10f))
            lineTo(u(14.5f), u(4f))
        }
        drawPath(path, tint, style = stroke)
        drawLine(tint, Offset(u(8f), u(4f)), Offset(u(16f), u(4f)), 1.7.dp.toPx(), StrokeCap.Round)
    }
}

/** 手机轮廓 / 手机操控预留入口（20dp / 1.7dp）。 */
@Composable
fun PhoneControlGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 20.dp) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = roundStroke(1.7.dp)
        drawRoundRect(
            color = tint,
            topLeft = Offset(u(6.5f), u(3f)),
            size = Size(u(11f), u(18f)),
            cornerRadius = CornerRadius(u(2.6f), u(2.6f)),
            style = stroke,
        )
        drawLine(
            color = tint,
            start = Offset(u(10.5f), u(17.8f)),
            end = Offset(u(13.5f), u(17.8f)),
            strokeWidth = 1.7.dp.toPx(),
            cap = StrokeCap.Round,
        )
    }
}

/** 8 齿设置齿轮（20dp / 1.7dp）。 */
@Composable
fun SettingsGearIcon(tint: Color, modifier: Modifier = Modifier, size: Dp = 20.dp) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = roundStroke(1.7.dp)
        val c = Offset(u(12f), u(12f))
        val innerR = u(3.2f)
        val outerR = u(9.2f)
        val rootR = u(7.2f)
        val teeth = 8
        val path = Path()
        val step = (2.0 * PI / teeth).toFloat()
        for (i in 0 until teeth) {
            val a0 = i * step
            val a1 = a0 + step * 0.22f
            val a2 = a0 + step * 0.50f
            val a3 = a0 + step * 0.72f
            val p0 = Offset(c.x + rootR * cos(a0), c.y + rootR * sin(a0))
            val p1 = Offset(c.x + outerR * cos(a1), c.y + outerR * sin(a1))
            val p2 = Offset(c.x + outerR * cos(a2), c.y + outerR * sin(a2))
            val p3 = Offset(c.x + rootR * cos(a3), c.y + rootR * sin(a3))
            if (i == 0) path.moveTo(p0.x, p0.y) else path.lineTo(p0.x, p0.y)
            path.lineTo(p1.x, p1.y)
            path.lineTo(p2.x, p2.y)
            path.lineTo(p3.x, p3.y)
        }
        path.close()
        drawPath(path, tint, style = roundStroke(1.5.dp))
        drawCircle(tint, innerR, c, style = stroke)
    }
}

/** 欢迎页建议图标：待办清单（20dp / 1.7dp）。 */
@Composable
fun ListTodoGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 20.dp) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = 1.7.dp.toPx()
        drawLine(tint, Offset(u(9f), u(7f)), Offset(u(20f), u(7f)), stroke, StrokeCap.Round)
        drawLine(tint, Offset(u(9f), u(12f)), Offset(u(20f), u(12f)), stroke, StrokeCap.Round)
        drawLine(tint, Offset(u(9f), u(17f)), Offset(u(17f), u(17f)), stroke, StrokeCap.Round)
        drawCircle(tint, u(1.2f), Offset(u(5f), u(7f)))
        drawCircle(tint, u(1.2f), Offset(u(5f), u(12f)))
        drawCircle(tint, u(1.2f), Offset(u(5f), u(17f)))
    }
}

/** 欢迎页建议图标：消息气泡（20dp / 1.7dp）。 */
@Composable
fun MessageBubbleGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 20.dp) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = roundStroke(1.7.dp)
        val path = Path().apply {
            moveTo(u(5.5f), u(4.5f))
            lineTo(u(18.5f), u(4.5f))
            quadraticTo(u(20.5f), u(4.5f), u(20.5f), u(6.5f))
            lineTo(u(20.5f), u(15f))
            quadraticTo(u(20.5f), u(17f), u(18.5f), u(17f))
            lineTo(u(9.5f), u(17f))
            lineTo(u(5f), u(20f))
            lineTo(u(5f), u(17f))
            lineTo(u(5.5f), u(17f))
            quadraticTo(u(3.5f), u(17f), u(3.5f), u(15f))
            lineTo(u(3.5f), u(6.5f))
            quadraticTo(u(3.5f), u(4.5f), u(5.5f), u(4.5f))
            close()
        }
        drawPath(path, tint, style = stroke)
    }
}

/** 欢迎页建议图标：轻对话（20dp / 1.7dp）。 */
@Composable
fun ChatSparkGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 20.dp) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = roundStroke(1.7.dp)
        val path = Path().apply {
            moveTo(u(12f), u(3.5f))
            quadraticTo(u(12.5f), u(11.5f), u(20.5f), u(12f))
            quadraticTo(u(12.5f), u(12.5f), u(12f), u(20.5f))
            quadraticTo(u(11.5f), u(12.5f), u(3.5f), u(12f))
            quadraticTo(u(11.5f), u(11.5f), u(12f), u(3.5f))
            close()
        }
        drawPath(path, tint, style = stroke)
    }
}

/** 复制图标（18dp / 1.6dp）。 */
@Composable
fun CopyGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 18.dp) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = roundStroke(1.6.dp)
        drawRoundRect(
            color = tint,
            topLeft = Offset(u(9f), u(9f)),
            size = Size(u(11f), u(11f)),
            cornerRadius = CornerRadius(u(2.2f), u(2.2f)),
            style = stroke,
        )
        val backPath = Path().apply {
            moveTo(u(6f), u(15f))
            lineTo(u(5.5f), u(15f))
            quadraticTo(u(4f), u(15f), u(4f), u(13.5f))
            lineTo(u(4f), u(5.5f))
            quadraticTo(u(4f), u(4f), u(5.5f), u(4f))
            lineTo(u(13.5f), u(4f))
            quadraticTo(u(15f), u(4f), u(15f), u(5.5f))
            lineTo(u(15f), u(6f))
        }
        drawPath(backPath, tint, style = stroke)
    }
}

/** 更多三点图标（18dp）。 */
@Composable
fun MoreDotsGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 18.dp) {
    Canvas(modifier = modifier.size(size)) {
        val r = u(1.6f)
        drawCircle(tint, r, Offset(u(6f), u(12f)))
        drawCircle(tint, r, Offset(u(12f), u(12f)))
        drawCircle(tint, r, Offset(u(18f), u(12f)))
    }
}

/** 朗读喇叭线性图标（18dp / 1.6dp，仅在三个点菜单手动点选触发发声）。 */
@Composable
fun SpeakerGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 18.dp) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = roundStroke(1.6.dp)
        val body = Path().apply {
            moveTo(u(4.5f), u(9.5f))
            lineTo(u(8.2f), u(9.5f))
            lineTo(u(13f), u(5.8f))
            lineTo(u(13f), u(18.2f))
            lineTo(u(8.2f), u(14.5f))
            lineTo(u(4.5f), u(14.5f))
            close()
        }
        drawPath(body, tint, style = stroke)
        drawArc(
            color = tint,
            startAngle = -42f,
            sweepAngle = 84f,
            useCenter = false,
            topLeft = Offset(u(13.2f), u(8.6f)),
            size = Size(u(4.4f), u(6.8f)),
            style = stroke,
        )
        drawArc(
            color = tint,
            startAngle = -48f,
            sweepAngle = 96f,
            useCenter = false,
            topLeft = Offset(u(14.2f), u(6.2f)),
            size = Size(u(6.4f), u(11.6f)),
            style = stroke,
        )
    }
}

/** 锁形安全图标（18dp / 1.5dp，确认卡头部与提示复用）。 */
@Composable
fun LockGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 16.dp) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = roundStroke(1.5.dp)
        drawRoundRect(
            color = tint,
            topLeft = Offset(u(5f), u(11f)),
            size = Size(u(14f), u(9.5f)),
            cornerRadius = CornerRadius(u(2.4f), u(2.4f)),
            style = stroke,
        )
        drawArc(
            color = tint,
            startAngle = 180f,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = Offset(u(7.8f), u(4f)),
            size = Size(u(8.4f), u(10f)),
            style = stroke,
        )
    }
}

/** 展开 / 收起箭头（16dp / 1.5dp）。 */
@Composable
fun ChevronGlyph(
    tint: Color,
    expanded: Boolean,
    modifier: Modifier = Modifier,
    size: Dp = 16.dp,
) {
    val rotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = XiaoDMotion.state,
        label = "chevronRotation",
    )
    Canvas(modifier = modifier.size(size).graphicsLayer { rotationZ = rotation }) {
        val path = Path().apply {
            moveTo(u(6f), u(9.5f))
            lineTo(u(12f), u(15.5f))
            lineTo(u(18f), u(9.5f))
        }
        drawPath(path, tint, style = roundStroke(1.5.dp))
    }
}

/** 右向箭头（16dp / 1.5dp）。 */
@Composable
fun ArrowRightGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 16.dp) {
    Canvas(modifier = modifier.size(size)) {
        val path = Path().apply {
            moveTo(u(9.5f), u(6.5f))
            lineTo(u(15.5f), u(12f))
            lineTo(u(9.5f), u(17.5f))
        }
        drawPath(path, tint, style = roundStroke(1.5.dp))
    }
}

/** 对勾（16dp / 1.5dp）。 */
@Composable
fun CheckGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 16.dp) {
    Canvas(modifier = modifier.size(size)) {
        val path = Path().apply {
            moveTo(u(5f), u(12.5f))
            lineTo(u(10f), u(17.5f))
            lineTo(u(19f), u(7f))
        }
        drawPath(path, tint, style = roundStroke(1.5.dp))
    }
}

/** 关闭叉（16dp / 1.5dp）。 */
@Composable
fun CloseGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 16.dp) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = 1.5.dp.toPx()
        drawLine(tint, Offset(u(6.5f), u(6.5f)), Offset(u(17.5f), u(17.5f)), stroke, StrokeCap.Round)
        drawLine(tint, Offset(u(17.5f), u(6.5f)), Offset(u(6.5f), u(17.5f)), stroke, StrokeCap.Round)
    }
}

/** 左向返回箭头（20dp / 1.7dp）。 */
@Composable
fun BackGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 20.dp) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = roundStroke(1.7.dp)
        drawLine(tint, Offset(u(18.5f), u(12f)), Offset(u(5.5f), u(12f)), 1.7.dp.toPx(), StrokeCap.Round)
        val head = Path().apply {
            moveTo(u(11f), u(6.5f))
            lineTo(u(5.5f), u(12f))
            lineTo(u(11f), u(17.5f))
        }
        drawPath(head, tint, style = stroke)
    }
}

/** 向下箭头（回到底部按钮，18dp / 1.7dp）。 */
@Composable
fun ArrowDownGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 18.dp) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = roundStroke(1.7.dp)
        drawLine(tint, Offset(u(12f), u(5.5f)), Offset(u(12f), u(18.5f)), 1.7.dp.toPx(), StrokeCap.Round)
        val head = Path().apply {
            moveTo(u(6.5f), u(13f))
            lineTo(u(12f), u(18.5f))
            lineTo(u(17.5f), u(13f))
        }
        drawPath(head, tint, style = stroke)
    }
}

/** 加号图标（输入栏左侧 + 快捷菜单，20dp / 1.8dp）。 */
@Composable
fun PlusGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 20.dp) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = 1.8.dp.toPx()
        drawLine(tint, Offset(u(12f), u(5f)), Offset(u(12f), u(19f)), stroke, StrokeCap.Round)
        drawLine(tint, Offset(u(5f), u(12f)), Offset(u(19f), u(12f)), stroke, StrokeCap.Round)
    }
}

/** 语音四柱图标（顶栏快捷待命切换，20dp / 1.8dp）。 */
@Composable
fun VoiceWaveGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 20.dp) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = 1.8.dp.toPx()
        drawLine(tint, Offset(u(5.5f), u(9.5f)), Offset(u(5.5f), u(14.5f)), stroke, StrokeCap.Round)
        drawLine(tint, Offset(u(9.8f), u(5.5f)), Offset(u(9.8f), u(18.5f)), stroke, StrokeCap.Round)
        drawLine(tint, Offset(u(14.2f), u(7.5f)), Offset(u(14.2f), u(16.5f)), stroke, StrokeCap.Round)
        drawLine(tint, Offset(u(18.5f), u(10f)), Offset(u(18.5f), u(14f)), stroke, StrokeCap.Round)
    }
}

/** 底栏首页房子图标（选中实心，未选中线性，对齐极简三 Tab 视觉）。 */
@Composable
fun HomeTabGlyph(
    tint: Color,
    selected: Boolean,
    modifier: Modifier = Modifier,
    size: Dp = 22.dp,
) {
    Canvas(modifier = modifier.size(size)) {
        val house = Path().apply {
            moveTo(u(4.2f), u(10.6f))
            lineTo(u(12f), u(4.2f))
            lineTo(u(19.8f), u(10.6f))
            lineTo(u(19.8f), u(18.5f))
            quadraticTo(u(19.8f), u(20f), u(18.3f), u(20f))
            lineTo(u(5.7f), u(20f))
            quadraticTo(u(4.2f), u(20f), u(4.2f), u(18.5f))
            close()
        }
        if (selected) {
            drawPath(house, color = tint)
        } else {
            drawPath(house, color = tint, style = roundStroke(1.8.dp))
        }
    }
}

/** 底栏探索与空间四圆格图标（22dp / 1.75dp）。 */
@Composable
fun ExploreGridGlyph(
    tint: Color,
    selected: Boolean,
    modifier: Modifier = Modifier,
    size: Dp = 22.dp,
) {
    Canvas(modifier = modifier.size(size)) {
        val centers = listOf(
            Offset(u(8.2f), u(8.2f)),
            Offset(u(15.8f), u(8.2f)),
            Offset(u(8.2f), u(15.8f)),
            Offset(u(15.8f), u(15.8f)),
        )
        val r = u(2.8f)
        if (selected) {
            centers.forEach { drawCircle(tint, r, it) }
        } else {
            val stroke = roundStroke(1.75.dp)
            centers.forEach { drawCircle(tint, r, it, style = stroke) }
        }
    }
}

/** 暂停双竖线图标（16dp）。 */
@Composable
fun PauseGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 16.dp) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = 1.9.dp.toPx()
        drawLine(tint, Offset(u(8.5f), u(6f)), Offset(u(8.5f), u(18f)), stroke, StrokeCap.Round)
        drawLine(tint, Offset(u(15.5f), u(6f)), Offset(u(15.5f), u(18f)), stroke, StrokeCap.Round)
    }
}

/** 恢复播放三角图标（16dp）。 */
@Composable
fun PlayGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 16.dp) {
    Canvas(modifier = modifier.size(size)) {
        val tri = Path().apply {
            moveTo(u(8f), u(5.8f))
            lineTo(u(18.2f), u(12f))
            lineTo(u(8f), u(18.2f))
            close()
        }
        drawPath(tri, tint, style = roundStroke(1.7.dp))
    }
}

/** 云端服务器图标（VPS Dots 配置，20dp / 1.7dp）。 */
@Composable
fun ServerGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 20.dp) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = roundStroke(1.7.dp)
        drawRoundRect(
            color = tint,
            topLeft = Offset(u(4f), u(4.5f)),
            size = Size(u(16f), u(6.2f)),
            cornerRadius = CornerRadius(u(2f), u(2f)),
            style = stroke,
        )
        drawRoundRect(
            color = tint,
            topLeft = Offset(u(4f), u(13.3f)),
            size = Size(u(16f), u(6.2f)),
            cornerRadius = CornerRadius(u(2f), u(2f)),
            style = stroke,
        )
        drawCircle(tint, u(1.1f), Offset(u(7.8f), u(7.6f)))
        drawCircle(tint, u(1.1f), Offset(u(7.8f), u(16.4f)))
    }
}

/** 安全护盾图标（记忆与安全边界，20dp / 1.7dp）。 */
@Composable
fun ShieldGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 20.dp) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = roundStroke(1.7.dp)
        val path = Path().apply {
            moveTo(u(12f), u(3.5f))
            lineTo(u(19f), u(6.2f))
            lineTo(u(19f), u(11.6f))
            cubicTo(u(19f), u(16.0f), u(16.0f), u(19.0f), u(12f), u(20.5f))
            cubicTo(u(8.0f), u(19.0f), u(5.0f), u(16.0f), u(5.0f), u(11.6f))
            lineTo(u(5.0f), u(6.2f))
            close()
        }
        drawPath(path, tint, style = stroke)
    }
}

/** 铃铛图标（语音与通知，20dp / 1.7dp）。 */
@Composable
fun BellGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 20.dp) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = roundStroke(1.7.dp)
        val path = Path().apply {
            moveTo(u(6.5f), u(15.5f))
            lineTo(u(6.5f), u(10.5f))
            cubicTo(u(6.5f), u(7.0f), u(9.0f), u(4.5f), u(12f), u(4.5f))
            cubicTo(u(15.0f), u(4.5f), u(17.5f), u(7.0f), u(17.5f), u(10.5f))
            lineTo(u(17.5f), u(15.5f))
            lineTo(u(19.5f), u(17.2f))
            lineTo(u(4.5f), u(17.2f))
            close()
        }
        drawPath(path, tint, style = stroke)
        drawArc(
            color = tint,
            startAngle = 0f,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = Offset(u(9.8f), u(17.2f)),
            size = Size(u(4.4f), u(3.0f)),
            style = stroke,
        )
    }
}

/** 调色板/外观太阳图标（20dp / 1.7dp）。 */
@Composable
fun PaletteGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 20.dp) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = roundStroke(1.7.dp)
        drawCircle(tint, u(4.2f), Offset(u(12f), u(12f)), style = stroke)
        val s = 1.7.dp.toPx()
        drawLine(tint, Offset(u(12f), u(3.5f)), Offset(u(12f), u(5.5f)), s, StrokeCap.Round)
        drawLine(tint, Offset(u(12f), u(18.5f)), Offset(u(12f), u(20.5f)), s, StrokeCap.Round)
        drawLine(tint, Offset(u(3.5f), u(12f)), Offset(u(5.5f), u(12f)), s, StrokeCap.Round)
        drawLine(tint, Offset(u(18.5f), u(12f)), Offset(u(20.5f), u(12f)), s, StrokeCap.Round)
        drawLine(tint, Offset(u(6.0f), u(6.0f)), Offset(u(7.4f), u(7.4f)), s, StrokeCap.Round)
        drawLine(tint, Offset(u(16.6f), u(16.6f)), Offset(u(18.0f), u(18.0f)), s, StrokeCap.Round)
        drawLine(tint, Offset(u(18.0f), u(6.0f)), Offset(u(16.6f), u(7.4f)), s, StrokeCap.Round)
        drawLine(tint, Offset(u(7.4f), u(16.6f)), Offset(u(6.0f), u(18.0f)), s, StrokeCap.Round)
    }
}

/** 模型节点图标（20dp / 1.7dp）。 */
@Composable
fun BrainGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 20.dp) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = roundStroke(1.7.dp)
        drawCircle(tint, u(2.4f), Offset(u(12f), u(6.2f)), style = stroke)
        drawCircle(tint, u(2.4f), Offset(u(6.5f), u(16.5f)), style = stroke)
        drawCircle(tint, u(2.4f), Offset(u(17.5f), u(16.5f)), style = stroke)
        drawLine(tint, Offset(u(10.8f), u(8.4f)), Offset(u(7.6f), u(14.3f)), 1.6.dp.toPx(), StrokeCap.Round)
        drawLine(tint, Offset(u(13.2f), u(8.4f)), Offset(u(16.4f), u(14.3f)), 1.6.dp.toPx(), StrokeCap.Round)
        drawLine(tint, Offset(u(9.0f), u(16.5f)), Offset(u(15.0f), u(16.5f)), 1.6.dp.toPx(), StrokeCap.Round)
    }
}

/** 垃圾桶/删除图标（16dp / 1.5dp）。 */
@Composable
fun TrashGlyph(tint: Color, modifier: Modifier = Modifier, size: Dp = 16.dp) {
    Canvas(modifier = modifier.size(size)) {
        val stroke = roundStroke(1.5.dp)
        drawLine(tint, Offset(u(5f), u(7f)), Offset(u(19f), u(7f)), 1.5.dp.toPx(), StrokeCap.Round)
        drawLine(tint, Offset(u(9.5f), u(4.5f)), Offset(u(14.5f), u(4.5f)), 1.5.dp.toPx(), StrokeCap.Round)
        val body = Path().apply {
            moveTo(u(7f), u(7f))
            lineTo(u(7.8f), u(18.2f))
            quadraticTo(u(8f), u(19.5f), u(9.3f), u(19.5f))
            lineTo(u(14.7f), u(19.5f))
            quadraticTo(u(16f), u(19.5f), u(16.2f), u(18.2f))
            lineTo(u(17f), u(7f))
        }
        drawPath(body, tint, style = stroke)
    }
}

/**
 * 旋转弧形 spinner（仅在真实运行步骤或连通性探活且未开启减少动效时启动动画，空闲零耗电）。
 */
@Composable
fun SpinnerArc(
    color: Color,
    active: Boolean,
    modifier: Modifier = Modifier,
    diameter: Dp = 16.dp,
) {
    val shouldAnimate = active && !XiaoDMotion.isReducedMotionEnabled()
    val rotationModifier = if (shouldAnimate) {
        val transition = rememberInfiniteTransition(label = "spinnerArc")
        val angleState = transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(900, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "spinnerAngle",
        )
        modifier.size(diameter).graphicsLayer { rotationZ = angleState.value }
    } else {
        modifier.size(diameter)
    }
    Canvas(modifier = rotationModifier) {
        val stroke = roundStroke(1.5.dp)
        drawCircle(
            color = color.copy(alpha = 0.22f),
            radius = u(9f),
            center = Offset(u(12f), u(12f)),
            style = stroke,
        )
        drawArc(
            color = color,
            startAngle = -90f,
            sweepAngle = 90f,
            useCenter = false,
            topLeft = Offset(u(3f), u(3f)),
            size = Size(u(18f), u(18f)),
            style = stroke,
        )
    }
}

/**
 * UI V2.0 中性状态映射：普通执行、在听、待命与完成均保持中性灰阶；
 * 仅待确认、中断核对、失败/取消使用克制语义色。
 * 原生通知与超级岛 5 态颜色仍由 NotificationController 独立维护，不受此处影响。
 */
fun accentColorFor(snapshot: TaskSnapshot, palette: XiaoDPalette): Color = when {
    snapshot.phase == TaskPhase.INTERRUPTED_VERIFYING ||
        snapshot.phase == TaskPhase.FAILED ||
        snapshot.phase == TaskPhase.REJECTED ||
        snapshot.phase == TaskPhase.CANCELLED -> palette.danger
    snapshot.needsConfirmation -> palette.warning
    snapshot.phase == TaskPhase.COMPLETED -> palette.textSecondary
    else -> palette.textPrimary
}

fun historyPhaseColor(phase: TaskPhase, palette: XiaoDPalette): Color = when (phase) {
    TaskPhase.FAILED, TaskPhase.REJECTED, TaskPhase.CANCELLED -> palette.danger
    TaskPhase.WAITING_CONFIRMATION, TaskPhase.INTERRUPTED_VERIFYING -> palette.warning
    TaskPhase.PLANNING, TaskPhase.RUNNING_BACKGROUND, TaskPhase.CREATED -> palette.textPrimary
    TaskPhase.COMPLETED -> palette.textSecondary
    TaskPhase.IDLE -> palette.textMuted
}

fun formatTime(timestampMs: Long): String =
    TIME_FORMATTER.format(Instant.ofEpochMilli(timestampMs).atZone(ZoneId.systemDefault()))

fun formatClock(timestampMs: Long): String =
    CLOCK_FORMATTER.format(Instant.ofEpochMilli(timestampMs).atZone(ZoneId.systemDefault()))

fun formatDateTime(timestampMs: Long): String =
    DATE_TIME_FORMATTER.format(Instant.ofEpochMilli(timestampMs).atZone(ZoneId.systemDefault()))
