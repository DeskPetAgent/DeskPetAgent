package com.xiaod.agent.ui.chat

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.xiaod.agent.R
import com.xiaod.agent.core.model.ConfirmationActionType
import com.xiaod.agent.core.model.ConfirmationRequest
import com.xiaod.agent.ui.ConfirmationTextGuard
import com.xiaod.agent.ui.LockGlyph
import com.xiaod.agent.ui.theme.LocalXiaoDPalette
import com.xiaod.agent.ui.theme.XiaoDHitTarget
import com.xiaod.agent.ui.theme.XiaoDMotion
import com.xiaod.agent.ui.theme.XiaoDRadius
import com.xiaod.agent.ui.theme.XiaoDType
import kotlinx.coroutines.delay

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
                UncertainRecoveryCard(
                    confirmation = confirmation,
                    palette = palette,
                    submitting = submitting,
                    onContinue = {
                        if (!submitting) {
                            submitting = true
                            onResolveUncertain(true)
                        }
                    },
                    onAbort = {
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
                )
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
