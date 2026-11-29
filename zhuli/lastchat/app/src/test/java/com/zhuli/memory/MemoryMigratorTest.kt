package com.zhuli.memory

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** B 组：迁移账本 I1–I6 与 P1-1…P1-4 定点修复。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.zhuli.testutil.PlainTestApp::class)
class MemoryMigratorTest {

    private lateinit var ctx: Context
    private val name = "migrator_test.db"

    @Before fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.deleteDatabase(name)
    }

    @After fun tearDown() { ctx.deleteDatabase(name) }

    private fun fixture(): android.database.sqlite.SQLiteDatabase {
        val db = ctx.openOrCreateDatabase(name, Context.MODE_PRIVATE, null)
        db.execSQL("CREATE TABLE inbox(id INTEGER PRIMARY KEY, source TEXT)")
        db.execSQL(
            """CREATE TABLE zhuli_fact(
                id INTEGER PRIMARY KEY, subject TEXT, predicate TEXT, value TEXT,
                kind TEXT, confidence REAL, source_type TEXT, source_id INTEGER,
                source_text TEXT, observed_at INTEGER, valid_from INTEGER, valid_to INTEGER,
                status TEXT, superseded_by INTEGER, created_at INTEGER, updated_at INTEGER)""",
        )
        db.execSQL("CREATE TABLE zhuli_fact_vec(fact_id INTEGER PRIMARY KEY, space TEXT, vec BLOB, at INTEGER)")
        db.execSQL(
            "CREATE TABLE zhuli_vec_queue(fact_id INTEGER PRIMARY KEY, attempts INTEGER DEFAULT 0, " +
                "last_error TEXT DEFAULT '', at INTEGER DEFAULT 0)",
        )
        MemorySchema.ensureStructure(db)
        MemorySchema.ensureUniqueIndexes(db)
        db.execSQL("INSERT INTO inbox(id,source) VALUES(1,'chat'),(2,'notification')")
        db.version = 17
        return db
    }

    private fun fact(
        db: android.database.sqlite.SQLiteDatabase,
        id: Int,
        value: String,
        type: String = "USER",
        sid: Int = 0,
        status: String = "ACTIVE",
        confidence: Any = 0.9,
        validTo: Long = 0L,
        supersededBy: Int = 0,
    ) {
        db.execSQL(
            "INSERT INTO zhuli_fact(id,subject,predicate,value,kind,confidence,source_type,source_id," +
                "source_text,observed_at,valid_from,valid_to,status,superseded_by,created_at,updated_at) " +
                "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any>(
                id, "我", "住址", value, "ADDRESS", confidence, type, sid, "测试来源",
                1000L, 0L, validTo, status, supersededBy.toLong(), 1000L, 1000L,
            ),
        )
    }

    private fun vector(db: android.database.sqlite.SQLiteDatabase, id: Int, space: String) {
        db.execSQL(
            "INSERT INTO zhuli_fact_vec(fact_id,space,vec,at) VALUES(?,?,?,?)",
            arrayOf<Any>(id, space, byteArrayOf(1, 2, 3), 1000L),
        )
    }

    private fun run(db: android.database.sqlite.SQLiteDatabase, skip: Set<Long> = emptySet()) =
        try {
            db.beginTransaction()
            val r = MemoryMigrator.migrate(db, 2_000L, FtsMode.NONE, skip)
            db.setTransactionSuccessful()
            r
        } finally {
            db.endTransaction()
        }

    private fun column(db: android.database.sqlite.SQLiteDatabase, sql: String): List<String> =
        db.rawQuery(sql, null).use { c ->
            val out = ArrayList<String>()
            while (c.moveToNext()) out += c.getString(0)
            out
        }

    private fun scalar(db: android.database.sqlite.SQLiteDatabase, sql: String): Int =
        db.rawQuery(sql, null).use { if (it.moveToFirst()) it.getInt(0) else -1 }

    private fun scalarDouble(db: android.database.sqlite.SQLiteDatabase, sql: String): Double =
        db.rawQuery(sql, null).use { if (it.moveToFirst()) it.getDouble(0) else -1.0 }

    // ---------------------------------------------------------------- 基础账本

    @Test fun `B01 三行历史迁移后账本全零且旧表改名`() {
        val db = fixture()
        fact(db, 1, "对话里说的地址", "USER", 1)
        fact(db, 2, "模型推断的地址", "INFERRED")
        fact(db, 3, "通知里的地址", "INBOX", 2)
        val r = run(db)
        assertEquals(3, r.legacyRows)
        assertEquals(3, r.inserted)
        assertEquals(0, r.failed)
        assertTrue(r.invariants.values.all { it == 0 })
        assertFalse(MemorySchema.tableExists(db, "zhuli_fact"))
        assertTrue(MemorySchema.tableExists(db, "zhuli_fact_v1"))
        assertEquals(3, scalar(db, "SELECT COUNT(*) FROM ${T_MEM_ITEM}"))
        db.close()
    }

    @Test fun `B02 同键重复合并而不新增 item`() {
        val db = fixture()
        fact(db, 1, "重复地址", "USER", 1)
        fact(db, 2, "重复地址", "USER", 1)
        val r = run(db)
        assertEquals(2, r.legacyRows)
        assertEquals(1, r.inserted)
        assertEquals(1, r.merged)
        assertEquals(0, r.failed)
        db.close()
    }

    @Test fun `B03 目标旧表已存在时拒绝迁移`() {
        val db = fixture()
        fact(db, 1, "地址")
        db.execSQL("CREATE TABLE zhuli_fact_v1(x INTEGER)")
        var thrown: Throwable? = null
        try { run(db) } catch (t: Throwable) { thrown = t }
        assertTrue("已有 zhuli_fact_v1 必须停止", thrown != null)
        db.close()
    }

    // ---------------------------------------------------------------- P1-1 置信度

    @Test fun `P1_1 置信度 0_1 0_6 0_9 1_0 逐值保真`() {
        val db = fixture()
        val values = listOf(0.1, 0.6, 0.9, 1.0)
        values.forEachIndexed { i, c -> fact(db, i + 1, "置信地址$i", confidence = c) }
        val r = run(db)
        assertEquals(0, r.invalidConfidence)
        val got = db.rawQuery("SELECT confidence FROM $T_MEM_ITEM ORDER BY id", null).use { c ->
            val out = ArrayList<Double>()
            while (c.moveToNext()) out += c.getDouble(0)
            out
        }
        values.forEachIndexed { i, v -> assertEquals("第 $i 行置信度", v, got[i], 1e-9) }
        db.close()
    }

    @Test fun `P1_1 null 置信度按 0_6 处理并计数`() {
        val db = fixture()
        db.execSQL(
            "INSERT INTO zhuli_fact(id,subject,predicate,value,confidence,source_type,status,observed_at," +
                "created_at,updated_at) VALUES(9,'我','住址','空置信',NULL,'USER','ACTIVE',1,1,1)",
        )
        val r = run(db)
        assertEquals(1, r.invalidConfidence)
        assertEquals(0.6, scalarDouble(db, "SELECT confidence FROM $T_MEM_ITEM"), 1e-9)
        db.close()
    }

    // ---------------------------------------------------------------- P1-2 状态

    @Test fun `P1_2 五种旧状态逐一保留`() {
        val db = fixture()
        fact(db, 1, "活动地址", status = "ACTIVE")
        fact(db, 2, "被替代地址", status = "SUPERSEDED")
        fact(db, 3, "已删除地址", status = "DELETED")
        fact(db, 4, "已过期地址", status = "EXPIRED", validTo = 1_500L)
        fact(db, 5, "已拒绝地址", status = "REJECTED")
        val r = run(db)
        assertEquals(0, r.unknownStatus)
        val pairs = column(db, "SELECT value || '=' || status FROM $T_MEM_ITEM ORDER BY id")
        assertTrue(pairs.contains("活动地址=ACTIVE"))
        assertTrue(pairs.contains("被替代地址=SUPERSEDED"))
        assertTrue(pairs.contains("已删除地址=DELETED"))
        assertTrue(pairs.contains("已过期地址=EXPIRED"))
        assertTrue(pairs.contains("已拒绝地址=REJECTED"))
        db.close()
    }

    @Test fun `P1_2 DELETED 与 EXPIRED 不进入有效检索`() {
        val db = fixture()
        fact(db, 1, "有效地址", status = "ACTIVE")
        fact(db, 2, "已删除地址", status = "DELETED")
        fact(db, 3, "已过期地址", status = "EXPIRED")
        run(db)
        val hits = MemoryStore(db, FtsMode.NONE).searchItems("地址", 3_000L, mode = FtsMode.NONE)
        assertEquals(listOf("有效地址"), hits.map { it.value })
        db.close()
    }

    @Test fun `P1_2 superseded_by 在非连续旧 ID 下映射到新 ID`() {
        val db = fixture()
        fact(db, 10, "老值", status = "SUPERSEDED", supersededBy = 20)
        fact(db, 20, "新值", status = "ACTIVE")
        run(db)
        val oldNewId = scalar(db, "SELECT id FROM $T_MEM_ITEM WHERE value='老值'")
        val newNewId = scalar(db, "SELECT id FROM $T_MEM_ITEM WHERE value='新值'")
        assertNotEquals(10, oldNewId)
        assertEquals(
            "superseded_by 应指向新 ID $newNewId",
            newNewId,
            scalar(db, "SELECT superseded_by FROM $T_MEM_ITEM WHERE id=$oldNewId"),
        )
        db.close()
    }

    @Test fun `P1_2 valid_to 映射到 valid_until 且保持原值`() {
        val db = fixture()
        fact(db, 1, "到期地址", status = "EXPIRED", validTo = 123_456L)
        run(db)
        assertEquals(123_456, scalar(db, "SELECT valid_until FROM $T_MEM_ITEM"))
        db.close()
    }

    @Test fun `P1_2 未知状态落 REJECTED 并计数`() {
        val db = fixture()
        fact(db, 1, "怪状态地址", status = "WAT")
        val r = run(db)
        assertEquals(1, r.unknownStatus)
        assertEquals("REJECTED", column(db, "SELECT status FROM $T_MEM_ITEM").single())
        db.close()
    }

    // ---------------------------------------------------------------- P1-3 账本独立

    @Test fun `P1_3 漏处理记录触发 I1 失败而不是自证通过`() {
        val db = fixture()
        fact(db, 1, "地址一")
        fact(db, 2, "地址二")
        var thrown: Throwable? = null
        try { run(db, skip = setOf(2L)) } catch (t: Throwable) { thrown = t }
        assertTrue("漏处理一行必须让 I1 非 0", thrown != null)
        assertTrue(thrown!!.message!!.contains("I1"))
        db.close()
    }

    @Test fun `P1_3 跳过记录仍计入独立基准`() {
        val db = fixture()
        fact(db, 1, "正常地址")
        db.execSQL(
            "INSERT INTO zhuli_fact(id,subject,predicate,value,confidence,source_type,status,observed_at," +
                "created_at,updated_at) VALUES(2,'','','',0.6,'INBOX','ACTIVE',1,1,1)",
        )
        val r = run(db)
        assertEquals(2, r.legacyRows)
        assertEquals(1, r.skippedEmpty)
        assertEquals(0, r.failed)
        db.close()
    }

    // ---------------------------------------------------------------- P1-4 向量

    @Test fun `P1_4 连续 ID 向量正确改挂`() {
        val db = fixture()
        fact(db, 1, "地址一")
        vector(db, 1, "hash-2gram-v1")
        run(db)
        val newId = scalar(db, "SELECT id FROM $T_MEM_ITEM")
        assertEquals(newId, scalar(db, "SELECT fact_id FROM zhuli_fact_vec"))
        db.close()
    }

    @Test fun `P1_4 非连续 ID 不误关联到旧 ID`() {
        val db = fixture()
        fact(db, 77, "地址七十七")
        vector(db, 77, "hash-2gram-v1")
        val r = run(db)
        val newId = scalar(db, "SELECT id FROM $T_MEM_ITEM")
        assertEquals(1, r.vectorMigrated)
        assertEquals(newId, scalar(db, "SELECT fact_id FROM zhuli_fact_vec"))
        assertNotEquals(77, scalar(db, "SELECT fact_id FROM zhuli_fact_vec"))
        db.close()
    }

    @Test fun `P1_4 重复合并后向量不串到别的记忆`() {
        val db = fixture()
        fact(db, 1, "重复地址", sid = 1)
        fact(db, 2, "重复地址", sid = 1)
        vector(db, 1, "hash-2gram-v1")
        vector(db, 2, "semantic-v2")
        val r = run(db)
        val newId = scalar(db, "SELECT id FROM $T_MEM_ITEM")
        assertEquals(1, scalar(db, "SELECT COUNT(*) FROM zhuli_fact_vec"))
        assertEquals(newId, scalar(db, "SELECT fact_id FROM zhuli_fact_vec"))
        assertTrue("冲突向量应进重建队列", r.vectorMerged > 0 && r.rebuildQueued > 0)
        db.close()
    }

    @Test fun `P1_4 不同 embedding space 不串用`() {
        val db = fixture()
        fact(db, 1, "地址甲")
        fact(db, 2, "地址乙")
        vector(db, 1, "hash-2gram-v1")
        vector(db, 2, "semantic-v2")
        val r = run(db)
        assertEquals(2, r.vectorMigrated)
        val spaces = db.rawQuery("SELECT space FROM zhuli_fact_vec ORDER BY fact_id", null).use { c ->
            val out = ArrayList<String>()
            while (c.moveToNext()) out += c.getString(0)
            out
        }
        assertTrue(spaces.contains("hash-2gram-v1"))
        assertTrue(spaces.contains("semantic-v2"))
        db.close()
    }

    @Test fun `P1_4 孤儿向量才允许清理`() {
        val db = fixture()
        fact(db, 1, "正常地址")
        vector(db, 1, "hash-2gram-v1")
        vector(db, 999, "hash-2gram-v1")
        val r = run(db)
        assertEquals(1, r.orphanVectors)
        assertEquals(1, scalar(db, "SELECT COUNT(*) FROM zhuli_fact_vec"))
        db.close()
    }

    // ---------------------------------------------------------------- P1-5 状态隔离去重

    @Test fun `P1_5 ACTIVE 与 DELETED 同内容不互相合并`() {
        val db = fixture()
        fact(db, 1, "同内容地址", sid = 1, status = "ACTIVE")
        fact(db, 2, "同内容地址", sid = 2, status = "DELETED")
        run(db)
        val pairs = column(db, "SELECT status FROM $T_MEM_ITEM ORDER BY id")
        assertEquals(listOf("ACTIVE", "DELETED"), pairs)
        db.close()
    }

    @Test fun `P1_5 交换迁移顺序仍保留删除状态`() {
        val db = fixture()
        fact(db, 1, "同内容地址", sid = 1, status = "DELETED")
        fact(db, 2, "同内容地址", sid = 2, status = "ACTIVE")
        run(db)
        val pairs = column(db, "SELECT status FROM $T_MEM_ITEM ORDER BY id")
        assertEquals(listOf("DELETED", "ACTIVE"), pairs)
        db.close()
    }

    @Test fun `P1_5 ACTIVE 与 SUPERSEDED 同内容不互相合并`() {
        val db = fixture()
        fact(db, 1, "同内容地址", sid = 1, status = "ACTIVE")
        fact(db, 2, "同内容地址", sid = 2, status = "SUPERSEDED")
        run(db)
        assertEquals(listOf("ACTIVE", "SUPERSEDED"), column(db, "SELECT status FROM $T_MEM_ITEM ORDER BY id"))
        db.close()
    }

    @Test fun `P1_5 同状态 ACTIVE 仍能正确合并`() {
        val db = fixture()
        fact(db, 1, "同内容地址", sid = 1, status = "ACTIVE")
        fact(db, 2, "同内容地址", sid = 2, status = "ACTIVE")
        val r = run(db)
        assertEquals(1, r.inserted)
        assertEquals(1, r.merged)
        assertEquals(1, scalar(db, "SELECT COUNT(*) FROM $T_MEM_ITEM"))
        db.close()
    }

    @Test fun `P1_5 混合状态非连续 ID 的 idMap 与 superseded_by 正确`() {
        val db = fixture()
        fact(db, 10, "新地址", sid = 1, status = "ACTIVE")
        fact(db, 20, "新地址", sid = 2, status = "DELETED")
        fact(db, 30, "老地址", sid = 1, status = "SUPERSEDED", supersededBy = 10)
        run(db)
        val newId = scalar(db, "SELECT id FROM $T_MEM_ITEM WHERE value='新地址' AND status='ACTIVE'")
        val deletedId = scalar(db, "SELECT id FROM $T_MEM_ITEM WHERE value='新地址' AND status='DELETED'")
        assertNotEquals(newId, deletedId)
        val oldId = scalar(db, "SELECT id FROM $T_MEM_ITEM WHERE value='老地址'")
        assertEquals(newId, scalar(db, "SELECT superseded_by FROM $T_MEM_ITEM WHERE id=$oldId"))
        db.close()
    }

    // ---------------------------------------------------------------- P1-6 两阶段向量重映射

    @Test fun `P1_6 新旧 ID 完全相同时向量保持正确`() {
        val db = fixture()
        fact(db, 1, "地址一")
        vector(db, 1, "hash-2gram-v1")
        val r = run(db)
        assertEquals(1, r.vectorMigrated)
        assertEquals(1, scalar(db, "SELECT fact_id FROM zhuli_fact_vec"))
        db.close()
    }

    @Test fun `P1_6 新旧 ID 不同时向量改挂新 ID`() {
        val db = fixture()
        fact(db, 77, "地址七十七")
        vector(db, 77, "hash-2gram-v1")
        run(db)
        val newId = scalar(db, "SELECT id FROM $T_MEM_ITEM")
        assertNotEquals(77, newId)
        assertEquals(newId, scalar(db, "SELECT fact_id FROM zhuli_fact_vec"))
        db.close()
    }

    @Test fun `P1_6 新旧 ID 交叉占用时两阶段重映射不撞主键`() {
        val db = fixture()
        // 让新 item 从 2 开始，于是旧 1→新 2（旧向量 2 的原主键），旧 2→新 3。
        db.execSQL("INSERT INTO sqlite_sequence(name,seq) VALUES('zhuli_memory_item',1)")
        fact(db, 1, "地址一")
        fact(db, 2, "地址二")
        vector(db, 1, "hash-2gram-v1")
        vector(db, 2, "semantic-v2")
        val r = run(db)
        assertEquals(2, r.vectorMigrated)
        val pairs = db.rawQuery("SELECT fact_id || '=' || space FROM zhuli_fact_vec ORDER BY fact_id", null).use { c ->
            val out = ArrayList<String>()
            while (c.moveToNext()) out += c.getString(0)
            out
        }
        assertEquals("2=hash-2gram-v1", pairs[0])
        assertEquals("3=semantic-v2", pairs[1])
        db.close()
    }

    @Test fun `P1_6 多条旧记录合并到同一新 ID 时不产生碰撞`() {
        val db = fixture()
        fact(db, 1, "重复地址", sid = 1)
        fact(db, 2, "重复地址", sid = 1)
        vector(db, 1, "hash-2gram-v1")
        vector(db, 2, "hash-2gram-v1")
        val r = run(db)
        val newId = scalar(db, "SELECT id FROM $T_MEM_ITEM")
        assertEquals(1, scalar(db, "SELECT COUNT(*) FROM zhuli_fact_vec"))
        assertEquals(newId, scalar(db, "SELECT fact_id FROM zhuli_fact_vec"))
        assertTrue(r.vectorMerged > 0 && r.rebuildQueued > 0)
        db.close()
    }

    @Test fun `P1_6 冲突导致插入失败时整体回滚`() {
        val db = fixture()
        fact(db, 1, "地址一")
        vector(db, 1, "hash-2gram-v1")
        db.execSQL(
            "CREATE TRIGGER fail_vec BEFORE INSERT ON zhuli_fact_vec " +
                "BEGIN SELECT RAISE(ABORT, 'forced vector failure'); END",
        )
        var thrown: Throwable? = null
        try { run(db) } catch (t: Throwable) { thrown = t }
        assertTrue("向量落库失败必须抛出", thrown != null)
        assertTrue("回滚后旧表必须还在", MemorySchema.tableExists(db, "zhuli_fact"))
        assertFalse("回滚后不得留下改名表", MemorySchema.tableExists(db, "zhuli_fact_v1"))
        assertEquals(0, scalar(db, "SELECT COUNT(*) FROM $T_MEM_ITEM"))
        db.close()
    }

    @Test fun `P1_6 重建队列最终指向新记忆 ID`() {
        val db = fixture()
        // 旧行 1 内容为空会跳过，其向量无法可靠映射；旧行 2 正常迁入。
        fact(db, 1, "")
        fact(db, 2, "有效地址")
        vector(db, 1, "hash-2gram-v1")
        val r = run(db)
        val newId = scalar(db, "SELECT id FROM $T_MEM_ITEM")
        assertEquals(newId, scalar(db, "SELECT fact_id FROM zhuli_vec_queue"))
        assertEquals(0, scalar(db, "SELECT COUNT(*) FROM zhuli_fact_vec"))
        assertTrue(r.unmappedVectors > 0 && r.rebuildQueued > 0)
        db.close()
    }

    // ---------------------------------------------------------------- Duplicate ID 精确映射

    @Test fun `DUP ACTIVE 与 DELETED 同内容同来源各自保留正确 ID`() {
        val db = fixture()
        fact(db, 1, "同内容地址", status = "ACTIVE")
        fact(db, 2, "同内容地址", status = "DELETED")
        run(db)
        val pairs = db.rawQuery("SELECT id, status FROM $T_MEM_ITEM ORDER BY status", null).use { c ->
            val out = HashMap<String, Int>()
            while (c.moveToNext()) out[c.getString(1)] = c.getInt(0)
            out
        }
        assertNotEquals(pairs["ACTIVE"], pairs["DELETED"])
        db.close()
    }

    @Test fun `DUP ACTIVE 同来源重复时 idMap 指向 ACTIVE 而非 DELETED`() {
        val db = fixture()
        fact(db, 1, "同内容地址", status = "ACTIVE")
        fact(db, 2, "同内容地址", status = "ACTIVE")   // Duplicate
        fact(db, 3, "同内容地址", status = "DELETED")  // 同名干扰项
        vector(db, 1, "hash-2gram-v1")
        vector(db, 2, "semantic-v2")
        run(db)
        val activeId = scalar(db, "SELECT id FROM $T_MEM_ITEM WHERE status='ACTIVE'")
        val deletedId = scalar(db, "SELECT id FROM $T_MEM_ITEM WHERE status='DELETED'")
        val vecId = scalar(db, "SELECT fact_id FROM zhuli_fact_vec")
        assertEquals("Duplicate 的向量必须挂在 ACTIVE 新 ID 上", activeId, vecId)
        assertNotEquals(deletedId, vecId)
        db.close()
    }

    @Test fun `DUP DELETED 同来源重复时 idMap 指向 DELETED 而非 ACTIVE`() {
        val db = fixture()
        fact(db, 1, "同内容地址", status = "DELETED")
        fact(db, 2, "同内容地址", status = "DELETED")   // Duplicate
        fact(db, 3, "同内容地址", status = "ACTIVE")    // 同名干扰项
        vector(db, 1, "hash-2gram-v1")
        vector(db, 2, "semantic-v2")
        run(db)
        val deletedId = scalar(db, "SELECT id FROM $T_MEM_ITEM WHERE status='DELETED'")
        val activeId = scalar(db, "SELECT id FROM $T_MEM_ITEM WHERE status='ACTIVE'")
        val vecId = scalar(db, "SELECT fact_id FROM zhuli_fact_vec")
        assertEquals("Duplicate 的向量必须挂在 DELETED 新 ID 上", deletedId, vecId)
        assertNotEquals(activeId, vecId)
        db.close()
    }

    @Test fun `DUP 两种状态的向量分别关联各自新记忆 ID`() {
        val db = fixture()
        fact(db, 1, "同内容地址", status = "ACTIVE")
        fact(db, 2, "同内容地址", status = "DELETED")
        vector(db, 1, "hash-2gram-v1")
        vector(db, 2, "semantic-v2")
        run(db)
        val activeId = scalar(db, "SELECT id FROM $T_MEM_ITEM WHERE status='ACTIVE'")
        val deletedId = scalar(db, "SELECT id FROM $T_MEM_ITEM WHERE status='DELETED'")
        fun vecSpace(id: Int) = db.rawQuery("SELECT space FROM zhuli_fact_vec WHERE fact_id=$id", null).use { c ->
            if (c.moveToFirst()) c.getString(0) else ""
        }
        val activeVec = vecSpace(activeId)
        val deletedVec = vecSpace(deletedId)
        assertEquals("hash-2gram-v1", activeVec)
        assertEquals("semantic-v2", deletedVec)
        db.close()
    }

    @Test fun `DUP SUPERSEDED 指向多状态目标时仍映射正确状态的 ID`() {
        val db = fixture()
        fact(db, 10, "老值", status = "SUPERSEDED", supersededBy = 30)
        fact(db, 30, "新值", status = "ACTIVE")
        fact(db, 40, "新值", status = "ACTIVE")   // Duplicate，应映射回 ACTIVE
        fact(db, 50, "新值", status = "DELETED")  // 同名不同状态
        run(db)
        val oldId = scalar(db, "SELECT id FROM $T_MEM_ITEM WHERE value='老值'")
        val activeId = scalar(db, "SELECT id FROM $T_MEM_ITEM WHERE value='新值' AND status='ACTIVE'")
        val deletedId = scalar(db, "SELECT id FROM $T_MEM_ITEM WHERE value='新值' AND status='DELETED'")
        assertEquals(activeId, scalar(db, "SELECT superseded_by FROM $T_MEM_ITEM WHERE id=$oldId"))
        assertNotEquals(deletedId, scalar(db, "SELECT superseded_by FROM $T_MEM_ITEM WHERE id=$oldId"))
        db.close()
    }

    // ---------------------------------------------------------------- B1-4 故障注入（F1–F4）

    /**
     * 每个故障用例的通用断言：异常冒泡 + 事务整体回滚 + 原始数据完好 +
     * 解除注入后重试成功。任何一条不满足即"部分迁移却标记成功"。
     */
    private fun assertRolledBack(db: android.database.sqlite.SQLiteDatabase, factRows: Int) {
        assertEquals("回滚后 item 应为 0", 0, scalar(db, "SELECT COUNT(*) FROM $T_MEM_ITEM"))
        assertEquals("旧事实完好", factRows, scalar(db, "SELECT COUNT(*) FROM zhuli_fact"))
        assertFalse("回滚后不得改名", MemorySchema.tableExists(db, "zhuli_fact_v1"))
        assertTrue("回滚后源表保留", MemorySchema.tableExists(db, "zhuli_fact"))
    }

    @Test fun `F1 建表完成后故障整体回滚且重试成功`() {
        val db = fixture()
        fact(db, 1, "地址一"); fact(db, 2, "地址二"); fact(db, 3, "地址三")
        MemoryMigrator.MigrationFaultInjection.afterStructure = true
        var thrown: Throwable? = null
        try { run(db) } catch (t: Throwable) { thrown = t }
        assertTrue("应抛注入异常：$thrown", thrown is MemoryMigrator.MigrationFaultException)
        assertTrue("异常点应为 afterStructure", thrown!!.message!!.contains("afterStructure"))
        assertRolledBack(db, 3)
        MemoryMigrator.MigrationFaultInjection.reset()
        val r = run(db)
        assertEquals("failed=0", 0, r.failed)
        assertEquals(3, r.inserted)
        db.close()
    }

    @Test fun `F2 部分数据迁移后故障整体回滚且不残留半迁移`() {
        val db = fixture()
        fact(db, 1, "地址一"); fact(db, 2, "地址二"); fact(db, 3, "地址三")
        MemoryMigrator.MigrationFaultInjection.afterSomeRows = true
        var thrown: Throwable? = null
        try { run(db) } catch (t: Throwable) { thrown = t }
        assertTrue("应抛注入异常：$thrown", thrown is MemoryMigrator.MigrationFaultException)
        assertTrue("异常点应为 afterSomeRows", thrown!!.message!!.contains("afterSomeRows"))
        assertRolledBack(db, 3)
        MemoryMigrator.MigrationFaultInjection.reset()
        val r = run(db)
        assertEquals("failed=0", 0, r.failed)
        assertEquals(3, r.inserted)
        db.close()
    }

    @Test fun `F3 向量迁移完成后故障整体回滚且向量完好`() {
        val db = fixture()
        fact(db, 1, "地址一"); fact(db, 2, "地址二")
        vector(db, 1, "hash-2gram-v1|256")
        MemoryMigrator.MigrationFaultInjection.afterVectors = true
        var thrown: Throwable? = null
        try { run(db) } catch (t: Throwable) { thrown = t }
        assertTrue("应抛注入异常：$thrown", thrown is MemoryMigrator.MigrationFaultException)
        assertTrue("异常点应为 afterVectors", thrown!!.message!!.contains("afterVectors"))
        assertRolledBack(db, 2)
        assertEquals("向量未随事务回滚", 1, scalar(db, "SELECT COUNT(*) FROM zhuli_fact_vec"))
        assertEquals("向量未改挂", 1, scalar(db, "SELECT COUNT(*) FROM zhuli_fact_vec WHERE fact_id=1"))
        MemoryMigrator.MigrationFaultInjection.reset()
        val r = run(db)
        assertEquals("failed=0", 0, r.failed)
        assertEquals(2, r.inserted)
        db.close()
    }

    @Test fun `F4 迁移末尾（账本计算前）故障整体回滚且旧表未改名`() {
        val db = fixture()
        fact(db, 1, "地址一"); fact(db, 2, "地址二")
        MemoryMigrator.MigrationFaultInjection.afterRename = true
        var thrown: Throwable? = null
        try { run(db) } catch (t: Throwable) { thrown = t }
        assertTrue("应抛注入异常：$thrown", thrown is MemoryMigrator.MigrationFaultException)
        assertTrue("异常点应为 afterRename", thrown!!.message!!.contains("afterRename"))
        assertRolledBack(db, 2)
        MemoryMigrator.MigrationFaultInjection.reset()
        val r = run(db)
        assertEquals("failed=0", 0, r.failed)
        assertTrue("重试后旧表应改名", !MemorySchema.tableExists(db, "zhuli_fact"))
        db.close()
    }
}
