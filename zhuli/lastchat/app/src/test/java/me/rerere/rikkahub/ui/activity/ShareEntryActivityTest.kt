package me.rerere.rikkahub.ui.activity

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.zhuli.core.CapturePrefs
import com.zhuli.core.InboxDatabase
import com.zhuli.core.InboxRecord
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.share.ResolvedSharePayload
import me.rerere.rikkahub.share.readResolvedSharePayload
import me.rerere.rikkahub.share.RawSharePayload
import me.rerere.rikkahub.share.toRawSharePayload
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 批次5 补强：分享入口的**真实生命周期**与启动链路（Robolectric + 真实 SQLite）。
 *
 * 与上一版的区别：上一版直接调 `handleShare()` 冒充第二次分享；
 * 这里用 `ActivityController.newIntent()`，走的是系统真正调用 `onNewIntent()` 的那条路径。
 *
 * 同时验证「打开聊天」这件事本身：不只是入库成功，而是**确实向 RouteActivity 发出了带内容的 Intent**
 * （含原始正文、附件授权 flags 与 ClipData）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.zhuli.testutil.PlainTestApp::class)
class ShareEntryActivityTest {

    private lateinit var ctx: Context
    private lateinit var app: Application

    /**
     * **惰性打开**：Robolectric 的 SQLite 在"两个 helper 同时建表"时会抛
     * `table inbox already exists`。测试里如果 setUp 就先开一个连接，
     * 后台的 ShareIntake 再开一个，就会撞上这个假失败（真机 SQLite 有文件锁，不会）。
     * 所以测试侧等首次写入完成后再打开，并带重试。
     */
    private var dbRef: InboxDatabase? = null

    private fun db(): InboxDatabase = dbRef ?: openDbWithRetry().also { dbRef = it }

