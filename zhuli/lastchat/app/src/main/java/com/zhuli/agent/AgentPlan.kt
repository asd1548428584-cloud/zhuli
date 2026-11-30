package com.zhuli.agent

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// ---------------------------------------------------------------- 批次3：规划层

/**
 * 计划步骤状态（批次3 修复：补齐 README/FAILED/CANCELLED，让状态能真实反映执行结果）。
 *
 * 流转：
 * ```
 * PENDING ──(依赖满足)──> READY ──(开始执行)──> RUNNING ──(成功)──> DONE
 *    │                                            └──(失败)──> FAILED
 *    ├──(前置失败/取消)──> BLOCKED
 *    └──(计划被取消)────> CANCELLED
 * ```
 * **只有 DONE 才算满足依赖**；BLOCKED/FAILED/CANCELLED 都不满足，依赖方随之 BLOCKED。
 */
enum class PlanStepStatus {
    /** 等待中（依赖未满足或尚未轮到） */
    PENDING,
    /** 依赖已满足，可以执行 */
    READY,
    /** 正在执行 */
    RUNNING,
    /** 实际执行成功（唯一能满足下游依赖的状态） */
    DONE,
    /** 依赖失败 / 执行条件不满足，被程序阻断 */
    BLOCKED,
    /** 这一步自身执行失败 */
    FAILED,
    /** 计划被取消，这一步不再执行 */
    CANCELLED;

    val satisfied: Boolean get() = this == DONE
    val terminal: Boolean get() = this == DONE || this == FAILED || this == CANCELLED
    val executable: Boolean get() = this == PENDING || this == READY
}

/** 计划整体状态。 */
enum class PlanStatus {
    /** 已生成、尚未经用户确认（对外安排要确认后才 ACTIVE） */
    DRAFT,
    /** 有关键缺失信息，必须先问用户；用户回答前不可执行 */
    WAITING_INFO,
    /** 用户已确认（外部安排已告知），但执行尚未开始 */
    CONFIRMED,
    /** 执行中 */
    ACTIVE,
    /** 目标变更，正在重新规划 */
    ADJUSTING,
    DONE,
    /** 用户拒绝执行这个计划（终态，不可恢复执行） */
    REJECTED,
    CANCELLED;

    /** 可执行的状态：只有确认过或正在跑的才能真动手。 */
    val runnable: Boolean get() = this == CONFIRMED || this == ACTIVE
    val terminal: Boolean get() = this == DONE || this == REJECTED || this == CANCELLED
}

/** 计划中的一个子任务。 */
@Serializable
data class PlanStep(
    val id: String = "",
    val title: String = "",
    val description: String = "",
    /** 前置步骤 id 列表（拓扑序由此推导）。 */
    val dependsOn: List<String> = emptyList(),
    val status: PlanStepStatus = PlanStepStatus.PENDING,
    /** 需要的工具名（空 = 纯整理/信息类，不执行工具） */
    val toolHint: String = "",
    /** 该步骤是否涉及高风险操作（生成方案后必须展示并确认） */
    val needsApproval: Boolean = false,
    /** 预计耗时（分钟）；没有依据时留 0，不编造 */
    val estMinutes: Int = 0,
    /** 完成条件 / 验收标准 */
    val acceptance: String = "",
    /** 执行结果摘要 */
    val result: String = "",
    val error: String = "",
    /** 是否已经向用户确认过（外部安排变更时用来判断要不要重新确认） */
    val confirmedExternally: Boolean = false,
    val at: Long = 0L,
)

/** 结构化计划：目标 → 子任务 → 依赖 → 状态。 */
@Serializable
data class AgentPlan(
    val version: Int = 1,
    val goal: String = "",
    val steps: List<PlanStep> = emptyList(),
    /** 明确期限（epoch ms；0 = 无期限） */
    val deadline: Long = 0L,
    val priority: String = "normal",
    /** 约束（本地、别花钱、不联网…） */
    val constraints: List<String> = emptyList(),
    /** 关键缺失信息：非空时先问用户，不擅自假设 */
    val openQuestions: List<String> = emptyList(),
    val status: PlanStatus = PlanStatus.DRAFT,
    /** 已自动调整计划的次数（防止失败步骤无限重试） */
    val adjustCount: Int = 0,
    /** 用户拒绝原因（REJECTED 时记录） */
    val rejectReason: String = "",
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
) {
    val stepById: Map<String, PlanStep>
        get() = steps.associateBy { it.id }

    /** 尚未完成的步骤（PENDING/READY/RUNNING，按原顺序）。 */
    fun pendingSteps(): List<PlanStep> = steps.filter { it.status.executable || it.status == PlanStepStatus.RUNNING }

    val allDone: Boolean get() = steps.isNotEmpty() && steps.all { it.status == PlanStepStatus.DONE }
}

/** 目标解析结果：从自然语言里提取结构化信息（启发式，离线可用）。 */
data class ParsedGoal(
    val raw: String,
    val deadline: Long = 0L,
    val priority: String = "normal",
    val constraints: List<String> = emptyList(),
    val openQuestions: List<String> = emptyList(),
)

object PlanJson {
    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun encode(plan: AgentPlan): String = json.encodeToString(plan)

    fun decode(raw: String?): AgentPlan? =
        runCatching { if (raw.isNullOrBlank()) null else json.decodeFromString<AgentPlan>(raw) }
            .getOrNull()
}
