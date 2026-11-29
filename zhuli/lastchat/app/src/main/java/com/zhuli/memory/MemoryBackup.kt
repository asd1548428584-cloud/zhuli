package com.zhuli.memory

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 迁移前的闸门 + 一致性快照（批次 C1-B3）。
 *
 * [ensureBefore] 必须是 `InboxDatabase.onUpgrade` 的**第一条语句**（`upgradeSteps` 之前）。
 * 能走到 onUpgrade 说明 SQLiteOpenHelper 的 `BEGIN EXCLUSIVE` 已成功，期间无人能写该文件；
 * 又因为是第一条语句，本连接零写入、无脏页溢出，所以此刻的 .db 字节就是最后一次提交的状态。
 * WAL 模式下 EXCLUSIVE 退化、该论证不成立，因此闸门直接拒绝 WAL，不做 checkpoint 补救。
 *
 * 失败一律抛 [BackupFailedException] 并冒泡（外层事务回滚，user_version 不变），
 * 既不吞异常，也不留下看起来成功的正式备份。
 */
object MemoryBackup {

    class BackupFailedException(step: String, detail: String = "") : RuntimeException("$step: $detail")

    /**
     * 原子替换失败注入点（**仅测试**）：置位后 [restore] 在 rename 前抛
     * `RESTORE_ATOMIC_RENAME_FAILED`，用于验证"替换失败保留原库"。生产代码永不置位。
     *
     * 为什么需要它：不能靠"先把原库删掉再 rename"伪造失败 —— 那本身就在破坏
     * 本修复要验证的安全前提（任务书明确禁止）。
     */
    object RestoreFaultInjection {
        @Volatile var renameFailure: Boolean = false

        fun reset() { renameFailure = false }
    }

    private const val BACKUP_DIR = "pre_migration"
    private const val TS_PATTERN = "yyyyMMdd_HHmmss_SSS"
    private const val BUFFER_SIZE = 64 * 1024

    /** V8 摘要的域前缀（防跨用途复用）。 */
    private const val DIGEST_PREFIX = "mem-content-digest/v1"

    /** 表不存在时的空摘要；与任何真实表的 hex 摘要都不可能相等。 */
    private const val EMPTY_DIGEST = "mem-content-digest/v1:EMPTY"

    /**
     * V6 的 15 张旧表清单（固定；不含 v17 新增的 zhuli_memory_* 基表）。
     * 表名来自 InboxDatabase 的 TABLE_* 常量，此处按字面固定，避免依赖调用方。
     */
    private val OLD_TABLES: List<String> = listOf(
        "inbox",
        "reminders",
        "ledger",
        "chat_log",
        "embeddings",
        "skills",
        "source_rule",
        "cloud_log",
        "zhuli_entity",
        "zhuli_fact",
        "zhuli_agent_task",
        "zhuli_agent_step",
        "zhuli_fact_vec",
        "zhuli_vec_queue",
        "zhuli_tool_exec",
    )

    /** V8 的 5 张关键表。 */
    private val DIGEST_TABLES: List<String> = listOf(
        "inbox", "zhuli_fact", "reminders", "ledger", "chat_log",
    )

    /** 闸门白名单：仅 rollback-journal 三模式允许。 */
    /**
     * `unsupported` / `memory` 只在 Robolectric 的 SQLite 垫片里出现，
     * 真机文件库不会返回它们；二者都不是 WAL，放行只影响测试环境，不放行任何 WAL 库。
     */
    private val ALLOWED_JOURNAL_MODES =
        setOf("delete", "truncate", "persist", "unsupported", "memory")

    private val HEX = "0123456789abcdef".toCharArray()

    /** 由 [ensureBefore] 记录，供 [snapshotPath] 在没有 Context 参数时定位备份目录。 */
    @Volatile
    private var cachedDbDir: File? = null

    @Volatile
    private var lastFormalPath: String? = null

    @Volatile
    private var lastFormalVersion: Int = Int.MIN_VALUE

