package com.zhuli.agent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批次3：计划合理性检查（循环依赖 / 未知工具 / 高风险 / 保留已完成）。
 */
class PlanSolverTest {

    /** 返回固定 JSON 的假模型。 */
    private class StubProvider(
        private val reply: String,
        override val capabilities: ModelCapabilities = ModelCapabilities(
            providerId = "stub", modelId = "stub", kind = ProviderKind.CLOUD, tier = 2,
        ),
    ) : ModelProvider {
        override suspend fun complete(request: ModelRequest): ModelResponse =
            ModelResponse(text = reply, providerId = "stub", modelId = "stub")
    }

    private fun routerFor(reply: String) =
        ModelRouter(providers = listOf(StubProvider(reply)))

    private fun planJson(steps: String) =
        """{"steps":[$steps]}"""

    private fun step(
        title: String,
        dependsOn: String = "",
        toolHint: String = "",
    ): String {
        val deps = if (dependsOn.isBlank()) "[]" else """["$dependsOn"]"""
        return """{"title":"$title","dependsOn":$deps,"toolHint":"$toolHint"}"""
    }

    @Test fun `合法计划被接受且状态为 DRAFT`() = runBlocking {
        val solver = PlanSolver(routerFor(planJson(step("查快递"))))
        val plan = solver.solve(
            PlanSolver.Input(goal = "查快递"),
            toolNames = setOf("list_courier"),
        )
        assertNotNull(plan)
        assertEquals(PlanStatus.DRAFT, plan!!.status)
        assertEquals(1, plan.steps.size)
        assertEquals("查快递", plan.steps[0].title)
        assertFalse(plan.steps[0].needsApproval)
    }

    @Test fun `循环依赖被拒绝`() = runBlocking {
        // A 依赖 B，B 依赖 A —— 校验应整体拒绝（不返回半成品）
        val json = planJson(
            step("A", dependsOn = "B") + "," + step("B", dependsOn = "A"),
        )
        val solver = PlanSolver(routerFor(json))
        val plan = solver.solve(PlanSolver.Input(goal = "x"), toolNames = setOf())
        assertNull("循环依赖必须拒绝", plan)
    }

    @Test fun `悬空依赖被拒绝`() = runBlocking {
        val json = planJson(step("A", dependsOn = "不存在的步骤"))
        val solver = PlanSolver(routerFor(json))
        assertNull("悬空依赖必须拒绝", solver.solve(PlanSolver.Input(goal = "x"), toolNames = setOf()))
    }

    @Test fun `重复步骤名被拒绝`() = runBlocking {
        val json = planJson(step("A") + "," + step("A"))
        val solver = PlanSolver(routerFor(json))
        assertNull("重名必须拒绝", solver.solve(PlanSolver.Input(goal = "x"), toolNames = setOf()))
    }

    @Test fun `未知工具保守要求确认`() = runBlocking {
        val json = planJson(step("发邮件", toolHint = "send_email"))
        val solver = PlanSolver(routerFor(json))
        val plan = solver.solve(PlanSolver.Input(goal = "x"), toolNames = setOf("list_courier"))
        assertNotNull(plan)
        assertTrue("未知工具必须 needsApproval", plan!!.steps[0].needsApproval)
    }

    @Test fun `高风险写工具强制确认`() = runBlocking {
        val json = planJson(step("建提醒", toolHint = "create_reminder"))
        val solver = PlanSolver(routerFor(json))
        val plan = solver.solve(
            PlanSolver.Input(goal = "x"),
            toolNames = setOf("create_reminder"),
        )
        assertTrue("高风险工具必须 needsApproval", plan!!.steps[0].needsApproval)
    }

    @Test fun `纯查询工具不需要确认`() = runBlocking {
        val json = planJson(step("查快递", toolHint = "list_courier"))
        val solver = PlanSolver(routerFor(json))
        val plan = solver.solve(
            PlanSolver.Input(goal = "x"),
            toolNames = setOf("list_courier"),
        )
        assertFalse("纯查询不应强制确认", plan!!.steps[0].needsApproval)
    }

    @Test fun `重新规划保留已完成步骤`() = runBlocking {
        val json = planJson(step("查快递", toolHint = "list_courier") + "," + step("建提醒", toolHint = "create_reminder"))
        val solver = PlanSolver(routerFor(json))
        val oldSteps = listOf(
            PlanStep(id = "查快递", title = "查快递", toolHint = "list_courier",
                status = PlanStepStatus.DONE),
        )
        val plan = solver.solve(
            PlanSolver.Input(goal = "x", oldSteps = oldSteps),
            toolNames = setOf("list_courier", "create_reminder"),
        )
        assertNotNull(plan)
        val done = plan!!.steps.first { it.title == "查快递" }
        assertEquals(PlanStepStatus.DONE, done.status)
        val todo = plan.steps.first { it.title == "建提醒" }
        assertEquals(PlanStepStatus.PENDING, todo.status)
    }

    @Test fun `模型输出带前后废话也能解析`() = runBlocking {
        val reply = "好的，我计划如下：\n" +
            planJson(step("查快递")) + "\n\n就这么办。"
        val solver = PlanSolver(routerFor(reply))
        val plan = solver.solve(PlanSolver.Input(goal = "x"), toolNames = setOf("list_courier"))
        assertNotNull(plan)
        assertEquals(1, plan!!.steps.size)
    }

    @Test fun `模型不可用时返回 null（降级直接执行）`() = runBlocking {
        val solver = PlanSolver(ModelRouter(providers = emptyList()))
        val plan = solver.solve(PlanSolver.Input(goal = "x"), toolNames = setOf())
        assertNull("无可用后端必须返回 null", plan)
    }

    /**
     * 批次4 实测回归：真实模型会把 toolHint 写成 `工具名(参数)`。
     * 必须规整成注册表里的工具名，否则 PlanGate 精确匹配失配 → 调用变"计划外"，
     * 步骤永远标不上 DONE，收尾时又被报成"未执行"。
     */
    @Test fun `模型写的 工具名加参数 形式会被规整`() = runBlocking {
        val json = planJson(
            step("查", toolHint = "test_read(query=hello)") + "," +
                step("写", dependsOn = "查", toolHint = "test_note(text=done)"),
        )
        val solver = PlanSolver(routerFor(json))
        val plan = solver.solve(PlanSolver.Input(goal = "x"), toolNames = setOf("test_read", "test_note"))
        assertNotNull(plan)
        assertEquals("test_read", plan!!.steps[0].toolHint)
        assertEquals("test_note", plan.steps[1].toolHint)
        assertFalse("已知只读工具不该被强制审批", plan.steps[0].needsApproval)
    }

    @Test fun `未知工具保持原样并强制审批`() = runBlocking {
        val json = planJson(step("猜", toolHint = """ghost_tool(x=1)"""))
        val solver = PlanSolver(routerFor(json))
        val plan = solver.solve(PlanSolver.Input(goal = "x"), toolNames = setOf("test_read"))
        assertNotNull(plan)
        assertEquals("""ghost_tool(x=1)""", plan!!.steps[0].toolHint)
        assertTrue("未知工具必须要求审批", plan.steps[0].needsApproval)
    }

    @Test fun `超过步骤上限被截断`() = runBlocking {
        val many = (1..12).joinToString(",") { step("步骤$it") }
        val solver = PlanSolver(routerFor(planJson(many)))
        val plan = solver.solve(PlanSolver.Input(goal = "x"), toolNames = setOf())
        assertNotNull(plan)
        assertTrue("应截断到 8 步", plan!!.steps.size <= 8)
    }

}
