package com.zhuli.bridge

import android.content.Context
import com.zhuli.agent.AgentPlan
import com.zhuli.agent.AgentTask
import com.zhuli.agent.GoalParser
import com.zhuli.agent.PlanStatus
import com.zhuli.agent.RunOutcome
import com.zhuli.agent.TaskStatus
import com.zhuli.agent.ZhuliAgentRuntime
import com.zhuli.core.ZhuliLog as Log

/**
 * 主聊天 ↔ Agent 的最小桥接（P1 第七条）。
 *
 * 设计原则（先跑通，不重做 UI）：
 * - **普通闲聊不进 Agent**：只有明确要"动手 / 查本地数据"的话才走多步循环，
 *   其余照旧交给原来的聊天链路，自然对话体验不变；
 * - **回答回到同一个消息列表**：Agent 的最终答复就是一条 assistant 文本，前端零改动；
 * - **审批在聊天里完成**：挂起时回一条带任务号与风险等级的消息，用户回「允许 / 拒绝」即可；
 * - **权限只有一套**：聊天里批准走的就是 [ZhuliAgentRuntime.approve]，
 *   和任务页按钮是同一条路径，不存在两套互相冲突的弹窗；
 * - **失败就退回普通聊天**：Agent 失败不吞掉用户的问题，让他照常得到回答，
 *   详细步骤留在任务页可查。
 */
object ZhuliAgentChat {

    data class Reply(
        val text: String,
        val taskId: String,
        val awaitingApproval: Boolean = false,
    )

    /** 写操作/取数据的强意图词。宁可少拦，也不要让闲聊被拖进多步循环。 */
    private val ACTION_WORDS = listOf(
        "提醒我", "叫我", "别忘了", "定个闹钟", "建个提醒", "设个提醒",
        "记住", "记一下", "记下来", "备忘", "帮我记",
        "帮我查", "帮我找", "帮我看", "查一下", "查查", "看看我的", "找一下",
        "还有多久", "什么时候",
    )

    private val DATA_WORDS = listOf(
        "快递", "取件", "驿站", "包裹", "账", "花了", "支出", "收入",
        "待办", "日程", "会议", "记忆", "事实", "通知", "短信", "取件码",
        // 批次5：分享进来的内容要能被问出来（"我刚分享的链接讲了啥"），
        // 否则数据进了库却永远不会走 Agent 去真查，模型只能瞎猜。
        "分享", "链接", "网页", "文章", "推文",
    )

    /**
     * 疑问/索取表达。
     *
     * 只和 [DATA_WORDS] **同时命中**才进 Agent —— 单看"分享""链接"就跳多步循环，
     * 会把"这个链接发你了"这种闲聊也拖进 Agent。这里补的是中文口语里最常见的问法
     * （啥 / 讲了啥 / 说了啥 / 内容 / 看看），不追求穷举，也不放"吗/呢"这种泛疑问词。
     */
    private val QUESTION_WORDS = listOf(
        "哪", "几", "多少", "有没有", "查", "什么", "啥",
        "讲", "说", "内容", "看看", "总结", "原文", "标题", "是谁", "什么时候",
    )

    private val APPROVE_WORDS = setOf("允许", "同意", "可以", "执行", "确认", "好", "嗯", "yes", "ok")
    private val DENY_WORDS = setOf("拒绝", "不要", "别", "取消", "不用", "no", "不行")

    /** 这条用户输入是否该交给 Agent。 */
    fun needsAgent(text: String): Boolean {
        val t = text.trim()
        if (t.length < 3) return false
        if (ACTION_WORDS.any { t.contains(it) }) return true
        // 「快递到哪了」「我刚分享的链接讲了啥」这类纯查询也走 Agent（要真查库，而不是让模型编）。
        // 双条件：既提到本地数据，又是在问/要内容，避免闲聊被误判。
        return DATA_WORDS.any { t.contains(it) } && QUESTION_WORDS.any { t.contains(it) }
    }

    /**
     * 审批语句解析结果。
     *
     * 严格区分三种情况，避免"句首命中就批准"的越权：
     * - [Decided]：**完整**的批准/拒绝表达（可带任务号）
     * - [Ambiguous]：看起来想说审批，但句子里有条件/疑问/转折 → 要求用户重新明确
     * - [NotApproval]：根本不是审批语句 → 交回普通聊天
     */
    private sealed interface ApprovalParse {
        data class Decided(val allow: Boolean, val prefix: String?) : ApprovalParse
        data object Ambiguous : ApprovalParse
        data object NotApproval : ApprovalParse
    }