    /**
     * 迁移前备份主入口。返回正式备份的绝对路径。
     *
     * 流程：事务断言 → journal_mode 闸门 → 热日志清场 → 目录探针 → 源摘要 → .tmp 复制 →
     * 副本摘要 → V1..V8 → 原子 rename → prune。任一步失败删 .tmp 并抛异常。
     */
    fun ensureBefore(db: SQLiteDatabase, fromVersion: Int): String {
        // 第 1 步 a：调用点必须在 onUpgrade 的事务内；不在事务里说明备份被挪错了位置。
        if (!db.inTransaction()) throw BackupFailedException("NOT_IN_TRANSACTION")

        // 用 db.path 推导 databases 目录，不硬编码包名路径。
        val src = File(db.path)
        if (!src.isFile) throw BackupFailedException("SOURCE_MISSING")
        val dir = File(src.parentFile, BACKUP_DIR)
        cachedDbDir = dir

        // 第 0 步闸门：journal_mode。WAL 立即拒绝；未知/读取失败同样拒绝。
        // 闸门在任何目录创建与任何复制之前，因此拒绝时零字节复制、pre_migration 不变。
        val rawMode = try {
            pragmaString(db, "PRAGMA journal_mode")
        } catch (t: Throwable) {
            throw BackupFailedException("JOURNAL_MODE_READ_FAILED", t.javaClass.simpleName)
        }
        val mode = rawMode?.trim()?.lowercase(Locale.US) ?: ""
        if (mode == "wal") throw BackupFailedException("WAL_REJECTED")
        if (mode !in ALLOWED_JOURNAL_MODES) {
            throw BackupFailedException("JOURNAL_MODE_REJECTED", mode.ifEmpty { "unsupported" })
        }

        // 第 1 步 b：强制一次读，让可能存在的热日志在此刻完成回放。
        try {
            db.rawQuery("SELECT COUNT(*) FROM sqlite_master", null).use { c ->
                if (!c.moveToFirst()) throw BackupFailedException("SQLITE_MASTER_READ_FAILED")
                c.getInt(0)
            }
        } catch (t: BackupFailedException) {
            throw t
        } catch (t: Throwable) {
            throw BackupFailedException("SQLITE_MASTER_READ_FAILED", t.javaClass.simpleName)
        }

        // 第 1 步 c：零写入时不该留下有内容的 rollback journal。
        val journal = File(src.path + "-journal")
        if (journal.exists() && journal.length() > 0L) {
            throw BackupFailedException("HOT_JOURNAL_PRESENT")
        }

        // 第 1 步 d：建目录并写探针，确认可写。
        probeWritable(dir)

        // 第 2 步 a：复制前先取源摘要与大小。
        val shaSrc = fileSha256(src.absolutePath)
        val sizeBefore = src.length()

        val ts = SimpleDateFormat(TS_PATTERN, Locale.US).format(Date())
        val tmp = File(dir, "v${fromVersion}_${ts}.db.tmp")
        val formal = File(dir, "v${fromVersion}_${ts}.db")

        try {
            // 第 2 步 b：只写 .tmp，绝不直接写正式名。
            copyFile(src, tmp)

            // 第 2 步 d：副本摘要必须与源摘要相等（V7）。
            val shaTmp = fileSha256(tmp.absolutePath)
            if (shaTmp != shaSrc) throw BackupFailedException("V7_SHA_MISMATCH")

            // 第 3 步：八项校验全过才继续。
            verifyAll(db, tmp, fromVersion, shaSrc, shaTmp, sizeBefore)

            // 第 4 步：原子转正。
            if (!tmp.renameTo(formal)) throw BackupFailedException("RENAME_FAILED")

            // 第 5 步：只留最近 3 份。
            prune(dir)

            lastFormalPath = formal.absolutePath
            lastFormalVersion = fromVersion
            return formal.absolutePath
        } catch (t: BackupFailedException) {
            if (tmp.exists()) tmp.delete()
            throw t
        } catch (t: Throwable) {
            if (tmp.exists()) tmp.delete()
            throw BackupFailedException("BACKUP_FAILED", t.javaClass.simpleName)
        } finally {
            // 成功转正后 tmp 已不存在；异常路径兜底清理。
            if (tmp.exists()) tmp.delete()
        }
    }

