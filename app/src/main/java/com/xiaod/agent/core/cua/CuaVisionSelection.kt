package com.xiaod.agent.core.cua

/**
 * CuaVision 平台预设芯片高亮判定（纯函数）：
 * 当前 URL 等于某官方预设 URL 时高亮该预设；否则仅当用户处于 CUSTOM 草稿时高亮 CUSTOM。
 */
fun selectedCuaPreset(presetDraft: CuaVisionPreset, baseUrlDraft: String): CuaVisionPreset? {
    val normalized = baseUrlDraft.trim().trimEnd('/')
    val matched = CuaVisionPreset.entries.firstOrNull { preset ->
        preset != CuaVisionPreset.CUSTOM && preset.baseUrl.trimEnd('/') == normalized
    }
    if (matched != null) return matched
    return if (presetDraft == CuaVisionPreset.CUSTOM) CuaVisionPreset.CUSTOM else null
}

/** 已保存 Key 但当前 Base URL 变更或旧绑定已失效，且未输入新 Key 时必须提示重绑。 */
fun cuaNeedsKeyRebind(
    hasKey: Boolean,
    keyDraftBlank: Boolean,
    urlChanged: Boolean,
    bindingValid: Boolean,
): Boolean = hasKey && keyDraftBlank && (urlChanged || !bindingValid)
