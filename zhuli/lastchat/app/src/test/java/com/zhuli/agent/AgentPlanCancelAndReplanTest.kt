package com.zhuli.agent

import com.zhuli.bridge.ZhuliAgentChat
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批次3 二轮：协程取消、规划取消冒泡与重新规划身份保留。
 */
class AgentPlanCancelAndReplanTest {

    /** 抛 CancellationException 的后端（模拟协程被取消）。 */
    private class CancellingProvider : ModelProvider {
        override val capabilities = ModelCapabilities(
            providerId = "cancel", modelId = "cancel", kind = ProviderKind.CLOUD, tier = 2,
        )

        override suspend fun complete(request: ModelRequest): ModelResponse {
            throw CancellationException("规划协程被取消")
        }
    }

    private fun loop(store: InMemoryAgentStore, reply: String? = null): AgentLoop {
        val router = if (reply == null) ModelRouter(providers = emptyList())
        else ModelRouter(providers = listOf(SimpleStub(reply)))
        return AgentLoop(
            router = router,
            tools = ToolRegistry(emptyList()),
            store = store,
            policy = PolicyEngine(),
            planner = PlanSolver(router, clock = { 1_000L }),
        )
    }

    private class SimpleStub(private val reply: String) : ModelProvider {
        override val capabilities = ModelCapabilities(
            providerId = "stub", modelId = "stub", kind = ProviderKind.CLOUD, tier = 2,
        )
        override suspend fun complete(request: ModelRequest): ModelResponse =
            ModelResponse(text = reply, providerId = "stub", modelId = "stub")
    }

    @Test fun `规划协程被取消时 CancellationException 冒泡而不是降级`() = runBlocking {
        val store = InMemoryAgentStore()
        val router = ModelRouter(providers = listOf(CancellingProvider()))
        val solver = PlanSolver(router, clock = { 1_000L })

        var threw = false
        try {
            solver.solve(PlanSolver.Input(goal = "整理行程"), toolNames = setOf())
        } catch (e: CancellationException) {
            threw = true
        }
        assertTrue("CancellationException 必须冒泡（不能当规划失败降级）", threw)
    }

    @Test fun `规划被取消后不创建计划`() = runBlocking {
        val store = InMemoryAgentStore()
        val router = ModelRouter(providers = listOf(CancellingProvider()))
        val loop = AgentLoop(
            router = router, tools = ToolRegistry(emptyList()), store = store,
            policy = PolicyEngine(),
            planner = PlanSolver(router, clock = { 1_000L }),
        )

        var cancelled = false
        try {
            loop.startWithPlanning("整理行程", sessionId = "s1")
        } catch (e: CancellationException) {
            cancelled = true
        }
        assertTrue("取消必须冒泡到调用方", cancelled)
        // 任务不应留下"看似在处理"的状态
        val task = store.recent().firstOrNull()
        if (task != null) {
            assertTrue("取消后任务必须是终态", task.status.terminal)
        }
    }

    @Test fun `重新规划时改名的已完成步骤保留 DONE`() = runBlocking {
        val store = InMemoryAgentStore()
        // 第一版计划：查天气（DONE）→ 订票
        val loop = loop(store, reply = """{"steps":[
            {"title":"查天气","dependsOn":[],"toolHint":"list_weather"},
            {"title":"订票","dependsOn":["查天气"],"toolHint":"book_flight"}]}""")
        val planned = loop.startWithPlanning("整理行程", sessionId = "s1") as AgentLoop.StartOutcome.Planned
        val plan = store.getPlan(planned.task.id)!!
        // 人为把"查天气"标完成
        val doneSteps = plan.steps.toMutableList()
        doneSteps[0] = doneSteps[0].copy(status = PlanStepStatus.DONE, result = "晴")
        store.setPlan(planned.task.id, plan.copy(steps = doneSteps))

        // 第二版：标题改成"查一下天气"，但同一工具 —— 应保留 DONE
        val loop2 = loop(store, reply = """{"steps":[
            {"title":"查一下天气","dependsOn":[],"toolHint":"list_weather"},
            {"title":"订机票","dependsOn":["查一下天气"],"toolHint":"book_flight"}]}""")
        val replanned = loop2.replan(planned.task.id, "整理行程并订机票")

        assertNotNull(replanned)
        val first = replanned!!.steps.first()
        assertEquals("改名但同工具的已完成步骤必须保留 DONE", PlanStepStatus.DONE, first.status)
        assertEquals("结果摘要必须保留", "晴", first.result)
        val second = replanned.steps[1]
        assertEquals("新步骤应为 PENDING", PlanStepStatus.PENDING, second.status)
    }

    @Test fun `重新规划无法匹配旧步骤时保守不继承 DONE`() = runBlocking {
        val store = InMemoryAgentStore()
        val loop = loop(store, reply = """{"steps":[
            {"title":"查天气","toolHint":"list_weather"}]}""")
        val planned = loop.startWithPlanning("整理行程", sessionId = "s1") as AgentLoop.StartOutcome.Planned
        val plan = store.getPlan(planned.task.id)!!
        store.setPlan(
            planned.task.id,
            plan.copy(steps = plan.steps.map { it.copy(status = PlanStepStatus.DONE, result = "晴") }),
        )

        // 第二版：完全不同的操作（工具都不同）
        val loop2 = loop(store, reply = """{"steps":[
            {"title":"买机票","toolHint":"book_flight"}]}""")
        val replanned = loop2.replan(planned.task.id, "换个目标")
        assertNotNull(replanned)
        assertEquals(
            "无法匹配旧步骤绝不继承 DONE（可能有外部副作用）",
            PlanStepStatus.PENDING,
            replanned!!.steps[0].status,
        )
    }

    @Test fun `重新规划失败时旧计划完整保留`() = runBlocking {
        val store = InMemoryAgentStore()
        val loop = loop(store, reply = """{"steps":[{"title":"查快递","toolHint":"list_courier"}]}""")
        val planned = loop.startWithPlanning("整理行程", sessionId = "s1") as AgentLoop.StartOutcome.Planned
        val before = store.getPlan(planned.task.id)!!

        val noPlanner = loop(store, reply = null)
        assertNull(noPlanner.replan(planned.task.id, "换个目标"))
        assertEquals("旧计划不能被破坏", before, store.getPlan(planned.task.id))
    }

    @Test fun `WAITING_INFO 下新任务消息不当作补充信息`() {
        assertTrue("强动作开头的新任务", ZhuliAgentChat.looksLikeNewTask("帮我订一张周五的机票"))
        assertFalse("短回答不是新任务", ZhuliAgentChat.looksLikeNewTask("北京"))
        assertFalse("普通补充信息", ZhuliAgentChat.looksLikeNewTask("三天，在朝阳区"))
    }
}
