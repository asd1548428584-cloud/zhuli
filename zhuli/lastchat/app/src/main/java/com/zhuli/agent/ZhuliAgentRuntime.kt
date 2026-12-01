package com.zhuli.agent

import android.content.Context
import com.zhuli.bridge.ZhuliPersonaBootstrap
import com.zhuli.core.DiagnosticStore
import com.zhuli.core.InboxDatabase
import com.zhuli.memory.GemmaEmbeddingProvider
import com.zhuli.memory.HashEmbeddingProvider
import com.zhuli.memory.MemoryRepo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Agent 运行时的宿主装配点。
 *
 * 这里才碰 Android / Koin / 上游 RikkaHub；核心的 AgentLoop / Gateway / Policy 全部保持纯 JVM。
 * 也正因如此，整套循环能在单测里用假模型跑出真实多步流程，而不是靠 mock 声明"已实现"。
 */
object ZhuliAgentRuntime : KoinComponent {

    private val settingsStore: me.rerere.rikkahub.data.datastore.SettingsStore by inject()
    private val providerManager: me.rerere.ai.provider.ProviderManager by inject()
    private val liteRtEmbedder: me.rerere.locallm.LiteRtEmbedder by inject()
    private val localModelStore: me.rerere.locallm.LocalModelStore by inject()

    @Volatile
    private var initialized = false
    private lateinit var appCtx: Context
    private lateinit var _store: AgentStore
    private lateinit var _memory: MemoryRepo
    private lateinit var _tools: ToolRegistry
    private lateinit var _router: ModelRouter
    /** 批次 B：同一个进程只用一个 loop —— 授权、并发锁、取消标志都挂在它上面。 */
    private lateinit var _loop: AgentLoop
    /** C3：向量源闸门（Gemma 优先、退哈希），与 Agent 工具共用同一实例。 */
    private lateinit var _embedderGate: com.zhuli.memory.EmbeddingGate

    val store: AgentStore get() = _store
    val memory: MemoryRepo get() = _memory

