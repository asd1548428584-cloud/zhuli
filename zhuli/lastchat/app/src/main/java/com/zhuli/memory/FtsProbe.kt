package com.zhuli.memory

import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import com.zhuli.core.InboxDatabase
import com.zhuli.core.ZhuliLog as Log

/** 本机 SQLite 的 FTS 能力档位：触发器同步 / 应用同步 / 完全不可用。 */
enum class FtsMode { TRIGGER, APP_SYNC, NONE }

/**
 * FTS 能力探测与档位缓存（C1-B3）。
 *
 * 探测是功能性的（建临时 FTS4 表、插中文 bigram 串、MATCH 查回、再验触发器能否写虚拟表），
 * 不是只看 DDL 是否抛错；缓存是加速器不是真相源，六道门失效即重探。
 * 日志只记档位/版本/失败次数，不记任何用户内容。
 */
object FtsProbe {

    const val BANNER_TEST_TAG = "fts_degraded_banner"

    private const val TAG = "zhuli.fts"

    private const val K_MODE = "memory.fts.mode"
    private const val K_FAIL = "memory.fts.failCount"
    private const val K_STAMP = "memory.fts.stamp"
    private const val K_DBV = "memory.fts.dbv"
    private const val K_SQLV = "memory.fts.sqlv"
    private const val K_VC = "memory.fts.vc"

    private const val MAX_FAIL = 3
    private const val SEVEN_DAYS_MS = 7L * 24L * 60L * 60L * 1000L

    // ---------------------------------------------------------------- 探测

    /**
     * 返回三档之一：
     * - FTS4 表建不出 / MATCH 不可用 → [FtsMode.NONE]
     * - 表可用但临时触发器建不出、或插入后虚拟表不同步 → [FtsMode.APP_SYNC]
     * - 全部通过 → [FtsMode.TRIGGER]
     *
     * 临时对象名带随机后缀防撞名；清理全部在 finally，且不记用户内容。
     */
    fun detect(db: SQLiteDatabase): FtsMode {
        val suffix = java.util.UUID.randomUUID().toString().replace("-", "").take(12)
        val fts = "tmp_zmfts_$suffix"
        val src = "tmp_zmsrc_$suffix"
        val trg = "tmp_zmtrg_$suffix"
        val sqlv = sqliteVersion(db)
        var result = FtsMode.NONE
        try {
            db.execSQL("CREATE VIRTUAL TABLE $fts USING fts4(x, tokenize=simple)")
            db.execSQL("INSERT INTO $fts(x) VALUES ('杭州 州西')")
            val matched = db.rawQuery(
                "SELECT rowid FROM $fts WHERE $fts MATCH ?",
                arrayOf("杭州"),
            ).use { it.moveToFirst() }
            if (matched) {
                // 表可用；下一关看触发器能否写虚拟表（trusted_schema=OFF 的 ROM 会在这里失败）。
                result = FtsMode.APP_SYNC
                try {
                    db.execSQL("CREATE TABLE $src(id INTEGER PRIMARY KEY, x TEXT)")
                    db.execSQL(
                        "CREATE TRIGGER $trg AFTER INSERT ON $src BEGIN " +
                            "INSERT INTO $fts(rowid, x) VALUES (new.id, new.x); END"
                    )
                    val before = countRows(db, fts)
                    db.execSQL("INSERT INTO $src(id, x) VALUES (1, '杭州')")
                    val after = countRows(db, fts)
                    if (after == before + 1) result = FtsMode.TRIGGER
                } catch (t: Throwable) {
                    result = FtsMode.APP_SYNC
                }
            }
        } catch (t: Throwable) {
            result = FtsMode.NONE
        } finally {
            runCatching { db.execSQL("DROP TRIGGER IF EXISTS $trg") }
            runCatching { db.execSQL("DROP TABLE IF EXISTS $src") }
            runCatching { db.execSQL("DROP TABLE IF EXISTS $fts") }
        }
        Log.i(TAG, "fts detect -> ${result.name} (failCount=0, sqlv=$sqlv)")
        return result
    }

    // ---------------------------------------------------------------- 缓存

