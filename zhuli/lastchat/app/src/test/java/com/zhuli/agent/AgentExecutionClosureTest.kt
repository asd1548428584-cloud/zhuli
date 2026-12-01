package com.zhuli.agent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/**
 * 批次4：**Agent 执行闭环**的真实链路测试。
 *
 * 与批次3 的规划测试分工：
 * - 批次3 测「计划生成 / 依赖 / 匹配」；
 * - 这里测「计划变成真实动作之后」——门禁在失败后是否还生效、取消会不会污染幂等记录、
 *   结果落不了库会不会假装成功、并发推进会不会重复执行工具、任务收尾时计划是否一致。
 *
 * 所有用例走真实 AgentLoop + 真实 AgentStore（内存替身）+ 真实 PolicyEngine，
 * 断言只看**真实状态**（工具实际执行次数、库里的步骤状态、落库的工具执行记录），
 * 不看返回值漂亮不漂亮。
 */
class AgentExecutionClosureTest {

    // ---------------------------------------------------------------- 测试替身

    /** 每次调用都返回同一份计划 JSON（规划器会被调用多次，剧本式后端会耗尽）。 */
    private class FixedPlanner(private val reply: String) : ModelProvider {
        override val capabilities = ModelCapabilities(
            providerId = "planner", modelId = "planner", kind = ProviderKind.CLOUD,
            tools = true, tier = 2,
        )
        override suspend fun complete(request: ModelRequest): ModelResponse =
            ModelResponse(text = reply, providerId = "planner", modelId = "planner")
    }

    /** 计数器：按工具名统计真实执行次数。 */
    private val counts = ConcurrentHashMap<String, Int>()

    private fun countingTool(
        name: String,
        risk: Risk = Risk.READ_ONLY,
        op: String = "read",
        ok: Boolean = true,
    ) = tool(name, risk, op) { _ ->
        counts.merge(name, 1) { a, b -> a + b }
        if (ok) ToolResult.ok("$name 完成") else ToolResult.fail("$name 失败")
    }

    private fun countOf(name: String): Int = counts[name] ?: 0

    private fun planJson(vararg steps: String) = """{"steps":[${steps.joinToString(",")}]}"""

    private fun step(title: String, tool: String, dependsOn: List<String> = emptyList()) =
        """{"title":"$title","dependsOn":[${dependsOn.joinToString(",") { "\"$it\"" }}],"toolHint":"$tool"}"""

    private fun loopOf(
        store: AgentStore,
        script: ProviderScript,
        tools: List<RegisteredTool>,
        plan: String? = null,
        policy: PolicyEngine = PolicyEngine(),
        clock: () -> Long = { 1_000L },
    ): AgentLoop {
        val provider = object : ModelProvider {
            override val capabilities = ModelCapabilities(
                providerId = "exec", modelId = "exec", kind = ProviderKind.CLOUD, tools = true, tier = 2,
            )
            override suspend fun complete(request: ModelRequest): ModelResponse = script.next()
        }
        return AgentLoop(
            router = ModelRouter(listOf(provider)),
            tools = ToolRegistry(tools),
            store = store,
            policy = policy,
            clock = clock,
            planner = plan?.let { PlanSolver(ModelRouter(listOf(FixedPlanner(it))), clock = clock) },
        )
    }

    /** 按顺序回放；用尽后重复最后一条。 */
    private class ProviderScript(vararg val responses: ModelResponse) {
        private var index = 0
        var onCall: ((Int) -> Unit)? = null
        fun next(): ModelResponse {
            val i = index++
            onCall?.invoke(i)
            return responses[minOf(i, responses.lastIndex)]
        }
    }

    // ---------------------------------------------------------------- 场景 2

