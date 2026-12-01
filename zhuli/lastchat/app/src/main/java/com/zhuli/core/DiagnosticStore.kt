package com.zhuli.core

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 问题与运行诊断：本地问题记录的**唯一入口**（批次5 收尾）。
 *
 * 设计口径（严格遵守项目的平衡隐私模式）：
 * 1. **只存元数据 + 脱敏后的错误文本**：调用方传入的 message/stack 一律先过
 *    [SensitiveGuard.redact] + URL 去参数；聊天正文/短信/联系人/位置/媒体/密钥永不进来 ——
 *    这是调用方契约，本类再兜一层脱敏，双保险。
 * 2. **写失败绝不影响主流程**：所有公开写入都是 fire-and-forget，内部 catch 全部异常；
 *    单线程池串行写，避免高并发把 SQLite 锁死。
 * 3. **重复聚合**：相同 (module, kind, fingerprint) 在聚合窗口内只累加次数，不刷屏。
 * 4. **容量与过期**：7 天滚动保留，单表最多 [MAX_ROWS] 行，超出删最旧。
 *
 * 表建在 [InboxDatabase]（`zhuli_inbox.db` v20）：与 Agent/采集运行数据同库，
 * 迁移/回滚/测试设施完备；不碰 Room 库（其 v40 降级路径与新增迁移冲突，且无 room-testing）。
 */
object DiagnosticStore {

    // ---- 表与列（与 InboxDatabase 内的建表 SQL 保持同一份定义）----
    const val TABLE = "zhuli_diagnostic"
    const val COL_ID = "id"
    const val COL_AT = "at"                 // 首次发生时间(ms)
    const val COL_LAST_AT = "last_at"       // 最新一次发生时间(ms)
    const val COL_MODULE = "module"
    const val COL_LEVEL = "level"           // ERROR / WARN / INFO
    const val COL_KIND = "kind"             // 错误类型/事件码
    const val COL_MESSAGE = "message"       // 脱敏后的一行原因
    const val COL_STACK = "stack"           // 脱敏后的堆栈（可空）
    const val COL_REF_ID = "ref_id"         // 关联任务ID/事件ID（可空）
    const val COL_STATUS = "status"         // OPEN / RECOVERED / PENDING / IGNORED
    const val COL_RETRIES = "retries"
    const val COL_OCCURRENCES = "occurrences"
    const val COL_APP_VERSION = "app_version"
    const val COL_OS_VERSION = "os_version"
    const val COL_FINGERPRINT = "fingerprint"
    const val COL_RESOLUTION = "resolution" // 最终处理结果（脱敏）

    /** 级别。严重 = ERROR。 */
    enum class Level { ERROR, WARN, INFO }

    /** 状态：未恢复 / 已恢复 / 待排查 / 已忽略。 */
    enum class Status { OPEN, RECOVERED, PENDING, IGNORED }

    /** 一条诊断记录（读模型）。 */
    data class Record(
        val id: Long,
        val at: Long,
        val lastAt: Long,
        val module: String,
        val level: String,
        val kind: String,
        val message: String,
        val stack: String,
        val refId: String,
        val status: String,
        val retries: Int,
        val occurrences: Int,
        val appVersion: String,
        val osVersion: String,
        val fingerprint: String,
        val resolution: String,
    )

    /** 写入参数。text 会被脱敏，调用方不要自己拼敏感原文进来。 */
    data class Event(
        val module: String,
        val kind: String,
        val message: String,
        val level: Level = Level.ERROR,
        val throwable: Throwable? = null,
        val refId: String? = null,
        val status: Status = Status.OPEN,
        val retries: Int = 0,
        val appVersion: String = "",
        val osVersion: String = "",
        val at: Long = System.currentTimeMillis(),
    )

    private const val AGGREGATE_WINDOW_MS = 5 * 60 * 1000L
    private const val RETENTION_MS = 7 * 24 * 60 * 60 * 1000L
    private const val MAX_ROWS = 2000
    private const val MAX_STACK_CHARS = 6000
    private const val MAX_MESSAGE_CHARS = 500

