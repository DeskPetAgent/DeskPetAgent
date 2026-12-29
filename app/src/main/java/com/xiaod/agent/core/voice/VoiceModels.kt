package com.xiaod.agent.core.voice

import com.xiaod.agent.core.model.ConfirmationRequest
import com.xiaod.agent.core.model.TaskSnapshot
import java.util.Locale

/**
 * 方向二语音输入状态。
 *
 * 语音只做两件事：
 * 1) 唤醒（「小 D 小 D」）或输入栏直接点按麦克风后口述指令，交给 AgentEngine.submitUserMessage；
 * 2) 任务进入待确认后，TTS 播报收件人与正文并提示用户**手动点击**屏幕或通知栏确认（不支持语音确认）。
 */
enum class VoiceStandbyState(val label: String, val shortLabel: String) {
    OFF("语音待命已关闭", "已关闭"),
    STARTING("正在开启语音待命", "启动中"),
    STANDBY("语音待命 · 说「小 D 小 D」", "待命"),
    WAKE_ACK("在呢，请说指令", "在呢"),
    LISTENING_COMMAND("正在听你的指令", "在听"),
    PROCESSING("正在处理语音指令", "处理中"),
    AWAITING_CONFIRM_SPEAKING("正在播报待确认内容", "播报中"),
    PAUSED_LOCKED("锁屏已暂停采集", "锁屏暂停"),
    STOPPED_PERMISSION_REVOKED("麦克风权限已撤回", "权限撤回"),
    STOPPED_UNAVAILABLE("本机未提供端侧识别", "端侧不可用"),
    STOPPED_BACKGROUND_RESTRICTED("系统限制后台麦克风", "需重开"),
    ERROR("语音待命异常", "异常"),
    ;

    val isServiceActive: Boolean get() = this != OFF

    /** 当前是否应该持有识别引擎/麦克风。 */
    val isCapturing: Boolean
        get() = this == STANDBY || this == LISTENING_COMMAND

    val isSpeaking: Boolean
        get() = this == WAKE_ACK || this == AWAITING_CONFIRM_SPEAKING

    /** 已开启且正在工作/等待指令的操作态；用于避免重复点击重置唤醒流程。 */
    val isOperational: Boolean
        get() = this == STARTING ||
            this == STANDBY ||
            this == WAKE_ACK ||
            this == LISTENING_COMMAND ||
            this == PROCESSING ||
            this == AWAITING_CONFIRM_SPEAKING

    /** 红色/受限终止态：必须释放麦克风 FGS，只保留普通通知，等待用户明确点「重开待命」。 */
    val isTerminalStop: Boolean
        get() = this == STOPPED_PERMISSION_REVOKED ||
            this == STOPPED_UNAVAILABLE ||
            this == STOPPED_BACKGROUND_RESTRICTED ||
            this == ERROR
}

data class VoiceSnapshot(
    val state: VoiceStandbyState = VoiceStandbyState.OFF,
    val enabled: Boolean = false,
    val message: String = "",
    val taskId: String? = null,
    val confirmationId: String? = null,
    val updatedAt: Long = 0L,
) {
    val isCapturing: Boolean get() = state.isCapturing
    val isActive: Boolean get() = state != VoiceStandbyState.OFF
    val canStop: Boolean get() = state != VoiceStandbyState.OFF
}

enum class VoiceEvent {
    START,
    READY,
    DIRECT_LISTEN,
    WAKE,
    ACK_DONE,
    COMMAND_SUBMITTED,
    CONFIRMATION_PENDING,
    CONFIRM_ANNOUNCED,
    SCREEN_OFF,
    USER_PRESENT,
    PERMISSION_REVOKED,
    UNAVAILABLE,
    BACKGROUND_RESTRICTED,
    STOP,
    ERROR,
}

