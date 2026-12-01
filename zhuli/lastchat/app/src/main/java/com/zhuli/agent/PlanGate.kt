package com.zhuli.agent

/**
 * 批次3 二轮：**计划依赖由程序执行层强制校验**，不依赖 system prompt。
 *
 * 二轮修复的两个关键问题：
 * 1. **每个工具调用独立关联一个步骤**（[callMapping]）—— 不再"找不到匹配就默认
 *    把无关调用记到第一个 READY 步骤"上；
 * 2. **重新规划时步骤身份由程序建立**（[matchSteps]）—— 不依赖模型复用标题，
 *    结合 toolHint + 标题相似 + 依赖结构匹配旧步骤；匹配不上就保守不继承 DONE
 *    （已产生外部副作用的操作绝不能当普通未完成步骤重跑）。
 */
object PlanGate {

    /** 一个工具调用与计划步骤的关联结果。 */
    enum class CallBelonging {
        /** 属于某个可执行步骤（toolHint 精确命中） */
        MATCHED,
        /** 属于某个**不可执行**步骤 —— 必须拦截 */
        FORBIDDEN,
        /** 计划外调用（不属于任何步骤）—— 不受计划门禁约束，但受 Policy/Approval */
        UNPLANNED,
    }

    /** 调用 → 步骤关联。key = 调用 id；value = 关联到的步骤（null = UNPLANNED）。 */
    data class CallAssociation(
        val callId: String,
        val stepId: String?,
        val belonging: CallBelonging,
        /** FORBIDDEN 时的拦截原因（在 [callMapping] 里生成，调用方直接展示）。 */
        val denyReason: String = "",
    ) {
        fun reason(): String = denyReason
    }

    /**
     * **每个工具调用独立关联**。key = 调用 id。
     *
     * 规则：
     * - toolHint 与调用名**精确相等**才认为属于该步骤（不做模糊匹配 ——
     *   标题是模型生成的自然语言，模糊匹配会把无关调用记到错误的步骤上）；
     * - 命中但该步骤不可执行（前置未完成/已失败/已完成/已取消/被阻断）→ FORBIDDEN；
     * - 没命中任何步骤 → UNPLANNED（放行，但 PolicyEngine/Approval 照常约束）。
     */
    fun callMapping(plan: AgentPlan, calls: List<ToolCall>): Map<String, CallAssociation> {
        if (calls.isEmpty() || plan.steps.isEmpty()) return emptyMap()
        val blockedIds = blocked(plan)
        val out = LinkedHashMap<String, CallAssociation>()
        for (c in calls) {
            val candidates = plan.steps.filter { it.toolHint == c.name }
            if (candidates.isEmpty()) {
                out[c.id] = CallAssociation(c.id, null, CallBelonging.UNPLANNED)
                continue
            }
            // 六轮 P1：同一工具对应多个步骤时**消歧** ——
            // 只考虑"可执行且依赖满足"的候选：
            // - 恰好一个 → 匹配（"第一个 DONE、第二个依赖满足"这类场景自然落到唯一可执行者）；
            // - 多个 → **歧义阻断**（不默认选第一个，交给模型重新规划）；
            // - 零个 → 保守取第一个并 FORBIDDEN（依赖未满足/已完成/已失败等）。
            val executable = candidates.filter { s ->
                s.status.executable && s.id !in blockedIds && depsSatisfied(plan, s)
            }
            when {
                executable.size > 1 -> {
                    out[c.id] = CallAssociation(
                        c.id, null, CallBelonging.FORBIDDEN,
                        denyReason = "同一工具对应多个可执行的计划步骤，无法确定执行哪一个，已阻断（请重新规划）",
                    )
                    continue
                }
                executable.size == 1 -> {
                    out[c.id] = CallAssociation(c.id, executable[0].id, CallBelonging.MATCHED)
                    continue
                }
            }
            val step = candidates.first()
            val notExecutable = step.status == PlanStepStatus.DONE ||
                step.status == PlanStepStatus.FAILED ||
                step.status == PlanStepStatus.CANCELLED ||
                step.id in blockedIds ||
                !depsSatisfied(plan, step) // 依赖没满足（READY/PENDING 一律不算）
            out[c.id] = if (notExecutable) {
            CallAssociation(
                c.id, step.id, CallBelonging.FORBIDDEN,
                denyReason = when {
                    step.status == PlanStepStatus.DONE ->
                        "计划里的「${step.title}」已经完成，不重复执行"
                    step.status == PlanStepStatus.FAILED ->
                        "计划里的「${step.title}」已失败，需要先调整计划"
                    step.status == PlanStepStatus.CANCELLED ->
                        "计划里的「${step.title}」已取消"
                    else -> "计划里的「${step.title}」前置步骤还没完成，不能执行"
                },
            )
        } else {
            CallAssociation(c.id, step.id, CallBelonging.MATCHED)
        }
        }
        return out
    }

