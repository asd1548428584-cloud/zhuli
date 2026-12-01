package com.zhuli.agent

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
        assertTrue("结果必须说明还有几步没做，实际：$result", result.contains("还有 1 步没有执行"))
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
        assertTrue("要写完成比例：$text", text!!.contains("1/3"))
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
