package com.zhuli.agent

/**
 * 批次3 修复：**计划依赖由程序执行层强制校验**，不依赖 system prompt。
 *
 * 为什么必须放在这里：模型是可以"忘记"提示词里写过什么顺序的 —— 只要它想，
 * 就能在同一轮里先调用「订票」再调用「查天气」。提示词约束不住，只有执行层拦得住。
 *
 * 最小可靠衔接（**不假装是完整 DAG 调度**）：
 * - 步骤 → 工具调用的映射只靠 [PlanStep.toolHint] 与工具名相等；
 * - 一次模型回合最多推进**一个**步骤（turn = 一次步骤尝试），
 *   因此不需要并行调度器，也不会出现两个步骤同时 RUNNING；
 * - 没有 toolHint 的步骤是"信息/整理"类，不拦任何工具；
 * - 名字对不上任何步骤的工具调用放行（纯查询/闲聊照常），
 *   但只要它对应的是一个**依赖尚未满足**的步骤，就一律拒绝执行。
 */
object PlanGate {

    /**
     * 依赖检测：返回形成环的步骤 id（空 = 无环）。
     * 用 DFS 三色标记，O(V+E)。
     */
    fun cycles(plan: AgentPlan): Set<String> {
        val byId = plan.stepById
        val state = HashMap<String, Int>() // 0 未访问 / 1 栈上 / 2 完成
        val bad = HashSet<String>()

        fun visit(id: String, stack: MutableList<String>) {
            when (state[id]) {
                1 -> {
                    // 回边：栈上从 id 开始的那一段都在环里
                    val from = stack.indexOf(id)
                    if (from >= 0) bad.addAll(stack.subList(from, stack.size))
                    return
                }
                2 -> return
            }
            state[id] = 1
            stack.add(id)
            byId[id]?.dependsOn?.forEach { dep -> if (byId.containsKey(dep)) visit(dep, stack) }
            stack.removeAt(stack.size - 1)
            state[id] = 2
        }

        plan.steps.forEach { visit(it.id, ArrayList()) }
        return bad
    }

    /** 依赖失败（BLOCKED/FAILED/CANCELLED）的步骤：应当被阻断而不是执行。 */
    fun blocked(plan: AgentPlan): Set<String> {
        val byId = plan.stepById
        val out = LinkedHashSet<String>()
        // 反复传播到不动点：前置被阻断，下游也阻断（多级依赖）
        var changed = true
        while (changed) {
            changed = false
            for (s in plan.steps) {
                if (s.id in out) continue
                val depBad = s.dependsOn.any { dep ->
                    val d = byId[dep] ?: return@any true // 悬空依赖 = 阻断
                    d.status == PlanStepStatus.BLOCKED ||
                        d.status == PlanStepStatus.FAILED ||
                        d.status == PlanStepStatus.CANCELLED ||
                        dep in out
                }
                if (depBad) {
                    out.add(s.id)
                    changed = true
                }
            }
        }
        return out
    }

    /**
     * 当前真正可以执行的步骤（依赖全部 DONE、自身 PENDING/READY、未被阻断）。
     *
     * @param calls 本轮模型实际要调的工具：**优先选 toolHint 与之一致的步骤**，
     *        这样"标 RUNNING 的步骤"和"实际在跑的步骤"是同一个，不会把前一步错标成完成。
     */
    fun currentStep(plan: AgentPlan, calls: List<ToolCall> = emptyList()): PlanStep? {
        val byId = plan.stepById
        val blocked = blocked(plan)
        val candidates = plan.steps.filter { s ->
            s.status.executable && s.id !in blocked &&
                s.dependsOn.all { byId[it]?.status == PlanStepStatus.DONE }
        }
        if (candidates.isEmpty()) return null
        val matched = candidates.firstOrNull { s ->
            s.toolHint.isNotBlank() && calls.any { it.name == s.toolHint }
        }
        return matched ?: candidates.first()
    }

