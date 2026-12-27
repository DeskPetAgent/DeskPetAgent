package com.xiaod.agent.ui

data class DeepSeekUiConfig(
    val hasKey: Boolean = false,
    val maskedKey: String? = null,
    val baseUrl: String = "https://api.deepseek.com",
    val model: String = "deepseek-chat",
    val offlineMode: Boolean = false,
    val allowCrossTaskContext: Boolean = false,
    val urlValid: Boolean = true,
    val bindingValid: Boolean = true,
) {
    /** UI 展示与“是否真实调用 DeepSeek”判断共用同一口径。 */
    val usable: Boolean get() = hasKey && urlValid && bindingValid && !offlineMode
}

data class DeepSeekTestUiState(
    val testing: Boolean = false,
    val success: Boolean? = null,
    val message: String = "",
    val latencyMs: Long = 0L,
)
