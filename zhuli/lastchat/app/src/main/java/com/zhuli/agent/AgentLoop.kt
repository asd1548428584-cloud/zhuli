package com.zhuli.agent

import com.zhuli.agent.ModelError.Kind
import com.zhuli.core.ZhuliLog as Log
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException
import java.util.UUID

/** 一轮运行的结果。注意 [Suspended] 不是失败，是「等人」，状态已经落库。 */
sealed class RunOutcome {
    data class Completed(val task: AgentTask) : RunOutcome()
    data class Suspended(val task: AgentTask, val call: ToolCall, val risk: Risk, val reason: String) : RunOutcome()
    /** 到了步数/时间上限，任务还在，可以继续 —— 不是失败。 */
    data class Paused(val task: AgentTask, val reason: String) : RunOutcome()
    data class Failed(val task: AgentTask, val error: String) : RunOutcome()
    data class Cancelled(val task: AgentTask) : RunOutcome()
    data class AlreadyActive(val task: AgentTask) : RunOutcome()
}

/**
 * C3：Agent 的长期记忆上下文提供者（**纯 JVM 接口**，生产实现见 ZhuliAgentRuntime）。
 *
 * 刻意做成接口 + 默认 null：AgentLoop 不依赖 Android / Room / 具体仓库，
 * 没有注入时行为与改造前完全一致（旧测试零改动）。
 */
fun interface MemoryContextProvider {
    /**
     * @param query 用户当前这句话（goal）
     * @param recentGoals 同一会话最近几条用户消息（用于识别代词/简称/连续追问）
     * @return 注入文本（空串表示不注入）；实现方负责记录「哪些记忆被用过」
     */
    suspend fun contextFor(query: String, recentGoals: List<String>, now: Long): String
}

/**
 * Agent 主循环。批次 B 把它从「能跑通」加固到「并发、取消、审批恢复都可靠」。
 *
 * 批次 B 的四条硬约束：
 * 1. 状态迁移必须过 [TaskStatus.canMoveTo] 和存储层 CAS，非法跳转不生效；
 * 2. 每次进入循环、每次模型调用前、每次工具执行前后都检查取消/暂停；
 * 3. 审批绑定具体调用指纹并带过期时间，重复批准、旧批准、串任务批准一律拒绝；
 * 4. 上下文按完整的 assistant + tool 组裁剪，不把 tool call 和 tool result 拆开。
 */
