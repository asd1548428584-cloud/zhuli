package com.zhuli.memory

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** B 组（精简）：迁移账本 I1–I6 与两条硬停止条件。 */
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
        db.execSQL("CREATE TABLE zhuli_memory_item_stub(x INTEGER)")
        db.execSQL("DROP TABLE zhuli_memory_item_stub")
        MemorySchema.ensureStructure(db)
        db.execSQL("INSERT INTO inbox(id,source) VALUES(1,'chat'),(2,'notification')")
        db.version = 17
        return db
    }

    private fun fact(
        db: android.database.sqlite.SQLiteDatabase,
        id: Int, value: String, type: String = "USER", sid: Int = 0,
    ) {
        db.execSQL(
            "INSERT INTO zhuli_fact(id,subject,predicate,value,kind,confidence,source_type,source_id," +
                "source_text,observed_at,valid_from,valid_to,status,superseded_by,created_at,updated_at) " +
                "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any>(
                id, "我", "住址", value, "ADDRESS", 0.9, type, sid, "测试来源",
                1000L, 0L, 0L, "ACTIVE", 0L, 1000L, 1000L,
            ),
        )
    }

    @Test fun `B01 三行历史迁移后账本全零且旧表改名`() {
        val db = fixture()
        fact(db, 1, "对话里说的地址", "USER", 1)
        fact(db, 2, "模型推断的地址", "INFERRED")
        fact(db, 3, "通知里的地址", "INBOX", 2)
        db.beginTransaction()
        val r = MemoryMigrator.migrate(db, 2_000L, FtsMode.NONE)
        db.setTransactionSuccessful()
        db.endTransaction()
        assertEquals(3, r.legacyRows)
        assertEquals(3, r.inserted)
        assertEquals(0, r.failed)
        assertTrue(r.invariants.values.all { it == 0 })
        assertEquals(FtsMode.NONE.name, r.ftsMode)
        assertFalse(MemorySchema.tableExists(db, "zhuli_fact"))
        assertTrue(MemorySchema.tableExists(db, "zhuli_fact_v1"))
        assertEquals(3, db.rawQuery("SELECT COUNT(*) FROM ${T_MEM_ITEM}", null).use { it.moveToFirst(); it.getInt(0) })
        db.close()
    }

    @Test fun `B02 同键重复合并而不新增 item`() {
        val db = fixture()
        fact(db, 1, "重复地址", "USER", 1)
        fact(db, 2, "重复地址", "USER", 1)
        db.beginTransaction()
        val r = MemoryMigrator.migrate(db, 2_000L, FtsMode.NONE)
        db.setTransactionSuccessful()
        db.endTransaction()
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
        db.beginTransaction()
        try {
            MemoryMigrator.migrate(db, 2_000L, FtsMode.NONE)
        } catch (t: Throwable) {
            thrown = t
        } finally {
            db.endTransaction()
        }
        assertTrue("已有 zhuli_fact_v1 必须停止", thrown != null)
        db.close()
    }
}
