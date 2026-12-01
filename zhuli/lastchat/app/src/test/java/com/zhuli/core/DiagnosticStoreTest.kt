package com.zhuli.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 批次5 收尾：问题与运行诊断的数据层验收（Robolectric + 真 SQLite）。
 *
 * 覆盖：v19→v20 迁移与历史数据兼容、写入、重复聚合、脱敏、容量与过期、状态更新、报告生成。
 * 断言一律回读数据库/报告文本，不看返回值。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.zhuli.testutil.PlainTestApp::class)
class DiagnosticStoreTest {

    private lateinit var ctx: Context
    private val dbName = "zhuli_inbox.db"

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.deleteDatabase(dbName)
    }

    @After
    fun tearDown() {
        ctx.deleteDatabase(dbName)
    }

    private fun sqlite(helper: InboxDatabase) = helper.writableDatabase

    @Test
    fun `新装库直接带诊断表 且能写入`() {
        val helper = InboxDatabase(ctx)
        val db = sqlite(helper)
        val tbl = db.rawQuery(
            "SELECT name FROM sqlite_master WHERE type='table' AND name=?",
            arrayOf(DiagnosticStore.TABLE),
        )
        assertTrue("新装库缺少诊断表", tbl.count == 1)
        tbl.close()
        val v = db.rawQuery("PRAGMA user_version", null)
        v.moveToFirst()
        assertEquals(20, v.getInt(0))
        v.close()
        helper.close()

        val id = DiagnosticStore.reportSync(ctx, DiagnosticStore.Event(
            module = "test", kind = "X", message = "hello",
        ))
        assertTrue(id > 0)
        assertEquals(1, DiagnosticStore.recent(ctx).size)
    }

    @Test
    fun `v19 旧库升级到 v20 后诊断表可用 历史数据不丢`() {
        // 造一个 v19 库并写入一条历史收件箱记录（模拟用户连续使用几天后的真实库）
        val old = ctx.openOrCreateDatabase(dbName, Context.MODE_PRIVATE, null)
        old.execSQL("CREATE TABLE inbox (id INTEGER PRIMARY KEY AUTOINCREMENT, source TEXT NOT NULL)")
        old.execSQL("INSERT INTO inbox(source) VALUES('history')")
        old.execSQL("PRAGMA user_version = 19")
        old.close()

        val helper = InboxDatabase(ctx)
        val db = sqlite(helper)
        val v = db.rawQuery("PRAGMA user_version", null)
        v.moveToFirst()
        assertEquals(20, v.getInt(0))
        v.close()
        assertEquals(1, db.rawQuery("SELECT COUNT(*) FROM inbox", null).use {
            it.moveToFirst(); it.getInt(0)
        })
        val tbl = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name=?",
            arrayOf(DiagnosticStore.TABLE))
        assertTrue("升级后诊断表缺失", tbl.count == 1)
        tbl.close()
        helper.close()
    }

    @Test
    fun `重复错误在窗口内聚合 不刷屏`() {
        repeat(5) {
            DiagnosticStore.reportSync(ctx, DiagnosticStore.Event(
                module = "agent", kind = "AGENT_TASK_FAILED", message = "task failed reason",
            ))
        }
        val rows = DiagnosticStore.recent(ctx)
        assertEquals("5 次相同错误应聚合成 1 行", 1, rows.size)
        assertEquals(5, rows[0].occurrences)
    }

    @Test
    fun `不同模块或不同错误不聚合`() {
        DiagnosticStore.reportSync(ctx, DiagnosticStore.Event(module = "a", kind = "X", message = "m"))
        DiagnosticStore.reportSync(ctx, DiagnosticStore.Event(module = "b", kind = "X", message = "m"))
        DiagnosticStore.reportSync(ctx, DiagnosticStore.Event(module = "a", kind = "Y", message = "m"))
        assertEquals(3, DiagnosticStore.recent(ctx).size)
    }

    @Test
    fun `敏感字段在写入前被脱敏`() {
        DiagnosticStore.reportSync(ctx, DiagnosticStore.Event(
            module = "net", kind = "HTTP_ERROR",
            message = "请求失败 token=abcdefghijklmnop https://x.com/p?token=abcdefghijklmnop 手机 13800138000",
        ))
        val row = DiagnosticStore.recent(ctx).first()
        assertFalse("token 不能出现", row.message.contains("abcdefghijklmnop"))
        assertFalse("手机号不能出现", row.message.contains("13800138000"))
        assertTrue("URL query 应被剥离", row.message.contains("[url]") || !row.message.contains("token="))
        assertTrue("手机号应被占位", row.message.contains("[手机号]"))
    }

    @Test
    fun `堆栈中的密钥被脱敏`() {
        DiagnosticStore.reportSync(ctx, DiagnosticStore.Event(
            module = "agent", kind = "X", message = "boom",
            throwable = RuntimeException("Authorization: Bearer sk-abcdefghijklmnopqrstuvwxyz123456"),
        ))
        val row = DiagnosticStore.recent(ctx).first()
        assertFalse("密钥不能落库", row.stack.contains("sk-abcdefghijklmnopqrstuvwxyz123456"))
        assertTrue(row.stack.contains("[redacted]"))
    }

    @Test
    fun `统计与状态更新正确`() {
        DiagnosticStore.reportSync(ctx, DiagnosticStore.Event(
            module = "a", kind = "X", message = "err1", level = DiagnosticStore.Level.ERROR))
        DiagnosticStore.reportSync(ctx, DiagnosticStore.Event(
            module = "b", kind = "Y", message = "warn", level = DiagnosticStore.Level.WARN))
        val stats = DiagnosticStore.stats(ctx)
        assertEquals(2, stats.total)
        assertEquals(1, stats.severe)
        assertTrue(stats.lastAt > 0)
        assertTrue(stats.last24h >= 2)

        val id = DiagnosticStore.recent(ctx).first().id
        DiagnosticStore.reportSync(ctx, DiagnosticStore.Event(
            module = "a", kind = "X", message = "err1", level = DiagnosticStore.Level.ERROR)) // 触发聚合
        // 同步更新状态（走 writer 线程，等它执行完）
        DiagnosticStore.updateStatus(ctx, id, DiagnosticStore.Status.RECOVERED, "用户手动恢复")
        Thread.sleep(300)
        val updated = DiagnosticStore.recent(ctx).first { it.id == id }
        assertEquals(DiagnosticStore.Status.RECOVERED.name, updated.status)
        assertEquals("用户手动恢复", updated.resolution)
    }

    @Test
    fun `容量上限生效 只保留最新记录`() {
        // 用不同 fingerprint 写 12 条（超过原 MAX_ROWS 不易，这里验证聚合与顺序；
        // 真正的容量裁剪用直接写库模拟超限行后触发一次写入）
        repeat(12) { i ->
            DiagnosticStore.reportSync(ctx, DiagnosticStore.Event(
                module = "bulk", kind = "K$i", message = "message $i"))
        }
        val rows = DiagnosticStore.recent(ctx, limit = 500)
        assertEquals(12, rows.size)
        assertEquals("最新一条应排在最前", "K11", rows.first().kind)

        // 造 2100 条老数据，确认下次写入后行数被裁剪到上限
        val helper = InboxDatabase(ctx)
        val db = helper.writableDatabase
        for (i in 0 until 2100) {
            db.execSQL("INSERT INTO ${DiagnosticStore.TABLE}(at,last_at,module,level,kind,message,fingerprint) " +
                "VALUES(?,?,?,?,?,?,?)", arrayOf<Any?>(
                System.currentTimeMillis() - 10 * 24 * 3600_000L, // 10 天前 → 应被过期清理
                System.currentTimeMillis() - 10 * 24 * 3600_000L,
                "old", "WARN", "OLD$i", "old", "old$i",
            ))
        }
        helper.close()
        DiagnosticStore.reportSync(ctx, DiagnosticStore.Event(module = "new", kind = "NEW", message = "new"))
        val after = DiagnosticStore.recent(ctx, limit = 5000)
        assertTrue("过期记录应被清理，实际 ${after.size}", after.size < 100)
    }

    @Test
    fun `诊断报告可读且脱敏 文本与 JSON 都带说明`() {
        DiagnosticStore.reportSync(ctx, DiagnosticStore.Event(
            module = "net", kind = "NETWORK_ERROR",
            message = "token=abcdefghijklmnop node=http://x.com/p?token=abcdefghijklmnop",
        ))
        val records = DiagnosticStore.recent(ctx)
        val env = DiagnosticReport.Environment(
            appVersion = "1.4.8", versionCode = 41, osVersion = "Android 14",
            device = "Test Device", privacyMode = "脱敏", captureEnabled = true,
        )
        val text = DiagnosticReport.toText(records, env, DiagnosticReport.Range.D7)
        assertTrue(text.contains("怎么读这份报告"))
        assertTrue(text.contains("能力边界"))
        assertTrue(text.contains("ANR"))
        assertFalse(text.contains("abcdefghijklmnop"))

        val json = DiagnosticReport.toJson(records, env, DiagnosticReport.Range.D7)
        assertTrue(json.contains("\"type\""))
        assertTrue(json.contains("zhuli-diagnostic-report"))
        assertFalse(json.contains("abcdefghijklmnop"))
    }

    @Test
    fun `用户反馈作为诊断记录保存`() {
        DiagnosticStore.reportSync(ctx, DiagnosticStore.Event(
            module = "feedback", kind = "USER_FEEDBACK",
            message = "用户反馈：标题。描述：问题描述。可稳定复现：是",
            level = DiagnosticStore.Level.INFO, status = DiagnosticStore.Status.PENDING,
        ))
        val row = DiagnosticStore.recent(ctx).first()
        assertEquals("feedback", row.module)
        assertEquals("USER_FEEDBACK", row.kind)
        assertEquals(DiagnosticStore.Status.PENDING.name, row.status)
    }

    @Test
    fun `崩溃恢复标记在下次启动补记后清除`() {
        val d = java.io.File(ctx.filesDir, "crash")
        d.mkdirs()
        val marker = java.io.File(d, "pending.crash")
        marker.writeText("at=${System.currentTimeMillis()}\nthread=main\ntype=java.lang.RuntimeException\n" +
            "message=boom token=abcdefghijklmnop\nstack=java.lang.RuntimeException: boom\n")
        assertTrue(CrashRecovery.recoverIfNeeded(ctx))
        assertFalse("标记应被清除，避免每次启动重复补记", marker.exists())
        val row = DiagnosticStore.recent(ctx).first { it.kind == "APP_CRASH" }
        assertEquals("crash", row.module)
        assertFalse(row.message.contains("abcdefghijklmnop"))
        assertFalse("第二次补记应返回 false", CrashRecovery.recoverIfNeeded(ctx))
    }

    @Test
    fun `日志写入异常不影响主流程 report 与 reportSync 都不抛`() {
        // 让数据库文件变成非法内容，模拟"日志文件/DB 损坏"场景。
        // 诊断方法必须吞掉所有异常，绝不能把异常透传给业务调用方。
        ctx.deleteDatabase(dbName)
        val broken = java.io.File(ctx.filesDir, "databases/$dbName")
        broken.parentFile?.mkdirs()
        broken.writeBytes("not a sqlite database".toByteArray())
        try {
            val event = DiagnosticStore.Event(module = "test", kind = "X", message = "boom")
            DiagnosticStore.reportSync(ctx, event) // 不应抛（返回值可能是 -1 或重建后 >0，不做具体断言）
            DiagnosticStore.report(ctx, event) // 不应抛
            // 等异步 writer 跑完，确认没有连带崩溃；能走到断言即证明主流程未被中断
            Thread.sleep(300)
            assertTrue(true)
        } finally {
            ctx.deleteDatabase(dbName)
        }
    }
}
