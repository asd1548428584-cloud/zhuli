package com.zhuli.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `MemoryText` 的五个纯函数（`T-S42`–`T-S46` 的纯函数部分）。
 *
 * 这五个函数的正确性没法靠"看着像"判断 —— 它们决定 `dedupe_key` 与检索串，
 * 一处规则不同就会出现"存进去查不到""同一条记了两遍"。所以按样本类别逐条钉死。
 */
class MemoryTextTest {

    // ---------------- norm：CJK / 全角 / 标点 / 单字 / 超长 ----------------

    @Test
    fun `norm 保留中文 去掉空格与标点`() {
        assertEquals("杭州西湖", MemoryText.norm("杭州 西湖！"))
        assertEquals("我住朝阳区", MemoryText.norm("我 住，朝阳区。"))
    }

    @Test
    fun `norm 全角转半角`() {
        assertEquals("abc123", MemoryText.norm("ＡＢＣ１２３"))
        assertEquals("ab12", MemoryText.norm("ａｂ　１２"))
    }

    @Test
    fun `norm 统一小写 且只留字母数字`() {
        assertEquals("iphone15", MemoryText.norm("iPhone-15"))
        assertEquals("", MemoryText.norm("！？。、"))
        assertEquals("", MemoryText.norm("   "))
    }

    @Test
    fun `norm 单字与空串`() {
        assertEquals("好", MemoryText.norm("好"))
        assertEquals("", MemoryText.norm(""))
    }

    @Test
    fun `norm 超长文本不丢失内容`() {
        val src = "长".repeat(5000)
        assertEquals(5000, MemoryText.norm(src).length)
    }

    // ---------------- searchText：2 字滑窗 ----------------

    @Test
    fun `searchText 中文按两字切分`() {
        assertEquals("杭州 州西 西湖", MemoryText.searchText("杭州西湖"))
    }

    @Test
    fun `searchText 单字原样返回 空串返回空`() {
        assertEquals("好", MemoryText.searchText("好"))
        assertEquals("", MemoryText.searchText(""))
        assertEquals("", MemoryText.searchText("！！"))
    }

    @Test
    fun `searchText 也走归一化`() {
        assertEquals("ab bc", MemoryText.searchText("A B-C"))
    }

    // ---------------- queryExpr：FTS 查询表达式 ----------------

    @Test
    fun `queryExpr 每个词加引号并用 OR 连接`() {
        assertEquals("\"杭州\" OR \"州西\"", MemoryText.queryExpr("杭州西"))
    }

    @Test
    fun `queryExpr 单字与空查询`() {
        assertEquals("\"好\"", MemoryText.queryExpr("好"))
        assertEquals("", MemoryText.queryExpr(""))
        assertEquals("", MemoryText.queryExpr("？？"))
    }

    @Test
    fun `queryExpr 不把用户输入的 AND NEAR 当操作符`() {
        val expr = MemoryText.queryExpr("AND NEAR")
        // norm 后是 "andnear"，切出来是带引号的词，不会出现裸的 AND / NEAR
        assertTrue("表达式里不应出现裸操作符：$expr", expr.contains("\"an\"") && !expr.startsWith("AND"))
    }

    // ---------------- likeEscape：LIKE 通配符转义 ----------------

    @Test
    fun `likeEscape 转义百分号与下划线与反斜杠`() {
        assertEquals("100\\%", MemoryText.likeEscape("100%"))
        assertEquals("a\\_b", MemoryText.likeEscape("a_b"))
        assertEquals("a\\\\b", MemoryText.likeEscape("a\\b"))
        assertEquals("普通文本", MemoryText.likeEscape("普通文本"))
    }

    // ---------------- dedupeKey / slotHash：128 bit，稳定且区分维度 ----------------

    @Test
    fun `dedupeKey 是 32 位 hex 且同输入稳定`() {
        val k1 = key(value = "朝阳区", bucket = 0)
        val k2 = key(value = "朝阳区", bucket = 0)
        assertEquals(32, k1.length)
        assertTrue("应为小写 hex：$k1", k1.all { it in "0123456789abcdef" })
        assertEquals(k1, k2)
    }

    @Test
    fun `dedupeKey 值不同或作用域不同则键不同`() {
        val base = key(value = "A")
        assertNotEquals(base, key(value = "B"))
        assertNotEquals(base, key(value = "A", scopeId = "p1"))
        assertNotEquals(base, key(value = "A", memoryType = MemoryType.PREFERENCE))
        assertNotEquals(base, key(value = "A", predicate = "别的谓词"))
        assertNotEquals(base, key(value = "A", qualifierKey = "周末"))
    }

    @Test
    fun `dedupeKey 对 bucket 敏感 同值不同时间桶不合并`() {
        assertNotEquals(key(value = "A", bucket = 0), key(value = "A", bucket = 19_000))
    }

    @Test
    fun `dedupeKey 归一化后相同则键相同`() {
        // "A B" 与 "Ａ Ｂ" 归一化后都是 "ab"
        assertEquals(key(value = "A B"), key(value = "Ａ　Ｂ"))
    }

    @Test
    fun `slotHash 与值无关 只认槽位`() {
        val a = MemoryText.slotHash(ScopeType.GLOBAL, "", MemoryType.FACT, "我", "住址", "")
        val b = MemoryText.slotHash(ScopeType.GLOBAL, "", MemoryType.FACT, "我", "住址", "")
        assertEquals(a, b)
        assertEquals(32, a.length)
        assertNotEquals(a, MemoryText.slotHash(ScopeType.GLOBAL, "", MemoryType.FACT, "我", "电话", ""))
    }

    @Test
    fun `bucketOf 按时态类型选桶`() {
        val day = MemoryText.MS_PER_DAY
        assertEquals(1234L, MemoryText.bucketOf(MemoryType.EVENT, 1234L, 9L, 9L))
        assertEquals(2L, MemoryText.bucketOf(MemoryType.STATE, 0L, 2 * day + 5, 0L))
        assertEquals(3L, MemoryText.bucketOf(MemoryType.OBSERVATION, 0L, 0L, 3 * day + 7))
        assertEquals(0L, MemoryText.bucketOf(MemoryType.FACT, 1234L, 5678L, 9012L))
        assertEquals(0L, MemoryText.bucketOf(MemoryType.STATE, 0L, 0L, 0L))
    }

    // ---------------- sha256Hex ----------------

    @Test
    fun `sha256Hex 与标准值一致`() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            MemoryText.sha256Hex(""),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            MemoryText.sha256Hex("abc"),
        )
    }

    @Test
    fun `拼接分隔符不会造成歧义`() {
        // 若用普通字符拼接，"ab"+"c" 与 "a"+"bc" 会拼成同一个串
        val k1 = MemoryText.dedupeKey(ScopeType.GLOBAL, "", MemoryType.FACT, "ab", "c", "", "v", 0)
        val k2 = MemoryText.dedupeKey(ScopeType.GLOBAL, "", MemoryType.FACT, "a", "bc", "", "v", 0)
        assertNotEquals(k1, k2)
    }

    private fun key(
        value: String,
        bucket: Long = 0,
        scopeId: String = "",
        memoryType: MemoryType = MemoryType.FACT,
        predicate: String = "住址",
        qualifierKey: String = "",
    ): String = MemoryText.dedupeKey(
        ScopeType.GLOBAL, scopeId, memoryType, "我", predicate, qualifierKey,
        MemoryText.norm(value), bucket,
    )
}
