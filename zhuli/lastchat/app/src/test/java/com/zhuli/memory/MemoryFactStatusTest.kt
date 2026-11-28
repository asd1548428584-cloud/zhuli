package com.zhuli.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `FactStatus` 七值（6 业务 + `UNKNOWN`）的解析与投影（D-6，`T-X01`/`T-X02`/`T-X04`）。
 *
 * 核心断言只有一条：**未知值不许落到 `ACTIVE`**。
 * v16 及以前 `of()` 写的是 `?: ACTIVE`，于是"过期 / 否决 / 未来新增状态"全被显示成当前值 ——
 * 这是数据层面的说谎，比崩溃难查得多。
 */
class MemoryFactStatusTest {

    @Test
    fun `六个业务值逐个解析正确`() {
        assertEquals(FactStatus.ACTIVE, FactStatus.of("ACTIVE"))
        assertEquals(FactStatus.UNCONFIRMED, FactStatus.of("UNCONFIRMED"))
        assertEquals(FactStatus.SUPERSEDED, FactStatus.of("SUPERSEDED"))
        assertEquals(FactStatus.EXPIRED, FactStatus.of("EXPIRED"))
        assertEquals(FactStatus.REJECTED, FactStatus.of("REJECTED"))
        assertEquals(FactStatus.DELETED, FactStatus.of("DELETED"))
        assertEquals(FactStatus.UNKNOWN, FactStatus.of("UNKNOWN"))
    }

    @Test
    fun `未知输入一律 UNKNOWN 不落 ACTIVE`() {
        val unknowns = listOf(null, "", "  ", "active", "Active", "FOO", "EXPIRED_V2", "0", "null")
        for (raw in unknowns) {
            assertEquals("输入 [$raw] 不应解析成任何业务状态", FactStatus.UNKNOWN, FactStatus.of(raw))
        }
    }

    @Test
    fun `isCurrent 只有 ACTIVE 为真`() {
        val expected = mapOf(
            FactStatus.ACTIVE to true,
            FactStatus.UNCONFIRMED to false,
            FactStatus.SUPERSEDED to false,
            FactStatus.EXPIRED to false,
            FactStatus.REJECTED to false,
            FactStatus.DELETED to false,
            FactStatus.UNKNOWN to false,
        )
        for ((status, want) in expected) {
            assertEquals("isCurrent($status)", want, status.isCurrent)
        }
    }

    @Test
    fun `isActionable 只有 ACTIVE 与 UNCONFIRMED 为真`() {
        val expected = mapOf(
            FactStatus.ACTIVE to true,
            FactStatus.UNCONFIRMED to true,
            FactStatus.SUPERSEDED to false,
            FactStatus.EXPIRED to false,
            FactStatus.REJECTED to false,
            FactStatus.DELETED to false,
            FactStatus.UNKNOWN to false,
        )
        for ((status, want) in expected) {
            assertEquals("isActionable($status)", want, status.isActionable)
        }
    }

    @Test
    fun `四个真值组合互不矛盾`() {
        // (current, actionable) 只有三种合法组合：
        //   ACTIVE     = (true,  true)
        //   UNCONFIRMED= (false, true)
        //   其余        = (false, false)
        for (s in FactStatus.entries) {
            if (s.isCurrent) assertTrue("当前值必须可参与裁决：$s", s.isActionable)
        }
        assertFalse("UNKNOWN 不得是当前值", FactStatus.UNKNOWN.isCurrent)
        assertFalse("UNKNOWN 不得参与冲突配对", FactStatus.UNKNOWN.isActionable)
        assertFalse("EXPIRED 不得参与冲突配对", FactStatus.EXPIRED.isActionable)
        assertFalse("REJECTED 不得参与冲突配对", FactStatus.REJECTED.isActionable)
        assertFalse("DELETED 不得参与冲突配对", FactStatus.DELETED.isActionable)
    }

    @Test
    fun `枚举值为 7 个 不多不少`() {
        // 这条防止以后有人顺手加值却没更新投影与迁移映射
        assertEquals(7, FactStatus.entries.size)
        assertEquals(
            listOf("ACTIVE", "UNCONFIRMED", "SUPERSEDED", "EXPIRED", "REJECTED", "DELETED", "UNKNOWN"),
            FactStatus.entries.map { it.name },
        )
    }
}
