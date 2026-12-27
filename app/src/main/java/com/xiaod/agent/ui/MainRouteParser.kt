package com.xiaod.agent.ui

import java.net.URI

sealed interface MainRoute {
    data object ReopenVoice : MainRoute
    data object VoiceCurrent : MainRoute
    data class OpenTask(val taskId: String) : MainRoute
    data object DefaultOpen : MainRoute
}

const val ACTION_VOICE_REOPEN_ROUTE = "com.xiaod.agent.action.VOICE_REOPEN"
private const val MAX_TASK_ID_LENGTH = 128

/**
 * 纯 Kotlin 路由解析（不依赖 android.net.Uri / Intent，可直接 JVM 单测）。
 *
 * 优先级：VOICE_REOPEN action > EXTRA_TASK_ID > data URI 最后一段。
 * 非 String / 超长 extra 安全忽略不抛异常；data 最后一段为 current 表示语音通知正文，
 * reopen 为防御旧构造不当作 taskId。
 */
fun parseMainRoute(action: String?, dataString: String?, rawTaskExtra: Any?): MainRoute {
    if (action == ACTION_VOICE_REOPEN_ROUTE) return MainRoute.ReopenVoice

    val extraTaskId = (rawTaskExtra as? String)
        ?.trim()
        ?.takeIf { it.isNotEmpty() && it.length <= MAX_TASK_ID_LENGTH }
    if (extraTaskId != null) return MainRoute.OpenTask(extraTaskId)

    val uri = dataString?.let { raw -> runCatching { URI(raw) }.getOrNull() }
    val lastSegment = uri?.let { parsed ->
        val path = parsed.path ?: parsed.schemeSpecificPart
        path?.trimEnd('/')
            ?.substringAfterLast('/')
            ?.takeIf { it.isNotEmpty() }
    }
    val taskId = lastSegment?.takeIf {
        it.length <= MAX_TASK_ID_LENGTH && it != "current" && it != "reopen"
    }
    if (taskId != null) return MainRoute.OpenTask(taskId)
    if (lastSegment == "current") return MainRoute.VoiceCurrent
    return MainRoute.DefaultOpen
}
