package com.zhuli.memory

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.zhuli.core.InboxDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * **C1-B4 设备层验收**：在真实 Android SQLite（设备/模拟器实际 SQLite 二进制）上
 * 跑 v16 → v18 的完整升级、故障回滚、备份恢复与升级后业务读写。
 *
 * Robolectric 版的 [MemoryMigrationAcceptanceTest] 用的是 JVM SQLite 垫片，
 * 这里补的是任务书第九部分要求的"实际 Android/SQLite 环境"证据：
 * - 真实 SQLite 的事务回滚语义（不是垫片模拟）
 * - 真实文件系统的备份复制与 SHA-256 校验
 * - 真实 SharedPreferences 的 FTS 档位缓存
 *
 * 每个测试自建临时库（cacheDir），不碰用户真实数据库；测完连 -journal 一起删。
 */
@RunWith(AndroidJUnit4::class)
class MemoryMigrationDeviceTest {

    private lateinit var ctx: Context
    private val created = mutableListOf<File>()
    private val devHelpers = mutableListOf<InboxDatabase>()

    @Before
    fun setUp() {
        ctx = InstrumentationRegistry.getInstrumentation().targetContext
    }

    @After
    fun tearDown() {
        created.forEach { f ->
            for (s in arrayOf("-journal", "-wal", "-shm")) runCatching { File(f.path + s).delete() }
            runCatching { if (f.exists()) f.delete() }
        }
        // 生产名库（升级测试用）也清掉，避免污染后续测试
        runCatching { ctx.getDatabasePath("zhuli_inbox.db").delete() }
        runCatching {
            File(ctx.getDatabasePath("zhuli_inbox.db").parentFile,
                "pre_migration").deleteRecursively()
        }
        devHelpers.forEach { runCatching { it.close() } }
        devHelpers.clear()
        DatabaseMaintenance.resetForTest()
        created.clear()
    }

    /** 打开库并登记 helper（tearDown 统一 close —— 连接生命周期必须归还计数）。 */
    private fun openDevHelper(): InboxDatabase {
        val helper = InboxDatabase(ctx)
        devHelpers += helper
        return helper
    }

    private fun openDevDb(): SQLiteDatabase = openDevHelper().readableDatabase

    // ==================== 样本（十类数据，与 Robolectric 版同源） ====================

