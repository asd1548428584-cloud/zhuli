package com.zhuli.agent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批次3 三轮：**端到端调用链**（规划 → 确认 → 多工具执行 → 审批 → 状态同步）。
 *
 * 用 InMemoryAgentStore + 注册真实结构的 stub 工具（走 Policy/审批/幂等全套）。
 */
class AgentPlanE2ETest {

    /** 可控的模型后端：按剧本回放 toolCalls。 */
    private class ScriptedProvider(private val script: List<ModelResponse>) : ModelProvider {
        // tools = true 必须显式给：ModelCapabilities 默认 tools=false，
        // 而 AgentLoop 执行阶段的 callModel 是 needTools=true —— 缺这一项时 ModelRouter
        // 直接判定"没有可用的模型能调用工具"，整条执行链降级后失败（本轮 17 例的共同根因）。
        override val capabilities = ModelCapabilities(
            providerId = "script", modelId = "script", kind = ProviderKind.CLOUD,
            tools = true, tier = 2,
        )
        private var idx = 0
        override suspend fun complete(request: ModelRequest): ModelResponse {
            val r = script.getOrNull(idx) ?: ModelResponse(text = "完成", providerId = "s", modelId = "s")
            idx++
            return r
        }
    }

    /**
     * 每次调用都返回同一段计划 JSON 的规划后端。
     *
     * 不能复用 [ScriptedProvider]：规划器在一次会话里可能被调用多次
     * （第二次 startWithPlanning / 重新规划），剧本耗尽后会退化成纯文本，
     * 计划解析失败 → 走"直接执行"分支，测试就会拿到 Ran 而不是 Planned。
     */
    private class RepeatingPlanner(private val reply: String) : ModelProvider {
        override val capabilities = ModelCapabilities(
            providerId = "planner", modelId = "planner", kind = ProviderKind.CLOUD,
            tools = true, tier = 2,
        )
        override suspend fun complete(request: ModelRequest): ModelResponse =
            ModelResponse(text = reply, providerId = "planner", modelId = "planner")
    }

    private fun tool(
        name: String,
        risk: Risk = Risk.READ_ONLY,
        op: String = "read",
        ok: Boolean = true,
    ) = RegisteredTool(
        spec = ToolSpec(name, "测试工具 $name", """{"type":"object","properties":{}}"""),
        risk = risk,
        op = op,
        execute = { if (ok) ToolResult.ok("$name 成功") else ToolResult.fail("$name 挂了") },
    )

    private fun loop(
        store: InMemoryAgentStore,
        script: List<ModelResponse>,
    ): AgentLoop {
        val router = ModelRouter(providers = listOf(ScriptedProvider(script)))
        return AgentLoop(
            router = router,
            tools = ToolRegistry(listOf(
                tool("list_weather"),
                tool("list_courier"),
                tool("create_reminder", risk = Risk.WRITE_LOCAL, op = "reminder"),
            )),
            store = store,
            policy = PolicyEngine(),
            planner = PlanSolver(ModelRouter(providers = listOf(RepeatingPlanner("""{"steps":[
                {"title":"查天气","dependsOn":[],"toolHint":"list_weather"},
                {"title":"建提醒","dependsOn":["查天气"],"toolHint":"create_reminder"}]}"""))), clock = { 1_000L }),
        )
    }

    private fun call(id: String, name: String) = ToolCall(id, name, "{}")

    private fun modelCalls(vararg calls: ToolCall) = ModelResponse(
        text = "", toolCalls = calls.toList(), providerId = "s", modelId = "s",
    )

    // ---------------------------------------------------------------- 场景 1

    @Test fun `规划确认两步连续执行均 DONE`() = runBlocking {
        val store = InMemoryAgentStore()
        val loop = loop(store, listOf(
            modelCalls(call("c1", "list_weather")),   // 第一步
            modelCalls(call("c2", "create_reminder")), // 第二步（依赖第一步）
            ModelResponse(text = "都办好了", providerId = "s", modelId = "s"),
        ))
        val planned = loop.startWithPlanning("帮我把行程整理好并做好提醒", sessionId = "s1") as AgentLoop.StartOutcome.Planned
        val outcome = loop.confirmPlan(planned.task.id)

        // 第二步 create_reminder 是 WRITE_LOCAL → 需要审批 → 挂起
        assertTrue("第二步需要审批", outcome is RunOutcome.Suspended)
        val approved = loop.approve(planned.task.id, allow = true)
        assertTrue("批准后应继续", approved is RunOutcome.Completed)

        val plan = store.getPlan(planned.task.id)!!
        assertEquals("第一步 DONE", PlanStepStatus.DONE, plan.steps[0].status)
        assertEquals("第二步 DONE", PlanStepStatus.DONE, plan.steps[1].status)
        assertEquals("计划 DONE", PlanStatus.DONE, plan.status)
    }