    /** 在 Application 或首次进入控制台时调用；重复调用无副作用。 */
    fun init(ctx: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val app = ctx.applicationContext
            val db = InboxDatabase(app)
            _store = SqlAgentStore(db)
            _memory = MemoryRepo(db)
            // 向量源：真语义（EmbeddingGemma）优先，不可用就退到字符哈希 —— 由 EmbeddingGate
            // 统一决定，不再像上一版那样包一层「永远只有 Gemma」的假 provider。
            val semantic = GemmaEmbeddingProvider(liteRtEmbedder, localModelStore)
            val gate = com.zhuli.memory.EmbeddingGate(semantic, com.zhuli.memory.HashEmbeddingProvider())
            _embedderGate = gate
            com.zhuli.memory.MemoryIndexer.init({ MemoryRepo(db) }, gate)
            _tools = ZhuliAgentTools.build(app, db, _memory, _store) { gate.active() }
            _router = ModelRouter(
                listOf(
                    CloudModelProvider(app),
                    LocalModelProvider({ prompt -> generateLocal(prompt) }, modelId = "configured-local"),
                ),
                onEvent = { msg -> com.zhuli.core.ZhuliLog.i("zhuli.agent", msg) },
            )
            // C3：长期记忆注入生产实现 —— 检索走 MemoryRepo（字面 FTS/LIKE + 向量混合 +
            // MemoryRanker 打分），筛选/排序/预算/文本化走 MemoryContextBuilder。
            // 用 gate.active() 惰性取当前向量源：Gemma 不可用时自动退哈希，再不行 builder 内部
            // 降级为纯字面检索；任何异常都吞成空串，绝不让对话挂掉。
            val memoryCtx = MemoryContextProvider { query, recentGoals, now ->
                val expanded = expandQuery(query, recentGoals)
                val built = com.zhuli.memory.MemoryContextBuilder.build(
                    repo = _memory,
                    query = expanded,
                    now = now,
                    vectorSearch = { q ->
                        _memory.hybridSearch(q, gate.active(), now, 12)
                    },
                    // 有过往消息才允许「它呢/她呢」这类指代型短追问触发检索
                    hasRecentContext = recentGoals.any { it.isNotBlank() && it.trim() != query.trim() },
                )
                // 追溯：命中 ≠ 注入。只把**实际写进上下文**的记忆记成「用过」
                // （touchUsed 只动 last_used_at/times_retrieved，不改 status/confidence/basis）。
                // 命中但被预算/状态/敏感度筛掉的，不进使用统计 —— 否则统计会被虚高。
                runCatching { _memory.touchUsed(built.injectedIds, now) }
                if (built.hitIds.size > built.injectedIds.size) {
                    com.zhuli.core.ZhuliLog.i(
                        "zhuli.memory",
                        "memory ctx: hit=${built.hitIds.size} injected=${built.injectedIds.size} " +
                            "chars=${built.text.length}",
                    )
                }
                built.text
            }
            // [批次5 收尾] 关键失败事件 → 诊断记录。只挑失败类事件，避免每条普通操作刷屏；
            // 事件文本经 DiagnosticStore.sanitize 双脱敏，绝不写进主流程异常路径。
            fun agentEvent(msg: String) {
                com.zhuli.core.ZhuliLog.i("zhuli.agent", msg)
                val kind = when {
                    msg.startsWith("任务失败") -> DiagnosticStore.Event(
                        module = "agent", kind = "AGENT_TASK_FAILED",
                        message = msg, level = DiagnosticStore.Level.ERROR)
                    msg.contains("规划异常") -> DiagnosticStore.Event(
                        module = "agent", kind = "AGENT_PLAN_ERROR",
                        message = msg, level = DiagnosticStore.Level.WARN)
                    msg.contains("参数校验失败") -> DiagnosticStore.Event(
                        module = "agent", kind = "AGENT_TOOL_ARG_INVALID",
                        message = msg, level = DiagnosticStore.Level.WARN)
                    else -> return
                }
                runCatching { DiagnosticStore.report(app, kind) }
            }
            _loop = AgentLoop(
                router = _router, tools = _tools, store = _store, policy = PolicyEngine(),
                onEvent = { msg -> agentEvent(msg) },
                memoryContext = memoryCtx,
                // 批次3：规划器（云端/本地路由生成步骤）
                planner = PlanSolver(router = _router, clock = { System.currentTimeMillis() }),
            )
            // 上次进程没跑完的任务不能留在 RUNNING —— 恢复时从 PAUSED 接着跑
            _store.markOrphansPaused(System.currentTimeMillis())
            // 执行到一半的工具记录一律判「结果未知」，避免恢复后重复产生副作用
            val unknown = _store.recoverRunningExecutions(System.currentTimeMillis())
            if (unknown > 0) com.zhuli.core.ZhuliLog.w("zhuli.agent", "恢复：$unknown 条工具执行结果未知，不自动重试")
            appCtx = app
            initialized = true
            // 存量事实补建向量索引（异步，绝不在初始化线程里跑模型）
            com.zhuli.memory.MemoryIndexer.requestIndex()
        }
    }

    /**
     * C3：把「当前问题 + 最近几条用户消息」合成检索查询。
     *
     * 目的：用户说「那它到哪了」「她的电话呢」这类**代词/简称/连续追问**时，单看当前句
     * 检索不到任何东西。做法很保守 —— 当前问题始终排在最前（主依据），最近消息只在
     * 当前句很短（≤8 字）或含代词时才追加，避免长句被旧上下文污染。
     */
    private fun expandQuery(query: String, recentGoals: List<String>): String {
        val q = query.trim()
        if (q.isEmpty()) return q
        val pronoun = Regex("它|他|她|这个|那个|这件|那件|上面|刚才|之前|上次|还是|再")
        val short = q.length <= 8
        if (!short && !pronoun.containsMatchIn(q)) return q
        // 取最近两条、且不是当前句本身的，去重后追加
        val extra = recentGoals
            .filter { it.trim().isNotBlank() && it.trim() != q }
            .takeLast(2)
            .distinct()
        if (extra.isEmpty()) return q
        return (listOf(q) + extra).joinToString(" ")
    }

    /**
     * C3：给**普通聊天**链路用的记忆上下文构建（不启动 Agent 任务、不改任务状态）。
     *
     * 与 Agent 内注入共用同一套 MemoryContextBuilder 规则（筛选/排序/预算/脱敏/追溯），
     * 区别只是不经过 AgentLoop。检索失败返回空串 —— 聊天必须能继续。
     *
     * @param conversationId 当前会话 ID：用于取**同会话**近期消息做代词/简称扩展，
     *        绝不拿别的会话的历史。
     */
    suspend fun memoryContextFor(context: android.content.Context, query: String, conversationId: String): String {
        init(context)
        val now = System.currentTimeMillis()
        val recent = if (conversationId.isBlank()) emptyList()
        else runCatching { _store.recentGoals(conversationId, 3) }.getOrDefault(emptyList())
        val expanded = expandQuery(query, recent)
        val built = runCatching {
            com.zhuli.memory.MemoryContextBuilder.build(
                repo = _memory,
                query = expanded,
                now = now,
                vectorSearch = { q -> _memory.hybridSearch(q, activeEmbedder(), now, 12) },
                hasRecentContext = recent.any { it.isNotBlank() && it.trim() != query.trim() },
            )
        }.getOrNull() ?: return ""
        runCatching { _memory.touchUsed(built.injectedIds, now) }
        return built.text
    }

    /** 当前可用的向量源（Gemma 优先，退哈希）。供 [memoryContextFor] 使用。 */
    private suspend fun activeEmbedder(): com.zhuli.memory.EmbeddingProvider = _embedderGate.active()

    /** **仅测试**：把单例复位，让每个用例拿到干净的 DB/store（生产路径不调用）。 */
    fun resetForTest() {
        initialized = false
    }

    /** 批次3：用户确认计划后执行（[AgentLoop.confirmPlan] 包装）。 */
    suspend fun confirmPlan(taskId: String): com.zhuli.agent.RunOutcome {
        init(appCtx ?: throw IllegalStateException("runtime 未初始化"))
        return _loop.confirmPlan(taskId)
    }

    /** 批次3：用户拒绝计划（计划 REJECTED + 任务取消）。 */
    fun rejectPlan(taskId: String, reason: String = "用户拒绝了这个计划"): AgentTask? {
        init(appCtx ?: throw IllegalStateException("runtime 未初始化"))
        return _loop.rejectPlan(taskId, reason)
    }

    /** 批次3：用户改了目标/约束 → 重新规划（保留已完成步骤）。 */
    suspend fun replan(taskId: String, newGoal: String): AgentPlan? {
        init(appCtx ?: throw IllegalStateException("runtime 未初始化"))
        return _loop.replan(taskId, newGoal)
    }

    /** 批次3：用户补充了计划缺失信息 → 结合回答重新出方案。 */
    suspend fun answerQuestions(taskId: String, answer: String): AgentPlan? {
        init(appCtx ?: throw IllegalStateException("runtime 未初始化"))
        return _loop.answerQuestions(taskId, answer)
    }

    /**
     * 批次3：**唯一**的"规划 + 执行"入口（[AgentLoop.startWithPlanning] 包装）。
     * 规划失败会在这个任务上直接执行，不会再因去重把任务卡在 PENDING。
     */
    suspend fun startWithPlanning(
        goal: String,
        origin: String = "chat",
        sessionId: String = "",
        localOnly: Boolean = false,
        wantPlan: Boolean = true,
    ): AgentLoop.StartOutcome = withContext(Dispatchers.IO) {
        check(initialized) { "ZhuliAgentRuntime 未初始化，请先 init(context)" }
        // 与 [start] 完全同口径：隐私闸门 + 缺会话时的一次性隔离会话。
        val effectiveSession = sessionId.ifBlank { "anon-${java.util.UUID.randomUUID()}" }
        _loop.startWithPlanning(
            goal, origin = origin, sessionId = effectiveSession,
            localOnly = localOnly || privacyDemandsLocal(goal), wantPlan = wantPlan,
        )
    }

    /** UI 取用的是同一个实例，不再每次 new 出一个没有授权/并发状态的空壳。 */
    fun loop(): AgentLoop = _loop

    val isInitialized: Boolean get() = initialized

    /**
     * Debug 测试钩子挂载点（批次 B1）。
     *
     * 生产代码零调用方；唯一的调用者是 app/src/debug 下的 [com.zhuli.debug.AgentTestHarness]
     * （该目录不参与 Release 编译，Release APK 里没有任何场景脚本 / Mock 工具 / 测试接收器）。
     * Mock 模型后端与 Mock 工具注册后走**同一个**共享 loop、同一套 PolicyEngine 与审批流程，
     * 不存在绕过审批的旁路。
     */
    fun registerTestProvider(p: ModelProvider) {
        check(initialized) { "请先 init(context) 再注册测试后端" }
        _router.registerProviderForTest(p)
    }

    /**
     * **仅测试/诊断**：把当前注册表的工具 schema 拼成 OpenAI 兼容 JSON 数组。
     * 生产代码零调用方；唯一调用者是 src/debug 的测试钩子（用于排查"服务商拒收工具载荷"）。
     */
    fun debugToolsJson(): String {
        if (!initialized) return "[]"
        return ToolSpec.openAiToolsJson(_tools.specs())
    }

    fun registerTestTool(t: RegisteredTool) {
        check(initialized) { "请先 init(context) 再注册测试工具" }
        _tools.registerToolForTest(t)
    }

    /**
     * 发起任务。
     *
     * [localOnly] 的来源有两条，都必须在进 Gateway 之前定下来（不能只留一个没人调用的参数）：
     * - 调用方明确要求（用户在聊天里说「别联网」之类）；
     * - 隐私策略：云端可用、但这条目标过不了闸门（严格模式 / 硬红线 / 非 HTTPS 端点）时，
     *   任务整体只在本机跑。没配云端 Key 不算「隐私要求」，那种情况交给路由器自然失败再降级，
     *   否则用户没配 Key 时会得到一句莫名其妙的「只允许本机推理」。
     */
    suspend fun start(
        goal: String,
        origin: String = "chat",
        localOnly: Boolean = false,
        sessionId: String = "",
    ) = withContext(Dispatchers.IO) {
        check(initialized) { "ZhuliAgentRuntime 未初始化，请先 init(context)" }
        // C3：会话 ID 决定「近期消息隔离」。
        // - 有真实 ID：用它（同会话串行、recentGoals 严格按会话查）
        // - 没有 ID：生成**一次性隔离会话**（`anon-<任务号>`），而不是固定的 "default"。
        //   旧实现把所有缺 ID 的入口都塞进 "default"，等于不同聊天会话共享近期消息，
        //   代词追问会串味；用一次性 ID 后，这类入口既不串味，也仍能拿到「本次任务内」的上下文。
        val effectiveSession = sessionId.ifBlank { "anon-${java.util.UUID.randomUUID()}" }
        loop().start(
            goal, origin, localOnly = localOnly || privacyDemandsLocal(goal),
            sessionId = effectiveSession,
        )
    }

    private fun privacyDemandsLocal(goal: String): Boolean = try {
        val cloudReady = com.zhuli.core.AssistantPrefs.cloudReady(appCtx)
        cloudReady && !com.zhuli.core.PrivacyRouter
            .decide(appCtx, com.zhuli.core.PrivacyRouter.Task.CHAT, goal).allow
    } catch (t: Throwable) {
        // 判定本身出问题时不放行云端：宁可这一轮只在本机跑（可能答不出来），
        // 也不能因为判定异常而默认走云 —— 那是 fail-open（批次 A 口径）。
        com.zhuli.core.ZhuliLog.w("zhuli.agent", "隐私判定异常，本轮按仅本机处理", t)
        true
    }

    suspend fun approve(taskId: String, allow: Boolean, fingerprint: String? = null) = withContext(Dispatchers.IO) {
        check(initialized) { "ZhuliAgentRuntime 未初始化，请先 init(context)" }
        loop().approve(taskId, allow, fingerprint)
    }

    /** 取消/暂停走同一个实例：状态落库 + 协作标志 + 协程取消。 */
    fun cancel(taskId: String, reason: String = "用户取消了任务"): AgentTask? = loop().cancel(taskId, reason)

    fun pause(taskId: String): AgentTask? = loop().pause(taskId)

    /** 暂停后继续：从原任务的正确位置恢复，不重新创建任务。 */
    suspend fun resume(taskId: String) = withContext(Dispatchers.IO) {
        check(initialized) { "ZhuliAgentRuntime 未初始化，请先 init(context)" }
        loop().run(taskId)
    }

    fun describeBackends(): String = if (initialized) _router.describe() else "（未初始化）"

    /**
     * 本地推理：复用上游已验证的 ProviderManager 链路（与晨间简报同一套），
     * 不另起一个 LiteRT 实例。找不到模型就如实抛 UNAVAILABLE，让网关降级而不是假装成功。
     *
     * 批次 A：**必须**校验 provider 是端侧实现。旧实现直接拿 `backgroundModelId` 去
     * `getProviderByType`，用户把后台模型配成云厂商时，这条「本地」链路会把 prompt 发到云上，
     * 而网关仍以为 `leavesDevice = false`。
     */
    private suspend fun generateLocal(prompt: String): String {
        val settings = settingsStore.settingsFlow.first { !it.init }
        val assistant = settings.assistants.firstOrNull { it.name == ZhuliPersonaBootstrap.ZHULI_ASSISTANT_NAME }
        val modelId = assistant?.backgroundModelId ?: assistant?.chatModelId ?: settings.chatModelId
        val model = settings.findModelById(modelId) ?: error("model_not_installed:no_model_configured")
        val providerSetting = model.findProvider(settings.providers) ?: error("model_not_installed:no_provider")
        // 端侧链路只接受 LiteRtLocal；云 provider 在这里就被拒绝（UNAVAILABLE，不会触发云端降级）
        LocalBackendPolicy.requireOnDevice(providerSetting)
        val handler = providerManager.getProviderByType(providerSetting)
        return handler.generateText(
            providerSetting = providerSetting,
            messages = listOf(UIMessage.user(prompt)),
            params = TextGenerationParams(model = model, temperature = 0.4f, thinkingBudget = 0),
        ).choices.firstOrNull()?.message?.toContentText().orEmpty().ifBlank { error("model_empty_response") }
    }
}