    /**
     * 三个工具：第二个用户拒绝，第一个的结果必须保留，第三个不得越过依赖继续执行。
     * 拒绝后计划进入 ADJUSTING —— 门禁**必须仍然生效**（批次4 的 P1）。
     */
    @Test
    fun `第二个工具被拒绝后第三个不得越过依赖执行`() = runBlocking {
        counts.clear()
        val store = InMemoryAgentStore()
        val tools = listOf(
            countingTool("list_weather"),
            countingTool("create_reminder", Risk.WRITE_LOCAL, "reminder"),
            countingTool("send_note", Risk.WRITE_LOCAL, "note"),
        )
        val plan = planJson(
            step("查天气", "list_weather"),
            step("建提醒", "create_reminder", listOf("查天气")),
            step("发通知", "send_note", listOf("建提醒")),
        )
        val script = ProviderScript(
            resp("", listOf(call("c1", "list_weather"), call("c2", "create_reminder"))),
            // 用户拒绝 B 之后，模型仍然想直接做 C —— 门禁必须拦住
            resp("", listOf(call("c3", "send_note"))),
            resp("那就先这样"),
        )
        val loop = loopOf(store, script, tools, plan)

        val planned = loop.startWithPlanning("帮我把行程整理好并做好提醒", sessionId = "s1")
            as AgentLoop.StartOutcome.Planned
        val first = loop.confirmPlan(planned.task.id)
        assertTrue("B 需要审批 → 挂起", first is RunOutcome.Suspended)
        assertEquals("A 已真实执行", 1, countOf("list_weather"))
        assertEquals("B 还没执行", 0, countOf("create_reminder"))

        val afterReject = loop.approve(planned.task.id, allow = false)
        assertTrue(afterReject is RunOutcome.Completed)
        assertEquals("被拒绝的 B 绝不执行", 0, countOf("create_reminder"))
        assertEquals("依赖被拒步骤的 C 绝不执行", 0, countOf("send_note"))

        val stored = store.getPlan(planned.task.id)!!
        assertEquals("A 的结果必须保留", PlanStepStatus.DONE, stored.steps[0].status)
        assertEquals("B 被拒 → FAILED", PlanStepStatus.FAILED, stored.steps[1].status)
        assertEquals("C 依赖未成功 → BLOCKED", PlanStepStatus.BLOCKED, stored.steps[2].status)
    }

    // ---------------------------------------------------------------- 计划已结束不放行

    /** 计划已经是终态（DONE），执行循环里再冒出来的工具调用不得执行。 */
    @Test
    fun `计划已结束时不执行任何新的工具调用`() = runBlocking {
        counts.clear()
        val store = InMemoryAgentStore()
        val tools = listOf(countingTool("list_weather"))
        val task = store.create(AgentTask(id = "t-done-plan", goal = "g", status = TaskStatus.PAUSED))
        store.setPlan(
            "t-done-plan",
            AgentPlan(
                goal = "g",
                steps = listOf(PlanStep(id = "s1", title = "查天气", toolHint = "list_weather", status = PlanStepStatus.DONE)),
                status = PlanStatus.DONE,
            ),
        )
        val loop = loopOf(store, ProviderScript(resp("", listOf(call("c1", "list_weather"))), resp("结束")), tools)

        val out = loop.run(task.id)
        assertTrue(out is RunOutcome.Completed)
        assertEquals("终态计划不得再执行工具", 0, countOf("list_weather"))
        assertTrue(
            "必须留下被门禁拦下的记录",
            store.steps(task.id).any { it.content.contains("计划已结束") },
        )
    }

    // ---------------------------------------------------------------- 取消

    /**
     * 取消发生在审批阶段：工具一次都没执行，也不能在执行记录里留下 UNKNOWN
     * （否则同一调用以后永远不能执行）。
     */
    @Test
    fun `取消后不留下结果未知的执行记录`() = runBlocking {
        counts.clear()
        val store = InMemoryAgentStore()
        val tools = listOf(countingTool("create_reminder", Risk.WRITE_LOCAL, "reminder"))
        val plan = planJson(step("建提醒", "create_reminder"))
        val loop = loopOf(store, ProviderScript(resp("", listOf(call("c1", "create_reminder"))), resp("结束")), tools, plan)

        val planned = loop.startWithPlanning("帮我把提醒建好并整理好行程", sessionId = "s1")
            as AgentLoop.StartOutcome.Planned
        assertTrue(loop.confirmPlan(planned.task.id) is RunOutcome.Suspended)

        loop.cancel(planned.task.id, "用户不做了")
        val after = loop.approve(planned.task.id, allow = true)
        assertTrue(
            "取消后批准不能再执行（返回已完成/已取消都算，工具必须没跑）",
            after is RunOutcome.Cancelled || after is RunOutcome.Completed,
        )
        assertEquals("工具一次都没执行", 0, countOf("create_reminder"))
        assertTrue(
            "取消的调用不该留下执行记录（更不该是 UNKNOWN）",
            store.toolExecutions(planned.task.id).isEmpty(),
        )
        assertEquals(TaskStatus.CANCELLED, store.get(planned.task.id)!!.status)
    }

    // ---------------------------------------------------------------- 落库失败

    /** 结果写不进数据库时，绝不能对外说成功（按"结果未知"处理，不自动重试）。 */
    @Test
    fun `执行结果落库失败时不报成功`() = runBlocking {
        counts.clear()
        val backing = InMemoryAgentStore()
        val failing = object : AgentStore by backing {
            override fun updateToolExecution(exec: ToolExecution) {
                // 只让"最终结果"的写入失败（RUNNING 意图可以落库）
                if (exec.state != ToolExecState.RUNNING) throw IllegalStateException("磁盘只读")
                backing.updateToolExecution(exec)
            }
        }
        val tools = listOf(countingTool("list_weather"))
        val loop = loopOf(failing, ProviderScript(resp("", listOf(call("c1", "list_weather"))), resp("结束")), tools)
        val task = backing.create(AgentTask(id = "t-save-fail", goal = "g", status = TaskStatus.PENDING))

        val out = loop.run(task.id)
        assertTrue(out is RunOutcome.Completed)
        assertEquals("工具确实执行了一次", 1, countOf("list_weather"))
        assertTrue(
            "必须明确记录「结果写入失败」",
            backing.steps(task.id).any { it.content.contains("写入数据库失败") },
        )
        assertFalse(
            "工具步骤不能被标成成功",
            backing.steps(task.id).any { it.kind == StepKind.TOOL && it.ok },
        )
    }

