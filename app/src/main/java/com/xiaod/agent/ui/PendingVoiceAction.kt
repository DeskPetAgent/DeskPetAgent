package com.xiaod.agent.ui

/** 麦克风权限申请期间暂存的待执行语音动作（可持久化类型，不保存 lambda）。 */
enum class PendingVoiceActionType {
    VOICE_STANDBY,
    SINGLE_TURN_VOICE,
    VOICE_REOPEN,
    ;

    fun toPersistedKey(): String = when (this) {
        VOICE_STANDBY -> "voice_standby"
        SINGLE_TURN_VOICE -> "single_turn_voice"
        VOICE_REOPEN -> "voice_reopen"
    }

    companion object {
        fun fromPersistedKey(raw: String?): PendingVoiceActionType? = when (raw) {
            "voice_standby" -> VOICE_STANDBY
            "single_turn_voice" -> SINGLE_TURN_VOICE
            "voice_reopen" -> VOICE_REOPEN
            else -> null
        }
    }
}
