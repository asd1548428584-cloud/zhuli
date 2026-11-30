package com.zhuli.agent

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// ---------------------------------------------------------------- 批次3：规划层

/** 计划步骤状态。 */
enum class PlanStepStatus {
    TODO,
    RUNNING,
    DONE,
    BLOCKED,
    SKIPPED,
    CANCELLED,
}

/** 计划整体状态。 */
enum class PlanStatus {
    /** 已生成、尚未经用户确认（对外安排要确认后才 ACTIVE） */
    DRAFT,
    CONFIRMED,
    /** 执行中 */
    ACTIVE,
    /** 目标变更，正在重新规划 */
    ADJUSTING,
    DONE,
    CANCELLED,
}

/** 计划中的一个子任务。 */
@Serializable
data class PlanStep(
    val id: String = "",
    val title: String = "",
    val description: String = "",
    /** 前置步骤 id 列表（拓扑序由此推导）。 */
    val dependsOn: List<String> = emptyList(),
    val status: PlanStepStatus = PlanStepStatus.TODO,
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
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
) {
    val stepById: Map<String, PlanStep>
        get() = steps.associateBy { it.id }

    /** 尚未完成的步骤（按拓扑序）。 */
    fun pendingSteps(): List<PlanStep> = steps.filter {
        it.status == PlanStepStatus.TODO || it.status == PlanStepStatus.RUNNING
    }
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