/** 纯状态迁移，供控制器与单测共享；控制器所有状态转换统一经过此函数，不旁路。 */
object VoiceStateMachine {
    // 注：OFF 下首次点开启且无权限也依赖 PERMISSION_REVOKED -> STOPPED_PERMISSION_REVOKED 显示红态授权引导。
    fun reduce(current: VoiceStandbyState, event: VoiceEvent): VoiceStandbyState = when (event) {
        VoiceEvent.STOP -> VoiceStandbyState.OFF

        VoiceEvent.PERMISSION_REVOKED -> VoiceStandbyState.STOPPED_PERMISSION_REVOKED

        VoiceEvent.UNAVAILABLE -> VoiceStandbyState.STOPPED_UNAVAILABLE

        VoiceEvent.BACKGROUND_RESTRICTED -> if (current == VoiceStandbyState.OFF) {
            VoiceStandbyState.OFF
        } else {
            VoiceStandbyState.STOPPED_BACKGROUND_RESTRICTED
        }

        VoiceEvent.START -> when (current) {
            VoiceStandbyState.OFF,
            VoiceStandbyState.STOPPED_PERMISSION_REVOKED,
            VoiceStandbyState.STOPPED_UNAVAILABLE,
            VoiceStandbyState.STOPPED_BACKGROUND_RESTRICTED,
            VoiceStandbyState.ERROR,
            -> VoiceStandbyState.STARTING

            else -> current
        }

        VoiceEvent.READY -> when (current) {
            VoiceStandbyState.STARTING,
            VoiceStandbyState.STANDBY,
            VoiceStandbyState.PAUSED_LOCKED,
            VoiceStandbyState.STOPPED_BACKGROUND_RESTRICTED,
            VoiceStandbyState.LISTENING_COMMAND,
            VoiceStandbyState.PROCESSING,
            VoiceStandbyState.AWAITING_CONFIRM_SPEAKING,
            VoiceStandbyState.ERROR,
            -> VoiceStandbyState.STANDBY

            else -> current
        }

        VoiceEvent.DIRECT_LISTEN -> when (current) {
            VoiceStandbyState.OFF,
            VoiceStandbyState.STARTING,
            VoiceStandbyState.STANDBY,
            VoiceStandbyState.PAUSED_LOCKED,
            VoiceStandbyState.STOPPED_BACKGROUND_RESTRICTED,
            VoiceStandbyState.ERROR,
            -> VoiceStandbyState.LISTENING_COMMAND

            else -> current
        }

        VoiceEvent.WAKE -> when (current) {
            VoiceStandbyState.STANDBY,
            VoiceStandbyState.LISTENING_COMMAND,
            -> VoiceStandbyState.WAKE_ACK

            else -> current
        }

        VoiceEvent.ACK_DONE -> if (current == VoiceStandbyState.WAKE_ACK) {
            VoiceStandbyState.LISTENING_COMMAND
        } else {
            current
        }

        VoiceEvent.COMMAND_SUBMITTED -> if (current != VoiceStandbyState.OFF) {
            VoiceStandbyState.PROCESSING
        } else {
            current
        }

        VoiceEvent.CONFIRMATION_PENDING -> when (current) {
            VoiceStandbyState.PROCESSING,
            VoiceStandbyState.STANDBY,
            VoiceStandbyState.LISTENING_COMMAND,
            VoiceStandbyState.WAKE_ACK,
            -> VoiceStandbyState.AWAITING_CONFIRM_SPEAKING

            else -> current
        }

        VoiceEvent.CONFIRM_ANNOUNCED -> when (current) {
            VoiceStandbyState.AWAITING_CONFIRM_SPEAKING,
            VoiceStandbyState.PROCESSING,
            -> VoiceStandbyState.STANDBY

            else -> current
        }

        VoiceEvent.SCREEN_OFF -> when {
            current == VoiceStandbyState.OFF || current.isTerminalStop -> current
            else -> VoiceStandbyState.PAUSED_LOCKED
        }

        VoiceEvent.USER_PRESENT -> when (current) {
            VoiceStandbyState.PAUSED_LOCKED,
            -> VoiceStandbyState.STARTING

            else -> current
        }

        VoiceEvent.ERROR -> if (current == VoiceStandbyState.OFF) {
            VoiceStandbyState.OFF
        } else {
            VoiceStandbyState.ERROR
        }
    }
}

enum class VoiceConfirmationIntent {
    CONFIRM,
    REJECT,
    CANCEL,
    NONE,
}

