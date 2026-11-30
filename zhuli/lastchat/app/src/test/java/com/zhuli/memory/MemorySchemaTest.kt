package com.zhuli.memory

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.zhuli.core.InboxDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * v17 **结构层**的真实 SQLite 验收（B1-1B）。
 *
 * 覆盖四条路径，缺一条都不能算过：
 * 1. **新装**（version=0 → `onCreate`）：6 张 `zhuli_memory_*` 基表 + 15 个索引；
 *    `zhuli_fact` 在过渡期**仍会被创建且为空** —— 原 D-7 的"v17 起不再建"已延期到 B4
 *    （负责人 2026-11-28 裁定 F2：MemoryRepo 重写前停建会让 ingest 全部 `no such table`）。
 * 2. **v16 → v17 升级**（`onUpgrade(16,17)`）：6 表 + 15 索引，且**保留** `zhuli_fact` 与旧数据；
 * 3. **`onUpgrade` 分支独立可证**：绕开 `onOpen` 直接调升级，见
 *    `onUpgrade 的 17 分支独立建表 不依赖 onOpen 自愈`；
 * 4. **幂等**：连续打开三次，表与索引数量不变。
 *
 * 为什么必须有第 3 条：`upgradeSteps` 里如果漏了 `if (oldVersion < 17)` 分支，
 * `onUpgrade` 会"什么也不做"地成功返回，helper 照样把 `user_version` 推到 17 ——
 * 结果就是**版本号到了、表一张没有**，而且 B1-3 再也触发不了 onUpgrade。
 * 更麻烦的是 `onOpen` 的自愈会把这些表补回来，所以"打开后检查有表"根本证明不了
 * `onUpgrade` 生效，必须单独绕开 `onOpen` 验一次。
 *
 * 分工：本文件管**结构正确性与幂等**；升级事务的失败路径与完整 v16 夹具在
 * `MemorySchemaUpgradeTest`（R1/R2 整改时新增）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.zhuli.testutil.PlainTestApp::class)
class MemorySchemaTest {

