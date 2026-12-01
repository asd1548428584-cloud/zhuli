package com.zhuli.agent

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// ---------------------------------------------------------------- 批次3：规划层

/**
 * 计划步骤状态。
 *
 * 流转：
 * ```
 * PENDING ──(依赖满足)──> READY ──(开始执行)──> RUNNING ──(成功)──> DONE
 *    │                                            └──(失败)──> FAILED
 *    ├──(前置失败/取消)──> BLOCKED
 *    └──(计划被取消)────> CANCELLED
 * ```
 * **只有 DONE 才算满足依赖**；BLOCKED/FAILED/CANCELLED 都不满足，依赖方随之 BLOCKED。
 *
 * 兼容（批次3 二轮）：`TODO`/`SKIPPED` 是 v1 持久化的旧枚举值，由 [PlanJson] 宽松解码
 * 映射 —— `TODO→PENDING`、`SKIPPED→BLOCKED`（跳过不是完成，保守按阻断处理）。
 */
enum class PlanStepStatus {
    PENDING,
    READY,
    RUNNING,
    DONE,
    BLOCKED,
    FAILED,
    CANCELLED;

    val satisfied: Boolean get() = this == DONE
    val terminal: Boolean get() = this == DONE || this == FAILED || this == CANCELLED
    val executable: Boolean get() = this == PENDING || this == READY
}

/** 计划整体状态。 */
enum class PlanStatus {
    DRAFT,
    WAITING_INFO,
    CONFIRMED,
    ACTIVE,
    ADJUSTING,
    DONE,
    REJECTED,
    CANCELLED;

    val runnable: Boolean get() = this == CONFIRMED || this == ACTIVE
    val terminal: Boolean get() = this == DONE || this == REJECTED || this == CANCELLED

    /**
     * 批次4：**计划门禁是否仍然生效**。
     *
     * CONFIRMED / ACTIVE / ADJUSTING 都表示「用户已经确认过这份计划，它仍是执行的依据」。
     * ADJUSTING（某一步失败、正在等调整）**必须继续门禁** —— 否则失败之后剩余调用会被
     * 当成"计划外调用"直接放行，越过依赖检查执行下游步骤（批次4 修复的 P1：
     * 三个工具里第二个被拒，第三个不得越过依赖继续跑）。
     *
     * 与 [runnable] 的区别：runnable 只回答"能不能立刻执行"，不含调整中。
     */
    val gating: Boolean get() = this == CONFIRMED || this == ACTIVE || this == ADJUSTING
}

/** 计划中的一个子任务。 */
@Serializable
data class PlanStep(
    val id: String = "",
    val title: String = "",
    val description: String = "",
    val dependsOn: List<String> = emptyList(),
    val status: PlanStepStatus = PlanStepStatus.PENDING,
    /** 需要的工具名（空 = 纯整理/信息类，不执行工具） */
    val toolHint: String = "",
    val needsApproval: Boolean = false,
    val estMinutes: Int = 0,
    val acceptance: String = "",
    val result: String = "",
    val error: String = "",
    val confirmedExternally: Boolean = false,
    val at: Long = 0L,
)