/**
 * 端侧识别结果到命令/确认意图的纯函数。
 *
 * 1. 唤醒词必须在一句里出现两次（「小 D / 小滴 / 小迪 / 小弟 / 小第」）；
 * 2. 确认语义解析保持「否定词/消极结构绝对优先于确认词」（例如「不要确认发送」「先别确认执行」必判 REJECT）；
 * 3. strict 模式下禁止单次唤醒词兜底，只接受明确复述目标/正文或句子开头的完整双唤醒前缀（「小D小D，发吧」）；
 * 4. 产品交互已限定确认只能手动点击，[VoiceConfirmationGate] 默认拒绝一切语音确认路径。
 */
object VoiceCommandParser {
    private val wakeAliases = listOf("小d", "小滴", "小迪")
    private val homophoneWakeAliases = listOf("小弟", "小第")
    private val allWakeTokens = wakeAliases + homophoneWakeAliases
    private val rejectedPhrases = listOf(
        "不要确认",
        "先别确认",
        "别确认",
        "不用确认",
        "不需要确认",
        "不要执行",
        "先别执行",
        "别执行",
        "不用执行",
        "不需要执行",
        "不发了",
        "不发送",
        "不要发",
        "不用发",
        "不需要发",
        "先别发",
        "别发",
        "暂不发",
        "暂不发送",
        "先不发",
        "不发",
        "算了",
        "不要了",
        "不用了",
        "取消发送",
        "拒绝执行",
        "拒绝",
    )
    private val negativeActionRegex = Regex(
        """(?:不要|不用|不需要|不必|不能|不可以|不可|别|先别|暂不|停止|放弃|别再).*(?:确认|发送|执行|发)""",
    )
    private val cancelPhrases = listOf("取消", "停止", "结束待命")
    private val confirmPhrases = listOf(
        "发吧",
        "发把",
        "发罢",
        "发送吧",
        "可以发",
        "发出去",
        "发送",
        "确认发送",
        "确认执行",
        "确认发吧",
        "确认发把",
    )
    private val punctuation = "，。！？、；：,.!?;:\"“”‘’（）()【】[]{}<>《》-"
    private val leadingDoubleWakeRegex = Regex(
        "^(?:${allWakeTokens.joinToString("|") { Regex.escape(it) }}){2}",
    )

    fun normalize(raw: String): String = raw
        .lowercase(Locale.ROOT)
        .replace(Regex("[\\s\\u3000]"), "")
        .filterNot { it in punctuation }

    fun wakeCount(raw: String): Int {
        val text = normalize(raw)
        return allWakeTokens.sumOf { alias -> countOccurrences(text, alias) }
    }

    fun hasWakeWord(raw: String): Boolean = wakeCount(raw) >= 2

    fun hasLeadingWakeWord(raw: String): Boolean =
        leadingDoubleWakeRegex.containsMatchIn(normalize(raw))

    /** 去掉唤醒词与首尾标点；只剩唤醒词时返回 null，避免创建脏任务。 */
    fun cleanCommand(raw: String): String? {
        var text = raw.trim()
        wakeAliases.forEach { alias ->
            text = text.replace(Regex(Regex.escape(alias), RegexOption.IGNORE_CASE), "")
        }
        val escapedPunctuation = punctuation.map { Regex.escape(it.toString()) }.joinToString("")
        homophoneWakeAliases.forEach { alias ->
            val doubled = Regex("${Regex.escape(alias)}[\\s$escapedPunctuation]*${Regex.escape(alias)}")
            text = text.replace(doubled, "")
            val leading = Regex("^(?:${Regex.escape(alias)})[\\s$escapedPunctuation]*")
            text = text.replace(leading, "")
        }
        text = text.trim { it.isWhitespace() || it in punctuation }
        if (text.isBlank()) return null
        if (normalize(text).isBlank()) return null
        return text
    }