    /** 完整批准表达（必须整句等于其中之一，或用空格接一个任务号）。 */
    private val ALLOW_EXACT = listOf("允许", "同意", "批准", "确认执行", "允许执行")

    /** 完整拒绝表达。注意「不允许」「不同意」必须单独列出且先于批准判定。 */
    private val DENY_EXACT = listOf("拒绝", "不同意", "取消", "不允许", "不批准", "不执行")

    /** 出现这些词说明句子带条件/疑问/否定/犹豫 —— 一律不当成裁决。 */
    private val AMBIGUOUS_MARKERS = listOf(
        "但", "但是", "不过", "先别", "等等", "再说", "考虑", "再看", "想想", "研究",
        "吗", "呢", "吧", "？", "?", "如果", "要是", "或者", "还是", "可能", "也许",
    )

    /**
     * 严格解析审批语句。
     *
     * 规则：整句（去掉句末标点）必须**完全等于**某个批准/拒绝词，或「词 + 空格 + 任务号」。
     * 任何额外语义（"可以考虑一下"、"确认一下地址"、"我同意这个思路但先别执行"）
     * 都不能触发批准 —— 那属于讨论，不是指令。
     */
    private fun parseApprovalStrict(text: String): ApprovalParse {
        val raw = text.trim()
        if (raw.isEmpty()) return ApprovalParse.NotApproval
        // 句末纯标点可以去掉（"允许。" 等价于 "允许"），但句中的 ？/? 是歧义信号，保留判断
        val core = raw.trimEnd('.', '。', '!', '！', ',', '，', ' ', '\n', '\r')
        if (core.isEmpty()) return ApprovalParse.NotApproval

        // 整句歧义信号（问号/条件/犹豫词）→ 即使包含批准词也不算数
        val ambiguous = AMBIGUOUS_MARKERS.any { core.contains(it) }

        fun exactWord(w: String): Boolean? = when {
            DENY_EXACT.any { w == it } -> false
            ALLOW_EXACT.any { w == it } -> true
            else -> null
        }

        // 形态 A：整句就是一个词
        exactWord(core)?.let { return ApprovalParse.Decided(it, null) }

        // 形态 B：词 + 空格 + 任务号（只接受明确的 id 形态）
        val parts = core.split(Regex("\\s+"), limit = 2)
        if (parts.size == 2) {
            val word = parts[0]
            val prefix = parts[1].trim()
            val allow = exactWord(word)
            if (allow != null && prefix.matches(Regex("[0-9a-zA-Z-]{4,40}"))) {
                return if (ambiguous) ApprovalParse.Ambiguous
                else ApprovalParse.Decided(allow, prefix)
            }
        }

        // 形态 C：含批准/拒绝词但不是完整表达 → 歧义（要求用户重述）
        val mentionsApproval = (ALLOW_EXACT + DENY_EXACT).any { core.contains(it) } ||
            core.contains("确认")
        return if (mentionsApproval) ApprovalParse.Ambiguous else ApprovalParse.NotApproval
    }

    /**
     * 批次3：本会话里**待确认的计划**任务（DRAFT 状态）。
     * 只查本会话（严格 sessionId 过滤，与审批隔离同口径）。
     */
    /**
     * 批次3：本会话里处于指定计划状态的任务。
     * 严格按 sessionId 过滤（与审批隔离同口径），**绝不跨会话**取计划。
     */
    private fun findPlanTask(sessionId: String, wanted: PlanStatus): AgentTask? {
        if (sessionId.isBlank()) return null
        return runCatching {
            ZhuliAgentRuntime.store.active().firstOrNull {
                it.origin == "chat" && it.sessionId == sessionId &&
                    ZhuliAgentRuntime.store.getPlan(it.id)?.status == wanted
            }
        }.getOrNull()
    }

    /**
     * 本会话里**等用户确认**的计划任务（只认 DRAFT）。
     *
     * 刻意**不**包含 ACTIVE：计划已在执行时，「允许」是给**工具审批**用的，
     * 把 ACTIVE 计划也算进来会把工具审批吃掉（返回 AlreadyActive 而不是真的批准工具）。
     */
    private fun findPlanToConfirm(sessionId: String): AgentTask? = findPlanTask(sessionId, PlanStatus.DRAFT)

