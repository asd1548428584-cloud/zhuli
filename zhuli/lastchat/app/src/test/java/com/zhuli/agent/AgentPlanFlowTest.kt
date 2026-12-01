package com.zhuli.agent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批次3 修复：规划入口闭环（不卡死、确认、拒绝、补充信息）。
 *
 * 用 InMemoryAgentStore + 假模型后端，不碰数据库。
 */
class AgentPlanFlowTest {

    /** 固定返回 JSON 的后端。 */
    private class StubProvider(private val reply: String) : ModelProvider {
        override val capabilities = ModelCapabilities(
            providerId = "stub", modelId = "stub", kind = ProviderKind.CLOUD, tier = 2,
        )

        override suspend fun complete(request: ModelRequest): ModelResponse =
            ModelResponse(text = reply, providerId = "stub", modelId = "stub")
    }

    private fun stepJson(title: String, tool: String = "") =
        """{"title":"$title","dependsOn":[],"toolHint":"$tool"}"""

    private fun planReply(vararg steps: String): String =
        """{"steps":[${steps.joinToString(",")}]}"""

    private fun loop(
        store: InMemoryAgentStore,
        reply: String? = null,
    ): AgentLoop {
        // reply == null → 没有可用后端（模拟模型不可用）
        val router = if (reply == null) ModelRouter(providers = emptyList())
        else ModelRouter(providers = listOf(StubProvider(reply)))
        return AgentLoop(
            router = router,
            tools = ToolRegistry(emptyList()),
            store = store,
            policy = PolicyEngine(),
            planner = PlanSolver(router, clock = { 1_000L }),
        )
    }

    // ---------------------------------------------------------------- P1：不卡死

    @Test
    fun `规划失败时任务不会停在 PENDING（直接降级执行）`() = runBlocking {
        val store = InMemoryAgentStore()
        val loop = loop(store, reply = null)   // 规划器不可用

        val outcome = loop.startWithPlanning("帮我把下周的旅行计划整理好并做好提醒", sessionId = "s1")

        assertTrue("应走执行路径而不是返回计划", outcome is AgentLoop.StartOutcome.Ran)
        val ran = outcome as AgentLoop.StartOutcome.Ran
        assertFalse("绝不能是 AlreadyActive（那就是卡死的老 bug）", ran.outcome is RunOutcome.AlreadyActive)

        val task = store.recent().first()
        assertNotEquals("任务不能停在 PENDING", TaskStatus.PENDING, task.status)
        assertTrue("任务应进入终态或可恢复态（实际 ${task.status}）",
            task.status.terminal || task.status == TaskStatus.PAUSED)
    }

    @Test
    fun `规划失败不会丢用户目标`() = runBlocking {
        val store = InMemoryAgentStore()
        val loop = loop(store, reply = null)
        loop.startWithPlanning("帮我把周五晚上的票订好并安排好", sessionId = "s1")
        val task = store.recent().first()
        assertEquals("目标必须原样保留", "帮我把周五晚上的票订好并安排好", task.goal)
    }

    @Test
    fun `wantPlan=false 时不进入规划直接执行`() = runBlocking {
        val store = InMemoryAgentStore()
        val loop = loop(store, reply = null)
        val outcome = loop.startWithPlanning("查一下快递", sessionId = "s1", wantPlan = false)
        assertTrue(outcome is AgentLoop.StartOutcome.Ran)
        assertTrue("不应生成计划", store.getPlan(store.recent().first().id) == null)
    }

    @Test
    fun `同会话同目标重复请求仍走去重`() = runBlocking {
        val store = InMemoryAgentStore()
        val loop = loop(store, reply = planReply(stepJson("查快递", "list_courier")))
        val first = loop.startWithPlanning("帮我把行程整理好并做好提醒", sessionId = "s1")
        assertTrue(first is AgentLoop.StartOutcome.Planned)
        val second = loop.startWithPlanning("帮我把行程整理好并做好提醒", sessionId = "s1")
        assertTrue("第二次应被去重", second is AgentLoop.StartOutcome.Ran)
        assertTrue((second as AgentLoop.StartOutcome.Ran).outcome is RunOutcome.AlreadyActive)
    }

    // ---------------------------------------------------------------- 确认 / 拒绝

    @Test
    fun `生成计划后状态为 DRAFT 且未执行任何工具`() = runBlocking {
        val store = InMemoryAgentStore()
        val loop = loop(store, reply = planReply(stepJson("查快递", "list_courier")))
        val outcome = loop.startWithPlanning("整理行程并安排提醒", sessionId = "s1")
        assertTrue(outcome is AgentLoop.StartOutcome.Planned)
        val task = (outcome as AgentLoop.StartOutcome.Planned).task
        assertEquals(PlanStatus.DRAFT, store.getPlan(task.id)!!.status)
        assertEquals("确认前不该开始执行", TaskStatus.PENDING, store.get(task.id)!!.status)
    }

    @Test
    fun `拒绝计划后计划进入 REJECTED 且任务取消`() = runBlocking {
        val store = InMemoryAgentStore()
        val loop = loop(store, reply = planReply(stepJson("建提醒", "create_reminder")))
        val planned = loop.startWithPlanning("帮我把提醒建好并整理好行程", sessionId = "s1") as AgentLoop.StartOutcome.Planned

        val after = loop.rejectPlan(planned.task.id, "用户拒绝")

        assertEquals(PlanStatus.REJECTED, store.getPlan(planned.task.id)!!.status)
        assertEquals(TaskStatus.CANCELLED, store.get(planned.task.id)!!.status)
        assertNotNull(after)
        // 拒绝的计划不能再被确认执行
        val again = loop.confirmPlan(planned.task.id)
        assertTrue("拒绝的计划不能再执行", again is RunOutcome.Cancelled)
    }

