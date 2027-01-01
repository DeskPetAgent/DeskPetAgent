package com.xiaod.agent.ui.sheets

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.xiaod.agent.core.llm.DEFAULT_DEEPSEEK_MODEL
import com.xiaod.agent.core.llm.DeepSeekEndpointPolicy
import com.xiaod.agent.ui.ArrowRightGlyph
import com.xiaod.agent.ui.DeepSeekTestUiState
import com.xiaod.agent.ui.DeepSeekUiConfig
import com.xiaod.agent.ui.SpinnerArc
import com.xiaod.agent.ui.theme.LocalXiaoDPalette
import com.xiaod.agent.ui.theme.XiaoDHitTarget
import com.xiaod.agent.ui.theme.XiaoDRadius
import com.xiaod.agent.ui.theme.XiaoDType

@Composable
internal fun DeepSeekSettingsSection(
    config: DeepSeekUiConfig,
    testState: DeepSeekTestUiState,
    onSave: (String?, String, String, Boolean) -> Boolean,
    onClearKey: () -> Unit,
    onTest: () -> Unit,
    onToggleOfflineMode: (Boolean) -> Unit,
    onToggleCrossTaskContext: (Boolean) -> Unit,
    onDirtyChanged: (Boolean) -> Unit = {},
) {
    val palette = LocalXiaoDPalette.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    // 安全红线：API Key 草稿严禁进入 rememberSaveable
    var keyDraft by remember { mutableStateOf("") }
    var baseUrlDraft by remember(config.baseUrl) { mutableStateOf(config.baseUrl) }
    var modelDraft by remember(config.model) { mutableStateOf(config.model) }
    var confirmClearKey by remember { mutableStateOf(false) }

    if (confirmClearKey) {
        AlertDialog(
            onDismissRequest = { confirmClearKey = false },
            containerColor = palette.surfaceElevated,
            titleContentColor = palette.textPrimary,
            textContentColor = palette.textSecondary,
            title = { Text("清空 DeepSeek API Key？", style = XiaoDType.cardTitle) },
            text = { Text("清空后将从本机 Keystore 移除密钥并回落为离线模拟模式，如需恢复请重新输入。", style = XiaoDType.helper) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClearKey = false
                        keyDraft = ""
                        onClearKey()
                    },
                ) {
                    Text("确认清空", style = XiaoDType.button, color = palette.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClearKey = false }) {
                    Text("取消", style = XiaoDType.button, color = palette.textPrimary)
                }
            },
        )
    }
    val normalizedBaseDraft = DeepSeekEndpointPolicy.normalize(baseUrlDraft)
    val normalizedModelDraft = modelDraft.trim().ifBlank { DEFAULT_DEEPSEEK_MODEL }
    val hasUnsavedTextEdits = keyDraft.isNotBlank() ||
        normalizedBaseDraft != DeepSeekEndpointPolicy.normalize(config.baseUrl) ||
        normalizedModelDraft != config.model.trim().ifBlank { DEFAULT_DEEPSEEK_MODEL }
    LaunchedEffect(hasUnsavedTextEdits) { onDirtyChanged(hasUnsavedTextEdits) }
    val keyReady = config.hasKey && config.urlValid && config.bindingValid

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionTitle("模型与数据（DeepSeek）")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(if (keyReady) palette.success else palette.warning),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = when {
                    !config.urlValid ->
                        "已保存的 Base URL 不合法（仅支持 https 且不能含账号、查询参数或片段），不会发起网络请求"
                    config.hasKey && !config.bindingValid ->
                        "已保存的 API Key 与当前 Base URL 绑定失效，请重新填写 Key 并保存"
                    config.hasKey -> "已保存 ${config.maskedKey ?: "sk-****"}（更换服务地址会锁定旧会话）"
                    else -> "未配置 API Key，当前自动回落离线模拟"
                },
                style = XiaoDType.meta,
                color = palette.textSecondary,
                modifier = Modifier.weight(1f),
            )
        }

        ConfigTextField(
            label = "API Key",
            value = keyDraft,
            placeholder = config.maskedKey?.let { "留空保持 $it" } ?: "粘贴 sk-...（仅 Keystore 加密保存）",
            password = true,
            onValueChange = { keyDraft = it },
        )
        ConfigTextField(
            label = "Base URL",
            value = baseUrlDraft,
            placeholder = "https://api.deepseek.com",
            onValueChange = { baseUrlDraft = it },
        )
        ConfigTextField(
            label = "Model",
            value = modelDraft,
            placeholder = "deepseek-chat",
            onValueChange = { modelDraft = it },
        )

        SettingSwitchRow(
            title = "离线模拟模式",
            subtitle = "开启后立即生效，不访问真实 API，改走离线模拟执行",
            checked = config.offlineMode,
            onCheckedChange = { enabled ->
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
                onToggleOfflineMode(enabled)
            },
        )
        SettingSwitchRow(
            title = "允许跨任务引用非离线摘要",
            subtitle = "默认关闭；开启后也绝不向模型暴露离线任务或其它任务正文",
            checked = config.allowCrossTaskContext,
            onCheckedChange = { enabled ->
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
                onToggleCrossTaskContext(enabled)
            },
        )

        if (hasUnsavedTextEdits) {
            Text(
                text = "有未保存的 Key / 地址 / 模型修改，请先点下方「保存配置」生效。",
                style = XiaoDType.meta,
                color = palette.warning,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = {
                    focusManager.clearFocus(force = true)
                    keyboardController?.hide()
                    val saved = onSave(
                        keyDraft.trim().takeIf { it.isNotBlank() },
                        baseUrlDraft.trim(),
                        modelDraft.trim(),
                        config.offlineMode,
                    )
                    if (saved) {
                        keyDraft = ""
                        baseUrlDraft = DeepSeekEndpointPolicy.normalize(baseUrlDraft)
                        modelDraft = modelDraft.trim().ifBlank { DEFAULT_DEEPSEEK_MODEL }
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = XiaoDHitTarget.standard),
                shape = RoundedCornerShape(XiaoDRadius.action),
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.actionPrimary,
                    contentColor = palette.onActionPrimary,
                ),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Text("保存配置", style = XiaoDType.button, textAlign = TextAlign.Center)
            }
            TextButton(
                onClick = {
                    focusManager.clearFocus(force = true)
                    keyboardController?.hide()
                    if (config.hasKey) {
                        confirmClearKey = true
                    } else {
                        keyDraft = ""
                        onClearKey()
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = XiaoDHitTarget.standard),
                shape = RoundedCornerShape(XiaoDRadius.action),
                colors = ButtonDefaults.textButtonColors(contentColor = palette.danger),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Text("清空 Key", style = XiaoDType.button, textAlign = TextAlign.Center)
            }
        }

        Surface(
            onClick = {
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
                onTest()
            },
            enabled = !testState.testing,
            shape = RoundedCornerShape(XiaoDRadius.code),
            color = palette.surfaceSoft,
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = XiaoDHitTarget.standard)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (testState.testing) "正在请求 DeepSeek…" else "测试连通性（使用已保存配置）",
                    style = XiaoDType.helper,
                    fontWeight = FontWeight.Medium,
                    color = palette.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                if (testState.testing) {
                    SpinnerArc(color = palette.textSecondary, active = true, diameter = 16.dp)
                } else {
                    ArrowRightGlyph(tint = palette.textMuted, size = 16.dp)
                }
            }
        }

        when {
            testState.testing -> Text(
                text = "探活请求进行中，请稍候…",
                style = XiaoDType.meta,
                color = palette.textSecondary,
            )

            testState.success == true -> Text(
                text = "连接成功 · ${testState.latencyMs}ms · ${testState.message}",
                style = XiaoDType.metaNumeric,
                color = palette.success,
            )

            testState.success == false -> Text(
                text = "连接失败：${testState.message}",
                style = XiaoDType.meta,
                color = palette.danger,
            )
        }
    }
}
