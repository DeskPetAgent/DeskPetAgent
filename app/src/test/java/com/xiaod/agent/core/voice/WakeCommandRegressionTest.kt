package com.xiaod.agent.core.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WakeCommandRegressionTest {
    @Test
    fun bareCorrectionDoesNotOpenAFollowUp() {
        for (text in listOf("不是", "不 是。", "嗯，不是啊", "小 D，小 D，不是", "小弟小第， 不是的…")) {
            assertNull(text, VoiceCommandParser.automaticCommand(text))
        }
    }

    @Test
    fun wakeTailsAndFillersStayLocal() {
        for (text in listOf("", "……", "小 D", "小滴 小 迪", "啊嗯呃", "小 d，小 d！嗯…", "那个", "哦，好吧")) {
            assertNull(text, VoiceCommandParser.automaticCommand(text))
        }
    }

    @Test
    fun bareApprovalsAndRefusalsAreNotNewPrompts() {
        for (text in listOf("发吧", "确认", "小D小D，确认发送！", "不要确认发送", "先别确认执行", "不发了")) {
            assertNull(text, VoiceCommandParser.automaticCommand(text))
        }
    }

    @Test
    fun validShortCommandsAndQuestionsStillWork() {
        for (text in listOf("停", "暂停", "继续", "几点", "天气", "返回", "取消", "你好", "为什么")) {
            assertEquals(text, text, VoiceCommandParser.automaticCommand(text))
        }
    }

    @Test
    fun directedSentencesAreNotSubstringFiltered() {
        for (text in listOf("帮我改一下，不是明天，是后天", "如何取消发送", "帮我给小弟发消息", "解释一下 API 37")) {
            assertEquals(text, text, VoiceCommandParser.automaticCommand("小 D，小 D，" + text))
        }
    }

    @Test
    fun ambientSentencesAreNotCommandsRegardlessOfLength() {
        for (text in listOf("今天我在楼下等你回家", "这个我也不太清楚", "他说帮我看看", "不是明天，是后天", "今天天气很好")) {
            assertNull(text, VoiceCommandParser.automaticCommand(text))
            assertEquals(text, VoiceCommandParser.cleanCommand(text))
        }
    }

    @Test
    fun incompleteAndApprovalOnlyRequestsStayLocal() {
        for (text in listOf("帮我", "请帮我", "帮我确认发送", "麻烦你确认", "帮我发吧", "帮我不要确认发送")) {
            assertNull(text, VoiceCommandParser.automaticCommand(text))
        }
    }

    @Test
    fun handsFreeQuestionsAndStandardMessageCommandsSurvive() {
        for (text in listOf("现在几点", "今天星期几", "明天天气怎么样", "帮我回妈妈，说吃过了", "给妈妈发消息", "回复妈妈说吃过了", "打开微信")) {
            assertEquals(text, text, VoiceCommandParser.automaticCommand(text))
        }
    }

    @Test
    fun manualTextDoesNotUseTheWakeFilter() {
        assertEquals("不是", VoiceCommandParser.cleanCommand("不是"))
        assertEquals("嗯", VoiceCommandParser.cleanCommand("嗯"))
        assertEquals("不要确认发送", VoiceCommandParser.cleanCommand("不要确认发送"))
    }
}
