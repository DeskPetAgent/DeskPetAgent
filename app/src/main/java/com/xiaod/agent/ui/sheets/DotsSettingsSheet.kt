package com.xiaod.agent.ui.sheets

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.xiaod.agent.ui.DotsConnectionMode
import com.xiaod.agent.ui.DotsEndpointPolicy
import com.xiaod.agent.ui.DotsMemoryProfile
import com.xiaod.agent.ui.DotsServerConfig
import com.xiaod.agent.ui.theme.LocalXiaoDPalette
import com.xiaod.agent.ui.theme.XiaoDHitTarget
import com.xiaod.agent.ui.theme.XiaoDRadius
import com.xiaod.agent.ui.theme.XiaoDType

@Composable
internal fun VpsDotsSettingsSection(
    config: DotsServerConfig,
    onSave: (Boolean, DotsConnectionMode, String, String?, Int, Int, Boolean) -> Boolean,
    onClearToken: () -> Unit,
    onDirtyChanged: (Boolean) -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var enabledDraft by remember(config.enabled) { mutableStateOf(config.enabled) }
    var modeDraft by remember(config.connectionMode) { mutableStateOf(config.connectionMode) }
    var urlDraft by remember(config.serverUrl) { mutableStateOf(config.serverUrl) }
    // 安全红线：配对密钥草稿仅存内存，严禁进入 rememberSaveable
    var tokenDraft by remember { mutableStateOf("") }
    var minutesDraft by remember(config.maxRunMinutes) { mutableStateOf(config.maxRunMinutes.toString()) }
    var stepsDraft by remember(config.maxStepBudget) { mutableStateOf(config.maxStepBudget.toString()) }
    var sandboxDraft by remember(config.browserSandboxOnDemand) { mutableStateOf(config.browserSandboxOnDemand) }
    var confirmClearToken by remember { mutableStateOf(false) }

    if (confirmClearToken) {
        AlertDialog(
            onDismissRequest = { confirmClearToken = false },
            containerColor = palette.surfaceElevated,
            titleContentColor = palette.textPrimary,
            textContentColor = palette.textSecondary,
            title = { Text("清空 VPS 配对密钥？", style = XiaoDType.cardTitle) },
            text = { Text("清空后将断开本机与 VPS Dots 节点的配对认证，需重新填入服务端签发的密钥。", style = XiaoDType.helper) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClearToken = false
                        tokenDraft = ""
                        onClearToken()
                    },
                ) {
                    Text("确认清空", style = XiaoDType.button, color = palette.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClearToken = false }) {
                    Text("取消", style = XiaoDType.button, color = palette.textPrimary)
                }
            },
        )
    }

    val urlValidation = remember(urlDraft, modeDraft) { DotsEndpointPolicy.validate(urlDraft, modeDraft) }
    val dirty = enabledDraft != config.enabled ||
        modeDraft != config.connectionMode ||
        DotsEndpointPolicy.normalize(urlDraft) != config.serverUrl ||
        tokenDraft.isNotBlank() ||
        minutesDraft.toIntOrNull() != config.maxRunMinutes ||
        stepsDraft.toIntOrNull() != config.maxStepBudget ||
        sandboxDraft != config.browserSandboxOnDemand
    LaunchedEffect(dirty) { onDirtyChanged(dirty) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            text = "适配 2C 2G Debian 轻量服务器（吉隆坡等节点）：常驻核心约 120MB 内存，支持时间/步数预算护栏与按需沙箱。",
            style = XiaoDType.meta,
            color = palette.textSecondary,
        )

        SettingSwitchRow(
            title = "启用 VPS Dots 服务端",
            subtitle = "连接后自动同步定时任务、资料卡与高风险审批推送",
            checked = enabledDraft,
            onCheckedChange = { enabledDraft = it },
        )

        Text("接入方式", style = XiaoDType.meta, color = palette.textMuted)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DotsConnectionMode.entries.forEach { mode ->
                val selected = mode == modeDraft
                Surface(
                    onClick = { modeDraft = mode },
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = XiaoDHitTarget.standard),
                    shape = RoundedCornerShape(XiaoDRadius.sm),
                    color = if (selected) palette.actionPrimary else palette.surfaceSoft,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = mode.label,
                            style = XiaoDType.meta,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) palette.onActionPrimary else palette.textPrimary,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }

        ConfigTextField(
            label = "服务端地址（HTTPS / WSS）",
            value = urlDraft,
            placeholder = if (modeDraft == DotsConnectionMode.TAILSCALE) {
                "https://debian-bhix.tailxxxx.ts.net"
            } else {
                "https://dots.yourdomain.com"
            },
            onValueChange = { urlDraft = it },
        )
        if (!urlValidation.valid && urlValidation.error != null) {
            Text(text = urlValidation.error, style = XiaoDType.meta, color = palette.danger)
        }

        ConfigTextField(
            label = "设备配对 Token",
            value = tokenDraft,
            placeholder = config.maskedToken?.let { "留空保持 $it" } ?: "粘贴服务端签发的配对密钥（Keystore 加密保存）",
            password = true,
            onValueChange = { tokenDraft = it },
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(modifier = Modifier.weight(1f)) {
                ConfigTextField(
                    label = "单次时长上限（分钟）",
                    value = minutesDraft,
                    placeholder = "3",
                    onValueChange = { raw -> minutesDraft = raw.filter(Char::isDigit).take(2) },
                )
            }
            Box(modifier = Modifier.weight(1f)) {
                ConfigTextField(
                    label = "单次最大步数预算",
                    value = stepsDraft,
                    placeholder = "12",
                    onValueChange = { raw -> stepsDraft = raw.filter(Char::isDigit).take(2) },
                )
            }
        }

        SettingSwitchRow(
            title = "无头浏览器沙箱按需拉起（2G 内存保护）",
            subtitle = "平时零常驻 Chromium，需要复杂网页检索时短时拉起容器并限制 768MB 内存，用完即销毁",
            checked = sandboxDraft,
            onCheckedChange = { sandboxDraft = it },
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = {
                    focusManager.clearFocus(force = true)
                    keyboardController?.hide()
                    val saved = onSave(
                        enabledDraft,
                        modeDraft,
                        urlDraft.trim(),
                        tokenDraft.trim().takeIf { it.isNotBlank() },
                        (minutesDraft.toIntOrNull() ?: 3).coerceIn(1, 30),
                        (stepsDraft.toIntOrNull() ?: 12).coerceIn(3, 50),
                        sandboxDraft,
                    )
                    if (saved) {
                        tokenDraft = ""
                        urlDraft = DotsEndpointPolicy.normalize(urlDraft)
                    }
                },
                enabled = urlValidation.valid,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = XiaoDHitTarget.standard),
                shape = RoundedCornerShape(XiaoDRadius.pill),
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.actionPrimary,
                    contentColor = palette.onActionPrimary,
                ),
            ) {
                Text("保存 VPS 配置", style = XiaoDType.button)
            }
            TextButton(
                onClick = {
                    focusManager.clearFocus(force = true)
                    keyboardController?.hide()
                    if (config.hasToken) {
                        confirmClearToken = true
                    } else {
                        tokenDraft = ""
                        onClearToken()
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = XiaoDHitTarget.standard),
                shape = RoundedCornerShape(XiaoDRadius.pill),
                colors = ButtonDefaults.textButtonColors(contentColor = palette.danger),
            ) {
                Text("清空配对密钥", style = XiaoDType.button)
            }
        }
    }
}

