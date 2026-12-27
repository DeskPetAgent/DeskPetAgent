package com.xiaod.agent.notify

import org.json.JSONObject

/** 超级岛 progressInfo 纯 JSON 拼装，保证小岛与顶层字段 key 完全一致。 */
object FocusParamJson {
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
