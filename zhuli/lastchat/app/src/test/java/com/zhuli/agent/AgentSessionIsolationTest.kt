package com.zhuli.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C3 定点：**真实会话隔离**。
 *
 * 验证 recentGoals 严格按 sessionId 过滤：
 * 会话 A 的近期消息不能出现在会话 B 的检索查询里；同一会话的连续追问仍可用上文。
 */
class AgentSessionIsolationTest {

    private fun store() = InMemoryAgentStore()

    private fun seedGoal(store: AgentStore, id: String, goal: String, session: String) {
        store.create(
            AgentTask(
                id = id, goal = goal, status = TaskStatus.DONE,
                createdAt = System.currentTimeMillis(), updatedAt = System.currentTimeMillis(),
                origin = "chat", sessionId = session,
            )
        )
    }

    @Test
    fun `不同会话的近期消息互不可见`() {
        val s = store()
        seedGoal(s, "a1", "我的住址是什么", "session-A")
        seedGoal(s, "b1", "我的车牌是什么", "session-B")

        val a = s.recentGoals("session-A", 3)
        val b = s.recentGoals("session-B", 3)
        assertTrue("A 应能看到自己的", a.contains("我的住址是什么"))
        assertFalse("A 不应看到 B 的", a.contains("我的车牌是什么"))
        assertTrue("B 应能看到自己的", b.contains("我的车牌是什么"))
        assertFalse("B 不应看到 A 的", b.contains("我的住址是什么"))
    }

    @Test
    fun `同一会话连续追问可用上文`() {
        val s = store()
        seedGoal(s, "c1", "我的住址是什么", "chat-1")
        seedGoal(s, "c2", "还有别的吗", "chat-1")
        val recent = s.recentGoals("chat-1", 3)
        assertEquals(2, recent.size)
        assertEquals("我的住址是什么", recent.first())   // 旧→新
    }

    @Test
    fun `空会话 ID 不得读取任何历史`() {
        val s = store()
        seedGoal(s, "d1", "我的住址是什么", "chat-1")
        assertTrue("空 sessionId 应返回空", s.recentGoals("", 3).isEmpty())
        assertTrue("未知 sessionId 应返回空", s.recentGoals("nobody", 3).isEmpty())
    }

    @Test
    fun `任务创建时 sessionId 被保留`() {
        val s = store()
        val task = s.create(
            AgentTask(
                id = "e1", goal = "记住我住北京", status = TaskStatus.RUNNING,
                createdAt = 1_000L, updatedAt = 1_000L, origin = "chat", sessionId = "sess-X",
            )
        )
        assertEquals("sess-X", s.get(task.id)?.sessionId)
    }

    @Test
    fun `暂停恢复审批后 sessionId 不变`() {
        val s = store()
        s.create(
            AgentTask(
                id = "f1", goal = "记住我住北京", status = TaskStatus.RUNNING,
                createdAt = 1_000L, updatedAt = 1_000L, origin = "chat", sessionId = "sess-Y",
            )
        )
        // 暂停
        s.update(s.get("f1")!!.copy(status = TaskStatus.PAUSED))
        assertEquals("sess-Y", s.get("f1")?.sessionId)
        // 等待审批（带信封）
        s.update(
            s.get("f1")!!.copy(
                status = TaskStatus.WAITING_APPROVAL,
                pendingApproval = TaskContextCodec.newApproval(
                    "f1", "sess-Y", ToolCall("c1", "save_fact", "{}"), Risk.WRITE_LOCAL, 1_000L,
                ),
            )
        )
        assertEquals("审批后 sessionId 不变", "sess-Y", s.get("f1")?.sessionId)
        // 恢复
        s.update(s.get("f1")!!.copy(status = TaskStatus.RUNNING, pendingApproval = null))
        assertEquals("恢复后 sessionId 不变", "sess-Y", s.get("f1")?.sessionId)
        // recentGoals 按会话仍能查到
        assertTrue(s.recentGoals("sess-Y", 3).contains("记住我住北京"))
    }
}