    // 双唤醒只表明可以听下一句。ASR 的 Final（包括长句）本身不代表用户要求提交。
    private val wakePrefix = Regex("""^(?:小\s*[dD滴迪弟第][\s\p{P}…]*)+""")
    private const val fillers = "嗯唔呃额啊哦噢呀哎诶喂唉"
    private val shortRequests = setOf(
        "停", "停止", "暂停", "继续", "返回", "取消", "重试", "重来", "再说一遍",
        "你好", "在吗", "你是谁", "为什么", "天气", "时间", "日期", "日程", "待办",
    )
    private val requestPrefixes = listOf(
        "帮我", "帮忙", "替我", "请帮我", "麻烦你", "我想问", "请问", "告诉我", "能不能帮我", "你能帮我",
        "打开", "查看", "查一下", "查查", "搜索", "导航到", "提醒我", "设置闹钟", "新建", "播放",
        "翻译", "解释", "总结", "写一个", "写一段", "介绍一下", "算一下", "讲个", "说一下",
    )
    private val questionPrefixes = listOf("什么是", "怎么", "如何", "为什么", "你能做", "什么时候")
    private val everydayQuestion = Regex(
        """(?:现在|今天|明天|后天)?(?:几点(?:钟)?(?:了)?|星期几|周几|几月几号|几号|天气(?:怎么样|如何)?|会下雨吗)""",
    )
    private val messageRequest = Regex(
        """(?:给.{1,16}(?:发|回)(?:一?[个条])?(?:消息|微信|短信|信息).*|回复?.{1,16}说.+)""",
    )
    private val standaloneRefusal = Regex(
        """(?:先|暂时)?(?:别|不|不要|不用|不需要|拒绝|取消)(?:确认)?(?:发送|执行|发)(?:了|吧)?""",
    )

    internal fun automaticCommand(finalText: String): String? {
        val command = cleanCommand(finalText.trimStart().replaceFirst(wakePrefix, "")) ?: return null
        // 只用归一化文本判断意图，不改写提交给任务引擎的内容。自由口述仍可点麦克风手动发送。
        val key = normalize(command).filter { it.isLetterOrDigit() }.trim { it in fillers }
        if (key in shortRequests || everydayQuestion.matches(key) || messageRequest.matches(key)) return command
        // 「如何取消发送」是提问，不能把其中的操作词当成独立的审批口令。
        if (questionPrefixes.any { key.startsWith(it) && key.length > it.length }) return command
        val prefix = requestPrefixes.firstOrNull { key.startsWith(it) } ?: return null
        val body = key.removePrefix(prefix).trim { it in fillers }
        if (body.isEmpty() || body in allWakeTokens || body in confirmPhrases || body in rejectedPhrases ||
            body == "确认" || body == "确定" || body == "不是" || standaloneRefusal.matches(body)
        ) return null
        return command
    }

    fun parseConfirmation(
        raw: String,
        target: String = "",
        content: String = "",
        strictContext: Boolean = false,
    ): VoiceConfirmationIntent {
        val text = normalize(raw)
        if (text.isBlank()) return VoiceConfirmationIntent.NONE
        if (rejectedPhrases.any { text.contains(normalize(it)) } || negativeActionRegex.containsMatchIn(text)) {
            return VoiceConfirmationIntent.REJECT
        }
        if (cancelPhrases.any { text.contains(normalize(it)) }) {
            return VoiceConfirmationIntent.CANCEL
        }
        if (confirmPhrases.none { text.contains(normalize(it)) }) {
            return VoiceConfirmationIntent.NONE
        }
        if (strictContext) {
            val contextTokens = listOf(target, content)
                .map(::normalize)
                .filter { it.isNotBlank() }
            val hasContext = contextTokens.any { text.contains(it) } || hasLeadingWakeWord(raw)
            if (!hasContext) return VoiceConfirmationIntent.NONE
        }
        return VoiceConfirmationIntent.CONFIRM
    }

    private fun countOccurrences(text: String, token: String): Int {
        var from = 0
        var count = 0
        while (from < text.length) {
            val index = text.indexOf(token, from)
            if (index < 0) break
            count++
            from = index + token.length
        }
        return count
    }
}

/**
 * TTS 播完到重新开麦之间的固定护窗（450ms）。
 * 依据：实机扬声器尾音混响与 AudioRecord 环形缓冲约 180-320ms，取 450ms 保证在呢/复述尾音
 * 不会立即回流进入下一轮 KWS/ASR。
 */