    @Test fun `第一步失败则下游 BLOCKED`() = runBlocking {
        val store = InMemoryAgentStore()
        // 注册一个会失败的工具
        val failingLoop = AgentLoop(
            // 执行剧本：第一次就调工具（规划由 planner 自己的后端负责）
            router = ModelRouter(providers = listOf(ScriptedProvider(listOf(
                modelCalls(call("c1", "list_courier")),
                ModelResponse(text = "结束", providerId = "s", modelId = "s"),
            )))),
            tools = ToolRegistry(listOf(
                RegisteredTool(
                    ToolSpec("list_courier", "查快递", """{"type":"object","properties":{}}"""),
                    Risk.READ_ONLY, "read",
                    execute = { ToolResult.fail("网络断了") },
                ),
            )),
            store = store,
            policy = PolicyEngine(),
            planner = PlanSolver(ModelRouter(providers = listOf(ScriptedProvider(listOf(
                ModelResponse(text = """{"steps":[
                    {"title":"查快递","dependsOn":[],"toolHint":"list_courier"},
                    {"title":"整理","dependsOn":["查快递"]}]}""", providerId = "s", modelId = "s"),
                ModelResponse(text = "done", providerId = "s", modelId = "s"),
            )))), clock = { 1_000L }),
        )
        val planned = failingLoop.startWithPlanning("帮我把行程整理好并做好提醒", sessionId = "s1") as AgentLoop.StartOutcome.Planned
        val outcome = failingLoop.confirmPlan(planned.task.id)
        assertTrue(outcome is RunOutcome.Completed)

        val plan = store.getPlan(planned.task.id)!!
        assertEquals("第一步 FAILED", PlanStepStatus.FAILED, plan.steps[0].status)
        assertEquals("下游 BLOCKED", PlanStepStatus.BLOCKED, plan.steps[1].status)
    }

    @Test fun `审批被拒时不执行且步骤不标 DONE`() = runBlocking {
        val store = InMemoryAgentStore()
        var weather = 0
        var executed = 0
        val loop = AgentLoop(
            router = ModelRouter(providers = listOf(ScriptedProvider(listOf(
                modelCalls(call("c1", "list_weather")),
                modelCalls(call("c2", "create_reminder")),
                ModelResponse(text = "结束", providerId = "s", modelId = "s"),
            )))),
            tools = ToolRegistry(listOf(
                RegisteredTool(
                    ToolSpec("list_weather", "查天气", """{"type":"object","properties":{}}"""),
                    Risk.READ_ONLY, "read",
                    execute = { weather++; ToolResult.ok("晴") },
                ),
                RegisteredTool(
                    ToolSpec("create_reminder", "建提醒", """{"type":"object","properties":{}}"""),
                    Risk.WRITE_LOCAL, "reminder",
                    execute = { executed++; ToolResult.ok("提醒已建") },
                ),
            )),
            store = store,
            policy = PolicyEngine(),
            planner = PlanSolver(ModelRouter(providers = listOf(ScriptedProvider(listOf(
                    ModelResponse(text = """{"steps":[
                        {"title":"查天气","dependsOn":[],"toolHint":"list_weather"},
                        {"title":"建提醒","dependsOn":["查天气"],"toolHint":"create_reminder"}]}""",
                        providerId = "s", modelId = "s"),
                    ModelResponse(text = "done", providerId = "s", modelId = "s"),
                )))), clock = { 1_000L }),
        )
        val planned = loop.startWithPlanning("帮我把行程整理好并做好提醒", sessionId = "s1") as AgentLoop.StartOutcome.Planned
        val outcome = loop.confirmPlan(planned.task.id)
        assertTrue("第二步需要审批", outcome is RunOutcome.Suspended)
        assertEquals("审批前第一步（只读）已执行一次", 1, weather)
        assertEquals("审批前写操作一次都没执行", 0, executed)

        // 拒绝：工具不得执行
        loop.approve(planned.task.id, allow = false)
        assertEquals("拒绝后写工具不得执行", 0, executed)
        assertEquals("只读步骤不会因为拒绝被回滚重跑", 1, weather)

        val plan = store.getPlan(planned.task.id)!!
        assertEquals("第一步 DONE", PlanStepStatus.DONE, plan.steps[0].status)
        // 四轮 P1：被拒步骤必须明确 FAILED（保留拒绝原因），绝不 RUNNING / DONE
        assertEquals("被拒步骤必须 FAILED", PlanStepStatus.FAILED, plan.steps[1].status)
        assertTrue("拒绝原因必须保留", plan.steps[1].error.contains("用户拒绝"))
    }

    // ---------------------------------------------------------------- 四轮新增

    @Test fun `参数校验失败时不进入审批且步骤 FAILED`() = runBlocking {
        val store = InMemoryAgentStore()
        val loop = AgentLoop(
            router = ModelRouter(providers = listOf(ScriptedProvider(listOf(
                modelCalls(call("c1", "set_alarm")),
                ModelResponse(text = "结束", providerId = "s", modelId = "s"),
            )))),
            tools = ToolRegistry(listOf(
                RegisteredTool(
                    ToolSpec("set_alarm", "设闹钟",
                        """{"type":"object","properties":{"time":{"type":"string"}},"required":["time"]}"""),
                    Risk.WRITE_LOCAL, "alarm",
                    execute = { ToolResult.ok("闹钟已设") },
                ),
            )),
            store = store,
            policy = PolicyEngine(),
            planner = PlanSolver(ModelRouter(providers = listOf(ScriptedProvider(listOf(
                ModelResponse(text = """{"steps":[{"title":"设闹钟","dependsOn":[],"toolHint":"set_alarm"}]}""",
                    providerId = "s", modelId = "s"),
                ModelResponse(text = "done", providerId = "s", modelId = "s"),
            )))), clock = { 1_000L }),
        )
        val planned = loop.startWithPlanning("帮我把闹钟设好并整理好行程", sessionId = "s1") as AgentLoop.StartOutcome.Planned
        val outcome = loop.confirmPlan(planned.task.id)
        // 参数校验在策略与审批**之前**：参数不全的写操作不会先弹审批，
        // 直接失败（不让用户为一次注定失败的调用点头）。
        assertTrue("参数不合法 → 不进审批", outcome is RunOutcome.Completed)
        val task = store.get(planned.task.id)!!
        assertTrue("没有待审批调用", task.pendingApproval == null)

        val plan = store.getPlan(planned.task.id)!!
        assertEquals("参数校验失败 → 步骤 FAILED", PlanStepStatus.FAILED, plan.steps[0].status)
        assertTrue("错误原因保留", plan.steps[0].error.contains("参数校验失败"))
    }

