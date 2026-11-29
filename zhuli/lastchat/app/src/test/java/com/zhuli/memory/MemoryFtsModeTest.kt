package com.zhuli.memory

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

/** D 组（精简）：FTS 三档契约、P-02 文案唯一来源、NONE 清理边界。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.zhuli.testutil.PlainTestApp::class)
class MemoryFtsModeTest {

    private lateinit var ctx: Context
    private val name = "fts_mode_test.db"

    @Before fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.deleteDatabase(name)
    }

    @After fun tearDown() { ctx.deleteDatabase(name) }

    private fun open() = ctx.openOrCreateDatabase(name, Context.MODE_PRIVATE, null)

    @Test fun `D01 P02 降级文案逐字一致`() {
        assertEquals("当前为简化检索（关键词精确匹配）", FtsProbe.degradedBannerText(ctx))
    }

    @Test fun `D02 APP_SYNC 状态文案可见且区分 TRIGGER`() {
        val app = FtsProbe.modeStatusText(ctx, FtsMode.APP_SYNC)
        val trigger = FtsProbe.modeStatusText(ctx, FtsMode.TRIGGER)
        assertTrue(app.contains("应用同步"))
        assertFalse(app == trigger)
    }

    @Test fun `D03 探测后不留临时对象`() {
        val db = open()
        val mode = FtsProbe.detect(db)
        assertTrue(mode in FtsMode.entries)
        val leftovers = db.rawQuery(
            "SELECT name FROM sqlite_master WHERE name LIKE '%fts_probe%' OR name LIKE '%tmp_trg%'", null,
        ).use { c ->
            val out = mutableListOf<String>()
            while (c.moveToNext()) out += c.getString(0)
            out
        }
        assertTrue("探测必须清理临时对象：$leftovers", leftovers.isEmpty())
        db.close()
    }

    @Test fun `D04 缓存档位在 failCount 达标后直接复用`() {
        val db = open()
        fun freeze(mode: FtsMode) {
            FtsProbe.store(ctx, mode, db)
            for (name in listOf("zhuli_prefs", "memory.fts")) {
                ctx.getSharedPreferences(name, Context.MODE_PRIVATE)
                    .edit().putInt("memory.fts.failCount", 3).commit()
            }
        }
        freeze(FtsMode.NONE)
        assertEquals(FtsMode.NONE, FtsProbe.cachedMode(ctx, db))
        freeze(FtsMode.APP_SYNC)
        assertEquals(FtsMode.APP_SYNC, FtsProbe.cachedMode(ctx, db))
        db.close()
    }

    @Test fun `D05 NONE 档不建记忆 FTS 也不误伤 inbox_fts`() {
        val db = open()
        db.execSQL("CREATE TABLE inbox_fts(title TEXT, text TEXT)")
        MemorySchema.ensureFts(db, FtsMode.NONE)
        assertFalse(MemorySchema.tableExists(db, T_MEM_FTS))
        assertTrue(MemorySchema.tableExists(db, "inbox_fts"))
        db.close()
    }

    @Test fun `D06 TRIGGER 档建齐三触发器且 NONE 能清干净`() {
        val db = open()
        MemorySchema.ensureStructure(db)
        MemorySchema.ensureFts(db, FtsMode.TRIGGER)
        assertTrue(MemorySchema.tableExists(db, T_MEM_FTS))
        for (t in listOf(T_MEM_FTS_AI, T_MEM_FTS_AU, T_MEM_FTS_AD)) {
            assertTrue("缺触发器 $t", db.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type='trigger' AND name=?", arrayOf(t),
            ).use { it.moveToFirst() })
        }
        MemorySchema.ensureFts(db, FtsMode.NONE)
        assertFalse(MemorySchema.tableExists(db, T_MEM_FTS))
        db.close()
    }

    @Test fun `D07 自检数据层含 FTS 状态项`() {
        val items = com.zhuli.bridge.ZhuliSelfCheckData.collect(
            ctx,
            com.zhuli.bridge.ZhuliSelfCheckData.Health(),
        )
        val fts = items.firstOrNull { it.label == "FTS" }
        assertTrue("自检应包含 FTS 状态项", fts != null)
        assertEquals(FtsProbe.modeStatusText(ctx, FtsProbe.cachedMode(ctx)), fts!!.value)
    }
}