object VoiceEchoGuard {
    const val POST_TTS_GUARD_MS = 450L

    fun guardUntil(ttsEndedAt: Long): Long =
        if (ttsEndedAt <= 0L) 0L else ttsEndedAt + POST_TTS_GUARD_MS

    fun canListen(now: Long, echoGuardUntil: Long): Boolean = now >= echoGuardUntil
}

/**
 * 确认播报外放谓词（纯 Kotlin）：
 * 锁屏、非交互（熄屏）、暂停/关闭/异常/停止态一律不外放 TTS，避免锁屏盲播敏感内容。
 */
fun canSpeakConfirmationAloud(
    state: VoiceStandbyState,
    isKeyguardLocked: Boolean,
    isInteractive: Boolean,
): Boolean {
    if (isKeyguardLocked || !isInteractive) return false
    return when (state) {
        VoiceStandbyState.OFF,
        VoiceStandbyState.PAUSED_LOCKED,
        VoiceStandbyState.STOPPED_PERMISSION_REVOKED,
        VoiceStandbyState.STOPPED_UNAVAILABLE,
        VoiceStandbyState.STOPPED_BACKGROUND_RESTRICTED,
        VoiceStandbyState.ERROR,
        -> false

        else -> true
    }
}

/** 语音播报时锁定的动作身份。 */
data class VoiceConfirmationBinding(
    val taskId: String,
    val confirmationId: String,
    val actionFingerprint: String,
    val target: String,
    val content: String,
)

data class VoiceGateResult(
    val allowed: Boolean,
    val reason: String,
)

/**
 * 语音确认门禁。
 *
 * 按安全边界要求：确认只能通过手动点击屏幕/通知栏卡片完成，永远禁止通过语音识别触发确认。
 */
object VoiceConfirmationGate {
    const val MANUAL_TAP_ONLY_POLICY = true

    fun check(
        snapshot: TaskSnapshot,
        binding: VoiceConfirmationBinding?,
        state: VoiceStandbyState,
        now: Long,
        echoGuardUntil: Long,
    ): VoiceGateResult {
        if (snapshot.confirmation?.uncertainRecovery == true) {
            return VoiceGateResult(false, "中断未知动作必须回应用内核对，语音不可确认")
        }
        return VoiceGateResult(false, "安全边界：确认仅支持手动点击，不支持语音识别确认")
    }
}

object VoiceTtsScripts {
    fun ack(): String = "在呢，请说指令。"

    fun confirmation(confirmation: ConfirmationRequest): String {
        val target = confirmation.actionTarget.ifBlank { "指定对象" }.take(40)
        val content = confirmation.actionContent
            .ifBlank { confirmation.actionSummary }
            .take(80)
        return "已准备：给$target 发送「$content」。请手动点击屏幕或通知栏卡片确认，确认不支持语音触发。"
    }

    fun confirmationUnavailable(): String = "请在屏幕或通知栏确认卡里手动点击确认。"

    /** 清理 Markdown 标记供用户手动点选朗读，并限长在系统 TTS 单次输入安全范围内。 */
    fun stripMarkdownForSpeech(raw: String, maxChars: Int = 3_600): String {
        val cleaned = raw
            .replace(Regex("```[\\s\\S]*?```"), "（代码片段略）")
            .replace(Regex("`([^`]+)`"), "$1")
            .replace(Regex("!\\[([^\\]]*)]\\([^)]+\\)"), "$1")
            .replace(Regex("\\[([^\\]]+)]\\([^)]+\\)"), "$1")
            .replace(Regex("(?m)^\\s{0,3}#{1,6}\\s+"), "")
            .replace(Regex("(?m)^\\s*>\\s?"), "")
            .replace(Regex("(?m)^\\s*[-*+]\\s+"), "")
            .replace(Regex("(?m)^\\s*[-*_]{3,}\\s*$"), "")
            .replace(Regex("\\*\\*|__|~~"), "")
            .replace(Regex("\\s{2,}"), " ")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
        return if (cleaned.length <= maxChars) cleaned else cleaned.take(maxChars)
    }
}
