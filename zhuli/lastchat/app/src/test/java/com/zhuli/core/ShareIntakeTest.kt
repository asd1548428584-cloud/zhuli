package com.zhuli.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 批次5：分享接入的**真实 SQLite** 测试。
 *
 * 这里要证明的是"分享真的进库了"，不是"函数返回了某个类型"：
 * 每条断言都会回读 `zhuli_inbox`，核对 source / text / url / pending 这些真实列。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.zhuli.testutil.PlainTestApp::class)
class ShareIntakeTest {

    private lateinit var ctx: Context
    private lateinit var db: InboxDatabase

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.deleteDatabase("zhuli_inbox.db")
        db = InboxDatabase(ctx)
        CapturePrefs.setEnabled(ctx, true)
    }

    @After
    fun tearDown() {
        try { db.close() } catch (_: Throwable) {}
        ctx.deleteDatabase("zhuli_inbox.db")
    }

    private fun rows() = db.recent(20)

    @Test
    fun `纯文本分享落进收件箱并等待提取`() {
        val r = ShareIntake.ingest(ctx, "明天下午三点和张总在国贸碰一下合同", subject = "微信")
        assertTrue("应判为文字分享，实际 $r", r is ShareIntake.Result.Text)
        val all = rows()
        assertEquals(1, all.size)
        val rec = all[0]
        assertEquals(InboxRecord.SOURCE_SHARE, rec.source)
        assertEquals("微信", rec.title)
        assertTrue(rec.text.contains("国贸"))
        assertEquals("新入库的条目必须等流水线提取", 1, rec.pendingExtract)
    }

    @Test
    fun `十分钟内重复分享同一段内容只记一次`() {
        val text = "记得周五前把报销单交了"
        val first = ShareIntake.ingest(ctx, text)
        assertTrue(first is ShareIntake.Result.Text)
        val second = ShareIntake.ingest(ctx, text)
        assertTrue("第二次应判为重复，实际 $second", second is ShareIntake.Result.Duplicate)
        assertEquals("库里只能有一条", 1, rows().size)
        assertEquals((first as ShareIntake.Result.Text).id, (second as ShareIntake.Result.Duplicate).existingId)
    }

    @Test
    fun `窗口外的同文分享会重新记录`() {
        val text = "同一句话"
        val id = db.insert(
            InboxRecord(
                source = InboxRecord.SOURCE_SHARE, packageName = "", appLabel = "分享",
                title = "分享", text = text,
                receivedAt = System.currentTimeMillis() - ShareIntake.DEDUPE_WINDOW_MS - 60_000L,
            )
        )
        assertTrue(id > 0)
        val r = ShareIntake.ingest(ctx, text)
        assertTrue("超过窗口应视为新内容，实际 $r", r is ShareIntake.Result.Text)
        assertEquals(2, rows().size)
    }

    @Test
    fun `带凭证参数的链接只存不抓`() {
        // 用敏感参数避免测试里发起真实网络请求（那条路径由 LinkExtractor 自己的用例覆盖）
        val share = "https://example.com/order?token=abcdefghijk 这个订单你看下"
        val r = ShareIntake.ingest(ctx, share, subject = "浏览器")
        assertTrue("应判为链接分享，实际 $r", r is ShareIntake.Result.Link)
        assertTrue((r as ShareIntake.Result.Link).sensitive)

        val rec = rows().first()
        assertEquals(InboxRecord.SOURCE_LINK, rec.source)
        assertTrue("url 列要留下链接原文", rec.url.contains("example.com"))
        assertTrue("原始分享文本要保留", rec.text.contains("这个订单你看下"))
        assertTrue("敏感链接的摘要列应是占位说明", rec.summary.contains("敏感"))
    }

    @Test
    fun `重复分享同一条链接不会写第二行`() {
        val share = "https://example.com/a?token=abcdefghijk"
        ShareIntake.ingest(ctx, share)
        val again = ShareIntake.ingest(ctx, share)
        assertTrue("同一条链接第二次应判重复，实际 $again", again is ShareIntake.Result.Duplicate)
        assertEquals(1, rows().size)
    }

    @Test
    fun `只有图片或空内容时明确跳过且不写库`() {
        assertEquals(ShareIntake.Result.Skipped("没有可保存的文字（只有图片或空内容）"), ShareIntake.ingest(ctx, "   "))
        assertEquals(0, rows().size)
    }

    @Test
    fun `采集总开关关闭时分享也不入库`() {
        CapturePrefs.setEnabled(ctx, false)
        val r = ShareIntake.ingest(ctx, "关掉采集之后分享的内容")
        assertTrue(r is ShareIntake.Result.Skipped)
        assertEquals(0, rows().size)
    }

    @Test
    fun `超长分享会被截断到上限`() {
        val long = "啊".repeat(ShareIntake.MAX_TEXT + 500)
        val r = ShareIntake.ingest(ctx, long)
        assertTrue(r is ShareIntake.Result.Text)
        val rec = rows().first()
        assertEquals(ShareIntake.MAX_TEXT, rec.text.length)
    }

    @Test
    fun `去重查询只认分享与链接来源`() {
        val text = "同一条公众号推文"
        db.insert(
            InboxRecord(
                source = InboxRecord.SOURCE_NOTIFICATION, packageName = "com.tencent.mm",
                appLabel = "微信", title = "订阅号", text = text,
                receivedAt = System.currentTimeMillis(),
            )
        )
        assertNull("通知来源的同文不该被当成重复分享", db.findRecentShareId(text, 0L))
        val r = ShareIntake.ingest(ctx, text)
        assertTrue("通知里有同文也应允许用户主动分享入库，实际 $r", r is ShareIntake.Result.Text)
        assertNotNull(db.findRecentShareId(text, 0L))
    }
}
