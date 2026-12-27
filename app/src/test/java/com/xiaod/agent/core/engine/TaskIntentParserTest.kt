package com.xiaod.agent.core.engine

import com.xiaod.agent.core.model.ConfirmationActionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskIntentParserTest {

    @Test
    fun `voice acceptance phrase maps to mom and content`() {
        val intent = TaskIntentParser.parse("帮我回妈妈，说吃过了")

        assertEquals("妈妈", intent.target)
        assertEquals("吃过了", intent.content)
        assertEquals(ConfirmationActionType.SEND_MESSAGE, intent.actionType)
        assertTrue(intent.summary.contains("妈妈"))
        assertTrue(intent.summary.contains("吃过了"))
    }

    @Test
    fun `wechat phrase keeps the same message identity`() {
        val intent = TaskIntentParser.parse("帮我给妈妈发微信，说吃过了")

        assertEquals("妈妈", intent.target)
        assertEquals("吃过了", intent.content)
        assertEquals(ConfirmationActionType.SEND_MESSAGE, intent.actionType)
    }

    @Test
    fun `explicit recipient is not eaten by trailing verb or overridden by secondary contact`() {
        val shortMsg = TaskIntentParser.parse("给小明发消息")
        assertEquals("小明", shortMsg.target)
        assertEquals(ConfirmationActionType.SEND_MESSAGE, shortMsg.actionType)

        val verboseMsg = TaskIntentParser.parse("给小明发送消息")
        assertEquals("小明", verboseMsg.target)
        assertEquals(ConfirmationActionType.SEND_MESSAGE, verboseMsg.actionType)

        val secondaryContact = TaskIntentParser.parse("给小明发送消息，妈妈也看")
        assertEquals("小明", secondaryContact.target)
        assertEquals(ConfirmationActionType.SEND_MESSAGE, secondaryContact.actionType)

        val replyMom = TaskIntentParser.parse("给妈妈回消息")
        assertEquals("妈妈", replyMom.target)
        assertEquals(ConfirmationActionType.SEND_MESSAGE, replyMom.actionType)

        val replyShortMom = TaskIntentParser.parse("回复一下妈妈")
        assertEquals("妈妈", replyShortMom.target)
        assertEquals(ConfirmationActionType.SEND_MESSAGE, replyShortMom.actionType)

        val replyXiaomingClause = TaskIntentParser.parse("给小明回条消息")
        assertEquals("小明", replyXiaomingClause.target)
        assertEquals(ConfirmationActionType.SEND_MESSAGE, replyXiaomingClause.actionType)
    }

    @Test
    fun `answer and phone callback phrases are not misclassified as send message`() {
        val answerMom = TaskIntentParser.parse("回答妈妈的问题")
        assertEquals(ConfirmationActionType.EXTERNAL_ACTION, answerMom.actionType)
        assertEquals("系统待办", answerMom.target)

        val callBack = TaskIntentParser.parse("给他回电话")
        assertEquals(ConfirmationActionType.EXTERNAL_ACTION, callBack.actionType)
        assertEquals("系统待办", callBack.target)
    }

    @Test
    fun `open app phrase is an app action with empty content`() {
        val intent = TaskIntentParser.parse("打开美团")

        assertEquals("美团", intent.target)
        assertEquals("", intent.content)
        assertEquals(ConfirmationActionType.OPEN_APP, intent.actionType)
    }

    @Test
    fun `message without a parsed contact keeps a safe placeholder`() {
        val intent = TaskIntentParser.parse("帮我回复一下")

        assertEquals("指定联系人", intent.target)
        assertEquals(ConfirmationActionType.SEND_MESSAGE, intent.actionType)
    }

    @Test
    fun `open wechat is an open app intent not a send message intent`() {
        val intent = TaskIntentParser.parse("打开微信")
        assertEquals(ConfirmationActionType.OPEN_APP, intent.actionType)
        assertEquals("微信", intent.target)
        assertEquals("", intent.content)
    }

    @Test
    fun `long sentence containing ate does not collapse content to template`() {
        val intent = TaskIntentParser.parse("给妈妈发微信，晚上吃过了，帮我留点饭")
        assertEquals(ConfirmationActionType.SEND_MESSAGE, intent.actionType)
        assertEquals("妈妈", intent.target)
        assertTrue(intent.content.contains("帮我留点饭"))
        assertTrue(intent.content.contains("晚上吃过了"))
    }

    @Test
    fun `name ending with action character is not truncated`() {
        val zhou = TaskIntentParser.parse("给周润发发微信，说早上好")
        assertEquals("周润发", zhou.target)
        assertEquals("早上好", zhou.content)
        assertEquals(ConfirmationActionType.SEND_MESSAGE, zhou.actionType)

        val zhang = TaskIntentParser.parse("给张说明发微信，说会议改期")
        assertEquals("张说明", zhang.target)
        assertEquals("会议改期", zhang.content)
        assertEquals(ConfirmationActionType.SEND_MESSAGE, zhang.actionType)
    }

    @Test
    fun `tell me phrase does not treat self as contact`() {
        val intent = TaskIntentParser.parse("给我说下午三点开会")
        assertEquals("指定联系人", intent.target)
        assertEquals("下午三点开会", intent.content)
    }

    @Test
    fun `nails phrase does not match removed single character contact`() {
        val intent = TaskIntentParser.parse("帮我把指甲剪短")
        assertEquals("系统待办", intent.target)
        assertEquals(ConfirmationActionType.EXTERNAL_ACTION, intent.actionType)
    }

    @Test
    fun `unpunctuated voice sentence cuts mid action phrase without eating recipient`() {
        val liLei = TaskIntentParser.parse("给李雷发消息说晚安")
        assertEquals("李雷", liLei.target)
        assertEquals("晚安", liLei.content)

        val zhangShuoMing = TaskIntentParser.parse("给张说明发消息说会议改期")
        assertEquals("张说明", zhangShuoMing.target)
        assertEquals("会议改期", zhangShuoMing.content)

        val zhou = TaskIntentParser.parse("给周润发说早上好")
        assertEquals("周润发", zhou.target)
        assertEquals("早上好", zhou.content)

        val zhang = TaskIntentParser.parse("给张说明说早上好")
        assertEquals("张说明", zhang.target)
        assertEquals("早上好", zhang.content)

        val wangFang = TaskIntentParser.parse("给王芳回微信说收到")
        assertEquals("王芳", wangFang.target)
        assertEquals("收到", wangFang.content)
    }

    @Test
    fun `unrelated task does not become a message`() {
        val intent = TaskIntentParser.parse("整理今天的会议纪要与待办")

        assertEquals(ConfirmationActionType.EXTERNAL_ACTION, intent.actionType)
        assertEquals("系统待办", intent.target)
    }
}
