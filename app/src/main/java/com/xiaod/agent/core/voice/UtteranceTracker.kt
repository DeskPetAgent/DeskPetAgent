package com.xiaod.agent.core.voice

/**
 * TTS utteranceId 匹配器（纯 Kotlin）。
 * 空 id 一律忽略；旧 utteranceId 不得触发新播报回调；仅当前 id 可触发 finish。
 */
class UtteranceTracker {
    var activeId: String? = null
        private set

    fun begin(id: String) {
        activeId = id
    }

    fun matches(utteranceId: String?): Boolean =
        utteranceId != null && utteranceId == activeId

    fun clear() {
        activeId = null
    }
}
