package com.zhuli.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * C3 P1-2：审批语句必须**严格完整匹配** —— 讨论、疑问、条件、否定都不能触发批准。
 */
class ZhuliApprovalSemanticsTest {

    // ---------------------------------------------------------------- 明确批准

    @Test
    fun `完整批准词被识别`() {
        assertEquals(true, ZhuliAgentChat.parseApproval("允许"))
        assertEquals(true, ZhuliAgentChat.parseApproval("同意"))
        assertEquals(true, ZhuliAgentChat.parseApproval("批准"))
        assertEquals(true, ZhuliAgentChat.parseApproval("确认执行"))
        assertEquals(true, ZhuliAgentChat.parseApproval("允许执行"))
        // 带句末标点等价
        assertEquals(true, ZhuliAgentChat.parseApproval("允许。"))
    }

    @Test
    fun `完整拒绝词被识别`() {
        assertEquals(false, ZhuliAgentChat.parseApproval("拒绝"))
        assertEquals(false, ZhuliAgentChat.parseApproval("不同意"))
        assertEquals(false, ZhuliAgentChat.parseApproval("取消"))
        assertEquals(false, ZhuliAgentChat.parseApproval("不允许"))
    }

    @Test
    fun `带任务号的审批被识别`() {
        assertEquals(true, ZhuliAgentChat.parseApproval("允许 abcd1234"))
        assertEquals(false, ZhuliAgentChat.parseApproval("拒绝 abcd1234"))
    }

    // ---------------------------------------------------------------- 反例：不得批准

    @Test
    fun `讨论性质的说法不批准`() {
        assertNull("可以考虑一下", ZhuliAgentChat.parseApproval("可以考虑一下"))
        assertNull("确认一下地址", ZhuliAgentChat.parseApproval("确认一下地址"))
        assertNull("我同意这个思路但先别执行", ZhuliAgentChat.parseApproval("我同意这个思路，但先别执行"))
        assertNull("允许我再看看吗", ZhuliAgentChat.parseApproval("允许我再看看吗"))
    }

    @Test
    fun `否定与取消不批准`() {
        assertNull("不允许执行", ZhuliAgentChat.parseApproval("不允许执行"))
        assertNull("取消批准", ZhuliAgentChat.parseApproval("取消批准"))
        assertNull("先别执行", ZhuliAgentChat.parseApproval("先别执行"))
    }

    @Test
    fun `疑问句不批准`() {
        assertNull("允许吗", ZhuliAgentChat.parseApproval("允许吗"))
        assertNull("同意？", ZhuliAgentChat.parseApproval("同意？"))
    }

    @Test
    fun `完全无关的话不是审批语句`() {
        assertNull(ZhuliAgentChat.parseApproval("今天天气不错"))
        assertNull(ZhuliAgentChat.parseApproval("我的取件码是多少"))
        assertNull(ZhuliAgentChat.parseApproval(""))
    }
}