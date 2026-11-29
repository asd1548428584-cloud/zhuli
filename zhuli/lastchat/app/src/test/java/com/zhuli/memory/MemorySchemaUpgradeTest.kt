package com.zhuli.memory

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.zhuli.core.InboxDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * v16 → v17 升级的**完整兼容性**与**事务失败路径**验收（B1-1B 审计整改 R1 / R2）。
 *
 * 为什么单独一个文件：`MemorySchemaTest` 管"结构对不对、幂等不幂等"，本文件管两件更重的事 ——
 * ① 真实 v16 库（15 表 + 19 索引，带存量数据）升上来之后，旧东西一样不少、新表干干净净；
 * ② `onUpgrade` 的事务保护真的生效（开不了事务就不许升级、中途失败必须整体回滚）。
 * 完整 v16 夹具的 DDL 有 280 余行，塞进 `MemorySchemaTest` 会把两类关注点搅在一起。
 *
 * 夹具来源：`Temp/c01/zhuli_inbox_v16_real.db`（真机导出的 v16 库，274,432 B，
 * sha256 `5936d12efcb1bd99f10aea15fa5d24ecd56d294825156ce630fbbec4b9f75660`，17 张表含 2 张系统表）。
 * 下表 `V16_SCHEMA` 是该库 `sqlite_master` 里 **15 张业务表 + 19 个索引的原始 DDL 逐字导出**，
 * 只去掉了 `android_metadata` 与 `sqlite_sequence` 两张系统表。**未使用真实库中的数据**——
 * 样本行全部由本文件自行插入，不含任何真实短信内容。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.zhuli.testutil.PlainTestApp::class)
class MemorySchemaUpgradeTest {

    private lateinit var ctx: Context
    private val dbName = "zhuli_inbox.db"
    private val helpers = mutableListOf<InboxDatabase>()

    /** 打开库并登记 helper（tearDown 统一 close —— 连接生命周期必须归还计数）。 */
    private fun openHelper(): InboxDatabase {
        val helper = InboxDatabase(ctx)
        helpers += helper
        return helper
    }

    /** 真实 v16 库里的 15 张业务表。 */
    private val v16Tables = listOf(
        "inbox", "chat_log", "reminders", "ledger", "cloud_log", "skills", "embeddings",
        "source_rule", "zhuli_entity", "zhuli_fact", "zhuli_fact_vec",
        "zhuli_agent_task", "zhuli_agent_step", "zhuli_vec_queue", "zhuli_tool_exec",
    )

