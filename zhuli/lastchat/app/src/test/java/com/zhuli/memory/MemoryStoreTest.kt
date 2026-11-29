package com.zhuli.memory

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** C 组（精简）：Store 是新表唯一写入口，去重/纠错/降级检索必须闭合。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.zhuli.testutil.PlainTestApp::class)
class MemoryStoreTest {

    private lateinit var ctx: Context
    private lateinit var db: com.zhuli.core.InboxDatabase
    private lateinit var store: MemoryStore

    @Before fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.deleteDatabase("zhuli_inbox.db")
        db = com.zhuli.core.InboxDatabase(ctx)
        store = MemoryStore(db.writableDatabase, FtsMode.NONE)
    }

    @After fun tearDown() {
        db.close()
        ctx.deleteDatabase("zhuli_inbox.db")
    }

    private fun draft(value: String, ref: SourceRef = SourceRef.userMessage()) = MemoryDraft(
        memoryType = MemoryType.FACT,
        subject = "我",
        predicate = "住址",
        value = value,
        basis = ConfidenceBasis.USER_STATED,
        confidence = 0.9,
        source = ref,
        excerpt = "测试片段",
    )

    @Test fun `C01 insert 写入 item source evidence 三张表`() {
        val r = store.insert(draft("北京朝阳区"), 1_000L)
        assertTrue(r is InsertResult.Created)
        assertEquals(1, store.countActive())
        assertTrue(count(T_MEM_SOURCE) > 0)
        assertTrue(count(T_MEM_EVIDENCE) > 0)
    }

    @Test fun `C02 同内容同来源零副作用`() {
        val ref = SourceRef.notification(42L)
        store.insert(draft("同一地址", ref), 1_000L)
        val r = store.insert(draft("同一地址", ref), 2_000L)
        assertTrue("Duplicate 应携带实际命中的 ID", r is InsertResult.Duplicate && r.id > 0)
        assertEquals(1, store.countActive())
    }

    @Test fun `C03 同内容不同来源追加证据不新增 item`() {
        store.insert(draft("同一地址", SourceRef.notification(1L)), 1_000L)
        val r = store.insert(draft("同一地址", SourceRef.notification(2L)), 2_000L)
        assertTrue(r is InsertResult.Reinforced)
        assertEquals(1, store.countActive())
    }

    @Test fun `C04 软删可恢复且幂等`() {
        val id = (store.insert(draft("旧地址"), 1_000L) as InsertResult.Created).id
        assertTrue(store.softDelete(id, 2_000L) is DeleteResult.Deleted)
        assertEquals(0, store.countActive())
        assertTrue(store.softDelete(id, 3_000L) is DeleteResult.NotDeleted)
        assertTrue(store.restore(id, 4_000L) is RestoreResult.Restored)
        assertEquals(1, store.countActive())
    }

    @Test fun `C05 NONE 档 LIKE 检索中文且通配符转义`() {
        store.insert(draft("杭州西湖的地址"), 1_000L)
        assertEquals(1, store.searchItems("西湖", 2_000L, mode = FtsMode.NONE).size)
        assertTrue(store.searchItems("100%", 2_000L, mode = FtsMode.NONE).isEmpty())
    }

    @Test fun `C06 correct 保留旧行历史并反向指向`() {
        val old = (store.insert(draft("错地址"), 1_000L) as InsertResult.Created).id
        val newId = store.correct(old, "对地址", 2_000L)!!
        assertEquals(MemoryStatus.SUPERSEDED, store.readItem(old)!!.status)
        assertEquals(newId, store.readItem(old)!!.supersededBy)
        assertEquals("对地址", store.readItem(newId)!!.value)
    }

    private fun count(table: String): Int = db.readableDatabase.rawQuery(
        "SELECT COUNT(*) FROM $table", null,
    ).use { if (it.moveToFirst()) it.getInt(0) else -1 }
}