    /**
     * 把 PENDING 且依赖已满足的步骤标 READY（只是状态派生，不改变执行顺序）。
     * 返回新计划；无变化时返回原对象（调用方可据此跳过写库）。
     */
    fun markReady(plan: AgentPlan, now: Long): AgentPlan {
        val byId = plan.stepById
        val blocked = blocked(plan)
        var changed = false
        val steps = plan.steps.map { s ->
            if (s.status == PlanStepStatus.PENDING && s.id !in blocked &&
                s.dependsOn.all { byId[it]?.status == PlanStepStatus.DONE }
            ) {
                changed = true
                s.copy(status = PlanStepStatus.READY)
            } else {
                s
            }
        }
        return if (changed) plan.copy(steps = steps, updatedAt = now) else plan
    }

    /**
     * 模型这一轮想调的工具里，有哪些**违反计划依赖**。
     *
     * @return callId → 拒绝原因（调用方对这些调用返回"未执行"，不真跑）
     */
    fun violatingCalls(plan: AgentPlan, calls: List<ToolCall>): Map<String, String> {
        if (calls.isEmpty() || plan.steps.isEmpty()) return emptyMap()
        val blockedIds = blocked(plan)
        // 工具名 → 该工具所属的、当前**不可执行**的步骤
        val forbidden = HashMap<String, PlanStep>()
        for (s in plan.steps) {
            if (s.toolHint.isBlank()) continue
            val notReady = s.status == PlanStepStatus.BLOCKED ||
                s.status == PlanStepStatus.FAILED ||
                s.status == PlanStepStatus.CANCELLED ||
                s.id in blockedIds ||
                s.status == PlanStepStatus.DONE ||          // 已完成：不许重跑
                s.status == PlanStepStatus.PENDING          // 依赖还没满足
            if (notReady) forbidden[s.toolHint] = s
        }
        if (forbidden.isEmpty()) return emptyMap()

        val out = HashMap<String, String>()
        for (c in calls) {
            val step = forbidden[c.name] ?: continue
            out[c.id] = when (step.status) {
                PlanStepStatus.DONE -> "计划里的「${step.title}」已经完成，不重复执行"
                PlanStepStatus.BLOCKED -> "计划里的「${step.title}」被阻断（前置未成功），不能执行"
                PlanStepStatus.FAILED -> "计划里的「${step.title}」已失败，需要先调整计划"
                PlanStepStatus.CANCELLED -> "计划里的「${step.title}」已取消"
                else -> "计划里的「${step.title}」前置步骤还没完成，不能执行"
            }
        }
        return out
    }

    /** 把指定步骤置为 RUNNING（执行前落库）。 */
    fun startStep(plan: AgentPlan, stepId: String, now: Long): AgentPlan {
        var changed = false
        val steps = plan.steps.map { s ->
            when {
                s.id == stepId && (s.status == PlanStepStatus.PENDING || s.status == PlanStepStatus.READY) -> {
                    changed = true
                    s.copy(status = PlanStepStatus.RUNNING, at = now)
                }
                // 同一时刻只允许一个 RUNNING：其它残留的 RUNNING（上次异常退出）先回落 READY
                s.status == PlanStepStatus.RUNNING && s.id != stepId -> {
                    changed = true
                    s.copy(status = PlanStepStatus.READY)
                }
                else -> s
            }
        }
        return if (changed) plan.copy(steps = steps, updatedAt = now) else plan
    }

    /** 步骤成功：RUNNING → DONE，并记录结果摘要。 */
    fun completeStep(plan: AgentPlan, stepId: String, result: String, now: Long): AgentPlan {
        var changed = false
        val steps = plan.steps.map { s ->
            if (s.id == stepId && s.status != PlanStepStatus.DONE) {
                changed = true
                s.copy(status = PlanStepStatus.DONE, result = result.take(500), error = "", at = now)
            } else {
                s
            }
        }
        return if (changed) plan.copy(steps = steps, updatedAt = now) else plan
    }