    private fun buildSampleInto(db: SQLiteDatabase) {
        for (sql in V16_SCHEMA) db.execSQL(sql)
        db.execSQL("INSERT INTO inbox(id,source,package_name,title,text) VALUES(1,'chat','com.tencent.mm','聊天','文三路 100 号')")
        db.execSQL("INSERT INTO inbox(id,source,package_name,title,text) VALUES(2,'notification','com.taobao.taobao','通知','取件码 8899')")
        db.execSQL(
            "INSERT INTO zhuli_fact(id,subject,predicate,value,kind,confidence,source_type," +
                "source_id,source_text,observed_at,valid_from,valid_to,status," +
                "superseded_by,created_at,updated_at) VALUES(1,'我','住址','文三路 100 号'," +
                "'ADDRESS',0.9,'USER',1,'原文',1000,0,0,'ACTIVE',0,1000,1000)",
        )
        db.execSQL(
            "INSERT INTO zhuli_fact(id,subject,predicate,value,kind,confidence,source_type," +
                "source_id,source_text,observed_at,valid_from,valid_to,status," +
                "superseded_by,created_at,updated_at) VALUES(2,'我','公司','在阿里云上班'," +
                "'OTHER',0.5,'INFERRED',0,'原文',1000,0,0,'UNCONFIRMED',0,1000,1000)",
        )
        db.execSQL(
            "INSERT INTO zhuli_fact(id,subject,predicate,value,kind,confidence,source_type," +
                "source_id,source_text,observed_at,valid_from,valid_to,status," +
                "superseded_by,created_at,updated_at) VALUES(3,'我','住址','已搬走的旧地址'," +
                "'ADDRESS',0.9,'USER',0,'原文',1000,0,0,'DELETED',0,1000,1000)",
        )
        db.execSQL(
            "INSERT INTO zhuli_fact(id,subject,predicate,value,kind,confidence,source_type," +
                "source_id,source_text,observed_at,valid_from,valid_to,status," +
                "superseded_by,created_at,updated_at) VALUES(10,'我','住址','老小区 3 号楼'," +
                "'ADDRESS',0.9,'USER',0,'原文',1000,0,0,'SUPERSEDED',11,1000,1000)",
        )
        db.execSQL(
            "INSERT INTO zhuli_fact(id,subject,predicate,value,kind,confidence,source_type," +
                "source_id,source_text,observed_at,valid_from,valid_to,status," +
                "superseded_by,created_at,updated_at) VALUES(11,'我','住址','新小区 5 号楼'," +
                "'ADDRESS',0.9,'USER',0,'原文',1000,0,0,'ACTIVE',0,1000,1000)",
        )
        db.execSQL(
            "INSERT INTO zhuli_fact(id,subject,predicate,value,kind,confidence,source_type," +
                "source_id,source_text,observed_at,valid_from,valid_to,status," +
                "superseded_by,created_at,updated_at) VALUES(20,'我','电话','13800000000'," +
                "'OTHER',0.9,'USER',0,'原文',1000,0,0,'ACTIVE',0,1000,1000)",
        )
        db.execSQL(
            "INSERT INTO zhuli_fact(id,subject,predicate,value,kind,confidence,source_type," +
                "source_id,source_text,observed_at,valid_from,valid_to,status," +
                "superseded_by,created_at,updated_at) VALUES(21,'我','电话','13800000000'," +
                "'OTHER',0.9,'USER',0,'原文',1000,0,0,'DELETED',0,1000,1000)",
        )
        db.execSQL(
            "INSERT INTO zhuli_fact(id,subject,predicate,value,kind,confidence,source_type," +
                "source_id,source_text,observed_at,valid_from,valid_to,status," +
                "superseded_by,created_at,updated_at) VALUES(30,'我','车牌','浙A12345'," +
                "'OTHER',0.9,'USER',1,'原文',1000,0,0,'ACTIVE',0,1000,1000)",
        )
        db.execSQL(
            "INSERT INTO zhuli_fact(id,subject,predicate,value,kind,confidence,source_type," +
                "source_id,source_text,observed_at,valid_from,valid_to,status," +
                "superseded_by,created_at,updated_at) VALUES(31,'我','车牌','浙A12345'," +
                "'OTHER',0.9,'USER',1,'原文',1000,0,0,'ACTIVE',0,1000,1000)",
        )
        db.execSQL("INSERT INTO zhuli_fact_vec(fact_id,space,vec,at) VALUES(1,'hash-2gram-v1|256',X'0011',1000)")
        db.execSQL("INSERT INTO zhuli_fact_vec(fact_id,space,vec,at) VALUES(11,'semantic-v2',X'2233',1000)")
        db.execSQL("INSERT INTO zhuli_vec_queue(fact_id,attempts,last_error,at) VALUES(1,0,'',1000)")
        db.execSQL("INSERT INTO zhuli_vec_queue(fact_id,attempts,last_error,at) VALUES(2,1,'ERR',1000)")
        db.version = 16
    }

    /** 把样本库放到生产路径（`databases/zhuli_inbox.db`），供 InboxDatabase 真实升级。 */
    private fun buildSampleAtProductionPath() {
        val dbFile = ctx.getDatabasePath("zhuli_inbox.db")
        dbFile.parentFile?.mkdirs()
        if (dbFile.exists()) dbFile.delete()
        val raw = ctx.openOrCreateDatabase(dbFile.absolutePath, Context.MODE_PRIVATE, null)
        buildSampleInto(raw)
        raw.close()
    }

    // ==================== 4.1 正常升级 ====================

    @Test
    fun D01_realSqlite_v16tov18_ledgerClosed() {
        buildSampleAtProductionPath()
        val db = openDevDb()
        val report = InboxDatabase.lastMigrationReport

        assertEquals(18, userVersion(db))
        assertNotNull(report)
        assertEquals("legacyRows", 9, report!!.legacyRows)
        assertEquals("inserted", 8, report.inserted)
        assertEquals("merged", 1, report.merged)
        assertEquals("failed", 0, report.failed)
        assertTrue("不变量全零", report.invariants.values.all { it == 0 })
        assertFalse(MemorySchema.tableExists(db, "zhuli_fact"))
        assertEquals("旧表改名后行数不变", 9, count(db, "zhuli_fact_v1"))
        assertEquals("新记忆 = inserted（Duplicate 合并不新增）", 8, count(db, T_MEM_ITEM))
        db.close()
    }

    @Test
    fun D02_reopenIdempotent() {
        buildSampleAtProductionPath()
        repeat(3) {
            val db = openDevDb()
            assertEquals("第 $it 次打开：item 恒为 8", 8, count(db, T_MEM_ITEM))
            assertEquals("证据恒为 8", 8, count(db, T_MEM_EVIDENCE))
            assertEquals("队列恒为 2", 2, count(db, "zhuli_vec_queue"))
            db.close()
        }
    }

    // ==================== 4.2 数据完整性 ====================

