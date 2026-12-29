package com.xiaod.agent.notify

import com.xiaod.agent.core.voice.VoiceSnapshot
import com.xiaod.agent.core.voice.VoiceStandbyState
import org.json.JSONObject

/** 超级岛 progressInfo 纯 JSON 拼装，保证小岛与顶层字段 key 完全一致。 */
object FocusParamJson {
    const val VOICE_ISLAND_SECONDS = 300

    /** 待命和听写使用同一个语音通知，任务/确认信息及识别原文都不得写入岛。 */
    fun voiceLabel(voice: VoiceSnapshot, islandAvailable: Boolean): String? {
        if (!islandAvailable || !voice.enabled) return null
        return when (voice.state) {
            VoiceStandbyState.STANDBY -> "待命"
            VoiceStandbyState.WAKE_ACK, VoiceStandbyState.LISTENING_COMMAND -> "在听"
            else -> null
        }
    }

    fun voice(label: String, logo: String, sequence: Long): String {
        val pic = JSONObject().put("type", 1).put("pic", logo)
        val title = "小 D · 语音$label"
        val text = if (label == "待命") "说「小 D 小 D」唤醒" else "正在听你的指令"
        val left = JSONObject().put("type", 1).put("picInfo", pic)
            .put("textInfo", JSONObject().put("title", "小 D").put("content", "离线语音"))
        val right = JSONObject().put("title", label).put("color", "#F8FAFC")
        val island = JSONObject()
            .put("islandProperty", 1)
            .put("islandTimeout", VOICE_ISLAND_SECONDS)
            .put("highlightColor", "#818CF8")
            .put("bigIslandArea", JSONObject().put("imageTextInfoLeft", left).put("textInfo", right))
            .put("smallIslandArea", JSONObject().put("picInfo", pic).put("textInfo", right))
        val v2 = JSONObject()
            .put("protocol", 1).put("enableFloat", true).put("updatable", true)
            .put("notifyId", "xiaod_voice").put("sequence", sequence)
            .put("timeout", 15) // 焦点卡单位为分钟，islandTimeout 单位为秒。
            .put("ticker", title).put("tickerPic", logo)
            .put("aodTitle", title).put("aodPic", logo).put("picInfo", pic)
            .put("baseInfo", JSONObject().put("type", 2).put("title", title)
                .put("content", text).put("showDivider", false))
            .put("param_island", island)
        return JSONObject().put("param_v2", v2).toString()
    }

    const val KEY_PROGRESS = "progress"
    const val KEY_PROGRESS_MAX = "progressMax"
    const val KEY_COLOR_REACH = "colorReach"
    const val KEY_COLOR_UNREACH = "colorUnReach"

    fun progressInfo(
        progress: Int,
        colorReach: String,
        colorUnReach: String,
    ): JSONObject = JSONObject()
        .put(KEY_PROGRESS, progress)
        .put(KEY_PROGRESS_MAX, 100)
        .put(KEY_COLOR_REACH, colorReach)
        .put(KEY_COLOR_UNREACH, colorUnReach)
}