    @Test fun `审批时未知工具不永久 RUNNING`() = runBlocking {
        val store = InMemoryAgentStore()
        val loop = AgentLoop(
            router = ModelRouter(providers = listOf(ScriptedProvider(listOf(
                modelCalls(call("c1", "ghost_tool")),
                ModelResponse(text = "结束", providerId = "s", modelId = "s"),
            )))),
            tools = ToolRegistry(listOf(tool("list_weather"))),
            store = store,
            policy = PolicyEngine(),
            planner = PlanSolver(ModelRouter(providers = listOf(ScriptedProvider(listOf(
                ModelResponse(text = """{"steps":[{"title":"查不存在","dependsOn":[],"toolHint":"ghost_tool"}]}""",
                    providerId = "s", modelId = "s"),
                ModelResponse(text = "done", providerId = "s", modelId = "s"),
            )))), clock = { 1_000L }),
        )
        val planned = loop.startWithPlanning("帮我把不存在的东西查清楚并整理好", sessionId = "s1") as AgentLoop.StartOutcome.Planned
        val outcome = loop.confirmPlan(planned.task.id)
        assertTrue(outcome is RunOutcome.Completed)
        val plan = store.getPlan(planned.task.id)!!
        // 步骤 toolHint 就是 ghost_tool → MATCHED → 未知工具 → 步骤 FAILED（不永久 RUNNING）
        assertEquals("未知工具 → 步骤 FAILED", PlanStepStatus.FAILED, plan.steps[0].status)
        assertTrue("错误原因保留", plan.steps[0].error.contains("未知工具"))
    }

    @Test fun `审批指纹不匹配不执行且不误标 DONE`() = runBlocking {
        val store = InMemoryAgentStore()
        // 单步计划：建提醒（需要审批）
        val loop = AgentLoop(
            router = ModelRouter(providers = listOf(ScriptedProvider(listOf(
                modelCalls(call("c1", "create_reminder")),
                ModelResponse(text = "结束", providerId = "s", modelId = "s"),
            )))),
            tools = ToolRegistry(listOf(
                tool("list_weather"),
                RegisteredTool(
                    ToolSpec("create_reminder", "建提醒", """{"type":"object","properties":{}}"""),
                    Risk.WRITE_LOCAL, "reminder",
                    execute = { ToolResult.ok("提醒已建") },
                ),
            )),
            store = store,
            policy = PolicyEngine(),
            planner = PlanSolver(ModelRouter(providers = listOf(ScriptedProvider(listOf(
                ModelResponse(text = """{"steps":[{"title":"建提醒","dependsOn":[],"toolHint":"create_reminder"}]}""",
                    providerId = "s", modelId = "s"),
                ModelResponse(text = "done", providerId = "s", modelId = "s"),
            )))), clock = { 1_000L }),
        )
        val planned = loop.startWithPlanning("帮我把行程整理好并做好提醒", sessionId = "s1") as AgentLoop.StartOutcome.Planned
        val outcome = loop.confirmPlan(planned.task.id)
        assertTrue("需要审批", outcome is RunOutcome.Suspended)
        // 指纹不匹配 → 拒绝执行
        val result = loop.approve(planned.task.id, allow = true, fingerprint = "wrong-fingerprint")
        assertTrue(result is RunOutcome.Failed)
        val plan = store.getPlan(planned.task.id)!!
        assertEquals("指纹不匹配 → 步骤 FAILED（不是 DONE）", PlanStepStatus.FAILED, plan.steps[0].status)
    }

    // ---------------------------------------------------------------- 五轮：审批恢复闭环

    /** 两步都是 READ_ONLY：批准后第二步（依赖第一步）正常执行。 */
    private fun twoReadonlyLoop(store: InMemoryAgentStore) = AgentLoop(
        router = ModelRouter(providers = listOf(ScriptedProvider(listOf(
            modelCalls(call("c1", "list_weather")),
            modelCalls(call("c2", "list_courier")),
            ModelResponse(text = "完成", providerId = "s", modelId = "s"),
        )))),
        tools = ToolRegistry(listOf(tool("list_weather"), tool("list_courier"))),
        store = store,
        policy = PolicyEngine(),
        planner = PlanSolver(ModelRouter(providers = listOf(ScriptedProvider(listOf(
            ModelResponse(text = """{"steps":[
                {"title":"查天气","dependsOn":[],"toolHint":"list_weather"},
                {"title":"查快递","dependsOn":["查天气"],"toolHint":"list_courier"}]}""",
                providerId = "s", modelId = "s"),
            ModelResponse(text = "done", providerId = "s", modelId = "s"),
        )))), clock = { 1_000L }),
    )