    private fun openDbWithRetry(): InboxDatabase {
        repeat(20) {
            runCatching { return InboxDatabase(ctx) }
            Thread.sleep(80)
        }
        return InboxDatabase(ctx)
    }

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        app = ctx as Application
        ctx.deleteDatabase("zhuli_inbox.db")
        CapturePrefs.setEnabled(ctx, true)
        CapturePrefs.setAutoExtract(ctx, false) // 只看入库，不让流水线抢在断言前改字段
        shadowOf(app).clearNextStartedActivities()
    }

    @After
    fun tearDown() {
        try { dbRef?.close() } catch (_: Throwable) {}
        dbRef = null
        ctx.deleteDatabase("zhuli_inbox.db")
    }

    private fun send(text: String, subject: String? = null) = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, text)
        if (subject != null) putExtra(Intent.EXTRA_SUBJECT, subject)
    }

    /** 后台 IO + 主线程协程都要推进，否则断言会跑在入库之前。 */
    private fun pump(times: Int = 12) {
        repeat(times) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** 等"打开聊天"真正发生（IO 解析 + 主线程启动都要推进）。 */
    private fun awaitStartedActivity(timeoutMs: Long = 5_000): Intent? {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            shadowOf(app).nextStartedActivity?.let { return it }
            Thread.sleep(40)
        }
        return null
    }

    private fun awaitText(part: String, timeoutMs: Long = 5_000): InboxRecord? {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            db().recent(50).firstOrNull { it.text.contains(part) }?.let { return it }
            Thread.sleep(40)
        }
        return null
    }

    // ---------------------------------------------------------------- 真实生命周期

    @Test
    fun `首次启动收到分享：入库并打开聊天`() {
        val intent = send("首次 CaseA https://example.com/a?token=abcdefghijk", "标题A")
        Robolectric.buildActivity(ShareWithCharacterActivity::class.java, intent).setup()
        pump()

        val row = awaitText("CaseA")
        assertNotNull("分享没有入库", row)
        assertEquals(InboxRecord.SOURCE_LINK, row!!.source)
        assertTrue("URL 必须留在正文里", row.text.contains("example.com"))
        assertEquals("标题要落库", "标题A", row.title)

        val routed = awaitStartedActivity()
        assertNotNull("没有向聊天页发起启动", routed)
        assertEquals(RouteActivity::class.java.name, routed!!.component?.className)
        val payload: ResolvedSharePayload? = routed.readResolvedSharePayload()
        assertNotNull("启动参数里没有分享内容", payload)
        assertTrue("聊天侧必须拿到原始正文（含 URL）", payload!!.text.contains("example.com"))
    }

    @Test
    fun `Activity 存活时收到第二个 Intent：onNewIntent 真的被调用`() {
        val first = send("第一条 CaseB")
        val controller = Robolectric.buildActivity(ShareWithCharacterActivity::class.java, first).setup()
        pump()
        assertNotNull(awaitText("CaseB"))

        val second = send("第二条 CaseC")
        controller.newIntent(second) // ← 系统路径，不是直接调 handleShare
        pump()

        val activity = controller.get()
        assertEquals("setIntent 必须生效，否则后续读到旧 Intent", second, activity.intent)
        assertTrue("新 Intent 应被标记为已处理", activity.intent.getBooleanExtra(EXTRA_SHARE_HANDLED, false))

        assertNotNull("第二条没入库", awaitText("CaseC"))
        assertEquals(2, db().recent(20).count { it.text.contains("Case") })
    }

    @Test
    fun `连续三次分享：三份都入库`() {
        val c = Robolectric.buildActivity(ShareWithCharacterActivity::class.java, send("三连 Case1")).setup()
        pump()
        c.newIntent(send("三连 Case2")); pump()
        c.newIntent(send("三连 Case3")); pump()

        for (n in 1..3) {
            assertNotNull("第 $n 条没入库", awaitText("Case$n"))
        }
        assertEquals(3, db().recent(20).count { it.text.contains("三连") })
    }

    @Test
    fun `同一个 Intent 重复投递不会重复入库`() {
        val intent = send("重复 CaseD")
        val controller = Robolectric.buildActivity(ShareWithCharacterActivity::class.java, intent).setup()
        pump()

        controller.newIntent(intent) // 同一个 Intent 再来一次
        pump()
        Thread.sleep(200)
        pump()

        assertNotNull(awaitText("CaseD"))
        assertEquals("同一 Intent 只能入库一次", 1, db().recent(20).count { it.text.contains("CaseD") })
    }

    @Test
    fun `附件授权 flags 与 ClipData 会跟到聊天页`() {
        val intent = send("带授权 CaseF").apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = android.content.ClipData.newRawUri(
                "f", android.net.Uri.parse("content://media/external/images/media/9"),
            )
        }
        Robolectric.buildActivity(ShareWithCharacterActivity::class.java, intent).setup()
        pump()

        assertNotNull("带授权的分享也必须先入库", awaitText("带授权 CaseF"))
        val routed = awaitStartedActivity()
        assertNotNull("带 ClipData 的分享没有打开聊天", routed)
        assertTrue(
            "必须带 FLAG_GRANT_READ_URI_PERMISSION，否则聊天侧读不到附件",
            routed!!.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0,
        )
        assertNotNull("ClipData 不能丢", routed.clipData)
    }

    @Test
    fun `没有正文也没有标题时不入库也不启动聊天`() {
        val intent = Intent(Intent.ACTION_SEND).apply { type = "text/plain" }
        Robolectric.buildActivity(ShareWithCharacterActivity::class.java, intent).setup()
        pump()
        assertEquals(0, db().recent(20).size)
        assertNull("空分享不该打开聊天", awaitStartedActivity(800))
    }

    // ---------------------------------------------------------------- 首次安装 / 纯函数

    @Test
    fun `首次安装后第一次分享也能入库`() {
        // setUp 已删除并重建数据库 = 首次安装的库状态
        val intent = send("首装首次 CaseG")
        Robolectric.buildActivity(ShareWithCharacterActivity::class.java, intent).setup()
        pump()
        val row = awaitText("CaseG")
        assertNotNull("首次安装后的第一次分享丢了", row)
        assertEquals(InboxRecord.SOURCE_SHARE, row!!.source)
    }

    @Test
    fun `入库正文优先原文 原文为空才用标题`() {
        assertEquals("正文", ShareEntry.shareBodyOf(RawSharePayload(text = "正文", subject = "标题")))
        assertEquals("标题", ShareEntry.shareBodyOf(RawSharePayload(text = "  ", subject = "标题")))
        assertEquals("", ShareEntry.shareBodyOf(RawSharePayload()))
    }

    @Test
    fun `拿不到来源时不伪造`() {
        val intent = send("来源自检 CaseH", "标题H")
        Robolectric.buildActivity(ShareWithCharacterActivity::class.java, intent).setup()
        pump()
        val row = awaitText("CaseH")
        assertNotNull(row)
        assertEquals("", row!!.packageName)
        assertEquals("分享", row.appLabel)
    }

    @Test
    fun `最新性闸门只放行最后一次`() {
        val gate = ShareUpdateGate()
        val a = gate.next()
        assertTrue(gate.isLatest(a))
        val b = gate.next()
        assertFalse("旧的分享不能覆盖新的", gate.isLatest(a))
        assertTrue(gate.isLatest(b))
    }

    @Test
    fun `统一入口对空内容返回 null 且不写库`() {
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        assertNull(ShareEntry.ingest(activity, RawSharePayload()))
        assertEquals(0, db().recent(10).size)
        assertFalse(activity.isFinishing)
    }

    // ---------------------------------------------------------------- 栈顶转发

    @Test
    fun `系统投递到 RouteActivity 的原始分享会转回专用入口`() {
        val incoming = send("栈顶转发 CaseZ https://example.com/p?token=abcdefghijk", "主题Z").apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = android.content.ClipData.newRawUri(
                "f", android.net.Uri.parse("content://media/external/images/media/7"),
            )
        }

        val forward = me.rerere.rikkahub.buildShareForwardIntent(ctx, incoming)

        assertEquals(ShareWithCharacterActivity::class.java.name, forward.component?.className)
        assertEquals(Intent.ACTION_SEND, forward.action)
        assertEquals("text/plain", forward.type)
        assertEquals("栈顶转发 CaseZ https://example.com/p?token=abcdefghijk",
            forward.getStringExtra(Intent.EXTRA_TEXT))
        assertEquals("主题Z", forward.getStringExtra(Intent.EXTRA_SUBJECT))
        assertTrue("URI 授权必须跟着转发",
            forward.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertNotNull("ClipData 不能丢", forward.clipData)
    }

    @Test
    fun `转发给专用入口后仍走统一链路入库并打开聊天`() {
        val incoming = send("转发后入库 CaseY")
        val forward = me.rerere.rikkahub.buildShareForwardIntent(ctx, incoming)
        Robolectric.buildActivity(ShareWithCharacterActivity::class.java, forward).setup()
        pump()

        assertNotNull("转发后的分享没入库", awaitText("CaseY"))
        val routed = awaitStartedActivity()
        assertNotNull("转发后没有打开聊天", routed)
        assertEquals(RouteActivity::class.java.name, routed!!.component?.className)
    }
}
