package com.zhuli.agent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.zhuli.core.InboxDatabase
import com.zhuli.memory.DatabaseMaintenance
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * C3 P1：审批隔离、严格审批语义、去重会话边界 —— **真实 SqlAgentStore + 真实 SQLite**。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.zhuli.testutil.PlainTestApp::class)
class AgentApprovalIsolationTest {

    private lateinit var ctx: Context
    private lateinit var db: InboxDatabase
    private lateinit var store: SqlAgentStore

    @Before fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        DatabaseMaintenance.resetForTest()
        ctx.deleteDatabase("zhuli_inbox.db")
        db = InboxDatabase(ctx)
        store = SqlAgentStore(db)
        ZhuliAgentRuntime.resetForTest()
    }

    @After fun tearDown() {
        runCatching { db.close() }
        DatabaseMaintenance.resetForTest()
        ZhuliAgentRuntime.resetForTest()
        ctx.deleteDatabase("zhuli_inbox.db")
    }

    /** 造一个 WAITING_APPROVAL 任务（带审批信封）。 */
    private fun pendingTask(id: String, goal: String, session: String, at: Long = 1_000L): AgentTask {
        val approval = TaskContextCodec.newApproval(
            id, session, ToolCall("c1", "save_fact", "{}"), Risk.WRITE_LOCAL, at,
        )
        return store.create(
            AgentTask(
                id = id, goal = goal, status = TaskStatus.WAITING_APPROVAL,
                createdAt = at, updatedAt = at, origin = "chat", sessionId = session,
                pendingApproval = approval, pendingCall = ToolCall("c1", "save_fact", "{}"),
                pendingRisk = Risk.WRITE_LOCAL.name,
            )
        )
    }

    // ---------------------------------------------------------------- 审批范围

    @Test fun `A 有待审批任务 查 B 会话时看不到`() {
        pendingTask("taskA", "记住我住在北京", "session-A")
        val fromB = store.active().filter {
            it.status == TaskStatus.WAITING_APPROVAL && it.origin == "chat" && it.sessionId == "session-B"
        }
        assertTrue("B 会话不应看到 A 的任务", fromB.isEmpty())
        val fromA = store.active().filter {
            it.status == TaskStatus.WAITING_APPROVAL && it.sessionId == "session-A"
        }
        assertEquals(1, fromA.size)
    }

    @Test fun `A 与 B 都有待审批任务 各自清单互不包含`() {
        pendingTask("taskA", "A 的事", "session-A", 1_000L)
        pendingTask("taskB", "B 的事", "session-B", 2_000L)
        val listA = store.active().filter {
            it.status == TaskStatus.WAITING_APPROVAL && it.sessionId == "session-A"
        }
        val listB = store.active().filter {
            it.status == TaskStatus.WAITING_APPROVAL && it.sessionId == "session-B"
        }
        assertEquals(1, listA.size)
        assertEquals("taskA", listA.first().id)
        assertEquals(1, listB.size)
        assertEquals("taskB", listB.first().id)
    }

    @Test fun `关闭重开后审批任务仍保留 sessionId`() {
        pendingTask("taskR", "记住我住上海", "session-R")
        db.close()

        db = InboxDatabase(ctx)
        store = SqlAgentStore(db)
        val again = store.get("taskR")
        assertNotNull(again)
        assertEquals("session-R", again!!.sessionId)
        assertEquals(TaskStatus.WAITING_APPROVAL, again.status)
        assertEquals("session-R", again.pendingApproval?.sessionId)
    }

    @Test fun `暂停恢复后 sessionId 不变`() {
        pendingTask("taskP", "记住我住广州", "session-P")
        store.update(store.get("taskP")!!.copy(status = TaskStatus.PAUSED, pendingApproval = null))
        assertEquals("session-P", store.get("taskP")?.sessionId)
        store.update(store.get("taskP")!!.copy(status = TaskStatus.RUNNING))
        assertEquals("session-P", store.get("taskP")?.sessionId)
    }

    // ---------------------------------------------------------------- 去重边界

    @Test fun `不同会话相同目标产生两个独立任务`() {
        val key = "记住我住北京"
        assertNull("A 首次应无去重命中", store.findActiveByDedupeKey(key, 0L, "session-A", "chat"))

        store.create(
            AgentTask(
                id = "t1", goal = key, status = TaskStatus.RUNNING,
                createdAt = 1_000L, updatedAt = 1_000L, origin = "chat",
                sessionId = "session-A", dedupeKey = key,
            )
        )
        assertNotNull("同会话应能命中", store.findActiveByDedupeKey(key, 0L, "session-A", "chat"))
        assertNull(
            "不同会话不得复用",
            store.findActiveByDedupeKey(key, 0L, "session-B", "chat"),
        )
    }

    @Test fun `不同 origin 不复用`() {
        val key = "每日简报"
        store.create(
            AgentTask(
                id = "t2", goal = key, status = TaskStatus.RUNNING,
                createdAt = 1_000L, updatedAt = 1_000L, origin = "brief",
                sessionId = "", dedupeKey = key,
            )
        )
        assertNotNull(store.findActiveByDedupeKey(key, 0L, "", "brief"))
        assertNull("chat 不得复用 brief 的任务", store.findActiveByDedupeKey(key, 0L, "", "chat"))
    }

    @Test fun `空会话不跨会话复用`() {
        val key = "无会话任务"
        store.create(
            AgentTask(
                id = "t3", goal = key, status = TaskStatus.RUNNING,
                createdAt = 1_000L, updatedAt = 1_000L, origin = "chat",
                sessionId = "", dedupeKey = key,
            )
        )
        assertNotNull(store.findActiveByDedupeKey(key, 0L, "", "chat"))
        assertNull(
            "有会话的任务不得匹配到空会话任务",
            store.findActiveByDedupeKey(key, 0L, "session-X", "chat"),
        )
    }

    @Test fun `关闭重开后去重边界仍成立`() {
        val key = "重启后隔离"
        store.create(
            AgentTask(
                id = "t4", goal = key, status = TaskStatus.RUNNING,
                createdAt = 1_000L, updatedAt = 1_000L, origin = "chat",
                sessionId = "session-M", dedupeKey = key,
            )
        )
        db.close()
        db = InboxDatabase(ctx)
        store = SqlAgentStore(db)

        assertNotNull("同会话重开后仍能命中", store.findActiveByDedupeKey(key, 0L, "session-M", "chat"))
        assertNull("异会话重开后仍不复用", store.findActiveByDedupeKey(key, 0L, "session-N", "chat"))
    }

    // ---------------------------------------------------------------- 历史查询 SQL 层过滤

    @Test fun `大量其他会话任务不挤掉当前会话历史`() {
        // 先塞 60 条别的会话的任务（远超旧的 limit*8 猜测窗口）
        repeat(60) { i ->
            store.create(
                AgentTask(
                    id = "other-$i", goal = "别的会话问题 $i", status = TaskStatus.DONE,
                    createdAt = 1_000L + i, updatedAt = 1_000L + i, origin = "chat",
                    sessionId = "session-noise",
                )
            )
        }
        // 再塞当前会话的历史
        store.create(
            AgentTask(
                id = "mine-1", goal = "我的住址是什么", status = TaskStatus.DONE,
                createdAt = 5_000L, updatedAt = 5_000L, origin = "chat", sessionId = "session-mine",
            )
        )
        val goals = store.recentGoals("session-mine", 3)
        assertEquals("当前会话历史必须取得到", 1, goals.size)
        assertEquals("我的住址是什么", goals.first())
    }

    @Test fun `recentGoals 空会话返回空`() {
        store.create(
            AgentTask(
                id = "x1", goal = "某问题", status = TaskStatus.DONE,
                createdAt = 1_000L, updatedAt = 1_000L, origin = "chat", sessionId = "",
            )
        )
        assertTrue(store.recentGoals("", 3).isEmpty())
        assertTrue("空会话任务不应归到任何具体会话", store.recentGoals("session-Z", 3).isEmpty())
    }
}