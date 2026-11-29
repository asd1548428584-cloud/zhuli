package com.zhuli.memory

/**
 * v17 记忆模型（C0.2 §2 + 方案 §4）。
 *
 * 与 v16 的 `MemoryTypes.kt` 是**两套并存**的模型：
 * - `MemoryTypes`：`Fact` 16 字段，是**兼容投影层**，旧调用方（记忆页、Agent 工具）继续读它；
 * - 本文件：`MemoryItem` 40 字段，是**权威存储**，由 `MemoryStore` 独占写入。
 *
 * 两套之间的唯一桥是 `MemoryRepo` 的投影函数（B4 重写，B1-1B 不碰）。
 * 合并它们要改 5 个生产调用方 + 重写 15 个现有单测，C1 明确不做。
 *
 * 本文件**不 import android.*** —— 全部可在 JVM 单测里跑。
 */

// ---------------------------------------------------------------- 枚举

/** 记忆类型。决定去重键里用哪个时间桶（见 C0.2 §2.2 `dedupe_key` 算法）。 */
enum class MemoryType {
    /** 稳定事实：手机号、型号、地址。 */
    FACT,

    /** 有开始/结束的事件：会议、出行。 */
    EVENT,

    /** 有生命周期的状态：任务进行中、订阅有效。 */
    STATE,

    /** 用户偏好：口味、习惯、称呼。 */
    PREFERENCE,

    /** 一次观察：某时刻看到的东西，不承诺长期为真。 */
    OBSERVATION;

    companion object {
        fun of(raw: String?): MemoryType = entries.firstOrNull { it.name == raw } ?: FACT
    }
}

/**
 * 记忆状态（六态，**没有 UNKNOWN**）。
 *
 * 与 `FactStatus` 七态（六态 + `UNKNOWN`）的差别是刻意的：
 * `UNKNOWN` 只产生于"读旧库遇到无法识别的值"这一个场景，是投影层的兜底，
 * 不是存储层的合法状态 —— 库里不允许写入 `UNKNOWN`。
 */
enum class MemoryStatus {
    /** 待用户裁决的候选。占用 `idx_mi_dedupe` 的可见区间。 */
    CANDIDATE,
    ACTIVE,
    SUPERSEDED,
    EXPIRED,
    DELETED,
    REJECTED;

    /** 只有 `ACTIVE` 是"当前为真"。 */
    val isCurrent: Boolean get() = this == ACTIVE

    /** 参与冲突配对的状态：当前值 + 待裁决候选。 */
    val isActionable: Boolean get() = this == ACTIVE || this == CANDIDATE

    /** 占用 `idx_mi_dedupe`（部分唯一索引）的状态集合。 */
    val occupiesDedupe: Boolean get() = this == ACTIVE || this == CANDIDATE

    companion object {
        fun of(raw: String?): MemoryStatus = entries.firstOrNull { it.name == raw } ?: CANDIDATE
    }
}

/**
 * 断言性质：这条记忆"凭什么可信"。
 *
 * 与 `source_type`（渠道）分工不重叠 —— 同一渠道可以是不同性质，
 * 反之亦然。迁移时**新库的 `source_type` 由这里反解出旧 4 值投影**（勘误 E-15）。
 */
enum class ConfidenceBasis {
    /** 用户明确确认或纠正过。最高档，`confidence` 固定 1.0。 */
    USER_CONFIRMED,

    /** 用户陈述，但没被二次确认。 */
    USER_STATED,

    /** 外部可核验来源（日历、系统 API）。 */
    EXTERNAL_VERIFIED,

    /** 规则抽取（正则/关键词），如取件码、金额。 */
    RULE_EXTRACTED,

    /** 多次重复观测聚合而来。 */
    REPEATED_OBSERVATION,

    /** 模型推断。受"同一槽位 MODEL_INFERRED ≤ 1"约束。 */
    MODEL_INFERRED;

    companion object {
        fun of(raw: String?): ConfidenceBasis = entries.firstOrNull { it.name == raw } ?: RULE_EXTRACTED
    }
}

