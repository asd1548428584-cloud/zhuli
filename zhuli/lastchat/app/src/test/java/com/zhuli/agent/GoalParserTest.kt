package com.zhuli.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批次3：目标解析（启发式、离线可用）。
 */
class GoalParserTest {

    private val now = 1_700_000_000_000L // 固定基准，保证测试稳定

    @Test fun `无信号的目标保持默认值`() {
        val s = GoalParser.parse("帮我查一下快递", now)
        assertEquals(0L, s.deadline)
        assertEquals("normal", s.priority)
        assertTrue(s.constraints.isEmpty())
        assertTrue(s.openQuestions.isEmpty())
    }

    @Test fun `紧急优先级被识别`() {
        val s = GoalParser.parse("马上帮我把报告整理好", now)
        assertEquals("urgent", s.priority)
    }

    @Test fun `不急优先级被识别`() {
        val s = GoalParser.parse("不急，有空再说", now)
        assertEquals("low", s.priority)
    }

    @Test fun `明确日期期限被提取`() {
        val s = GoalParser.parse("12月25日前买好礼物", now)
        assertTrue("应有期限", s.deadline > 0)
    }

    @Test fun `尽快被识别为今天内`() {
        val s = GoalParser.parse("尽快把文件整理好", now)
        assertTrue("尽快应有期限", s.deadline > 0)
    }

    @Test fun `本地约束被提取`() {
        val s = GoalParser.parse("只在本机帮我整理照片，别联网", now)
        assertTrue("应有本地约束", s.constraints.any { it.contains("本机") })
    }

    @Test fun `不花钱约束被提取`() {
        val s = GoalParser.parse("帮我规划一次旅行，别花钱", now)
        assertTrue("应有费用约束", s.constraints.any { it.contains("费用") })
    }

    @Test fun `隐私约束被提取`() {
        val s = GoalParser.parse("整理我的账单，隐私优先", now)
        assertTrue("应有隐私约束", s.constraints.any { it.contains("隐私") })
    }

    @Test fun `安排缺对象时追问`() {
        val s = GoalParser.parse("帮我安排一下", now)
        assertTrue("应追问安排什么", s.openQuestions.isNotEmpty())
    }

    @Test fun `具体安排不追问`() {
        val s = GoalParser.parse("帮我安排周五的生日提醒", now)
        assertTrue("具体安排不应追问", s.openQuestions.isEmpty())
    }

    @Test fun `短指代无近期目标时追问`() {
        val s = GoalParser.parse("它呢", now, recentGoals = emptyList())
        assertTrue("无上下文应追问", s.openQuestions.isNotEmpty())
    }

    @Test fun `短指代有近期目标时不追问`() {
        val s = GoalParser.parse("它呢", now, recentGoals = listOf("帮我查一下快递"))
        assertTrue("有上下文不应追问", s.openQuestions.isEmpty())
    }
}
