package com.zhuli.memory

import com.zhuli.core.SensitiveGuard

/**
 * 记忆写入的分级与摘录（方案 §2.7 / C0.2 §2.3 的 `sensitivity` 列）。
 *
 * **不另建一套敏感词表**：全部委托 `SensitiveGuard.reason()`。项目里已经有
 * `SensitiveGuard` / `PrivacyPipeline` / `PrivacyDecision` 几套判定，再加一套
 * 只会让"同一段文字被两处判出不同结论"。这里只做**类型名 → 级别的映射**。
 *
 * 三级（与 `docs/zhuli_隐私与数据分级.md` 的 L1–L3 对应）：
 * - [SECRET]：不落库。`MemoryStore.insert` 直接返回 `Rejected(SECRET)`，三张表都不写。
 * - [SENSITIVE]：落库但 `sensitivity = 1`，出网与展示都要脱敏。
 * - [NORMAL]：正常。
 */
object MemoryGuard {

    const val NORMAL = 0
    const val SENSITIVE = 1
    const val SECRET = 2

    /** 摘录上限。原文在载体里，摘录只是"凭什么"的展示，不复制全文。 */
    const val EXCERPT_MAX = 120

    /**
     * `value` 长度上限。记忆是短事实，不是全文 —— 一条 1KB 的"值"多半是
     * 抽取器把整段正文当成了 value，属于该拒的脏数据。
     */
    const val VALUE_MAX = 1024

    /**
     * 这些敏感类型**不允许以任何形式进入记忆表**：证件号、卡号、凭证、凭证链接。
     *
     * 为什么比"敏感"更严：它们泄露即造成不可逆后果（补办、盗刷、账户被接管），
     * 而记忆库本身是长期存储 + 会参与检索与出网拼接，风险被放大。
     */
    private val SECRET_TYPES = setOf("证件号", "卡号", "凭证", "凭证链接")

    /** 按 `SensitiveGuard` 命中的类型名判级别。 */
    fun classify(text: String): Int {
        val reason = SensitiveGuard.reason(text) ?: return NORMAL
        return if (reason in SECRET_TYPES) SECRET else SENSITIVE
    }

    /**
     * 迁移专用：把四个字段拼起来判一次。
     *
     * 为什么不分字段判：一条记忆里 `subject` 是"我妈"、`value` 是手机号，
     * 单看 `value` 也能判出来；但 `subject` 是公司名、`predicate` 是岗位时，
     * 只有拼起来才命中"公司+岗位"这条组合规则。C0.2 §2.7 要求 `ALL_TEXT` 判定。
     */
    fun classifyForMigration(
        subject: String,
        predicate: String,
        value: String,
        sourceText: String,
    ): Int = classify(joinAll(subject, predicate, value, sourceText))

    /** 运行时判定用的四字段拼接（顺序固定，避免两处拼法不同）。 */
    fun joinAll(subject: String, predicate: String, value: String, sourceText: String): String =
        subject + "\u001F" + predicate + "\u001F" + value + "\u001F" + sourceText

    /**
     * 摘录：先脱敏再截断。
     *
     * **顺序不能反**：先截断再脱敏会把被切断的手机号/卡号前半段留下，
     * 正则匹配不到，等于把敏感片段原样写进库。
     */
    fun excerpt(text: String): String {
        if (text.isEmpty()) return ""
        val redacted = try {
            SensitiveGuard.redact(text)
        } catch (t: Throwable) {
            // 脱敏失败时宁可不留摘录，也不能留原文
            return ""
        }
        return if (redacted.length <= EXCERPT_MAX) redacted else redacted.take(EXCERPT_MAX)
    }

    /**
     * 写入前的合法性检查（R0）。返回 `null` 表示通过。
     *
     * 只判"根本不配记"的三类：空、超长、SECRET。业务层的冲突/去重不在这里。
     */
    fun check(draft: MemoryDraft): RejectReason? {
        if (draft.value.isBlank() || draft.subject.isBlank()) return RejectReason.EMPTY_TEXT
        if (draft.value.length > VALUE_MAX) return RejectReason.TOO_LONG
        val level = classify(joinAll(draft.subject, draft.predicate, draft.value, draft.excerpt))
        if (level == SECRET) return RejectReason.SECRET
        return null
    }
}