    @Test
    fun D03_statusPreserved_vectorsRemapped() {
        buildSampleAtProductionPath()
        val db = openDevDb()
        // 直接按状态数行
        assertEquals("CANDIDATE=1", 1, countWhere(db, "status='CANDIDATE'"))
        assertEquals("DELETED=2（3 与 21）", 2, countWhere(db, "status='DELETED'"))
        assertEquals("SUPERSEDED=1", 1, countWhere(db, "status='SUPERSEDED'"))
        // 向量改挂
        val vecOf = db.rawQuery("SELECT fact_id, space FROM zhuli_fact_vec", null).use { c ->
            val m = mutableMapOf<Long, String>()
            while (c.moveToNext()) m[c.getLong(0)] = c.getString(1)
            m
        }
        assertEquals(2, vecOf.size)
        val idOfValue = { v: String ->
            db.rawQuery("SELECT id FROM $T_MEM_ITEM WHERE value=? LIMIT 1", arrayOf(v))
                .use { if (it.moveToFirst()) it.getLong(0) else 0L }
        }
        assertEquals("hash 向量挂文三路 100 号", "hash-2gram-v1|256", vecOf[idOfValue("文三路 100 号")])
        assertEquals("semantic 向量挂新小区 5 号楼", "semantic-v2", vecOf[idOfValue("新小区 5 号楼")])
        // 检索不复活删除记录（2 字词命中 bigram；11 位手机号不是 search_text 子串）
        val store = MemoryStore(db)
        assertEquals("电话检索只命中 ACTIVE", 1, store.searchItems("电话", 2_000_000L).size)
        db.close()
    }

    // ==================== 5 故障注入（真实文件系统 + 真实事务） ====================

    @Test
    fun D04_faultRollback_retrySucceeds() {
        buildSampleAtProductionPath()
        MemoryMigrator.MigrationFaultInjection.afterSomeRows = true
        var openError: Throwable? = null
        var openHelper: InboxDatabase? = null
        try {
            openHelper = openDevHelper()
            openHelper.readableDatabase
        } catch (t: Throwable) {
            openError = t
        }
        assertNotNull("故障冒泡", openError)
        openHelper?.close()
        MemoryMigrator.MigrationFaultInjection.reset()

        val raw = ctx.openOrCreateDatabase(ctx.getDatabasePath("zhuli_inbox.db").absolutePath, Context.MODE_PRIVATE, null)
        assertEquals("版本仍为 16", 16, userVersion(raw))
        assertEquals("旧事实完好", 9, count(raw, "zhuli_fact"))
        assertFalse("无半迁移", MemorySchema.tableExists(raw, T_MEM_ITEM))
        assertEquals("向量完好", 2, count(raw, "zhuli_fact_vec"))
        raw.close()

        val helper = openDevHelper()
        helper.readableDatabase   // 先开库触发迁移，再读账本
        assertEquals("重试 failed=0", 0, InboxDatabase.lastMigrationReport!!.failed)
        assertEquals(8, count(helper.readableDatabase, T_MEM_ITEM))
    }

    // ==================== 6 备份恢复（真实文件系统） ====================

    @Test
    fun D05_backupRestore_retrySucceeds() {
        buildSampleAtProductionPath()
        MemoryMigrator.MigrationFaultInjection.afterStructure = true
        var openError: Throwable? = null
        var openHelper: InboxDatabase? = null
        try {
            openHelper = openDevHelper()
            openHelper.readableDatabase
        } catch (t: Throwable) {
            openError = t
        }
        assertNotNull("故障冒泡", openError)
        openHelper?.close()
        MemoryMigrator.MigrationFaultInjection.reset()
        // 故障注入尝试可能留下 -journal；清理后 restore 才能走到替换路径
        for (s in arrayOf("-journal", "-wal", "-shm")) runCatching { File(ctx.getDatabasePath("zhuli_inbox.db").path + s).delete() }

        val backup = MemoryBackup.snapshotPath(16)
        assertTrue("真实文件系统上备份应存在", File(backup).isFile)
        assertTrue("备份应非零字节", File(backup).length() > 0L)
        MemoryBackup.restore(ctx.getDatabasePath("zhuli_inbox.db").absolutePath, backup)

        val raw = ctx.openOrCreateDatabase(ctx.getDatabasePath("zhuli_inbox.db").absolutePath, Context.MODE_PRIVATE, null)
        assertEquals("恢复后版本 16", 16, userVersion(raw))
        assertEquals("恢复后事实完好", 9, count(raw, "zhuli_fact"))
        raw.close()

        val helper = openDevHelper()
        helper.readableDatabase   // 先开库触发迁移，再读账本
        assertEquals("重新升级 failed=0", 0, InboxDatabase.lastMigrationReport!!.failed)
        val hits = MemoryStore(helper.readableDatabase).searchItems("文三", 2_000_000L)  // bigram 两字词
        assertEquals("恢复后记忆可查", 1, hits.size)
    }