    /** 本会话里可以被"拒绝"的计划任务：等确认或等补充信息。 */
    private fun findPlanToReject(sessionId: String): AgentTask? =
        findPlanTask(sessionId, PlanStatus.DRAFT) ?: findPlanTask(sessionId, PlanStatus.WAITING_INFO)

    /** 本会话里是否有工具在等审批（有的话「允许/拒绝」必须优先给工具）。 */
    private fun hasPendingToolApproval(sessionId: String): Boolean {
        if (sessionId.isBlank()) return false
        return runCatching {
            ZhuliAgentRuntime.store.active().any {
                it.origin == "chat" && it.sessionId == sessionId && it.status == TaskStatus.WAITING_APPROVAL
            }
        }.getOrDefault(false)
    }

    /** 兼容旧 API：只回答"是不是裁决"，不关心任务号。 */
    fun parseApproval(text: String): Boolean? =
        (parseApprovalStrict(text) as? ApprovalParse.Decided)?.allow

    /**
     * **指定会话**里等待确认的聊天任务（按创建时间倒序）。
     *
     * 严格按 sessionId 过滤：聊天里的「允许/拒绝」只在**发起它的那条对话**里生效，
     * 不能因为任务更新、数量更多或任务号前缀相似就抢到别的会话的任务。
     * sessionId 为空时返回空表（绝不退回全局查找）。
     */
    suspend fun pendingApprovals(sessionId: String): List<AgentTask> {
        if (sessionId.isBlank()) return emptyList()
        return runCatching {
            ZhuliAgentRuntime.store.active()
                .filter {
                    it.status == TaskStatus.WAITING_APPROVAL &&
                        it.origin == "chat" &&
                        it.sessionId == sessionId
                }
                .sortedByDescending { it.createdAt }
        }.getOrDefault(emptyList())
    }

    /** 兼容旧调用方：全库最新的一个待确认任务（**只读展示用，不得用于审批**）。 */
    suspend fun pendingApproval(): AgentTask? = runCatching {
        ZhuliAgentRuntime.store.active()
            .filter { it.status == TaskStatus.WAITING_APPROVAL && it.origin == "chat" }
            .sortedByDescending { it.createdAt }
            .firstOrNull()
    }.getOrNull()

