package com.zhuli.agent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
        override val capabilities = ModelCapabilities(
            providerId = "script", modelId = "script", kind = ProviderKind.CLOUD, tier = 2,
        )
        private var idx = 0
        override suspend fun complete(request: ModelRequest): ModelResponse {
            val r = script.getOrNull(idx) ?: ModelResponse(text = "完成", providerId = "s", modelId = "s")
            idx++
            return r
        }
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
            planner = PlanSolver(ModelRouter(providers = listOf(ScriptedProvider(listOf(
                ModelResponse(text = """{"steps":[
                    {"title":"查天气","dependsOn":[],"toolHint":"list_weather"},
                    {"title":"建提醒","dependsOn":["查天气"],"toolHint":"create_reminder"}]}""",
                    providerId = "s", modelId = "s"),
                ModelResponse(text = "完成", providerId = "s", modelId = "s"),
            ))), clock = { 1_000L }),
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
        val planned = loop.startWithPlanning("整理行程", sessionId = "s1") as AgentLoop.StartOutcome.Planned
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
            ))), clock = { 1_000L }),
        )
        val planned = failingLoop.startWithPlanning("整理行程", sessionId = "s1") as AgentLoop.StartOutcome.Planned
        val outcome = failingLoop.confirmPlan(planned.task.id)
        assertTrue(outcome is RunOutcome.Completed)

        val plan = store.getPlan(planned.task.id)!!
        assertEquals("第一步 FAILED", PlanStepStatus.FAILED, plan.steps[0].status)
        assertEquals("下游 BLOCKED", PlanStepStatus.BLOCKED, plan.steps[1].status)
    }

    @Test fun `审批被拒时不执行且步骤不标 DONE`() = runBlocking {
        val store = InMemoryAgentStore()
        var executed = 0
        val loop = AgentLoop(
            router = ModelRouter(providers = listOf(ScriptedProvider(listOf(
                ModelResponse(text = """{"steps":[
                    {"title":"查天气","dependsOn":[],"toolHint":"list_weather"},
                    {"title":"建提醒","dependsOn":["查天气"],"toolHint":"create_reminder"}]}""",
                    providerId = "s", modelId = "s"),
                modelCalls(call("c1", "list_weather")),
                modelCalls(call("c2", "create_reminder")),
                ModelResponse(text = "结束", providerId = "s", modelId = "s"),
            )))),
            tools = ToolRegistry(listOf(
                tool("list_weather"),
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
                ))), clock = { 1_000L }),
        )
        val planned = loop.startWithPlanning("整理行程", sessionId = "s1") as AgentLoop.StartOutcome.Planned
        val outcome = loop.confirmPlan(planned.task.id)
        assertTrue("第二步需要审批", outcome is RunOutcome.Suspended)
        assertEquals("审批前第一步已执行一次", 1, executed)

        // 拒绝：工具不得执行
        loop.approve(planned.task.id, allow = false)
        assertEquals("拒绝后工具不得执行", 1, executed)

        val plan = store.getPlan(planned.task.id)!!
        assertEquals("第一步 DONE", PlanStepStatus.DONE, plan.steps[0].status)
        // 被拒步骤绝不能是 DONE（也没执行）
        assertFalse("被拒步骤不能标 DONE", plan.steps[1].status == PlanStepStatus.DONE)
        assertTrue("被拒步骤应是未执行态",
            plan.steps[1].status == PlanStepStatus.RUNNING ||
                plan.steps[1].status == PlanStepStatus.READY ||
                plan.steps[1].status == PlanStepStatus.PENDING)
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
            ))), clock = { 1_000L }),
        )
        val planned = loop.startWithPlanning("整理行程", sessionId = "s1") as AgentLoop.StartOutcome.Planned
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
            ))), clock = { 1_000L }),
        )
        val planned = loop.startWithPlanning("整理行程", sessionId = "s1") as AgentLoop.StartOutcome.Planned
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
        val a = loop.startWithPlanning("整理行程A", sessionId = "session-A") as AgentLoop.StartOutcome.Planned
        val b = loop.startWithPlanning("整理行程B", sessionId = "session-B") as AgentLoop.StartOutcome.Planned
        assertNotNull(a.plan)
        assertNotNull(b.plan)
        assertFalse("不同会话的计划互不干扰", a.plan!!.steps.contentEquals(b.plan!!.steps))
        assertEquals("各自目标独立", "整理行程A", store.getPlan(a.task.id)!!.goal)
        assertEquals("各自目标独立", "整理行程B", store.getPlan(b.task.id)!!.goal)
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
            ))), clock = { 1_000L }),
        )
        val planned = loop.startWithPlanning("整理行程", sessionId = "s1") as AgentLoop.StartOutcome.Planned
        val outcome = loop.confirmPlan(planned.task.id)
        // create_reminder 不在计划步骤里（步骤无 toolHint）→ UNPLANNED，但策略仍要求审批
        assertTrue("计划外高风险调用仍要审批", outcome is RunOutcome.Suspended)
    }
}
