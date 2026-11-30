package com.zhuli.memory

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.zhuli.core.InboxDatabase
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
 * 批次2：记忆生命周期与一致性 —— 孤儿队列清扫、状态守卫、恢复后向量重建。
 *
 * 真实 MemoryRepo / MemoryStore + 真实 SQLite。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.zhuli.testutil.PlainTestApp::class)
class MemoryLifecycleConsistencyTest {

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

    private fun draft(
        subject: String, predicate: String, value: String, conf: Double = 0.9,
    ) = FactDraft(subject, predicate, value, FactKind.OTHER, conf, "来源：$value")

    private fun vecCount(db: InboxDatabase, id: Long): Int =
        db.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM ${InboxDatabase.TABLE_FACT_VEC} WHERE ${InboxDatabase.COL_FV_FACT}=?",
            arrayOf(id.toString()),
        ).use { if (it.moveToFirst()) it.getInt(0) else -1 }

    private fun queueCount(db: InboxDatabase, id: Long): Int =
        db.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM ${InboxDatabase.TABLE_VEC_QUEUE} WHERE ${InboxDatabase.COL_VQ_FACT}=?",
            arrayOf(id.toString()),
        ).use { if (it.moveToFirst()) it.getInt(0) else -1 }

    // ---------------------------------------------------------------- 孤儿清理

    @Test fun `非ACTIVE事实的孤儿队列行被清理`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        // ACTIVE + 过期 + 拒绝 三条
        MemoryStore(db.readableDatabase).insert(
            MemoryDraft(
                memoryType = MemoryType.FACT, subject = "我", predicate = "短期",
                value = "酒店", basis = ConfidenceBasis.USER_STATED, confidence = 0.9,
                source = SourceRef.userMessage(), excerpt = "住酒店",
                worldFrom = 1_000L, worldUntil = 5_000L,
            ),
            now = 1_000L,
        )
        repo.ingest(listOf(draft("我", "长期", "自宅")), SourceType.INBOX, 2, 1_000L)
        repo.ingest(listOf(draft("我", "别名", "别名甲", 0.5)), SourceType.INBOX, 3, 1_000L, activateThreshold = 0.6)
        val shortId = repo.activeOf("我", "短期").single().id
        val longId = repo.activeOf("我", "长期").single().id
        val aliasId = repo.unconfirmed().single().id
        repo.rejectFact(aliasId, 2_000L)
        repo.expireDue(10_000L)   // 短期过期
        // 手动挂向量（模拟 crash 残留）
        for (id in listOf(shortId, longId, aliasId)) {
            db.writableDatabase.execSQL(
                "INSERT OR REPLACE INTO ${InboxDatabase.TABLE_FACT_VEC}(${InboxDatabase.COL_FV_FACT}," +
                    "${InboxDatabase.COL_FV_SPACE},${InboxDatabase.COL_FV_VEC},${InboxDatabase.COL_FV_AT}) VALUES(?,?,?,?)",
                arrayOf<Any>(id, "hash-2gram-v1|256", byteArrayOf(1, 2, 3), 1_000L),
            )
        }
        assertTrue("清理前应有孤儿", repo.vectorHealth().first > 0 || repo.vectorHealth().second > 0)

        val n = repo.purgeDeadQueueAndStaleVectors()
        assertTrue("应清理到孤儿（实际 $n）", n >= 2)

        assertEquals("过期事实的向量应删", 0, vecCount(db, shortId))
        assertEquals("拒绝事实的向量应删", 0, vecCount(db, aliasId))
        assertEquals("ACTIVE 事实的向量不得删", 1, vecCount(db, longId))
        assertEquals("ACTIVE 事实的队列行不得删", 1, queueCount(db, longId))
        // 幂等
        val second = repo.purgeDeadQueueAndStaleVectors()
        assertEquals("重复清理应为 0", 0, second)
        db.close()
    }

    @Test fun `重试上限到达的ACTIVE事实只清队列行不删向量`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        repo.ingest(listOf(draft("我", "车牌", "浙A12345")), SourceType.INBOX, 1, 1_000L)
        val id = repo.activeOf("我", "车牌").single().id
        // 人为把 attempts 推到 3（重试上限）
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO ${InboxDatabase.TABLE_VEC_QUEUE}(${InboxDatabase.COL_VQ_FACT}," +
                "${InboxDatabase.COL_VQ_ATTEMPTS}) VALUES(?,3)",
            arrayOf<Any>(id),
        )
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO ${InboxDatabase.TABLE_FACT_VEC}(${InboxDatabase.COL_FV_FACT}," +
                "${InboxDatabase.COL_FV_SPACE},${InboxDatabase.COL_FV_VEC},${InboxDatabase.COL_FV_AT}) VALUES(?,?,?,?)",
            arrayOf<Any>(id, "hash-2gram-v1|256", byteArrayOf(1, 2, 3), 1_000L),
        )

        val n = repo.purgeDeadQueueAndStaleVectors()
        assertEquals("应清 1 行队列", 1, n)
        assertEquals("ACTIVE 事实的向量必须保留", 1, vecCount(db, id))
        assertEquals("队列行应删", 0, queueCount(db, id))
        db.close()
    }

    @Test fun `向量健康检查返回真实状态`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        repo.ingest(listOf(draft("我", "长期", "自宅")), SourceType.INBOX, 1, 1_000L)
        val longId = repo.activeOf("我", "长期").single().id
        // 孤儿向量（指向不存在的事实）
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO ${InboxDatabase.TABLE_FACT_VEC}(${InboxDatabase.COL_FV_FACT}," +
                "${InboxDatabase.COL_FV_SPACE},${InboxDatabase.COL_FV_VEC},${InboxDatabase.COL_FV_AT}) VALUES(?,?,?,?)",
            arrayOf<Any>(999_999L, "hash-2gram-v1|256", byteArrayOf(1, 2, 3), 1_000L),
        )
        val (stale, dead) = repo.vectorHealth()
        assertEquals("陈旧向量数应为 1", 1, stale)
        assertEquals("孤儿队列行应为 0", 0, dead)
        db.close()
    }

    // ---------------------------------------------------------------- 状态守卫

    @Test fun `裁决不能把已删除记忆变成僵尸SUPERSEDED`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        // 用户陈述的 ACTIVE
        repo.ingest(listOf(draft("我", "住址", "用户说的", 0.95)), SourceType.USER, 0, 1_000L)
        val keepId = repo.activeOf("我", "住址").single().id
        // INBOX 候选
        repo.ingest(listOf(draft("我", "住址", "推断的", 0.9)), SourceType.INBOX, 1, 2_000L)
        val candId = repo.unconfirmed().single().id
        repo.confirmFact(candId, 3_000L)
        // 删除 keep
        repo.deleteFact(keepId, 4_000L)
        assertEquals("删除后为 DELETED", FactStatus.DELETED, repo.byId(keepId)!!.status)

        // 对 DELETED 行裁决：必须被拒（防僵尸）
        assertFalse("DELETED 行不能被裁决成 SUPERSEDED", repo.resolveConflict(candId, keepId, 5_000L))
        assertEquals("状态仍为 DELETED", FactStatus.DELETED, repo.byId(keepId)!!.status)
        assertEquals("候选仍为 ACTIVE", FactStatus.ACTIVE, repo.byId(candId)!!.status)
        db.close()
    }

    @Test fun `裁决不能保留已过期记忆`() = runBlocking {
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
        val expiredId = repo.activeOf("我", "活动").single().id
        repo.expireDue(10_000L)
        assertEquals("已过期", FactStatus.EXPIRED, repo.byId(expiredId)!!.status)
        // 把过期行当 keep 裁决：必须被拒
        assertFalse(repo.resolveConflict(expiredId, expiredId, 20_000L))
        db.close()
    }

    @Test fun `裁决对已拒绝记忆被拒`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        repo.ingest(listOf(draft("我", "别名", "别名甲", 0.5)), SourceType.INBOX, 1, 1_000L, activateThreshold = 0.6)
        val rejected = repo.unconfirmed().single()
        repo.rejectFact(rejected.id, 2_000L)
        // ACTIVE 候选（另一条）
        repo.ingest(listOf(draft("我", "别名", "别名乙", 0.9)), SourceType.INBOX, 2, 2_000L)
        val active = repo.activeOf("我", "别名").single()
        assertFalse("REJECTED 行不能被裁决", repo.resolveConflict(active.id, rejected.id, 3_000L))
        assertEquals("拒绝行状态不变", FactStatus.REJECTED, repo.byId(rejected.id)!!.status)
        db.close()
    }

    // ---------------------------------------------------------------- 恢复重建向量

    @Test fun `恢复成ACTIVE后向量队列重建`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        repo.ingest(listOf(draft("我", "住址", "文三路 100 号")), SourceType.INBOX, 1, 1_000L)
        val id = repo.activeOf("我", "住址").single().id
        // 软删（向量被 dropVector 删除）
        repo.deleteFact(id, 2_000L)
        assertEquals("向量应已删", 0, vecCount(db, id))
        assertEquals("队列行应已删", 0, queueCount(db, id))

        // 恢复
        val result = repo.restoreFact(id, 3_000L)
        assertTrue("恢复应成功", result is RestoreResult.Restored)
        assertEquals("恢复后状态 ACTIVE", FactStatus.ACTIVE, repo.byId(id)!!.status)
        assertEquals("恢复后向量应重新入队", 1, queueCount(db, id))
        db.close()
    }

    @Test fun `恢复成EXPIRED不重建向量也不复活`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        MemoryStore(db.readableDatabase).insert(
            MemoryDraft(
                memoryType = MemoryType.FACT, subject = "我", predicate = "短期",
                value = "酒店", basis = ConfidenceBasis.USER_STATED, confidence = 0.9,
                source = SourceRef.userMessage(), excerpt = "住酒店",
                worldFrom = 1_000L, worldUntil = 5_000L,
            ),
            now = 1_000L,
        )
        val id = repo.activeOf("我", "短期").single().id
        // 先过期再删除：pre_delete_status = EXPIRED，恢复后仍是 EXPIRED（绝不复活）
        repo.expireDue(10_000L)
        assertEquals("应先过期", FactStatus.EXPIRED, repo.byId(id)!!.status)
        repo.deleteFact(id, 20_000L)
        val result = repo.restoreFact(id, 30_000L)
        // 恢复结果应为 Restored(EXPIRED) —— 绝不复活成 ACTIVE
        assertTrue(
            "恢复后不应是 ACTIVE（实际 ${result::class.simpleName}）",
            result is RestoreResult.Restored && result.status == MemoryStatus.EXPIRED,
        )
        assertEquals("不应重建向量（EXPIRED 不是有效记忆）", 0, queueCount(db, id))
        db.close()
    }

    // ---------------------------------------------------------------- 连续更新历史链

    @Test fun `连续纠错形成完整可追溯历史链`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        repo.ingest(listOf(draft("我", "住址", "旧地址", 0.95)), SourceType.USER, 0, 1_000L)
        val oldId = repo.activeOf("我", "住址").single().id
        val n1 = repo.correct(oldId, "地址乙", 2_000L)!!
        val n2 = repo.correct(n1, "地址丙", 3_000L)!!

        // 每次纠错在被取代的行上留一条 CORRECT 修订（oldId 与 n1 各一条）
        assertTrue("oldId 应有 CORRECT 修订", repo.historyOf(oldId).any { it.changeKind == "CORRECT" })
        assertTrue("n1 应有 CORRECT 修订", repo.historyOf(n1).any { it.changeKind == "CORRECT" })
        // revision_no 连续
        val nos = repo.historyOf(oldId).map { it.revisionNo }
        assertEquals("修订号应连续", nos, nos.sorted())
        // 旧值仍可追溯
        assertEquals("旧值 SUPERSEDED", FactStatus.SUPERSEDED, repo.byId(oldId)!!.status)
        assertEquals("地址乙 SUPERSEDED", FactStatus.SUPERSEDED, repo.byId(n1)!!.status)
        assertEquals("地址丙 ACTIVE", FactStatus.ACTIVE, repo.byId(n2)!!.status)
        db.close()
    }
}
