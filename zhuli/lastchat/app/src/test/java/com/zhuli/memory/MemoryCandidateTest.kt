package com.zhuli.memory

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.zhuli.core.InboxDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * C2：记忆自动形成与用户确认闭环测试。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.zhuli.testutil.PlainTestApp::class)
class MemoryCandidateTest {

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

    private fun repo(db: InboxDatabase) = MemoryRepo(db)

    private fun draft(subject: String, predicate: String, value: String, conf: Double = 0.9) =
        FactDraft(
            subject = subject,
            predicate = predicate,
            value = value,
            kind = FactKind.OTHER,
            confidence = conf,
            sourceText = "来源原文：$value",
        )

    @Test fun `同源重复抽取幂等不产生重复候选`() {
        val db = openDb()
        val repo = repo(db)
        val n1 = repo.ingest(listOf(draft("我", "住址", "文三路 100 号")), SourceType.INBOX, 1, 1000L)
        assertEquals(1, n1)
        val n2 = repo.ingest(listOf(draft("我", "住址", "文三路 100 号")), SourceType.INBOX, 1, 2000L)
        assertEquals(0, n2)
        assertEquals(1, repo.activeCount())
        db.close()
    }

    @Test fun `拒绝后同源重抽不复活`() {
        val db = openDb()
        val repo = repo(db)
        repo.ingest(listOf(draft("我", "电话", "13800000000", 0.5)), SourceType.INBOX, 1, 1000L, activateThreshold = 0.6)
        val cand = repo.unconfirmed().single()
        assertTrue("低置信应进待确认", repo.rejectFact(cand.id, 2000L))
        assertTrue("拒绝后不在待确认队列", repo.unconfirmed().isEmpty())
        val n = repo.ingest(listOf(draft("我", "电话", "13800000000")), SourceType.INBOX, 1, 3000L)
        assertEquals("拒绝后重抽不得新增", 0, n)
        assertEquals("拒绝后不得复活为 ACTIVE", 0, repo.activeCount())
        db.close()
    }

    @Test fun `删除与拒绝语义分离`() {
        val db = openDb()
        val repo = repo(db)
        repo.ingest(listOf(draft("我", "电话", "13900000000", 0.5)), SourceType.INBOX, 1, 1000L, activateThreshold = 0.6)
        val cand = repo.unconfirmed().single()
        assertTrue(repo.rejectFact(cand.id, 2000L))
        assertEquals("拒绝应为 REJECTED", FactStatus.REJECTED, repo.byId(cand.id)!!.status)
        repo.ingest(listOf(draft("我", "工号", "E-77", 0.5)), SourceType.INBOX, 1, 1000L, activateThreshold = 0.6)
        val cand2 = repo.unconfirmed().single { it.id != cand.id }
        repo.deleteFact(cand2.id, 2000L)
        assertEquals("删除应为 DELETED", FactStatus.DELETED, repo.byId(cand2.id)!!.status)
        db.close()
    }

    @Test fun `确认纠错拒绝后重开库状态仍正确`() {
        val db = openDb()
        val repo = repo(db)
        repo.ingest(listOf(draft("我", "住址", "旧地址", 0.5)), SourceType.INBOX, 1, 1000L, activateThreshold = 0.6)
        val cand = repo.unconfirmed().single()
        assertTrue(repo.confirmFact(cand.id, 2000L))
        db.close()

        val db2 = openDb()
        val repo2 = repo(db2)
        assertEquals("确认后应为 ACTIVE", FactStatus.ACTIVE, repo2.byId(cand.id)!!.status)
        repo2.ingest(listOf(draft("我", "电话", "13700000000", 0.5)), SourceType.INBOX, 1, 1000L, activateThreshold = 0.6)
        val cand2 = repo2.unconfirmed().single()
        assertTrue(repo2.rejectFact(cand2.id, 3000L))
        assertEquals(FactStatus.REJECTED, repo2.byId(cand2.id)!!.status)
        val newId = repo2.correct(cand.id, "新地址", 4000L)
        assertNotNull("纠错应返回新 id", newId)
        assertEquals("纠错后新行为 ACTIVE", FactStatus.ACTIVE, repo2.byId(newId!!)!!.status)
        assertEquals("纠错后旧行为 SUPERSEDED", FactStatus.SUPERSEDED, repo2.byId(cand.id)!!.status)
        db2.close()
    }

