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

    @Before fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        dir = File(ctx.cacheDir, "backup_test_${System.nanoTime()}")
        dir.mkdirs()
    }

    @After fun tearDown() { dir.deleteRecursively() }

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
        val helper = InboxDatabase(ctx)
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
     * 测试一（WAL 未 checkpoint 时替换失败）：WAL 模式下写入后数据留在 -wal 中
     * （连接保持打开、未 checkpoint），注入原子替换失败后：
     * - 原库仍可打开；WAL 文件保留；WAL 里的数据仍在；
     * - 有效数据库内容（主库 + WAL 共同构成）与失败前一致。
     * 不能只查主库 SHA —— 主库此刻可能根本不含这条数据。
     */
    @Test fun `B17 WAL 未 checkpoint 时替换失败保留有效状态`() {
        val dbFile = File(dir, "wal_live.db")
        val raw = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        raw.rawQuery("PRAGMA journal_mode=WAL", null).use { it.moveToFirst() }
        raw.execSQL("CREATE TABLE t(id INTEGER PRIMARY KEY, v TEXT)")
        raw.execSQL("INSERT INTO t(v) VALUES('wal-data')")
        val walFile = File(dbFile.path + "-wal")
        assertTrue("WAL 文件应存在且非空（数据未 checkpoint）", walFile.exists() && walFile.length() > 0)
        // 同一连接能读到已提交数据（物理位置在 WAL 还是主库由 SQLite 决定）
        assertEquals("已提交数据可读", 1,
            raw.rawQuery("SELECT COUNT(*) FROM t WHERE v='wal-data'", null)
                .use { if (it.moveToFirst()) it.getInt(0) else -1 })
        val walBefore = walFile.length()

        // 一份真实存在的有效备份（内容不同，确认替换确实没发生）
        val backup = File(dir, "wal_backup_any.db")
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
        assertTrue("替换失败必须抛异常", thrown != null)
        assertTrue("${thrown?.message} 应为原子替换失败",
            thrown!!.message!!.contains("RESTORE_ATOMIC_RENAME_FAILED"))

        // 失败后：原库可打开、WAL 保留、WAL 里的数据仍在
        assertTrue("WAL 必须保留（不得提前删除）", walFile.exists())
        assertEquals("WAL 大小不变", walBefore, walFile.length())
        assertEquals("同一连接仍能读到 WAL 数据", 1,
            raw.rawQuery("SELECT COUNT(*) FROM t WHERE v='wal-data'", null)
                .use { if (it.moveToFirst()) it.getInt(0) else -1 })
        raw.close()
        // close 后重开（checkpoint 生效）：有效内容完整
        val reopened = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        assertEquals("重开后 WAL 数据完整", 1,
            reopened.rawQuery("SELECT COUNT(*) FROM t WHERE v='wal-data'", null)
                .use { if (it.moveToFirst()) it.getInt(0) else -1 })
        assertTrue("重开 integrity ok",
            reopened.rawQuery("PRAGMA integrity_check", null).use {
                it.moveToFirst() && "ok".equals(it.getString(0), ignoreCase = true) })
        reopened.close()
    }

    /**
     * 测试三（替换成功）：活库目录里存在 sidecar（-wal/-shm 标记文件）时恢复成功 ——
     * 旧 sidecar 属于被替换掉的旧库，替换后必须清理，重开时不得作用于新库；
     * 新库完整性 ok、版本与数据符合备份。
     *
     * JVM 上对打开的连接 rename 会 AccessDenied（Windows 文件锁），所以先干净关闭；
     * sidecar 用真实 SQLite 产生的 -wal/-shm 无法在无连接时保留（close 会 checkpoint 并
     * 删除），这里以标记文件验证"替换成功后 sidecar 清理"这一逻辑本身。
     */
    @Test fun `B18 替换成功后旧 sidecar 不作用于新库`() {
        val dbFile = File(dir, "wal_live2.db")
        val raw = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        raw.execSQL("CREATE TABLE t(id INTEGER PRIMARY KEY, v TEXT)")
        raw.execSQL("INSERT INTO t(v) VALUES('旧库数据')")
        raw.close()

        // 目录里留下 sidecar 标记文件（模拟活库带 sidecar 的替换场景）
        File(dbFile.path + "-wal").writeBytes(byteArrayOf(1, 2, 3))
        File(dbFile.path + "-shm").writeBytes(byteArrayOf(4, 5, 6))

        val backup = File(dir, "wal_backup.db")
        SQLiteDatabase.openOrCreateDatabase(backup, null).apply {
            execSQL("CREATE TABLE t(id INTEGER PRIMARY KEY, v TEXT)")
            execSQL("INSERT INTO t(v) VALUES('备份数据')")
            version = 16
            close()
        }
        MemoryBackup.restore(dbFile.absolutePath, backup.absolutePath)

        // 旧 sidecar 必须已被清理（属于旧库，不能带到新库）
        assertFalse("旧 -wal 应清理", File(dbFile.path + "-wal").exists())
        assertFalse("旧 -shm 应清理", File(dbFile.path + "-shm").exists())
        // 新库：数据是备份内容（不是旧库内容），integrity ok
        val reopened = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        assertEquals("新库数据应为备份内容", 1,
            reopened.rawQuery("SELECT COUNT(*) FROM t WHERE v='备份数据'", null)
                .use { if (it.moveToFirst()) it.getInt(0) else -1 })
        assertEquals("旧库数据不得混入", 0,
            reopened.rawQuery("SELECT COUNT(*) FROM t WHERE v='旧库数据'", null)
                .use { if (it.moveToFirst()) it.getInt(0) else -1 })
        assertEquals("版本应为备份的 16", 16, reopened.rawQuery("PRAGMA user_version", null)
            .use { if (it.moveToFirst()) it.getInt(0) else -1 })
        assertTrue("新库 integrity ok",
            reopened.rawQuery("PRAGMA integrity_check", null).use {
                it.moveToFirst() && "ok".equals(it.getString(0), ignoreCase = true) })
        reopened.close()
    }
}