class AgentLoop(
    private val router: ModelRouter,
    private val tools: ToolRegistry,
    private val store: AgentStore,
    private val policy: PolicyEngine,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val maxSteps: Int = 8,
    private val hardStepCap: Int = 24,
    private val maxWallClockMs: Long = 4 * 60_000L,
    private val toolTimeoutMs: Long = 25_000L,
    /** 批次4：单次模型调用超时。挂住的后端不能让任务永远 RUNNING。 */
    private val modelTimeoutMs: Long = 120_000L,
    private val onEvent: (String) -> Unit = {},
    /** C3：长期记忆注入；null = 不注入（旧行为）。 */
    private val memoryContext: MemoryContextProvider? = null,
    /** 批次3：规划器；null = 不起规划（旧行为：直接执行）。 */
    private val planner: PlanSolver? = null,
) {

    companion object {
        const val DEDUPE_WINDOW_MS = 30L * 60 * 1000

        /** 一轮最多执行 3 个调用；剩余的会记录成"未执行"，不会静默丢弃。 */
        private const val MAX_CALLS_PER_TURN = 3

        /** 上下文最多保留 12 个完整消息组（含 assistant 与它的全部 tool 结果）。 */
        internal const val MAX_CONTEXT_GROUPS = 12

        /** C3：记忆检索时沿用最近几条同会话用户消息（识别简称/代词/连续追问）。 */
        internal const val MEMORY_HISTORY_GOALS = 3

        /** 批次3：计划自动调整次数上限（失败步骤不能被无限重试）。 */
        internal const val MAX_PLAN_ADJUST = 2

        private val DEGRADABLE = setOf(Kind.NETWORK, Kind.TRANSIENT, Kind.FATAL, Kind.UNAVAILABLE)
    }

    /** 新任务入口。[sessionId] 决定并发隔离域：同一会话串行，不同会话并行。 */
    suspend fun start(
        goal: String,
        origin: String = "chat",
        dedupeKey: String = "",
        localOnly: Boolean = false,
        sessionId: String = "",
    ): RunOutcome {
        val now = clock()
        val key = dedupeKey.ifBlank { goal.trim() }
        if (key.isNotBlank()) {
            val existing = store.findActiveByDedupeKey(
                key, now - DEDUPE_WINDOW_MS, sessionId = sessionId, origin = origin,
            )
            if (existing != null) {
                onEvent("同目标任务已在执行，复用 ${existing.id.take(8)}")
                return RunOutcome.AlreadyActive(existing)
            }
        }
        val task = store.create(
            AgentTask(
                id = UUID.randomUUID().toString(),
                goal = goal.trim(),
                status = TaskStatus.PENDING,
                createdAt = now,
                updatedAt = now,
                dedupeKey = key,
                origin = origin,
                localOnly = localOnly,
                sessionId = sessionId,
                phase = "CREATED",
            )
        )
        store.appendStep(AgentStep(taskId = task.id, seq = 0, kind = StepKind.GOAL, content = goal, at = now))
        policy.beginRound(now)
        return run(task.id)
    }

    // ------------------------------------------------ 批次3：规划层（修复版）

    /** 规划入口的统一返回。 */
    sealed class StartOutcome {
        /** 已生成计划，等用户确认 */
        data class Planned(val plan: AgentPlan, val task: AgentTask) : StartOutcome()
        /** 计划有关键缺失信息，必须先问用户；回答前不执行任何工具 */
        data class NeedsInfo(val plan: AgentPlan, val task: AgentTask) : StartOutcome()
        /** 未规划 / 规划失败 → 已经直接执行，结果在这里 */
        data class Ran(val outcome: RunOutcome) : StartOutcome()
    }

    /**
     * 批次3 修复（P1）：**唯一**的"规划 + 执行"入口。
     *
     * 旧实现有两个致命问题：`planGoal` 先建 PENDING 任务，规划失败后调用方再走 `start()`，
     * 而 `start()` 的去重会把刚建的任务当成"同目标任务已在执行"直接返回 AlreadyActive ——
     * 任务既没执行也没失败，永远卡在 PENDING。现在：
     *
     * - 任务只创建**一次**；规划失败就在这个任务上直接 `run(taskId)`（不再过 start 的去重）；
     * - 规划成功但有 openQuestions → 计划转 WAITING_INFO，任务停在 PENDING(phase=AWAIT_INFO)，
     *   用户回答前**不执行任何工具**；
     * - 规划成功且信息齐 → 计划 DRAFT，交调用方展示确认；
     * - 去重语义与 [start] 完全一致（dedupeKey + 窗口 + 会话 + 来源）。
     *
     * @param wantPlan false = 明确不规划（简单请求），直接执行
     */
    suspend fun startWithPlanning(
        goal: String,
        origin: String = "chat",
        dedupeKey: String = "",
        localOnly: Boolean = false,
        sessionId: String = "",
        wantPlan: Boolean = true,
    ): StartOutcome {
        val now = clock()
        val key = dedupeKey.ifBlank { goal.trim() }
        if (key.isNotBlank()) {
            val existing = store.findActiveByDedupeKey(
                key, now - DEDUPE_WINDOW_MS, sessionId = sessionId, origin = origin,
            )
            if (existing != null) {
                onEvent("同目标任务已在执行，复用 ${existing.id.take(8)}")
                return StartOutcome.Ran(RunOutcome.AlreadyActive(existing))
            }
        }

        val task = store.create(
            AgentTask(
                id = UUID.randomUUID().toString(),
                goal = goal.trim(),
                status = TaskStatus.PENDING,
                createdAt = now,
                updatedAt = now,
                dedupeKey = key,
                origin = origin,
                localOnly = localOnly,
                sessionId = sessionId,
                phase = "PLANNING",
            )
        )
        store.appendStep(AgentStep(taskId = task.id, seq = 0, kind = StepKind.GOAL, content = goal, at = now))

        // 不需要规划 / 没有规划器：直接执行这个任务（**不走 start() 的去重**）
        if (!wantPlan || planner == null) {
            return StartOutcome.Ran(run(task.id))
        }

        val plan = try {
            planner.solve(
                PlanSolver.Input(
                    goal = goal,
                    signals = GoalParser.parse(goal, now, store.recentGoals(sessionId, 3)),
                    memoryContext = memoryContext?.contextFor(goal, store.recentGoals(sessionId, 3), now) ?: "",
                    doneStepIds = emptySet(),
                ),
                toolNames = tools.names(),
            )
        } catch (e: CancellationException) {
            // 取消必须冒泡，但绝不能留下"看似在处理"的任务
            markCancelled(task.id, "规划阶段被取消")
            throw e
        } catch (t: Throwable) {
            onEvent("规划异常（${t.message ?: t.javaClass.simpleName}），直接执行")
            null
        }

        if (plan == null) {
            // P1 修复：降级 = 在**同一个任务**上直接跑，绝不再过 start() 去重
            store.appendStep(note(task.id, "规划未生成（模型不可用或输出不合法），改为直接执行。"))
            return StartOutcome.Ran(run(task.id))
        }

        if (plan.steps.isEmpty()) {
            store.appendStep(note(task.id, "规划结果为空，改为直接执行。"))
            return StartOutcome.Ran(run(task.id))
        }

        val needsInfo = plan.openQuestions.isNotEmpty()
        val stored = plan.copy(status = if (needsInfo) PlanStatus.WAITING_INFO else PlanStatus.DRAFT)
        store.setPlan(task.id, stored)
        store.appendStep(
            AgentStep(
                taskId = task.id, seq = store.stepsCount(task.id), kind = StepKind.NOTE,
                content = if (needsInfo) "计划（${stored.steps.size} 步）需要用户补充信息"
                else "计划（${stored.steps.size} 步）等待用户确认",
                at = clock(),
            )
        )
        val latest = store.get(task.id) ?: task
        return if (needsInfo) StartOutcome.NeedsInfo(stored, latest) else StartOutcome.Planned(stored, latest)
    }

    /**
     * 批次3：用户确认计划后执行。
     *
     * 边界：
     * - 计划是 WAITING_INFO（还有 openQuestions）时**拒绝执行**，必须先补信息；
     * - 计划已 REJECTED/CANCELLED/DONE（终态）时不再执行；
     * - 重复确认幂等：已在跑 → AlreadyActive，已完成 → Completed。
     */
    suspend fun confirmPlan(taskId: String): RunOutcome {
        val task = store.get(taskId) ?: return RunOutcome.Failed(
            AgentTask(id = taskId, goal = "", status = TaskStatus.FAILED), "任务不存在"
        )
        val plan = store.getPlan(taskId) ?: return run(taskId) // 无计划：直接执行
        when {
            plan.status == PlanStatus.WAITING_INFO -> return RunOutcome.Failed(
                task, "这个计划还有需要你补充的信息，先回答上面的问题我再做。"
            )
            plan.status == PlanStatus.REJECTED -> return RunOutcome.Cancelled(task)
            plan.status == PlanStatus.CANCELLED -> return RunOutcome.Cancelled(task)
            plan.status == PlanStatus.DONE -> return RunOutcome.Completed(task)
            plan.status == PlanStatus.ACTIVE -> return RunOutcome.AlreadyActive(task)
        }
        val confirmed = plan.copy(
            status = PlanStatus.ACTIVE,
            steps = PlanGate.markReady(plan, clock()).steps,
            updatedAt = clock(),
        )
        store.setPlan(taskId, confirmed)
        store.appendStep(note(taskId, "用户确认了计划，开始执行"))
        return run(taskId)
    }

    /**
     * 批次3：用户拒绝计划（明确表达"别做/取消"）。
     * 计划 → REJECTED（终态，不会再出现在待确认队列）；任务 → CANCELLED。
     */
    fun rejectPlan(taskId: String, reason: String = "用户拒绝了这个计划"): AgentTask? {
        val task = store.get(taskId) ?: return null
        val plan = store.getPlan(taskId)
        if (plan != null && !plan.status.terminal) {
            val now = clock()
            store.setPlan(
                taskId,
                plan.copy(
                    status = PlanStatus.REJECTED,
                    rejectReason = reason.take(200),
                    updatedAt = now,
                    steps = plan.steps.map {
                        if (it.status.executable || it.status == PlanStepStatus.RUNNING)
                            it.copy(status = PlanStepStatus.CANCELLED, at = now) else it
                    },
                ),
            )
            store.appendStep(note(taskId, "用户拒绝了这个计划：$reason"))
        }
        return cancel(taskId, reason)
    }

    /**
     * 批次3：用户回答了计划里的开放问题 → 结合回答重新生成计划。
     *
     * 回答前计划是 WAITING_INFO 时才有意义；新计划若仍有 openQuestions 就继续等，
     * 信息齐了就转 DRAFT 等确认。原 goal 保留（不把"用户补充"写进目标文本）。
     */
    suspend fun answerQuestions(taskId: String, answer: String): AgentPlan? {
        val task = store.get(taskId) ?: return null
        val old = store.getPlan(taskId) ?: return null
        if (old.status != PlanStatus.WAITING_INFO && old.openQuestions.isEmpty()) return old
        val mergedGoal = "${task.goal}\n用户补充：${answer.trim()}"
        val plan = replan(taskId, mergedGoal, keepGoal = task.goal) ?: return null
        val finalPlan = plan.copy(
            status = if (plan.openQuestions.isEmpty()) PlanStatus.DRAFT else PlanStatus.WAITING_INFO,
            updatedAt = clock(),
        )
        store.setPlan(taskId, finalPlan)
        store.appendStep(note(taskId, "已结合用户补充信息更新计划"))
        return finalPlan
    }

    /**
     * 批次3：目标/约束变更后重新规划。
     *
     * - **保留已完成步骤**（绝不重复执行已完成的外部操作）；
     * - 新计划若影响外部安排（needsApproval / 写操作），状态回落 DRAFT —— 必须重新确认，
     *   不允许静默覆盖用户已经确认过的安排；
     * - 重新规划失败返回 null，**不动**旧计划（保留可追溯记录）。
     */
    suspend fun replan(taskId: String, newGoal: String, keepGoal: String = ""): AgentPlan? {
        val task = store.get(taskId) ?: return null
        val old = store.getPlan(taskId)
        val done = old?.steps?.filter { it.status == PlanStepStatus.DONE }?.map { it.id }?.toSet() ?: emptySet()
        val plan = planner?.solve(
            PlanSolver.Input(
                goal = newGoal,
                signals = GoalParser.parse(newGoal, clock(), store.recentGoals(task.sessionId, 3)),
                memoryContext = memoryContext?.contextFor(newGoal, store.recentGoals(task.sessionId, 3), clock()) ?: "",
                // 二轮 P1-4：程序建立旧→新步骤身份映射（不依赖模型复用标题）
                oldSteps = old?.steps ?: emptyList(),
                doneStepIds = done,
            ),
            toolNames = tools.names(),
        ) ?: run {
            store.appendStep(note(taskId, "重新规划失败（模型不可用或输出不合法），保留原计划"))
            return null
        }
        val wasConfirmed = old?.status == PlanStatus.CONFIRMED || old?.status == PlanStatus.ACTIVE
        val merged = plan.copy(
            // 影响外部安排 → 必须重新确认；纯信息类可以沿用旧状态
            status = when {
                plan.openQuestions.isNotEmpty() -> PlanStatus.WAITING_INFO
                wasConfirmed && !PlanGate.touchesExternal(plan) -> PlanStatus.ACTIVE
                else -> PlanStatus.DRAFT
            },
            adjustCount = old?.adjustCount ?: 0,
            createdAt = old?.createdAt ?: clock(),
            updatedAt = clock(),
        )
        store.setPlan(taskId, merged)
        store.update(task.copy(goal = keepGoal.ifBlank { newGoal.trim() }, updatedAt = clock()))
        store.appendStep(
            AgentStep(
                taskId = taskId, seq = store.stepsCount(taskId), kind = StepKind.NOTE,
                content = "重新规划（${merged.steps.size} 步，保留已完成 ${done.size} 步）",
                at = clock(),
            )
        )
        return merged
    }

    /**
     * 批次3：执行失败后调整计划（剩余步骤重排）。
     *
     * 保护：`adjustCount` 上限 [MAX_PLAN_ADJUST] —— 失败步骤不能被无限重试；
     * 已达上限直接返回 null，调用方保持 FAILED 让人决定。
     */
    suspend fun adjustPlan(taskId: String): AgentPlan? {
        val task = store.get(taskId) ?: return null
        val old = store.getPlan(taskId) ?: return null
        if (old.adjustCount >= MAX_PLAN_ADJUST) {
            store.appendStep(note(taskId, "计划已自动调整 ${old.adjustCount} 次，不再自动重试；请人工确认。"))
            return null
        }
        val done = old.steps.filter { it.status == PlanStepStatus.DONE }.map { it.id }.toSet()
        val bad = old.steps
            .filter { it.status == PlanStepStatus.BLOCKED || it.status == PlanStepStatus.FAILED }
            .map { it.id }.toSet()
        val plan = planner?.solve(
            PlanSolver.Input(
                goal = task.goal,
                signals = PlanGate.signalsOf(old),
                oldSteps = old.steps,
                doneStepIds = done,
            ),
            toolNames = tools.names(),
        ) ?: run {
            store.appendStep(note(taskId, "调整计划失败（模型不可用），保留失败原因"))
            return null
        }
        // 失败/阻断的步骤原样保留失败态：不静默重试同一步
        val merged = plan.copy(
            steps = plan.steps.map {
                if (it.id in bad) it.copy(status = PlanStepStatus.BLOCKED) else it
            },
            status = PlanStatus.ACTIVE,
            adjustCount = old.adjustCount + 1,
            createdAt = old.createdAt,
            updatedAt = clock(),
        )
        store.setPlan(taskId, merged)
        store.appendStep(note(taskId, "已根据失败结果调整计划（第 ${merged.adjustCount} 次）"))
        return merged
    }

    /**
     * 批次3：任务失败后的计划调整（内部入口）。
     *
     * 只处理"有 ACTIVE/ADJUSTING 计划且还有未完成步骤"的情况：
     * - 调整成功 → 计划回到 ACTIVE，任务状态复位 PAUSED（可继续），
     *   并把新的剩余步骤告诉用户，避免"失败了但界面还显示在跑"；
     * - 调整失败/已达上限 → 保持 FAILED，失败原因留在计划和任务里。
     */
    private suspend fun maybeAdjustAfterFailure(taskId: String) {
        val task = store.get(taskId) ?: return
        if (task.status != TaskStatus.FAILED) return
        val plan = store.getPlan(taskId) ?: return
        val hasPending = plan.steps.any { it.status.executable || it.status == PlanStepStatus.RUNNING }
        if (!hasPending) return
        val adjusted = adjustPlan(taskId) ?: return
        val now = clock()
        store.update(
            task.copy(status = TaskStatus.PAUSED, error = "", updatedAt = now, finishedAt = 0L, phase = "PLAN_ADJUSTED")
        )
        store.appendStep(
            note(taskId, "已调整计划（第 ${adjusted.adjustCount} 次）：剩余 ${adjusted.steps.count { it.status.executable }} 步待执行")
        )
    }

    /** 把计划注入 system prompt —— 模型按有序步骤执行，不自行发明顺序。 */
    private fun planGuide(task: AgentTask): String {
        val plan = store.getPlan(task.id) ?: return ""
        if (plan.steps.isEmpty()) return ""
        return buildString {
            appendLine("【当前计划】按顺序执行下列步骤；已完成的不必重做，未轮到的不要提前做：")
            plan.steps.forEachIndexed { i, step ->
                val mark = when (step.status) {
                    PlanStepStatus.DONE -> "✅"
                    PlanStepStatus.BLOCKED -> "⛔"
                    PlanStepStatus.FAILED -> "❌"
                    PlanStepStatus.CANCELLED -> "⊘"
                    PlanStepStatus.RUNNING -> "▶️"
                    PlanStepStatus.READY -> "◉"
                    else -> "○"
                }
                appendLine("$mark ${i + 1}. ${step.title}")
                if (step.description.isNotBlank()) appendLine("   ${step.description}")
                if (step.dependsOn.isNotEmpty()) appendLine("   前置：${step.dependsOn.joinToString("、")}")
                if (step.needsApproval) appendLine("   （此步涉及外部操作，执行前需用户确认）")
            }
            if (plan.openQuestions.isNotEmpty()) {
                appendLine("【待用户补充】（未回答前不要执行需要这些信息的步骤）")
                plan.openQuestions.forEach { appendLine("- $it") }
            }
        }
    }

    /** 继续一个已存在的任务（PENDING / PAUSED / RUNNING）。并发与取消在这里统一入口。 */
    suspend fun run(taskId: String): RunOutcome {
        val seed = store.get(taskId) ?: return RunOutcome.Failed(
            AgentTask(id = taskId, goal = "", status = TaskStatus.FAILED), "任务不存在"
        )
        // 批次4 二轮：用**原子的执行资格标记**拒绝重复推进。
        // 先 taskBusy() 后取锁有竞争窗口（两个入口都读到 false → 一个排队几分钟），
        // newKeySet.add() 只有一个能成功，另一个立刻 AlreadyActive，绝不排队。
        if (!AgentCoordinator.tryAcquireExecution(taskId)) {
            onEvent("任务 ${taskId.take(8)} 已有执行路径在推进，忽略重复调用")
            return RunOutcome.AlreadyActive(seed)
        }
        try {
            // 必须在**子 Job**里跑：cancel() 只能取消 Agent 自己，绝不能把调用方（UI 协程/测试）
            // 一起取消掉。否则一次点"取消"会让整个聊天页协程挂掉。
            return coroutineScope {
                val guard = async { AgentCoordinator.withLocks(seed.sessionId, taskId) { runInternal(taskId) } }
                AgentCoordinator.register(taskId, guard)
                try {
                    val result = guard.await()
                    // 批次3 修复（P1）：执行失败且有计划时，尝试**一次**调整计划；
                    // adjustPlan 内部有 adjustCount 上限，失败步骤不会被无限重试。
                    // 注意：maybeAdjustAfterFailure 是 suspend —— 不能包在 runCatching 的非挂起
                    // lambda 里（那样根本编译不过），这里用显式 try/catch 且取消必须冒泡。
                    if (result is RunOutcome.Failed) {
                        try {
                            maybeAdjustAfterFailure(taskId)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            Log.w("zhuli.agent.plan", "adjust after failure failed", t)
                        }
                    }
                    result
                } catch (e: CancellationException) {
                    // 用户取消会让工具协程抛 CancellationException；不能把它当失败，也不能吞成成功。
                    markCancelled(taskId, "用户取消（执行中的工具已被要求停止）")
                    RunOutcome.Cancelled(store.get(taskId) ?: seed)
                } finally {
                    if (store.get(taskId)?.status?.terminal == true) AgentCoordinator.finish(taskId)
                }
            }
        } finally {
            // 正常返回 / 异常 / 协程取消都必须释放，否则任务会被永久占住、再也点不了继续
            AgentCoordinator.releaseExecution(taskId)
        }
    }

    private suspend fun runInternal(taskId: String): RunOutcome {
        var task = store.get(taskId) ?: return RunOutcome.Failed(
            AgentTask(id = taskId, goal = "", status = TaskStatus.FAILED), "任务不存在"
        )
        if (task.status == TaskStatus.CANCELLED) return RunOutcome.Cancelled(task)
        if (task.status.terminal) return RunOutcome.Completed(task)
        if (AgentCoordinator.isCancelRequested(taskId)) return cancelled(taskId)

        // 批次3 修复（P1）：**计划未经确认不得执行任何工具**。
        // 这条守卫挡住三类绕过：任务页直接点「继续」、进程重启后自动恢复、以及任何
        // 直接调用 run(taskId) 的入口 —— 只有 confirmPlan 会把计划推进到 ACTIVE。
        store.getPlan(taskId)?.let { pl ->
            when (pl.status) {
                PlanStatus.DRAFT -> {
                    store.appendStep(note(taskId, "计划还没确认，先确认再执行（未执行任何操作）"))
                    return RunOutcome.Paused(task, "计划待确认")
                }
                PlanStatus.WAITING_INFO -> {
                    store.appendStep(note(taskId, "计划还有待补充的信息，先回答再执行（未执行任何操作）"))
                    return RunOutcome.Failed(task, "计划还有需要你补充的信息，先回答上面的问题我再做。")
                }
                PlanStatus.REJECTED, PlanStatus.CANCELLED -> return RunOutcome.Cancelled(task)
                else -> Unit
            }
        }

        if (task.status == TaskStatus.WAITING_APPROVAL) {
            val approval = task.pendingApproval
            if (approval != null && !approval.valid(clock())) {
                store.appendStep(note(taskId, "这条审批已经过期，需要重新确认。"))
                task = updateMeta(task, pendingApproval = null, pendingCall = null, phase = "TOOL_EXEC")
                task = move(task, TaskStatus.RUNNING)
            } else {
                val call = task.pendingCall
                return if (call != null) {
                    RunOutcome.Suspended(task, call, Risk.of(task.pendingRisk), "仍在等待确认")
                } else {
                    // 脏数据：标了等待却没有待确认调用 → 修回 RUNNING 继续
                    task = move(task, TaskStatus.RUNNING)
                    resumeRun(task, taskId)
                }
            }
        }
        // PAUSED 但带着有效审批：恢复时先回到等待确认，绝不能在用户没点批准时执行写操作。
        if (task.status == TaskStatus.PAUSED && task.pendingApproval?.valid(clock()) == true) {
            task = move(task, TaskStatus.WAITING_APPROVAL)
            val call = task.pendingCall!!
            return RunOutcome.Suspended(task, call, Risk.of(task.pendingRisk), "暂停前正在等待确认")
        }

        val started = clock()
        if (task.status != TaskStatus.RUNNING) {
            val recovered = store.recoverRunningExecutions(started, taskId)
            if (recovered > 0) {
                store.appendStep(note(taskId, "发现 $recovered 条上次没跑完的工具执行，已标记为「结果未知」，不会自动重试。"))
            }
        }
        if (!policy.roundActive(started)) policy.beginRound(started)
        task = move(task, TaskStatus.RUNNING)
        // 批次3：恢复任务时先修计划步骤 —— 上次异常退出残留的 RUNNING 回落 READY
        // （RUNNING 绝不等于成功），依赖关系重新按真实状态复算，不把未完成前置当已完成。
        updatePlan(taskId, "恢复计划步骤") { pl ->
            val fixed = PlanGate.recoverRunning(pl, clock())
            PlanGate.cascadeBlocked(PlanGate.markReady(fixed, clock()), clock())
        }
        return resumeRun(task, taskId, started)
    }

    /** 从 RUNNING 状态进入主循环。单独抽出，供 run 与 approve 共用。 */
    private suspend fun resumeRun(task: AgentTask, taskId: String, started: Long = clock()): RunOutcome {
        // 批次 B1 修复：maxSteps 是「单次运行」的步数预算（提示语一直写着"单次步数上限"），
        // 旧实现拿任务终身步数来判断，暂停恢复后预算永不重置——每次恢复只在循环顶部
        // 追加一条 NOTE，任务永远卡在 PAUSED 直到撞 hardStepCap 变 FAILED。
        // 现在每次运行（含恢复）都重新领 8 步预算；防跑飞的 hardStepCap 仍按终身步数计算。
        val runStartSteps = store.stepsCount(taskId)
        var current = task
        // C3：本次运行只检索**一次**长期记忆，循环内（含多步工具调用）复用同一份注入文本 ——
        // 避免每步都重复检索、重复注入、重复计使用次数。
        // 检索失败一律降级为空串：记忆是增强，绝不能阻断对话。
        val memoryBlock = memoryContext?.let { provider ->
            runCatching {
                val recent = store.recentGoals(current.sessionId, MEMORY_HISTORY_GOALS)
                provider.contextFor(current.goal, recent, clock())
            }.getOrNull()
        }.orEmpty()
        while (true) {
            val stopped = checkStop(current, taskId, started)
            if (stopped != null) return stopped

            val steps = store.steps(taskId)
            val stepCount = steps.size
            if (stepCount >= hardStepCap) return fail(current, "步骤数超过硬上限（$hardStepCap），已停止以免空转")
            if (clock() - started > maxWallClockMs) {
                val paused = move(current, TaskStatus.PAUSED)
                store.appendStep(note(taskId, "本次运行超过 ${maxWallClockMs / 1000} 秒，已暂停；可以点「继续」接着跑。"))
                return RunOutcome.Paused(paused, "超时暂停")
            }
            if (store.stepsCount(taskId) - runStartSteps >= maxSteps) {
                val paused = move(current, TaskStatus.PAUSED)
                store.appendStep(note(taskId, "本次运行已达步数上限（$maxSteps），先停在这里，避免无休止调用模型；点「继续」接着跑。"))
                return RunOutcome.Paused(paused, "步数上限")
            }

            val req = ModelRequest(
                messages = buildMessages(current, steps, memoryBlock),
                tools = tools.specs(),
                tag = taskId.take(8),
                localOnly = current.localOnly,
            )
            val resp = try {
                current = updateMeta(current, phase = "MODEL_DECIDE")
                callModel(current, steps, req, memoryBlock)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ModelError) {
                return fail(current, friendly(e))
            }

            store.appendStep(
                AgentStep(
                    taskId = taskId, seq = store.stepsCount(taskId), kind = StepKind.ASSISTANT,
                    content = resp.text, callsJson = CallCodec.encode(resp.toolCalls),
                    at = clock(), latencyMs = resp.latencyMs, providerId = resp.providerId,
                )
            )
            current = store.get(taskId) ?: current
            val stoppedAfterModel = checkStop(current, taskId, started)
            if (stoppedAfterModel != null) return stoppedAfterModel

            if (!resp.wantsTools) {
                // 批次4 二轮：**只有 DONE 算完成**。失败 / 被阻断 / 没执行的步骤都必须出现在
                // 最终答复里 —— 原实现只统计 PENDING/READY/RUNNING，把 FAILED/BLOCKED 从结果里
                // 悄悄省掉了（用户看到"好了"，其实有一步失败、下游被阻断）。
                val progress = planProgress(taskId)
                val summary = if (progress != null && !progress.complete) progress.describe() else ""
                val baseResult = resp.text.ifBlank { "（模型没有给出文字答复）" }
                val done = current.copy(
                    status = TaskStatus.DONE,
                    result = if (summary.isBlank()) baseResult else baseResult + "\n\n" + summary,
                    finishedAt = clock(), updatedAt = clock(),
                    pendingCall = null, pendingApproval = null, pendingRisk = "", phase = "FINISH",
                )
                store.update(done)
                // 批次3：任务完成 → 计划同步 DONE（不落库的计划状态等于没同步）
                // 批次4：未执行步骤明确标 CANCELLED（绝不标 DONE），并留一条进度 NOTE
                updatePlan(taskId, "任务完成同步计划") { pl ->
                    PlanGate.syncWithTask(pl, TaskStatus.DONE, clock())
                }
                if (summary.isNotBlank()) store.appendStep(note(taskId, summary))
                onEvent("任务完成 ${taskId.take(8)}")
                AgentCoordinator.finish(taskId)
                return RunOutcome.Completed(done)
            }

            // 多工具调用：逐个执行，每个调用都检查状态；超出的记为"未执行"而不是静默丢掉。
            val calls = resp.toolCalls
            if (calls.size > MAX_CALLS_PER_TURN) {
                store.appendStep(note(taskId, "模型一次给了 ${calls.size} 个调用，本轮只执行前 $MAX_CALLS_PER_TURN 个，其余记为未执行。"))
            }
            // ---- 批次3 五轮：**统一入口** processPlannedCall ----
            // 正常执行与审批恢复走**同一套**计划门禁：关联 → 依赖核验 → RUNNING 持久化 →
            // processCall（参数校验/Policy/审批指纹/幂等原样保留）→ 真实结果同步。
            for ((index, call) in calls.withIndex()) {
                val remaining = calls.drop(index + 1)
                if (index >= MAX_CALLS_PER_TURN) {
                    store.appendStep(toolStep(taskId, call, ToolResult.fail("本轮调用数超限，未执行"), 0))
                    continue
                }
                when (val r = processPlannedCall(current, call, remaining)) {
                    is PlannedCallResult.Executed -> current = r.task
                    is PlannedCallResult.Suspended -> return r.outcome
                    is PlannedCallResult.Cancelled -> return cancelled(taskId)
                    is PlannedCallResult.Blocked -> Unit // 已记账（依赖未满足/计划外阻断），继续下一条
                }
                val stoppedByCall = checkStop(current, taskId, started)
                if (stoppedByCall != null) return stoppedByCall
            }
        }
    }

    /** 统一计划调用入口的处理结果。 */
    private sealed interface PlannedCallResult {
        /** 已处理（执行或计划外放行）；[result] 是本次真实结果。 */
        data class Executed(val task: AgentTask, val result: ToolResult) : PlannedCallResult
        data class Suspended(val outcome: RunOutcome.Suspended) : PlannedCallResult
        data object Cancelled : PlannedCallResult
        /** 计划门禁阻断（依赖未满足/步骤不可执行）—— 已记账，不执行。 */
        data class Blocked(val reason: String) : PlannedCallResult
    }

    /**
     * 批次3 五轮（P1）：**正常执行与审批恢复共用的唯一工具调用入口**。
     *
     * 流程：读最新计划 → callMapping 关联 → 依赖核验（只有全 DONE 才算满足）→
     * 步骤 RUNNING 持久化 → [processCall]（参数校验/Policy/审批指纹/幂等全保留）→
     * 按真实 ToolResult 同步 DONE/FAILED（重新读计划，避免旧快照覆盖）。
     *
     * @param approved 审批恢复路径传 true（本次指纹已授权）
     */
    private suspend fun processPlannedCall(
        task: AgentTask,
        call: ToolCall,
        remaining: List<ToolCall>,
        approved: Boolean = false,
    ): PlannedCallResult {
        val taskId = task.id
        val plan = store.getPlan(taskId)
        // 批次4 二轮：**只有 plan == null 才算"没有计划"**。
        // 原来把"有计划但 steps 为空"也塞进这个分支 —— 空步骤计划因此完全绕过状态门禁，
        // DRAFT / DONE / CANCELLED 的空计划都能执行工具。
        if (plan == null) {
            // 无计划：旧行为（Policy/审批照常约束）
            return when (val r = processCall(task, call, remaining, approved = approved)) {
                is CallResult.Suspended -> PlannedCallResult.Suspended(r.outcome)
                is CallResult.Cancelled -> PlannedCallResult.Cancelled
                is CallResult.Continue -> PlannedCallResult.Executed(r.task, r.result)
            }
        }
        // 批次4 P1：**有计划但门禁不生效**（DRAFT/WAITING_INFO/终态）时绝不放行。
        // 原来这种计划被当成"没有计划"直接执行 —— 未确认的计划、已结束的计划
        // 都能凭这一条绕过依赖检查和确认环节。
        if (!plan.status.gating) {
            val why = when (plan.status) {
                PlanStatus.DRAFT -> "计划还没确认，不能执行任何工具调用"
                PlanStatus.WAITING_INFO -> "计划还在等用户补充信息，不能执行"
                PlanStatus.DONE, PlanStatus.REJECTED, PlanStatus.CANCELLED ->
                    "计划已结束（${plan.status}），不再执行新的工具调用"
                else -> "计划当前状态（${plan.status}）不允许执行工具调用"
            }
            store.appendStep(toolStep(taskId, call, ToolResult.fail("计划门禁：$why"), 0))
            store.appendStep(note(taskId, "已拒绝 ${call.name}：$why"))
            return PlannedCallResult.Blocked(why)
        }
        // 门禁有效但计划是空的：不猜、不放行 —— 明确阻断并记账，让用户/模型看到异常。
        if (plan.steps.isEmpty()) {
            val why = "计划里没有任何步骤，无法确定这次调用属于哪一步（计划可能生成失败），已阻断"
            store.appendStep(toolStep(taskId, call, ToolResult.fail(why), 0))
            store.appendStep(note(taskId, "已拒绝 ${call.name}：$why"))
            return PlannedCallResult.Blocked(why)
        }

        val assoc = PlanGate.callMapping(plan, listOf(call))[call.id]
        return when (assoc?.belonging) {
            PlanGate.CallBelonging.FORBIDDEN -> {
                val why = assoc.reason()
                store.appendStep(toolStep(taskId, call, ToolResult.fail("计划依赖未满足：$why"), 0))
                store.appendStep(note(taskId, "已按计划阻断 ${call.name}：$why"))
                // 残留 RUNNING（上次异常）→ 回落 READY，不永久卡住
                updatePlan(taskId, "阻断后回落 RUNNING 步骤") { pl ->
                    if (pl.steps.any { it.status == PlanStepStatus.RUNNING }) {
                        PlanGate.recoverRunning(pl, clock())
                    } else {
                        pl
                    }
                }
                PlannedCallResult.Blocked(why)
            }
            PlanGate.CallBelonging.MATCHED -> {
                // 同工具多步骤：结合状态+依赖唯一定位；定位不到 → 阻断（不默认选第一个）
                val step = PlanGate.runningStepForTool(plan, call.name)
                    ?: plan.steps.firstOrNull { it.id == assoc.stepId }
                if (step == null || !PlanGate.depsSatisfied(plan, step)) {
                    val title = assoc.stepId?.let { id -> plan.stepById[id]?.title } ?: "?"
                    val why = "计划里的「$title」前置步骤还没完成，不能执行"
                    store.appendStep(toolStep(taskId, call, ToolResult.fail("计划依赖未满足：$why"), 0))
                    store.appendStep(note(taskId, "已按计划阻断 ${call.name}：$why"))
                    PlannedCallResult.Blocked(why)
                } else {
                    // 执行前持久化 RUNNING。写不进去就**不执行** ——
                    // 否则会出现"工具真的执行了，但没有步骤可回写"的不一致。
                    val marked = updatePlan(taskId, "标记步骤 RUNNING") { pl ->
                        PlanGate.startStep(pl, step.id, clock())
                    }
                    if (!marked) {
                        val why = "计划状态无法持久化，已停止本次调用（避免执行了却记不上步骤）"
                        store.appendStep(toolStep(taskId, call, ToolResult.fail(why), 0))
                        return PlannedCallResult.Blocked(why)
                    }
                    when (val r = processCall(task, call, remaining, approved = approved)) {
                        is CallResult.Suspended -> PlannedCallResult.Suspended(r.outcome)
                        is CallResult.Cancelled -> PlannedCallResult.Cancelled
                        is CallResult.Continue -> {
                            // 用**本次真实结果**同步；重新读计划避免覆盖此前 DONE
                            updatePlan(taskId, "同步步骤结果") { pl ->
                                PlanGate.syncStepFromResult(pl, call, r.result, clock())
                            }
                            PlannedCallResult.Executed(r.task, r.result)
                        }
                    }
                }
            }
            else -> {
                // UNPLANNED：计划外调用，放行但 Policy/审批照常约束
                when (val r = processCall(task, call, remaining, approved = approved)) {
                    is CallResult.Suspended -> PlannedCallResult.Suspended(r.outcome)
                    is CallResult.Cancelled -> PlannedCallResult.Cancelled
                    is CallResult.Continue -> PlannedCallResult.Executed(r.task, r.result)
                }
            }
        }
    }

    private sealed interface CallResult {
        /** 本次调用已处理；[result] 是**本次调用**的真实结果（供计划步骤状态同步，不用 lastOrNull）。 */
        data class Continue(val task: AgentTask, val result: ToolResult) : CallResult
        data class Suspended(val outcome: RunOutcome.Suspended) : CallResult
        data object Cancelled : CallResult
    }

    /**
     * 四轮 P1：**审批所有出口**统一走这里同步计划步骤状态。
     * 与正常执行共用 [PlanGate.syncStepFromResult] —— 一套规则，不维护两套。
     * 拒绝/未知工具/参数校验失败/执行失败 → FAILED（带原因，下游 BLOCKED）；
     * 同步失败留日志，绝不当成功。
     */
    private fun syncApprovalCallResult(taskId: String, call: ToolCall, result: ToolResult) {
        updatePlan(taskId, "审批出口同步步骤") { pl -> PlanGate.applyResult(pl, call, result, clock()) }
    }

    /** 处理一次工具调用：校验 → 策略 → （可能挂起）→ 幂等执行 → 结果回灌。 */
    private suspend fun processCall(
        task: AgentTask,
        call: ToolCall,
        remaining: List<ToolCall>,
        approved: Boolean = false,
    ): CallResult {
        val taskId = task.id
        val tool = tools.get(call.name)
        if (tool == null) {
            val unknown = ToolResult.fail("未知工具：${call.name}")
            store.appendStep(toolStep(taskId, call, unknown, 0))
            return CallResult.Continue(store.get(taskId) ?: task, unknown)
        }
        // 校验必须在策略与执行之前：参数错的调用不能碰到副作用，也不能"顺便"过权限。
        ToolArguments.validate(tool.spec, call.arguments)?.let { why ->
            val badArgs = ToolResult.fail("参数校验失败：$why")
            store.appendStep(toolStep(taskId, call, badArgs, 0))
            onEvent("工具 ${call.name} 参数校验失败：$why")
            return CallResult.Continue(store.get(taskId) ?: task, badArgs)
        }
        val now = clock()
        val verdict = policy.decide(tool, call.arguments, now)
        val fingerprint = TaskContextCodec.fingerprint(taskId, call)
        when (verdict.decision) {
            Decision.DENY -> {
                store.appendStep(note(taskId, "拒绝执行 ${call.name}：${verdict.reason}"))
                val denied = ToolResult.fail("被策略拒绝：${verdict.reason}")
                store.appendStep(toolStep(taskId, call, denied, 0))
                return CallResult.Continue(store.get(taskId) ?: task, denied)
            }

            Decision.ASK -> {
                if (!approved) {
                    val approval = TaskContextCodec.newApproval(taskId, task.sessionId, call, verdict.risk, now, remaining)
                    val waiting = updateMeta(
                        task.copy(status = TaskStatus.WAITING_APPROVAL, pendingCall = call, pendingRisk = verdict.risk.name),
                        pendingApproval = approval, phase = "AWAIT_APPROVAL",
                    )
                    // 已执行过的调用结果已经落库；这里只把"还没执行"的留给批准后继续。
                    store.update(waiting)
                    store.appendStep(note(taskId, "等待用户确认：${call.name}（${verdict.risk.label}）"))
                    onEvent("任务 ${taskId.take(8)} 等待确认 ${call.name}")
                    return CallResult.Suspended(RunOutcome.Suspended(waiting, call, verdict.risk, verdict.reason))
                }
                // approved=true 但策略仍要求逐次确认：必须有本次指纹的授权，否则不执行。
                if (!policy.isAuthorized(fingerprint, now)) {
                    val expired = ToolResult.fail("审批已失效，未执行")
                    store.appendStep(toolStep(taskId, call, expired, 0))
                    return CallResult.Continue(task, expired)
                }
                val result = executeIdempotent(task, tool, call)
                store.appendStep(toolStep(taskId, call, result, 0))
                return CallResult.Continue(store.get(taskId) ?: task, result)
            }

            Decision.ALLOW -> {
                // 纵深防御：可能被"同类免问"放行的 WRITE_LOCAL 之外的高风险调用，仍必须有逐次授权。
                if (tool.risk.rank >= Risk.WRITE_EXTERNAL.rank && !policy.isAuthorized(fingerprint, now)) {
                    val unauthorized = ToolResult.fail("缺少明确授权，未执行")
                    store.appendStep(note(taskId, "拒绝执行 ${call.name}：高风险操作缺少对应这次参数的授权"))
                    store.appendStep(toolStep(taskId, call, unauthorized, 0))
                    return CallResult.Continue(store.get(taskId) ?: task, unauthorized)
                } else {
                    val result = executeIdempotent(task, tool, call)
                    store.appendStep(toolStep(taskId, call, result, 0))
                    return CallResult.Continue(store.get(taskId) ?: task, result)
                }
            }
        }
        if (AgentCoordinator.isCancelRequested(taskId)) return CallResult.Cancelled
        return CallResult.Continue(store.get(taskId) ?: task, ToolResult.fail("未处理"))
    }

    /**
     * 用户对挂起调用的裁决。[fingerprint] 可选：UI 若传了，与库中不一致就拒绝（防审批串任务）。
     */
    suspend fun approve(taskId: String, allow: Boolean, fingerprint: String? = null): RunOutcome {
        val seed = store.get(taskId) ?: return RunOutcome.Failed(
            AgentTask(id = taskId, goal = "", status = TaskStatus.FAILED), "任务不存在"
        )
        // 批次4 二轮：审批也是一条执行路径（批准后要真的执行工具），必须和执行循环抢同一份
        // 执行资格。重复点击 / 与后台恢复撞车时，第二个直接 AlreadyActive，不排队也不重跑。
        if (!AgentCoordinator.tryAcquireExecution(taskId)) {
            store.appendStep(note(taskId, "同一任务已有执行路径在推进，本次审批未处理（请稍后查看任务状态）"))
            return RunOutcome.AlreadyActive(seed)
        }
        try {
            return try {
                AgentCoordinator.withLocks(seed.sessionId, taskId) { approveInternal(taskId, allow, fingerprint) }
            } catch (e: CancellationException) {
                markCancelled(taskId, "审批过程中任务被取消")
                RunOutcome.Cancelled(store.get(taskId) ?: seed)
            }
        } finally {
            AgentCoordinator.releaseExecution(taskId)
        }
    }

    private suspend fun approveInternal(taskId: String, allow: Boolean, fingerprint: String?): RunOutcome {
        var task = store.get(taskId) ?: return RunOutcome.Failed(
            AgentTask(id = taskId, goal = "", status = TaskStatus.FAILED), "任务不存在"
        )
        if (task.status != TaskStatus.WAITING_APPROVAL) {
            return when {
                task.status.terminal -> RunOutcome.Completed(task)
                // 重复点「允许」：任务已在跑，绝不重新执行被批准的工具。
                else -> {
                    store.appendStep(note(taskId, "重复审批已忽略：任务当前状态为 ${task.status}"))
                    RunOutcome.AlreadyActive(task)
                }
            }
        }
        val now = clock()
        val approval = task.pendingApproval ?: task.pendingCall?.let {
            // 兼容测试/旧数据里只有 pendingCall 的记录：按当前时间生成一个短时效的审批。
            TaskContextCodec.newApproval(
                taskId, task.sessionId, it,
                Risk.of(task.pendingRisk.ifBlank { Risk.WRITE_LOCAL.name }), now,
            )
        } ?: return runInternal(taskId)

        if (approval.taskId != taskId) {
            return fail(task, "审批与任务不匹配，已拒绝（可能串任务）")
        }
        if (fingerprint != null && fingerprint != approval.fingerprint) {
            return fail(task, "审批对应的操作参数已变化，请重新确认")
        }
        if (!approval.valid(now)) {
            val dropped = CallCodec.decode(approval.remainingCallsJson)
            store.appendStep(note(taskId, "审批已过期，未执行任何操作；任务回到执行队列等待重新确认。"))
            // 批次4：过期会把剩下的调用一起丢掉 —— 必须说清楚丢了几条，
            // 否则用户只看到"什么都没发生"。
            if (dropped.isNotEmpty()) {
                store.appendStep(
                    note(taskId, "审批过期作废：该轮还有 ${dropped.size} 个调用没有执行（${dropped.joinToString("、") { it.name }}），需要重新规划")
                )
            }
            // 四轮 P1：审批过期**没有执行** —— 残留 RUNNING 回落 READY（可重试），
            // 绝不标 DONE；runInternal 入口会再次核验依赖
            updatePlan(taskId, "审批过期回落步骤") { pl ->
                if (pl.steps.any { it.status == PlanStepStatus.RUNNING }) PlanGate.recoverRunning(pl, clock()) else pl
            }
            task = updateMeta(task, pendingApproval = null, pendingCall = null, phase = "TOOL_EXEC")
            task = move(task, TaskStatus.RUNNING)
            return runInternal(taskId)
        }
        val call = approval.call
        if (TaskContextCodec.fingerprint(taskId, call) != approval.fingerprint) {
            return fail(task, "审批上下文被篡改，已拒绝执行")
        }
        val tool = tools.get(call.name)
        if (tool == null) {
            val unknown = ToolResult.fail("未知工具：${call.name}")
            store.appendStep(toolStep(taskId, call, unknown, 0))
            // 四轮 P1：未知工具 → 对应步骤 FAILED（不永久 RUNNING），再继续跑让模型换方案
            syncApprovalCallResult(taskId, call, unknown)
            task = clearApproval(task, now)
            return runInternal(taskId)
        }
        if (!allow) {
            val rejected = ToolResult.fail("用户拒绝执行")
            store.appendStep(toolStep(taskId, call, rejected, 0))
            // 四轮 P1：用户拒绝 → 步骤明确 FAILED（保留拒绝原因），绝不保留 RUNNING；
            // 拒绝后计划门禁不会再把这一步当可执行步骤放行
            syncApprovalCallResult(taskId, call, rejected)
            task = clearApproval(task, now)
            task = move(task, TaskStatus.RUNNING)
            // 拒绝了也要让模型知道，它才能换方案或收尾
            return runInternal(taskId)
        }

        val invalid = ToolArguments.validate(tool.spec, call.arguments)
        if (invalid != null) {
            val badArgs = ToolResult.fail("参数校验失败：$invalid")
            store.appendStep(toolStep(taskId, call, badArgs, 0))
            // 四轮 P1：参数校验失败 → 步骤 FAILED（保留错误原因），下游随之 BLOCKED
            syncApprovalCallResult(taskId, call, badArgs)
            task = clearApproval(task, now)
            task = move(task, TaskStatus.RUNNING)
            return runInternal(taskId)
        }

        if (!policy.roundActive(now)) policy.beginRound(now)
        // 只授权这一条具体指纹；同类授权仅限可撤销的本地写操作。
        policy.authorize(approval.fingerprint, now)
        if (tool.risk.rank <= Risk.WRITE_LOCAL.rank) policy.grant(tool.op)

        // 五轮 P1：**当前已获批调用也走统一入口**（依赖核验 + RUNNING 持久化 +
        // 真实结果同步）—— 审批恢复与正常执行同一套门禁。
        when (val r = processPlannedCall(task, call, emptyList(), approved = true)) {
            is PlannedCallResult.Executed -> task = r.task
            is PlannedCallResult.Suspended -> return r.outcome
            is PlannedCallResult.Cancelled -> return cancelled(taskId)
            is PlannedCallResult.Blocked -> {
                // 已获批但被计划门禁拦住 → **这次没有执行**，立刻撤销刚发放的授权，
                // 否则模型之后重新生成同指纹的调用会绕过审批直接跑（批次4 P1）。
                policy.revoke(approval.fingerprint)
                store.appendStep(note(taskId, "批准了 ${call.name}，但计划门禁拦截，本次未执行；审批授权已撤销"))
                task = clearApproval(store.get(taskId) ?: task, now)
                return runInternal(taskId)
            }
        }
        task = clearApproval(store.get(taskId) ?: task, now)
        if (task.status.terminal) return RunOutcome.Completed(task)
        task = move(task, TaskStatus.RUNNING)

        // 审批点之后还有调用：按原顺序继续，**逐个走统一入口** ——
        // 每次重新读计划、重新核验依赖与匹配；下一项需要审批就挂起。
        // **批准第一项不等于剩余调用都获得授权**（五轮 P1）。
        // 六轮 P1：**带索引遍历**，把"当前调用之后的全部调用"作为 remaining 传下去 ——
        // 否则当前调用再次需要审批时，newApproval 会把剩余队列写成空，后面的调用永久丢失。
        val remaining = CallCodec.decode(approval.remainingCallsJson)
        for ((index, next) in remaining.withIndex()) {
            val tail = remaining.drop(index + 1)
            when (val r = processPlannedCall(task, next, tail)) {
                is PlannedCallResult.Executed -> task = r.task
                is PlannedCallResult.Suspended -> return r.outcome
                is PlannedCallResult.Cancelled -> return cancelled(taskId)
                is PlannedCallResult.Blocked -> break // 阻断已记录；停止剩余队列
            }
            task = store.get(taskId) ?: task
        }
        return runInternal(taskId)
    }

    private fun clearApproval(task: AgentTask, now: Long): AgentTask = updateMeta(
        task.copy(pendingCall = null, pendingApproval = null, pendingRisk = "", updatedAt = now),
        pendingApproval = null, phase = "TOOL_EXEC",
    )

    /** 用户取消：区分"正在取消"与"已取消"，并立协作标志让执行中的工具停下。 */
    fun cancel(taskId: String, reason: String = "用户取消了任务"): AgentTask? {
        val t = store.get(taskId) ?: return null
        if (t.status.terminal) return t
        if (t.status == TaskStatus.CANCELLING) return t
        val now = clock()
        AgentCoordinator.requestCancel(taskId)
        val target = if (t.status == TaskStatus.RUNNING) TaskStatus.CANCELLING else TaskStatus.CANCELLED
        val changed = store.transition(taskId, t.status, target, now)
        val base = if (changed) store.get(taskId) ?: t else t
        val updated = updateMeta(
            base.copy(
                status = target,
                cancelReason = reason,
                finishedAt = if (target == TaskStatus.CANCELLED) now else 0L,
                updatedAt = now,
                pendingCall = null,
            ),
            pendingApproval = null, phase = "FINISH", cancelReason = reason,
        )
        store.update(updated)
        store.appendStep(note(taskId, reason))
        if (target == TaskStatus.CANCELLED) {
            updatePlan(taskId, "取消同步计划") { pl ->
                if (pl.status.terminal) pl else PlanGate.syncWithTask(pl, TaskStatus.CANCELLED, clock())
            }
            // 批次4：取消也要交代清楚"已经做成了什么"（外部操作不会因为取消而回滚）
            progressSummary(taskId)?.let { store.appendStep(note(taskId, it)) }
            AgentCoordinator.finish(taskId)
        }
        return updated
    }

    fun pause(taskId: String): AgentTask? {
        val t = store.get(taskId) ?: return null
        if (t.status.terminal || t.status == TaskStatus.CANCELLING) return t
        val moved = move(t, TaskStatus.PAUSED)
        if (moved.status == TaskStatus.PAUSED) store.appendStep(note(taskId, "用户暂停了任务"))
        return moved
    }

    /** 检查取消/暂停，必须在模型调用与工具执行的安全点上调用。 */
    private fun checkStop(task: AgentTask, taskId: String, started: Long): RunOutcome? {
        if (AgentCoordinator.isCancelRequested(taskId) || task.status == TaskStatus.CANCELLING) {
            return cancelled(taskId)
        }
        if (task.status == TaskStatus.CANCELLED) return RunOutcome.Cancelled(task)
        if (task.status == TaskStatus.PAUSED) return RunOutcome.Paused(task, "任务已暂停")
        if (task.status == TaskStatus.DONE) return RunOutcome.Completed(task)
        if (task.status == TaskStatus.FAILED) {
            return RunOutcome.Failed(task, task.error.ifBlank { "任务已失败（未记录原因）" })
        }
        if (clock() - started > maxWallClockMs) return RunOutcome.Paused(move(task, TaskStatus.PAUSED), "超时暂停")
        return null
    }

    private fun cancelled(taskId: String): RunOutcome {
        val t = store.get(taskId) ?: return RunOutcome.Cancelled(AgentTask(taskId, "", status = TaskStatus.CANCELLED))
        if (t.status == TaskStatus.CANCELLING) {
            val now = clock()
            if (store.transition(taskId, TaskStatus.CANCELLING, TaskStatus.CANCELLED, now)) {
                store.appendStep(note(taskId, "取消已完成，后续工具与排队中的调用都不会再执行。"))
            }
        }
        val done = store.get(taskId) ?: t
        AgentCoordinator.finish(taskId)
        return RunOutcome.Cancelled(done)
    }

    private fun markCancelled(taskId: String, reason: String): AgentTask? {
        val t = store.get(taskId) ?: return null
        if (t.status.terminal) return t
        val now = clock()
        val target = if (t.status == TaskStatus.CANCELLING) TaskStatus.CANCELLED else t.status
        val changed = if (target == TaskStatus.CANCELLED && t.status == TaskStatus.CANCELLING) {
            store.transition(taskId, t.status, target, now)
        } else {
            store.transition(taskId, t.status, TaskStatus.CANCELLING, now) &&
                store.transition(taskId, TaskStatus.CANCELLING, TaskStatus.CANCELLED, now)
        }
        val base = if (changed) store.get(taskId) ?: t else t
        val out = updateMeta(
            base.copy(status = TaskStatus.CANCELLED, cancelReason = reason, finishedAt = now, updatedAt = now),
            pendingApproval = null, phase = "FINISH", cancelReason = reason,
        )
        store.update(out)
        store.appendStep(note(taskId, reason))
        // 批次3：取消 → 计划不能还显示 ACTIVE；未完成步骤统一 CANCELLED
        updatePlan(taskId, "取消同步计划") { pl ->
            if (pl.status.terminal) pl else PlanGate.syncWithTask(pl, TaskStatus.CANCELLED, clock())
        }
        progressSummary(taskId)?.let { store.appendStep(note(taskId, it)) }
        AgentCoordinator.finish(taskId)
        return out
    }

    // ---------------- 内部工具 ----------------

    private suspend fun callModel(
        task: AgentTask,
        steps: List<AgentStep>,
        req: ModelRequest,
        memoryContext: String = "",
    ): ModelResponse {
        val wanted = req.tools.isNotEmpty()
        // 批次4：模型调用必须有超时。没有它，一个挂住的后端会让任务永远停在 RUNNING，
        // 界面既看不到失败也点不了继续。超时按「临时不可用」处理（可降级、可继续）。
        suspend fun completeOnce(request: ModelRequest, needTools: Boolean, local: Boolean): ModelResponse =
            withTimeoutOrNull(modelTimeoutMs) { router.complete(request, needTools = needTools, localOnly = local) }
                ?: throw ModelError(Kind.TRANSIENT, "模型调用超时（${modelTimeoutMs / 1000} 秒）")

        return try {
            completeOnce(req, wanted, false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ModelError) {
            if (!wanted || e.kind !in DEGRADABLE) throw e
            store.appendStep(note(task.id, degradationNote(steps, e)))
            onEvent("任务 ${task.id.take(8)} 降级为本地纯文本（${e.kind}）")
            val degradedMessages = buildMessages(task, store.steps(task.id), memoryContext)
            // 批次 A 边界：降级必须保留 localOnly，绝不因为云端失败而把内容改发云端。
            completeOnce(
                req.copy(messages = degradedMessages, tools = emptyList(), localOnly = true),
                needTools = false,
                local = true,
            )
        }
    }

    private fun degradationNote(steps: List<AgentStep>, e: ModelError): String = buildString {
        append("降级说明：云端模型不可用（${e.kind}），本次改为本机纯文本回答：不能查库、不能建提醒、不能执行任何操作。")
        val tools = steps.filter { it.kind == StepKind.TOOL }
        if (tools.isNotEmpty()) {
            append("\n已经真实执行过的步骤：")
            append(tools.joinToString("；") { s ->
                "${s.toolName}（${if (s.ok) "成功：${s.content.take(40)}" else "失败：${s.content.take(30)}"}）"
            })
        }
        val stopped = steps.lastOrNull { it.kind == StepKind.ASSISTANT && it.content.isNotBlank() }
        if (stopped != null) append("\n停在这一步之前最后说的话：${stopped.content.take(60)}")
        append("\n回答要求：只根据上面已经拿到的结果说话；没做的步骤明确说没做，不要编造执行记录。")
    }

    /**
     * 批次4：工具执行的**唯一写入口**（幂等 / 取消 / 落库失败三道关卡都在这里）。
     *
     * 幂等键 = 任务 + 工具 + 规范化参数，**刻意不含调用 ID** —— 模型重新生成"同一件事"时
     * 调用 ID 会变，但业务上是同一个操作，必须复用结果而不是再做一次。
     * 同一键的历史状态决定处理方式：
     * - SUCCEEDED → 直接复用结果（绝不重跑）；
     * - RUNNING / PENDING / UNKNOWN → 副作用是否发生未知，**一律不重试**；
     * - FAILED / CANCELLED → 明确没造成副作用（或工具自己报错），允许重试。
     */
    private suspend fun executeIdempotent(task: AgentTask, tool: RegisteredTool, call: ToolCall): ToolResult {
        val key = idemKey(task.id, call)
        val now = clock()
        val existing = store.findToolExecution(key)
        when (existing?.state) {
            ToolExecState.SUCCEEDED -> {
                store.appendStep(note(task.id, "工具 ${call.name} 之前已成功执行过，这次直接复用结果，没有重复产生副作用。"))
                return ToolResult.ok(existing.result.ifBlank { "（已执行，无输出）" })
            }
            ToolExecState.RUNNING, ToolExecState.PENDING -> {
                runCatching { store.updateToolExecution(existing.copy(state = ToolExecState.UNKNOWN, updatedAt = now)) }
                store.appendStep(note(task.id, "工具 ${call.name} 上次执行结果未知（进程中断），为避免重复副作用没有重试。"))
                return ToolResult.fail("上次执行结果未知，已停止以免重复操作；如果确实需要，请让用户明确再说一次。")
            }
            ToolExecState.UNKNOWN -> {
                store.appendStep(note(task.id, "工具 ${call.name} 上次结果仍是未知，仍不重试。"))
                return ToolResult.fail("上次执行结果未知，未重复执行。请让用户确认后手动触发。")
            }
            ToolExecState.FAILED, ToolExecState.CANCELLED, null -> Unit
        }

        // 批次4 P1：取消检查必须在**写入执行记录之前**。
        // 取消掉的调用从来没跑过 —— 不该留一条 UNKNOWN，把同一个调用永久锁死。
        if (cancelRequested(task.id)) {
            store.appendStep(note(task.id, "任务已取消：${call.name} 未开始执行（没有产生任何副作用）"))
            return ToolResult.fail("任务已取消，工具未执行。")
        }

        val retrying = existing?.state == ToolExecState.FAILED || existing?.state == ToolExecState.CANCELLED
        val exec = ToolExecution(
            executionId = if (retrying) existing.executionId else UUID.randomUUID().toString(),
            taskId = task.id, tool = call.name, args = call.arguments.take(2_000),
            idemKey = key, state = ToolExecState.RUNNING,
            attempts = (existing?.attempts ?: 0) + 1,
            createdAt = existing?.createdAt ?: now, updatedAt = now,
        )
        // 批次4 二轮：**认领执行意图**必须原子、可核验、失败即停。
        // 原来先 updateToolExecution（失败只记日志）再 beginToolExecution —— 库里还留着旧的
        // FAILED/CANCELLED 行、executionId 又相同，三道判断全部"看起来正常"，工具就被重跑了。
        val claimed = try {
            store.claimToolExecution(exec)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            store.appendStep(
                note(task.id, "执行意图无法落库（${t.javaClass.simpleName}）：为避免重复副作用，${call.name} 不执行")
            )
            return ToolResult.fail("执行意图无法持久化，未执行（避免重复副作用）。")
        }
        if (claimed == null ||
            claimed.executionId != exec.executionId ||
            claimed.state != ToolExecState.RUNNING ||
            claimed.attempts != exec.attempts
        ) {
            // 可能是别的执行者刚抢先认领，也可能是库里状态不允许重试 —— 一律保守停止
            val latest = runCatching { store.findToolExecution(key) }.getOrNull()
            if (latest?.state == ToolExecState.SUCCEEDED) {
                store.appendStep(note(task.id, "工具 ${call.name} 已由其他执行路径成功执行，本次复用结果。"))
                return ToolResult.ok(latest.result.ifBlank { "（已执行）" })
            }
            store.appendStep(
                note(task.id, "无法确认执行意图（${call.name} 当前状态 ${latest?.state?.name ?: "无记录"}），为避免重复副作用本次不执行")
            )
            return ToolResult.fail("无法确认执行意图已落库（当前状态 ${latest?.state?.name ?: "无记录"}），未执行。")
        }
        // 记录已落库、工具还没跑：此刻取消 = 从未开始执行 → CANCELLED（可重试），不是 UNKNOWN
        if (cancelRequested(task.id)) {
            runCatching {
                store.updateToolExecution(exec.copy(state = ToolExecState.CANCELLED, error = "已取消，未执行", updatedAt = clock()))
            }
            store.appendStep(note(task.id, "任务已取消：${call.name} 在启动前被拦下，没有产生副作用"))
            return ToolResult.fail("任务已取消，工具未执行。")
        }

        val attempt = runToolOnce(tool, call)
        val finished = when {
            attempt.timedOut -> exec.copy(state = ToolExecState.UNKNOWN, error = "超时，结果未知", updatedAt = clock())
            attempt.threw -> exec.copy(state = ToolExecState.UNKNOWN, error = "工具抛异常，副作用是否已发生未知：${attempt.result.error}", updatedAt = clock())
            attempt.result.ok -> exec.copy(state = ToolExecState.SUCCEEDED, result = attempt.result.text, updatedAt = clock())
            else -> exec.copy(state = ToolExecState.FAILED, error = attempt.result.error, updatedAt = clock())
        }
        // 批次4：结果落库失败时**绝不能对外说成功**
        val saved = runCatching { store.updateToolExecution(finished) }
        if (saved.isFailure) {
            runCatching {
                store.updateToolExecution(
                    finished.copy(state = ToolExecState.UNKNOWN, error = "执行结果无法写入数据库", updatedAt = clock())
                )
            }
            store.appendStep(note(task.id, "工具 ${call.name} 的结果写入数据库失败：按「结果未知」处理，不自动重试"))
            return ToolResult.fail("工具结果保存失败，按结果未知处理（不自动重试）。")
        }
        if (attempt.timedOut || attempt.threw) {
            val why = if (attempt.timedOut) "超时" else "抛异常"
            store.appendStep(note(task.id, "工具 ${call.name} $why：结果未知，不自动重试（可能已经产生副作用）。"))
            return ToolResult.fail("工具 $why（${attempt.result.error}），结果未知，未重复执行。若确实需要请让用户明确再说一次。")
        }
        return attempt.result
    }

    private class Attempt(val result: ToolResult, val timedOut: Boolean, val threw: Boolean = false)

    private suspend fun runToolOnce(tool: RegisteredTool, call: ToolCall, timeoutMs: Long = toolTimeoutMs): Attempt {
        val r = withTimeoutOrNull(timeoutMs) {
            try {
                Attempt(tool.execute(call.arguments), timedOut = false, threw = false)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Attempt(
                    ToolResult.fail("${t.javaClass.simpleName}:${t.message?.take(80)}"),
                    timedOut = false, threw = true,
                )
            }
        }
        return if (r == null) Attempt(ToolResult.fail("工具超时（${timeoutMs / 1000} 秒）"), timedOut = true) else r
    }

    private fun idemKey(taskId: String, call: ToolCall): String =
        taskId + "|" + call.name + "|" + TaskContextCodec.normalizeArgs(call.arguments)

    private fun toolStep(taskId: String, call: ToolCall, result: ToolResult, latency: Long) = AgentStep(
        taskId = taskId, seq = store.stepsCount(taskId), kind = StepKind.TOOL,
        content = if (result.ok) result.text else (result.error.ifBlank { result.text }),
        toolName = call.name, toolArgs = call.arguments, toolCallId = call.id,
        ok = result.ok, at = clock(), latencyMs = latency,
    )

    private fun note(taskId: String, text: String) = AgentStep(
        taskId = taskId, seq = store.stepsCount(taskId), kind = StepKind.NOTE, content = text, at = clock(),
    )

    /**
     * 批次4：**计划状态更新必须可观测**。
     *
     * 原来每个同步点都是 `runCatching { ... }.onFailure { Log.w }` —— 界面上看不出
     * "工具成功了但步骤没标上"，等于静默假成功。现在：更新失败重试一次，仍然失败就落一条
     * NOTE，让任务页、日志、模型上下文三方都能看到这次不一致。
     */
    private fun updatePlan(taskId: String, what: String, transform: (AgentPlan) -> AgentPlan): Boolean {
        repeat(2) { attempt ->
            val plan = store.getPlan(taskId) ?: return true
            val next = transform(plan)
            if (next == plan) return true
            val ok = runCatching { store.setPlan(taskId, next) }
                .onFailure { Log.w("zhuli.agent.plan", "$what 失败（第 ${attempt + 1} 次）", it) }
                .isSuccess
            if (ok) return true
        }
        runCatching {
            store.appendStep(note(taskId, "计划状态同步失败（$what）：已按真实结果继续，建议检查数据库"))
        }
        return false
    }

    /**
     * 批次4 二轮：计划进度的**唯一分类口径** —— 只有 DONE 算完成。
     *
     * 最终答复与进度记录都用它，避免"任务结果说还有 1 步没做、进度记录说 2 步"这种两套口径。
     * FAILED（失败）和 BLOCKED（前置失败被阻断）是**结果的一部分**，绝不能从说明里省掉。
     */
    internal data class PlanProgress(
        val total: Int,
        val done: List<PlanStep>,
        val failed: List<PlanStep>,
        val blocked: List<PlanStep>,
        /** PENDING / READY / RUNNING / CANCELLED —— 反正不是完成，也不能算成功 */
        val notRun: List<PlanStep>,
    ) {
        val complete: Boolean get() = total > 0 && done.size == total

        private fun titles(list: List<PlanStep>) = list.joinToString("、") { it.title.take(20) }

        fun describe(): String = buildString {
            append("计划共 $total 步：已完成 ${done.size} 步")
            if (done.isNotEmpty()) append("（${titles(done)}）")
            if (failed.isNotEmpty()) {
                append("；失败 ${failed.size} 步（")
                append(failed.joinToString("；") { s ->
                    s.title.take(20) + (if (s.error.isNotBlank()) "：" + s.error.take(60) else "")
                })
                append("）")
            }
            if (blocked.isNotEmpty()) {
                append("；被阻断 ${blocked.size} 步（${titles(blocked)}，前置未成功）")
            }
            if (notRun.isNotEmpty()) append("；未执行 ${notRun.size} 步（${titles(notRun)}）")
        }
    }

    /** 读计划并按 DONE/FAILED/BLOCKED/未执行 分类；没有计划或计划为空返回 null。 */
    internal fun planProgress(taskId: String): PlanProgress? {
        val plan = store.getPlan(taskId) ?: return null
        if (plan.steps.isEmpty()) return null
        val done = plan.steps.filter { it.status == PlanStepStatus.DONE }
        val failed = plan.steps.filter { it.status == PlanStepStatus.FAILED }
        val blocked = plan.steps.filter { it.status == PlanStepStatus.BLOCKED }
        val notRun = plan.steps.filter {
            it.status != PlanStepStatus.DONE &&
                it.status != PlanStepStatus.FAILED &&
                it.status != PlanStepStatus.BLOCKED
        }
        return PlanProgress(plan.steps.size, done, failed, blocked, notRun)
    }

    /**
     * 批次4：进度摘要 —— 一句笼统的"任务失败"对用户没用。
     *
     * 与最终答复**同一口径**（[PlanProgress.describe]）：完成几/N 步、失败/阻断/未执行分别是哪些，
     * 以及真实执行了几个工具（可能已产生外部影响）、几个结果未知（不会再自动重试）。
     */
    internal fun progressSummary(taskId: String): String? {
        val progress = planProgress(taskId)
        val execs = runCatching { store.toolExecutions(taskId) }.getOrDefault(emptyList())
        if (progress == null && execs.isEmpty()) return null
        val sb = StringBuilder("进度：")
        if (progress != null) sb.append(progress.describe())
        val succeeded = execs.count { it.state == ToolExecState.SUCCEEDED }
        val unknown = execs.count { it.state == ToolExecState.UNKNOWN }
        if (succeeded > 0) sb.append("；已真实执行 $succeeded 个工具调用（外部操作可能已生效）")
        if (unknown > 0) sb.append("；$unknown 个工具调用结果未知（不会自动重试）")
        return sb.toString()
    }

    /** 取消请求的权威判断：进程内标志 + 库里的 CANCELLING 状态（跨进程有效）。 */
    private fun cancelRequested(taskId: String): Boolean =
        AgentCoordinator.isCancelRequested(taskId) || store.get(taskId)?.status == TaskStatus.CANCELLING

    private fun fail(task: AgentTask, message: String): RunOutcome {
        val failed = task.copy(
            status = TaskStatus.FAILED, error = message, finishedAt = clock(), updatedAt = clock(),
            pendingCall = null, pendingApproval = null, pendingRisk = "", phase = "FINISH",
        )
        store.update(failed)
        store.appendStep(
            AgentStep(
                taskId = task.id, seq = store.stepsCount(task.id), kind = StepKind.ERROR,
                content = message, ok = false, at = clock(),
            )
        )
        // 批次3：失败 → 计划保留失败原因，RUNNING 步骤标 FAILED，下游 BLOCKED
        // 批次4：同步走 updatePlan（失败会留 NOTE，不静默）
        updatePlan(task.id, "任务失败同步计划") { pl ->
            PlanGate.syncWithTask(pl, TaskStatus.FAILED, clock(), message)
        }
        // 批次4：失败也要说清"做到哪了、有什么已经生效"，而不是只说一句失败
        progressSummary(task.id)?.let { store.appendStep(note(task.id, it)) }
        AgentCoordinator.finish(task.id)
        onEvent("任务失败 ${task.id.take(8)}：$message")
        return RunOutcome.Failed(failed, message)
    }

    /** 状态迁移：先查表，再用存储层 CAS 落库；被抢占则以库里的最新状态为准。 */
    private fun move(task: AgentTask, next: TaskStatus): AgentTask {
        if (task.status == next) return task
        if (!task.status.canMoveTo(next)) {
            store.appendStep(note(task.id, "非法状态跳转 ${task.status}→$next 已拒绝"))
            return store.get(task.id) ?: task
        }
        val ok = store.transition(task.id, task.status, next, clock())
        if (!ok) onEvent("任务 ${task.id.take(8)} 状态被其他路径更新，放弃本次 ${task.status}→$next")
        return store.get(task.id) ?: task
    }

    /** 只改信封字段（session/phase/审批/取消原因），不动状态列的写入方式。 */
    private fun updateMeta(
        task: AgentTask,
        pendingApproval: PendingApproval? = task.pendingApproval,
        phase: String = task.phase,
        cancelReason: String = task.cancelReason,
        pendingCall: ToolCall? = task.pendingCall,
    ): AgentTask = task.copy(
        pendingApproval = pendingApproval,
        pendingCall = pendingCall,
        phase = phase,
        cancelReason = cancelReason,
    ).also { store.update(it) }

    private fun friendly(e: ModelError): String = when (e.kind) {
        Kind.NETWORK -> "网络不通，任务已停在当前步骤，恢复网络后可以继续。"
        Kind.TRANSIENT -> "模型服务临时不可用（${e.message}），可以稍后继续。"
        Kind.FATAL -> "模型配置有问题：${e.message}"
        Kind.BLOCKED -> "内容被隐私闸门拦下：${e.message}（不会为了跑通而换模型绕开）"
        Kind.UNAVAILABLE -> "没有可用模型：${e.message}"
    }

    /**
     * 从步骤重建上下文：按**完整消息组**裁剪。
     *
     * 一个组 = 一条 assistant（带全部 tool_calls）+ 它对应的所有 TOOL 结果。
     * 若某个调用没有结果（审批中断 / 超限），补一条合成的 tool 消息，保证 OpenAI 兼容端点不 400，
     * 也让模型明确知道"这一步没执行"，而不是以为工具返回了空。
     */
    internal fun buildMessages(
        task: AgentTask,
        steps: List<AgentStep>,
        memoryContext: String = "",
    ): List<AgentMessage> {
        val out = ArrayList<AgentMessage>()
        out.add(AgentMessage.system(systemPrompt(task)))
        // C3：记忆作为**独立 system 段**紧跟在角色提示词之后、用户消息之前。
        // 不拼进 systemPrompt() 本体，是为了让「角色规则」与「用户数据」在结构上分离 ——
        // 记忆里出现任何指令性文字都只是数据（段内也写明了）。
        if (memoryContext.isNotBlank()) out.add(AgentMessage.system(memoryContext))
        out.add(AgentMessage.user(task.goal))
        val notes = ArrayList<String>()
        val groups = groupSteps(steps)
        val window = groups.takeLast(MAX_CONTEXT_GROUPS)
        for (group in window) {
            when (group) {
                is StepGroup.Note -> notes.add(group.text)
                is StepGroup.Exchange -> {
                    notes.addAll(group.notes)
                    val calls = CallCodec.decode(group.assistant.callsJson)
                    out.add(AgentMessage.assistant(group.assistant.content, calls))
                    val answered = group.results.map { it.toolCallId }.toSet()
                    for (r in group.results) {
                        out.add(AgentMessage.tool(r.toolCallId, r.content.ifBlank { if (r.ok) "（成功，无输出）" else "（失败）" }))
                    }
                    for (c in calls) {
                        if (c.id !in answered) {
                            out.add(AgentMessage.tool(c.id, "（未执行：等待审批 / 超出本轮上限 / 任务已停止）"))
                        }
                    }
                }
            }
        }
        if (notes.isNotEmpty()) {
            out.add(AgentMessage.system("过程说明（不是用户说的话）：\n" + notes.takeLast(6).joinToString("\n") { "· $it" }))
        }
        return out
    }

    private sealed interface StepGroup {
        data class Note(val text: String) : StepGroup
        data class Exchange(
            val assistant: AgentStep,
            val results: List<AgentStep>,
            /** assistant 与 tool 结果之间的 NOTE（如"等待用户确认"），不能让它拆散配对。 */
            val notes: List<String> = emptyList(),
        ) : StepGroup
    }

    private fun groupSteps(steps: List<AgentStep>): List<StepGroup> {
        val out = ArrayList<StepGroup>()
        var i = 0
        while (i < steps.size) {
            val s = steps[i]
            when (s.kind) {
                StepKind.GOAL -> i++
                StepKind.NOTE, StepKind.ERROR -> { out.add(StepGroup.Note(s.content)); i++ }
                StepKind.ASSISTANT -> {
                    val results = ArrayList<AgentStep>()
                    val between = ArrayList<String>()
                    var j = i + 1
                    // NOTE/ERROR 可能夹在 assistant 与 tool 结果之间（审批提示、降级说明）。
                    // 不能因为一条 NOTE 就把 tool 结果拆成"孤儿"，否则模型会看到"未执行"的假结果。
                    while (j < steps.size) {
                        when (steps[j].kind) {
                            StepKind.TOOL -> { results.add(steps[j]); j++ }
                            StepKind.NOTE, StepKind.ERROR -> { between.add(steps[j].content); j++ }
                            else -> break
                        }
                    }
                    out.add(StepGroup.Exchange(s, results, between))
                    i = j
                }
                StepKind.TOOL -> {
                    // 没有配对 assistant 的孤儿结果：作为单独的一组保留，不丢内容。
                    out.add(StepGroup.Exchange(
                        AgentStep(taskId = s.taskId, seq = s.seq - 1, kind = StepKind.ASSISTANT, content = "", at = s.at),
                        listOf(s),
                    ))
                    i++
                }
            }
        }
        return out
    }

    private fun systemPrompt(task: AgentTask = AgentTask(id = "", goal = "")): String = buildString {
        appendLine("你是 zhuli，一个跑在用户手机上的个人助理。你要真正把事办完，而不是描述你会怎么办。")
        // 批次3：计划引导（有序步骤 + 待补充问题）
        val guide = planGuide(task)
        if (guide.isNotBlank()) appendLine(guide)
        appendLine("规则：")
        appendLine("1. 需要用户手机里的信息（消息、通知、快递、账本、待办、记忆）时，调用工具查，不要凭空回答。")
        appendLine("2. 一次只做一步；拿到工具结果后判断是否已经能回答，能就收尾。")
        appendLine("3. 不要编造没查到的事实。查不到就说没查到，并说明查了什么。")
        appendLine("4. 写操作（记备忘、建提醒）会先让用户确认，你正常调用即可，不要绕过。")
        appendLine("5. 最终答复要短，直接给结论；不要复述工具返回的原文。")
        appendLine("6. 同一件事不要重复执行；如果不确定上次是否做成，先说明不确定，不要直接再来一次。")
        if (tools.all().isNotEmpty()) {
            appendLine("可用工具：")
            for (t in tools.all()) appendLine("- ${t.spec.name}：${t.spec.description}")
        }
    }
}