@Composable
internal fun MemoryAndSafetySettingsSection(
    memory: DotsMemoryProfile,
    allowCrossTaskContext: Boolean,
    onToggleCrossTaskContext: (Boolean) -> Unit,
    onSaveMemory: (String, String) -> Unit,
    onDirtyChanged: (Boolean) -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var briefDraft by remember(memory.standingBrief) { mutableStateOf(memory.standingBrief) }
    var notesDraft by remember(memory.userNotes) { mutableStateOf(memory.userNotes) }
    val dirty = briefDraft.trim() != memory.standingBrief.trim() ||
        notesDraft.trim() != memory.userNotes.trim()
    LaunchedEffect(dirty) { onDirtyChanged(dirty) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            text = "长期委托（Standing Brief）",
            style = XiaoDType.meta,
            color = palette.textSecondary,
        )
        MultiLineConfigField(
            value = briefDraft,
            placeholder = "告诉小 D 你的长期目标、回复风格与关注重点…",
            onValueChange = { briefDraft = it },
        )

        Text(
            text = "个人偏好与事实（USER Notes）",
            style = XiaoDType.meta,
            color = palette.textSecondary,
        )
        MultiLineConfigField(
            value = notesDraft,
            placeholder = "例如：作息时间、常用工具、输出格式偏好（可随时清空）",
            onValueChange = { notesDraft = it },
        )

        Button(
            onClick = {
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
                onSaveMemory(briefDraft.trim(), notesDraft.trim())
            },
            enabled = dirty,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = XiaoDHitTarget.standard),
            shape = RoundedCornerShape(XiaoDRadius.pill),
            colors = ButtonDefaults.buttonColors(
                containerColor = palette.actionPrimary,
                contentColor = palette.onActionPrimary,
            ),
        ) {
            Text("保存记忆设定", style = XiaoDType.button)
        }

        HorizontalDivider(color = palette.hairline)

        SettingSwitchRow(
            title = "允许跨任务引用非离线摘要",
            subtitle = "默认关闭；开启后也绝不向模型暴露离线任务或其他任务正文",
            checked = allowCrossTaskContext,
            onCheckedChange = onToggleCrossTaskContext,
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
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("不可更改的安全禁区", style = XiaoDType.cardTitle, color = palette.textPrimary)
                memory.hardBoundaries.forEach { rule ->
                    Text("· $rule", style = XiaoDType.meta, color = palette.textSecondary)
                }
            }
        }
    }
}

@Composable
private fun MultiLineConfigField(
    value: String,
    placeholder: String,
    onValueChange: (String) -> Unit,
) {
    val palette = LocalXiaoDPalette.current
    var focused by remember { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(XiaoDRadius.code),
        color = palette.surfaceSoft,
        border = if (focused) BorderStroke(1.dp, palette.textPrimary) else null,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            textStyle = XiaoDType.helper.copy(color = palette.textPrimary),
            cursorBrush = SolidColor(palette.textPrimary),
            minLines = 3,
            maxLines = 6,
            decorationBox = { inner ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                ) {
                    if (value.isEmpty()) {
                        Text(placeholder, style = XiaoDType.helper, color = palette.textMuted)
                    }
                    inner()
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { focused = it.isFocused },
        )
    }
}