    // ---------------------------------------------------------------- 并发

    /** 同一任务被两个执行路径同时推进：工具只能执行一次。 */
    @Test
    fun `并发推进同一任务只执行一次工具`() = runBlocking {
        counts.clear()
        val store = InMemoryAgentStore()
        val tools = listOf(countingTool("list_courier"))
        val loop = loopOf(
            store,
            ProviderScript(resp("", listOf(call("c1", "list_courier"))), resp("查到了")),
            tools,
        )
        val task = store.create(AgentTask(id = "t-concurrent", goal = "g", status = TaskStatus.PENDING))

        val a = async { loop.run(task.id) }
        val b = async { loop.run(task.id) }
        val results = listOf(a.await(), b.await())

        assertEquals("工具只执行一次", 1, countOf("list_courier"))
        assertTrue(
            "两次推进都必须是正常结局（一个执行、一个已在跑/已完成），实际 $results",
            results.all { it is RunOutcome.Completed || it is RunOutcome.AlreadyActive },
        )
    }

    /** 模型重复生成同一调用：第二次直接复用结果，不重复产生副作用。 */
    @Test
    fun `模型重复生成同一调用只执行一次`() = runBlocking {
        counts.clear()
        val store = InMemoryAgentStore()
        val tools = listOf(countingTool("create_reminder", Risk.WRITE_LOCAL, "reminder"))
        val policy = PolicyEngine(clock = { 1_000L })
        policy.beginRound(1_000L)
        policy.grant("reminder")
        val loop = loopOf(
            store,
            ProviderScript(
                resp("", listOf(call("c1", "create_reminder", """{"title":"开会"}"""))),
                resp("", listOf(call("c2", "create_reminder", """{"title":"开会"}"""))),
                resp("建好了"),
            ),
            tools,
            policy = policy,
        )
        val task = store.create(AgentTask(id = "t-dup", goal = "g", status = TaskStatus.PENDING))

        val out = loop.run(task.id)
        assertTrue(out is RunOutcome.Completed)
        assertEquals("同一操作只执行一次", 1, countOf("create_reminder"))
        assertTrue(
            "第二次必须是复用结果而不是再执行",
            store.steps(task.id).any { it.content.contains("复用结果") },
        )
        assertEquals(1, store.toolExecutions(task.id).count { it.state == ToolExecState.SUCCEEDED })
    }

    // ---------------------------------------------------------------- 任务收尾一致性

    /** 任务收尾时计划里还有没执行的步骤：明确标 CANCELLED，并在结果里告诉用户。 */
    @Test
    fun `任务收尾时未执行步骤标为未执行且结果有说明`() = runBlocking {
        counts.clear()
        val store = InMemoryAgentStore()
        val tools = listOf(countingTool("list_weather"), countingTool("create_reminder", Risk.WRITE_LOCAL, "reminder"))
        val plan = planJson(
            step("查天气", "list_weather"),
            step("建提醒", "create_reminder", listOf("查天气")),
        )
        val loop = loopOf(
            store,
            ProviderScript(resp("", listOf(call("c1", "list_weather"))), resp("天气查到了，提醒你自己建一下")),
            tools,
            plan,
        )
        val planned = loop.startWithPlanning("帮我把行程整理好并做好提醒", sessionId = "s1")
            as AgentLoop.StartOutcome.Planned
        val out = loop.confirmPlan(planned.task.id)
        assertTrue(out is RunOutcome.Completed)

        val result = (out as RunOutcome.Completed).task.result
        assertTrue("结果必须说明还有几步没做，实际：$result", result.contains("未执行 1 步"))
        assertTrue("结果必须点出是哪一步，实际：$result", result.contains("建提醒"))
        val stored = store.getPlan(planned.task.id)!!
        assertEquals("计划随任务收尾", PlanStatus.DONE, stored.status)
        assertEquals("未执行步骤不得标 DONE", PlanStepStatus.CANCELLED, stored.steps[1].status)
    }

    // ---------------------------------------------------------------- 审批过期

