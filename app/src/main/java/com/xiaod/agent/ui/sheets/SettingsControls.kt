package com.xiaod.agent.ui.sheets

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.xiaod.agent.ui.CheckGlyph
import com.xiaod.agent.ui.theme.LocalXiaoDPalette
import com.xiaod.agent.ui.theme.XiaoDHitTarget
import com.xiaod.agent.ui.theme.XiaoDRadius
import com.xiaod.agent.ui.theme.XiaoDType

@Composable
internal fun SectionTitle(text: String) {
    val palette = LocalXiaoDPalette.current
    Text(
        text = text,
        style = XiaoDType.cardTitle,
        color = palette.textPrimary,
    )
}

@Composable
internal fun ConfigTextField(
    label: String,
    value: String,
    placeholder: String,
    password: Boolean = false,
    onValueChange: (String) -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var revealPassword by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(
            text = label,
            style = XiaoDType.meta,
            color = palette.textSecondary,
        )
        Surface(
            shape = RoundedCornerShape(XiaoDRadius.sm),
            color = palette.surfaceSoft,
            border = if (focused) BorderStroke(1.dp, palette.textPrimary) else null,
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = if (password) 4.dp else 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    singleLine = true,
                    textStyle = XiaoDType.helper.copy(color = palette.textPrimary),
                    cursorBrush = SolidColor(palette.textPrimary),
                    keyboardOptions = if (password) {
                        KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done)
                    } else {
                        KeyboardOptions(imeAction = ImeAction.Done)
                    },
                    keyboardActions = KeyboardActions(
                        onDone = {
                            focusManager.clearFocus(force = true)
                            keyboardController?.hide()
                        },
                    ),
                    visualTransformation = if (password && !revealPassword) {
                        PasswordVisualTransformation()
                    } else {
                        VisualTransformation.None
                    },
                    decorationBox = { innerTextField ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = XiaoDHitTarget.standard)
                                .padding(vertical = 12.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            if (value.isEmpty()) {
                                Text(
                                    text = placeholder,
                                    style = XiaoDType.helper,
                                    color = palette.textMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            innerTextField()
                        }
                    },
                    modifier = Modifier
                        .weight(1f)
                        .onFocusChanged { focused = it.isFocused },
                )
                if (password) {
                    Spacer(modifier = Modifier.width(4.dp))
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minWidth = XiaoDHitTarget.standard, minHeight = XiaoDHitTarget.standard)
                            .clip(RoundedCornerShape(XiaoDRadius.xs))
                            .clickable(role = Role.Button) { revealPassword = !revealPassword }
                            .semantics(mergeDescendants = true) {
                                contentDescription = if (revealPassword) "隐藏密码" else "显示密码"
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (revealPassword) "隐藏" else "显示",
                            style = XiaoDType.meta,
                            color = palette.textPrimary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun PermissionRow(
    title: String,
    subtitle: String,
    granted: Boolean,
    buttonLabel: String,
    onClick: () -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    val statusColor = if (granted) palette.success else palette.warning
    Surface(
        shape = RoundedCornerShape(XiaoDRadius.code),
        color = palette.surfaceSoft,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier.size(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (granted) {
                    CheckGlyph(tint = statusColor, size = 16.dp)
                } else {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(statusColor),
                    )
                }
            }
            Spacer(modifier = Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = XiaoDType.listItem, color = palette.textPrimary)
                Text(subtitle, style = XiaoDType.meta, color = palette.textSecondary)
            }
            Spacer(modifier = Modifier.width(6.dp))
            TextButton(
                onClick = onClick,
                modifier = Modifier.defaultMinSize(minHeight = XiaoDHitTarget.standard),
            ) {
                Text(
                    text = buttonLabel,
                    style = XiaoDType.helper,
                    fontWeight = FontWeight.Medium,
                    color = if (granted) palette.textSecondary else statusColor,
                )
            }
        }
    }
}

@Composable
internal fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(XiaoDRadius.sm))
            .toggleable(
                value = checked,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .defaultMinSize(minHeight = XiaoDHitTarget.standard)
            .padding(horizontal = 2.dp, vertical = 6.dp)
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = XiaoDType.listItem, color = palette.textPrimary)
            Text(subtitle, style = XiaoDType.meta, color = palette.textSecondary)
        }
        Spacer(modifier = Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = null,
            colors = SwitchDefaults.colors(
                checkedThumbColor = palette.onActionPrimary,
                checkedTrackColor = palette.actionPrimary,
                uncheckedThumbColor = palette.textSecondary,
                uncheckedTrackColor = palette.surfacePressed,
                uncheckedBorderColor = Color.Transparent,
            ),
        )
    }
}