/** 作用域类型。`GLOBAL` 永远可见，其余按 id 隔离。 */
enum class ScopeType {
    GLOBAL, ASSISTANT, PROJECT, CONVERSATION, TASK;

    companion object {
        fun of(raw: String?): ScopeType = entries.firstOrNull { it.name == raw } ?: GLOBAL
    }
}

/**
 * 基数：同槽位允许几个当前值。
 *
 * `MULTI` 槽（取件码、多笔账）不进冲突配对 —— 它本来就可以有多个值，
 * 报"冲突"是误报。过滤在 `MemoryStore.conflictFacts()` 的 SQL 里做，不在纯函数里。
 */
enum class Cardinality {
    SINGLE, MULTI;

    companion object {
        fun of(raw: String?): Cardinality = entries.firstOrNull { it.name == raw } ?: SINGLE
    }
}

/**
 * 起点时间的可信精度。**只管 `validFrom`，不管终点**（终点不设门槛）。
 *
 * `NONE` = 起点不可信，查询退回 `observedAt`（见 `MemoryText.LB_SQL`）。
 */
enum class TimeConfidence {
    EXACT, DAY, MONTH, YEAR, NONE;

    companion object {
        fun of(raw: String?): TimeConfidence = entries.firstOrNull { it.name == raw } ?: NONE
    }
}

/** 写入意图。`CORRECT` 走 `MemoryStore.correct()`，`CHANGE` 走 R4 系列判定。 */
enum class WriteIntent {
    NEW, CORRECT, CHANGE;

    companion object {
        fun of(raw: String?): WriteIntent = entries.firstOrNull { it.name == raw } ?: NEW
    }
}

/**
 * 来源类型（12 个正式值）。
 *
 * 按 D2 裁定**不建枚举**：`MemorySource.sourceType` 是 `String`，
 * 合法值由这里的常量 + 迁移期断言保证。理由：12 值里有 5 个是预留值、
 * 3 个当前零写入方，做成枚举会让"预留"在编译期就必须存在；
 * 而迁移是按字符串映射的，枚举只会多一层转换。
 */
object SourceTypes {
    // 渠道类（证据从哪来）
    const val USER_MESSAGE = "USER_MESSAGE"
    const val USER_CONFIRMATION = "USER_CONFIRMATION"
    const val CHAT_MESSAGE = "CHAT_MESSAGE"
    const val INBOX_NOTIFICATION = "INBOX_NOTIFICATION"
    const val INBOX_SMS = "INBOX_SMS"
    const val INBOX_SHARE = "INBOX_SHARE"
    const val AGENT_TASK = "AGENT_TASK"
    const val TOOL_RESULT = "TOOL_RESULT"
    const val EXTERNAL_API = "EXTERNAL_API"
    const val IMPORT = "IMPORT"
    const val MIGRATION = "MIGRATION"

    // 断言性质类
    const val MODEL_INFERENCE = "MODEL_INFERENCE"

    /** 12 个正式值，顺序与 C0.2 §2.3 一致。 */
    val ALL: List<String> = listOf(
        USER_MESSAGE, USER_CONFIRMATION, INBOX_NOTIFICATION, INBOX_SMS, INBOX_SHARE,
        CHAT_MESSAGE, AGENT_TASK, TOOL_RESULT, EXTERNAL_API, MODEL_INFERENCE, IMPORT, MIGRATION,
    )

    fun isValid(raw: String?): Boolean = raw != null && raw in ALL
}

/** 证据角色。一条记忆最多一个 `PRIMARY`（由 `idx_mev_primary` 保证）。 */
enum class EvidenceRole {
    PRIMARY, SUPPORTING, DERIVED;

    companion object {
        fun of(raw: String?): EvidenceRole = entries.firstOrNull { it.name == raw } ?: SUPPORTING
    }
}

// ---------------------------------------------------------------- 数据类

/** 作用域：类型 + id。`GLOBAL` 的 id 恒为空串。 */
data class MemoryScope(
    val type: ScopeType,
    val id: String = "",
) {
    companion object {
        val GLOBAL_SCOPE = MemoryScope(ScopeType.GLOBAL, "")
    }
}