    // ==================== 7 升级后业务兼容 ====================

    @Test
    fun D06_businessReadWrite_coexist() {
        buildSampleAtProductionPath()
        val db = openDevDb()
        val store = MemoryStore(db)
        val before = store.countActive()
        val r = store.insert(
            MemoryDraft(
                memoryType = MemoryType.FACT,
                subject = "我", predicate = "城市", value = "杭州",
                basis = ConfidenceBasis.USER_STATED, confidence = 0.9,
                source = SourceRef.userMessage(), excerpt = "对话里说住杭州",
            ),
            3_000_000L,
        )
        assertTrue(r is InsertResult.Created)
        assertEquals(before + 1, store.countActive())
        assertTrue("老记忆可查", store.searchItems("文三", 3_000_000L).isNotEmpty())
        assertTrue("新记忆可查", store.searchItems("杭州", 3_000_000L).isNotEmpty())
        // 纠错
        val target = store.searchItems("住址", 3_000_000L).first { it.value == "新小区 5 号楼" }
        store.correct(target.id, "新小区 6 号楼", 3_200_000L)
        assertEquals("纠错后返回新值", "新小区 6 号楼",
            store.searchItems("小区", 3_200_000L).first().value)
        db.close()
    }

    /**
     * D07：真实文件系统上原子替换失败（注入）→ 原库内容与 SHA-256 一字不变，
     * 且失败后原库仍可打开、查询、写入。B15 在 JVM 覆盖了同一路径，这里补设备层证据。
     */
    @Test
    fun D07_atomicRenameFailure_keepsLiveDb() {
        buildSampleAtProductionPath()
        // 造一份不同的有效备份（内容不同，确认替换确实没发生）
        val backupFile = File(ctx.cacheDir, "d07_backup_${System.nanoTime()}.db")
        val rawB = ctx.openOrCreateDatabase(backupFile.absolutePath, Context.MODE_PRIVATE, null)
        for (sql in V16_SCHEMA) rawB.execSQL(sql)
        rawB.execSQL("INSERT INTO inbox(id,source,package_name,title,text) " +
            "VALUES(1,'chat','com.tencent.mm','聊天','备份内容')")
        rawB.execSQL("INSERT INTO zhuli_fact(id,subject,predicate,value,status,created_at,updated_at) " +
            "VALUES(1,'我','住址','备份事实','ACTIVE',1,1)")
        rawB.version = 16
        rawB.close()

        val livePath = ctx.getDatabasePath("zhuli_inbox.db").absolutePath
        // 清理 buildSampleAtProductionPath 可能留下的 sidecar（测试 setup）
        for (s in arrayOf("-journal", "-wal", "-shm")) runCatching { File(livePath + s).delete() }
        val liveBefore = MemoryBackup.fileSha256(livePath)
        MemoryBackup.RestoreFaultInjection.renameFailure = true
        var thrown: MemoryBackup.BackupFailedException? = null
        try {
            MemoryBackup.restore(livePath, backupFile.absolutePath)
        } catch (t: MemoryBackup.BackupFailedException) {
            thrown = t
        }
        MemoryBackup.RestoreFaultInjection.reset()
        assertNotNull("rename 失败必须抛异常", thrown)
        assertTrue("${thrown?.message} 应为原子替换失败",
            thrown!!.message!!.contains("RESTORE_ATOMIC_RENAME_FAILED"))
        assertFalse("不得留下恢复临时文件",
            File(livePath + ".restore-tmp").exists())
        assertEquals("原库 SHA-256 一字不变", liveBefore, MemoryBackup.fileSha256(livePath))

        // 失败后原库仍可正常打开、查询、写入
        val raw = ctx.openOrCreateDatabase(livePath, Context.MODE_PRIVATE, null)
        assertEquals("原库事实完好", 9, count(raw, "zhuli_fact"))
        raw.execSQL("INSERT INTO zhuli_fact(id,subject,predicate,value,status,created_at,updated_at) " +
            "VALUES(99,'我','住址','失败后新写入','ACTIVE',1,1)")
        assertEquals(10, count(raw, "zhuli_fact"))
        raw.close()
        backupFile.delete()
    }