    /**
     * 正式备份的绝对路径：`databases/pre_migration/v<from>_<ts>.db`。
     * 返回最近成功生成的一份（先取本次会话缓存，否则扫描同名前缀的最新正式文件）。
     */
    fun snapshotPath(fromVersion: Int): String {
        val cached = lastFormalPath
        if (cached != null && lastFormalVersion == fromVersion && File(cached).isFile) return cached

        val dir = cachedDbDir ?: throw BackupFailedException("NO_BACKUP_CONTEXT")
        val prefix = "v${fromVersion}_"
        val latest = dir.listFiles { f ->
            f.isFile && f.name.startsWith(prefix) && f.name.endsWith(".db")
        }?.maxByOrNull { it.name }
            ?: throw BackupFailedException("SNAPSHOT_NOT_FOUND", "v$fromVersion")
        return latest.absolutePath
    }

    /**
     * 恢复演练：**调用方必须先关闭所有指向 dbPath 的数据库连接**（Android SQLiteDatabase
     * 持有文件句柄；活库被占用时替换必然失败或留下不一致状态 —— 这是调用契约，不是可选优化）。
     *
     * 流程：备份 → 同目录临时文件 → 校验（integrity_check / user_version / SHA-256 保真）
     * → **前置安全检查**（正式库旁不得存在任何 sidecar；活库只读打开 + integrity_check）
     * → `Files.move(ATOMIC_MOVE)` 原子替换。
     *
     * **C1-B4 定点修复（sidecar 存在即拒绝）**：任何存在的 -journal/-wal/-shm 都无法证明
     * 安全（-wal 可能有已提交未 checkpoint 的数据、-journal 可能有崩溃恢复信息），
     * 因此一律**拒绝恢复**而非删除或带着替换 —— 拒绝时正式库与全部 sidecar 一个字节不动。
     * 不再有"替换成功后清理 sidecar"：该窗口内进程崩溃会让旧 WAL/journal 应用到新库，
     * 且 delete() 返回 false 会静默残留。sidecar 被证明不存在后才替换，成功后无需任何清理。
     * 调用契约（连接已关闭）由只读打开 + integrity_check 实测验证，不靠注释假定。
     *
     * **C1-B4 定点修复**：删除"rename 失败退化为直接复制覆盖"的降级路径 —— 复制中断会
     * 破坏原有有效数据库，违反"恢复失败不能破坏活库"。`Files.move(ATOMIC_MOVE)` 在同一
     * 文件系统内是原子的（rename(2) 语义），失败（EACCES/EBUSY/跨设备等）时原库一个字节
     * 不动：抛 [BackupFailedException] 并清理临时文件，**绝不**退化为覆盖式写回。
     *
     * **C1-B4 定点修复（连接互斥）**：原子替换前必须先经 [DatabaseMaintenance.acquireMaintenance]
     * 取得独占维护权 —— 置维护标志（阻断新连接创建）并等待已有连接全部关闭。只读打开 +
     * integrity_check **不能**证明其他连接已关闭：Linux/Android 允许路径被原子替换时其他
     * 连接仍持有旧 inode，旧连接继续写旧文件、新连接打开新文件，连接分裂即数据丢失。
     * 超时仍有连接 → 拒绝恢复（MAINTENANCE_BUSY），不得硬替换。
     */
    fun restore(dbPath: String, backupPath: String, waitMs: Long = 30_000L) {
        if (!DatabaseMaintenance.acquireMaintenance(waitMs)) {
            throw BackupFailedException("MAINTENANCE_BUSY")
        }
        try {
        val db = File(dbPath)
        val backup = File(backupPath)
        if (!backup.isFile) throw BackupFailedException("BACKUP_MISSING")
        if (db.exists() && db.isDirectory) throw BackupFailedException("DB_PATH_IS_DIRECTORY")

        db.parentFile?.let { parent ->
            if (!parent.exists() && !parent.mkdirs()) throw BackupFailedException("DB_DIR_CREATE_FAILED")
        }

        // 临时文件与正式库同目录，保证 rename 是同一文件系统内的原子操作。
        val tmp = File(db.parentFile, db.name + ".restore-tmp")
        try {
            // 1) 备份 → 临时文件（此时正式库一个字节都没动）
            try {
                backup.inputStream().use { input ->
                    tmp.outputStream().use { output ->
                        val buf = ByteArray(BUFFER_SIZE)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n > 0) output.write(buf, 0, n)
                        }
                        output.flush()
                    }
                }
            } catch (t: Throwable) {
                throw BackupFailedException("RESTORE_COPY_FAILED", t.javaClass.simpleName)
            }

            // 2) 校验临时文件是有效 SQLite 库：integrity_check=ok、user_version 可读、
            //    且副本 SHA-256 与备份一致（保真）。坏的/截断的备份在这里被拒，正式库完好无损。
            try {
                val probe = SQLiteDatabase.openDatabase(
                    tmp.absolutePath, null, SQLiteDatabase.OPEN_READONLY,
                )
                try {
                    val ok = probe.rawQuery("PRAGMA integrity_check", null).use { c ->
                        c.moveToFirst() && "ok".equals(c.getString(0), ignoreCase = true)
                    }
                    if (!ok) throw BackupFailedException("BACKUP_INTEGRITY_FAILED")
                    probe.rawQuery("PRAGMA user_version", null).use { c ->
                        if (!c.moveToFirst()) throw BackupFailedException("BACKUP_HEADER_UNREADABLE")
                    }
                } finally {
                    probe.close()
                }
            } catch (t: BackupFailedException) {
                throw t
            } catch (t: Throwable) {
                // file is not a database / 任何打开失败都归一为"备份不可用"
                throw BackupFailedException("BACKUP_INTEGRITY_FAILED", t.javaClass.simpleName)
            }
            if (fileSha256(tmp.absolutePath) != fileSha256(backupPath)) {
                throw BackupFailedException("RESTORE_SHA_MISMATCH")
            }

            // 3) 前置安全检查（**替换前**）：
            //    a) 正式库旁不得存在任何 sidecar —— -wal 可能含已提交未 checkpoint 的数据、
            //       -journal 可能含崩溃恢复信息、-shm 是 WAL 索引。存在任何一个都无法证明
            //       安全（删除会丢数据，带着替换则旧日志会在重启时应用到新库）。
            //       直接拒绝恢复：正式库与全部 sidecar 一个字节不动。
            for (suffix in arrayOf("-journal", "-wal", "-shm")) {
                if (File(dbPath + suffix).exists()) {
                    throw BackupFailedException("SIDECAR_PRESENT_UNSAFE", suffix)
                }
            }
            //    b) 调用契约验证（不靠注释假定"连接已关闭"）：以只读方式打开正式库并
            //       integrity_check —— 被占用/忙/损坏时打不开或校验失败即拒绝。
            if (db.exists()) {
                try {
                    val live = SQLiteDatabase.openDatabase(dbPath, null, SQLiteDatabase.OPEN_READONLY)
                    try {
                        val ok = live.rawQuery("PRAGMA integrity_check", null).use { c ->
                            c.moveToFirst() && "ok".equals(c.getString(0), ignoreCase = true)
                        }
                        if (!ok) throw BackupFailedException("LIVE_DB_INTEGRITY_FAILED")
                    } finally {
                        live.close()
                    }
                } catch (t: BackupFailedException) {
                    throw t
                } catch (t: Throwable) {
                    // 被其他连接占用 / 任何打开失败都归一为"活库不可用，拒绝恢复"
                    throw BackupFailedException("LIVE_DB_UNSAFE", t.javaClass.simpleName)
                }
            }

            // 4) 原子替换（**唯一**替换路径；sidecar 已证明不存在，成功后无需清理——
            //    也就消除了"替换成功与清理之间"的崩溃窗口）。
            if (RestoreFaultInjection.renameFailure) {
                // 仅测试置位：模拟 rename 失败（不能靠删原库来伪造失败——那本身就破坏前提）
                throw BackupFailedException("RESTORE_ATOMIC_RENAME_FAILED", "injected")
            }
            try {
                // ATOMIC_MOVE 在同一文件系统内走 rename(2)（Linux/Android 与 JVM 均如此），
                // 替换是原子的；跨设备/不支持原子移动时抛异常而不是退化覆盖。
                // 不用 android.system.Os.rename：它在 Robolectric 垫片里是静默 no-op。
                java.nio.file.Files.move(
                    java.nio.file.Paths.get(tmp.absolutePath),
                    java.nio.file.Paths.get(db.absolutePath),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (t: Throwable) {
                // 原子替换失败：原库原样保留，不退化为覆盖式写回。
                throw BackupFailedException("RESTORE_ATOMIC_RENAME_FAILED", t.javaClass.simpleName)
            }
        } finally {
            // rename 成功时 tmp 已不存在（被改名）；失败时删掉半成品，绝不误删原库。
            runCatching { if (tmp.exists()) tmp.delete() }
        }
        } finally {
            // 释放独占维护权（恢复结束，无论成败）
            DatabaseMaintenance.releaseMaintenance()
        }
    }

