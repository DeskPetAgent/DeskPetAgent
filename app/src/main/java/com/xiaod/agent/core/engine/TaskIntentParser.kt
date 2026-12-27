package com.xiaod.agent.core.engine

import com.xiaod.agent.core.model.ConfirmationActionType

data class TaskIntent(
    val target: String,
    val content: String,
    val summary: String,
    val actionType: ConfirmationActionType,
)

/**
 * 文字和语音共用的任务意图解析。
 *
 * 先判消息意图并优先抽取语法上的显式收件人（如「给小明发消息，妈妈也看」中的「小明」），
 * 只有未解析出显式对象时才用已知联系人兜底，避免把后缀动作吃进目标或被副句联系人覆盖。
 */
object TaskIntentParser {
    private val knownContacts = listOf("妈妈", "爸爸")
    private val ignoredTargetWords = setOf(
        "我",
        "一下",
        "一条",
        "一个",
        "复",
        "个",
        "条",
        "位",
        "消息",
        "短信",
        "信息",
        "微信",
        "确认",
        "执行",
        "吧",
        "呢",
        "啊",
        "了",
        "吗",
    )
    private val leadingTargetFiller = Regex("""^(?:一下|一条|一个|复|个|条|位)+""")
    private val explicitTargetRegex = Regex(
        """(?:发给|回复给|回复|给|向|回)(?:一下|一条|一个|个|条|位)?([\u4e00-\u9fa5A-Za-z0-9_]{1,16})""",
    )
    // 句中多字明确动作短语前切（语音 ASR 常无标点，贪婪 {1,16} 会把动作词连同正文一起吞进目标）。
    private val midMultiActionCut = Regex(
        """(?:发送消息|发一条消息|发条消息|发个消息|发消息|发短信|发信息|发微信|回一条消息|回条消息|回个消息|回消息|回一条微信|回条微信|回个微信|回微信|回一条短信|回条短信|回个短信|回短信|回一条信息|回条信息|回个信息|回信息|告诉)(?:说)?.*$""",
    )
    // 后缀锚定 `$` 的动作尾词剥离：只从右往左剥离一次最长后缀，去掉单字 发/回/说 防误伤姓名。
    private val trailingActionSuffix = Regex(
        """(?:发送|发个|发一条|发条|一条消息|条消息|个消息|一条微信|条微信|微信消息|消息|短信|信息|微信)$""",
    )
    private val messageActionRegex = Regex(
        """(?:给|向|发给)[^，。！？,\n]{1,14}?(?:发消息|发一条消息|发条消息|发个消息|发短信|发信息|发微信|发|回一条消息|回条消息|回个消息|回消息|回条微信|回个微信|回微信|回条短信|回个短信|回短信|回条信息|回个信息|回信息|回一下|回个话|说|传话)""",
    )
    private val bareReplyKnownContactRegex = Regex(
        """(?:^|[，。！？,\s]|帮我|请)回(?:一下)?(?:妈妈|爸爸)(?=[，。！？,\s说消息微信短信信息]|$)""",
    )
    // 裸「微信」二字不再作为发消息 cue（「打开微信」必须是 OPEN_APP）；需与发/回/消息等动作搭配。
    private val explicitTextCueRegex = Regex(
        """发消息|发短信|发信息|发微信|回一条消息|回条消息|回个消息|回消息|回微信|回短信|回信息|微信消息|说吃过了""",
    )
    private val openAppRegex = Regex("""^打开\s*(.+)""")
    // 仅匹配「整句就是简短确认应答」的场景，长句里包含「吃过了」不再被截断成模板。
    private val shortReplyRegex = Regex(
        """^(?:帮我|请|麻烦)?(?:回|回复|发给|给)?[^，。！？,\s]{0,8}?(?:回|回复)?[，,]?\s*吃过了[。！!]?$""",
    )
    private val phoneCallPhraseRegex = Regex("""回电话|回电|回拨|打电话|拨打""")

    fun parse(prompt: String): TaskIntent {
        val clean = prompt.trim()
        val hasExplicitTextCue = explicitTextCueRegex.containsMatchIn(clean)
        val isPhoneCallOnly = !hasExplicitTextCue && phoneCallPhraseRegex.containsMatchIn(clean)
        val messageIntent = !isPhoneCallOnly && (
            hasExplicitTextCue ||
                clean.contains("发送") ||
                clean.contains("回复") ||
                messageActionRegex.containsMatchIn(clean) ||
                bareReplyKnownContactRegex.containsMatchIn(clean)
            )

        val explicitTarget = explicitTargetRegex.findAll(clean)
            .mapNotNull { match ->
                var candidateBody = match.groupValues.getOrNull(1).orEmpty()
                    .replace(leadingTargetFiller, "")
                    .replace(midMultiActionCut, "")
                // 裸「说」只在左侧至少 2 字且后面仍有正文时按最后一个「说」切（保护「张说明」「张说」等姓名）。
                val sayIndex = candidateBody.lastIndexOf("说")
                if (sayIndex >= 2 && sayIndex < candidateBody.length - 1) {
                    candidateBody = candidateBody.substring(0, sayIndex)
                }
                val rawCandidate = candidateBody
                    .replace(trailingActionSuffix, "")
                    .trim()
                    .trim('，', '。', '！', '？', ',', '.', ' ')
                    .take(12)
                // 「给我说下午三点开会」：候选以「我」开头且紧跟「说/告诉」时不是收件人。
                val strippedSelf = rawCandidate.removePrefix("我")
                val selfTalking = rawCandidate.startsWith("我") &&
                    (strippedSelf.startsWith("说") || strippedSelf.startsWith("告诉"))
                // 「回妈妈说吃过了」：已知联系人后紧跟动作/说话动词时，候选只保留联系人本身。
                val knownContactPrefix = knownContacts.firstOrNull { contact ->
                    rawCandidate.startsWith(contact) &&
                        rawCandidate.length > contact.length &&
                        rawCandidate[contact.length] in "说发回告"
                }
                val candidate = knownContactPrefix ?: rawCandidate
                candidate.takeIf {
                    it.isNotBlank() && it !in ignoredTargetWords && !selfTalking
                }
            }
            .firstOrNull()
            .orEmpty()

        val parsedTarget = explicitTarget.ifBlank {
            knownContacts.firstOrNull { clean.contains(it) }.orEmpty()
        }

        val parsedContent = when {
            clean.contains("说") -> clean.substringAfterLast("说")
                .trim()
                .trim('，', '。', '！', '？', ' ')
                .take(80)

            shortReplyRegex.matches(clean) -> "吃过了"
            else -> clean.take(80)
        }
        val openAppMatch = openAppRegex.find(clean)
        val isOpenApp = !messageIntent && openAppMatch != null
        val target = when {
            messageIntent -> parsedTarget.ifBlank { "指定联系人" }
            isOpenApp -> openAppMatch!!.groupValues[1].trim().take(24).ifBlank { "目标应用" }
            else -> "系统待办"
        }
        val content = if (messageIntent) parsedContent else if (isOpenApp) "" else clean.take(80)
        val summary = when {
            messageIntent -> "向「$target」发送「$content」"
            isOpenApp -> "打开「$target」并停在可操作页面"
            else -> "把整理结果写入系统待办（模拟外部写入）"
        }
        return TaskIntent(
            target = target,
            content = content,
            summary = summary,
            actionType = when {
                messageIntent -> ConfirmationActionType.SEND_MESSAGE
                isOpenApp -> ConfirmationActionType.OPEN_APP
                else -> ConfirmationActionType.EXTERNAL_ACTION
            },
        )
    }
}
