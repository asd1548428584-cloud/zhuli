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
 * 批次3：计划持久化与重启恢复（真实 SqlAgentStore + SQLite）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.zhuli.testutil.PlainTestApp::class)
class AgentPlanStoreTest {

    private lateinit var ctx: Context
    private lateinit var db: InboxDatabase
    private lateinit var store: SqlAgentStore

    @Before fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        DatabaseMaintenance.resetForTest()
        ctx.deleteDatabase("zhuli_inbox.db")
        db = InboxDatabase(ctx)
        store = SqlAgentStore(db)
    }

    @After fun tearDown() {
        runCatching { db.close() }
        DatabaseMaintenance.resetForTest()
        ctx.deleteDatabase("zhuli_inbox.db")
    }

    private fun samplePlan() = AgentPlan(
        goal = "周五前整理好旅行",
        deadline = 1_800_000_000_000L,
        priority = "urgent",
        constraints = listOf("不产生费用"),
        steps = listOf(
            PlanStep(id = "查天气", title = "查天气", dependsOn = emptyList(), toolHint = "list_weather"),
            PlanStep(id = "订票", title = "订票", dependsOn = listOf("查天气"), toolHint = "book_flight", needsApproval = true),
            PlanStep(id = "收拾行李", title = "收拾行李", dependsOn = listOf("订票")),
        ),
        openQuestions = listOf("去几天？"),
    )

    @Test fun `计划写入后可读回`() {
        val task = store.create(AgentTask(id = "t1", goal = "g"))
        store.setPlan("t1", samplePlan())
        val back = store.getPlan("t1")
        assertNotNull(back)
        assertEquals(3, back!!.steps.size)
        assertEquals("订票", back.steps[1].title)
        assertTrue(back.steps[1].needsApproval)
        assertEquals("urgent", back.priority)
        assertEquals(listOf("不产生费用"), back.constraints)
        assertEquals(listOf("去几天？"), back.openQuestions)
    }

    @Test fun `无计划的任务读回 null`() {
        store.create(AgentTask(id = "t2", goal = "g"))
        assertNull(store.getPlan("t2"))
    }

    @Test fun `重写计划幂等`() {
        val task = store.create(AgentTask(id = "t3", goal = "g"))
        store.setPlan("t3", samplePlan())
        store.setPlan("t3", samplePlan().copy(steps = emptyList()))
        val back = store.getPlan("t3")!!
        assertEquals(0, back.steps.size)
    }

    @Test fun `重启后计划保持`() {
        val task = store.create(AgentTask(id = "t4", goal = "g"))
        store.setPlan("t4", samplePlan())
        db.close()

        db = InboxDatabase(ctx)
        store = SqlAgentStore(db)
        val back = store.getPlan("t4")
        assertNotNull("重启后计划应保留", back)
        assertEquals(3, back!!.steps.size)
        assertEquals(PlanStepStatus.TODO, back.steps[0].status)
    }

    @Test fun `v18 旧库升级后加列且旧数据不丢`() {
        // 模拟 v18 库（无 plan_json 列）
        db.writableDatabase.execSQL("CREATE TABLE IF NOT EXISTS zhuli_agent_task (id TEXT PRIMARY KEY, goal TEXT NOT NULL, status TEXT NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, finished_at INTEGER NOT NULL DEFAULT 0, result TEXT NOT NULL DEFAULT '', error TEXT NOT NULL DEFAULT '', pending_call TEXT NOT NULL DEFAULT '', pending_risk TEXT NOT NULL DEFAULT '', dedupe_key TEXT NOT NULL DEFAULT '', origin TEXT NOT NULL DEFAULT 'manual', step_count INTEGER NOT NULL DEFAULT 0, local_only INTEGER NOT NULL DEFAULT 0)")
        db.writableDatabase.insert("zhuli_agent_task", null, android.content.ContentValues().apply {
            put("id", "old1"); put("goal", "旧任务"); put("status", "DONE")
            put("created_at", 1_000L); put("updated_at", 1_000L)
        })
        db.close()

        // 重开触发 onUpgrade（v18 → v19）
        db = InboxDatabase(ctx)
        store = SqlAgentStore(db)
        val old = store.get("old1")
        assertNotNull("旧数据必须保留", old)
        assertEquals("旧任务", old!!.goal)
        assertNull("旧任务无计划", store.getPlan("old1"))

        store.setPlan("old1", samplePlan())
        assertNotNull(store.getPlan("old1"))
        db.close()
    }

    @Test fun `重复升级不报 duplicate column`() {
        db.writableDatabase.execSQL(
            "CREATE TABLE IF NOT EXISTS zhuli_agent_task (" +
                "id TEXT PRIMARY KEY, goal TEXT NOT NULL, status TEXT NOT NULL, " +
                "created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, " +
                "finished_at INTEGER NOT NULL DEFAULT 0, result TEXT NOT NULL DEFAULT '', " +
                "error TEXT NOT NULL DEFAULT '', pending_call TEXT NOT NULL DEFAULT '', " +
                "pending_risk TEXT NOT NULL DEFAULT '', dedupe_key TEXT NOT NULL DEFAULT '', " +
                "origin TEXT NOT NULL DEFAULT 'manual', step_count INTEGER NOT NULL DEFAULT 0, " +
                "local_only INTEGER NOT NULL DEFAULT 0)"
        )
        db.writableDatabase.insert("zhuli_agent_task", null, android.content.ContentValues().apply {
            put("id", "x1"); put("goal", "g"); put("status", "DONE")
            put("created_at", 1_000L); put("updated_at", 1_000L)
        })
        db.close()
        db = InboxDatabase(ctx)
        store = SqlAgentStore(db)
        db.close()
        db = InboxDatabase(ctx) // 第二次升级：列已存在，不应炸
        store = SqlAgentStore(db)
        assertNotNull(store.get("x1"))
    }

    @Test fun `计划状态迁移 DRAFT 到 ACTIVE`() {
        val task = store.create(AgentTask(id = "t5", goal = "g"))
        store.setPlan("t5", samplePlan())
        var plan = store.getPlan("t5")!!
        assertEquals(PlanStatus.DRAFT, plan.status)
        plan = plan.copy(status = PlanStatus.ACTIVE)
        store.setPlan("t5", plan)
        assertEquals(PlanStatus.ACTIVE, store.getPlan("t5")!!.status)
    }

    @Test fun `已完成步骤在重读后仍标记 DONE`() {
        val task = store.create(AgentTask(id = "t6", goal = "g"))
        val plan = samplePlan().copy(
            steps = samplePlan().steps.map {
                it.copy(status = if (it.id == "查天气") PlanStepStatus.DONE else PlanStepStatus.TODO)
            },
        )
        store.setPlan("t6", plan)
        val back = store.getPlan("t6")!!
        assertEquals(PlanStepStatus.DONE, back.steps[0].status)
        assertFalse(back.steps[1].status == PlanStepStatus.DONE)
    }
}