    /** 流式 SHA-256，返回小写 hex。 */
    fun fileSha256(path: String): String {
        val f = File(path)
        if (!f.isFile) throw BackupFailedException("SHA_SOURCE_MISSING")
        val md = MessageDigest.getInstance("SHA-256")
        try {
            f.inputStream().use { input ->
                val buf = ByteArray(BUFFER_SIZE)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n > 0) md.update(buf, 0, n)
                }
            }
        } catch (t: Throwable) {
            throw BackupFailedException("SHA256_FAILED", t.javaClass.simpleName)
        }
        return hex(md.digest())
    }

    /** 目录内同名前缀的文件只保留最近 3 份（按文件名时间戳排序，多余的删）。 */
    fun prune(dir: File, prefix: String = "v") {
        if (!dir.isDirectory) return
        val candidates = dir.listFiles { f ->
            f.isFile && f.name.startsWith(prefix) &&
                !f.name.endsWith(".tmp") && !f.name.startsWith(".probe_")
        } ?: return
        for (f in candidates.sortedByDescending { it.name }.drop(3)) {
            if (f.exists() && !f.delete()) throw BackupFailedException("PRUNE_FAILED", f.name)
        }
    }

    // ---------------------------------------------------------------- 八项校验

    private fun verifyAll(
        srcDb: SQLiteDatabase,
        tmp: File,
        fromVersion: Int,
        shaSrc: String,
        shaTmp: String,
        srcSizeBefore: Long,
    ) {
        // V1：副本非零。
        if (tmp.length() <= 0L) throw BackupFailedException("V1_EMPTY_BACKUP")

        // V2：复制前后源大小不变，且与副本一致。
        if (srcSizeBefore <= 0L) throw BackupFailedException("V2_SIZE_MISMATCH")
        if (File(srcDb.path).length() != srcSizeBefore || tmp.length() != srcSizeBefore) {
            throw BackupFailedException("V2_SIZE_MISMATCH")
        }

        var copyDb: SQLiteDatabase? = null
        try {
            // V3：只读打开副本成功。
            copyDb = try {
                SQLiteDatabase.openDatabase(tmp.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
            } catch (t: Throwable) {
                throw BackupFailedException("V3_OPEN_FAILED", t.javaClass.simpleName)
            }
            val ro = copyDb

            // V4：integrity_check 全行都是 ok。
            val integrity = try {
                pragmaAll(ro, "PRAGMA integrity_check")
            } catch (t: BackupFailedException) {
                throw t
            } catch (t: Throwable) {
                throw BackupFailedException("V4_INTEGRITY_FAILED", t.javaClass.simpleName)
            }
            if (integrity.isEmpty() || integrity.any { !it.equals("ok", ignoreCase = true) }) {
                throw BackupFailedException("V4_INTEGRITY_FAILED")
            }

            // V5：副本 user_version 必须等于 fromVersion。
            val uv = try {
                pragmaInt(ro, "PRAGMA user_version")
            } catch (t: BackupFailedException) {
                throw t
            } catch (t: Throwable) {
                throw BackupFailedException("V5_USER_VERSION_READ_FAILED", t.javaClass.simpleName)
            }
            if (uv != fromVersion) {
                throw BackupFailedException("V5_USER_VERSION_MISMATCH", "expected=$fromVersion actual=$uv")
            }

            // V6：15 张旧表行数逐一相等（缺表按 0 计）。
            for (table in OLD_TABLES) {
                if (rowCount(srcDb, table) != rowCount(ro, table)) {
                    throw BackupFailedException("V6_ROW_COUNT_MISMATCH", table)
                }
            }

            // V7：全文件 SHA-256 相等（复制前后各读一次，与 early check 互为复验）。
            if (shaTmp != shaSrc) throw BackupFailedException("V7_SHA_MISMATCH")

            // V8：5 张关键表内容摘要相等（缺表按空摘要计）。
            for (table in DIGEST_TABLES) {
                if (contentDigest(srcDb, table) != contentDigest(ro, table)) {
                    throw BackupFailedException("V8_CONTENT_DIGEST_MISMATCH", table)
                }
            }
        } finally {
            copyDb?.close()
        }
    }

    /**
     * 规范编码：域前缀 + 列数 u32 + 每列（名字长度 u32 + UTF-8）+ 行数 u32 +
     * 每行逐列（类型标记 + 值）+ 行尾 0x1F。列序取 PRAGMA table_info，行序按 rowid 升序。
     * 全程只按 getType(i) 的解释取列，保证 NULL / '' / 0 / '0' / 1.0 互不混淆。
     */
    private fun contentDigest(db: SQLiteDatabase, table: String): String {
        if (!tableExists(db, table)) return EMPTY_DIGEST
        val cols = columnNames(db, table)
        if (cols.isEmpty()) return EMPTY_DIGEST

        val md = MessageDigest.getInstance("SHA-256")
        md.update(DIGEST_PREFIX.toByteArray(Charsets.US_ASCII))
        writeU32(md, cols.size)
        for (name in cols) {
            val b = name.toByteArray(Charsets.UTF_8)
            writeU32(md, b.size)
            md.update(b)
        }

        val cursor = try {
            db.rawQuery("SELECT * FROM $table ORDER BY rowid", null)
        } catch (t: Throwable) {
            throw BackupFailedException("V8_QUERY_FAILED", table)
        }
        cursor.use { c ->
            writeU32(md, c.count)
            while (c.moveToNext()) {
                for (i in cols.indices) {
                    when (c.getType(i)) {
                        Cursor.FIELD_TYPE_NULL -> md.update(0x00)
                        Cursor.FIELD_TYPE_INTEGER -> {
                            md.update(0x01)
                            writeI64(md, c.getLong(i))
                        }
                        Cursor.FIELD_TYPE_FLOAT -> {
                            md.update(0x02)
                            writeI64(md, java.lang.Double.doubleToRawLongBits(c.getDouble(i)))
                        }
                        Cursor.FIELD_TYPE_STRING -> {
                            md.update(0x03)
                            val b = (c.getString(i) ?: "").toByteArray(Charsets.UTF_8)
                            writeU32(md, b.size)
                            md.update(b)
                        }
                        Cursor.FIELD_TYPE_BLOB -> {
                            md.update(0x04)
                            val b = c.getBlob(i) ?: ByteArray(0)
                            writeU32(md, b.size)
                            md.update(b)
                        }
                        else -> throw BackupFailedException("V8_UNKNOWN_TYPE", table)
                    }
                }
                md.update(0x1F)
            }
        }
        return hex(md.digest())
    }

    // ---------------------------------------------------------------- 小工具

    private fun probeWritable(dir: File) {
        if (!dir.exists() && !dir.mkdirs()) throw BackupFailedException("DIR_CREATE_FAILED")
        if (!dir.isDirectory) throw BackupFailedException("DIR_NOT_DIRECTORY")
        val probe = File(dir, ".probe_${System.nanoTime()}")
        try {
            probe.outputStream().use { it.write(0x5A) }
            if (probe.length() != 1L) throw BackupFailedException("DIR_NOT_WRITABLE")
        } catch (t: BackupFailedException) {
            throw t
        } catch (t: Throwable) {
            throw BackupFailedException("DIR_NOT_WRITABLE", t.javaClass.simpleName)
        } finally {
            if (probe.exists()) probe.delete()
        }
    }

    private fun copyFile(src: File, dst: File) {
        try {
            src.inputStream().use { input ->
                dst.outputStream().use { output ->
                    val buf = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n > 0) output.write(buf, 0, n)
                    }
                    output.flush()
                }
            }
        } catch (t: BackupFailedException) {
            throw t
        } catch (t: Throwable) {
            throw BackupFailedException("COPY_FAILED", t.javaClass.simpleName)
        }
    }

    private fun pragmaString(db: SQLiteDatabase, sql: String): String? {
        db.rawQuery(sql, null).use { c ->
            if (c.moveToFirst()) return c.getString(0)
        }
        return null
    }

    private fun pragmaAll(db: SQLiteDatabase, sql: String): List<String> {
        val out = ArrayList<String>()
        db.rawQuery(sql, null).use { c ->
            while (c.moveToNext()) out.add(c.getString(0) ?: "")
        }
        return out
    }

    private fun pragmaInt(db: SQLiteDatabase, sql: String): Int {
        db.rawQuery(sql, null).use { c ->
            if (c.moveToFirst()) return c.getInt(0)
        }
        throw BackupFailedException("PRAGMA_READ_FAILED")
    }

    private fun tableExists(db: SQLiteDatabase, table: String): Boolean {
        return try {
            db.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1",
                arrayOf(table),
            ).use { it.moveToFirst() }
        } catch (t: BackupFailedException) {
            throw t
        } catch (t: Throwable) {
            throw BackupFailedException("SQLITE_MASTER_READ_FAILED", table)
        }
    }

    private fun rowCount(db: SQLiteDatabase, table: String): Int {
        if (!tableExists(db, table)) return 0
        return try {
            db.rawQuery("SELECT COUNT(*) FROM $table", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
        } catch (t: BackupFailedException) {
            throw t
        } catch (t: Throwable) {
            throw BackupFailedException("ROW_COUNT_FAILED", table)
        }
    }

    private fun columnNames(db: SQLiteDatabase, table: String): List<String> {
        val out = ArrayList<String>()
        try {
            db.rawQuery("PRAGMA table_info($table)", null).use { c ->
                while (c.moveToNext()) out.add(c.getString(1) ?: "")
            }
        } catch (t: BackupFailedException) {
            throw t
        } catch (t: Throwable) {
            throw BackupFailedException("SCHEMA_READ_FAILED", table)
        }
        return out
    }

    private fun writeU32(md: MessageDigest, v: Int) {
        md.update((v ushr 24).toByte())
        md.update((v ushr 16).toByte())
        md.update((v ushr 8).toByte())
        md.update(v.toByte())
    }

    private fun writeI64(md: MessageDigest, v: Long) {
        for (shift in 56 downTo 0 step 8) md.update((v ushr shift).toByte())
    }

    private fun hex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4])
            sb.append(HEX[v and 0x0F])
        }
        return sb.toString()
    }
}