    @Test fun `批准后依赖它的第二步正常执行`() = runBlocking {
        val store = InMemoryAgentStore()
        val loop = twoReadonlyLoop(store)
        val planned = loop.startWithPlanning("帮我把行程整理好并做好提醒", sessionId = "s1") as AgentLoop.StartOutcome.Planned
        val outcome = loop.confirmPlan(planned.task.id)
        assertTrue("READ_ONLY 无需审批，直接完成", outcome is RunOutcome.Completed)
        val plan = store.getPlan(planned.task.id)!!
        assertEquals("第一步 DONE", PlanStepStatus.DONE, plan.steps[0].status)
        assertEquals("依赖满足的第二步也 DONE", PlanStepStatus.DONE, plan.steps[1].status)
    }

    /** 场景 A 的循环体：A 审批 → B 审批 → C（同一批 remainingCalls 连续审批）。 */
    /**
     * 同一批模型响应返回三个调用：A、B、C。
     *
     * - allNeedApproval=false（第六轮场景 A/B）：A、B 是 create_reminder（写），C 是 list_courier（只读）；
     * - allNeedApproval=true（七轮真三连审批）：A、B、C 是三个**不同 op** 的写操作
     *   （create_reminder / set_alarm / send_note）—— WRITE_LOCAL 同类免问，
     *   同 op 的第二个调用不会再次审批；不同 op 才会每次都 ASK。
     */
    private fun tripleApprovalLoop(
        store: InMemoryAgentStore,
        execCount: HashMap<String, Int>,
        allNeedApproval: Boolean = false,
    ): AgentLoop {
        val thirdName = if (allNeedApproval) "send_note" else "list_courier"
        val secondName = "set_alarm"   // 与 A 不同 op：否则 WRITE_LOCAL 同类免问，B 不会再次审批
        val thirdTitle = if (allNeedApproval) "发通知" else "查快递"
        val secondTitle = "设闹钟"

        return AgentLoop(
            router = ModelRouter(providers = listOf(ScriptedProvider(listOf(
                modelCalls(
                    call("c1", "create_reminder"),
                    call("c2", secondName),
                    call("c3", thirdName),
                ),
                ModelResponse(text = "完成", providerId = "s", modelId = "s"),
            )))),
            tools = ToolRegistry(listOf(
                writeTool("create_reminder", "建提醒", "reminder", execCount),
                writeTool(secondName, secondTitle, "op-$secondName", execCount),
                // 第三工具只注册一次：只读（allNeedApproval=false）或写（true）
                if (thirdName == "list_courier") RegisteredTool(
                    ToolSpec("list_courier", "查快递", """{"type":"object","properties":{}}"""),
                    Risk.READ_ONLY, "read",
                    execute = {
                        execCount.merge("list_courier", 1) { a, b -> a + b }
                        ToolResult.ok("取件码 8899")
                    },
                ) else writeTool(thirdName, thirdTitle, "op-$thirdName", execCount),
            )),
            store = store,
            policy = PolicyEngine(),
            planner = PlanSolver(ModelRouter(providers = listOf(ScriptedProvider(listOf(
                ModelResponse(text = planJsonFor(allNeedApproval, thirdName, thirdTitle),
                    providerId = "s", modelId = "s"),
                ModelResponse(text = "done", providerId = "s", modelId = "s"),
            )))), clock = { 1_000L }),
        )
    }

    /** WRITE_LOCAL 测试工具（不同 op 各自需要审批）。 */
    private fun writeTool(
        name: String,
        desc: String,
        op: String,
        execCount: HashMap<String, Int>,
    ) = RegisteredTool(
        ToolSpec(name, desc, """{"type":"object","properties":{}}"""),
        Risk.WRITE_LOCAL, op,
        execute = {
            execCount.merge(name, 1) { a, b -> a + b }
            ToolResult.ok("$desc 完成")
        },
    )

    /** 三步计划的 JSON（第二步恒为 set_alarm；第三步按 allNeedApproval 切换）。 */
    private fun planJsonFor(
        allNeedApproval: Boolean,
        thirdName: String,
        thirdTitle: String,
    ): String = """{"steps":[
        {"title":"建提醒一","dependsOn":[],"toolHint":"create_reminder"},
        {"title":"设闹钟","dependsOn":["建提醒一"],"toolHint":"set_alarm"},
        {"title":"$thirdTitle","dependsOn":["设闹钟"],"toolHint":"$thirdName"}]}"""

