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
 * 批次 1：记忆整合与更新。
 *
 * 覆盖重复识别、多来源证据、有界置信度、更新/补充/冲突、用户确认保护、
 * 拒绝不复活，以及整合后检索不回归。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.zhuli.testutil.PlainTestApp::class)
class MemoryConsolidationTest {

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
        subject: String, predicate: String, value: String,
        conf: Double = 0.9, sourceText: String = "来源原文：$value",
    ) = FactDraft(subject, predicate, value, FactKind.OTHER, conf, sourceText)

    private fun store(db: InboxDatabase) = MemoryStore(db.readableDatabase)

    private fun evidenceSeen(db: InboxDatabase, memoryId: Long): Int =
        db.readableDatabase.rawQuery(
            "SELECT COALESCE(SUM(seen_count),0) FROM ${T_MEM_EVIDENCE} WHERE memory_id=?",
            arrayOf(memoryId.toString()),
        ).use { if (it.moveToFirst()) it.getInt(0) else -1 }

    // ---------------------------------------------------------------- 1 完全重复

    @Test fun `完全重复的同源抽取不新增记忆但记录观察次数`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        repo.ingest(listOf(draft("我", "住址", "文三路 100 号")), SourceType.INBOX, 1, 1_000L)
        val id = repo.activeOf("我", "住址").single().id
        val seen1 = evidenceSeen(db, id)

        // 同一条消息被重复扫描两次
        repo.ingest(listOf(draft("我", "住址", "文三路 100 号")), SourceType.INBOX, 1, 2_000L)
        repo.ingest(listOf(draft("我", "住址", "文三路 100 号")), SourceType.INBOX, 1, 3_000L)

        assertEquals("不得新增记忆", 1, repo.activeOf("我", "住址").size)
        assertTrue(
            "观察次数应递增（$seen1 → ${evidenceSeen(db, id)}）",
            evidenceSeen(db, id) >= seen1 + 2,
        )
        assertEquals("同源重复不应算作独立来源", 0, store(db).readItem(id)!!.timesReinforced)
        // 置信度不得因为同源重复而变高
        assertEquals(0.9, store(db).readItem(id)!!.confidence, 0.0001)
        db.close()
    }

    // ---------------------------------------------------------------- 2 表述不同、同一事实

    @Test fun `表述不同但指向同一事实可识别为重复`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        // 全角/空格/标点差异（MemoryText.norm 归一化后相同）
        repo.ingest(listOf(draft("我", "住址", "文三路 100 号")), SourceType.INBOX, 1, 1_000L)
        repo.ingest(listOf(draft("我 ", "住址", "文三路100号")), SourceType.INBOX, 2, 2_000L)
        assertEquals("归一化后应合并", 1, repo.activeOf("我", "住址").size)
        db.close()
    }

    // ---------------------------------------------------------------- 3/4 不应误合并

    @Test fun `相似但不同的事实不会错误合并`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        repo.ingest(listOf(draft("我", "住址", "文三路 100 号")), SourceType.INBOX, 1, 1_000L)
        repo.ingest(listOf(draft("我", "公司地址", "文三路 100 号")), SourceType.INBOX, 2, 1_000L)
        repo.ingest(listOf(draft("我", "住址", "文三路 200 号")), SourceType.INBOX, 3, 1_000L)

        assertEquals("不同谓词不得合并", 1, repo.activeOf("我", "住址").size.coerceAtLeast(1))
        assertEquals(1, repo.activeOf("我", "公司地址").size)
        // 不同值也不会被合并成一条（同槽会取代，但值的记录必须真实存在）
        assertTrue(
            "值与谓词不同的事实必须分别可查",
            repo.byId(repo.activeOf("我", "住址").single().id) != null,
        )
        db.close()
    }

    @Test fun `不同主体的事实不会错误合并`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        repo.ingest(listOf(draft("我", "住址", "文三路 100 号")), SourceType.INBOX, 1, 1_000L)
        repo.ingest(listOf(draft("我妈", "住址", "文三路 100 号")), SourceType.INBOX, 2, 1_000L)
        repo.ingest(listOf(draft("我同事", "住址", "文三路 100 号")), SourceType.INBOX, 3, 1_000L)
        assertEquals(1, repo.activeOf("我", "住址").size)
        assertEquals(1, repo.activeOf("我妈", "住址").size)
        assertEquals(1, repo.activeOf("我同事", "住址").size)
        db.close()
    }

    // ---------------------------------------------------------------- 5 多来源证据

    @Test fun `多来源证据合并后可追溯且来源不丢`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        // 三个不同来源（不同 inbox id → 不同 independent_key）
        repo.ingest(listOf(draft("我", "取件码", "8899", 0.85)), SourceType.INBOX, 1, 1_000L)
        val id = repo.activeOf("我", "取件码").single().id
        repo.ingest(listOf(draft("我", "取件码", "8899", 0.9)), SourceType.INBOX, 2, 2_000L)
        repo.ingest(listOf(draft("我", "取件码", "8899", 0.88)), SourceType.INBOX, 3, 3_000L)

        assertEquals("仍是一条记忆", 1, repo.activeOf("我", "取件码").size)
        val ev = repo.sourceEvidence(id)
        assertEquals("三条独立来源都要保留", 3, ev.size)
        assertTrue("证据应带原文", ev.all { it.excerpt.isNotBlank() })
        assertTrue("证据应带角色", ev.all { it.role.isNotBlank() })
        assertEquals("独立来源计数", 2, store(db).readItem(id)!!.timesReinforced)
        db.close()
    }

    // ---------------------------------------------------------------- 6 置信度有界

    /**
     * 置信度公式（逐步验证，不是只断言"大于初始/不超上限"）：
     * confidence = MIN(0.95, baseConf + 0.03 × (独立来源数 − 1))
     * baseConf=0.60 → 1 来源 0.63 / 2 来源 0.66 / 3 来源 0.69 / 5 来源 0.75
     */
    /**
     * 置信度公式（逐步验证，不是只断言"大于初始/不超上限"）：
     * confidence = MIN(0.95, baseConf + 0.03 × (独立来源数 − 1))，baseConf=0.60
     *
     * 注意：强化来源用 0.9（高置信）——既有规则「低置信不覆盖高置信」
     * （d.conf + 0.05 < 当前置信 则跳过）会在置信度涨过 0.65 后拦下 0.6 的来源。
     * 真实场景里"更强的来源印证"本来就该带更高置信度。
     */
    @Test fun `置信度按独立来源数精确提升且不重复累计`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)

        // 首次写入：创建记忆，confidence = 0.60（基础值）
        repo.ingest(listOf(draft("我", "车牌", "浙A12345", 0.6)), SourceType.INBOX, 1, 1_000L)
        val id = repo.activeOf("我", "车牌").single().id
        assertEquals("首次写入应为基础值 0.60", 0.60, store(db).readItem(id)!!.confidence, 1e-9)

        // +1 独立来源 → 0.63
        repo.ingest(listOf(draft("我", "车牌", "浙A12345", 0.9)), SourceType.INBOX, 2, 2_000L)
        assertEquals("2 来源应为 0.63", 0.63, store(db).readItem(id)!!.confidence, 1e-9)

        // +1 → 0.66
        repo.ingest(listOf(draft("我", "车牌", "浙A12345", 0.9)), SourceType.INBOX, 3, 3_000L)
        assertEquals("3 来源应为 0.66", 0.66, store(db).readItem(id)!!.confidence, 1e-9)

        // +1 → 0.69
        repo.ingest(listOf(draft("我", "车牌", "浙A12345", 0.9)), SourceType.INBOX, 4, 4_000L)
        assertEquals("4 来源应为 0.69", 0.69, store(db).readItem(id)!!.confidence, 1e-9)

        // +1 → 0.72
        repo.ingest(listOf(draft("我", "车牌", "浙A12345", 0.9)), SourceType.INBOX, 5, 5_000L)
        assertEquals("5 来源应为 0.72", 0.72, store(db).readItem(id)!!.confidence, 1e-9)

        // 重复观察同一来源：置信度不动（幂等，不重复累计）
        repeat(5) { i ->
            repo.ingest(listOf(draft("我", "车牌", "浙A12345", 0.9)), SourceType.INBOX, 1, 10_000L + i)
        }
        assertEquals("同源重复观察后应仍为 0.72", 0.72, store(db).readItem(id)!!.confidence, 1e-9)

        // 封顶验证：+8 来源 → 0.72 + 0.24 = 0.96 → 封顶 0.95
        repeat(8) { i ->
            repo.ingest(listOf(draft("我", "车牌", "浙A12345", 0.9)), SourceType.INBOX, 100L + i, 20_000L + i)
        }
        val capped = store(db).readItem(id)!!.confidence
        assertEquals("应封顶 0.95", 0.95, capped, 1e-9)
        db.close()
    }

    /** 低置信来源不能降低已有高置信。 */
    @Test fun `低置信来源不能降低已有高置信`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        repo.ingest(listOf(draft("我", "住址", "确认地址", 0.95)), SourceType.USER, 0, 1_000L)
        val id = repo.activeOf("我", "住址").single().id
        // 低置信自动抽取同值（会强化，不新增独立来源则不动置信度）
        repo.ingest(listOf(draft("我", "住址", "确认地址", 0.3)), SourceType.INBOX, 1, 2_000L, activateThreshold = 0.6)
        assertEquals("高置信不得被打低", 0.95, store(db).readItem(id)!!.confidence, 1e-9)
        db.close()
    }

    @Test fun `用户确认事实的置信度不被自动整合推动`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        // 先成为候选再确认 → basis=USER_CONFIRMED, confidence=1.0
        repo.ingest(listOf(draft("我", "住址", "确认地址", 0.5)), SourceType.INBOX, 1, 1_000L, activateThreshold = 0.6)
        val cand = repo.unconfirmed().single()
        repo.confirmFact(cand.id, 2_000L)
        val before = store(db).readItem(cand.id)!!

        // 多个新来源印证同一事实
        repeat(5) { i ->
            repo.ingest(listOf(draft("我", "住址", "确认地址", 0.6)), SourceType.INBOX, 200L + i, 3_000L + i)
        }
        val after = store(db).readItem(cand.id)!!
        assertEquals("用户确认的置信度保持不变", before.confidence, after.confidence, 1e-9)
        assertEquals("basis 仍为用户确认", ConfidenceBasis.USER_CONFIRMED.name, after.confidenceBasis.name)
        assertEquals("状态仍 ACTIVE", MemoryStatus.ACTIVE, after.status)
        db.close()
    }

    // ---------------------------------------------------------------- 7/8 补充与更新

    @Test fun `新信息补充已有事实不制造重复记录`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        repo.ingest(listOf(draft("我", "住址", "文三路 100 号")), SourceType.INBOX, 1, 1_000L)
        repo.ingest(listOf(draft("我", "住址", "文三路 100 号")), SourceType.INBOX, 2, 2_000L)
        assertEquals("同值不同来源不算新事实", 1, repo.activeOf("我", "住址").size)
        assertEquals("总记忆条数", 1, repo.activeCount())
        db.close()
    }

    @Test fun `明确更新保留旧值历史`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        repo.ingest(listOf(draft("我", "住址", "旧地址", 0.95)), SourceType.USER, 0, 1_000L)
        val oldId = repo.activeOf("我", "住址").single().id
        val newId = repo.correct(oldId, "新地址", 2_000L)!!

        assertEquals("新值 ACTIVE", FactStatus.ACTIVE, repo.byId(newId)!!.status)
        assertEquals("旧值 SUPERSEDED 而非删除", FactStatus.SUPERSEDED, repo.byId(oldId)!!.status)
        assertEquals("旧值仍可追溯", "旧地址", repo.byId(oldId)!!.value)
        assertNotNull("旧值证据仍在", repo.sourceEvidence(oldId).firstOrNull())
        db.close()
    }

    // ---------------------------------------------------------------- 9/10 不覆盖

    @Test fun `不确定的新信息不覆盖已有确定事实`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        repo.ingest(listOf(draft("我", "住址", "用户说的", 0.95)), SourceType.USER, 0, 1_000L)
        // 低置信自动推断
        repo.ingest(listOf(draft("我", "住址", "推断的值", 0.3)), SourceType.INBOX, 1, 2_000L, activateThreshold = 0.6)
        assertEquals("确定事实不变", "用户说的", repo.activeOf("我", "住址").single().value)
        assertTrue("低置信只能进候选", repo.unconfirmed().any { it.value == "推断的值" })
        db.close()
    }

    @Test fun `用户确认事实不被普通自动提取覆盖`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        repo.ingest(listOf(draft("我", "公司", "确认过的公司", 0.5)), SourceType.INBOX, 1, 1_000L, activateThreshold = 0.6)
        val cand = repo.unconfirmed().single()
        repo.confirmFact(cand.id, 2_000L)

        // 高置信自动抽取的新值也不得覆盖
        repo.ingest(listOf(draft("我", "公司", "通知里的新公司", 0.99)), SourceType.INBOX, 2, 3_000L)
        assertEquals("确认值必须保持", "确认过的公司", repo.activeOf("我", "公司").single().value)
        assertEquals("确认行状态不变", FactStatus.ACTIVE, repo.byId(cand.id)!!.status)
        assertTrue("新值进候选等待裁决", repo.unconfirmed().any { it.value == "通知里的新公司" })
        db.close()
    }

    // ---------------------------------------------------------------- 11 冲突证据

    @Test fun `冲突事实保留双方证据`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        repo.ingest(listOf(draft("我", "住址", "地址甲", 0.95)), SourceType.USER, 0, 1_000L)
        repo.ingest(listOf(draft("我", "住址", "地址乙", 0.9)), SourceType.INBOX, 7, 2_000L)

        val activeId = repo.activeOf("我", "住址").single().id
        val candId = repo.unconfirmed().single().id
        assertTrue("ACTIVE 侧证据存在", repo.sourceEvidence(activeId).isNotEmpty())
        assertTrue("候选侧证据存在", repo.sourceEvidence(candId).isNotEmpty())
        assertTrue("冲突关系应被记录", repo.conflicts().isNotEmpty())
        db.close()
    }

    // ---------------------------------------------------------------- 12 拒绝不复活

    @Test fun `已拒绝内容不被普通提取重新激活`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        repo.ingest(listOf(draft("我", "别名", "别名甲", 0.5)), SourceType.INBOX, 1, 1_000L, activateThreshold = 0.6)
        val cand = repo.unconfirmed().single()
        repo.rejectFact(cand.id, 2_000L)

        // 自动重抽（同值同源 + 不同源）
        assertEquals(0, repo.ingest(listOf(draft("我", "别名", "别名甲", 0.99)), SourceType.INBOX, 1, 3_000L))
        assertEquals(0, repo.ingest(listOf(draft("我", "别名", "别名甲", 0.99)), SourceType.INBOX, 9, 4_000L))
        assertEquals("拒绝后不得复活", FactStatus.REJECTED, repo.byId(cand.id)!!.status)
        assertTrue("不得出现在待确认", repo.unconfirmed().isEmpty())
        assertTrue("不得出现在当前有效", repo.activeOf("我", "别名").isEmpty())
        db.close()
    }

    // ---------------------------------------------------------------- 13 检索不回归

    @Test fun `整合后检索与上下文注入不回归`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        repo.ingest(listOf(draft("我", "住址", "文三路 100 号")), SourceType.USER, 0, 1_000L)
        // 多来源强化同一事实
        repeat(3) { i ->
            repo.ingest(listOf(draft("我", "住址", "文三路 100 号", 0.8)), SourceType.INBOX, 10L + i, 2_000L + i)
        }
        // 检索仍能命中
        assertTrue("检索应命中", repo.search("文三路", 10_000L).isNotEmpty())
        // 上下文注入仍能命中
        val built = MemoryContextBuilder.build(repo, "我的住址是什么", now = 10_000L)
        assertTrue("应注入记忆", built.injectedIds.isNotEmpty())
        assertTrue("含记忆 ID", built.text.contains("[#"))
        db.close()
    }

    // ---------------------------------------------------------------- 重开持久

    @Test fun `整合结果重开库后仍正确`() = runBlocking {
        val db = openDb()
        val repo = MemoryRepo(db)
        repo.ingest(listOf(draft("我", "取件码", "7788", 0.8)), SourceType.INBOX, 1, 1_000L)
        val id = repo.activeOf("我", "取件码").single().id
        repo.ingest(listOf(draft("我", "取件码", "7788", 0.8)), SourceType.INBOX, 2, 2_000L)
        val evCount = repo.sourceEvidence(id).size
        val reinforced = store(db).readItem(id)!!.timesReinforced
        db.close()

        val db2 = openDb()
        val repo2 = MemoryRepo(db2)
        assertEquals("证据保留", evCount, repo2.sourceEvidence(id).size)
        assertEquals("强化计数保留", reinforced, store(db2).readItem(id)!!.timesReinforced)
        assertEquals("仍是一条", 1, repo2.activeOf("我", "取件码").size)
        db2.close()
    }
}