    /** 审批过期：不执行、不假装成功，并明确告知还有几个调用作废。 */
    @Test
    fun `审批过期后丢弃剩余调用必须留说明`() = runBlocking {
        counts.clear()
        val store = InMemoryAgentStore()
        val tools = listOf(countingTool("create_reminder", Risk.WRITE_LOCAL, "reminder"))
        val task = store.create(AgentTask(id = "t-expire", goal = "g", status = TaskStatus.WAITING_APPROVAL))
        store.setPlan(
            task.id,
            AgentPlan(
                goal = "g",
                steps = listOf(
                    PlanStep(id = "s1", title = "建提醒", toolHint = "create_reminder", status = PlanStepStatus.RUNNING),
                ),
                status = PlanStatus.ACTIVE,
            ),
        )
        val callA = call("c1", "create_reminder", """{"title":"开会"}""")
        val callB = call("c2", "create_reminder", """{"title":"吃饭"}""")
        val expired = TaskContextCodec.newApproval(
            task.id, "", callA, Risk.WRITE_LOCAL, now = 0L, remainingCalls = listOf(callB),
        ).copy(expiresAt = 1_000L) // clock 固定 1_000L → 已到期
        store.update(
            store.get(task.id)!!.copy(pendingCall = callA, pendingRisk = Risk.WRITE_LOCAL.name, pendingApproval = expired)
        )

        val loop = loopOf(store, ProviderScript(resp("好，那就先不做了")), tools)
        val out = loop.approve(task.id, allow = true)

        assertTrue(out is RunOutcome.Completed)
        assertEquals("过期审批绝不执行", 0, countOf("create_reminder"))
        assertTrue(
            "必须说明剩余调用作废",
            store.steps(task.id).any { it.content.contains("审批过期作废") && it.content.contains("1 个调用") },
        )
        assertEquals(
            "过期不执行的步骤绝不能停在 RUNNING",
            false,
            store.getPlan(task.id)!!.steps[0].status == PlanStepStatus.RUNNING,
        )
    }

    // ---------------------------------------------------------------- 授权撤销

    /** 被门禁拦下的"已批准"操作必须撤销授权，否则同一调用之后会绕过审批。 */
    @Test
    fun `撤销授权后同一指纹必须重新审批`() {
        val policy = PolicyEngine(clock = { 1_000L })
        policy.beginRound(1_000L)
        val fp = "task|call|tool|args"
        assertTrue(policy.authorize(fp, 1_000L))
        assertTrue("授权应生效", policy.isAuthorized(fp, 1_000L))
        policy.revoke(fp)
        assertFalse("撤销后不得再放行", policy.isAuthorized(fp, 1_000L))
        assertTrue("撤销不存在的指纹不该抛异常", runCatching { policy.revoke("nope") }.isSuccess)
    }

    // ---------------------------------------------------------------- 进度摘要

    /** 进度摘要必须同时说清"完成了几步 / 还差哪些 / 真实执行了几个"。 */
    @Test
    fun `进度摘要覆盖已完成未完成与真实副作用`() = runBlocking {
        val store = InMemoryAgentStore()
        val task = store.create(AgentTask(id = "t-summary", goal = "g", status = TaskStatus.FAILED))
        store.setPlan(
            task.id,
            AgentPlan(
                goal = "g",
                steps = listOf(
                    PlanStep(id = "s1", title = "查天气", status = PlanStepStatus.DONE),
                    PlanStep(id = "s2", title = "建提醒", status = PlanStepStatus.FAILED),
                    PlanStep(id = "s3", title = "发通知", status = PlanStepStatus.BLOCKED),
                ),
                status = PlanStatus.ADJUSTING,
            ),
        )
        store.beginToolExecution(
            ToolExecution(
                executionId = "e1", taskId = task.id, tool = "list_weather", args = "{}",
                idemKey = "k1", state = ToolExecState.SUCCEEDED, createdAt = 1L, updatedAt = 1L,
            )
        )
        val loop = loopOf(store, ProviderScript(resp("x")), emptyList())

        val text = loop.progressSummary(task.id)
        assertNotNull(text)
        assertTrue("要写完成比例：$text", text!!.contains("计划共 3 步：已完成 1 步"))
        assertTrue("要写未完成步骤：$text", text.contains("发通知"))
        assertTrue("要写真实副作用：$text", text.contains("已真实执行 1 个"))
    }

    // ---------------------------------------------------------------- 失败也要有进度