/** 结构化计划：目标 → 子任务 → 依赖 → 状态。 */
@Serializable
data class AgentPlan(
    val version: Int = 1,
    val goal: String = "",
    val steps: List<PlanStep> = emptyList(),
    val deadline: Long = 0L,
    val priority: String = "normal",
    val constraints: List<String> = emptyList(),
    val openQuestions: List<String> = emptyList(),
    val status: PlanStatus = PlanStatus.DRAFT,
    val adjustCount: Int = 0,
    val rejectReason: String = "",
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
) {
    val stepById: Map<String, PlanStep>
        get() = steps.associateBy { it.id }

    fun pendingSteps(): List<PlanStep> =
        steps.filter { it.status.executable || it.status == PlanStepStatus.RUNNING }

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

    /**
     * 宽松解码（批次3 二轮 P1）：**兼容历史已持久化的计划 JSON**。
     *
     * v1 的持久化格式用 `TODO`/`SKIPPED` 做步骤状态，`PlanStatus` 也可能有旧值；
     * kotlinx.serialization 遇到未知枚举值会抛异常 → 旧实现直接返回 null，
     * 升级后历史计划**整份丢失**，连"待用户确认"的保护都没了。
     *
     * 现在：先把 JSON 树里的枚举字符串**就地修正**成新枚举（未知值保守处理），
     * 再走正常解码 —— 旧计划的目标/步骤/依赖/审批标记/完成结果/时间全部保留。
     *
     * 保守规则（绝不静默变成可执行）：
     * - 步骤 `TODO` → `PENDING`；`SKIPPED` → `BLOCKED`（跳过 ≠ 完成）；
     * - 步骤未知状态 → `PENDING`（不可执行，需重新确认）；
     * - 计划状态未知 → `DRAFT`；若原状态是 CONFIRMED/ACTIVE（可执行）但发生了降级，
     *   一律回落 `DRAFT` —— **未确认的历史计划绝不因迁移自动执行**。
     */
    fun decode(raw: String?): AgentPlan? {
        if (raw.isNullOrBlank()) return null
        val lenient = Json { ignoreUnknownKeys = true; isLenient = true; encodeDefaults = true }
        val tree = runCatching { lenient.parseToJsonElement(raw) }.getOrNull() ?: return null
        val fixed = fixLegacyEnums(tree)
        // 显式 serializer：成员函数 decodeFromJsonElement(deserializer, element) 会遮蔽
        // reified 扩展（编译报参数错），直接给 serializer 最稳
        return runCatching { json.decodeFromJsonElement(AgentPlan.serializer(), fixed) }.getOrNull()
    }

    /** 旧步骤状态 → 新步骤状态；未知返回 null（调用方保守处理）。 */
    private fun legacyStepStatus(raw: String?): PlanStepStatus? = when (raw?.trim()?.lowercase()) {
        "pending" -> PlanStepStatus.PENDING
        "ready" -> PlanStepStatus.READY
        "running" -> PlanStepStatus.RUNNING
        "done" -> PlanStepStatus.DONE
        "blocked" -> PlanStepStatus.BLOCKED
        "failed" -> PlanStepStatus.FAILED
        "cancelled" -> PlanStepStatus.CANCELLED
        // v1 旧枚举
        "todo" -> PlanStepStatus.PENDING
        "skipped" -> PlanStepStatus.BLOCKED
        else -> null
    }

    /** 旧计划状态 → 新计划状态；未知返回 null。 */
    private fun legacyPlanStatus(raw: String?): PlanStatus? = when (raw?.trim()?.lowercase()) {
        "draft" -> PlanStatus.DRAFT
        "waiting_info", "waitinginfo", "waiting-info" -> PlanStatus.WAITING_INFO
        "confirmed" -> PlanStatus.CONFIRMED
        "active" -> PlanStatus.ACTIVE
        "adjusting" -> PlanStatus.ADJUSTING
        "done" -> PlanStatus.DONE
        "rejected" -> PlanStatus.REJECTED
        "cancelled" -> PlanStatus.CANCELLED
        else -> null
    }

    /**
     * 就地修正 JSON 树里的枚举字符串（返回新的 JsonObject —— JsonObject 不可变）。
     * 若发生"可执行状态被降级"，计划级 status 保守回落 DRAFT。
     */
    private fun fixLegacyEnums(tree: kotlinx.serialization.json.JsonElement): JsonObject {
        if (tree !is JsonObject) return JsonObject(emptyMap())
        val out = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
        tree.forEach { (k, v) -> out[k] = v }

        // 计划级状态
        val planRaw = out["status"]?.let { it as? JsonPrimitive }?.contentOrNull()
        val planFixed = legacyPlanStatus(planRaw)
        out["status"] = JsonPrimitive(
            if (planFixed != null) planFixed.name
            else PlanStatus.DRAFT.name,
        )

        // 步骤级状态
        val steps = out["steps"]
        if (steps is JsonArray) {
            val fixedSteps = ArrayList<kotlinx.serialization.json.JsonElement>()
            var stepDowngraded = false
            for (el in steps) {
                if (el !is JsonObject) {
                    fixedSteps.add(el)
                    continue
                }
                val s = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
                el.forEach { (k, v) -> s[k] = v }
                val rawStatus = s["status"]?.let { it as? JsonPrimitive }?.contentOrNull()
                val mapped = legacyStepStatus(rawStatus)
                s["status"] = JsonPrimitive(
                    if (mapped != null) mapped.name
                    else {
                        stepDowngraded = true
                        PlanStepStatus.PENDING.name
                    },
                )
                fixedSteps.add(JsonObject(s))
            }
            out["steps"] = JsonArray(fixedSteps)
            // 步骤有未知状态且计划处于可执行态 → 保守回落 DRAFT
            if (stepDowngraded) {
                val cur = out["status"]?.let { it as? JsonPrimitive }?.contentOrNull()
                if (cur == PlanStatus.CONFIRMED.name || cur == PlanStatus.ACTIVE.name) {
                    out["status"] = JsonPrimitive(PlanStatus.DRAFT.name)
                }
            }
        }
        return JsonObject(out)
    }
}

private fun JsonPrimitive.contentOrNull(): String? = content