/**
 * 来源引用（写入时由调用方给）。
 *
 * [type] 是**字符串**不是枚举（D2）。[refTable] / [refId] 指向载体：
 * 有 `inbox` 行时是 `"inbox"` + 行号，没有时留空 —— 这正是
 * `CHAT_MESSAGE`（有载体）与 `USER_MESSAGE`（无载体）的区别。
 */
data class SourceRef(
    val type: String,
    val refTable: String = "",
    val refId: String = "",
    val refSubId: String = "",
) {
    companion object {
        fun userMessage() = SourceRef(SourceTypes.USER_MESSAGE)
        fun chat(inboxId: Long) =
            SourceRef(SourceTypes.CHAT_MESSAGE, "inbox", inboxId.toString())
        fun notification(inboxId: Long) =
            SourceRef(SourceTypes.INBOX_NOTIFICATION, "inbox", inboxId.toString())
    }
}

/**
 * 一条记忆（40 字段，逐列对应 `zhuli_memory_item`）。
 *
 * 时间有三个维度，别混：
 * - `validFrom` / `validUntil`：**世界时间**，事实何时为真（0 = 未知）；
 * - `observedAt`：我们第一次知道；
 * - `invalidatedAt`：**信念时间**，我们何时不再认为它当前有效（0 = 仍然相信）。
 *
 * `recordedAt` 是这一行写进库的时刻，`updatedAt` 是最后一次被改的时刻。
 */
data class MemoryItem(
    val id: Long = 0L,
    val memoryType: MemoryType = MemoryType.FACT,
    val subject: String,
    val subjectKey: String,
    val predicate: String,
    val qualifierKey: String = "",
    val value: String,
    val content: String,
    val normalizedContent: String,
    val dedupeKey: String,
    val slotHash: String = "",
    val searchText: String = "",
    val status: MemoryStatus = MemoryStatus.ACTIVE,
    val cardinality: Cardinality = Cardinality.SINGLE,
    val confidence: Double = 0.5,
    val confidenceBasis: ConfidenceBasis,
    val sourceId: Long = 0L,
    val scopeType: ScopeType = ScopeType.GLOBAL,
    val scopeId: String = "",
    val sensitivity: Int = 0,
    val eventStart: Long = 0L,
    val eventEnd: Long = 0L,
    val validFrom: Long = 0L,
    val validUntil: Long = 0L,
    val observedAt: Long = 0L,
    val recordedAt: Long = 0L,
    val updatedAt: Long = 0L,
    val lastConfirmedAt: Long = 0L,
    val invalidatedAt: Long = 0L,
    val timeConfidence: TimeConfidence = TimeConfidence.NONE,
    val supersededBy: Long = 0L,
    val revision: Int = 1,
    val extractor: String = "",
    val legacyKind: String = "",
    val payloadJson: String = "",
    val deletedAt: Long = 0L,
    val preDeleteStatus: String = "",
    val timesReinforced: Int = 0,
    val timesRetrieved: Int = 0,
    val lastUsedAt: Long = 0L,
) {
    val scope: MemoryScope get() = MemoryScope(scopeType, scopeId)

    /** 同槽位判定：主体 + 谓词 + 语境（不含值）。 */
    val slot: String get() = "$subjectKey|$predicate|$qualifierKey"
}

/** 来源行（12 字段，逐列对应 `zhuli_memory_source`）。 */
data class MemorySource(
    val id: Long = 0L,
    /** 12 个正式值之一，见 [SourceTypes]。用 String 是 D2 裁定。 */
    val sourceType: String,
    val refTable: String = "",
    val refId: String = "",
    val refSubId: String = "",
    val independentKey: String,
    val excerpt: String = "",
    val contentHash: String = "",
    val trust: Int = 1,
    val capturedAt: Long = 0L,
    val createdAt: Long = 0L,
    val purgedAt: Long = 0L,
)