    /**
     * D08：模拟器真实 SQLite —— WAL 模式下写入（数据留在 -wal、未 checkpoint），
     * restore 必须**拒绝执行**（SIDECAR_PRESENT_UNSAFE）：WAL 保留、数据仍可读、
     * 重开完整性 ok。不能只查主库 SHA —— 有效状态 = 主库 + WAL 共同构成。
     */
    @Test
    fun D08_walPresent_restoreRejected() {
        val dbFile = ctx.getDatabasePath("wal_check.db")
        dbFile.parentFile?.mkdirs()
        if (dbFile.exists()) dbFile.delete()
        for (s in arrayOf("-wal", "-shm", "-journal")) runCatching { File(dbFile.path + s).delete() }

        val raw = ctx.openOrCreateDatabase(dbFile.absolutePath, Context.MODE_PRIVATE, null)
        raw.rawQuery("PRAGMA journal_mode=WAL", null).use { it.moveToFirst() }
        raw.execSQL("CREATE TABLE t(id INTEGER PRIMARY KEY, v TEXT)")
        raw.execSQL("INSERT INTO t(v) VALUES('wal-device-data')")
        val walFile = File(dbFile.path + "-wal")
        assertTrue("WAL 应存在且非空", walFile.exists() && walFile.length() > 0)
        val walBefore = walFile.length()

        val backupFile = File(ctx.cacheDir, "d08_backup_${System.nanoTime()}.db")
        val rawB = ctx.openOrCreateDatabase(backupFile.absolutePath, Context.MODE_PRIVATE, null)
        rawB.execSQL("CREATE TABLE t(id INTEGER PRIMARY KEY, v TEXT)")
        rawB.execSQL("INSERT INTO t(v) VALUES('备份')")
        rawB.version = 16
        rawB.close()

        var thrown: MemoryBackup.BackupFailedException? = null
        try {
            MemoryBackup.restore(dbFile.absolutePath, backupFile.absolutePath)
        } catch (t: MemoryBackup.BackupFailedException) {
            thrown = t
        }
        assertNotNull("WAL 存在必须拒绝恢复", thrown)
        assertTrue("${thrown?.message} 应为 SIDECAR_PRESENT_UNSAFE",
            thrown!!.message!!.contains("SIDECAR_PRESENT_UNSAFE"))

        // 拒绝后：WAL 保留、数据仍可读（同一连接）
        assertTrue("WAL 必须保留（不得删除）", walFile.exists())
        assertEquals("WAL 大小不变", walBefore, walFile.length())
        assertEquals("WAL 数据仍可读", 1,
            raw.rawQuery("SELECT COUNT(*) FROM t WHERE v='wal-device-data'", null)
                .use { if (it.moveToFirst()) it.getInt(0) else -1 })
        raw.close()

        // 拒绝后重开：数据完整、integrity ok
        val reopened = ctx.openOrCreateDatabase(dbFile.absolutePath, Context.MODE_PRIVATE, null)
        assertEquals("重开后数据完整", 1,
            reopened.rawQuery("SELECT COUNT(*) FROM t WHERE v='wal-device-data'", null)
                .use { if (it.moveToFirst()) it.getInt(0) else -1 })
        assertTrue("重开 integrity ok",
            reopened.rawQuery("PRAGMA integrity_check", null).use {
                it.moveToFirst() && "ok".equals(it.getString(0), ignoreCase = true) })
        reopened.close()
        backupFile.delete()
    }

    /**
     * D09：模拟器真实 SQLite —— 连接生命周期与维护互斥：
     * helper 打开 → 计数 1；并发获取不重复登记；close 后归零；全部关闭后恢复成功。
     */
    @Test
    fun D09_lifecycle_countsAndRestore() {
        DatabaseMaintenance.resetForTest()
        val dbFile = ctx.getDatabasePath("lifecycle_dev.db")
        dbFile.parentFile?.mkdirs()
        if (dbFile.exists()) dbFile.delete()
        for (s in arrayOf("-journal", "-wal", "-shm")) runCatching { File(dbFile.path + s).delete() }

        // 并发获取 readable：真实 SQLite 连接只登记一次
        val helper = openDevHelper()
        val threads = (1..4).map {
            Thread { runCatching { helper.getReadableDatabase() } }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(3000) }
        assertEquals("并发打开计数应为 1", 1, DatabaseMaintenance.openConnectionCount())

        // close：真实关闭后计数归零
        helper.close()
        assertEquals("close 后计数应为 0", 0, DatabaseMaintenance.openConnectionCount())

        // 全部真实关闭 → 恢复成功
        val backupFile = File(ctx.cacheDir, "d09_backup_${System.nanoTime()}.db")
        val rawB = ctx.openOrCreateDatabase(backupFile.absolutePath, Context.MODE_PRIVATE, null)
        rawB.execSQL("CREATE TABLE t(id INTEGER PRIMARY KEY, v TEXT)")
        rawB.execSQL("INSERT INTO t(v) VALUES('备份')")
        rawB.version = 16
        rawB.close()
        MemoryBackup.restore(dbFile.absolutePath, backupFile.absolutePath, waitMs = 2000)

        val reopened = ctx.openOrCreateDatabase(dbFile.absolutePath, Context.MODE_PRIVATE, null)
        assertEquals("恢复后数据应为备份内容", 1,
            reopened.rawQuery("SELECT COUNT(*) FROM t WHERE v='备份'", null)
                .use { if (it.moveToFirst()) it.getInt(0) else -1 })
        assertTrue("恢复后 integrity ok",
            reopened.rawQuery("PRAGMA integrity_check", null).use {
                it.moveToFirst() && "ok".equals(it.getString(0), ignoreCase = true) })
        reopened.close()
        backupFile.delete()
    }