    @Test fun `连续两次审批后第三项不丢失`() = runBlocking {
        val store = InMemoryAgentStore()
        val execCount = HashMap<String, Int>()
        val loop = tripleApprovalLoop(store, execCount)

        val planned = loop.startWithPlanning("帮我把行程整理好并做好提醒", sessionId = "s1") as AgentLoop.StartOutcome.Planned
        // 第一次执行：A 需要审批 → 挂起（B、C 已入剩余队列）
        val first = loop.confirmPlan(planned.task.id)
        assertTrue("A 需要审批 → 挂起", first is RunOutcome.Suspended)
        assertEquals("A 未执行", 0, execCount["create_reminder"] ?: 0)

        // 批准 A → 执行 A；B 再次需要审批 → 挂起
        val afterA = loop.approve(planned.task.id, allow = true)
        assertTrue("A 批准后 B 需要审批 → 再次挂起", afterA is RunOutcome.Suspended)
        assertEquals("A 只执行一次", 1, execCount["create_reminder"] ?: 0)

        // 六轮 P1：第二次审批记录里必须仍包含 C
        val taskB = store.get(planned.task.id)!!
        val approvalB = taskB.pendingApproval!!
        val tailAfterB = CallCodec.decode(approvalB.remainingCallsJson)
        assertEquals("B 审批时剩余队列必须仍含 C", listOf("c3"), tailAfterB.map { it.id })

        // 批准 B → 执行 B；C（只读）正常执行完成
        val done = loop.approve(planned.task.id, allow = true)
        assertTrue("C 执行后任务完成", done is RunOutcome.Completed)
        assertEquals("create_reminder 只执行一次（A）", 1, execCount["create_reminder"] ?: 0)
        assertEquals("set_alarm 只执行一次（B）", 1, execCount["set_alarm"] ?: 0)
        assertEquals("list_courier 只执行一次（C）", 1, execCount["list_courier"] ?: 0)

        val plan = store.getPlan(planned.task.id)!!
        assertEquals("建提醒一 DONE", PlanStepStatus.DONE, plan.steps[0].status)
        assertEquals("设闹钟 DONE", PlanStepStatus.DONE, plan.steps[1].status)
        assertEquals("查快递 DONE", PlanStepStatus.DONE, plan.steps[2].status)
    }

    /**
     * 七轮 P1：**真正三项都需要审批**的逐级收缩 ——
     * A、B、C 全部是 create_reminder（同一批模型响应返回），
     * 每次批准后都真的出现下一次审批（不是直接完成）。
     */
    @Test fun `连续三项均需审批队列逐级收缩且第三次真的出现`() = runBlocking {
        val store = InMemoryAgentStore()
        val execCount = HashMap<String, Int>()
        val loop = tripleApprovalLoop(store, execCount, allNeedApproval = true)

        val planned = loop.startWithPlanning("帮我把行程整理好并做好提醒", sessionId = "s1") as AgentLoop.StartOutcome.Planned

        // 1) 初次执行 A → 挂起；剩余队列 [B, C]
        val first = loop.confirmPlan(planned.task.id)
        assertTrue("A 需要审批 → 挂起", first is RunOutcome.Suspended)
        val t0 = store.get(planned.task.id)!!
        assertEquals("初次审批剩余 [B,C]", listOf("c2", "c3"),
            CallCodec.decode(t0.pendingApproval!!.remainingCallsJson).map { it.id })
        assertEquals("A 未执行", 0, execCount["create_reminder"] ?: 0)

        // 2) 批准 A → A 执行；B 挂起；剩余队列必须收缩为 [C]
        val afterA = loop.approve(planned.task.id, allow = true)
        assertTrue("A 批准后 B 需要审批 → 再次挂起", afterA is RunOutcome.Suspended)
        assertEquals("A 只执行一次", 1, execCount["create_reminder"] ?: 0)
        val t1 = store.get(planned.task.id)!!
        assertEquals("第二次审批（DB 真实记录）剩余 [C]", listOf("c3"),
            CallCodec.decode(t1.pendingApproval!!.remainingCallsJson).map { it.id })

        // 3) 批准 B → B 执行；C 挂起；剩余队列必须为空
        val afterB = loop.approve(planned.task.id, allow = true)
        assertTrue("B 批准后 C 需要审批 → 第三次挂起（不是直接完成）", afterB is RunOutcome.Suspended)
        assertEquals("B 只执行一次", 1, execCount["set_alarm"] ?: 0)
        val t2 = store.get(planned.task.id)!!
        assertTrue("第三次审批（DB 真实记录）剩余队列为空",
            CallCodec.decode(t2.pendingApproval!!.remainingCallsJson).isEmpty())

        // 4) 批准 C → C 执行；任务完成
        val done = loop.approve(planned.task.id, allow = true)
        assertTrue("C 批准后任务完成", done is RunOutcome.Completed)
        assertEquals("A 只执行一次", 1, execCount["create_reminder"] ?: 0)
        assertEquals("B 只执行一次", 1, execCount["set_alarm"] ?: 0)
        assertEquals("C 只执行一次", 1, execCount["send_note"] ?: 0)

        // 5) 三个计划步骤最终都 DONE
        val plan = store.getPlan(planned.task.id)!!
        assertEquals("建提醒一 DONE", PlanStepStatus.DONE, plan.steps[0].status)
        assertEquals("设闹钟 DONE", PlanStepStatus.DONE, plan.steps[1].status)
        assertEquals("发通知 DONE", PlanStepStatus.DONE, plan.steps[2].status)
    }

