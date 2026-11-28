package com.zhuli.memory

import java.security.MessageDigest

/**
 * 文本归一化与哈希的**唯一来源**（方案 §2.3 / §4.2）。
 *
 * 任何地方都不许就地另写一个 `norm` —— 存储层用它算 `subject_key`、
 * `dedupe_key`、`content_hash`，查询层用它算匹配串；两处规则一旦不一致，
 * 就会出现"存进去查不到"这种最难查的 bug。
 *
 * 与 `MemoryExtractor.norm` **行为逐字一致**（全角转半角、只留字母数字、小写）。
 * 之所以不直接复用：`MemoryExtractor` 属于 v16 的抽取器，不归本批改动白名单；
 * B4 重写投影时会把两处合并到本文件。
 */
object MemoryText {

    /** 一天毫秒数。`dedupe_key` 的 STATE / OBSERVATION 桶用它。 */
    const val MS_PER_DAY: Long = 86_400_000L

    /** 拼接分隔符，U+001F（单元分隔符），避免 "ab|c" 与 "a|bc" 拼出同一个键。 */
    const val SEP: String = "\u001F"

    /**
     * 世界时间下界表达式（半开区间 `[LB, UB)` 的左端）。
     *
     * `time_confidence = NONE` 表示**起点不可信**，此时退回 `observed_at`；
     * 终点不设门槛 —— 见 C0.2 §4.9 的说明。
     */
    const val LB_SQL: String =
        "CASE WHEN valid_from > 0 AND time_confidence <> 'NONE' " +
            "THEN valid_from ELSE observed_at END"

    /** 世界时间上界表达式。0 表示"仍然为真"，查询侧写成 `(UB) = 0 OR :at < (UB)`。 */
    const val UB_SQL: String = "valid_until"

    /**
     * 归一化：全角转半角、只保留字母与数字、统一小写。
     *
     * 例：`"ＡＢＣ 123！"` → `"abc123"`。
     * 汉字属于 `isLetterOrDigit`，会被保留 —— 这是中文记忆能命中的前提。
     */
    fun norm(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            val c = when {
                ch.code == 0x3000 -> ' '
                ch.code in 0xFF01..0xFF5E -> (ch.code - 0xFEE0).toChar()
                else -> ch
            }
            if (c.isLetterOrDigit()) sb.append(c.lowercaseChar())
        }
        return sb.toString()
    }

    /**
     * 检索串：对归一化后的文本做 **2 字滑窗**，空格分隔。
     *
     * 例：`"杭州西湖"` → `"杭州 州西 西湖"`。
     *
     * 为什么是 2 字而不是 3 字：中文两字词占真实查询的 23/40（CURRENT_STATE 的
     * trigram 实测），3 字切分会直接丢掉一半命中。单字文本原样返回。
     */
    fun searchText(text: String): String {
        val n = norm(text)
        if (n.length < 2) return n
        val sb = StringBuilder(n.length * 3)
        for (i in 0 until n.length - 1) {
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(n, i, i + 2)
        }
        return sb.toString()
    }

    /**
     * 用户查询 → 安全的检索表达式。
     *
     * 输出形如 `"杭州" OR "州西"`（供 FTS `MATCH` 用）；单字查询退化为单个词。
     * 每个词都加双引号，防止用户输入 `AND` / `NEAR` / `*` 这类 FTS 语法被当成操作符。
     */
    fun queryExpr(query: String): String {
        val n = norm(query)
        if (n.isEmpty()) return ""
        if (n.length == 1) return "\"$n\""
        val terms = ArrayList<String>(n.length - 1)
        for (i in 0 until n.length - 1) terms.add("\"" + n.substring(i, i + 2) + "\"")
        return terms.joinToString(" OR ")
    }

    /**
     * `LIKE` 的通配符转义。配合 `ESCAPE '\'` 使用。
     *
     * 不转义的后果：用户搜 `100%` 会命中一切以 `100` 开头的行；搜 `a_b`
     * 会把 `a` 与 `b` 之间任意一个字符都算命中。
     */
    fun likeEscape(raw: String): String {
        val sb = StringBuilder(raw.length + 8)
        for (ch in raw) {
            when (ch) {
                '\\', '%', '_' -> {
                    sb.append('\\'); sb.append(ch)
                }
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    /**
     * 去重键：128 bit（32 个 hex 字符）。
     *
     * 参与字段 = `scope_type ␟ scope_id ␟ memory_type ␟ subject_key ␟ predicate
     * ␟ qualifier_key ␟ norm(value) ␟ bucket`。
     *
     * 为什么是 128 bit 而不是 256：这是纯内部去重键，不是签名。2 万行下碰撞
     * 概率上界约 `n²/2¹²⁹ ≈ 3×10⁻²⁸`，而每行省 32 字节。`content_hash` 仍用 256 bit，
     * 因为它承担"同一证据"的幂等判断，标准更严。
     */
    fun dedupeKey(
        scopeType: ScopeType,
        scopeId: String,
        memoryType: MemoryType,
        subjectKey: String,
        predicate: String,
        qualifierKey: String,
        normValue: String,
        bucket: Long,
    ): String = hex32(
        sha256Hex(
            listOf(
                scopeType.name, scopeId, memoryType.name, subjectKey,
                predicate, qualifierKey, normValue, bucket.toString(),
            ).joinToString(SEP)
        )
    )

    /**
     * 槽位哈希：128 bit，**与 value 无关**，只标识"这是同一个槽"。
     *
     * C1 只写不用；C3 的墓碑用它做"槽位 + 值"匹配。
     */
    fun slotHash(
        scopeType: ScopeType,
        scopeId: String,
        memoryType: MemoryType,
        subjectKey: String,
        predicate: String,
        qualifierKey: String,
    ): String = hex32(
        sha256Hex(
            listOf(
                scopeType.name, scopeId, memoryType.name, subjectKey, predicate, qualifierKey,
            ).joinToString(SEP)
        )
    )

    /**
     * `dedupe_key` 的时间桶。
     *
     * - `EVENT` → `eventStart`（同一个 event 才可能重复）
     * - `STATE` → `validFrom / 一天`
     * - `OBSERVATION` → `observedAt / 一天`
     * - 其它 → 0（FACT / PREFERENCE 不分桶）
     */
    fun bucketOf(
        memoryType: MemoryType,
        eventStart: Long,
        validFrom: Long,
        observedAt: Long,
    ): Long = when (memoryType) {
        MemoryType.EVENT -> eventStart
        MemoryType.STATE -> if (validFrom > 0) validFrom / MS_PER_DAY else 0L
        MemoryType.OBSERVATION -> if (observedAt > 0) observedAt / MS_PER_DAY else 0L
        else -> 0L
    }

    /** 标准 SHA-256，小写 hex（64 字符）。 */
    fun sha256Hex(raw: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val bytes = md.digest(raw.toByteArray(Charsets.UTF_8))
        return toHex(bytes)
    }

    private fun hex32(full64: String): String = full64.substring(0, 32)

    private fun toHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = digits[v ushr 4]
            chars[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(chars)
    }
}
