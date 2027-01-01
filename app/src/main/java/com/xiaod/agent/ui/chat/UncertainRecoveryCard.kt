package com.xiaod.agent.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.xiaod.agent.R
import com.xiaod.agent.core.model.ConfirmationRequest
import com.xiaod.agent.ui.theme.XiaoDHitTarget
import com.xiaod.agent.ui.theme.XiaoDPalette
import com.xiaod.agent.ui.theme.XiaoDRadius
import com.xiaod.agent.ui.theme.XiaoDType

/** 仅展示中断核对操作，提交锁由父卡持有，每次点击均在原回调内重新检查。 */
@Composable
internal fun UncertainRecoveryCard(
    confirmation: ConfirmationRequest,
    palette: XiaoDPalette,
    submitting: Boolean,
    onContinue: () -> Unit,
    onAbort: () -> Unit,
) {
    val uncertainNotice = if (confirmation.actionFingerprint.startsWith("legacy:")) {
        "旧版待确认动作缺少完整参数指纹（${confirmation.resolvedActionId}），已锁定防重，无法直接确认。若此前已在外部执行请先核实；否则请中止并重新发起："
    } else {
        "中断前该动作已提交且结果未知，系统已按原身份（${confirmation.resolvedActionId}）锁定防重，不会通过重启或普通确认重跑。请手工核实后再决定："
    }
    Text(
        text = uncertainNotice,
        style = XiaoDType.helper,
        color = palette.danger,
        softWrap = true,
    )
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = onContinue,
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
                text = stringResource(R.string.action_verified_continue),
                style = XiaoDType.button,
                textAlign = TextAlign.Center,
            )
        }
        TextButton(
            onClick = onAbort,
            enabled = true,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = XiaoDHitTarget.standard),
            shape = RoundedCornerShape(XiaoDRadius.action),
            colors = ButtonDefaults.textButtonColors(contentColor = palette.danger),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Text(
                text = stringResource(R.string.action_abort_cancel),
                style = XiaoDType.button,
                textAlign = TextAlign.Center,
            )
        }
    }
}
