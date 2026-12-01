package com.zhuli.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 主聊天 Agent 桥接的**纯函数**部分测试。
 *
 * 覆盖两个最容易出错的边界（用户点名 C + B）：
 * - 普通闲聊不能被误判成 Agent 任务（否则每次聊天都变多步循环）；
 * - 「允许 / 拒绝 [任务号]」的解析必须精确，多任务时才能对应到正确任务。
 *
 * handleApproval 的持久化恢复依赖 Android Context / Koin，放在真机与模拟器阶段验，
 * 这里只钉住纯逻辑，不假装测了不该测的东西。
 */
class ZhuliAgentChatTest {

    @Test
    fun `普通闲聊不进 Agent`() {
        val chats = listOf(
            "你好",
            "今天天气怎么样",
            "给我讲个笑话",
            "1+1等于几",
            "帮我翻译这句话",
        )
        for (c in chats) {
            assertFalse("闲聊被误判成 Agent 任务：$c", ZhuliAgentChat.needsAgent(c))
        }
    }

    @Test
    fun `明确的本地数据查询与写操作才进 Agent`() {
        assertTrue("提醒创建应进 Agent", ZhuliAgentChat.needsAgent("提醒我明天九点开会"))
        assertTrue("记住类写操作应进 Agent", ZhuliAgentChat.needsAgent("记住我的住址是朝阳区"))
        assertTrue("查本地数据应进 Agent", ZhuliAgentChat.needsAgent("帮我查一下我的快递到哪了"))
    }

    /**
     * 批次5：分享进来的内容必须能被问出来。
     * 这些句子都是用户真实会说的形态（口语疑问 + 指代），必须进 Agent 才能真查库。
     */
    @Test
    fun `分享内容的口语提问会进 Agent`() {
        val asks = listOf(
            "我刚分享的链接讲了啥？",
            "刚才分享的内容是什么？",
            "我分享过哪些链接？",
            "帮我看看刚才那个网页。",
            "我刚才分享的文章讲了什么？",
            "之前分享的那篇文章说了啥",
        )
        for (a in asks) {
            assertTrue("应进 Agent 去查库：$a", ZhuliAgentChat.needsAgent(a))
        }
    }

    /**
     * 反面：句子里出现"分享""链接"只是陈述，不是在问数据 —— 不能拖进多步循环。
     */
    @Test
    fun `提到分享或链接的陈述句不误进 Agent`() {
        val chats = listOf(
            "我把这个分享给你了",
            "这个链接在这里",
            "链接发你了",
            "我把文章转给你了",
            "这篇文章写得不错",
            "今天好累啊",
        )
        for (c in chats) {
            assertFalse("陈述句被误判成 Agent 任务：$c", ZhuliAgentChat.needsAgent(c))
        }
    }

    @Test
    fun `审批语句解析 带任务号也能精确识别`() {
        assertEquals(true, ZhuliAgentChat.parseApproval("允许"))
        assertEquals(true, ZhuliAgentChat.parseApproval("同意"))
        assertEquals(false, ZhuliAgentChat.parseApproval("拒绝"))
        assertEquals(false, ZhuliAgentChat.parseApproval("取消"))
        // C3 P1-2：口语化/含糊的说法不再当成裁决（严格完整匹配）
        assertEquals(null, ZhuliAgentChat.parseApproval("好"))
        assertEquals(null, ZhuliAgentChat.parseApproval("不用"))
        assertEquals(true, ZhuliAgentChat.parseApproval("允许 a1b2c3d4"))
        assertEquals(false, ZhuliAgentChat.parseApproval("拒绝 a1b2c3d4"))
        // 长句子不是裁决
        assertNull(ZhuliAgentChat.parseApproval("我觉得这件事可以允许你去做"))
        // 普通问句不是裁决
        assertNull(ZhuliAgentChat.parseApproval("我们什么时候出发"))
    }
}
