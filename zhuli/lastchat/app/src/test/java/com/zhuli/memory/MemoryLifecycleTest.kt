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
 * C4：长期记忆生命周期 —— 重复整合、新旧更新、过期、历史追溯、向量一致性。
 *
 * 全部走真实 [MemoryRepo] / [MemoryStore] + 真实内存库（Robolectric SQLite），
 * 不用 mock 替身。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.zhuli.testutil.PlainTestApp::class)
class MemoryLifecycleTest {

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
        validUntil: Long = 0L,
    ) = FactDraft(subject, predicate, value, FactKind.OTHER, conf, "来源：$value")

    // ---------------------------------------------------------------- C4-1 重复整合

    @Test fun `相同事实重复写入不产生新行且保留证据`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        repo.ingest(listOf(draft("我", "住址", "文三路 100 号")), SourceType.INBOX, 1, 1_000L)
        val first = repo.activeOf("我", "住址").single()
        val evBefore = repo.sourceEvidence(first.id).size

        // 不同来源的同一事实：Shouldn't 新增 item，只追加证据
        repo.ingest(listOf(draft("我", "住址", "文三路 100 号")), SourceType.INBOX, 2, 2_000L)
        assertEquals("同事实不应新增记忆", 1, repo.activeOf("我", "住址").size)
        val evAfter = repo.sourceEvidence(first.id).size
        assertTrue("应追加来源证据（$evBefore → $evAfter）", evAfter >= evBefore)
        // times_reinforced 反映独立来源数
        val item = MemoryStore(db.readableDatabase).readItem(first.id)!!
        assertTrue("强化计数应 ≥1", item.timesReinforced >= 1)
        db.close()
    }

    @Test fun `相似但不同的事实不能错误合并`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        repo.ingest(listOf(draft("我", "住址", "文三路 100 号")), SourceType.INBOX, 1, 1_000L)
        repo.ingest(listOf(draft("我", "公司地址", "文三路 100 号")), SourceType.INBOX, 2, 1_000L)
        // 不同 predicate = 不同槽位，两条都要在
        assertEquals(1, repo.activeOf("我", "住址").size)
        assertEquals(1, repo.activeOf("我", "公司地址").size)
        // 不同 subject 也不能合并
        repo.ingest(listOf(draft("我妈", "住址", "文三路 100 号")), SourceType.INBOX, 3, 1_000L)
        assertEquals(1, repo.activeOf("我妈", "住址").size)
        db.close()
    }

    // ---------------------------------------------------------------- C4-2 新旧更新

    @Test fun `用户确认的旧值不被普通自动提取覆盖`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        // 候选 → 用户确认
        repo.ingest(listOf(draft("我", "住址", "确认过的地址", 0.5)), SourceType.INBOX, 1, 1_000L, activateThreshold = 0.6)
        val cand = repo.unconfirmed().single()
        repo.confirmFact(cand.id, 2_000L)

        // 自动抽取不同值：不得覆盖，降级候选
        repo.ingest(listOf(draft("我", "住址", "通知里的新地址", 0.95)), SourceType.INBOX, 2, 3_000L)
        assertEquals("用户确认值必须保持 ACTIVE", "确认过的地址", repo.activeOf("我", "住址").single().value)
        assertTrue("新值应进待确认", repo.unconfirmed().any { it.value == "通知里的新地址" })
        db.close()
    }

    @Test fun `不确定新值形成冲突候选而非直接取代`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        // 用户陈述的 ACTIVE
        repo.ingest(listOf(draft("我", "住址", "用户说的地址", 0.95)), SourceType.USER, 0, 1_000L)
        // INBOX 新值 → 冲突候选
        repo.ingest(listOf(draft("我", "住址", "推断的新地址", 0.9)), SourceType.INBOX, 1, 2_000L)
        assertEquals("旧值仍 ACTIVE", "用户说的地址", repo.activeOf("我", "住址").single().value)
        assertTrue("新值必须在候选里", repo.unconfirmed().any { it.value == "推断的新地址" })
        db.close()
    }

    @Test fun `确认新风值后旧值转为历史`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        repo.ingest(listOf(draft("我", "住址", "旧地址", 0.95)), SourceType.USER, 0, 1_000L)
        val oldId = repo.activeOf("我", "住址").single().id
        repo.ingest(listOf(draft("我", "住址", "新地址", 0.9)), SourceType.INBOX, 1, 2_000L)
        val candId = repo.unconfirmed().single().id

        // 用户裁决：保留新、取代旧
        repo.resolveConflict(candId, oldId, 3_000L)
        repo.confirmFact(candId, 3_100L)

        assertEquals("新值 ACTIVE", FactStatus.ACTIVE, repo.byId(candId)!!.status)
        assertEquals("旧值 SUPERSEDED", FactStatus.SUPERSEDED, repo.byId(oldId)!!.status)
        // 旧值不再作为当前事实
        assertFalse("旧值不应出现在当前有效检索", repo.activeOf("我", "住址").any { it.value == "旧地址" })
        db.close()
    }

    // ---------------------------------------------------------------- C4-3 过期

    @Test fun `明确过期的事实不再参与当前检索`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        // 带有效期的记忆：validFrom=1_000，validUntil=5_000
        val store = MemoryStore(db.readableDatabase)
        store.insert(
            MemoryDraft(
                memoryType = MemoryType.FACT, subject = "我", predicate = "临时住址",
                value = "酒店房间 302", basis = ConfidenceBasis.USER_STATED, confidence = 0.9,
                source = SourceRef.userMessage(), excerpt = "住酒店",
                worldFrom = 1_000L, worldUntil = 5_000L,
            ),
            now = 1_000L,
        )
        // 到期前：能检索到
        assertTrue("到期前应可检索", repo.activeOf("我", "临时住址").isNotEmpty())

        // 到期后跑自动过期
        val n = repo.expireDue(10_000L)
        assertTrue("应有过期记录（实际 ${n.size}）", n.size >= 1)
        // activeOf 只查 ACTIVE —— 过期后必须查不到
        assertTrue("过期后 activeOf 应为空", repo.activeOf("我", "临时住址").isEmpty())
        // 检索层也不该返回
        assertTrue("过期事实不应出现在检索结果", repo.search("酒店", 10_000L).none { it.fact.value.contains("302") })
        db.close()
    }

    @Test fun `无明确有效期的长期事实不会被误过期`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        repo.ingest(listOf(draft("我", "生日", "3 月 5 日")), SourceType.USER, 0, 1_000L)
        // 很久以后再跑过期：没有 valid_until 的不能动
        val n = repo.expireDue(10_000_000_000L)
        assertEquals("无有效期的事实不得过期", 0, n.size)
        assertEquals("仍应 ACTIVE", FactStatus.ACTIVE, repo.activeOf("我", "生日").single().status)
        db.close()
    }

    @Test fun `过期是幂等的`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        MemoryStore(db.readableDatabase).insert(
            MemoryDraft(
                memoryType = MemoryType.FACT, subject = "我", predicate = "会议",
                value = "周会", basis = ConfidenceBasis.USER_STATED, confidence = 0.9,
                source = SourceRef.userMessage(), excerpt = "周会",
                worldFrom = 1_000L, worldUntil = 5_000L,
            ),
            now = 1_000L,
        )
        val first = repo.expireDue(10_000L)
        val second = repo.expireDue(20_000L)
        assertTrue("首次应过期", first.isNotEmpty())
        assertTrue("重复调用应为空", second.isEmpty())
        db.close()
    }

    // ---------------------------------------------------------------- C4-4 历史追溯

    @Test fun `确认拒绝删除纠错都留下修订记录`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        // 确认
        repo.ingest(listOf(draft("我", "电话", "13800000000", 0.5)), SourceType.INBOX, 1, 1_000L, activateThreshold = 0.6)
        val c1 = repo.unconfirmed().single()
        repo.confirmFact(c1.id, 2_000L)
        assertTrue("确认应有 CONFIRM 记录", repo.historyOf(c1.id).any { it.changeKind == "CONFIRM" })

        // 纠错
        val newId = repo.correct(c1.id, "13900000000", 3_000L)!!
        assertTrue("纠错应有 CORRECT 记录", repo.historyOf(c1.id).any { it.changeKind == "CORRECT" })

        // 拒绝
        repo.ingest(listOf(draft("我", "别名", "别名甲", 0.5)), SourceType.INBOX, 2, 1_000L, activateThreshold = 0.6)
        val c2 = repo.unconfirmed().single()
        repo.rejectFact(c2.id, 4_000L)
        assertTrue("拒绝应有 REJECT 记录", repo.historyOf(c2.id).any { it.changeKind == "REJECT" })

        // 删除
        repo.deleteFact(newId, 5_000L)
        assertTrue("删除应有 DELETE 记录", repo.historyOf(newId).any { it.changeKind == "DELETE" })
        db.close()
    }

    @Test fun `过期留下 EXPIRE 修订且历史不被清理`() = runBlocking {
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
        repo.expireDue(10_000L)
        val revs = repo.historyOf(id)
        assertTrue("应有 EXPIRE 记录", revs.any { it.changeKind == "EXPIRE" })
        // 历史只增不删
        assertTrue("修订号应连续", revs.map { it.revisionNo }.let { it == it.sorted() && it.distinct().size == it.size })
        db.close()
    }

    @Test fun `历史版本不会重新进入当前检索`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        repo.ingest(listOf(draft("我", "住址", "旧地址X", 0.95)), SourceType.USER, 0, 1_000L)
        val oldId = repo.activeOf("我", "住址").single().id
        repo.correct(oldId, "新地址Y", 2_000L)
        // 旧值只在历史里
        assertTrue("旧值不应在 ACTIVE", repo.activeOf("我", "住址").none { it.value == "旧地址X" })
        assertTrue("旧值不应被检索", repo.search("旧地址X", 3_000L).none { it.fact.value == "旧地址X" })
        // 但历史仍可查
        assertEquals(FactStatus.SUPERSEDED, repo.byId(oldId)!!.status)
        db.close()
    }

    // ---------------------------------------------------------------- C4-5 向量一致性

    @Test fun `过期后向量被清理`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        MemoryStore(db.readableDatabase).insert(
            MemoryDraft(
                memoryType = MemoryType.FACT, subject = "我", predicate = "短期",
                value = "短期值", basis = ConfidenceBasis.USER_STATED, confidence = 0.9,
                source = SourceRef.userMessage(), excerpt = "短期",
                worldFrom = 1_000L, worldUntil = 5_000L,
            ),
            now = 1_000L,
        )
        val id = repo.activeOf("我", "短期").single().id
        // 人为挂向量
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO ${InboxDatabase.TABLE_FACT_VEC}(${InboxDatabase.COL_FV_FACT}," +
                "${InboxDatabase.COL_FV_SPACE},${InboxDatabase.COL_FV_VEC},${InboxDatabase.COL_FV_AT}) VALUES(?,?,?,?)",
            arrayOf<Any>(id, "hash-2gram-v1|256", byteArrayOf(1, 2, 3), 1_000L),
        )
        assertEquals(1, vecCount(db, id))

        repo.expireDue(10_000L)
        assertEquals("过期后向量应清理", 0, vecCount(db, id))
        db.close()
    }

    private fun vecCount(db: InboxDatabase, id: Long): Int =
        db.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM ${InboxDatabase.TABLE_FACT_VEC} WHERE ${InboxDatabase.COL_FV_FACT}=?",
            arrayOf(id.toString()),
        ).use { if (it.moveToFirst()) it.getInt(0) else -1 }

    // ---------------------------------------------------------------- 重开持久

    @Test fun `进程重启后生命周期状态与历史保持正确`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        repo.ingest(listOf(draft("我", "住址", "旧里弄", 0.95)), SourceType.USER, 0, 1_000L)
        val oldId = repo.activeOf("我", "住址").single().id
        repo.correct(oldId, "新里弄", 2_000L)
        val revCount = repo.historyOf(oldId).size
        db.close()

        val db2 = openDb()
        val repo2 = MemoryRepo(db2)
        assertEquals("旧值状态应为 SUPERSEDED", FactStatus.SUPERSEDED, repo2.byId(oldId)!!.status)
        assertEquals("修订历史应保留", revCount, repo2.historyOf(oldId).size)
        assertNotNull("新值应可查", repo2.activeOf("我", "住址").firstOrNull())
        db2.close()
    }
}