    /**
     * 处理「允许 / 拒绝」。
     *
     * @param sessionId 当前聊天会话 —— 只在这个会话自己的待审批任务里选，
     *        不同会话绝不允许互相审批（越权风险）。
     * @return null = 这不是裁决语句（或本会话没有待审批任务），调用方继续走正常流程
     */
    suspend fun handleApproval(context: Context, text: String, sessionId: String = ""): Reply? {
        val parsed = parseApprovalStrict(text)
        if (parsed is ApprovalParse.NotApproval) return null

        ZhuliAgentRuntime.init(context)

        // 批次3 修复（P1）：本会话的**计划**裁决闭环。
        // 同意 → 确认计划并执行（计划 WAITING_INFO 时拒绝执行，必须先补信息）；
        // 拒绝 → 计划转 REJECTED、任务取消，不再出现在待确认队列。
        val decidedNow = parsed as? ApprovalParse.Decided
        // 工具审批优先：本会话有工具在等确认时，「允许/拒绝」是给工具的，
        // 不能被计划确认抢走（否则写操作永远批不下来）。
        if (decidedNow != null && !hasPendingToolApproval(sessionId)) {
            val planTask = if (decidedNow.allow) findPlanToConfirm(sessionId) else findPlanToReject(sessionId)
            if (planTask != null) {
                if (!decidedNow.allow) {
                    runCatching { ZhuliAgentRuntime.rejectPlan(planTask.id, "用户拒绝了这个计划") }
                        .onFailure { Log.w("zhuli.chat", "rejectPlan failed", it) }
                    return Reply("好，这个计划我不做了。需要重新安排随时说。", planTask.id)
                }
                val outcome = runCatching { ZhuliAgentRuntime.confirmPlan(planTask.id) }
                    .onFailure { Log.w("zhuli.chat", "confirmPlan failed", it) }
                    .getOrNull()
                return when (outcome) {
                    is RunOutcome.Completed -> Reply(
                        outcome.task.result.ifBlank { "按计划做完了。" }, outcome.task.id,
                    )
                    is RunOutcome.Suspended -> toReply(outcome)
                    is RunOutcome.Cancelled -> Reply("这个计划已经终止了，没有执行。", planTask.id)
                    is RunOutcome.AlreadyActive -> Reply(
                        "同一件事正在处理（任务 ${outcome.task.id.take(8)}），没有重复开。",
                        outcome.task.id,
                    )
                    is RunOutcome.Failed -> Reply(
                        outcome.error.ifBlank { "计划没能执行。" }, planTask.id,
                    )
                    null -> Reply("计划确认时出了点问题，稍后到任务页重试。", planTask.id)
                    else -> Reply("计划已确认，正在执行；细节看任务页。", planTask.id)
                }
            }
        }

        // 没有会话 ID：不知道该批准谁的 —— 明确提示，绝不退回全局查找
        if (sessionId.isBlank()) {
            return Reply(
                "这句话要在发起审批的那条对话里说才有用。请回到原来的聊天窗口回「允许」或「拒绝」。",
                "",
            )
        }

        val candidates = pendingApprovals(sessionId)
        if (candidates.isEmpty()) {
            // 本会话没有待审批任务：不碰任何其它会话的任务，交回普通聊天
            return null
        }

        if (parsed is ApprovalParse.Ambiguous) {
            return Reply(
                buildString {
                    appendLine("这句话我不敢当成批准或拒绝（可能带了条件、疑问或别的话题）。")
                    appendLine("如果确定要执行，请单独回「允许」；不执行请单独回「拒绝」。")
                    val t = candidates.first()
                    append("当前在等你确认的是：${t.goal.take(40)}（${t.id.take(8)}）")
                },
                candidates.first().id,
            )
        }

        val decided = parsed as ApprovalParse.Decided
        // 多任务时必须明确指定，候选清单**只含本会话**的任务
        val task = if (decided.prefix != null) {
            candidates.firstOrNull { it.id.startsWith(decided.prefix) }
                ?: return Reply("这条对话里没有编号以「${decided.prefix}」开头的待确认任务，请核对后重试。", "")
        } else if (candidates.size == 1) {
            candidates.first()
        } else {
            return Reply(
                buildString {
                    appendLine("这条对话里有 ${candidates.size} 件事在等我确认，为避免弄错，请回复「允许 <任务号>」或「拒绝 <任务号>」明确指定：")
                    for (t in candidates) appendLine("· ${t.id.take(8)}｜${t.goal.take(40)}")
                },
                candidates.first().id,
            )
        }

        // 落库前再核一遍（防并发/串任务）：id、会话、来源、状态、指纹、有效期。
        // 指纹与过期由 approveInternal 再验一次，这里先挡明显不匹配的情况。
        val fresh = runCatching { ZhuliAgentRuntime.store.get(task.id) }.getOrNull()
        if (fresh == null ||
            fresh.sessionId != sessionId ||
            fresh.origin != "chat" ||
            fresh.status != TaskStatus.WAITING_APPROVAL
        ) {
            return Reply("这条待确认任务的状态已经变了（可能已被处理或取消），请刷新后再试。", task.id)
        }
        if (fresh.goal != task.goal) {
            return Reply("这件事的内容已经变化，请重新确认。", task.id)
        }

        val outcome = runCatching {
            ZhuliAgentRuntime.approve(task.id, decided.allow, fresh.pendingApproval?.fingerprint)
        }.onFailure { Log.w("zhuli.chat", "approve failed", it) }
            .getOrNull() ?: return Reply("这一步没能执行，具体原因在任务页里。", task.id)
        return toReply(outcome)
    }

