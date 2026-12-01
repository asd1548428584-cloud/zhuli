package me.rerere.rikkahub.ui.activity

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.zhuli.core.CapturePrefs
import com.zhuli.core.InboxDatabase
import com.zhuli.core.InboxRecord
import me.rerere.rikkahub.share.ResolvedSharePayload
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Collections

/**
 * 批次5 补强：「分享提问」入口的真实生命周期覆盖。
 *
 * `AskLastChatShareActivity` 依赖 Koin（Highlighter / SettingsStore / TextSelectionVM），
 * 直接搭界面会把 Firebase / WorkManager 一起拖进 JVM 测试。这里用子类只替换展示出口
 * [AskLastChatShareActivity.present]，保留 onCreate/onNewIntent/handleShare/入库/更新闸门的**真实实现**。
 *
 * 断言一律回读数据库或子类记录的展示内容，不看返回值。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.zhuli.testutil.PlainTestApp::class)
class AskLastChatShareActivityTest {

    /** 只替换界面出口；入库、并发闸门、Intent 去重全部走生产代码。 */
    class TestAskActivity : AskLastChatShareActivity() {
        val presented: MutableList<String> =
            Collections.synchronizedList(mutableListOf<String>())

        override fun present(payload: ResolvedSharePayload) {
            presented += payload.text
        }
    }

    private lateinit var ctx: Context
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
        ctx.deleteDatabase("zhuli_inbox.db")
        CapturePrefs.setEnabled(ctx, true)
        CapturePrefs.setAutoExtract(ctx, false)
    }

    @After
    fun tearDown() {
        try { dbRef?.close() } catch (_: Throwable) {}
        dbRef = null
        ctx.deleteDatabase("zhuli_inbox.db")
    }

    private fun send(text: String, subject: String? = null): Intent =
        Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
            if (subject != null) putExtra(Intent.EXTRA_SUBJECT, subject)
        }

    /** 主线程协程（lifecycleScope）+ 后台附件解析都要推进。 */
    private fun pump(times: Int = 10) {
        repeat(times) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun awaitRecord(part: String, timeoutMs: Long = 5_000): InboxRecord? {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            db().recent(50).firstOrNull { it.text.contains(part) }?.let { return it }
            Thread.sleep(40)
        }
        return null
    }

    private fun awaitPresented(activity: TestAskActivity, part: String, timeoutMs: Long = 5_000): String? {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            synchronized(activity.presented) {
                activity.presented.firstOrNull { it.contains(part) }?.let { return it }
            }
            Thread.sleep(40)
        }
        return null
    }

    @Test
    fun `首次分享入库并展示 原文含 URL 不被剥离`() {
        val text = "提问入口 CaseA https://example.com/p?token=abcdefghijk"
        val controller = Robolectric.buildActivity(TestAskActivity::class.java, send(text)).setup()
        pump()

        val row = awaitRecord("CaseA")
        assertNotNull("提问入口没有入库", row)
        assertTrue("入库正文必须保留 URL", row!!.text.contains("example.com"))

        val shown = awaitPresented(controller.get(), "CaseA")
        assertNotNull("提问面板没有展示这份分享", shown)
        assertTrue("展示正文必须保留 URL", shown!!.contains("example.com"))
    }

    @Test
    fun `onNewIntent 第二次分享入库并展示新内容`() {
        val controller = Robolectric.buildActivity(TestAskActivity::class.java, send("提问 CaseB")).setup()
        pump()
        assertNotNull(awaitPresented(controller.get(), "CaseB"))

        val second = send("提问 CaseC", "标题C")
        controller.newIntent(second) // 系统路径，不是直接调 handleShare
        pump()

        val activity = controller.get()
        assertEquals("setIntent 必须生效", second, activity.intent)
        assertTrue("新 Intent 应被标记为已处理",
            activity.intent.getBooleanExtra(EXTRA_SHARE_HANDLED, false))
        assertNotNull("第二条没入库", awaitRecord("CaseC"))
        assertNotNull("面板应展示第二次分享", awaitPresented(activity, "CaseC"))
        assertEquals(2, db().recent(20).count { it.text.contains("提问 Case") })
    }

    @Test
    fun `连续三次分享 三份都入库 只有最新一份被展示`() {
        val controller = Robolectric.buildActivity(TestAskActivity::class.java, send("提问连发 Case1")).setup()
        pump()
        controller.newIntent(send("提问连发 Case2")); pump()
        controller.newIntent(send("提问连发 Case3")); pump()

        for (n in 1..3) {
            assertNotNull("第 $n 条没入库", awaitRecord("Case$n"))
        }
        assertEquals(3, db().recent(20).count { it.text.contains("提问连发") })

        val shown = controller.get().presented
        synchronized(shown) {
            assertTrue("已展示内容", shown.isNotEmpty())
            assertEquals("最终展示必须落在最新一次分享", "提问连发 Case3", shown.last())
        }
    }

    @Test
    fun `同一个 Intent 重复投递不重复入库也不重复展示`() {
        val intent = send("提问重复 CaseD")
        val controller = Robolectric.buildActivity(TestAskActivity::class.java, intent).setup()
        pump()

        controller.newIntent(intent)
        pump()
        Thread.sleep(200)
        pump()

        assertEquals(1, db().recent(20).count { it.text.contains("CaseD") })
        val shown = controller.get().presented
        synchronized(shown) {
            assertEquals("同一 Intent 只展示一次", 1, shown.count { it.contains("CaseD") })
        }
    }
}
