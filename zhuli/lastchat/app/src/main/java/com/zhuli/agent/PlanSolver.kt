package com.zhuli.agent

import com.zhuli.core.ZhuliLog as Log
import kotlin.coroutines.cancellation.CancellationException
import java.util.TimeZone

/**
 * 批次3 二轮：把目标变成**结构化、可执行、可校验**的计划。
 *
 * 两阶段：
 * 1. [GoalParser] 启发式提取期限/优先级/约束/缺失信息（离线可用）；
 * 2. 模型生成步骤 JSON，做**合理性检查**后返回。
 *
 * 二轮修复：
 * - **CancellationException 必须冒泡**（协程取消 ≠ 模型失败，取消后绝不能继续建计划）；
 * - **重新规划时步骤身份由程序建立**（[PlanGate.matchSteps]）：不依赖模型复用标题，
 *   已完成步骤的 DONE 结果/执行记录只在可靠匹配时继承，匹配不上保守不继承。
 */
class PlanSolver(
    private val router: ModelRouter,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val maxSteps = 8

    private val riskyHint = Regex("(write|create|set|send|delete|remove|add|alarm|reminder|calendar|notify|book|order|pay)")

    data class Input(
        val goal: String,
        val signals: GoalParser.Signals = GoalParser.Signals(),
        val memoryContext: String = "",
        /** 重新规划时传入旧步骤（程序据此建立身份映射）。 */
        val oldSteps: List<PlanStep> = emptyList(),
        /** 重新规划时已完成步骤 id（DONE）。由 [matchSteps] 推导，调用方也可直接传。 */
        val doneStepIds: Set<String> = emptySet(),
    )

    /** 生成计划。null = 模型不可用/输出无法解析/校验不过 → 调用方降级为"直接执行"。 */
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
        } catch (e: CancellationException) {
            // 二轮 P1：协程取消必须冒泡 —— 用户取消后绝不能继续建计划或启动工具。
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "规划模型调用失败，降级直接执行", t)
            return null
        }

        val plan = parsePlan(resp.text) ?: return null
        return validate(plan, input, toolNames)
    }

    /**
     * 批次4：把模型写的工具提示规整成**注册表里的工具名**。
     *
     * 实测（真实模型 xing4.1-preview）模型经常把 toolHint 写成
     * `test_read(query="hello")` 这种"名字+参数"形式。如果原样保留，
     * PlanGate 按"toolHint == 调用名"精确匹配会全部失配 → 真实调用被当成计划外调用，
     * 步骤永远标不上 DONE，最后收尾时又被报成"未执行"。
     *
     * 只在**前缀确实是注册工具**时才规整；对未知工具保持原样（继续按未知工具保守处理）。
     */
    private fun normalizeToolHint(raw: String, names: Set<String>): String {
        if (raw.isBlank() || names.contains(raw)) return raw
        val head = raw.takeWhile { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' }
        return if (head.isNotBlank() && names.contains(head)) head else raw
    }

    // ---------------------------------------------------------------- 解析

    private fun parsePlan(text: String): AgentPlan? {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching {
            PlanJson.json.decodeFromString<AgentPlan>(text.substring(start, end + 1))
        }.getOrNull()?.let { p ->
            p.copy(steps = p.steps.take(maxSteps))
        }
    }

    // ---------------------------------------------------------------- 校验

    /**
     * 合理性检查（**任何一条不过就整体拒绝**，不返回半成品计划）：
     * 1. 步骤数 1..maxSteps；
     * 2. dependsOn 引用存在、只指向前面的步骤（无循环、无悬空）；
     * 3. toolHint 为空或存在于注册表（未知工具保守转 needsApproval）；
     * 4. 高风险工具 → needsApproval 强制 true；
     * 5. **重新规划**：旧步骤 → 新步骤由 [PlanGate.matchSteps] 建立映射，
     *    可靠匹配的旧 DONE 步骤继承 DONE；匹配不上保守置 PENDING（不继承 DONE，
     *    已产生外部副作用的操作绝不能当普通未完成步骤重跑）。
     */
    private fun validate(
        plan: AgentPlan,
        input: Input,
        toolNames: Set<String>,
    ): AgentPlan? {
        if (plan.steps.isEmpty() || plan.steps.size > maxSteps) return null

        val byTitle = LinkedHashMap<String, PlanStep>()
        for (step in plan.steps) {
            val title = step.title.trim()
            if (title.isBlank()) return null
            if (byTitle.containsKey(title)) return null // 重名 = 模型没想清楚
            val tool = normalizeToolHint(step.toolHint.trim(), toolNames)
            val known = tool.isBlank() || toolNames.contains(tool)
            val risky = tool.isNotBlank() && riskyHint.containsMatchIn(tool)
            byTitle[title] = step.copy(
                id = title,
                title = title,
                needsApproval = step.needsApproval || (!known && tool.isNotBlank()) || risky,
                toolHint = tool,
            )
        }

        // 依赖：只允许指向前面的步骤（拓扑序天然无环）
        val out = ArrayList<PlanStep>(byTitle.size)
        // 三轮 P1：**只有**程序建立的可靠映射（toolHint 相同 + 标题相似 + 依赖对应
        // 同一组操作）才能继承 DONE。**不再接受 doneStepIds 直传** —— 那会绕过映射条件，
        // 让"标题相同但工具不同/依赖变了"的旧步骤错误继承 DONE。
        // doneStepIds 字段保留在 Input 里仅为兼容旧调用方，validate 一律忽略。
        // 五轮 P1：不仅继承 DONE 状态，还继承**执行结果摘要**与错误
        // （重新规划不能丢掉"这一步已经做完了、结果是什么"的历史记录）
        val mappedDone = if (input.oldSteps.isEmpty()) emptyMap()
        else PlanGate.matchSteps(
            input.oldSteps,
            byTitle.values.toList(),
        ).filterValues { it.status == PlanStepStatus.DONE }
        val oldDoneIds: Map<String, PlanStep> = mappedDone
        byTitle.values.forEachIndexed { i, step ->
            val deps = ArrayList<String>()
            for (d in step.dependsOn) {
                val dep = byTitle[d]
                if (dep == null || dep.title == step.title) return null // 悬空/自环
                if (byTitle.keys.indexOf(d) >= i) return null         // 后向引用 = 潜在环
                deps.add(d)
            }
            val matchedOld = oldDoneIds[step.id]
            val status = when {
                // 重新规划：程序映射命中且旧步骤已完成 → 继承 DONE + 结果摘要
                matchedOld != null -> PlanStepStatus.DONE
                else -> PlanStepStatus.PENDING
            }
            out.add(
                step.copy(
                    dependsOn = deps,
                    status = status,
                    result = matchedOld?.result ?: step.result,
                    error = matchedOld?.error ?: step.error,
                ),
            )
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
