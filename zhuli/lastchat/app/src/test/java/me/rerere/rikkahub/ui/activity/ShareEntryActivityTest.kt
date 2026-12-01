package me.rerere.rikkahub.ui.activity

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.zhuli.core.CapturePrefs
import com.zhuli.core.InboxDatabase
import com.zhuli.core.InboxRecord
import me.rerere.rikkahub.share.RawSharePayload
import me.rerere.rikkahub.share.toRawSharePayload
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 批次5 D2/D3：分享入口 → 收件箱 的真实链路（Robolectric + 真实 SQLite）。
 *
 * 用真实 Activity 驱动，而不是直接调 ShareIntake：
 * 要证明的是"从 Intent 进来就已经入库"，包括第二次分享走 `onNewIntent` 的那条路。
 * 断言一律回读数据库，不看返回值。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.zhuli.testutil.PlainTestApp::class)
class ShareEntryActivityTest {

    private lateinit var ctx: Context
    private lateinit var db: InboxDatabase

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.deleteDatabase("zhuli_inbox.db")
        db = InboxDatabase(ctx)
        CapturePrefs.setEnabled(ctx, true)
        CapturePrefs.setAutoExtract(ctx, false) // 只想看"入库"，不让流水线抢在断言前改字段
    }

    @After
    fun tearDown() {
        try { db.close() } catch (_: Throwable) {}
        ctx.deleteDatabase("zhuli_inbox.db")
    }

    private fun send(text: String, subject: String? = null) = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, text)
        if (subject != null) putExtra(Intent.EXTRA_SUBJECT, subject)
    }

    /** 后台线程写库，断言必须等它落盘。 */
    private fun awaitText(part: String, timeoutMs: Long = 5_000): InboxRecord? {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            db.recent(50).firstOrNull { it.text.contains(part) }?.let { return it }
            Thread.sleep(40)
        }
        return null
    }

    @Test
    fun `首次分享落进收件箱 正文原样保留`() {
        val intent = send("首次分享 CaseA https://example.com/a?token=abcdefghijk", "标题A")
        Robolectric.buildActivity(ShareWithCharacterActivity::class.java, intent).setup()

        val row = awaitText("CaseA")
        assertNotNull("分享没有入库", row)
        assertEquals("来源应为链接条目", InboxRecord.SOURCE_LINK, row!!.source)
        assertTrue("URL 必须留在正文里", row.text.contains("example.com"))
        assertEquals("标题要落库", "标题A", row.title)
    }

    @Test
    fun `第二次分享走 onNewIntent 也能入库`() {
        val first = send("第一条 CaseB")
        val controller = Robolectric.buildActivity(ShareWithCharacterActivity::class.java, first).setup()
        val activity = controller.get()

        // 模拟"Activity 还在，又收到一次分享"
        val second = send("第二条 CaseC")
        activity.handleShare(second)

        assertNotNull("第一条没入库", awaitText("CaseB"))
        assertNotNull("第二条没入库（onNewIntent 路径断了）", awaitText("CaseC"))
        assertEquals(2, db.recent(20).count { it.text.contains("Case") })
    }

    @Test
    fun `同一个 Intent 被重复投递时不会重复入库`() {
        val intent = send("重复投递 CaseD")
        val controller = Robolectric.buildActivity(ShareWithCharacterActivity::class.java, intent).setup()
        val activity = controller.get()

        activity.handleShare(intent)
        activity.handleShare(intent)

        assertNotNull(awaitText("CaseD"))
        Thread.sleep(300) // 给重复入库留出可能的时间窗
        assertEquals("同一 Intent 只能入库一次", 1, db.recent(20).count { it.text.contains("CaseD") })
    }

    @Test
    fun `没有正文也没有标题时不入库`() {
        val intent = Intent(Intent.ACTION_SEND).apply { type = "text/plain" }
        Robolectric.buildActivity(ShareWithCharacterActivity::class.java, intent).setup()
        Thread.sleep(300)
        assertEquals(0, db.recent(20).size)
    }

    // ---------------------------------------------------------------- ShareEntry 本身

    @Test
    fun `入库正文优先原文 原文为空才用标题`() {
        assertEquals("正文", ShareEntry.shareBodyOf(RawSharePayload(text = "正文", subject = "标题")))
        assertEquals("标题", ShareEntry.shareBodyOf(RawSharePayload(text = "  ", subject = "标题")))
        assertEquals("", ShareEntry.shareBodyOf(RawSharePayload()))
    }

    @Test
    fun `普通 Activity 也能走统一入库入口`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val raw = send("入口自检 CaseE", "标题E").toRawSharePayload()
        val result = ShareEntry.ingest(activity, raw)
        assertNotNull("应该有入库结果", result)
        val row = db.recent(10).firstOrNull()
        assertNotNull(row)
        assertEquals("入口自检 CaseE", row!!.text)
        assertEquals("标题E", row.title)
        // 拿不到来源时不能伪造包名
        assertEquals("", row.packageName)
        assertEquals("分享", row.appLabel)
    }

    @Test
    fun `空内容走统一入口返回 null 且不写库`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        assertNull(ShareEntry.ingest(activity, RawSharePayload()))
        assertEquals(0, db.recent(10).size)
    }
}