    /** 单线程串行写；守护线程不阻塞进程退出。 */
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "zhuli-diag-writer").apply { isDaemon = true }
    }
    private val initialized = AtomicBoolean(false)

    /** 建表 SQL —— onCreate / onUpgrade / onOpen 自愈三处共用，避免漂移。 */
    fun createTableSql(): String = """
        CREATE TABLE IF NOT EXISTS $TABLE (
            $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
            $COL_AT INTEGER NOT NULL,
            $COL_LAST_AT INTEGER NOT NULL,
            $COL_MODULE TEXT NOT NULL,
            $COL_LEVEL TEXT NOT NULL,
            $COL_KIND TEXT NOT NULL,
            $COL_MESSAGE TEXT NOT NULL DEFAULT '',
            $COL_STACK TEXT NOT NULL DEFAULT '',
            $COL_REF_ID TEXT NOT NULL DEFAULT '',
            $COL_STATUS TEXT NOT NULL DEFAULT 'OPEN',
            $COL_RETRIES INTEGER NOT NULL DEFAULT 0,
            $COL_OCCURRENCES INTEGER NOT NULL DEFAULT 1,
            $COL_APP_VERSION TEXT NOT NULL DEFAULT '',
            $COL_OS_VERSION TEXT NOT NULL DEFAULT '',
            $COL_FINGERPRINT TEXT NOT NULL DEFAULT '',
            $COL_RESOLUTION TEXT NOT NULL DEFAULT ''
        )
    """.trimIndent()

    fun createIndexes(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_${TABLE}_at ON $TABLE($COL_AT)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_${TABLE}_fp ON $TABLE($COL_FINGERPRINT, $COL_LAST_AT)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_${TABLE}_level ON $TABLE($COL_LEVEL, $COL_AT)")
    }

    /** 异步记录一条问题。任何失败都被吞掉，绝不影响调用方。 */
    fun report(app: Context, event: Event) {
        // 先把 Throwable 转成字符串（调用方线程上做，避免持有可能很大的对象跨线程）
        val message = sanitize(event.message)
        val stackText = event.throwable?.let { sanitize(stackOf(it)) }.orEmpty()
        val fp = fingerprint(event.module, event.kind, message)
        val appVer = event.appVersion
        val osVer = event.osVersion
        try {
            writer.execute {
                runCatching { writeNow(app.applicationContext, event, message, stackText, fp, appVer, osVer) }
                    .onFailure { ZhuliLog.w("zhuli.diag", "write diagnostic failed", it) }
            }
        } catch (_: Throwable) {
            // executor 已关闭等极端情况：静默，主流程不受影响
        }
    }

    /** 同步写入（仅供测试 / 崩溃恢复这种必须落盘的路径使用）。 */
    fun reportSync(app: Context, event: Event): Long = try {
        val message = sanitize(event.message)
        val stackText = event.throwable?.let { sanitize(stackOf(it)) }.orEmpty()
        writeNow(app.applicationContext, event, message, stackText,
            fingerprint(event.module, event.kind, message), event.appVersion, event.osVersion)
    } catch (t: Throwable) {
        ZhuliLog.w("zhuli.diag", "sync write diagnostic failed", t)
        -1L
    }

    private fun writeNow(
        app: Context,
        e: Event,
        message: String,
        stackText: String,
        fp: String,
        appVer: String,
        osVer: String,
    ): Long {
        val db = InboxDatabase(app)
        try {
            // 聚合：窗口内相同指纹且未恢复 → 累加次数，更新 lastAt，不插新行
            val now = e.at
            val since = now - AGGREGATE_WINDOW_MS
            var aggregated = false
            db.readableDatabase.rawQuery(
                "SELECT $COL_ID FROM $TABLE WHERE $COL_FINGERPRINT=? AND $COL_LAST_AT>=? " +
                    "AND $COL_STATUS<>? ORDER BY $COL_LAST_AT DESC LIMIT 1",
                arrayOf(fp, since.toString(), Status.RECOVERED.name),
            ).use { c ->
                if (c.moveToFirst()) {
                    val id = c.getLong(0)
                    db.writableDatabase.execSQL(
                        "UPDATE $TABLE SET $COL_LAST_AT=?, $COL_OCCURRENCES=$COL_OCCURRENCES+1, " +
                            "$COL_RETRIES=?, $COL_STATUS=? WHERE $COL_ID=?",
                        arrayOf<Any?>(now, e.retries, e.status.name, id),
                    )
                    aggregated = true
                }
            }
            if (aggregated) return -2L // 约定：负数是"聚合进了已有行"，不是失败

            val values = ContentValues().apply {
                put(COL_AT, now)
                put(COL_LAST_AT, now)
                put(COL_MODULE, e.module.take(64))
                put(COL_LEVEL, e.level.name)
                put(COL_KIND, e.kind.take(96))
                put(COL_MESSAGE, message.take(MAX_MESSAGE_CHARS))
                put(COL_STACK, stackText.takeLast(MAX_STACK_CHARS))
                put(COL_REF_ID, e.refId.orEmpty().take(128))
                put(COL_STATUS, e.status.name)
                put(COL_RETRIES, e.retries)
                put(COL_OCCURRENCES, 1)
                put(COL_APP_VERSION, appVer.take(64))
                put(COL_OS_VERSION, osVer.take(96))
                put(COL_FINGERPRINT, fp)
                put(COL_RESOLUTION, "")
            }
            val id = db.writableDatabase.insert(TABLE, null, values)
            enforceCapacity(db, now)
            return id
        } finally {
            runCatching { db.close() }
        }
    }

    /** 7 天过期 + 行数上限；异常时只记日志，不影响刚写入的记录。 */
    private fun enforceCapacity(db: InboxDatabase, now: Long) {
        try {
            val cut = now - RETENTION_MS
            db.writableDatabase.delete(TABLE, "$COL_LAST_AT<?", arrayOf(cut.toString()))
            val count = db.readableDatabase.rawQuery("SELECT COUNT(*) FROM $TABLE", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
            if (count > MAX_ROWS) {
                db.writableDatabase.execSQL(
                    "DELETE FROM $TABLE WHERE $COL_ID IN (" +
                        "SELECT $COL_ID FROM $TABLE ORDER BY $COL_AT ASC LIMIT ?)",
                    arrayOf<Any?>(count - MAX_ROWS),
                )
            }
        } catch (t: Throwable) {
            ZhuliLog.w("zhuli.diag", "prune diagnostics failed", t)
        }
    }

    // ---- 读 API（UI / 导出用，同步读，调用方在 IO 线程）----

    fun recent(app: Context, limit: Int = 200, since: Long = 0L): List<Record> {
        val db = InboxDatabase(app)
        try {
            val rows = mutableListOf<Record>()
            db.readableDatabase.rawQuery(
                "SELECT $COL_ID,$COL_AT,$COL_LAST_AT,$COL_MODULE,$COL_LEVEL,$COL_KIND," +
                    "$COL_MESSAGE,$COL_STACK,$COL_REF_ID,$COL_STATUS,$COL_RETRIES,$COL_OCCURRENCES," +
                    "$COL_APP_VERSION,$COL_OS_VERSION,$COL_FINGERPRINT,$COL_RESOLUTION " +
                    "FROM $TABLE WHERE $COL_LAST_AT>=? ORDER BY $COL_LAST_AT DESC LIMIT ?",
                arrayOf(since.toString(), limit.toString()),
            ).use { c ->
                while (c.moveToNext()) {
                    rows += Record(
                        id = c.getLong(0), at = c.getLong(1), lastAt = c.getLong(2),
                        module = c.getString(3), level = c.getString(4), kind = c.getString(5),
                        message = c.getString(6), stack = c.getString(7), refId = c.getString(8),
                        status = c.getString(9), retries = c.getInt(10), occurrences = c.getInt(11),
                        appVersion = c.getString(12), osVersion = c.getString(13),
                        fingerprint = c.getString(14), resolution = c.getString(15),
                    )
                }
            }
            return rows
        } finally {
            runCatching { db.close() }
        }
    }

    fun stats(app: Context, now: Long = System.currentTimeMillis()): Stats {
        val db = InboxDatabase(app)
        try {
            var total = 0; var severe = 0; var lastAt = 0L; var h24 = 0; var d7 = 0
            db.readableDatabase.rawQuery("SELECT $COL_LEVEL,$COL_LAST_AT FROM $TABLE", null).use { c ->
                while (c.moveToNext()) {
                    total++
                    if (c.getString(0) == Level.ERROR.name) severe++
                    val t = c.getLong(1)
                    if (t > lastAt) lastAt = t
                    if (t >= now - 24 * 60 * 60 * 1000L) h24++
                    if (t >= now - 7 * 24 * 60 * 60 * 1000L) d7++
                }
            }
            return Stats(total, severe, lastAt, h24, d7)
        } finally {
            runCatching { db.close() }
        }
    }

    data class Stats(
        val total: Int,
        val severe: Int,
        val lastAt: Long,
        val last24h: Int,
        val last7d: Int,
    )

    /** 更新处理状态（用户在 UI 里标记已恢复/已忽略）。 */
    fun updateStatus(app: Context, id: Long, status: Status, resolution: String = "") {
        try {
            writer.execute {
                runCatching {
                    val db = InboxDatabase(app.applicationContext)
                    try {
                        db.writableDatabase.update(TABLE, ContentValues().apply {
                            put(COL_STATUS, status.name)
                            put(COL_RESOLUTION, sanitize(resolution).take(MAX_MESSAGE_CHARS))
                        }, "$COL_ID=?", arrayOf(id.toString()))
                    } finally { runCatching { db.close() } }
                }.onFailure { ZhuliLog.w("zhuli.diag", "update status failed", it) }
            }
        } catch (_: Throwable) {}
    }

    // ---- 脱敏与工具 ----

    /**
     * 多层脱敏：凭据完整模式 → URL 去参数 → 通用敏感规则。
     *
     * 顺序很关键：**必须先处理 `token=xxx` / `sk-xxx` 这类完整凭据**，
     * 否则 SensitiveGuard.redact 会先把 "token" 这个词换成 `[凭证]`，
     * 留下后面的值（`[凭证]=abcdef...`）成为漏网之鱼（本轮测试抓到的真实缺陷）。
     */
    fun sanitize(raw: String): String {
        var s = raw
        // 1) 凭据完整模式：sk-xxx / Bearer xxx / token=xxx / api_key=xxx
        s = SECRET_INLINE.replace(s, "[redacted]")
        // 2) URL 只保留 scheme://host/path，query/fragment 全丢
        s = URL_QUERY.replace(s, "$1[url]")
        // 3) SensitiveGuard 覆盖手机号/证件/卡号/金额/地址/凭证/坐标等
        s = SensitiveGuard.redact(s)
        return s.replace('\r', ' ').replace('\n', ' ').take(MAX_MESSAGE_CHARS)
    }

    private val URL_QUERY = Regex("""(https?://[^\s"'<>]+\.[^\s"'/<>#?]+(?:/[^\s"'<>?#]*)?)[?#][^\s"'<>]*""", RegexOption.IGNORE_CASE)
    private val SECRET_INLINE = Regex(
        """(?i)(sk-[A-Za-z0-9_-]{8,}|Bearer\s+[A-Za-z0-9._-]{6,}|(?:api[_-]?key|token|secret|password|authorization)\s*[=:]\s*[A-Za-z0-9._-]{6,})"""
    )

    private fun fingerprint(module: String, kind: String, message: String): String {
        val core = message.replace(Regex("\\d+"), "#").take(160)
        return (module + "|" + kind + "|" + core).hashCode().toString()
    }

    private fun stackOf(t: Throwable): String {
        val sw = java.io.StringWriter()
        t.printStackTrace(java.io.PrintWriter(sw))
        return sw.toString()
    }

    private val timeFmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())

    fun formatTime(ms: Long): String = if (ms <= 0) "—" else timeFmt.format(Date(ms))
}