    @Test fun `INBOX冲突不覆盖ACTIVE用户确认事实`() {
        val db = openDb()
        val repo = repo(db)
        assertEquals(1, repo.ingest(listOf(draft("我", "住址", "用户确认的地址", 0.95)), SourceType.USER, 0, 1000L))
        val activeId = repo.activeOf("我", "住址").single().id
        val n = repo.ingest(listOf(draft("我", "住址", "通知里的另一个地址", 0.9)), SourceType.INBOX, 1, 2000L)
        assertEquals("冲突候选应实际入库", 1, n)
        val stillActive = repo.byId(activeId)!!
        assertEquals("用户确认事实不得被自动覆盖", FactStatus.ACTIVE, stillActive.status)
        assertEquals("值不变", "用户确认的地址", stillActive.value)
        assertTrue("冲突候选应进待确认", repo.unconfirmed().any { it.value == "通知里的另一个地址" })
        db.close()
    }

    @Test fun `冲突候选入库且CONFLICTS_WITH关系存在`() {
        val db = openDb()
        val repo = repo(db)
        repo.ingest(listOf(draft("我", "住址", "用户确认的地址", 0.95)), SourceType.USER, 0, 1000L)
        val activeId = repo.activeOf("我", "住址").single().id
        repo.ingest(listOf(draft("我", "住址", "通知里的另一个地址", 0.9)), SourceType.INBOX, 1, 2000L)
        val candId = repo.unconfirmed().single { it.value == "通知里的另一个地址" }.id

        val rel = db.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM ${T_MEM_RELATION} WHERE from_id=? AND to_id=? AND relation='CONFLICTS_WITH'",
            arrayOf(candId.toString(), activeId.toString()),
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        assertEquals("CONFLICTS_WITH 关系必须存在", 1, rel)
        db.close()
    }

    @Test fun `证据能够正确查询`() {
        val db = openDb()
        val repo = repo(db)
        repo.ingest(listOf(draft("我", "电话", "13600000000")), SourceType.INBOX, 42, 1000L)
        val fact = repo.activeOf("我", "电话").single()
        val evidence = repo.sourceEvidence(fact.id)
        assertEquals("应有至少一条证据", 1, evidence.size)
        assertTrue("证据应含来源原文（手机号已脱敏）", evidence.first().excerpt.contains("来源原文"))
        assertEquals("PRIMARY 证据", "PRIMARY", evidence.first().role)
        db.close()
    }

    @Test fun `重开后状态和证据仍正确`() {
        val db = openDb()
        val repo = repo(db)
        repo.ingest(listOf(draft("我", "住址", "文三路 100 号")), SourceType.INBOX, 1, 1000L)
        val fact = repo.activeOf("我", "住址").single()
        val evidenceCount = repo.sourceEvidence(fact.id).size
        db.close()

        val db2 = openDb()
        val repo2 = repo(db2)
        assertEquals("重开后状态正确", FactStatus.ACTIVE, repo2.byId(fact.id)!!.status)
        assertEquals("重开后证据仍可查询", evidenceCount, repo2.sourceEvidence(fact.id).size)
        db2.close()
    }

    @Test fun `抽取存储失败不丢原始记录`() {
        val db = openDb()
        val repo = repo(db)
        val rejected = repo.ingest(
            listOf(FactDraft("我", "身份证", "110101199001011234", FactKind.OTHER, 0.9, "x")),
            SourceType.INBOX, 1, 1000L,
        )
        assertEquals("敏感草稿不得入库", 0, rejected)
        val ok = repo.ingest(listOf(draft("我", "电话", "13500000000")), SourceType.INBOX, 1, 1000L)
        assertEquals(1, ok)
        db.close()
    }
}