    /**
     * 尝试用 Agent 处理一条用户消息。
     *
     * @param sessionId 真实会话 ID（C3）：用于**隔离近期历史** —— 不同聊天会话的
     *        recentGoals 不能互相污染。传空时由 Runtime 落成一次性隔离会话
     *        （不是"default"），绝不把无关会话合并。
     * @return null = 不该由 Agent 处理（或 Agent 失败），调用方退回普通聊天
     */
    suspend fun tryHandle(context: Context, text: String, sessionId: String = ""): Reply? {
        ZhuliAgentRuntime.init(context)

        // 批次3 二轮（P2）：本会话若有 WAITING_INFO 的计划，这条消息**可能**是补充信息。
        // 必须在 needsAgent 之前判断 —— 用户回答常常就是"三天""在朝阳"这种短句，
        // 过不了 needsAgent 的关键词门。但**不能把无关新话题当答案**：
        // - 明确的放弃/取消 → 走拒绝路径（计划终止）；
        // - 明显是新任务（"帮我…"开头、带强动作词）→ 不当答案，交给正常流程另开任务；
        // - 其余短消息当作对开放问题的回答。
        if (sessionId.isNotBlank()) {
            val waiting = findPlanTask(sessionId, PlanStatus.WAITING_INFO)
            if (waiting != null) {
                val abandon = ABANDON_WORDS.any { text.contains(it) }
                if (abandon) {
                    runCatching { ZhuliAgentRuntime.rejectPlan(waiting.id, "用户放弃了补充信息") }
                        .onFailure { Log.w("zhuli.chat", "rejectPlan failed", it) }
                    return Reply("好，这个计划先不做了；想重新安排随时说。", waiting.id)
                }
                if (looksLikeNewTask(text)) {
                    // 新任务：不吞掉，交给下面的正常流程
                } else {
                    val updated = runCatching { ZhuliAgentRuntime.answerQuestions(waiting.id, text) }
                        .onFailure { Log.w("zhuli.chat", "answerQuestions failed", it) }
                        .getOrNull()
                    if (updated != null) {
                        return presentPlan(updated, waiting, sessionId)
                    }
                }
            }
        }

        // 批次3 修复（P1）：本会话有计划正在执行，用户这句话像是"改主意"（换时间/地点/
        // 预算/别做这一步）→ 重新规划，而不是另开一个新任务。
        // 重新规划会保留已完成步骤；影响外部安排时计划回落 DRAFT，必须重新确认。
        if (sessionId.isNotBlank() && looksLikePlanChange(text)) {
            val running = findPlanTask(sessionId, PlanStatus.ACTIVE)
            if (running != null) {
                val updated = runCatching { ZhuliAgentRuntime.replan(running.id, text) }
                    .onFailure { Log.w("zhuli.chat", "replan failed", it) }
                    .getOrNull()
                if (updated != null) {
                    return presentPlan(updated, running, sessionId)
                }
            }
        }

        if (!needsAgent(text)) return null

        // 批次3：复杂的多步目标先出结构化计划；简单请求直接执行（不过度规划）。
        val outcome = runCatching {
            ZhuliAgentRuntime.startWithPlanning(
                text,
                origin = "chat",
                sessionId = sessionId,
                wantPlan = planWorthy(text),
            )
        }.onFailure { Log.w("zhuli.chat", "agent startWithPlanning failed", it) }.getOrNull()
            ?: return null

        return when (outcome) {
            is com.zhuli.agent.AgentLoop.StartOutcome.Planned ->
                presentPlan(outcome.plan, outcome.task, sessionId)
            is com.zhuli.agent.AgentLoop.StartOutcome.NeedsInfo ->
                presentPlan(outcome.plan, outcome.task, sessionId)
            is com.zhuli.agent.AgentLoop.StartOutcome.Ran -> toReply(outcome.outcome)
        }
    }

    /** 明确的放弃表达（走计划拒绝路径，不当作补充信息）。 */
    private val ABANDON_WORDS = listOf("算了", "先不问了", "不弄了", "放弃", "别管了", "先放一放")

    /**
     * 二轮 P2：这条消息看起来是**新任务**而不是对开放问题的回答吗？
     * 保守判定：强动作开头 + 长度够长 —— 避免把"帮我订个闹钟"当成"去哪？"的答案。
     */
    internal fun looksLikeNewTask(text: String): Boolean {
        val t = text.trim()
        if (t.length < 8) return false
        val starters = listOf("帮我", "请帮我", "帮我把", "我要", "我想", "给我")
        if (starters.any { t.startsWith(it) }) return true
        // 带强动作词且明显是请求句
        if (ACTION_WORDS.any { t.contains(it) } && t.length >= 12) return true
        return false
    }