    /**
     * 依赖检测：返回形成环的步骤 id（空 = 无环）。DFS 三色标记，O(V+E)。
     */
    fun cycles(plan: AgentPlan): Set<String> {
        val byId = plan.stepById
        val state = HashMap<String, Int>()
        val bad = HashSet<String>()

        fun visit(id: String, stack: MutableList<String>) {
            when (state[id]) {
                1 -> {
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
        var changed = true
        while (changed) {
            changed = false
            for (s in plan.steps) {
                if (s.id in out) continue
                val depBad = s.dependsOn.any { dep ->
                    val d = byId[dep] ?: return@any true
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
     * 三轮 P1：**依赖核验** —— 只有全部 DONE 才算满足。
     * PENDING/READY/RUNNING/BLOCKED/FAILED/CANCELLED 一律不算；
     * 依赖 id 不存在 → false（保守阻断）。即使步骤状态是 READY，执行前也必须过这一关。
     */
    fun depsSatisfied(plan: AgentPlan, step: PlanStep): Boolean {
        val byId = plan.stepById
        return step.dependsOn.all { dep -> byId[dep]?.status == PlanStepStatus.DONE }
    }

    /** 当前 RUNNING 且 toolHint 命中该工具名的步骤（执行前定位）。 */
    fun runningStepForTool(plan: AgentPlan, toolName: String): PlanStep? =
        plan.steps.firstOrNull { it.status == PlanStepStatus.RUNNING && it.toolHint == toolName }

    /**
     * 当前真正可以执行的步骤（依赖全部 DONE、自身 PENDING/READY、未被阻断）。
     *
     * **二轮修复**：只有当本轮调用能精确命中某步骤的 toolHint 时才返回该步骤；
     * 找不到匹配一律返回 null（不推进任何步骤）。这样"无关的模型调用"不会被
     * 错误记到第一个 READY 步骤上。
     */
    fun currentStep(plan: AgentPlan, calls: List<ToolCall> = emptyList()): PlanStep? {
        val blockedIds = blocked(plan)
        val candidates = plan.steps.filter { s ->
            s.status.executable && s.id !in blockedIds && depsSatisfied(plan, s)
        }
        if (candidates.isEmpty()) return null
        if (calls.isEmpty()) {
            // 没有调用上下文：只有**唯一**可执行候选才推进（多个则歧义，不猜）
            return if (candidates.size == 1) candidates[0] else null
        }
        // 有调用：精确匹配 toolHint；找不到 → 不推进任何步骤（保守）
        return candidates.firstOrNull { s -> calls.any { it.name == s.toolHint } }
    }

    /** 把 PENDING 且依赖已满足的步骤标 READY。 */
    fun markReady(plan: AgentPlan, now: Long): AgentPlan {
        val byId = plan.stepById
        val blockedIds = blocked(plan)
        var changed = false
        val steps = plan.steps.map { s ->
            if (s.status == PlanStepStatus.PENDING && s.id !in blockedIds &&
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

    /** 把指定步骤置为 RUNNING（执行前落库）。 */
    fun startStep(plan: AgentPlan, stepId: String, now: Long): AgentPlan {
        var changed = false
        val steps = plan.steps.map { s ->
            when {
                s.id == stepId && (s.status == PlanStepStatus.PENDING || s.status == PlanStepStatus.READY) -> {
                    changed = true
                    s.copy(status = PlanStepStatus.RUNNING, at = now)
                }
                s.status == PlanStepStatus.RUNNING && s.id != stepId -> {
                    changed = true
                    s.copy(status = PlanStepStatus.READY)
                }
                else -> s
            }
        }
        return if (changed) plan.copy(steps = steps, updatedAt = now) else plan
    }

    /** 步骤成功：RUNNING → DONE，记录结果摘要。 */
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

    /** 把依赖失败的步骤统一标 BLOCKED。 */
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

    /**
     * 三轮 P1：**用本次调用的真实结果**同步步骤状态（不用 `steps.lastOrNull()` ——
     * 那会把上一条工具的结果误当成本次的）。
     *
     * 只有"调用名精确命中某步骤 toolHint 且该步骤处于 RUNNING"才同步 ——
     * 单纯某个工具成功 ≠ 整个步骤完成（除非该工具就是这个步骤要的工具）。
     * 结果未知（ok 无法确定）→ 不标 DONE，走 failStep 保守处理。
     *
     * @return 更新后的计划；无需更新返回原对象
     */
    fun syncStepFromResult(
        plan: AgentPlan,
        call: ToolCall,
        result: ToolResult,
        now: Long,
    ): AgentPlan {
        val running = plan.steps.firstOrNull {
            it.status == PlanStepStatus.RUNNING && it.toolHint == call.name
        } ?: return plan
        return if (result.ok) {
            completeStep(plan, running.id, result.text, now)
        } else {
            failStep(plan, running.id, result.error.ifBlank { result.text }, now)
        }
    }

    /**
     * 五轮 P1：**审批出口统一入口** —— 按 toolHint 定位本次调用所属步骤：
     * - 成功：只有 RUNNING 才标 DONE（syncStepFromResult）；
     * - 失败：从**任意非 DONE 状态**标 FAILED（审批出口时步骤可能还没被标 RUNNING，
     *   例如未知工具/参数校验在 processPlannedCall 之前就返回了）。
     */
    fun applyResult(
        plan: AgentPlan,
        call: ToolCall,
        result: ToolResult,
        now: Long,
    ): AgentPlan {
        if (result.ok) return syncStepFromResult(plan, call, result, now)
        // 六轮 P1：失败结果定位步骤 ——
        // 1) 优先 RUNNING 且 toolHint 命中的步骤（执行中的那个）；
        // 2) 否则只有一个非 DONE 候选时才标 FAILED；
        // 3) 同一工具多个非 DONE 候选且无法区分 → **保守不动**（不随便标错步骤）。
        val running = plan.steps.firstOrNull {
            it.status == PlanStepStatus.RUNNING && it.toolHint == call.name
        }
        if (running != null) return failStep(plan, running.id, result.error.ifBlank { result.text }, now)
        val candidates = plan.steps.filter {
            it.toolHint == call.name && it.status != PlanStepStatus.DONE
        }
        if (candidates.size == 1) {
            return failStep(plan, candidates[0].id, result.error.ifBlank { result.text }, now)
        }
        // 歧义（多个候选且都不是 RUNNING）→ 保守不动，步骤状态保持原样
        return plan
    }

    /** 任务终态 → 计划状态同步。 */
    fun syncWithTask(plan: AgentPlan, taskStatus: TaskStatus, now: Long, error: String = ""): AgentPlan {
        val planStatus = when (taskStatus) {
            TaskStatus.DONE -> PlanStatus.DONE
            TaskStatus.CANCELLED -> PlanStatus.CANCELLED
            TaskStatus.FAILED -> PlanStatus.ADJUSTING
            TaskStatus.PAUSED -> plan.status
            else -> plan.status
        }
        // 批次4：任务收尾时**计划不能留着没执行完的步骤**（原来只在 DONE 时改状态，
        // 步骤还停在 PENDING/READY/RUNNING —— 界面会出现"任务已完成、某步还没跑"）。
        // 处理原则：没执行的步骤标 CANCELLED 并写明原因，**绝不标 DONE**（那不是成功）。
        val steps = when {
            taskStatus == TaskStatus.DONE -> plan.steps.map {
                if (it.status.executable || it.status == PlanStepStatus.RUNNING)
                    it.copy(status = PlanStepStatus.CANCELLED, error = "任务已收尾，本步未执行", at = now)
                else it
            }
            taskStatus == TaskStatus.CANCELLED -> plan.steps.map {
                if (it.status.executable || it.status == PlanStepStatus.RUNNING)
                    it.copy(status = PlanStepStatus.CANCELLED, at = now) else it
            }
            taskStatus == TaskStatus.FAILED && error.isNotBlank() -> plan.steps.map {
                if (it.status == PlanStepStatus.RUNNING) it.copy(status = PlanStepStatus.FAILED, error = error.take(500)) else it
            }
            else -> plan.steps
        }
        return plan.copy(status = planStatus, steps = steps, updatedAt = now)
    }

    /** 进程重启后把残留 RUNNING 步骤回落 READY（RUNNING != 成功）。 */
    fun recoverRunning(plan: AgentPlan, now: Long): AgentPlan {
        if (plan.steps.none { it.status == PlanStepStatus.RUNNING }) return plan
        return plan.copy(
            steps = plan.steps.map {
                if (it.status == PlanStepStatus.RUNNING) it.copy(status = PlanStepStatus.READY, at = now) else it
            },
            updatedAt = now,
        )
    }

    /** 写操作计划被判定为影响"外部安排"（需要重新征求确认）。 */
    fun touchesExternal(plan: AgentPlan): Boolean {
        if (plan.steps.isEmpty()) return false
        val risky = Regex("(write|create|set|send|delete|remove|add|alarm|reminder|calendar|notify|book|order|pay)")
        return plan.steps.any { it.needsApproval || (it.toolHint.isNotBlank() && risky.containsMatchIn(it.toolHint)) }
    }

    // ---------------------------------------------------------------- 重新规划映射（P1-4）

    /**
     * 旧计划步骤 → 新计划步骤的可靠映射（**程序建立**，不依赖模型复用标题）。
     *
     * 匹配依据（按优先级，全部要满足才认为同一操作）：
     * 1. toolHint 相同（同一工具 = 同一操作的最强信号）；
     * 2. 且标题相似（相同 / 一方包含另一方 / 编辑距离很小）—— 排除"同工具不同操作"；
     * 3. 依赖结构一致（旧步骤的旧前置在新计划中能找到对应）—— 结构佐证。
     *
     * 都满足 → 返回旧步骤（新计划可继承 DONE 结果）；
     * 任何一条不满足 → 返回 null（**保守**：不继承 DONE，已完成步骤若可能有外部副作用
     * 就当未完成重新确认，绝不静默重跑）。
     */
    /**
     * 五轮 P1：**两阶段唯一匹配** —— 消除贪心顺序带来的歧义继承。
     *
     * 第一阶段：构建候选边（toolHint 相同 + 标题相似 + 依赖对应同一组操作）。
     * 第二阶段：只保留**双方都唯一**的候选 ——
     * - 旧步骤恰好只有一个候选新步骤；
     * - 新步骤恰好只有一个候选旧步骤；
     * 任何一侧存在多个候选 → 歧义 → 不建立映射（不继承 DONE）。
     *
     * 结果与新旧步骤的列表顺序无关（纯集合运算）。
     * 不继承 DONE ≠ 盲目重跑有外部副作用的操作：无法确认历史执行结果的步骤
     * 保持未完成，走幂等记录与审批机制，必要时暂停要求确认。
     */
    fun matchSteps(
        oldSteps: List<PlanStep>,
        newSteps: List<PlanStep>,
    ): Map<String, PlanStep> {
        val oldById = oldSteps.associateBy { it.id }
        val newById = newSteps.associateBy { it.id }
        // 第一阶段：候选边 newId -> 候选旧步骤列表
        val candidates = LinkedHashMap<String, MutableList<PlanStep>>()
        for (ns in newSteps) {
            val cands = oldSteps.filter { os ->
                os.toolHint == ns.toolHint &&
                    os.toolHint.isNotBlank() &&
                    titleSimilar(os.title, ns.title) &&
                    depsMatch(os, ns, oldById, newById)
            }
            if (cands.isNotEmpty()) candidates[ns.id] = cands.toMutableList()
        }
        // 旧步骤侧候选数（用于唯一性判定）
        val oldCandidateCount = HashMap<String, Int>()
        for (cands in candidates.values) {
            for (os in cands) oldCandidateCount.merge(os.id, 1) { a, b -> a + b }
        }
        // 第二阶段：双方唯一才映射
        val out = LinkedHashMap<String, PlanStep>()
        for ((newId, cands) in candidates) {
            if (cands.size != 1) continue              // 新步骤有多个旧候选 → 歧义
            val old = cands[0]
            if ((oldCandidateCount[old.id] ?: 0) != 1) continue // 旧步骤有多个新候选 → 歧义
            out[newId] = old
        }
        return out
    }

    /** 标题相似：相同 / 包含 / 编辑距离 <= 2（中文短句够用）。 */
    private fun titleSimilar(a: String, b: String): Boolean {
        val x = a.trim()
        val y = b.trim()
        if (x.isEmpty() || y.isEmpty()) return false
        if (x == y) return true
        if (x.contains(y) || y.contains(x)) return true
        return editDistance(x, y) <= 2
    }

    /**
     * 三轮 P1：**核对旧依赖与新依赖确实对应同一组操作**（不是只比数量）。
     * 每个旧依赖（按 toolHint 识别操作）在新计划的依赖集合里都必须有同工具对应 ——
     * 依赖变了（比如旧依赖是"查天气"、新依赖换成"查路况"）就不算同一操作。
     */
    private fun depsMatch(
        old: PlanStep,
        new: PlanStep,
        oldById: Map<String, PlanStep>,
        newById: Map<String, PlanStep>,
    ): Boolean {
        if (old.dependsOn.isEmpty() && new.dependsOn.isEmpty()) return true
        if (old.dependsOn.isEmpty() || new.dependsOn.isEmpty()) return false
        if (old.dependsOn.size != new.dependsOn.size) return false
        return old.dependsOn.all { od ->
            val oldTool = oldById[od]?.toolHint
            new.dependsOn.any { nd -> newById[nd]?.toolHint == oldTool }
        }
    }

    /** 编辑距离（Levenshtein），仅用于短标题。 */
    private fun editDistance(a: String, b: String): Int {
        if (a == b) return 0
        val m = a.length
        val n = b.length
        if (m == 0) return n
        if (n == 0) return m
        var prev = IntArray(n + 1) { it }
        for (i in 1..m) {
            val cur = IntArray(n + 1)
            cur[0] = i
            for (j in 1..n) {
                cur[j] = minOf(
                    prev[j] + 1,
                    cur[j - 1] + 1,
                    prev[j - 1] + (if (a[i - 1] == b[j - 1]) 0 else 1),
                )
            }
            prev = cur
        }
        return prev[n]
    }

    /** 从旧计划还原目标信号（重新规划/调整时沿用期限、优先级、约束）。 */
    fun signalsOf(plan: AgentPlan): GoalParser.Signals = GoalParser.Signals(
        deadline = plan.deadline,
        priority = plan.priority,
        constraints = plan.constraints,
    )
}
