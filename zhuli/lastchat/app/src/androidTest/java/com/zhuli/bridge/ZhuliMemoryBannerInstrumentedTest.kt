package com.zhuli.bridge

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.runtime.CompositionLocalProvider
import androidx.navigation.compose.rememberNavController
import me.rerere.rikkahub.ui.context.LocalNavController
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.zhuli.core.InboxDatabase
import com.zhuli.memory.FtsMode
import com.zhuli.memory.FtsProbe
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.assertTrue
import org.junit.runner.RunWith

/**
 * E-01：A-06 的**唯一 UI 显示证据**。
 *
 * 直接渲染 composable（不经 RouteActivity 导航），用预置缓存键固定档位，
 * 不 mock `detect()`，断言横幅是否真的出现在 Compose 树上。
 */
@RunWith(AndroidJUnit4::class)
class ZhuliMemoryBannerInstrumentedTest {

    @get:Rule val compose = createComposeRule()

    private lateinit var ctx: Context

    @Before fun setUp() {
        ctx = InstrumentationRegistry.getInstrumentation().targetContext
        clearCache()
    }

    @After fun tearDown() = clearCache()

    private fun clearCache() {
        for (name in listOf("zhuli_prefs", "memory.fts")) {
            ctx.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    /** 写入真实缓存键：failCount>=3 且版本值匹配，使 G1/G2/G3/G5/G6 均不重探。 */
    private fun freeze(mode: FtsMode) {
        val db = InboxDatabase(ctx)
        val sqlv = db.readableDatabase.rawQuery("SELECT sqlite_version()", null).use {
            if (it.moveToFirst()) it.getString(0) else ""
        }
        val dbv = db.readableDatabase.rawQuery("PRAGMA user_version", null).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }
        val vc = try {
            @Suppress("DEPRECATION")
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionCode
        } catch (_: Throwable) { 0 }
        db.close()
        for (name in listOf("zhuli_prefs", "memory.fts")) {
            ctx.getSharedPreferences(name, Context.MODE_PRIVATE).edit()
                .putString("memory.fts.mode", mode.name)
                .putInt("memory.fts.failCount", 3)
                .putLong("memory.fts.stamp", System.currentTimeMillis())
                .putInt("memory.fts.dbv", dbv)
                .putString("memory.fts.sqlv", sqlv)
                .putInt("memory.fts.vc", vc)
                .commit()
        }
    }

    @Test fun e01_nONE_showsDegradedBanner() {
        freeze(FtsMode.NONE)
        compose.setContent {
            CompositionLocalProvider(LocalNavController provides rememberNavController()) {
                ZhuliMemoryScreen()
            }
        }
        compose.onNodeWithTag(FtsProbe.BANNER_TEST_TAG).assertIsDisplayed()
            .assertTextEquals(FtsProbe.degradedBannerText(ctx))
    }

    @Test fun e01_trigger_hidesDegradedBanner() {
        freeze(FtsMode.TRIGGER)
        compose.setContent {
            CompositionLocalProvider(LocalNavController provides rememberNavController()) {
                ZhuliMemoryScreen()
            }
        }
        compose.onNodeWithTag(FtsProbe.BANNER_TEST_TAG).assertIsNotDisplayed()
    }

    @Test fun e01_appSync_hidesNoneBanner() {
        freeze(FtsMode.APP_SYNC)
        compose.setContent {
            CompositionLocalProvider(LocalNavController provides rememberNavController()) {
                ZhuliMemoryScreen()
            }
        }
        compose.onNodeWithTag(FtsProbe.BANNER_TEST_TAG).assertIsNotDisplayed()
    }

    @Test fun e01_appSync_selfCheckShowsStatus() {
        freeze(FtsMode.APP_SYNC)
        val status = FtsProbe.modeStatusText(ctx, FtsMode.APP_SYNC)
        compose.setContent {
            CompositionLocalProvider(LocalNavController provides rememberNavController()) {
                ZhuliSelfCheckPage()
            }
        }
        compose.waitUntil(5_000) {
            try {
                compose.onNodeWithText(status).assertIsDisplayed()
                true
            } catch (_: AssertionError) {
                false
            }
        }
        compose.onNodeWithText(status).assertIsDisplayed()
    }
}