    @Test
    fun `重复确认计划不会重复执行`() = runBlocking {
        val store = InMemoryAgentStore()
        val loop = loop(store, reply = planReply(stepJson("查快递", "list_courier")))
        val planned = loop.startWithPlanning("帮我把行程整理好并做好提醒", sessionId = "s1") as AgentLoop.StartOutcome.Planned
        store.setPlan(planned.task.id, store.getPlan(planned.task.id)!!.copy(status = PlanStatus.ACTIVE))
        val second = loop.confirmPlan(planned.task.id)
        assertTrue("已在跑必须返回 AlreadyActive", second is RunOutcome.AlreadyActive)
    }

    // ---------------------------------------------------------------- 补充信息

    @Test
    fun `有开放问题时计划进入 WAITING_INFO 且不执行`() = runBlocking {
        val store = InMemoryAgentStore()
        val reply = """{"steps":[{"title":"订票","dependsOn":[],"toolHint":"book_flight"}],
            "openQuestions":["你要去哪？"]}"""
        val loop = loop(store, reply = reply)
        val outcome = loop.startWithPlanning("帮我订周五的票并整理好行程", sessionId = "s1")

        assertTrue("应返回待补充信息", outcome is AgentLoop.StartOutcome.NeedsInfo)
        val task = (outcome as AgentLoop.StartOutcome.NeedsInfo).task
        assertEquals(PlanStatus.WAITING_INFO, store.getPlan(task.id)!!.status)
        assertEquals("回答前不能开始执行", TaskStatus.PENDING, store.get(task.id)!!.status)
    }

    @Test
    fun `信息未补全时确认计划被拒绝`() = runBlocking {
        val store = InMemoryAgentStore()
        val reply = """{"steps":[{"title":"订票","dependsOn":[]}],"openQuestions":["去哪？"]}"""
        val loop = loop(store, reply = reply)
        val task = (loop.startWithPlanning("帮我订周五的票并整理好行程", sessionId = "s1") as AgentLoop.StartOutcome.NeedsInfo).task

        val outcome = loop.confirmPlan(task.id)
        assertTrue("必须有信息才能执行", outcome is RunOutcome.Failed)
        assertTrue((outcome as RunOutcome.Failed).error.contains("补充"))
        assertEquals("计划状态不该变", PlanStatus.WAITING_INFO, store.getPlan(task.id)!!.status)
    }

    @Test
    fun `用户回答后计划重新生成并可确认`() = runBlocking {
        val store = InMemoryAgentStore()
        val withQ = """{"steps":[{"title":"订票","dependsOn":[]}],"openQuestions":["去哪？"]}"""
        val loop = loop(store, reply = withQ)
        val task = (loop.startWithPlanning("帮我订周五的票并整理好行程", sessionId = "s1") as AgentLoop.StartOutcome.NeedsInfo).task

        // 换一个不再提问的后端（模拟"结合回答重新生成"）
        val loop2 = loop(store, reply = planReply(stepJson("订票", "book_flight")))
        val updated = loop2.answerQuestions(task.id, "去北京")

        assertNotNull("应生成新计划", updated)
        assertEquals("信息齐了应回到 DRAFT 等确认", PlanStatus.DRAFT, updated!!.status)
        assertTrue("问题应已清空", updated.openQuestions.isEmpty())
        assertEquals("目标不该被回答污染", "帮我订周五的票并整理好行程", store.get(task.id)!!.goal)
    }

    // ---------------------------------------------------------------- 重新规划

    @Test
    fun `重新规划保留已完成步骤`() = runBlocking {
        val store = InMemoryAgentStore()
        val loop = loop(store, reply = planReply(stepJson("查快递", "list_courier"), stepJson("建提醒", "create_reminder")))
        val planned = loop.startWithPlanning("帮我把行程整理好并做好提醒", sessionId = "s1") as AgentLoop.StartOutcome.Planned
        // 人为把第一步标完成
        val p = store.getPlan(planned.task.id)!!
        val doneSteps = p.steps.toMutableList()
        doneSteps[0] = doneSteps[0].copy(status = PlanStepStatus.DONE)
        store.setPlan(planned.task.id, p.copy(steps = doneSteps))

        val replanned = loop.replan(planned.task.id, "整理行程，但提醒放到晚上")

        assertNotNull(replanned)
        val first = replanned!!.steps.first()
        assertEquals("已完成的步骤必须保留 DONE", PlanStepStatus.DONE, first.status)
    }

    @Test
    fun `重新规划失败时保留旧计划`() = runBlocking {
        val store = InMemoryAgentStore()
        val loop = loop(store, reply = planReply(stepJson("查快递", "list_courier")))
        val planned = loop.startWithPlanning("帮我把行程整理好并做好提醒", sessionId = "s1") as AgentLoop.StartOutcome.Planned
        val before = store.getPlan(planned.task.id)!!

        val noPlanner = loop(store, reply = null)
        assertNull("规划器不可用应返回 null", noPlanner.replan(planned.task.id, "换个目标"))
        assertEquals("旧计划不能被破坏", before, store.getPlan(planned.task.id))
    }

    @Test
    fun `计划调整有次数上限不会无限重试`() = runBlocking {
        val store = InMemoryAgentStore()
        val loop = loop(store, reply = planReply(stepJson("查快递", "list_courier")))
        val planned = loop.startWithPlanning("帮我把行程整理好并做好提醒", sessionId = "s1") as AgentLoop.StartOutcome.Planned
        val p = store.getPlan(planned.task.id)!!
        store.setPlan(planned.task.id, p.copy(adjustCount = AgentLoop.MAX_PLAN_ADJUST))
        assertNull("达到上限后不再自动调整", loop.adjustPlan(planned.task.id))
    }
}