    @Test fun `中间步骤被拒绝后后续不自动执行`() = runBlocking {
        val store = InMemoryAgentStore()
        val execCount = HashMap<String, Int>()
        val loop = tripleApprovalLoop(store, execCount)

        val planned = loop.startWithPlanning("帮我把行程整理好并做好提醒", sessionId = "s1") as AgentLoop.StartOutcome.Planned
        assertTrue(loop.confirmPlan(planned.task.id) is RunOutcome.Suspended)
        // A 批准执行
        assertTrue(loop.approve(planned.task.id, allow = true) is RunOutcome.Suspended)
        assertEquals(1, execCount["create_reminder"] ?: 0)
        // B 拒绝：B 不执行，C 不得因 A 已获批而自动执行
        loop.approve(planned.task.id, allow = false)
        assertEquals("拒绝后 create_reminder 仍只执行一次（A）", 1, execCount["create_reminder"] ?: 0)
        assertEquals("C 不得自动执行", 0, execCount["list_courier"] ?: 0)
        val plan = store.getPlan(planned.task.id)!!
        assertTrue("B 应保留拒绝原因", plan.steps[1].error.contains("用户拒绝"))
    }

    @Test fun `审批恢复不匹配计划步骤时不推进计划`() = runBlocking {
        val store = InMemoryAgentStore()
        // 计划只有"查天气"一步；模型却额外调 list_courier（计划外）
        val loop = AgentLoop(
            router = ModelRouter(providers = listOf(ScriptedProvider(listOf(
                modelCalls(call("c1", "list_weather"), call("c2", "list_courier")),
                ModelResponse(text = "完成", providerId = "s", modelId = "s"),
            )))),
            tools = ToolRegistry(listOf(tool("list_weather"), tool("list_courier"))),
            store = store,
            policy = PolicyEngine(),
            planner = PlanSolver(ModelRouter(providers = listOf(ScriptedProvider(listOf(
                ModelResponse(text = """{"steps":[{"title":"查天气","dependsOn":[],"toolHint":"list_weather"}]}""",
                    providerId = "s", modelId = "s"),
                ModelResponse(text = "done", providerId = "s", modelId = "s"),
            )))), clock = { 1_000L }),
        )
        val planned = loop.startWithPlanning("帮我把行程整理好并做好提醒", sessionId = "s1") as AgentLoop.StartOutcome.Planned
        val outcome = loop.confirmPlan(planned.task.id)
        assertTrue(outcome is RunOutcome.Completed)
        val plan = store.getPlan(planned.task.id)!!
        // 计划外 list_courier 不推进任何步骤；查天气正常 DONE
        assertEquals("计划步骤不受计划外调用影响", PlanStepStatus.DONE, plan.steps[0].status)
    }

    @Test fun `取消任务后剩余队列不继续执行`() = runBlocking {
        val store = InMemoryAgentStore()
        val loop = twoReadonlyLoop(store)
        val planned = loop.startWithPlanning("帮我把行程整理好并做好提醒", sessionId = "s1") as AgentLoop.StartOutcome.Planned
        loop.cancel(planned.task.id, "用户不想要了")
        val task = store.get(planned.task.id)!!
        assertEquals(TaskStatus.CANCELLED, task.status)
        val plan = store.getPlan(planned.task.id)!!
        assertTrue("取消后计划终态", plan.status == PlanStatus.CANCELLED)
        assertTrue("未完成步骤全部 CANCELLED",
            plan.steps.all { it.status == PlanStepStatus.CANCELLED })
    }

    /**
     * 五轮 P1：**真实重新规划闭环** ——
     * 1) 创建旧计划；2) 真实执行其中一步到 DONE；3) 保存旧计划独立快照；
     * 4) 真实 replan；5) 从 store 读新计划；6) 只继承可靠匹配的 DONE，
     * 歧义步骤不继承（不会盲目重跑）。
     */
    @Test fun `真实重新规划只继承唯一匹配的 DONE`() = runBlocking {
        val store = InMemoryAgentStore()
        // 旧计划：一步（查快递，READ_ONLY，可直接执行）
        val loop = AgentLoop(
            router = ModelRouter(providers = listOf(ScriptedProvider(listOf(
                modelCalls(call("c1", "list_courier")),
                ModelResponse(text = "完成", providerId = "s", modelId = "s"),
            )))),
            tools = ToolRegistry(listOf(tool("list_courier"))),
            store = store,
            policy = PolicyEngine(),
            planner = PlanSolver(ModelRouter(providers = listOf(ScriptedProvider(listOf(
                ModelResponse(text = """{"steps":[{"title":"查快递","dependsOn":[],"toolHint":"list_courier"}]}""",
                    providerId = "s", modelId = "s"),
                ModelResponse(text = "done", providerId = "s", modelId = "s"),
            )))), clock = { 1_000L }),
        )
        val planned = loop.startWithPlanning("帮我把行程整理好并做好提醒", sessionId = "s1") as AgentLoop.StartOutcome.Planned
        val outcome = loop.confirmPlan(planned.task.id)
        assertTrue("真实执行第一步", outcome is RunOutcome.Completed)

        // 旧计划独立快照（replan 会覆盖 store，必须先存）
        val oldPlan = store.getPlan(planned.task.id)!!
        assertEquals("旧计划第一步应真实 DONE", PlanStepStatus.DONE, oldPlan.steps[0].status)

        // 真实 replan：新计划里两个步骤都与"查快递"同工具相似 → 双方歧义 → 都不继承
        val loop2 = AgentLoop(
            router = ModelRouter(providers = listOf(ScriptedProvider(listOf(
                ModelResponse(text = "完成", providerId = "s", modelId = "s"),
            )))),
            tools = ToolRegistry(listOf(tool("list_courier"))),
            store = store,
            policy = PolicyEngine(),
            planner = PlanSolver(ModelRouter(providers = listOf(ScriptedProvider(listOf(
                ModelResponse(text = """{"steps":[
                    {"title":"查快递","dependsOn":[],"toolHint":"list_courier"},
                    {"title":"查一下快递","dependsOn":[],"toolHint":"list_courier"}]}""",
                    providerId = "s", modelId = "s"),
                ModelResponse(text = "done", providerId = "s", modelId = "s"),
            )))), clock = { 1_000L }),
        )
        val replanned = loop2.replan(planned.task.id, "帮我整理行程（含查快递）")

        // 从 store 读**重新规划后的新计划**（不是把新计划当旧计划再传一遍）
        val newPlan = store.getPlan(planned.task.id)!!
        assertNotNull(replanned)
        assertEquals("歧义：两个相似新步骤都不继承 DONE", 2, newPlan.steps.size)
        assertTrue("第一步不得继承 DONE", newPlan.steps[0].status != PlanStepStatus.DONE)
        assertTrue("第二步不得继承 DONE", newPlan.steps[1].status != PlanStepStatus.DONE)
        // 旧计划的执行记录保留在快照里（可追溯），新计划不会盲目重跑
        assertEquals("旧快照仍可追溯到 DONE", PlanStepStatus.DONE, oldPlan.steps[0].status)
    }