    /** 步骤失败：RUNNING → FAILED，下游依赖全部 BLOCKED。 */
    fun failStep(plan: AgentPlan, stepId: String, error: String, now: Long): AgentPlan {
        val failed = plan.steps.map { s ->
            if (s.id == stepId) s.copy(status = PlanStepStatus.FAILED, error = error.take(500), at = now) else s
        }
        val cascaded = cascadeBlocked(plan.copy(steps = failed, updatedAt = now), now)
        return cascaded.copy(
            status = if (cascaded.status == PlanStatus.ACTIVE) PlanStatus.ADJUSTING else cascaded.status,
        )
    }

    /** 把依赖失败的步骤统一标 BLOCKED（不动已完成/已失败的步骤）。 */
    fun cascadeBlocked(plan: AgentPlan, now: Long): AgentPlan {
        val blockedIds = blocked(plan)
        if (blockedIds.isEmpty()) return plan
        var changed = false
        val steps = plan.steps.map { s ->
            if (s.id in blockedIds &&
                (s.status == PlanStepStatus.PENDING || s.status == PlanStepStatus.READY ||
                    s.status == PlanStepStatus.RUNNING)
            ) {
                changed = true
                s.copy(status = PlanStepStatus.BLOCKED, error = "前置步骤未成功", at = now)
            } else {
                s
            }
        }
        return if (changed) plan.copy(steps = steps, updatedAt = now) else plan
    }

    /** 任务终态 → 计划状态同步（DONE/CANCELLED/FAILED 时未完成步骤统一收尾）。 */
    fun syncWithTask(plan: AgentPlan, taskStatus: TaskStatus, now: Long, error: String = ""): AgentPlan {
        val planStatus = when (taskStatus) {
            // 任务正常结束 = 计划结束（剩余未执行步骤由执行层的 DONE 同步保证不会残留）
            TaskStatus.DONE -> PlanStatus.DONE
            TaskStatus.CANCELLED -> PlanStatus.CANCELLED
            TaskStatus.FAILED -> PlanStatus.ADJUSTING
            TaskStatus.PAUSED -> plan.status // 暂停不改计划状态：恢复后接着跑
            else -> plan.status
        }
        val steps = if (taskStatus == TaskStatus.CANCELLED) {
            plan.steps.map {
                if (it.status.executable || it.status == PlanStepStatus.RUNNING)
                    it.copy(status = PlanStepStatus.CANCELLED, at = now) else it
            }
        } else if (taskStatus == TaskStatus.FAILED && error.isNotBlank()) {
            plan.steps.map {
                if (it.status == PlanStepStatus.RUNNING) it.copy(status = PlanStepStatus.FAILED, error = error.take(500)) else it
            }
        } else {
            plan.steps
        }
        return plan.copy(status = planStatus, steps = steps, updatedAt = now)
    }

    /**
     * 批次3：进程重启/异常退出后的步骤状态修复。
     *
     * **RUNNING 不等于成功** —— 上次执行到一半的步骤必须回落到 READY 重新尝试，
     * 否则它既不是 DONE（不满足下游依赖）也不会被 [currentStep] 选中，计划永远卡住。
     */
    fun recoverRunning(plan: AgentPlan, now: Long): AgentPlan {
        if (plan.steps.none { it.status == PlanStepStatus.RUNNING }) return plan
        return plan.copy(
            steps = plan.steps.map {
                if (it.status == PlanStepStatus.RUNNING) it.copy(status = PlanStepStatus.READY, at = now) else it
            },
            updatedAt = now,
        )
    }

    /** 从旧计划还原目标信号（重新规划/调整时沿用期限、优先级、约束）。 */
    fun signalsOf(plan: AgentPlan): GoalParser.Signals = GoalParser.Signals(
        deadline = plan.deadline,
        priority = plan.priority,
        constraints = plan.constraints,
    )

    /**
     * 计划是否影响"外部安排"（需要重新征求确认）。
     * 判断依据：有 needsApproval 的步骤，或工具名像写操作。
     */
    fun touchesExternal(plan: AgentPlan): Boolean {
        if (plan.steps.isEmpty()) return false
        val risky = Regex("(write|create|set|send|delete|remove|add|alarm|reminder|calendar|notify|book|order|pay)")
        return plan.steps.any { it.needsApproval || (it.toolHint.isNotBlank() && risky.containsMatchIn(it.toolHint)) }
    }
}