    /** 失败时把"做到哪一步、有什么已经生效"落成记录，而不是只留一句失败。 */
    @Test
    fun `任务失败时记录进度摘要`() = runBlocking {
        counts.clear()
        val store = InMemoryAgentStore()
        val tools = listOf(countingTool("list_weather"))
        val failingProvider = object : ModelProvider {
            override val capabilities = ModelCapabilities(
                providerId = "boom", modelId = "boom", kind = ProviderKind.CLOUD, tools = true, tier = 2,
            )
            private var round = 0
            override suspend fun complete(request: ModelRequest): ModelResponse {
                round++
                if (round == 1) return resp("", listOf(call("c1", "list_weather")))
                throw ModelError(ModelError.Kind.FATAL, "配置丢失")
            }
        }
        val loop = AgentLoop(
            router = ModelRouter(listOf(failingProvider)),
            tools = ToolRegistry(tools),
            store = store,
            policy = PolicyEngine(),
            clock = { 1_000L },
        )
        val task = store.create(AgentTask(id = "t-fail", goal = "g", status = TaskStatus.PENDING))
        val out = loop.run(task.id)
        assertTrue(out is RunOutcome.Failed)
        assertEquals(1, countOf("list_weather"))
        assertTrue(
            "失败必须留下进度记录",
            store.steps(task.id).any { it.content.startsWith("进度：") && it.content.contains("已真实执行 1 个") },
        )
    }

    // ---------------------------------------------------------------- 模型超时

    /** 模型挂住不返回：任务必须收敛成明确的失败，不能永远 RUNNING。 */
    @Test
    fun `模型调用超时不会把任务留在运行中`() = runBlocking {
        val store = InMemoryAgentStore()
        val slow = object : ModelProvider {
            override val capabilities = ModelCapabilities(
                providerId = "slow", modelId = "slow", kind = ProviderKind.CLOUD, tools = true, tier = 2,
            )
            override suspend fun complete(request: ModelRequest): ModelResponse {
                delay(2_000)
                return resp("太慢了")
            }
        }
        val loop = AgentLoop(
            router = ModelRouter(listOf(slow)),
            tools = ToolRegistry(emptyList()),
            store = store,
            policy = PolicyEngine(),
            clock = { 1_000L },
            maxWallClockMs = 30_000L,
            modelTimeoutMs = 50L,
        )
        val task = store.create(AgentTask(id = "t-timeout", goal = "g", status = TaskStatus.PENDING))

        val out = loop.run(task.id)
        assertTrue("超时必须给出明确结局，实际 $out", out is RunOutcome.Failed || out is RunOutcome.Paused)
        assertTrue(
            "任务不能停在 RUNNING",
            store.get(task.id)!!.status != TaskStatus.RUNNING,
        )
        assertTrue(
            "必须留下超时说明",
            store.steps(task.id).any { it.content.contains("超时") || it.content.contains("不可用") },
        )
    }

    // ---------------------------------------------------------------- 执行意图认领（二轮 P1）

    /** 预先塞一条指定状态的历史执行记录，模拟"上次已经跑过一次"。 */
    private fun seedExec(
        store: AgentStore,
        taskId: String,
        tool: String,
        state: ToolExecState,
        attempts: Int = 1,
    ): String {
        val key = "$taskId|$tool|" + TaskContextCodec.normalizeArgs("{}")
        store.beginToolExecution(
            ToolExecution(
                executionId = "e-old", taskId = taskId, tool = tool, args = "{}",
                idemKey = key, state = state, result = "上次的结果", error = "上次的错误",
                attempts = attempts, createdAt = 1L, updatedAt = 1L,
            )
        )
        return key
    }

    /** 重试时"把意图写成 RUNNING"失败 —— 工具一次都不能执行。 */
    @Test
    fun `重试时执行意图落库失败则不执行`() = runBlocking {
        counts.clear()
        val backing = InMemoryAgentStore()
        val failing = object : AgentStore by backing {
            override fun claimToolExecution(exec: ToolExecution): ToolExecution? {
                if (exec.attempts > 1) throw IllegalStateException("写意图失败")
                return backing.claimToolExecution(exec)
            }
        }
        val task = backing.create(AgentTask(id = "t-retry-fail", goal = "g", status = TaskStatus.PENDING))
        seedExec(backing, task.id, "list_weather", ToolExecState.FAILED)
        val loop = loopOf(
            failing,
            ProviderScript(resp("", listOf(call("c1", "list_weather"))), resp("结束")),
            listOf(countingTool("list_weather")),
        )

        val out = loop.run(task.id)
        assertTrue(out is RunOutcome.Completed)
        assertEquals("意图没落库就不能执行", 0, countOf("list_weather"))
        assertTrue(
            "必须留下「执行意图无法落库」的记录",
            backing.steps(task.id).any { it.content.contains("执行意图无法落库") },
        )
    }