    @Test fun `唯一改名的步骤正常继承 DONE`() = runBlocking {
        val store = InMemoryAgentStore()
        val loop = AgentLoop(
            router = ModelRouter(providers = listOf(ScriptedProvider(listOf(
                modelCalls(call("c1", "list_courier")),
                ModelResponse(text = "完成", providerId = "s", modelId = "s"),
            )))),
            tools = ToolRegistry(listOf(tool("list_courier"))),
            store = store,
            policy = PolicyEngine(),
            planner = PlanSolver(ModelRouter(providers = listOf(ScriptedProvider(listOf(
                ModelResponse(text = """{"steps":[{"title":"查快递","dependsOn":[],"toolHint":"list_courier"}]}""",
                    providerId = "s", modelId = "s"),
                ModelResponse(text = "done", providerId = "s", modelId = "s"),
            )))), clock = { 1_000L }),
        )
        val planned = loop.startWithPlanning("帮我把行程整理好并做好提醒", sessionId = "s1") as AgentLoop.StartOutcome.Planned
        assertTrue(loop.confirmPlan(planned.task.id) is RunOutcome.Completed)
        val oldPlan = store.getPlan(planned.task.id)!!

        // 新计划：唯一改名（查一下快递），同工具、无其他竞争 → 唯一匹配 → 继承 DONE
        val loop2 = AgentLoop(
            router = ModelRouter(providers = listOf(ScriptedProvider(listOf(
                ModelResponse(text = "完成", providerId = "s", modelId = "s"),
            )))),
            tools = ToolRegistry(listOf(tool("list_courier"))),
            store = store,
            policy = PolicyEngine(),
            planner = PlanSolver(ModelRouter(providers = listOf(ScriptedProvider(listOf(
                ModelResponse(text = """{"steps":[{"title":"查一下快递","dependsOn":[],"toolHint":"list_courier"}]}""",
                    providerId = "s", modelId = "s"),
                ModelResponse(text = "done", providerId = "s", modelId = "s"),
            )))), clock = { 1_000L }),
        )
        loop2.replan(planned.task.id, "帮我整理一下行程")

        val newPlan = store.getPlan(planned.task.id)!!
        assertEquals("唯一改名 → 正常继承 DONE", PlanStepStatus.DONE, newPlan.steps[0].status)
        assertEquals("执行结果保留", oldPlan.steps[0].result, newPlan.steps[0].result)
    }

    @Test fun `多工具调用不覆盖此前 DONE`() = runBlocking {
        val store = InMemoryAgentStore()
        // 两个不同工具在同一回合调用（计划外场景也验证不覆盖；这里用计划内两步）
        val loop = AgentLoop(
            router = ModelRouter(providers = listOf(ScriptedProvider(listOf(
                modelCalls(call("c1", "list_weather"), call("c2", "list_courier")),
                ModelResponse(text = "完成", providerId = "s", modelId = "s"),
            )))),
            tools = ToolRegistry(listOf(
                tool("list_weather"), tool("list_courier"),
            )),
            store = store,
            policy = PolicyEngine(),
            planner = PlanSolver(ModelRouter(providers = listOf(ScriptedProvider(listOf(
                    ModelResponse(text = """{"steps":[
                        {"title":"查天气","dependsOn":[],"toolHint":"list_weather"},
                        {"title":"查快递","dependsOn":["查天气"],"toolHint":"list_courier"}]}""",
                        providerId = "s", modelId = "s"),
                ModelResponse(text = "done", providerId = "s", modelId = "s"),
            )))), clock = { 1_000L }),
        )
        val planned = loop.startWithPlanning("帮我把行程整理好并做好提醒", sessionId = "s1") as AgentLoop.StartOutcome.Planned
        val outcome = loop.confirmPlan(planned.task.id)
        assertTrue(outcome is RunOutcome.Completed)

        val plan = store.getPlan(planned.task.id)!!
        assertEquals("前一步 DONE 不被覆盖", PlanStepStatus.DONE, plan.steps[0].status)
        assertEquals("后一步也 DONE", PlanStepStatus.DONE, plan.steps[1].status)
    }

