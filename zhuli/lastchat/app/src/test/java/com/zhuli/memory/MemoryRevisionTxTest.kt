package com.zhuli.memory

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.zhuli.core.InboxDatabase
import kotlinx.coroutines.runBlocking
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
 * B1 审查修复：修订历史与主操作的事务一致性 + 过期向量清理范围。
 *
 * 真实数据库路径：历史写入失败（表被临时改名模拟）时，主操作必须整体回滚。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.zhuli.testutil.PlainTestApp::class)
class MemoryRevisionTxTest {

    private lateinit var ctx: Context
    private val dbName = "zhuli_inbox.db"
    private val helpers = mutableListOf<InboxDatabase>()

    @Before fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        DatabaseMaintenance.resetForTest()
        ctx.deleteDatabase(dbName)
    }

    @After fun tearDown() {
        helpers.forEach { runCatching { it.close() } }
        helpers.clear()
        DatabaseMaintenance.resetForTest()
        ctx.deleteDatabase(dbName)
    }

    private fun openDb(): InboxDatabase {
        val h = InboxDatabase(ctx)
        helpers += h
        return h
    }

    // ---------------------------------------------------------------- 正常路径

    @Test fun `确认操作主状态与历史记录同时成功`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        repo.ingest(listOf(FactDraft("我", "住址", "文三路 100 号", FactKind.OTHER, 0.5, "来源")),
            SourceType.INBOX, 1, 1_000L, activateThreshold = 0.6,
        )
        val cand = repo.unconfirmed().single()
        repo.confirmFact(cand.id, 2_000L)

        assertEquals(FactStatus.ACTIVE, repo.byId(cand.id)!!.status)
        assertTrue("应留下 CONFIRM 历史", repo.historyOf(cand.id).any { it.changeKind == "CONFIRM" })
        db.close()
    }

    // ---------------------------------------------------------------- 失败回滚

    /**
     * 历史写入失败（把 revision 表改名模拟）→ 主操作必须回滚：
     * 确认不应生效，状态仍是 CANDIDATE。
     */
    @Test fun `历史写入失败时确认回滚且状态不变`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        repo.ingest(listOf(FactDraft("我", "住址", "文三路 100 号", FactKind.OTHER, 0.5, "来源")),
            SourceType.INBOX, 1, 1_000L, activateThreshold = 0.6,
        )
        val cand = repo.unconfirmed().single()

        // 让历史表**写**失败（触发器拦截 INSERT；SELECT 仍可用）。
        // 比改表名安全：不会动 schema，多测试之间不留残留。
        db.writableDatabase.execSQL(
            "CREATE TRIGGER trg_revision_fail BEFORE INSERT ON $T_MEM_REVISION " +
                "BEGIN SELECT RAISE(ABORT, 'revision write blocked'); END",
        )
        try {
            var threw = false
            try {
                repo.confirmFact(cand.id, 2_000L)
            } catch (t: Throwable) {
                threw = true
            }
            assertTrue("历史写入失败必须冒泡（不能静默吞掉）", threw)
            // 主操作必须已回滚：状态仍是 CANDIDATE
            assertEquals("主操作应回滚", FactStatus.UNCONFIRMED, repo.byId(cand.id)!!.status)
            assertFalse("不应留下 CONFIRM 历史", repo.historyOf(cand.id).any { it.changeKind == "CONFIRM" })
        } finally {
            db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS trg_revision_fail")
        }
        db.close()
    }

    /** 失败后事务状态正常：后续操作能继续执行（不残留半个事务）。 */
    @Test fun `历史失败后数据库仍可正常操作`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        repo.ingest(listOf(FactDraft("我", "电话", "13800000000", FactKind.OTHER, 0.5, "来源")),
            SourceType.INBOX, 1, 1_000L, activateThreshold = 0.6,
        )
        val cand = repo.unconfirmed().single()

        db.writableDatabase.execSQL(
            "CREATE TRIGGER trg_revision_fail BEFORE INSERT ON $T_MEM_REVISION " +
                "BEGIN SELECT RAISE(ABORT, 'revision write blocked'); END",
        )
        try {
            runCatching { repo.confirmFact(cand.id, 2_000L) }
        } finally {
            db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS trg_revision_fail")
        }

        // 恢复后重试：应成功且不产生重复历史
        assertTrue("重试应成功", repo.confirmFact(cand.id, 3_000L))
        assertEquals(FactStatus.ACTIVE, repo.byId(cand.id)!!.status)
        val confirms = repo.historyOf(cand.id).count { it.changeKind == "CONFIRM" }
        assertEquals("重试不得产生重复历史", 1, confirms)
        db.close()
    }

    /** 拒绝/删除/纠错同样受事务保护。 */
    @Test fun `拒绝操作历史失败也整体回滚`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        repo.ingest(listOf(FactDraft("我", "别名", "别名甲", FactKind.OTHER, 0.5, "来源")),
            SourceType.INBOX, 1, 1_000L, activateThreshold = 0.6,
        )
        val cand = repo.unconfirmed().single()

        db.writableDatabase.execSQL(
            "CREATE TRIGGER trg_revision_fail BEFORE INSERT ON $T_MEM_REVISION " +
                "BEGIN SELECT RAISE(ABORT, 'revision write blocked'); END",
        )
        try {
            var threw = false
            try {
                repo.rejectFact(cand.id, 2_000L)
            } catch (t: Throwable) {
                threw = true
            }
            assertTrue("拒绝历史失败应冒泡", threw)
            assertEquals("拒绝应回滚", FactStatus.UNCONFIRMED, repo.byId(cand.id)!!.status)
        } finally {
            db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS trg_revision_fail")
        }
        db.close()
    }

    // ---------------------------------------------------------------- 过期清理范围

    @Test fun `过期向量只清理本次过期的记忆`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        val store = MemoryStore(db.readableDatabase)

        // 两条带有效期：一条本次过期、一条未来到期
        store.insert(
            MemoryDraft(
                memoryType = MemoryType.FACT, subject = "我", predicate = "短期",
                value = "酒店", basis = ConfidenceBasis.USER_STATED, confidence = 0.9,
                source = SourceRef.userMessage(), excerpt = "住酒店",
                worldFrom = 1_000L, worldUntil = 5_000L,
            ),
            now = 1_000L,
        )
        store.insert(
            MemoryDraft(
                memoryType = MemoryType.FACT, subject = "我", predicate = "长期",
                value = "自宅", basis = ConfidenceBasis.USER_STATED, confidence = 0.9,
                source = SourceRef.userMessage(), excerpt = "自己家",
                worldFrom = 1_000L, worldUntil = 0L,   // 无有效期
            ),
            now = 1_000L,
        )
        val shortTermId = repo.activeOf("我", "短期").single().id
        val longTermId = repo.activeOf("我", "长期").single().id

        // 给两条都挂向量
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO ${InboxDatabase.TABLE_FACT_VEC}(${InboxDatabase.COL_FV_FACT}," +
                "${InboxDatabase.COL_FV_SPACE},${InboxDatabase.COL_FV_VEC},${InboxDatabase.COL_FV_AT}) VALUES(?,?,?,?)",
            arrayOf<Any>(shortTermId, "hash-2gram-v1|256", byteArrayOf(1, 2, 3), 1_000L),
        )
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO ${InboxDatabase.TABLE_FACT_VEC}(${InboxDatabase.COL_FV_FACT}," +
                "${InboxDatabase.COL_FV_SPACE},${InboxDatabase.COL_FV_VEC},${InboxDatabase.COL_FV_AT}) VALUES(?,?,?,?)",
            arrayOf<Any>(longTermId, "hash-2gram-v1|256", byteArrayOf(4, 5, 6), 1_000L),
        )

        val expired = repo.expireDue(10_000L)
        assertEquals("只应过期短期那条", 1, expired.size)
        assertEquals("过期的应是短期记忆", shortTermId, expired.single())

        assertEquals("过期记忆向量应清理", 0, vecCount(db, shortTermId))
        assertEquals("有效记忆向量不得被删", 1, vecCount(db, longTermId))
        db.close()
    }

    @Test fun `重复过期调用幂等且不重复清理`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        MemoryStore(db.readableDatabase).insert(
            MemoryDraft(
                memoryType = MemoryType.FACT, subject = "我", predicate = "活动",
                value = "展会", basis = ConfidenceBasis.USER_STATED, confidence = 0.9,
                source = SourceRef.userMessage(), excerpt = "展会",
                worldFrom = 1_000L, worldUntil = 5_000L,
            ),
            now = 1_000L,
        )
        val id = repo.activeOf("我", "活动").single().id
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO ${InboxDatabase.TABLE_FACT_VEC}(${InboxDatabase.COL_FV_FACT}," +
                "${InboxDatabase.COL_FV_SPACE},${InboxDatabase.COL_FV_VEC},${InboxDatabase.COL_FV_AT}) VALUES(?,?,?,?)",
            arrayOf<Any>(id, "hash-2gram-v1|256", byteArrayOf(1, 2, 3), 1_000L),
        )

        val first = repo.expireDue(10_000L)
        val second = repo.expireDue(20_000L)
        assertEquals(1, first.size)
        assertEquals("幂等：第二次为空", 0, second.size)
        assertEquals(0, vecCount(db, id))
        db.close()
    }

    private fun vecCount(db: InboxDatabase, id: Long): Int =
        db.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM ${InboxDatabase.TABLE_FACT_VEC} WHERE ${InboxDatabase.COL_FV_FACT}=?",
            arrayOf(id.toString()),
        ).use { if (it.moveToFirst()) it.getInt(0) else -1 }
}