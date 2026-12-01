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
        assertEquals(PlanStepStatus.PENDING, back.steps[0].status)
    }

    /**
     * 批次3 修复（P2）：**真实 v18 库 → v19** 的升级验证。
     *
     * 做法（不能反着来）：
     * 1. 用原生连接建 **v18 的真实 schema**（v15 任务表 DDL + v16 的 local_only 列），
     *    写入旧数据，`PRAGMA user_version = 18`；
     * 2. 关掉，再走生产路径 `InboxDatabase(ctx)` 打开 → 触发 `onUpgrade(18, 19)`；
     * 3. 断言：版本变 19、plan_json 列被真实加上、旧行逐字段保留、新列可读写、
     *    重复打开不再重复加列。
     *
     * 明确不是"先建 v19 库再声称验证了迁移"。
     */
    @Test fun `真实 v18 库升级到 v19 后加列且旧数据完整保留`() {
        val dbName = "zhuli_inbox.db"
        // setUp 已用 v19 打开过库：先关再删，才能真的从 v18 起步
        runCatching { db.close() }
        ctx.deleteDatabase(dbName)

        // ---- 1) 建 v18 真实 schema（与 v18 生产 DDL 一致：v15 任务表 + v16 local_only）
        val raw = ctx.openOrCreateDatabase(dbName, Context.MODE_PRIVATE, null)
        raw.execSQL(V18_TASK_DDL)
        raw.execSQL(
            "INSERT INTO zhuli_agent_task(id,goal,status,created_at,updated_at,dedupe_key,origin," +
                "step_count,local_only,result) VALUES('old1','旧任务A','DONE',1000,1100,'k1','chat',3,1,'完成于昨天')"
        )
        raw.execSQL(
            "INSERT INTO zhuli_agent_task(id,goal,status,created_at,updated_at,dedupe_key,origin," +
                "step_count,local_only) VALUES('old2','旧任务B','FAILED',2000,2100,'k2','brief',0,0)"
        )
        raw.version = 18   // 前置：真实 v18 库的 user_version
        assertEquals("前置：升级前必须是 v18", 18, userVersion(raw))
        assertFalse("前置：v18 不该有 plan_json 列", hasColumn(raw, "zhuli_agent_task", "plan_json"))
        raw.close()

        // ---- 2) 走生产路径升级
        db = InboxDatabase(ctx)
        store = SqlAgentStore(db)

        assertEquals("升级后版本应为 19", 19, userVersion(db.readableDatabase))
        assertTrue(
            "plan_json 列应被真实加上",
            hasColumn(db.readableDatabase, "zhuli_agent_task", "plan_json"),
        )

        // ---- 3) 旧数据逐字段保留
        val a = store.get("old1")
        assertNotNull("旧任务 A 不能丢", a)
        assertEquals("旧任务A", a!!.goal)
        assertEquals(TaskStatus.DONE, a.status)
        assertEquals(1_000L, a.createdAt)
        assertEquals("k1", a.dedupeKey)
        assertEquals("chat", a.origin)
        assertEquals("3", a.stepCount.toString())
        assertTrue("local_only 必须保留为 true", a.localOnly)
        assertEquals("完成于昨天", a.result)

        val b = store.get("old2")
        assertNotNull("旧任务 B 不能丢", b)
        assertEquals(TaskStatus.FAILED, b!!.status)
        assertFalse("local_only 应为 false", b!!.localOnly)

        // ---- 4) 新列可读写；旧行默认"无计划"
        assertNull("旧任务升级后应无计划", store.getPlan("old1"))
        store.setPlan("old1", samplePlan())
        val back = store.getPlan("old1")
        assertNotNull("写入后应能读回", back)
        assertEquals(3, back!!.steps.size)

        // ---- 5) 再开一次：不重复加列、版本稳定
        db.close()
        db = InboxDatabase(ctx)
        store = SqlAgentStore(db)
        assertEquals(19, userVersion(db.readableDatabase))
        assertNotNull("重开后计划仍在", store.getPlan("old1"))
        assertNotNull("重开后旧任务仍在", store.get("old2"))
        db.close()
    }

    @Test fun `重复打开旧库不会因重复加列失败`() {
        val dbName = "zhuli_inbox.db"
        runCatching { db.close() }
        ctx.deleteDatabase(dbName)
        val raw = ctx.openOrCreateDatabase(dbName, Context.MODE_PRIVATE, null)
        raw.execSQL(V18_TASK_DDL)
        raw.execSQL(
            "INSERT INTO zhuli_agent_task(id,goal,status,created_at,updated_at) " +
                "VALUES('x1','g','DONE',1,1)"
        )
        raw.version = 18
        raw.close()

        // 第一次升级
        db = InboxDatabase(ctx)
        store = SqlAgentStore(db)
        assertNotNull(store.get("x1"))
        db.close()

        // 第二次打开：列已存在，onUpgrade 不会再跑，但 onOpen 的自愈也不能炸
        db = InboxDatabase(ctx)
        store = SqlAgentStore(db)
        assertNotNull("二次打开后数据仍在", store.get("x1"))
        assertEquals(
            "plan_json 只应有一列",
            1,
            db.readableDatabase.rawQuery("PRAGMA table_info(zhuli_agent_task)", null).use { c ->
                var n = 0
                while (c.moveToNext()) if (c.getString(1) == "plan_json") n++
                n
            },
        )
        db.close()
    }

    // ---------------------------------------------------------------- 迁移夹具

    /** v18 生产 DDL：v15 任务表 + v16 的 local_only 列（v17/v18 没有再加列）。 */
    private val V18_TASK_DDL = """
        CREATE TABLE zhuli_agent_task (
            id TEXT PRIMARY KEY,
            goal TEXT NOT NULL,
            status TEXT NOT NULL,
            created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL,
            finished_at INTEGER NOT NULL DEFAULT 0,
            result TEXT NOT NULL DEFAULT '',
            error TEXT NOT NULL DEFAULT '',
            pending_call TEXT NOT NULL DEFAULT '',
            pending_risk TEXT NOT NULL DEFAULT '',
            dedupe_key TEXT NOT NULL DEFAULT '',
            origin TEXT NOT NULL DEFAULT 'manual',
            step_count INTEGER NOT NULL DEFAULT 0,
            local_only INTEGER NOT NULL DEFAULT 0
        )
    """.trimIndent()

    private fun userVersion(db: android.database.sqlite.SQLiteDatabase): Int =
        db.rawQuery("PRAGMA user_version", null).use { if (it.moveToFirst()) it.getInt(0) else -1 }

    private fun hasColumn(
        db: android.database.sqlite.SQLiteDatabase,
        table: String,
        column: String,
    ): Boolean = db.rawQuery("PRAGMA table_info($table)", null).use { c ->
        while (c.moveToNext()) if (c.getString(1) == column) return@use true
        false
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
                it.copy(status = if (it.id == "查天气") PlanStepStatus.DONE else PlanStepStatus.PENDING)
            },
        )
        store.setPlan("t6", plan)
        val back = store.getPlan("t6")!!
        assertEquals(PlanStepStatus.DONE, back.steps[0].status)
        assertFalse(back.steps[1].status == PlanStepStatus.DONE)
    }
}