    @Test fun `同一工具两个步骤各自独立推进`() = runBlocking {
        val store = InMemoryAgentStore()
        val loop = AgentLoop(
            router = ModelRouter(providers = listOf(ScriptedProvider(listOf(
                modelCalls(call("c1", "list_weather")),
                modelCalls(call("c2", "list_weather")),
                ModelResponse(text = "完成", providerId = "s", modelId = "s"),
            )))),
            tools = ToolRegistry(listOf(tool("list_weather"))),
            store = store,
            policy = PolicyEngine(),
            planner = PlanSolver(ModelRouter(providers = listOf(ScriptedProvider(listOf(
                    ModelResponse(text = """{"steps":[
                        {"title":"查一次","dependsOn":[],"toolHint":"list_weather"},
                        {"title":"再查一次","dependsOn":["查一次"],"toolHint":"list_weather"}]}""",
                        providerId = "s", modelId = "s"),
                ModelResponse(text = "done", providerId = "s", modelId = "s"),
            )))), clock = { 1_000L }),
        )
        val planned = loop.startWithPlanning("帮我把行程整理好并做好提醒", sessionId = "s1") as AgentLoop.StartOutcome.Planned
        val outcome = loop.confirmPlan(planned.task.id)
        assertTrue(outcome is RunOutcome.Completed)

        val plan = store.getPlan(planned.task.id)!!
        assertEquals("第一个同名步骤 DONE", PlanStepStatus.DONE, plan.steps[0].status)
        assertEquals("第二个同名步骤 DONE（依赖满足后推进）", PlanStepStatus.DONE, plan.steps[1].status)
    }

    @Test fun `进程恢复不把 RUNNING 误判为 DONE`() = runBlocking {
        val store = InMemoryAgentStore()
        val plan = AgentPlan(
            goal = "g",
            steps = listOf(
                PlanStep(id = "s1", title = "查天气", toolHint = "list_weather", status = PlanStepStatus.RUNNING),
            ),
            status = PlanStatus.ACTIVE,
        )
        store.create(AgentTask(id = "t", goal = "g"))
        store.setPlan("t", plan)

        val recovered = PlanGate.recoverRunning(plan, 1_000L)
        assertEquals("RUNNING 必须回落 READY", PlanStepStatus.READY, recovered.steps[0].status)
    }

    @Test fun `不同会话计划隔离`() = runBlocking {
        val store = InMemoryAgentStore()
        val loop = loop(store, listOf(ModelResponse(text = "完成", providerId = "s", modelId = "s")))
        val a = loop.startWithPlanning("帮我把行程A整理好并做好提醒", sessionId = "session-A") as AgentLoop.StartOutcome.Planned
        val b = loop.startWithPlanning("帮我把行程B整理好并做好提醒", sessionId = "session-B") as AgentLoop.StartOutcome.Planned
        assertTrue("两个任务必须是不同任务", a.task.id != b.task.id)
        val planA = store.getPlan(a.task.id)!!
        val planB = store.getPlan(b.task.id)!!
        assertEquals("各自目标独立", "帮我把行程A整理好并做好提醒", planA.goal)
        assertEquals("各自目标独立", "帮我把行程B整理好并做好提醒", planB.goal)
        assertEquals("A 任务读回来的计划就是 A 的", a.plan.goal, planA.goal)
        assertEquals("B 任务读回来的计划就是 B 的", b.plan.goal, planB.goal)
        assertEquals("任务目标与计划目标一致", planA.goal, store.get(a.task.id)!!.goal)
        assertEquals("任务目标与计划目标一致", planB.goal, store.get(b.task.id)!!.goal)
    }

    @Test fun `计划外调用仍受策略约束`() = runBlocking {
        val store = InMemoryAgentStore()
        // 计划外调用一个高风险工具 —— 即使没有计划，也必须走审批
        val loop = AgentLoop(
            router = ModelRouter(providers = listOf(ScriptedProvider(listOf(
                modelCalls(call("c1", "create_reminder")),
                ModelResponse(text = "结束", providerId = "s", modelId = "s"),
            )))),
            tools = ToolRegistry(listOf(
                tool("list_courier"),
                tool("create_reminder", risk = Risk.WRITE_LOCAL, op = "reminder"),
            )),
            store = store,
            policy = PolicyEngine(),
            planner = PlanSolver(ModelRouter(providers = listOf(ScriptedProvider(listOf(
                    ModelResponse(text = """{"steps":[{"title":"查快递","dependsOn":[]}]}""",
                        providerId = "s", modelId = "s"),
                ModelResponse(text = "done", providerId = "s", modelId = "s"),
            )))), clock = { 1_000L }),
        )
        val planned = loop.startWithPlanning("帮我把行程整理好并做好提醒", sessionId = "s1") as AgentLoop.StartOutcome.Planned
        val outcome = loop.confirmPlan(planned.task.id)
        // create_reminder 不在计划步骤里（步骤无 toolHint）→ UNPLANNED，但策略仍要求审批
        assertTrue("计划外高风险调用仍要审批", outcome is RunOutcome.Suspended)
    }
}