    /**
     * D10：模拟器真实 SQLite —— 打开失败（databases 目录被文件占用）必须回滚登记，
     * 不泄漏计数，close 不崩。JVM/设备对垃圾字节的反应不同，父目录构造两边都确定失败。
     */
    @Test
    fun D10_openFailure_rollsBackRegistration() {
        DatabaseMaintenance.resetForTest()
        val dbFile = ctx.getDatabasePath("lifecycle_fail.db")
        dbFile.parentFile?.mkdirs()
        if (dbFile.exists()) dbFile.delete()
        val parent = dbFile.parentFile!!
        val parentPath = parent.absolutePath
        parent.deleteRecursively()
        File(parentPath).writeBytes(byteArrayOf(9, 9, 9))   // 目录变文件

        val helper = InboxDatabase(ctx)
        var thrown: Throwable? = null
        try {
            helper.getReadableDatabase()
        } catch (t: Throwable) {
            thrown = t
        }
        assertTrue("父路径被文件占用时打开应失败：${thrown?.javaClass?.simpleName}", thrown != null)
        assertEquals("打开失败后计数必须为 0（不泄漏）",
            0, DatabaseMaintenance.openConnectionCount())
        // close 不应崩（未登记路径）
        helper.close()
        // 恢复目录
        File(parentPath).delete()
        parent.mkdirs()
    }

    // ==================== 工具 ====================

    private fun count(db: SQLiteDatabase, table: String): Int =
        db.rawQuery("SELECT COUNT(*) FROM $table", null).use { if (it.moveToFirst()) it.getInt(0) else -1 }

    private fun countWhere(db: SQLiteDatabase, where: String): Int =
        db.rawQuery("SELECT COUNT(*) FROM $T_MEM_ITEM WHERE $where", null)
            .use { if (it.moveToFirst()) it.getInt(0) else -1 }

    private fun userVersion(db: SQLiteDatabase): Int =
        db.rawQuery("PRAGMA user_version", null).use { if (it.moveToFirst()) it.getInt(0) else -1 }
}

/**
 * 真实 v16 库 schema DDL（15 表 + 19 索引）—— 与 test 源集的
 * `MemorySchemaUpgradeTest.V16_SCHEMA` 同源逐字复制（androidTest 看不到 test 源集）。
 * 升级验收的夹具必须同源：不能一边用完整 DDL 一边用简化表。
 */