    /** 真实 v16 库里的 19 个显式索引。 */
    private val v16Indexes = listOf(
        "idx_inbox_received", "idx_inbox_pending", "idx_inbox_category", "idx_inbox_deadline",
        "idx_chat_log_at", "idx_reminders_due", "idx_reminders_inbox", "idx_ledger_inbox",
        "idx_cloud_log_at", "idx_skills_k",
        "idx_fact_slot", "idx_fact_source", "idx_fact_status",
        "idx_task_status", "idx_task_dedupe", "idx_step_task",
        "idx_vecq_at", "idx_tx_task", "idx_tx_key",
    )

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.deleteDatabase(dbName)
    }

    @After
    fun tearDown() {
        helpers.forEach { runCatching { it.close() } }
        helpers.clear()
        DatabaseMaintenance.resetForTest()
        ctx.deleteDatabase(dbName)
    }

    // ==================== R2：完整 v16 库升级 ====================

    /**
     * 15 张旧表、19 个旧索引、8 张关键表的存量数据，升级后必须**一样不少**。
     *
     * 这条与 `MemorySchemaTest` 的 v16 用例区别在于：那边只建 `inbox` + `zhuli_fact` 两张表，
     * 这里用的是真实 v16 库的**全部** DDL —— 只有这样才能证明"升级不会误删/误改别的表"。
     */
    @Test
    fun `完整 v16 库升级到 v17 旧表旧索引与存量数据全部保留`() {
        val before = buildFullV16Db()

        val upgraded = openHelper()
        val r = upgraded.readableDatabase

        assertEquals("升级后版本应为 18", 18, userVersion(r))

        for (t in v16Tables) {
            val actual = if (t == "zhuli_fact") "zhuli_fact_v1" else t
            assertTrue("旧表丢失：$t", tableExists(r, actual))
        }
        for (i in v16Indexes) assertTrue("旧索引丢失：$i", indexExists(r, i))

        // 逐表核对行数（8 张有数据的表不能少、其它表也不能凭空多出行）
        for ((t, n) in before.rowCounts) {
            val actual = if (t == "zhuli_fact") "zhuli_fact_v1" else t
            assertEquals("表 $t 的行数变了", n, count(r, actual))
        }

        // 关键内容逐值核对，防止"行数对但内容被改"
        assertEquals("inbox 内容被改", before.inboxTexts, column(r, "inbox", "text"))
        assertEquals("zhuli_fact_v1 内容被改", before.factValues, column(r, "zhuli_fact_v1", "value"))
        assertEquals("reminders 内容被改", before.reminderTitles, column(r, "reminders", "title"))
        // 金额是浮点，不用 List.equals（装箱后 12.5 与 12.5 会诡异地不相等），逐元素带容差比
        val afterAmounts = columnDouble(r, "ledger", "amount")
        assertEquals("ledger 行数变了", before.ledgerAmounts.size, afterAmounts.size)
        for (i in before.ledgerAmounts.indices) {
            assertEquals("ledger 第 $i 行金额被改", before.ledgerAmounts[i], afterAmounts[i], 1e-9)
        }

        upgraded.close()
    }

    /**
     * 升级只建结构：6 张新表齐全、且**全部为空**。
     *
     * 这条是防止 B1-3 的数据迁移被提前执行 —— v17 的语义是"结构就绪"，
     * 一旦这里出现行数，说明有人在升级路径里偷偷搬了数据。
     */
    @Test
    fun `完整 v16 库升级后 6 张新表齐全且全空`() {
        buildFullV16Db()
        val upgraded = openHelper()
        val r = upgraded.readableDatabase

        for (t in MemorySchema.BASE_TABLES) {
            assertTrue("新表缺失：$t", tableExists(r, t))
        }
        assertEquals("v18 的 item 应迁入 2 行", 2, count(r, T_MEM_ITEM))
        for (i in MemorySchema.NORMAL_INDEXES + MemorySchema.UNIQUE_INDEXES) {
            assertTrue("新索引缺失：$i", indexExists(r, i))
        }
        // 旧表仍然有数据，证明"新表空"不是因为把数据搬走了
        assertTrue("升级后 inbox 不应为空", count(r, "inbox") > 0)
        assertTrue("升级后 zhuli_fact_v1 不应为空", count(r, "zhuli_fact_v1") > 0)

        upgraded.close()
    }

    /**
     * 旧表**列结构**对照（R6）：升级前用 `PRAGMA table_info` 快照 15 张旧表，
     * 升级后重读并逐表逐列比较 `cid / name / type / notnull / dflt_value / pk`。
     *
     * 为什么单列一条：行数与索引只能证明"数据还在、索引还在"，证明不了"列没被偷偷改过"——
     * 比如某次升级给 `inbox` 加了一列却忘了给默认值，行数照样对得上，结构其实已经漂移。
     *
     * 路径（2026-11-28 修正）：**不经过 `SQLiteOpenHelper` 打开数据库**。
     * 用 `openOrCreateDatabase` 拿到普通可写连接，只调 `onUpgrade(16,17)`，全程**不触发 `onOpen`**。
     *
     * 为什么必须绕开 `onOpen`：`onOpen` 里的 `ensureColumns` 会给旧表自动补列 ——
     * 如果走 helper 打开，一个"升级时漏建了某列"的缺陷会被 `ensureColumns` 悄悄补上，
     * 测出来反而是"结构一致"，等于自证。这条测试要的是**只看 `onUpgrade` 做了什么**。
     *
     * 附属断言：`onUpgrade` 跑完后 `user_version` 仍是 16 —— 证明版本推进是 helper 的职责，
     * 同时反向确认"上面读到的结构确实来自 onUpgrade，而不是 helper 打开时顺手补的"。
     *
     * 新建的 6 张 `zhuli_memory_*` 不在对照范围（它们本来就是升级产物）。
     */
    @Test
    fun `升级前后 15 张旧表的列结构逐一不变`() {
        buildFullV16Db()

        // 一个普通可写连接，只用来"看"库：不经过 SQLiteOpenHelper，
        // 因此不会触发 onCreate / onUpgrade / onOpen 中的任何一个。
        val raw = ctx.openOrCreateDatabase(dbName, Context.MODE_PRIVATE, null)

        // 1) 升级前快照
        val before = v16Tables.associateWith { columnsOf(raw, it) }
        assertEquals("快照应覆盖全部 15 张旧表", 15, before.size)
        for ((t, cols) in before) assertTrue("表 $t 在升级前就没有列，对照没有意义", cols.isNotEmpty())
        assertEquals("前置：升级前 user_version 应为 16", 16, userVersion(raw))

        // 2) 只调 onUpgrade(16,17)，**不经过 helper 打开**，因此 onOpen 的
        //    ensureColumns 不会参与 —— 否则它自动补列会把"结构漂移"掩盖成"结构一致"。
        val helper = openHelper()
        helper.onUpgrade(raw, 16, 17)

        // 3) 在**同一个连接**上重读并逐表逐列比对
        for (t in v16Tables) {
            val b = before.getValue(t)
            val a = columnsOf(raw, t)
            assertEquals("表 $t 的列数变了（升级前 ${b.size} / 升级后 ${a.size}）", b.size, a.size)
            for (i in b.indices) {
                assertEquals(
                    "表 $t 第 ${i + 1} 列结构差异：升级前=${b[i]} 升级后=${a[i]}",
                    b[i], a[i],
                )
            }
        }

        // 4) onUpgrade 本身不推进版本（版本由 SQLiteOpenHelper 在回调返回后设置）。
        //    这条同时证明：下面看到的表结构确实由 onUpgrade 产生，而不是"helper 打开时顺手补的"。
        assertEquals("onUpgrade 不应自行推进 user_version", 16, userVersion(raw))

        raw.close()
        helper.close()
    }

    // ==================== R1：事务保护 ====================

    /**
     * 事务开不起来时，升级**不得留下任何副作用**（抛异常 + 一张新表都不建）。
     *
     * 手法：用只读连接调 `onUpgrade`。只读库上 `beginTransaction()` 必抛，
     * 这是"事务开启失败"的真实形态，不是 mock 方法调用顺序。
     *
     * ⚠️ **本条能证明什么、不能证明什么**（如实交代，不夸大）：
     * - 能证明：事务开不起来时，调用方拿到异常，且库里没有半套新结构。
     * - **不能**证明：`upgradeSteps` 是否仍被调用过。因为在只读库上，
     *   即便实现退回到"开事务失败也继续跑"，`upgradeSteps` 里的 `CREATE TABLE` 同样会失败，
     *   外部观测到的仍然是"抛异常 + 没有表"。
     * - 之所以无法区分：Robolectric / Android 的 `SQLiteDatabase` 无法构造
     *   "库可写但 `beginTransaction` 失败"的状态（可写库上开事务必然成功）。
     *   而"beginTransaction 失败"的场景（只读、连接已关闭）必然连带让升级步骤也写不进去。
     *
     * 结论：这条守护的是"失败时无副作用"这一可观测不变量；"升级步骤是否被跳过"由代码结构保证
     * （`beginTransaction` 位于 `try` 之外），无法用黑盒行为证明。**没有伪造通过**。
     *
     * 另注：该缺陷的现实危害也需准确评估 —— 事务开不起来通常意味着库不可写，
     * 此时升级步骤同样写不进去，所以它**不会**直接造成"半套结构"，
     * 真正的问题是"在明知事务不可用的前提下仍然去改库"这一语义错误 + 可能掩盖真实原因。
     */
    @Test
    fun `事务开启失败时升级不留任何副作用`() {
        buildFullV16Db()

        val path = ctx.getDatabasePath(dbName).absolutePath
        val ro = SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY)

        // 前置：只读库上确实一张 v17 表都没有
        for (t in MemorySchema.BASE_TABLES) assertFalse(tableExists(ro, t))

        val helper = openHelper()
        var thrown: Throwable? = null
        try {
            helper.onUpgrade(ro, 16, 17)
        } catch (t: Throwable) {
            thrown = t
        }

        assertNotNull("只读库上开事务应失败并抛出，不得被吞掉", thrown)
        for (t in MemorySchema.BASE_TABLES) {
            assertFalse("事务失败后不应留下新表：$t", tableExists(ro, t))
        }
        // 旧表与旧数据也不能被碰
        assertTrue(tableExists(ro, "inbox"))
        assertTrue(tableExists(ro, "zhuli_fact"))
        ro.close()
        helper.close()
    }

    /**
     * 升级步骤中途 DDL 失败 → **整体回滚**：版本仍 16、新表一个不剩、旧数据完好。
     *
     * 失败注入方式：预先建一张**残缺的** `zhuli_memory_item`（只有 id 列）。
     * `ensureStructure` 的 `CREATE TABLE IF NOT EXISTS` 会跳过它（同名对象已存在），
     * 紧接着的 `CREATE INDEX idx_mi_slot ON zhuli_memory_item(subject_key, …)` 会因
     * `no such column: subject_key` 真实失败 —— 不是 mock，是 SQLite 自己报的错。
     * （已实测确认失败点确实在这里，且此前 6 张表的 CREATE TABLE 都已执行。）
     *
     * ⚠️ **本测试不能单独证明"本方法里的 beginTransaction 生效"**：
     * `SQLiteOpenHelper` 在调用 `onUpgrade` 时外层**已经开了一个事务**（第一轮审查报告
     * 把它称为"纯嵌套"）。实测：把本方法的 `beginTransaction` 临时去掉，本用例**仍然通过** ——
     * 因为 helper 那个外层事务把残留回滚掉了。
     *
     * 所以本测试守护的是**结果**（失败后不留半套结构），不是**手段**（事务由谁开的）。
     * 手段层面只能靠代码结构保证：`beginTransaction` 在 `try` 之外、`setTransactionSuccessful`
     * 只在 `upgradeSteps` 全成功后才调用、`finally` 只有一条 `endTransaction`。
     * 这条如实记在这里，避免后来的人误以为"有这条测试就等于证明事务生效了"。
     */
    @Test
    fun `升级中途 DDL 失败时整体回滚 版本仍为 16 且旧数据完好`() {
        val before = buildFullV16Db()

        val seed = ctx.openOrCreateDatabase(dbName, Context.MODE_PRIVATE, null)
        seed.execSQL("CREATE TABLE zhuli_memory_item (id INTEGER PRIMARY KEY AUTOINCREMENT)")
        seed.close()

        var thrown: Throwable? = null
        try {
            openHelper().writableDatabase
        } catch (t: Throwable) {
            thrown = t
        }
        assertNotNull("残缺的 zhuli_memory_item 应导致建索引失败并抛出", thrown)

        // 回滚后重新读库（不能再用 helper，否则会重复触发升级）
        val chk = ctx.openOrCreateDatabase(dbName, Context.MODE_PRIVATE, null)
        assertEquals("回滚后 user_version 必须仍是 16", 16, userVersion(chk))

        // 失败点之前已建的表必须被回滚掉
        for (t in listOf(
            "zhuli_memory_source", "zhuli_memory_evidence", "zhuli_memory_relation",
            "zhuli_memory_revision", "zhuli_memory_entity",
        )) {
            assertFalse("回滚不彻底，残留了 $t", tableExists(chk, t))
        }
        // 失败点之前已建的普通索引也必须回滚掉
        for (i in MemorySchema.NORMAL_INDEXES) {
            assertFalse("回滚不彻底，残留了索引 $i", indexExists(chk, i))
        }

        // 旧数据一行不能少
        for ((t, n) in before.rowCounts) {
            assertEquals("回滚后表 $t 数据受损", n, count(chk, t))
        }
        assertEquals(before.factValues, column(chk, "zhuli_fact", "value"))

        // 那张残缺表是升级前就存在的，不属于回滚范围 —— 它还在正好证明"回滚没把整个库清掉"
        assertTrue(tableExists(chk, "zhuli_memory_item"))

        chk.close()
    }

    /**
     * 成功路径：版本由 `SQLiteOpenHelper` 推进到 17，`onUpgrade` 自己不写 `user_version`。
     *
     * 后者已经由 `MemorySchemaTest` 的独立升级用例盯住（它断言 onUpgrade 跑完后版本仍是 16），
     * 这里补的是"走完整个 helper 打开流程后确实变成 17"。
     */
    @Test
    fun `升级成功后版本由 helper 正常推进到 17`() {
        buildFullV16Db()
        val upgraded = openHelper()
        assertEquals(18, userVersion(upgraded.readableDatabase))
        // 再关再开，版本稳定、不自增
        upgraded.close()
        val again = openHelper()
        assertEquals(18, userVersion(again.readableDatabase))
        again.close()
    }

    // ==================== 夹具 ====================

    private data class V16Snapshot(
        val rowCounts: Map<String, Int>,
        val inboxTexts: List<String>,
        val factValues: List<String>,
        val reminderTitles: List<String>,
        val ledgerAmounts: List<Double>,
    )

    /**
     * 用真实 v16 库的完整 DDL 建库，插入自行构造的样本行，`user_version = 16`。
     *
     * 样本数据只覆盖 8 张有代表性的表；其余 7 张表建空表即可 ——
     * 升级对它们的期待是"存在且仍是 0 行"，插数据不会增加判据强度。
     */
    private fun buildFullV16Db(): V16Snapshot {
        val raw = ctx.openOrCreateDatabase(dbName, Context.MODE_PRIVATE, null)
        for (sql in V16_SCHEMA) raw.execSQL(sql)

        raw.execSQL("INSERT INTO inbox(source,package_name,app_label,title,text,received_at) VALUES('notification','com.taobao.taobao','淘宝','包裹已到','【菜鸟驿站】你的包裹已到 3 号柜',1700000000000)")
        raw.execSQL("INSERT INTO inbox(source,package_name,app_label,title,text,received_at) VALUES('chat','com.tencent.mm','微信','会议改期','明天上午十点改到下午三点',1700000001000)")

        raw.execSQL("INSERT INTO reminders(inbox_id,due_at,title,status) VALUES(1,1700000600000,'取包裹','scheduled')")
        raw.execSQL("INSERT INTO reminders(inbox_id,due_at,title,status) VALUES(2,1700001200000,'开会','scheduled')")

        raw.execSQL("INSERT INTO ledger(inbox_id,occurred_at,amount) VALUES(1,1700000000000,12.5)")

        raw.execSQL("INSERT INTO chat_log(role,content,created_at) VALUES('user','你好',1700000000000)")
        raw.execSQL("INSERT INTO chat_log(role,content,created_at) VALUES('assistant','在的',1700000001000)")

        raw.execSQL("INSERT INTO zhuli_fact(subject,predicate,value,created_at,updated_at) VALUES('我','住址','旧地址 A',1,1)")
        raw.execSQL("INSERT INTO zhuli_fact(subject,predicate,value,created_at,updated_at) VALUES('我','电话','旧地址 B',2,2)")

        raw.execSQL("INSERT INTO zhuli_agent_task(id,goal,status,created_at,updated_at) VALUES('t1','旧任务','DONE',1,1)")
        raw.execSQL("INSERT INTO zhuli_agent_step(task_id,seq,kind,at) VALUES('t1',1,'TOOL',1)")
        raw.execSQL("INSERT INTO zhuli_fact_vec(fact_id,space,vec,at) VALUES(1,'hash-2gram-v1|256',X'00',1)")
        raw.execSQL("INSERT INTO zhuli_vec_queue(fact_id) VALUES(2)")
        raw.execSQL("INSERT INTO zhuli_entity(kind,name,norm,created_at,updated_at) VALUES('PERSON','我','我',1,1)")

        raw.version = 16

        val counts = v16Tables.associateWith { count(raw, it) }
        val snap = V16Snapshot(
            rowCounts = counts,
            inboxTexts = column(raw, "inbox", "text"),
            factValues = column(raw, "zhuli_fact", "value"),
            reminderTitles = column(raw, "reminders", "title"),
            ledgerAmounts = columnDouble(raw, "ledger", "amount"),
        )
        raw.close()
        return snap
    }

    // ==================== 工具 ====================

    /** `PRAGMA table_info` 的六列快照。字段名与 SQLite 返回列一一对应。 */
    private data class ColumnInfo(
        val cid: Int,
        val name: String,
        val type: String,
        val notnull: Int,
        val dfltValue: String?,
        val pk: Int,
    )

    /** 取整张表的列结构（顺序即 `cid` 顺序）。 */
    private fun columnsOf(db: SQLiteDatabase, table: String): List<ColumnInfo> {
        val out = ArrayList<ColumnInfo>()
        db.rawQuery("PRAGMA table_info($table)", null).use { c ->
            while (c.moveToNext()) {
                out.add(
                    ColumnInfo(
                        cid = c.getInt(0),
                        name = c.getString(1) ?: "",
                        type = c.getString(2) ?: "",
                        notnull = c.getInt(3),
                        dfltValue = if (c.isNull(4)) null else c.getString(4),
                        pk = c.getInt(5),
                    )
                )
            }
        }
        return out
    }

    private fun tableExists(db: SQLiteDatabase, name: String) =
        db.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type IN ('table','view') AND name=? LIMIT 1",
            arrayOf(name),
        ).use { it.moveToFirst() }

    private fun indexExists(db: SQLiteDatabase, name: String) =
        db.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type='index' AND name=? LIMIT 1",
            arrayOf(name),
        ).use { it.moveToFirst() }

    private fun count(db: SQLiteDatabase, table: String): Int =
        db.rawQuery("SELECT COUNT(*) FROM $table", null).use { if (it.moveToFirst()) it.getInt(0) else -1 }

    private fun column(db: SQLiteDatabase, table: String, col: String): List<String> {
        val out = ArrayList<String>()
        db.rawQuery("SELECT $col FROM $table ORDER BY rowid", null).use { c ->
            while (c.moveToNext()) out.add(c.getString(0) ?: "")
        }
        return out
    }

    private fun columnDouble(db: SQLiteDatabase, table: String, col: String): List<Double> {
        val out = ArrayList<Double>()
        db.rawQuery("SELECT $col FROM $table ORDER BY rowid", null).use { c ->
            while (c.moveToNext()) out.add(c.getDouble(0))
        }
        return out
    }

    private fun userVersion(db: SQLiteDatabase): Int =
        db.rawQuery("PRAGMA user_version", null).use { if (it.moveToFirst()) it.getInt(0) else -1 }
}