    /** 认领"成功"但回读不是 RUNNING（库里还是那条 FAILED）—— 工具一次都不能执行。 */
    @Test
    fun `认领回读状态不是 RUNNING 则不执行`() = runBlocking {
        counts.clear()
        val backing = InMemoryAgentStore()
        val lying = object : AgentStore by backing {
            override fun claimToolExecution(exec: ToolExecution): ToolExecution? =
                backing.findToolExecution(exec.idemKey) // 原样返回旧记录（FAILED），假装认领成功
        }
        val task = backing.create(AgentTask(id = "t-lying", goal = "g", status = TaskStatus.PENDING))
        seedExec(backing, task.id, "list_weather", ToolExecState.FAILED)
        val loop = loopOf(
            lying,
            ProviderScript(resp("", listOf(call("c1", "list_weather"))), resp("结束")),
            listOf(countingTool("list_weather")),
        )

        val out = loop.run(task.id)
        assertTrue(out is RunOutcome.Completed)
        assertEquals("认领不可信就不能执行", 0, countOf("list_weather"))
        assertTrue(
            "必须写清「无法确认执行意图」",
            backing.steps(task.id).any { it.content.contains("无法确认执行意图") },
        )
    }

    /** 首次执行、意图插入失败 —— 工具一次都不能执行。 */
    @Test
    fun `首次执行意图插入失败则不执行`() = runBlocking {
        counts.clear()
        val backing = InMemoryAgentStore()
        val failing = object : AgentStore by backing {
            override fun claimToolExecution(exec: ToolExecution): ToolExecution? =
                throw IllegalStateException("磁盘只读")
        }
        val task = backing.create(AgentTask(id = "t-insert-fail", goal = "g", status = TaskStatus.PENDING))
        val loop = loopOf(
            failing,
            ProviderScript(resp("", listOf(call("c1", "list_weather"))), resp("结束")),
            listOf(countingTool("list_weather")),
        )

        loop.run(task.id)
        assertEquals("意图插不进库就不能执行", 0, countOf("list_weather"))
        assertTrue(backing.steps(task.id).any { it.content.contains("执行意图无法落库") })
    }

    /** 四种历史状态的重试/复用语义必须分开：只有 FAILED/CANCELLED 可重试，UNKNOWN 绝不。 */
    @Test
    fun `四种历史执行状态的重试语义`() = runBlocking {
        suspend fun runWith(seed: ToolExecState): Pair<Int, ToolExecState> {
            counts.clear()
            val store = InMemoryAgentStore()
            val task = store.create(AgentTask(id = "t-state-$seed", goal = "g", status = TaskStatus.PENDING))
            seedExec(store, task.id, "list_weather", seed)
            val loop = loopOf(
                store,
                ProviderScript(resp("", listOf(call("c1", "list_weather"))), resp("结束")),
                listOf(countingTool("list_weather")),
            )
            loop.run(task.id)
            return countOf("list_weather") to store.toolExecutions(task.id).last().state
        }

        // FAILED → 允许重试一次
        val (failedRuns, failedState) = runWith(ToolExecState.FAILED)
        assertEquals("FAILED 可重试", 1, failedRuns)
        assertEquals(ToolExecState.SUCCEEDED, failedState)

        // CANCELLED（从未开始）→ 允许重试
        val (cancelledRuns, cancelledState) = runWith(ToolExecState.CANCELLED)
        assertEquals("CANCELLED 可重试", 1, cancelledRuns)
        assertEquals(ToolExecState.SUCCEEDED, cancelledState)

        // UNKNOWN（可能已产生副作用）→ 绝不重试
        val (unknownRuns, unknownState) = runWith(ToolExecState.UNKNOWN)
        assertEquals("UNKNOWN 绝不重试", 0, unknownRuns)
        assertEquals(ToolExecState.UNKNOWN, unknownState)

        // SUCCEEDED → 复用结果，不执行
        val (successRuns, successState) = runWith(ToolExecState.SUCCEEDED)
        assertEquals("SUCCEEDED 直接复用", 0, successRuns)
        assertEquals(ToolExecState.SUCCEEDED, successState)
    }

    // ---------------------------------------------------------------- 最终结果必须含失败/阻断

    /** 前置失败、下游 BLOCKED，模型随后收尾：最终结果必须把这两类都列出来。 */
    @Test
    fun `最终结果必须列出失败与被阻断步骤`() = runBlocking {
        counts.clear()
        val store = InMemoryAgentStore()
        val tools = listOf(
            countingTool("list_weather", ok = false),
            countingTool("create_reminder", Risk.WRITE_LOCAL, "reminder"),
        )
        val plan = planJson(
            step("查天气", "list_weather"),
            step("建提醒", "create_reminder", listOf("查天气")),
        )
        val loop = loopOf(
            store,
            ProviderScript(resp("", listOf(call("c1", "list_weather"))), resp("尽力了")),
            tools,
            plan,
        )
        val planned = loop.startWithPlanning("帮我把行程整理好并做好提醒", sessionId = "s1")
            as AgentLoop.StartOutcome.Planned
        val out = loop.confirmPlan(planned.task.id)
        assertTrue(out is RunOutcome.Completed)

        val result = (out as RunOutcome.Completed).task.result
        assertTrue("结果必须写失败步骤：$result", result.contains("失败 1 步"))
        assertTrue("失败步骤要带原因：$result", result.contains("查天气"))
        assertTrue("结果必须写被阻断步骤：$result", result.contains("被阻断 1 步"))
        assertTrue("被阻断步骤要点名：$result", result.contains("建提醒"))

        // 进度记录与最终结果同口径
        val progress = loop.progressSummary(planned.task.id)
        assertNotNull(progress)
        assertTrue("进度记录也必须包含被阻断步骤：$progress", progress!!.contains("被阻断 1 步"))
    }

