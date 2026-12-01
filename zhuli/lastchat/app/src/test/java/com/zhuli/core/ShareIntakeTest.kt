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
        // 关掉自动提取，否则流水线会在断言前把 pending 清成 0（这是并发时序，不是行为差异）
        CapturePrefs.setAutoExtract(ctx, false)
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

    // ---------------------------------------------------------------- 批次5 修复：视频分流

    @Test
    fun `B站链接只识别不抓取 明确留待处理状态`() {
        val share = "https://www.bilibili.com/video/BV1xx411c7mD?share_source=qq 这个视频不错"
        val r = ShareIntake.ingest(ctx, share, subject = "B站")
        assertTrue("应识别成视频，实际 $r", r is ShareIntake.Result.Video)
        assertEquals(VideoLinks.Kind.BILIBILI, (r as ShareIntake.Result.Video).kind)

        val rec = rows().first()
        assertEquals(InboxRecord.SOURCE_LINK, rec.source)
        assertTrue("url 要留住原链接", rec.url.contains("bilibili.com"))
        assertTrue("标题要标出是视频", rec.title.contains("B站"))
        assertTrue("摘要必须写明未抓取及原因，实际：${rec.summary}", rec.summary.contains("未抓取"))
        assertTrue("原始分享文本要保留", rec.text.contains("这个视频不错"))
    }

    @Test
    fun `短视频站与 YouTube 也走视频分流`() {
        for ((url, kind) in listOf(
            "https://youtu.be/dQw4w9WgXcQ" to VideoLinks.Kind.YOUTUBE,
            "https://www.douyin.com/video/123456" to VideoLinks.Kind.CN_VIDEO,
        )) {
            val r = ShareIntake.ingest(ctx, url)
            assertTrue("应识别为 $kind，实际 $r", r is ShareIntake.Result.Video)
            assertEquals(kind, (r as ShareIntake.Result.Video).kind)
        }
    }

    @Test
    fun `普通网页仍然是普通链接`() {
        val r = ShareIntake.ingest(ctx, "https://example.com/article?token=abcdefghijk")
        assertTrue("普通网页不能被当成视频，实际 $r", r is ShareIntake.Result.Link)
    }

    @Test
    fun `伪装域名不会被当成视频站`() {
        // evilbilibili.com 不是 bilibili.com 的子域
        val r = ShareIntake.ingest(ctx, "https://evilbilibili.com/a?token=abcdefghijk")
        assertTrue("只做后缀匹配，不能被伪装域名骗过，实际 $r", r is ShareIntake.Result.Link)
    }

    // ---------------------------------------------------------------- 批次5 修复：长度与去重边界

    @Test
    fun `超长文本截断后重复分享仍判重`() {
        val long = ("这是一段很长的分享内容 " .repeat(400)).trim()
        assertTrue("前提：确实超长", long.length > ShareIntake.MAX_TEXT)
        val first = ShareIntake.ingest(ctx, long)
        assertTrue(first is ShareIntake.Result.Text)
        val second = ShareIntake.ingest(ctx, long)
        assertTrue("截断不能让同一内容反复入库，实际 $second", second is ShareIntake.Result.Duplicate)
        assertEquals(1, rows().size)
    }

    // ---------------------------------------------------------------- 批次5 边界：超长 URL

    @Test
    fun `放不下的 URL 整条丢弃 不留半截链接`() {
        // 前面铺满短词，把一条长 URL 顶到上限附近：硬切会切出半截链接，只能整条丢
        val text = "x ".repeat(1_990) + "https://example.com/" + "a".repeat(300)
        assertTrue("前提：确实超长", text.length > ShareIntake.MAX_TEXT)
        val out = ShareIntake.normalize(text)
        assertTrue("不能超过上限", out.length <= ShareIntake.MAX_TEXT)
        assertTrue("不能留半截 URL，实际结尾：${out.takeLast(24)}", !out.contains("http"))
    }

    @Test
    fun `单条超过上限的 URL 不会被截断保存`() {
        val url = "https://example.com/" + "a".repeat(ShareIntake.MAX_TEXT + 200)
        val out = ShareIntake.normalize(url)
        assertEquals("整条丢弃后什么都不剩", "", out)

        val r = ShareIntake.ingest(ctx, url)
        assertTrue("应明确跳过，实际 $r", r is ShareIntake.Result.Skipped)
        assertTrue(
            "原因要写清是超长链接，实际：${(r as ShareIntake.Result.Skipped).why}",
            r.why.contains("超长链接"),
        )
        assertEquals("不能往里写半截链接", 0, rows().size)
    }

    @Test
    fun `普通文字后面的超长 URL 只丢链接 文字保留`() {
        val text = "这段话要保留下来 " + "https://example.com/" + "b".repeat(ShareIntake.MAX_TEXT)
        val out = ShareIntake.normalize(text)
        assertTrue("文字必须留下", out.startsWith("这段话要保留下来"))
        assertTrue("超长链接不能留半截", !out.contains("http"))
        assertTrue("不能超过上限", out.length <= ShareIntake.MAX_TEXT)
    }

    @Test
    fun `多条 URL 中一条超长 不影响另一条完整保存`() {
        val longUrl = "https://long.example.com/" + "c".repeat(ShareIntake.MAX_TEXT)
        val okUrl = "https://ok.example.com/p?id=1"
        val text = "$longUrl 中间这段说明要保留 $okUrl"
        val out = ShareIntake.normalize(text)
        assertTrue("超长的那条不能留残片", !out.contains("long.example.com"))
        assertTrue("正常的那条必须完整保留", out.contains(okUrl))
        assertTrue("中间的说明也要在", out.contains("中间这段说明要保留"))
        assertTrue("不能超过上限", out.length <= ShareIntake.MAX_TEXT)
    }

    @Test
    fun `含超长链接的分享重复提交仍然去重`() {
        val text = "共享这段说明 " + "https://example.com/" + "d".repeat(ShareIntake.MAX_TEXT)
        val first = ShareIntake.ingest(ctx, text)
        assertTrue("第一次应入库，实际 $first", first is ShareIntake.Result.Text)
        val second = ShareIntake.ingest(ctx, text)
        assertTrue("规范化结果一致就必须判重，实际 $second", second is ShareIntake.Result.Duplicate)
        assertEquals(1, rows().size)
    }

    @Test
    fun `入库内容一律不超过上限`() {
        val cases = listOf(
            "啊".repeat(ShareIntake.MAX_TEXT + 800),
            "长文 ".repeat(2_000),
            "x ".repeat(1_990) + "https://example.com/" + "e".repeat(400),
        )
        for (c in cases) {
            val r = ShareIntake.ingest(ctx, c)
            assertTrue("应入库，实际 $r", r is ShareIntake.Result.Text)
        }
        val all = rows()
        assertEquals(cases.size, all.size)
        for (rec in all) {
            assertTrue("入库长度 ${rec.text.length} 超过上限", rec.text.length <= ShareIntake.MAX_TEXT)
        }
    }

    @Test
    fun `不同链接不会被互相判重`() {
        val a = "https://example.com/a?token=abcdefghijk"
        val b = "https://example.com/b?token=abcdefghijk"
        assertTrue(ShareIntake.ingest(ctx, a) is ShareIntake.Result.Link)
        assertTrue("不同链接必须各记一条", ShareIntake.ingest(ctx, b) is ShareIntake.Result.Link)
        assertEquals(2, rows().size)
    }

    // ---------------------------------------------------------------- 批次5 D2：原始正文与链接分流

    @Test
    fun `普通网页链接进 LinkExtractor 且 URL 不丢`() {
        // 用回环地址：既走 LinkExtractor 的真实代码路径，又不会真的访问外网
        val url = "http://127.0.0.1:9/article?x=1"
        val text = "看看这个 $url 挺有意思"
        val r = ShareIntake.ingest(ctx, text)
        assertTrue("应判为链接分享，实际 $r", r is ShareIntake.Result.Link)

        val rec = rows().first()
        assertEquals(InboxRecord.SOURCE_LINK, rec.source)
        assertTrue("url 列要留下链接", rec.url.contains("127.0.0.1:9/article"))
        assertTrue("原始描述文字也必须保留", rec.text.contains("挺有意思"))
    }

    @Test
    fun `正文里的 URL 不会被解析层删掉`() {
        val url = "https://www.bilibili.com/video/BV1xx411c7mD"
        val text = "分享 $url 这个视频"
        ShareIntake.ingest(ctx, text)
        val rec = rows().first()
        assertTrue("正文必须逐字保留，实际：${rec.text}", rec.text.contains(url))
        assertTrue("描述也要在", rec.text.contains("这个视频"))
    }

    // ---------------------------------------------------------------- 批次5 修复：来源

    @Test
    fun `分享来源包名与名称会落到收件箱`() {
        val r = ShareIntake.ingest(ctx, "和张总约了周五", pkg = "com.tencent.mm", label = "微信")
        assertTrue(r is ShareIntake.Result.Text)
        val rec = rows().first()
        assertEquals("com.tencent.mm", rec.packageName)
        assertEquals("微信", rec.appLabel)
    }

    @Test
    fun `拿不到来源时不伪造 用中性标签`() {
        val r = ShareIntake.ingest(ctx, "不知道从哪分享来的内容", pkg = "", label = "")
        assertTrue(r is ShareIntake.Result.Text)
        val rec = rows().first()
        assertEquals("", rec.packageName)
        assertEquals(ShareIntake.SOURCE_LABEL, rec.appLabel)
    }
}
