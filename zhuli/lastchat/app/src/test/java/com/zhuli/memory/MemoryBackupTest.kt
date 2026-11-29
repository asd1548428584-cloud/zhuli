package com.zhuli.memory

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.zhuli.core.InboxDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** B-13 组（精简）：备份闸门、零字节复制承诺与文件摘要。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.zhuli.testutil.PlainTestApp::class)
class MemoryBackupTest {

    private lateinit var ctx: Context
    private lateinit var dir: File
    private val helpers = mutableListOf<InboxDatabase>()

    @Before fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        DatabaseMaintenance.resetForTest()
        dir = File(ctx.cacheDir, "backup_test_${System.nanoTime()}")
        dir.mkdirs()
        // 连接互斥测试用真实库名，清理上次残留
        ctx.getDatabasePath("zhuli_inbox.db").delete()
    }

    @After fun tearDown() {
        helpers.forEach { runCatching { it.close() } }
        helpers.clear()
        DatabaseMaintenance.resetForTest()
        dir.deleteRecursively()
    }

    private fun openTrackedHelper(): InboxDatabase {
        val helper = InboxDatabase(ctx)
        helpers += helper
        return helper
    }

    private fun open(name: String): SQLiteDatabase {
        val f = File(dir, name)
        return SQLiteDatabase.openOrCreateDatabase(f, null)
    }

    @Test fun `B13a WAL 直接拒绝且零字节复制`() {
        val db = open("wal.db")
        db.rawQuery("PRAGMA journal_mode=WAL", null).use { it.moveToFirst() }
        db.execSQL("CREATE TABLE inbox(id INTEGER PRIMARY KEY, text TEXT)")
        db.beginTransaction()
        var thrown: MemoryBackup.BackupFailedException? = null
        try {
            MemoryBackup.ensureBefore(db, 17)
        } catch (t: MemoryBackup.BackupFailedException) {
            thrown = t
        } finally {
            db.endTransaction()
        }
        assertTrue("WAL 必须拒绝", thrown != null)
        assertTrue("${thrown!!.message} 应为 WAL_REJECTED", thrown.message!!.contains("WAL_REJECTED"))
        val backupDir = File(dir, "pre_migration")
        assertTrue("拒绝时不得留下备份文件", !backupDir.exists() || backupDir.listFiles().isNullOrEmpty())
        db.close()
    }

    @Test fun `B13b 备份成功后生成正式快照且源文件逐字节一致`() {
        val db = open("ok.db")
        db.execSQL("CREATE TABLE inbox(id INTEGER PRIMARY KEY, text TEXT)")
        db.execSQL("INSERT INTO inbox(text) VALUES('sample')")
        db.version = 17
        db.beginTransaction()
        val path = MemoryBackup.ensureBefore(db, 17)
        db.setTransactionSuccessful()
        db.endTransaction()
        val backup = File(path)
        assertTrue("备份文件应存在", backup.exists() && backup.length() > 0)
        assertEquals(MemoryBackup.fileSha256(db.path), MemoryBackup.fileSha256(path))
        db.close()
    }

    @Test fun `B13c 非事务内调用直接失败`() {
        val db = open("outside.db")
        db.execSQL("CREATE TABLE inbox(id INTEGER PRIMARY KEY)")
        var thrown: MemoryBackup.BackupFailedException? = null
        try {
            MemoryBackup.ensureBefore(db, 17)
        } catch (t: MemoryBackup.BackupFailedException) {
            thrown = t
        }
        assertTrue("${thrown?.message} 应为 NOT_IN_TRANSACTION", thrown?.message?.contains("NOT_IN_TRANSACTION") == true)
        db.close()
    }

    @Test fun `B13d prune 只保留最近三份`() {
        val d = File(dir, "pre_migration")
        d.mkdirs()
        repeat(5) { File(d, "v17_${it}.db").writeBytes(byteArrayOf(it.toByte())) }
        MemoryBackup.prune(d)
        assertEquals(3, d.listFiles()!!.size)
    }

    // ---------------------------------------------------------------- B1-4 备份恢复闭环

    /**
     * 升级失败 → 从备份恢复 → 重新升级成功的完整闭环。
     *
     * 覆盖任务书第六部分：升级前备份存在、升级失败后恢复、恢复后版本与结构一致、
     * 恢复后重新升级且记忆查询正常。备份必须救得回"迁移失败"的库。
     */
    @Test fun `B14a 升级失败后从备份恢复再重新升级成功`() {
        val dbFile = ctx.getDatabasePath("zhuli_inbox.db")
        dbFile.parentFile?.mkdirs()
        if (dbFile.exists()) dbFile.delete()
        val raw = ctx.openOrCreateDatabase(dbFile.absolutePath, Context.MODE_PRIVATE, null)
        for (sql in V16_SCHEMA) raw.execSQL(sql)
        raw.execSQL("INSERT INTO inbox(id,source,package_name,title,text) VALUES(1,'chat','com.tencent.mm','聊天','文三路 100 号')")
        raw.execSQL(
            "INSERT INTO zhuli_fact(id,subject,predicate,value,status,created_at,updated_at) " +
                "VALUES(1,'我','住址','文三路 100 号','ACTIVE',1,1)",
        )
        raw.version = 16
        raw.close()

        // 1) 升级失败（建表后注入故障）——备份应已生成
        MemoryMigrator.MigrationFaultInjection.afterStructure = true
        var openError: Throwable? = null
        var openHelper: InboxDatabase? = null
        try {
            openHelper = InboxDatabase(ctx)
            openHelper.readableDatabase
        } catch (t: Throwable) {
            openError = t
        }
        assertTrue("故障应冒泡", openError != null)
        openHelper?.close()   // 释放文件锁，restore 才能原子替换
        MemoryMigrator.MigrationFaultInjection.reset()

        // 2) 从备份恢复
        val backup = MemoryBackup.snapshotPath(16)
        assertTrue("升级前备份应存在", File(backup).isFile)
        MemoryBackup.restore(dbFile.absolutePath, backup)

        // 3) 恢复后版本与结构一致
        val restored = ctx.openOrCreateDatabase(dbFile.absolutePath, Context.MODE_PRIVATE, null)
        assertEquals("恢复后版本应为 16", 16, restored.rawQuery("PRAGMA user_version", null)
            .use { if (it.moveToFirst()) it.getInt(0) else -1 })
        assertEquals("恢复后旧事实完好", 1,
            restored.rawQuery("SELECT COUNT(*) FROM zhuli_fact", null)
                .use { if (it.moveToFirst()) it.getInt(0) else -1 })
        assertFalse("恢复后不得带半迁移新表", MemorySchema.tableExists(restored, T_MEM_ITEM))
        restored.close()

        // 4) 恢复后重新升级成功，记忆可查询
        val helper = openTrackedHelper()
        helper.readableDatabase   // 先开库触发迁移，再读账本
        val report = InboxDatabase.lastMigrationReport
        assertNotNull("重新升级应成功", report)
        assertEquals("failed=0", 0, report!!.failed)
        val db = helper.readableDatabase
        assertEquals("版本应为 18", 18, db.rawQuery("PRAGMA user_version", null)
            .use { if (it.moveToFirst()) it.getInt(0) else -1 })
        val hits = MemoryStore(db).searchItems("文三", 2_000_000L)  // bigram 检索用两字词
        assertEquals("恢复后记忆可查询", 1, hits.size)
        db.close()
        dbFile.delete()
    }

    /**
     * 恢复不得覆盖有效数据库却恢复失败：备份损坏时 restore 必须抛异常，
     * 且**不能**把当前库写坏（先复制后校验，SHA 不符即抛，库文件未被截断）。
     */
    @Test fun `B14b 备份损坏时恢复失败且不动当前库`() {
        val dbFile = File(dir, "live.db")
        val raw = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        raw.execSQL("CREATE TABLE inbox(id INTEGER PRIMARY KEY, text TEXT)")
        raw.execSQL("INSERT INTO inbox(text) VALUES('有效数据')")
        raw.version = 16
        raw.close()

        val corrupt = File(dir, "corrupt.db")
        corrupt.writeBytes(byteArrayOf(1, 2, 3))
        val beforeSha = MemoryBackup.fileSha256(dbFile.absolutePath)
        var thrown: MemoryBackup.BackupFailedException? = null
        try {
            MemoryBackup.restore(dbFile.absolutePath, corrupt.absolutePath)
        } catch (t: MemoryBackup.BackupFailedException) {
            thrown = t
        }
        assertTrue("损坏备份必须拒绝恢复", thrown != null)
        assertTrue("${thrown?.message} 应为完整性校验失败",
            thrown!!.message!!.contains("BACKUP_INTEGRITY_FAILED"))

        val check = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        assertEquals("当前库不得被写坏", 1,
            check.rawQuery("SELECT COUNT(*) FROM inbox", null).use { if (it.moveToFirst()) it.getInt(0) else -1 })
        check.close()
        assertEquals("原库 SHA-256 必须不变", beforeSha, MemoryBackup.fileSha256(dbFile.absolutePath))
    }

    /**
     * 原子替换失败（注入）：原库内容与 SHA-256 一字不变，且恢复失败后原库
     * 仍能正常打开、查询、继续写入 —— "恢复失败保留活库"的完整闭环。
     */
    @Test fun `B15 原子替换失败时原库不变且仍可写`() {
        val dbFile = File(dir, "live.db")
        val raw = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        raw.execSQL("CREATE TABLE inbox(id INTEGER PRIMARY KEY, text TEXT)")
        raw.execSQL("INSERT INTO inbox(text) VALUES('活库数据')")
        raw.version = 16
        raw.close()   // 调用契约：先关闭所有连接

        // 一份**有效**的备份（内容不同，用于确认替换确实没发生）
        val backup = File(dir, "good_backup.db")
        SQLiteDatabase.openOrCreateDatabase(backup, null).apply {
            execSQL("CREATE TABLE inbox(id INTEGER PRIMARY KEY, text TEXT)")
            execSQL("INSERT INTO inbox(text) VALUES('备份数据')")
            version = 16
            close()
        }
        val backupSha = MemoryBackup.fileSha256(backup.absolutePath)
        val liveBefore = MemoryBackup.fileSha256(dbFile.absolutePath)

        MemoryBackup.RestoreFaultInjection.renameFailure = true
        var thrown: MemoryBackup.BackupFailedException? = null
        try {
            MemoryBackup.restore(dbFile.absolutePath, backup.absolutePath)
        } catch (t: MemoryBackup.BackupFailedException) {
            thrown = t
        }
        MemoryBackup.RestoreFaultInjection.reset()
        assertTrue("rename 失败必须抛异常", thrown != null)
        assertTrue("${thrown?.message} 应为原子替换失败",
            thrown!!.message!!.contains("RESTORE_ATOMIC_RENAME_FAILED"))
        assertFalse("不得留下恢复临时文件", File(dbFile.absolutePath + ".restore-tmp").exists())

        // 原库一字不变
        assertEquals("活库数据保留", 1,
            SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
                db.rawQuery("SELECT COUNT(*) FROM inbox WHERE text='活库数据'", null)
                    .use { if (it.moveToFirst()) it.getInt(0) else -1 }
            })
        assertEquals("原库 SHA-256 不变", liveBefore, MemoryBackup.fileSha256(dbFile.absolutePath))

        // 恢复失败后原库仍可继续写入
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
            db.execSQL("INSERT INTO inbox(text) VALUES('失败后新写入')")
            assertEquals(2, db.rawQuery("SELECT COUNT(*) FROM inbox", null)
                .use { if (it.moveToFirst()) it.getInt(0) else -1 })
            db.close()
        }
    }

    /**
     * 连接关闭与文件锁处理：库被打开占用时调用方必须先 close；close 后恢复成功，
     * 恢复后重新打开版本与数据正常（B14a 已覆盖恢复成功路径，这里盯"close 后恢复"）。
     */
    @Test fun `B16 关闭所有连接后恢复成功重开数据正常`() {
        val dbFile = File(dir, "live16.db")
        val raw = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        raw.execSQL("CREATE TABLE inbox(id INTEGER PRIMARY KEY, text TEXT)")
        raw.execSQL("INSERT INTO inbox(text) VALUES('甲')")
        raw.version = 16
        raw.close()

        val backup = File(dir, "backup16.db")
        SQLiteDatabase.openOrCreateDatabase(backup, null).apply {
            execSQL("CREATE TABLE inbox(id INTEGER PRIMARY KEY, text TEXT)")
            execSQL("INSERT INTO inbox(text) VALUES('乙')")
            version = 16
            close()
        }
        MemoryBackup.restore(dbFile.absolutePath, backup.absolutePath)

        val reopened = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        assertEquals("恢复后版本应为 16", 16, reopened.rawQuery("PRAGMA user_version", null)
            .use { if (it.moveToFirst()) it.getInt(0) else -1 })
        assertEquals("恢复后数据应为备份内容", 1,
            reopened.rawQuery("SELECT COUNT(*) FROM inbox WHERE text='乙'", null)
                .use { if (it.moveToFirst()) it.getInt(0) else -1 })
        reopened.close()
    }

    /**
     * 测试一（WAL 存在时恢复拒绝）：WAL 模式下写入后数据留在 -wal 中
     * （连接保持打开、未 checkpoint），restore 必须**拒绝执行**（SIDECAR_PRESENT_UNSAFE），
     * 不得删除 WAL、不得替换。验证：原库可打开、WAL 文件保留、WAL 里的数据仍在。
     */
    @Test fun `B17 WAL 存在时恢复拒绝且 WAL 与数据保留`() {
        val dbFile = File(dir, "wal_live.db")
        val raw = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        raw.rawQuery("PRAGMA journal_mode=WAL", null).use { it.moveToFirst() }
        raw.execSQL("CREATE TABLE t(id INTEGER PRIMARY KEY, v TEXT)")
        raw.execSQL("INSERT INTO t(v) VALUES('wal-data')")
        val walFile = File(dbFile.path + "-wal")
        assertTrue("WAL 文件应存在且非空", walFile.exists() && walFile.length() > 0)
        val walBefore = walFile.length()

        val backup = File(dir, "wal_backup_any.db")
        SQLiteDatabase.openOrCreateDatabase(backup, null).apply {
            execSQL("CREATE TABLE t(id INTEGER PRIMARY KEY, v TEXT)")
            execSQL("INSERT INTO t(v) VALUES('备份数据')")
            version = 16
            close()
        }
        var thrown: MemoryBackup.BackupFailedException? = null
        try {
            MemoryBackup.restore(dbFile.absolutePath, backup.absolutePath)
        } catch (t: MemoryBackup.BackupFailedException) {
            thrown = t
        }
        assertTrue("WAL 存在必须拒绝恢复", thrown != null)
        assertTrue("${thrown?.message} 应为 SIDECAR_PRESENT_UNSAFE",
            thrown!!.message!!.contains("SIDECAR_PRESENT_UNSAFE"))

        // 拒绝后：WAL 保留、数据仍在（同一连接）
        assertTrue("WAL 必须保留（不得删除）", walFile.exists())
        assertEquals("WAL 大小不变", walBefore, walFile.length())
        assertEquals("WAL 数据仍可读", 1,
            raw.rawQuery("SELECT COUNT(*) FROM t WHERE v='wal-data'", null)
                .use { if (it.moveToFirst()) it.getInt(0) else -1 })
        raw.close()
        // 拒绝后重开：数据完整、integrity ok
        val reopened = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        assertEquals("重开后数据完整", 1,
            reopened.rawQuery("SELECT COUNT(*) FROM t WHERE v='wal-data'", null)
                .use { if (it.moveToFirst()) it.getInt(0) else -1 })
        assertTrue("重开 integrity ok",
            reopened.rawQuery("PRAGMA integrity_check", null).use {
                it.moveToFirst() && "ok".equals(it.getString(0), ignoreCase = true) })
        reopened.close()
    }

    /**
     * 测试三（journal sidecar 存在时恢复拒绝）：-journal 存在即拒绝（任何 sidecar
     * 都无法证明安全）。注：真实 hot journal（上次崩溃留下）无法在测试环境安全构造，
     * 该场景未覆盖，如实报告 —— 但它与 WAL 走同一条拒绝分支。
     */
    @Test fun `B18 journal sidecar 存在时恢复拒绝`() {
        val dbFile = File(dir, "journal_live.db")
        val raw = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        raw.execSQL("CREATE TABLE t(id INTEGER PRIMARY KEY, v TEXT)")
        raw.execSQL("INSERT INTO t(v) VALUES('活库数据')")
        raw.close()
        // 非空 journal 标记文件（真实 hot journal 无法在测试环境安全构造）
        File(dbFile.path + "-journal").writeBytes(byteArrayOf(1, 2, 3, 4, 5))

        val backup = File(dir, "journal_backup.db")
        SQLiteDatabase.openOrCreateDatabase(backup, null).apply {
            execSQL("CREATE TABLE t(id INTEGER PRIMARY KEY, v TEXT)")
            execSQL("INSERT INTO t(v) VALUES('备份数据')")
            version = 16
            close()
        }
        var thrown: MemoryBackup.BackupFailedException? = null
        try {
            MemoryBackup.restore(dbFile.absolutePath, backup.absolutePath)
        } catch (t: MemoryBackup.BackupFailedException) {
            thrown = t
        }
        assertTrue("journal 存在必须拒绝恢复", thrown != null)
        assertTrue("${thrown?.message} 应为 SIDECAR_PRESENT_UNSAFE",
            thrown!!.message!!.contains("SIDECAR_PRESENT_UNSAFE"))
        assertTrue("journal 文件必须保留", File(dbFile.path + "-journal").exists())
        val reopened = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        assertEquals("原库数据保留", 1,
            reopened.rawQuery("SELECT COUNT(*) FROM t WHERE v='活库数据'", null)
                .use { if (it.moveToFirst()) it.getInt(0) else -1 })
        assertTrue("重开 integrity ok",
            reopened.rawQuery("PRAGMA integrity_check", null).use {
                it.moveToFirst() && "ok".equals(it.getString(0), ignoreCase = true) })
        reopened.close()
    }

    /**
     * 原子替换失败（无 sidecar）：干净库（无 sidecar）注入 rename 失败后原库
     * 可读、可写、可重开 —— 保留"替换失败保留活库"覆盖。
     */
    @Test fun `B19 无 sidecar 时原子替换失败原库可写`() {
        val dbFile = File(dir, "clean_live.db")
        val raw = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        raw.execSQL("CREATE TABLE t(id INTEGER PRIMARY KEY, v TEXT)")
        raw.execSQL("INSERT INTO t(v) VALUES('活库数据')")
        raw.version = 16
        raw.close()   // 干净关闭：无 sidecar
        assertFalse("干净关闭不应有 sidecar", File(dbFile.path + "-wal").exists())

        val backup = File(dir, "clean_backup.db")
        SQLiteDatabase.openOrCreateDatabase(backup, null).apply {
            execSQL("CREATE TABLE t(id INTEGER PRIMARY KEY, v TEXT)")
            execSQL("INSERT INTO t(v) VALUES('备份数据')")
            version = 16
            close()
        }
        MemoryBackup.RestoreFaultInjection.renameFailure = true
        var thrown: MemoryBackup.BackupFailedException? = null
        try {
            MemoryBackup.restore(dbFile.absolutePath, backup.absolutePath)
        } catch (t: MemoryBackup.BackupFailedException) {
            thrown = t
        }
        MemoryBackup.RestoreFaultInjection.reset()
        assertTrue("rename 失败必须抛异常", thrown != null)
        assertTrue("${thrown?.message} 应为原子替换失败",
            thrown!!.message!!.contains("RESTORE_ATOMIC_RENAME_FAILED"))

        val reopened = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        assertEquals("原库数据保留", 1,
            reopened.rawQuery("SELECT COUNT(*) FROM t WHERE v='活库数据'", null)
                .use { if (it.moveToFirst()) it.getInt(0) else -1 })
        reopened.execSQL("INSERT INTO t(v) VALUES('失败后新写入')")
        assertEquals(2, reopened.rawQuery("SELECT COUNT(*) FROM t", null)
            .use { if (it.moveToFirst()) it.getInt(0) else -1 })
        assertTrue("重开 integrity ok",
            reopened.rawQuery("PRAGMA integrity_check", null).use {
                it.moveToFirst() && "ok".equals(it.getString(0), ignoreCase = true) })
        reopened.close()
    }

    // ---------------------------------------------------------------- B1-4 连接互斥

    /**
     * B20：真实读连接打开（经 InboxDatabase helper 注册）时恢复必须拒绝（等待超时
     * MAINTENANCE_BUSY），不得替换；helper close 后恢复成功。只读打开成功 + integrity_check
     * 通过**不能**证明连接已关闭 —— 这里用真实 SQLite 连接验证互斥。
     */
    @Test fun `B20 读连接打开时恢复拒绝 关闭后成功`() {
        val dbFile = ctx.getDatabasePath("zhuli_inbox.db")
        dbFile.parentFile?.mkdirs()
        // 播种 v16 样本（避免依赖残留库状态触发 onUpgrade 缺表路径）
        val raw0 = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        for (sql in V16_SCHEMA) raw0.execSQL(sql)
        raw0.execSQL("CREATE TABLE t(id INTEGER PRIMARY KEY, v TEXT)")
        raw0.execSQL("INSERT INTO t(v) VALUES('活库数据')")
        raw0.version = 16
        raw0.close()
        for (s in arrayOf("-journal", "-wal", "-shm")) runCatching { File(dbFile.path + s).delete() }

        val backup = File(dir, "conn_backup.db")
        SQLiteDatabase.openOrCreateDatabase(backup, null).apply {
            execSQL("CREATE TABLE t(id INTEGER PRIMARY KEY, v TEXT)")
            execSQL("INSERT INTO t(v) VALUES('备份数据')")
            version = 16
            close()
        }

        // 真实读连接打开（注册进连接计数）
        val helper = InboxDatabase(ctx)
        helper.readableDatabase
        assertEquals("连接计数应为 1", 1, DatabaseMaintenance.openConnectionCount())

        var thrown: MemoryBackup.BackupFailedException? = null
        try {
            MemoryBackup.restore(dbFile.absolutePath, backup.absolutePath, waitMs = 400)
        } catch (t: MemoryBackup.BackupFailedException) {
            thrown = t
        }
        assertTrue("读连接打开必须拒绝恢复", thrown != null)
        assertTrue("${thrown?.message} 应为 MAINTENANCE_BUSY",
            thrown!!.message!!.contains("MAINTENANCE_BUSY"))
        assertEquals("活库数据保留", 1,
            SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
                db.rawQuery("SELECT COUNT(*) FROM t WHERE v='活库数据'", null)
                    .use { if (it.moveToFirst()) it.getInt(0) else -1 }
            })

        // 关闭已有连接 → 恢复成功
        helper.close()
        assertEquals("连接计数应为 0", 0, DatabaseMaintenance.openConnectionCount())
        MemoryBackup.restore(dbFile.absolutePath, backup.absolutePath, waitMs = 1000)
        val reopened = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        assertEquals("恢复后数据应为备份内容", 1,
            reopened.rawQuery("SELECT COUNT(*) FROM t WHERE v='备份数据'", null)
                .use { if (it.moveToFirst()) it.getInt(0) else -1 })
        assertEquals("活库数据不得混入", 0,
            reopened.rawQuery("SELECT COUNT(*) FROM t WHERE v='活库数据'", null)
                .use { if (it.moveToFirst()) it.getInt(0) else -1 })
        assertTrue("恢复后 integrity ok",
            reopened.rawQuery("PRAGMA integrity_check", null).use {
                it.moveToFirst() && "ok".equals(it.getString(0), ignoreCase = true) })
        reopened.close()
    }

    /**
     * B21：真实写连接打开时恢复同样拒绝（写连接持有文件句柄更深，替换分裂风险更高）。
     */
    @Test fun `B21 写连接打开时恢复拒绝`() {
        val dbFile = ctx.getDatabasePath("zhuli_inbox.db")
        dbFile.parentFile?.mkdirs()
        // 播种 v16 样本（同上，避免 onUpgrade 缺表路径）
        val raw0 = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        for (sql in V16_SCHEMA) raw0.execSQL(sql)
        raw0.execSQL("CREATE TABLE t(id INTEGER PRIMARY KEY, v TEXT)")
        raw0.execSQL("INSERT INTO t(v) VALUES('活库数据')")
        raw0.version = 16
        raw0.close()
        for (s in arrayOf("-journal", "-wal", "-shm")) runCatching { File(dbFile.path + s).delete() }

        val backup = File(dir, "conn2_backup.db")
        SQLiteDatabase.openOrCreateDatabase(backup, null).apply {
            execSQL("CREATE TABLE t(id INTEGER PRIMARY KEY, v TEXT)")
            execSQL("INSERT INTO t(v) VALUES('备份数据')")
            version = 16
            close()
        }

        val helper = InboxDatabase(ctx)
        helper.writableDatabase   // 真实写连接
        assertEquals(1, DatabaseMaintenance.openConnectionCount())

        var thrown: MemoryBackup.BackupFailedException? = null
        try {
            MemoryBackup.restore(dbFile.absolutePath, backup.absolutePath, waitMs = 400)
        } catch (t: MemoryBackup.BackupFailedException) {
            thrown = t
        }
        assertTrue("写连接打开必须拒绝恢复", thrown != null)
        assertTrue("${thrown?.message} 应为 MAINTENANCE_BUSY",
            thrown!!.message!!.contains("MAINTENANCE_BUSY"))
        helper.close()
    }

    /**
     * B22：维护期间（restore 已取得维护权）尝试创建新连接必须被阻止 ——
     * 不是 mock：直接持有维护权后走 InboxDatabase 的真实连接入口。
     */
    @Test fun `B22 维护期间新连接创建被阻止`() {
        DatabaseMaintenance.resetForTest()
        assertTrue(DatabaseMaintenance.acquireMaintenance(1000))
        try {
            var thrown: DatabaseMaintenance.MaintenanceActiveException? = null
            try {
                InboxDatabase(ctx).readableDatabase
            } catch (t: DatabaseMaintenance.MaintenanceActiveException) {
                thrown = t
            }
            assertNotNull("维护期间新连接必须被阻止", thrown)
            assertEquals(0, DatabaseMaintenance.openConnectionCount())
        } finally {
            DatabaseMaintenance.releaseMaintenance()
        }
        // 释放后可正常创建连接
        val helper = InboxDatabase(ctx)
        helper.readableDatabase
        assertEquals(1, DatabaseMaintenance.openConnectionCount())
        helper.close()
        assertEquals(0, DatabaseMaintenance.openConnectionCount())
    }
}