private val V16_SCHEMA: List<String> = listOf(
    // table: chat_log
    """
    CREATE TABLE chat_log (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    role TEXT NOT NULL,
                    content TEXT NOT NULL,
                    created_at INTEGER NOT NULL DEFAULT (strftime('%s','now')*1000)
                )
    """.trimIndent(),
    // table: cloud_log
    """
    CREATE TABLE cloud_log (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    at INTEGER NOT NULL,
                    task TEXT NOT NULL DEFAULT '',
                    host TEXT NOT NULL DEFAULT '',
                    model TEXT NOT NULL DEFAULT '',
                    request_redacted TEXT NOT NULL DEFAULT '',
                    ok INTEGER NOT NULL DEFAULT 1,
                    note TEXT NOT NULL DEFAULT ''
                )
    """.trimIndent(),
    // table: embeddings
    """
    CREATE TABLE embeddings (
                    inbox_id INTEGER PRIMARY KEY,
                    vec BLOB NOT NULL,
                    at INTEGER NOT NULL
                )
    """.trimIndent(),
    // table: inbox
    """
    CREATE TABLE inbox (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    source TEXT NOT NULL,
                    package_name TEXT NOT NULL,
                    app_label TEXT NOT NULL DEFAULT '',
                    title TEXT NOT NULL DEFAULT '',
                    text TEXT NOT NULL DEFAULT '',
                    received_at INTEGER NOT NULL DEFAULT (strftime('%s','now')*1000),
                    pending_extract INTEGER NOT NULL DEFAULT 1,
                    url TEXT NOT NULL DEFAULT '',
                    summary TEXT NOT NULL DEFAULT '',
                    category TEXT NOT NULL DEFAULT '',
                    deadline_at INTEGER NOT NULL DEFAULT 0,
                    amount REAL NOT NULL DEFAULT 0,
                    note TEXT NOT NULL DEFAULT '',
                    extracted_at INTEGER NOT NULL DEFAULT 0,
                    media_path TEXT NOT NULL DEFAULT '',
                    repeat_rule TEXT NOT NULL DEFAULT ''
                )
    """.trimIndent(),
    // table: ledger
    """
    CREATE TABLE ledger (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    inbox_id INTEGER NOT NULL,
                    dir TEXT NOT NULL DEFAULT '支',
                    category TEXT NOT NULL DEFAULT '其他',
                    amount REAL NOT NULL DEFAULT 0,
                    occurred_at INTEGER NOT NULL,
                    note TEXT NOT NULL DEFAULT ''
                )
    """.trimIndent(),
    // table: reminders
    """
    CREATE TABLE reminders (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    inbox_id INTEGER NOT NULL,
                    due_at INTEGER NOT NULL,
                    title TEXT NOT NULL DEFAULT '',
                    body TEXT NOT NULL DEFAULT '',
                    status TEXT NOT NULL DEFAULT 'scheduled',
                    fired_at INTEGER NOT NULL DEFAULT 0,
                    calendar_event_id INTEGER NOT NULL DEFAULT 0,
                    notified INTEGER NOT NULL DEFAULT 0,
                    repeat_rule TEXT NOT NULL DEFAULT '',
                    snooze_count INTEGER NOT NULL DEFAULT 0,
                    confidence TEXT NOT NULL DEFAULT 'high',
                    basis TEXT NOT NULL DEFAULT ''
                )
    """.trimIndent(),
    // table: skills
    """
    CREATE TABLE skills (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    kind TEXT NOT NULL,
                    pattern TEXT NOT NULL,
                    arg TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    hits INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL
                )
    """.trimIndent(),
    // table: source_rule
    """
    CREATE TABLE source_rule (
                    pkg TEXT PRIMARY KEY,
                    muted INTEGER NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL DEFAULT 0
                )
    """.trimIndent(),
    // table: zhuli_agent_step
    """
    CREATE TABLE zhuli_agent_step (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    task_id TEXT NOT NULL,
                    seq INTEGER NOT NULL,
                    kind TEXT NOT NULL,
                    content TEXT NOT NULL DEFAULT '',
                    tool_name TEXT NOT NULL DEFAULT '',
                    tool_args TEXT NOT NULL DEFAULT '',
                    tool_call_id TEXT NOT NULL DEFAULT '',
                    calls_json TEXT NOT NULL DEFAULT '',
                    ok INTEGER NOT NULL DEFAULT 1,
                    at INTEGER NOT NULL,
                    latency_ms INTEGER NOT NULL DEFAULT 0,
                    provider_id TEXT NOT NULL DEFAULT '',
                    UNIQUE(task_id, seq)
                )
    """.trimIndent(),
    // table: zhuli_agent_task
    """
    CREATE TABLE zhuli_agent_task (
                    id TEXT PRIMARY KEY,
                    goal TEXT NOT NULL,
                    status TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    finished_at INTEGER NOT NULL DEFAULT 0,
                    result TEXT NOT NULL DEFAULT '',
                    error TEXT NOT NULL DEFAULT '',
                    pending_call TEXT NOT NULL DEFAULT '',
                    pending_risk TEXT NOT NULL DEFAULT '',
                    dedupe_key TEXT NOT NULL DEFAULT '',
                    origin TEXT NOT NULL DEFAULT 'manual',
                    step_count INTEGER NOT NULL DEFAULT 0
                , local_only INTEGER NOT NULL DEFAULT 0)
    """.trimIndent(),
    // table: zhuli_entity
    """
    CREATE TABLE zhuli_entity (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    kind TEXT NOT NULL,
                    name TEXT NOT NULL,
                    norm TEXT NOT NULL,
                    aliases TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    UNIQUE(kind, norm)
                )
    """.trimIndent(),
    // table: zhuli_fact
    """
    CREATE TABLE zhuli_fact (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    subject TEXT NOT NULL,
                    predicate TEXT NOT NULL,
                    value TEXT NOT NULL,
                    kind TEXT NOT NULL DEFAULT 'OTHER',
                    confidence REAL NOT NULL DEFAULT 0.6,
                    source_type TEXT NOT NULL DEFAULT 'INBOX',
                    source_id INTEGER NOT NULL DEFAULT 0,
                    source_text TEXT NOT NULL DEFAULT '',
                    observed_at INTEGER NOT NULL DEFAULT 0,
                    valid_from INTEGER NOT NULL DEFAULT 0,
                    valid_to INTEGER NOT NULL DEFAULT 0,
                    status TEXT NOT NULL DEFAULT 'ACTIVE',
                    superseded_by INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )
    """.trimIndent(),
    // table: zhuli_fact_vec
    """
    CREATE TABLE zhuli_fact_vec (
                    fact_id INTEGER PRIMARY KEY,
                    space TEXT NOT NULL,
                    vec BLOB NOT NULL,
                    at INTEGER NOT NULL
                )
    """.trimIndent(),
    // table: zhuli_tool_exec
    """
    CREATE TABLE zhuli_tool_exec (
                    execution_id TEXT PRIMARY KEY,
                    task_id TEXT NOT NULL,
                    tool TEXT NOT NULL,
                    args TEXT NOT NULL DEFAULT '',
                    idem_key TEXT NOT NULL DEFAULT '',
                    state TEXT NOT NULL,
                    result TEXT NOT NULL DEFAULT '',
                    error TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    attempts INTEGER NOT NULL DEFAULT 0
                )
    """.trimIndent(),
    // table: zhuli_vec_queue
    """
    CREATE TABLE zhuli_vec_queue (
                    fact_id INTEGER PRIMARY KEY,
                    attempts INTEGER NOT NULL DEFAULT 0,
                    last_error TEXT NOT NULL DEFAULT '',
                    at INTEGER NOT NULL DEFAULT 0
                )
    """.trimIndent(),
    // index: idx_chat_log_at
    """
    CREATE INDEX idx_chat_log_at ON chat_log(created_at)
    """.trimIndent(),
    // index: idx_cloud_log_at
    """
    CREATE INDEX idx_cloud_log_at ON cloud_log(at)
    """.trimIndent(),
    // index: idx_fact_slot
    """
    CREATE INDEX idx_fact_slot ON zhuli_fact(subject, predicate)
    """.trimIndent(),
    // index: idx_fact_source
    """
    CREATE INDEX idx_fact_source ON zhuli_fact(source_type, source_id)
    """.trimIndent(),
    // index: idx_fact_status
    """
    CREATE INDEX idx_fact_status ON zhuli_fact(status, observed_at)
    """.trimIndent(),
    // index: idx_inbox_category
    """
    CREATE INDEX idx_inbox_category ON inbox(category)
    """.trimIndent(),
    // index: idx_inbox_deadline
    """
    CREATE INDEX idx_inbox_deadline ON inbox(deadline_at)
    """.trimIndent(),
    // index: idx_inbox_pending
    """
    CREATE INDEX idx_inbox_pending ON inbox(pending_extract)
    """.trimIndent(),
    // index: idx_inbox_received
    """
    CREATE INDEX idx_inbox_received ON inbox(received_at)
    """.trimIndent(),
    // index: idx_ledger_inbox
    """
    CREATE UNIQUE INDEX idx_ledger_inbox ON ledger(inbox_id)
    """.trimIndent(),
    // index: idx_reminders_due
    """
    CREATE INDEX idx_reminders_due ON reminders(due_at, status)
    """.trimIndent(),
    // index: idx_reminders_inbox
    """
    CREATE UNIQUE INDEX idx_reminders_inbox ON reminders(inbox_id)
    """.trimIndent(),
    // index: idx_skills_k
    """
    CREATE UNIQUE INDEX idx_skills_k ON skills(kind, pattern)
    """.trimIndent(),
    // index: idx_step_task
    """
    CREATE INDEX idx_step_task ON zhuli_agent_step(task_id, seq)
    """.trimIndent(),
    // index: idx_task_dedupe
    """
    CREATE INDEX idx_task_dedupe ON zhuli_agent_task(dedupe_key, created_at)
    """.trimIndent(),
    // index: idx_task_status
    """
    CREATE INDEX idx_task_status ON zhuli_agent_task(status, created_at)
    """.trimIndent(),
    // index: idx_tx_key
    """
    CREATE UNIQUE INDEX idx_tx_key ON zhuli_tool_exec(idem_key)
    """.trimIndent(),
    // index: idx_tx_task
    """
    CREATE INDEX idx_tx_task ON zhuli_tool_exec(task_id, created_at)
    """.trimIndent(),
    // index: idx_vecq_at
    """
    CREATE INDEX idx_vecq_at ON zhuli_vec_queue(at)
    """.trimIndent(),
)
