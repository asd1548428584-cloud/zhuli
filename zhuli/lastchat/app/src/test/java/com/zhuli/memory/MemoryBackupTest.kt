package com.zhuli.memory

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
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
}