    /**
     * 读缓存并按六道门决定是否重探。
     *
     * G1 dbv / G2 sqlite_version / G5 超 7 天 / G6 versionCode 任一不符 → 重探且 failCount=0；
     * TRIGGER 档直接用缓存；APP_SYNC/NONE 且 failCount<3 → 试探性重探，>=3 → 直接用缓存。
     * 探测抛异常或档位不升 → failCount++；返回更高档 → 归零。
     */
    fun cachedMode(context: Context, db: SQLiteDatabase? = null): FtsMode {
        val app = context.applicationContext
        return withProbeDb(app, db) { probeDb ->
            val sqlv = sqliteVersion(probeDb)
            val dbv = dbVersion(probeDb)
            val vc = versionCode(app)
            val prefs = cachePrefs(app)

            val cached = prefs.getString(K_MODE, null)?.let { raw ->
                runCatching { FtsMode.valueOf(raw) }.getOrNull()
            }
            val failCount = prefs.getInt(K_FAIL, 0).coerceAtLeast(0)
            val stamp = prefs.getLong(K_STAMP, 0L)
            val cachedDbv = prefs.getInt(K_DBV, Int.MIN_VALUE)
            val cachedSqlv = prefs.getString(K_SQLV, null)
            val cachedVc = prefs.getInt(K_VC, Int.MIN_VALUE)
            val now = System.currentTimeMillis()

            val hardInvalid = cached == null ||
                cachedDbv != dbv ||
                cachedSqlv != sqlv ||
                cachedVc != vc ||
                now - stamp > SEVEN_DAYS_MS

            // 没有可用 db 就无法探测，按最低档兜底（不让 onOpen 的自愈递归打挂启动）。
            if (probeDb == null) return@withProbeDb FtsMode.NONE

            val result: FtsMode
            val newFail: Int
            var writeBack = false
            if (hardInvalid) {
                result = runCatching { detect(probeDb) }.getOrDefault(FtsMode.NONE)
                newFail = 0
                writeBack = true
            } else {
                val c = cached!!
                if (c == FtsMode.TRIGGER || failCount >= MAX_FAIL) {
                    result = c
                    newFail = failCount
                } else {
                    val probed = runCatching { detect(probeDb) }.getOrNull()
                    if (probed != null && probed.rank() > c.rank()) {
                        result = probed
                        newFail = 0
                    } else {
                        result = c
                        newFail = failCount + 1
                    }
                    writeBack = true
                }
            }
            if (writeBack) writeCache(app, result, newFail, dbv, sqlv, vc, now)
            Log.i(TAG, "fts detect -> ${result.name} (failCount=$newFail, sqlv=$sqlv)")
            result
        }
    }

    /** 写入档位缓存（failCount 从 0 起算），mode 最后写，避免半状态。 */
    fun store(context: Context, mode: FtsMode, db: SQLiteDatabase? = null) {
        val app = context.applicationContext
        withProbeDb(app, db) { probeDb ->
            writeCache(
                app, mode, 0, dbVersion(probeDb), sqliteVersion(probeDb), versionCode(app),
                System.currentTimeMillis(),
            )
        }
    }

    // 文案的唯一来源：UI 与测试只能调用这两个函数，不得内联第二份。

    fun degradedBannerText(context: Context): String = "当前为简化检索（关键词精确匹配）"

    fun modeStatusText(context: Context, mode: FtsMode): String = when (mode) {
        FtsMode.TRIGGER -> "正常（SQLite 触发器同步）"
        FtsMode.APP_SYNC -> "应用同步"
        FtsMode.NONE -> "不可用，走 LIKE 降级"
    }

    // ---------------------------------------------------------------- 内部工具

    private fun FtsMode.rank(): Int = when (this) {
        FtsMode.TRIGGER -> 2
        FtsMode.APP_SYNC -> 1
        FtsMode.NONE -> 0
    }

    private fun countRows(db: SQLiteDatabase, table: String): Long =
        db.rawQuery("SELECT COUNT(*) FROM $table", null).use { c ->
            if (c.moveToFirst()) c.getLong(0) else 0L
        }

    private fun sqliteVersion(db: SQLiteDatabase?): String =
        if (db == null) "" else runCatching {
            db.rawQuery("SELECT sqlite_version()", null).use { c ->
                if (c.moveToFirst()) c.getString(0) else ""
            }
        }.getOrDefault("")

    private fun dbVersion(db: SQLiteDatabase?): Int =
        if (db == null) -1 else runCatching {
            db.rawQuery("PRAGMA user_version", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else -1
            }
        }.getOrDefault(-1)

    @Suppress("DEPRECATION")
    private fun versionCode(context: Context): Int = runCatching {
        val app = context.applicationContext
        val info = app.packageManager.getPackageInfo(app.packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode.toInt()
        } else {
            info.versionCode
        }
    }.getOrDefault(-1)

    /** 外部传 db 就用它；否则临时打开应用库，关闭放在 finally，失败返回 null 由调用方兜底。 */
    private inline fun <T> withProbeDb(
        context: Context,
        db: SQLiteDatabase?,
        block: (SQLiteDatabase?) -> T,
    ): T {
        if (db != null) return block(db)
        val opened = runCatching { InboxDatabase(context.applicationContext).readableDatabase }.getOrNull()
        return try {
            block(opened)
        } finally {
            opened?.let { runCatching { it.close() } }
        }
    }

    private fun prefFiles(context: Context): List<SharedPreferences> =
        listOf("zhuli_prefs", "memory.fts").map { name ->
            context.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE)
        }

    /** 从含 mode 键的那份 prefs 读，保证六道门读的是同一份快照。 */
    private fun cachePrefs(context: Context): SharedPreferences {
        val files = prefFiles(context)
        return files.firstOrNull { it.contains(K_MODE) } ?: files.first()
    }

    private fun writeCache(
        context: Context,
        mode: FtsMode,
        failCount: Int,
        dbv: Int,
        sqlv: String,
        vc: Int,
        now: Long,
    ) {
        for (prefs in prefFiles(context)) {
            prefs.edit()
                .putInt(K_DBV, dbv)
                .putString(K_SQLV, sqlv)
                .putInt(K_VC, vc)
                .putLong(K_STAMP, now)
                .putInt(K_FAIL, failCount)
                .putString(K_MODE, mode.name)
                .commit()
        }
    }
}