/** 记忆与来源的关联（6 字段，逐列对应 `zhuli_memory_evidence`）。 */
data class MemoryEvidence(
    val memoryId: Long,
    val sourceId: Long,
    val role: EvidenceRole = EvidenceRole.SUPPORTING,
    val firstSeenAt: Long = 0L,
    val lastSeenAt: Long = 0L,
    val seenCount: Int = 1,
)

/**
 * 写入草稿。C0.2 用 `draft` 这个词但没定义字段，这里补齐（`[实现补充]`）。
 *
 * [forceCandidate] 对应 `activateThreshold`：置信度不达标时强制落 `CANDIDATE`
 * 而不是 `ACTIVE`，宁可多一条待确认，也不让低置信推断悄悄变成用户的事实。
 */
data class MemoryDraft(
    val memoryType: MemoryType,
    val subject: String,
    val predicate: String,
    val value: String,
    val qualifierKey: String = "",
    /** null → 由 `MemoryPolicy` 按 `memoryType` 推导。 */
    val cardinality: Cardinality? = null,
    val basis: ConfidenceBasis,
    val confidence: Double,
    val scope: MemoryScope = MemoryScope.GLOBAL_SCOPE,
    /** 用户明确给的起点；0 = 不知道。 */
    val worldFrom: Long = 0L,
    val timeConfidence: TimeConfidence = TimeConfidence.NONE,
    val worldUntil: Long = 0L,
    val eventStart: Long = 0L,
    val eventEnd: Long = 0L,
    val source: SourceRef,
    /** 原文片段，`MemoryGuard` 会再脱敏并截 120。 */
    val excerpt: String,
    val intent: WriteIntent = WriteIntent.NEW,
    val forceCandidate: Boolean = false,
    val legacyKind: String = "",
)

// ---------------------------------------------------------------- 结果类型

/** 写入被拒的原因（`Rejected` 用）。 */
enum class RejectReason { SECRET, EMPTY_TEXT, TOO_LONG }

/** 写入被抑制的原因（`Suppressed` 用）。 */
enum class SuppressReason { TOMBSTONED, DELETED_WITHOUT_RESTORE, REJECTED_WITHOUT_RESTORE }

/**
 * 写入结果（5 个变体，不是 4 个）。
 *
 * 调用方用 `when` 穷举，不写 `else` —— 新增变体时编译期就会报错，
 * 比返回 `Int` 让调用方猜"0 是失败还是没命中"安全。
 */
sealed class InsertResult {
    /** 新增一行。 */
    data class Created(val id: Long, val status: MemoryStatus) : InsertResult()

    /** 命中已有行，追加证据并强化，不新增。 */
    data class Reinforced(val id: Long, val independentSources: Int) : InsertResult()

    /** 命中墓碑/已删/已否决，未写入。 */
    data class Suppressed(val reason: SuppressReason) : InsertResult()

    /** 内容本身不合格（敏感/空/超长），未写入。 */
    data class Rejected(val reason: RejectReason) : InsertResult()

    /**
     * 完全等价的一条已存在（同值同来源），无任何副作用。
     * [id] 是**实际命中**的既有记忆 ID：迁移器必须用它填 idMap，
     * 不能再插入后按 subject/predicate/value 模糊反查（会跨历史状态串 ID）。
     */
    data class Duplicate(val id: Long) : InsertResult()
}

/** 软删结果（3 个变体）。 */
sealed class DeleteResult {
    data class Deleted(val preStatus: String) : DeleteResult()
    data class NotDeleted(val status: MemoryStatus) : DeleteResult()
    data object NotFound : DeleteResult()
}

/** 恢复结果（5 个变体，见 C0.2 §6.9）。 */
sealed class RestoreResult {
    data class Restored(val status: MemoryStatus) : RestoreResult()

    /** 槽位已被占用，只能降级为候选。 */
    data class Demoted(val status: MemoryStatus, val conflictId: Long) : RestoreResult()

    /** 同 `dedupe_key` 的活行已存在，不需要恢复。 */
    data class AlreadyPresent(val occupantId: Long) : RestoreResult()

    /** 不是删除态，没什么可恢复的。 */
    data class NotDeleted(val status: MemoryStatus) : RestoreResult()

    data object NotFound : RestoreResult()
}