    // ---------------------------------------------------------------- 执行资格（真并发）

    /** 真的两个协程同时抢同一个任务：只有一个取得执行资格，另一个立刻 AlreadyActive。 */
    @Test
    fun `并行入口只有一个取得执行资格`() = runBlocking {
        counts.clear()
        val store = InMemoryAgentStore()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val slowTool = tool("list_courier") { _ ->
            counts.merge("list_courier", 1) { a, b -> a + b }
            started.complete(Unit)
            release.await()
            ToolResult.ok("查到了")
        }
        val loop = loopOf(
            store,
            ProviderScript(resp("", listOf(call("c1", "list_courier"))), resp("查到了")),
            listOf(slowTool),
        )
        val task = store.create(AgentTask(id = "t-race", goal = "g", status = TaskStatus.PENDING))

        val first = async { loop.run(task.id) }
        withTimeout(5_000) { started.await() }
        // 第一个循环正卡在工具里（真的在执行），第二个入口此刻必须被拒绝
        val second = async { loop.run(task.id) }
        val secondOutcome = withTimeout(5_000) { second.await() }
        assertTrue("第二个入口必须立刻 AlreadyActive，实际 $secondOutcome", secondOutcome is RunOutcome.AlreadyActive)

        release.complete(Unit)
        val firstOutcome = withTimeout(5_000) { first.await() }
        assertTrue(firstOutcome is RunOutcome.Completed)
        assertEquals("工具只执行一次", 1, countOf("list_courier"))
        assertFalse("执行结束必须释放执行资格", "t-race" in AgentCoordinator.executingTasks())
    }

    /** 任务完成 / 取消 / 从未开始（PAUSED）之后，重复入口的行为都要正常，且资格必须已释放。 */
    @Test
    fun `终态与暂停任务的重复入口行为`() = runBlocking {
        counts.clear()
        val store = InMemoryAgentStore()
        // 每个场景用**独立剧本**：剧本是按索引回放的，共用会让后面的场景拿到"最终答复"、
        // 根本不发工具调用（这不是被测行为，是测试替身耗尽）。
        fun newLoop() = loopOf(
            store,
            ProviderScript(resp("", listOf(call("c1", "list_courier"))), resp("查到了")),
            listOf(countingTool("list_courier")),
        )

        // 1) 正常跑完 → 再 run 一次只能是"已完成"，不重复执行
        val loop1 = newLoop()
        val done = store.create(AgentTask(id = "t-done", goal = "g", status = TaskStatus.PENDING))
        assertTrue(loop1.run(done.id) is RunOutcome.Completed)
        assertEquals(1, countOf("list_courier"))
        assertTrue("已完成任务再跑不重复执行", loop1.run(done.id) is RunOutcome.Completed)
        assertEquals(1, countOf("list_courier"))
        assertFalse("t-done" in AgentCoordinator.executingTasks())

        // 2) 取消后 → 再 run 得到 Cancelled，不执行任何工具
        val loop2 = newLoop()
        val cancelled = store.create(AgentTask(id = "t-cancel", goal = "g", status = TaskStatus.PENDING))
        loop2.cancel(cancelled.id, "不做了")
        assertTrue(loop2.run(cancelled.id) is RunOutcome.Cancelled)
        assertEquals("取消后不得执行", 1, countOf("list_courier"))
        assertFalse("t-cancel" in AgentCoordinator.executingTasks())

        // 3) 暂停（未开始）→ 可以继续执行
        val loop3 = newLoop()
        val paused = store.create(AgentTask(id = "t-paused", goal = "g", status = TaskStatus.PAUSED))
        assertTrue(loop3.run(paused.id) is RunOutcome.Completed)
        assertEquals(2, countOf("list_courier"))
        assertFalse("t-paused" in AgentCoordinator.executingTasks())
    }

    // ---------------------------------------------------------------- 空步骤计划