    /**
     * 批次3：这句话是不是在改计划（而不是一个新目标）。
     *
     * 只在**短句 + 明确修改词**时才认定，避免把"帮我重新整理一下房间"这种新目标
     * 误判成改计划。
     */
    private fun looksLikePlanChange(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || t.length > 40) return false
        val words = listOf("改成", "换成", "改到", "推迟", "提前", "别做", "不要做", "先别",
            "取消这步", "调整", "改一下", "换个", "晚一点", "早一点")
        return words.any { t.contains(it) }
    }

    /**
     * 批次3：判断是否值得先规划。
     *
     * 简单请求（"查一下快递""提醒我缴费"）一步就能做完 —— 直接执行；
     * 多动作/有期限/要安排类请求才值得先出方案。宁可漏规划（模型按步骤自己走），
     * 不可对每句话都套审批流程。
     */
    private fun planWorthy(text: String): Boolean {
        if (text.isBlank()) return false
        // 有明确期限
        if (GoalParser.parse(text, System.currentTimeMillis()).deadline > 0) return true
        // 多动作信号："安排/准备/帮我做好/整理/规划/搞定" + 两个以上动作词
        val actionWords = listOf("安排", "准备", "整理", "规划", "搞定", "做好", "处理", "弄好")
        val actions = actionWords.count { text.contains(it) }
        if (actions >= 2) return true
        // 明确的"先想清楚再动手"请求
        return text.contains("方案") || text.contains("计划") || text.contains("步骤")
    }

    /**
     * 批次3：展示计划。
     *
     * - [PlanStatus.WAITING_INFO]：只问关键缺失信息，**不提供执行选项**（用户没回答前不能开跑）；
     * - 其余（DRAFT）：列出步骤 + 高风险标记，明确要求确认；用户沉默不算同意。
     */
    private fun presentPlan(plan: AgentPlan, task: AgentTask, sessionId: String): Reply {
        val waitingInfo = plan.status == PlanStatus.WAITING_INFO || plan.openQuestions.isNotEmpty()
        return Reply(
            buildString {
                if (waitingInfo) {
                    appendLine("这件事我需要先确认几点，才能给你可行的安排：")
                    plan.openQuestions.forEach { appendLine("· $it") }
                    appendLine("")
                    if (plan.steps.isNotEmpty()) {
                        appendLine("我先草拟了 ${plan.steps.size} 步：")
                        plan.steps.forEachIndexed { i, step ->
                            appendLine("${i + 1}. ${step.title}")
                        }
                        appendLine("")
                    }
                    append("你把这些告诉我，我再整理成可执行的方案。")
                } else {
                    appendLine("我拆了一下，这件事可以分 ${plan.steps.size} 步做：")
                    plan.steps.forEachIndexed { i, step ->
                        appendLine("${i + 1}. ${step.title}")
                        if (step.description.isNotBlank()) appendLine("   ${step.description}")
                        if (step.dependsOn.isNotEmpty()) appendLine("   前置：${step.dependsOn.joinToString("、")}")
                        if (step.needsApproval) appendLine("   ⚠️ 这步涉及外部操作，执行前我会再向你确认一次")
                    }
                    if (plan.deadline > 0) {
                        appendLine("")
                        appendLine("期限：${java.text.SimpleDateFormat("M月d日 HH:mm", java.util.Locale.CHINA).format(java.util.Date(plan.deadline))}")
                    }
                    appendLine("")
                    append("回「同意」我就按这个做；回「拒绝」我就不做；要改直接说。")
                }
            },
            task.id,
            awaitingApproval = true,
        )
    }

    private fun toReply(outcome: RunOutcome): Reply? = when (outcome) {
        is RunOutcome.Completed -> {
            val answer = outcome.task.result.ifBlank { "做完了，但模型没给出文字说明。" }
            Reply(answer, outcome.task.id)
        }

        is RunOutcome.Suspended -> Reply(
            buildString {
                appendLine("这件事需要你确认一下：")
                appendLine("· 任务号：${outcome.task.id.take(8)}")
                appendLine("· 操作：${outcome.call.name}（${outcome.risk.label}）")
                if (outcome.call.arguments.isNotBlank()) appendLine("· 参数：${outcome.call.arguments.take(160)}")
                append("回「允许」执行，回「拒绝」跳过；有多件事时请带上任务号，如「允许 ${outcome.task.id.take(8)}」。")
            },
            outcome.task.id,
            awaitingApproval = true,
        )

        is RunOutcome.Paused -> Reply(
            "这一步先停在这里（${outcome.reason}）。你可以到「任务」页点继续。",
            outcome.task.id,
        )

        is RunOutcome.AlreadyActive -> Reply(
            "同一件事正在处理（任务 ${outcome.task.id.take(8)}），我没有重复开一遍。",
            outcome.task.id,
        )

        // 失败/取消不占用这次回答：让普通聊天照常回应，细节留在任务页
        is RunOutcome.Failed -> null
        is RunOutcome.Cancelled -> null
    }
}