    private lateinit var ctx: Context
    private val dbName = "zhuli_inbox.db"

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.deleteDatabase(dbName)
    }

    @After
    fun tearDown() {
        ctx.deleteDatabase(dbName)
    }

    // ---------------- 路径 1：新装 ----------------

    @Test
    fun `新装库建出 6 张记忆表与 15 个索引且 fact 过渡期保留`() {
        val db = InboxDatabase(ctx)
        val r = db.readableDatabase

        for (t in MemorySchema.BASE_TABLES) {
            assertTrue("新装库缺表：$t", tableExists(r, t))
        }
        for (i in MemorySchema.NORMAL_INDEXES) {
            assertTrue("新装库缺索引：$i", indexExists(r, i))
        }
        for (i in MemorySchema.UNIQUE_INDEXES) {
            assertTrue("新装库缺唯一索引：$i", indexExists(r, i))
        }
        assertEquals("显式索引应为 15 个", 15,
            MemorySchema.NORMAL_INDEXES.size + MemorySchema.UNIQUE_INDEXES.size)

        // D-7 的「v17 起不建 zhuli_fact」推迟到 B4（MemoryRepo 重写）同批落地。
        // B1-1B 阶段仍建空表：否则旧 MemoryRepo 的每次 ingest 都会 no such table。
        assertTrue("过渡期 fact 仍应存在（B4 后才停建）", tableExists(r, "zhuli_fact"))
        assertEquals("过渡期 fact 必须是空表", 0, count(r, "zhuli_fact"))
        assertFalse("新装库不得建 zhuli_fact_v1", tableExists(r, "zhuli_fact_v1"))

        assertEquals("新装库版本应为 19", 19, userVersion(r))
        // 新装库的核心表也要在（D-7 拆分不能把 B 组表一起弄丢）
        for (t in listOf("zhuli_entity", "zhuli_agent_task", "zhuli_agent_step", "zhuli_fact_vec")) {
            assertTrue("新装库缺核心表：$t", tableExists(r, t))
        }
        db.close()
    }

    @Test
    fun `item 表是 40 列且关键列存在`() {
        val db = InboxDatabase(ctx)
        val cols = columnsOf(db.readableDatabase, T_MEM_ITEM)
        assertEquals("zhuli_memory_item 应为 40 列：$cols", 40, cols.size)
        for (c in listOf(
            "dedupe_key", "slot_hash", "search_text", "status", "confidence_basis",
            "valid_from", "valid_until", "observed_at", "invalidated_at",
            "time_confidence", "pre_delete_status", "payload_json",
        )) {
            assertTrue("缺列 $c", c in cols)
        }
        db.close()
    }

    @Test
    fun `其余五张表列数正确`() {
        val db = InboxDatabase(ctx)
        val r = db.readableDatabase
        assertEquals(12, columnsOf(r, T_MEM_SOURCE).size)
        assertEquals(6, columnsOf(r, T_MEM_EVIDENCE).size)
        assertEquals(6, columnsOf(r, T_MEM_RELATION).size)
        assertEquals(10, columnsOf(r, T_MEM_REVISION).size)
        assertEquals(3, columnsOf(r, T_MEM_ENTITY).size)
        db.close()
    }

    @Test
    fun `唯一索引是部分索引 只约束活着的行`() {
        val db = InboxDatabase(ctx)
        val sql = indexSql(db.readableDatabase, "idx_mi_dedupe").lowercase()
        assertTrue("idx_mi_dedupe 必须是部分唯一索引：$sql", sql.contains("unique"))
        assertTrue("必须带 WHERE status IN ('ACTIVE','CANDIDATE')：$sql", sql.contains("where"))
        assertTrue(sql.contains("active"))
        assertTrue(sql.contains("candidate"))

        val mev = indexSql(db.readableDatabase, "idx_mev_primary").lowercase()
        assertTrue("idx_mev_primary 必须是部分唯一索引：$mev", mev.contains("unique") && mev.contains("where"))
        db.close()
    }

    // ---------------- 路径 2：v16 → v17 升级 ----------------

    @Test
    fun `v16 库升级到 v17 建出全部结构`() {
        db().close()
        buildV16Db()

        val upgraded = InboxDatabase(ctx)
        val r = upgraded.readableDatabase

        assertEquals("升级后版本应为 19", 19, userVersion(r))
        for (t in MemorySchema.BASE_TABLES) {
            assertTrue("升级库缺表：$t", tableExists(r, t))
        }
        for (i in MemorySchema.NORMAL_INDEXES + MemorySchema.UNIQUE_INDEXES) {
            assertTrue("升级库缺索引：$i", indexExists(r, i))
        }
        upgraded.close()
    }

    @Test
    fun `v16 库升级到 v17 保留 zhuli_fact 与存量数据`() {
        db().close()
        buildV16Db()

        val upgraded = InboxDatabase(ctx)
        val r = upgraded.readableDatabase

        assertTrue("迁移后旧表改名为 zhuli_fact_v1", tableExists(r, "zhuli_fact_v1"))
        assertEquals("inbox 存量行数变了", 2, count(r, "inbox"))
        assertEquals("zhuli_fact_v1 存量行数变了", 2, count(r, "zhuli_fact_v1"))
        // 内容逐一核对，不能只看行数
        val values = ArrayList<String>()
        r.rawQuery("SELECT value FROM zhuli_fact_v1 ORDER BY id", null).use { c ->
            while (c.moveToNext()) values.add(c.getString(0))
        }
        assertEquals(listOf("旧地址 A", "旧地址 B"), values)

        // B1-3：v18 代表数据就绪，旧行已搬进 item/source/evidence。
        assertEquals("item 应迁入 2 行", 2, count(r, T_MEM_ITEM))
        assertTrue("source 应迁入", count(r, T_MEM_SOURCE) > 0)
        assertTrue("evidence 应迁入", count(r, T_MEM_EVIDENCE) > 0)
        upgraded.close()
    }

    // ---------------- 路径 2b：独立证明 onUpgrade 分支（防止被 onOpen 掩盖） ----------------

    /**
     * 直接调 `onUpgrade(16,17)`，**绕开 `onOpen`**。
     *
     * 为什么需要这条：上面那条"用 helper 打开 → 检查有 6 张表"是**弱断言**。
     * `onOpen` 里也会 `ensureStructure`，所以即使 `upgradeSteps` 漏了 `oldVersion < 17` 分支，
     * 打开后表照样在 —— 测试会绿，bug 会活。这条把 `onOpen` 排除在外：
     * 用 `openOrCreateDatabase` 直接拿 db 句柄（不经过 helper，因此不触发任何回调），
     * 手工调 `onUpgrade`，再看表是否有。若 17 分支缺失，这里必然红。
     */
    @Test
    fun `onUpgrade 的 17 分支独立建表 不依赖 onOpen 自愈`() {
        buildV16Db()

        val raw = ctx.openOrCreateDatabase(dbName, Context.MODE_PRIVATE, null)
        // 前置：此刻一张 v17 表都不该有，否则无法证明后面出现的是 onUpgrade 建的
        for (t in MemorySchema.BASE_TABLES) {
            assertFalse("前置失败：$t 已存在，本测试无法证明 onUpgrade 的作用", tableExists(raw, t))
        }

        val helper = InboxDatabase(ctx)   // 只构造，不访问 database → 不触发 onCreate/onUpgrade/onOpen
        helper.onUpgrade(raw, 16, 17)     // 只跑升级分支

        for (t in MemorySchema.BASE_TABLES) {
            assertTrue("onUpgrade 未建表（17 分支可能缺失）：$t", tableExists(raw, t))
        }
        for (i in MemorySchema.NORMAL_INDEXES + MemorySchema.UNIQUE_INDEXES) {
            assertTrue("onUpgrade 未建索引：$i", indexExists(raw, i))
        }
        // 存量数据仍要在（这条分支只建结构，不碰旧行）
        assertEquals(2, count(raw, "inbox"))
        assertEquals(2, count(raw, "zhuli_fact"))
        // onUpgrade 不自己写 user_version（由 SQLiteOpenHelper 负责），版本应仍为 16。
        // 这条同时钉住"版本推进"与"建表"的责任分工，防止有人在 onUpgrade 里手动 setVersion。
        assertEquals("onUpgrade 不应自己推进版本号", 16, userVersion(raw))

        raw.close()
        helper.close()
    }

    /**
     * 盲区说明：`onOpen` 的自愈也会建出全部结构。
     *
     * 这条断言"盲区存在"，作用有两个：
     * 1. 解释上面那条弱断言为什么不能单独作为证据；
     * 2. 若将来有人删掉 `onOpen` 的自愈，这里会红，提醒重新评估"升级测试是否变得更可信"。
     */
    @Test
    fun `onOpen 自愈也会建结构 故打开后对比无法证明 onUpgrade 生效`() {
        buildV16Db()
        val raw = ctx.openOrCreateDatabase(dbName, Context.MODE_PRIVATE, null)

        val helper = InboxDatabase(ctx)
        helper.onOpen(raw)                // 只调 onOpen，完全不碰 onUpgrade

        for (t in MemorySchema.BASE_TABLES) {
            assertTrue("onOpen 自愈应能建出 $t（这正是弱断言的成因）", tableExists(raw, t))
        }
        // 版本号没动过 —— 证明"有表"与"版本已推进"是两件事
        assertEquals(16, userVersion(raw))

        raw.close()
        helper.close()
    }

    // ---------------- 路径 3：幂等 ----------------

    @Test
    fun `连续打开三次 表与索引数量不变`() {
        // 第一次：新装
        val first = InboxDatabase(ctx)
        val baseline = objectCount(first.readableDatabase)
        first.close()

        // 第二、三次：已存在，应只做自愈
        repeat(2) {
            val again = InboxDatabase(ctx)
            val r = again.readableDatabase
            assertEquals("第 ${it + 2} 次打开后对象数量变了", baseline, objectCount(r))
            assertEquals(19, userVersion(r))
            again.close()
        }
        assertTrue("基线对象数应大于 6", baseline > 6)
    }

    @Test
    fun `自愈能补回被手工删掉的表`() {
        var db = InboxDatabase(ctx)
        db.writableDatabase.execSQL("DROP TABLE $T_MEM_RELATION")
        assertFalse(tableExists(db.readableDatabase, T_MEM_RELATION))
        db.close()

        db = InboxDatabase(ctx)
        assertTrue("onOpen 应补回被删的表", tableExists(db.readableDatabase, T_MEM_RELATION))
        db.close()
    }

    // ---------------- 工具 ----------------

    private fun db() = InboxDatabase(ctx)

    /**
     * 造一个 v16 库：`inbox` 与 `zhuli_fact` 的 DDL **逐字取自真实 v16 库**
     * （`Temp/c01/zhuli_inbox_v16_real.db`，274,432 B，sha256 `5936d12e…`，17 张表，
     * `zhuli_fact` 2 行、16 列），只补了 `user_version = 16` 与两行样本数据。
     *
     * 其余 v15/v16 表由 `onOpen` 的 `createCoreTablesV15` / `createV16Tables` 补齐 ——
     * 那正是自愈路径要验的行为，不必在夹具里重复。
     */
    private fun buildV16Db() {
        val raw = ctx.openOrCreateDatabase(dbName, Context.MODE_PRIVATE, null)
        raw.execSQL(
            """
            CREATE TABLE inbox (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                source TEXT NOT NULL,
                package_name TEXT NOT NULL,
                app_label TEXT NOT NULL DEFAULT '',
                title TEXT NOT NULL DEFAULT '',
                text TEXT NOT NULL DEFAULT '',
                received_at INTEGER NOT NULL DEFAULT (strftime('%s','now')*1000),
                pending_extract INTEGER NOT NULL DEFAULT 1,
                url TEXT NOT NULL DEFAULT '',
                summary TEXT NOT NULL DEFAULT '',
                category TEXT NOT NULL DEFAULT '',
                deadline_at INTEGER NOT NULL DEFAULT 0,
                amount REAL NOT NULL DEFAULT 0,
                note TEXT NOT NULL DEFAULT '',
                extracted_at INTEGER NOT NULL DEFAULT 0,
                media_path TEXT NOT NULL DEFAULT '',
                repeat_rule TEXT NOT NULL DEFAULT ''
            )
            """
        )
        raw.execSQL(
            """
            CREATE TABLE zhuli_fact (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                subject TEXT NOT NULL, predicate TEXT NOT NULL, value TEXT NOT NULL,
                kind TEXT NOT NULL DEFAULT 'OTHER', confidence REAL NOT NULL DEFAULT 0.6,
                source_type TEXT NOT NULL DEFAULT 'INBOX', source_id INTEGER NOT NULL DEFAULT 0,
                source_text TEXT NOT NULL DEFAULT '', observed_at INTEGER NOT NULL DEFAULT 0,
                valid_from INTEGER NOT NULL DEFAULT 0, valid_to INTEGER NOT NULL DEFAULT 0,
                status TEXT NOT NULL DEFAULT 'ACTIVE', superseded_by INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL
            )
            """
        )
        raw.execSQL("CREATE INDEX idx_fact_slot ON zhuli_fact(subject, predicate)")
        raw.execSQL("CREATE INDEX idx_fact_source ON zhuli_fact(source_type, source_id)")
        raw.execSQL("CREATE INDEX idx_fact_status ON zhuli_fact(status, observed_at)")

        raw.execSQL(
            "INSERT INTO inbox(source,package_name,received_at) VALUES('notification','com.a',1)"
        )
        raw.execSQL(
            "INSERT INTO inbox(source,package_name,received_at) VALUES('notification','com.b',2)"
        )
        raw.execSQL(
            "INSERT INTO zhuli_fact(subject,predicate,value,created_at,updated_at) " +
                "VALUES('我','住址','旧地址 A',1,1)"
        )
        raw.execSQL(
            "INSERT INTO zhuli_fact(subject,predicate,value,created_at,updated_at) " +
                "VALUES('我','电话','旧地址 B',2,2)"
        )
        raw.version = 16
        raw.close()
    }

    private fun tableExists(db: android.database.sqlite.SQLiteDatabase, name: String) =
        db.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type IN ('table','view') AND name=? LIMIT 1",
            arrayOf(name),
        ).use { it.moveToFirst() }

    private fun indexExists(db: android.database.sqlite.SQLiteDatabase, name: String) =
        db.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type='index' AND name=? LIMIT 1",
            arrayOf(name),
        ).use { it.moveToFirst() }

    private fun indexSql(db: android.database.sqlite.SQLiteDatabase, name: String): String =
        db.rawQuery("SELECT sql FROM sqlite_master WHERE type='index' AND name=?", arrayOf(name))
            .use { if (it.moveToFirst()) it.getString(0) ?: "" else "" }

    private fun columnsOf(db: android.database.sqlite.SQLiteDatabase, table: String): List<String> {
        val out = ArrayList<String>()
        db.rawQuery("PRAGMA table_info($table)", null).use { c ->
            while (c.moveToNext()) out.add(c.getString(1))
        }
        return out
    }

    private fun count(db: android.database.sqlite.SQLiteDatabase, table: String): Int =
        db.rawQuery("SELECT COUNT(*) FROM $table", null).use { if (it.moveToFirst()) it.getInt(0) else -1 }

    private fun userVersion(db: android.database.sqlite.SQLiteDatabase): Int =
        db.rawQuery("PRAGMA user_version", null).use { if (it.moveToFirst()) it.getInt(0) else -1 }

    /** `sqlite_master` 里表与索引的总数（幂等断言用）。 */
    private fun objectCount(db: android.database.sqlite.SQLiteDatabase): Int =
        db.rawQuery(
            "SELECT COUNT(*) FROM sqlite_master WHERE type IN ('table','index')", null
        ).use { if (it.moveToFirst()) it.getInt(0) else -1 }
}