    /** 有计划记录但步骤为空：任何状态都不能绕过门禁执行工具。 */
    @Test
    fun `空步骤计划的不同状态都不能执行工具`() = runBlocking {
        data class Case(val status: PlanStatus, val expectText: String)
        val cases = listOf(
            Case(PlanStatus.DRAFT, "计划还没确认"),
            Case(PlanStatus.WAITING_INFO, "待补充的信息"),
            Case(PlanStatus.ACTIVE, "没有任何步骤"),
            Case(PlanStatus.DONE, "计划已结束"),
        )
        for (case in cases) {
            counts.clear()
            val store = InMemoryAgentStore()
            val task = store.create(
                AgentTask(id = "t-empty-${case.status}", goal = "g", status = TaskStatus.PAUSED)
            )
            store.setPlan(
                task.id,
                AgentPlan(goal = "g", steps = emptyList(), status = case.status),
            )
            val loop = loopOf(
                store,
                ProviderScript(resp("", listOf(call("c1", "list_courier"))), resp("结束")),
                listOf(countingTool("list_courier")),
            )

            loop.run(task.id)
            assertEquals("${case.status} 的空计划不得执行工具", 0, countOf("list_courier"))
            assertTrue(
                "${case.status} 要留下可读记录，实际：" +
                    store.steps(task.id).joinToString(" | ") { it.content },
                store.steps(task.id).any { it.content.contains(case.expectText) },
            )
        }
    }

    // ---------------------------------------------------------------- 认领规则（替身与真库必须一致）

    private fun claimExec(key: String, attempts: Int, state: ToolExecState = ToolExecState.RUNNING) =
        ToolExecution(
            executionId = "e-claim", taskId = "t-claim", tool = "list_weather", args = "{}",
            idemKey = key, state = state, attempts = attempts, createdAt = 1L, updatedAt = attempts.toLong(),
        )

    @Test
    fun `认领规则：首跑 attempts 必须正好是 1`() {
        val store = InMemoryAgentStore()
        assertNull("没有历史记录时 attempts=2 不能凭空首跑", store.claimToolExecution(claimExec("k-first", 2)))
        assertNull("attempts=0 不是合法首跑", store.claimToolExecution(claimExec("k-first", 0)))
        assertNotNull("attempts=1 应认领成功", store.claimToolExecution(claimExec("k-first", 1)))
    }

    @Test
    fun `认领规则：重试必须严格递增 1`() {
        val store = InMemoryAgentStore()
        store.beginToolExecution(claimExec("k-retry", 1, ToolExecState.FAILED))
        assertNull("不递增（1→1）必须失败", store.claimToolExecution(claimExec("k-retry", 1)))
        assertNull("跳号（1→3）必须失败", store.claimToolExecution(claimExec("k-retry", 3)))
        val ok = store.claimToolExecution(claimExec("k-retry", 2))
        assertNotNull("1→2 应成功", ok)
        assertEquals(2, ok!!.attempts)
        assertEquals(ToolExecState.RUNNING, ok.state)
        assertNull("已推进到 2 后再拿 2 也不能成功", store.claimToolExecution(claimExec("k-retry", 2)))
    }

    @Test
    fun `认领规则：两个竞争者只有一个成功`() {
        val store = InMemoryAgentStore()
        store.beginToolExecution(claimExec("k-race", 1, ToolExecState.CANCELLED))
        val first = store.claimToolExecution(claimExec("k-race", 2))
        val second = store.claimToolExecution(claimExec("k-race", 2))
        assertNotNull("先到的应成功", first)
        assertNull("后到的必须失败", second)
    }

    @Test
    fun `认领规则：UNKNOWN 与 SUCCEEDED 不允许重新认领`() {
        val store = InMemoryAgentStore()
        store.beginToolExecution(claimExec("k-unknown", 1, ToolExecState.UNKNOWN))
        assertNull("UNKNOWN 绝不重试", store.claimToolExecution(claimExec("k-unknown", 2)))
        store.beginToolExecution(claimExec("k-succeeded", 1, ToolExecState.SUCCEEDED))
        assertNull("SUCCEEDED 不再认领", store.claimToolExecution(claimExec("k-succeeded", 2)))
        store.beginToolExecution(claimExec("k-running", 1, ToolExecState.RUNNING))
        assertNull("RUNNING 不允许被抢占", store.claimToolExecution(claimExec("k-running", 2)))
    }

    // ---------------------------------------------------------------- 幂等状态语义

    /** CANCELLED（没开始执行）与 UNKNOWN（可能已产生副作用）必须分开：前者可重试，后者不行。 */
    @Test
    fun `取消态允许重试而未知态不允许`() = runBlocking {
        val store = InMemoryAgentStore()
        val key = "task|tool|a=1"
        store.beginToolExecution(
            ToolExecution(
                executionId = "e-cancel", taskId = "task", tool = "tool", args = """{"a":1}""",
                idemKey = key, state = ToolExecState.CANCELLED, createdAt = 1L, updatedAt = 1L,
            )
        )
        assertEquals(ToolExecState.CANCELLED, store.findToolExecution(key)!!.state)
        // 恢复流程只把 RUNNING/PENDING 判为 UNKNOWN，已取消的不受影响
        assertEquals(0, store.recoverRunningExecutions(2L, "task"))
        assertEquals(ToolExecState.CANCELLED, store.findToolExecution(key)!!.state)
    }
}
