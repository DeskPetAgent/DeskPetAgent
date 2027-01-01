package com.xiaod.agent.ui.sheets

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.xiaod.agent.R
import com.xiaod.agent.ui.BackGlyph
import com.xiaod.agent.ui.pressScale
import com.xiaod.agent.ui.rememberPressSource
import com.xiaod.agent.ui.theme.LocalXiaoDPalette
import com.xiaod.agent.ui.theme.XiaoDHitTarget
import com.xiaod.agent.ui.theme.XiaoDMotion
import com.xiaod.agent.ui.theme.XiaoDRadius
import com.xiaod.agent.ui.theme.XiaoDType
import kotlinx.coroutines.launch

/**
 * UI V2.0 底部抽屉容器：保留 28dp 顶部圆角、36×4dp 拖拽把手、下拉关闭与来源页返回，移除面板外描边。
 */
@Composable
fun InWindowDrawerOverlay(
    visible: Boolean,
    onDismissRequest: () -> Boolean,
    content: @Composable () -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    val density = LocalDensity.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val coroutineScope = rememberCoroutineScope()
    val dismissThresholdPx = with(density) { 100.dp.toPx() }
    val dismissVelocityPx = with(density) { 400.dp.toPx() }
    val dragOffsetY = remember { Animatable(0f).apply { updateBounds(lowerBound = 0f) } }
    var dragTargetY by remember { mutableFloatStateOf(0f) }
    val closePanelLabel = stringResource(R.string.cd_close_panel)

    LaunchedEffect(visible) {
        if (visible) {
            dragTargetY = 0f
            dragOffsetY.snapTo(0f)
        }
    }

    fun dismissSheet() {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        // UI-P2-6：仅在外部守卫拦截关闭（返回 false，如设置草稿确认框）时回弹归零；
        // 正常关闭直接沿下拉位置平滑退场，消除先向上跳回再滑出的割裂感。
        val accepted = onDismissRequest()
        if (!accepted) {
            dragTargetY = 0f
            coroutineScope.launch { dragOffsetY.animateTo(0f, XiaoDMotion.drawer) }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(XiaoDMotion.enter),
            exit = fadeOut(XiaoDMotion.exit),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(palette.scrim)
                    .clickable(
                        enabled = visible,
                        onClickLabel = closePanelLabel,
                        role = Role.Button,
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { dismissSheet() },
            )
        }
        AnimatedVisibility(
            visible = visible,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(XiaoDMotion.drawerOffset) { it },
            exit = slideOutVertically(XiaoDMotion.exitOffset) { it },
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(top = 28.dp)
                    .graphicsLayer {
                        translationY = dragOffsetY.value.coerceAtLeast(0f)
                    }
                    .draggable(
                        enabled = visible,
                        orientation = Orientation.Vertical,
                        state = rememberDraggableState { delta ->
                            dragTargetY = (dragTargetY + delta).coerceAtLeast(0f)
                            val target = dragTargetY
                            coroutineScope.launch { dragOffsetY.snapTo(target) }
                        },
                        onDragStarted = {
                            dragTargetY = dragOffsetY.value.coerceAtLeast(0f)
                        },
                        onDragStopped = { velocity ->
                            if (dragTargetY > dismissThresholdPx || velocity > dismissVelocityPx) {
                                dismissSheet()
                            } else {
                                dragTargetY = 0f
                                coroutineScope.launch {
                                    dragOffsetY.animateTo(0f, XiaoDMotion.drawer)
                                }
                            }
                        },
                    )
                    .pointerInput(Unit) { detectTapGestures {} },
                shape = RoundedCornerShape(topStart = XiaoDRadius.xl, topEnd = XiaoDRadius.xl),
                color = palette.surface,
                contentColor = palette.textPrimary,
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
            ) {
                Column {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp, bottom = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(width = 36.dp, height = 4.dp)
                                .clip(RoundedCornerShape(XiaoDRadius.pill))
                                .background(palette.textMuted.copy(alpha = 0.35f)),
                        )
                    }
                    content()
                }
            }
        }
    }
}

@Composable
internal fun DrawerHeaderBar(
    title: String,
    subtitle: String? = null,
    subtitleColor: Color? = null,
    onBack: (() -> Unit)? = null,
    onDone: () -> Unit,
    doneLabel: String = "完成",
) {
    val palette = LocalXiaoDPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = if (onBack != null) 8.dp else 20.dp,
                end = 8.dp,
                top = 8.dp,
                bottom = 10.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) {
            SubDrawerBackButton(onBack = onBack)
            Spacer(modifier = Modifier.width(4.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = XiaoDType.topBarTitle,
                color = palette.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = XiaoDType.meta,
                    color = subtitleColor ?: palette.textSecondary,
                )
            }
        }
        TextButton(
            onClick = onDone,
            modifier = Modifier.defaultMinSize(minHeight = XiaoDHitTarget.standard),
        ) {
            Text(
                text = doneLabel,
                style = XiaoDType.button,
                color = palette.textPrimary,
            )
        }
    }
    HorizontalDivider(color = palette.hairline)
}

@Composable
private fun SubDrawerBackButton(onBack: () -> Unit) {
    val palette = LocalXiaoDPalette.current
    val press = rememberPressSource()
    val backDesc = stringResource(R.string.cd_navigate_back)
    Box(
        modifier = Modifier
            .size(XiaoDHitTarget.standard)
            .clip(CircleShape)
            .clickable(
                interactionSource = press,
                indication = null,
                role = Role.Button,
                onClick = onBack,
            )
            .pressScale(press)
            .semantics(mergeDescendants = true) { contentDescription = backDesc },
        contentAlignment = Alignment.Center,
    ) {
        BackGlyph(tint = palette.textPrimary, size = 20.dp)
    }
}
