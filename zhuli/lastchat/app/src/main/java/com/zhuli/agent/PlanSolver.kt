package com.zhuli.agent

import com.zhuli.core.ZhuliLog as Log
import java.util.TimeZone
import kotlinx.coroutines.runBlocking

/**
 * 批次3：把目标变成**结构化、可执行、可校验**的计划。
 *
 * 两阶段：
 * 1. [GoalParser] 启发式提取期限/优先级/约束/缺失信息（离线可用）；
 * 2. 模型生成步骤 JSON（带记忆上下文），本类做**合理性检查**后返回。
 *
 * 为什么校验必须存在：模型生成的计划经常有循环依赖、调不存在的工具、
 * 把需要确认的外部操作当成自动执行 —— "AI 生成了计划"不等于"计划合理"。
 */
class PlanSolver(
    private val router: ModelRouter,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    /** 步骤数上限：再多模型就开始编了。 */
    private val maxSteps = 8

    /** 疑似高风险工具名关键词（写/建/发/删/提醒/日历类）—— 生成方案后必须展示确认。 */
    private val riskyHint = Regex("(write|create|set|send|delete|remove|add|alarm|reminder|calendar|notify|book|order|pay)")

    data class Input(
        val goal: String,
        val signals: GoalParser.Signals = GoalParser.Signals(),
        val memoryContext: String = "",
        /** 已有步骤（重新规划时保留 DONE 的） */
        val doneStepIds: Set<String> = emptySet(),
    )

    /**
     * 生成计划。返回 null = 模型不可用/输出无法解析/校验不过 ——
     * 调用方降级为"直接执行"（简单请求不该因为规划失败而瘫痪）。
     */
    suspend fun solve(input: Input, toolNames: Set<String>): AgentPlan? {
        val prompt = buildString {
            appendLine("你是任务规划器。把用户目标拆成**可执行**的子任务，输出 JSON。")
            appendLine("格式：{\"steps\":[{\"title\":\"\",\"description\":\"\",\"dependsOn\":[]," +
                "\"toolHint\":\"\",\"acceptance\":\"\"}]}")
            appendLine("规则：")
            appendLine("- 简单请求（一步就能做完）只给 1 步；不要为「查一下快递」编出五步。")
            appendLine("- dependsOn 只能引用**前面出现过**的 title（禁止循环）。")
            appendLine("- 前置条件不足的步骤，把缺失信息写进 openQuestions，不要编造。")
            appendLine("- 涉及写操作/提醒/日历/对外承诺的工具，toolHint 如实写，调用方会强制确认。")
            if (input.signals.deadline > 0) {
                appendLine("- 期限：${fmtTime(input.signals.deadline)}，请考虑先后顺序。")
            }
            input.signals.constraints.forEach { appendLine("- 约束：$it") }
            if (input.memoryContext.isNotBlank()) {
                appendLine("--- 已有记忆（可复用，不要重复查）---")
                appendLine(input.memoryContext)
            }
            appendLine("--- 目标 ---")
            appendLine(input.goal)
        }

        val resp = try {
            router.complete(
                ModelRequest(
                    messages = listOf(AgentMessage.user(prompt)),
                    tools = emptyList(),
                    maxTokens = 1200,
                    tag = "planner",
                ),
            )
        } catch (t: Throwable) {
            Log.w(TAG, "规划模型调用失败，降级直接执行", t)
            return null
        }

        val plan = parsePlan(resp.text) ?: return null
        return validate(plan, input, toolNames)
    }

    // ---------------------------------------------------------------- 解析

    private fun parsePlan(text: String): AgentPlan? {
        // 模型爱在 JSON 前后加废话：截取第一个 { 到最后一个 }
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching {
            PlanJson.json.decodeFromString<AgentPlan>(text.substring(start, end + 1))
        }.getOrNull()?.let { p ->
            p.copy(
                goal = p.goal.ifBlank { "" },
                steps = p.steps.take(maxSteps),
            )
        }
    }

    // ---------------------------------------------------------------- 校验

    /**
     * 合理性检查（**任何一条不过就整体拒绝**，不返回半成品计划）：
     * 1. 步骤数 1..maxSteps；
     * 2. dependsOn 引用存在、只指向前面的步骤（无循环、无悬空）；
     * 3. toolHint 为空或存在于注册表（未知工具保守转 needsApproval）；
     * 4. 高风险工具 → needsApproval 强制 true；
     * 5. 重新规划时保留已 DONE 步骤（不重复执行）。
     */
    private fun validate(
        plan: AgentPlan,
        input: Input,
        toolNames: Set<String>,
    ): AgentPlan? {
        if (plan.steps.isEmpty() || plan.steps.size > maxSteps) return null

        val byTitle = LinkedHashMap<String, PlanStep>()
        val fixed = ArrayList<PlanStep>()
        for (step in plan.steps) {
            val title = step.title.trim()
            if (title.isBlank()) return null
            if (byTitle.containsKey(title)) return null // 重名 = 模型没想清楚
            val tool = step.toolHint.trim()
            val known = tool.isBlank() || toolNames.contains(tool)
            val risky = tool.isNotBlank() && riskyHint.containsMatchIn(tool)
            byTitle[title] = step.copy(
                id = title,
                title = title,
                // 未知工具：保守要求确认（宁可多问一次，不可静默调用不存在的能力）
                needsApproval = step.needsApproval || (!known && tool.isNotBlank()) || risky,
                toolHint = tool,
            )
        }

        // 依赖：只允许指向前面的步骤（拓扑序天然无环）
        val out = ArrayList<PlanStep>(byTitle.size)
        byTitle.values.forEachIndexed { i, step ->
            val deps = ArrayList<String>()
            for (d in step.dependsOn) {
                val dep = byTitle[d]
                if (dep == null || dep.title == step.title) return null // 悬空/自环
                if (byTitle.keys.indexOf(d) >= i) return null         // 后向引用 = 潜在环
                deps.add(d)
            }
            // 重新规划：已完成步骤保留状态，其余置 TODO
            val status = when {
                step.title in input.doneStepIds -> PlanStepStatus.DONE
                else -> PlanStepStatus.TODO
            }
            out.add(step.copy(dependsOn = deps, status = status))
        }

        return plan.copy(
            steps = out,
            goal = plan.goal.ifBlank { input.goal },
            deadline = plan.deadline.takeIf { it > 0 } ?: input.signals.deadline,
            priority = plan.priority.ifBlank { input.signals.priority },
            constraints = plan.constraints.ifEmpty { input.signals.constraints },
            openQuestions = plan.openQuestions.ifEmpty { input.signals.openQuestions },
            status = PlanStatus.DRAFT,
            createdAt = clock(),
            updatedAt = clock(),
        )
    }

    private fun fmtTime(ms: Long): String {
        val c = java.text.SimpleDateFormat("M月d日 HH:mm", java.util.Locale.CHINA)
            .apply { TimeZone.getDefault() }
        return c.format(ms)
    }

    companion object {
        private const val TAG = "zhuli.plan"
    }
}

/** 解析失败时的兜底标记（调用方据此降级为直接执行）。 */
val PlanSolver.Companion.NO_PLAN: AgentPlan? get() = null