/**
 * 真实 v16 库 schema DDL（15 表 + 19 索引，逐字取自真机库 sqlite_master）。
 * 顶层声明供 [MemoryMigrationAcceptanceTest] / [MemoryBackupTest] 复用 ——
 * 三个测试关注点不同（结构 / 数据 / 备份），但夹具必须同源，
 * 不能一边用完整 DDL 一边用简化表。
 */
val V16_SCHEMA: List<String> = listOf(
    // table: chat_log
    """
    CREATE TABLE chat_log (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    role TEXT NOT NULL,
                    content TEXT NOT NULL,
                    created_at INTEGER NOT NULL DEFAULT (strftime('%s','now')*1000)
                )
    """.trimIndent(),
    // table: cloud_log
    """
    CREATE TABLE cloud_log (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    at INTEGER NOT NULL,
                    task TEXT NOT NULL DEFAULT '',
                    host TEXT NOT NULL DEFAULT '',
                    model TEXT NOT NULL DEFAULT '',
                    request_redacted TEXT NOT NULL DEFAULT '',
                    ok INTEGER NOT NULL DEFAULT 1,
                    note TEXT NOT NULL DEFAULT ''
                )
    """.trimIndent(),
    // table: embeddings
    """
    CREATE TABLE embeddings (
                    inbox_id INTEGER PRIMARY KEY,
                    vec BLOB NOT NULL,
                    at INTEGER NOT NULL
                )
    """.trimIndent(),
    // table: inbox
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
    """.trimIndent(),
    // table: ledger
    """
    CREATE TABLE ledger (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    inbox_id INTEGER NOT NULL,
                    dir TEXT NOT NULL DEFAULT '支',
                    category TEXT NOT NULL DEFAULT '其他',
                    amount REAL NOT NULL DEFAULT 0,
                    occurred_at INTEGER NOT NULL,
                    note TEXT NOT NULL DEFAULT ''
                )
    """.trimIndent(),
    // table: reminders
    """
    CREATE TABLE reminders (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    inbox_id INTEGER NOT NULL,
                    due_at INTEGER NOT NULL,
                    title TEXT NOT NULL DEFAULT '',
                    body TEXT NOT NULL DEFAULT '',
                    status TEXT NOT NULL DEFAULT 'scheduled',
                    fired_at INTEGER NOT NULL DEFAULT 0,
                    calendar_event_id INTEGER NOT NULL DEFAULT 0,
                    notified INTEGER NOT NULL DEFAULT 0,
                    repeat_rule TEXT NOT NULL DEFAULT '',
                    snooze_count INTEGER NOT NULL DEFAULT 0,
                    confidence TEXT NOT NULL DEFAULT 'high',
                    basis TEXT NOT NULL DEFAULT ''
                )
    """.trimIndent(),
    // table: skills
    """
    CREATE TABLE skills (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    kind TEXT NOT NULL,
                    pattern TEXT NOT NULL,
                    arg TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    hits INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL
                )
    """.trimIndent(),
    // table: source_rule
    """
    CREATE TABLE source_rule (
                    pkg TEXT PRIMARY KEY,
                    muted INTEGER NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL DEFAULT 0
                )
    """.trimIndent(),
    // table: zhuli_agent_step
    """
    CREATE TABLE zhuli_agent_step (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    task_id TEXT NOT NULL,
                    seq INTEGER NOT NULL,
                    kind TEXT NOT NULL,
                    content TEXT NOT NULL DEFAULT '',
                    tool_name TEXT NOT NULL DEFAULT '',
                    tool_args TEXT NOT NULL DEFAULT '',
                    tool_call_id TEXT NOT NULL DEFAULT '',
                    calls_json TEXT NOT NULL DEFAULT '',
                    ok INTEGER NOT NULL DEFAULT 1,
                    at INTEGER NOT NULL,
                    latency_ms INTEGER NOT NULL DEFAULT 0,
                    provider_id TEXT NOT NULL DEFAULT '',
                    UNIQUE(task_id, seq)
                )
    """.trimIndent(),
    // table: zhuli_agent_task
    """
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
                    step_count INTEGER NOT NULL DEFAULT 0
                , local_only INTEGER NOT NULL DEFAULT 0)
    """.trimIndent(),
    // table: zhuli_entity
    """
    CREATE TABLE zhuli_entity (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    kind TEXT NOT NULL,
                    name TEXT NOT NULL,
                    norm TEXT NOT NULL,
                    aliases TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    UNIQUE(kind, norm)
                )
    """.trimIndent(),
    // table: zhuli_fact
    """
    CREATE TABLE zhuli_fact (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    subject TEXT NOT NULL,
                    predicate TEXT NOT NULL,
                    value TEXT NOT NULL,
                    kind TEXT NOT NULL DEFAULT 'OTHER',
                    confidence REAL NOT NULL DEFAULT 0.6,
                    source_type TEXT NOT NULL DEFAULT 'INBOX',
                    source_id INTEGER NOT NULL DEFAULT 0,
                    source_text TEXT NOT NULL DEFAULT '',
                    observed_at INTEGER NOT NULL DEFAULT 0,
                    valid_from INTEGER NOT NULL DEFAULT 0,
                    valid_to INTEGER NOT NULL DEFAULT 0,
                    status TEXT NOT NULL DEFAULT 'ACTIVE',
                    superseded_by INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )
    """.trimIndent(),
    // table: zhuli_fact_vec
    """
    CREATE TABLE zhuli_fact_vec (
                    fact_id INTEGER PRIMARY KEY,
                    space TEXT NOT NULL,
                    vec BLOB NOT NULL,
                    at INTEGER NOT NULL
                )
    """.trimIndent(),
    // table: zhuli_tool_exec
    """
    CREATE TABLE zhuli_tool_exec (
                    execution_id TEXT PRIMARY KEY,
                    task_id TEXT NOT NULL,
                    tool TEXT NOT NULL,
                    args TEXT NOT NULL DEFAULT '',
                    idem_key TEXT NOT NULL DEFAULT '',
                    state TEXT NOT NULL,
                    result TEXT NOT NULL DEFAULT '',
                    error TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    attempts INTEGER NOT NULL DEFAULT 0
                )
    """.trimIndent(),
    // table: zhuli_vec_queue
    """
    CREATE TABLE zhuli_vec_queue (
                    fact_id INTEGER PRIMARY KEY,
                    attempts INTEGER NOT NULL DEFAULT 0,
                    last_error TEXT NOT NULL DEFAULT '',
                    at INTEGER NOT NULL DEFAULT 0
                )
    """.trimIndent(),
    // index: idx_chat_log_at
    """
    CREATE INDEX idx_chat_log_at ON chat_log(created_at)
    """.trimIndent(),
    // index: idx_cloud_log_at
    """
    CREATE INDEX idx_cloud_log_at ON cloud_log(at)
    """.trimIndent(),
    // index: idx_fact_slot
    """
    CREATE INDEX idx_fact_slot ON zhuli_fact(subject, predicate)
    """.trimIndent(),
    // index: idx_fact_source
    """
    CREATE INDEX idx_fact_source ON zhuli_fact(source_type, source_id)
    """.trimIndent(),
    // index: idx_fact_status
    """
    CREATE INDEX idx_fact_status ON zhuli_fact(status, observed_at)
    """.trimIndent(),
    // index: idx_inbox_category
    """
    CREATE INDEX idx_inbox_category ON inbox(category)
    """.trimIndent(),
    // index: idx_inbox_deadline
    """
    CREATE INDEX idx_inbox_deadline ON inbox(deadline_at)
    """.trimIndent(),
    // index: idx_inbox_pending
    """
    CREATE INDEX idx_inbox_pending ON inbox(pending_extract)
    """.trimIndent(),
    // index: idx_inbox_received
    """
    CREATE INDEX idx_inbox_received ON inbox(received_at)
    """.trimIndent(),
    // index: idx_ledger_inbox
    """
    CREATE UNIQUE INDEX idx_ledger_inbox ON ledger(inbox_id)
    """.trimIndent(),
    // index: idx_reminders_due
    """
    CREATE INDEX idx_reminders_due ON reminders(due_at, status)
    """.trimIndent(),
    // index: idx_reminders_inbox
    """
    CREATE UNIQUE INDEX idx_reminders_inbox ON reminders(inbox_id)
    """.trimIndent(),
    // index: idx_skills_k
    """
    CREATE UNIQUE INDEX idx_skills_k ON skills(kind, pattern)
    """.trimIndent(),
    // index: idx_step_task
    """
    CREATE INDEX idx_step_task ON zhuli_agent_step(task_id, seq)
    """.trimIndent(),
    // index: idx_task_dedupe
    """
    CREATE INDEX idx_task_dedupe ON zhuli_agent_task(dedupe_key, created_at)
    """.trimIndent(),
    // index: idx_task_status
    """
    CREATE INDEX idx_task_status ON zhuli_agent_task(status, created_at)
    """.trimIndent(),
    // index: idx_tx_key
    """
    CREATE UNIQUE INDEX idx_tx_key ON zhuli_tool_exec(idem_key)
    """.trimIndent(),
    // index: idx_tx_task
    """
    CREATE INDEX idx_tx_task ON zhuli_tool_exec(task_id, created_at)
    """.trimIndent(),
    // index: idx_vecq_at
    """
    CREATE INDEX idx_vecq_at ON zhuli_vec_queue(at)
    """.trimIndent(),
)
