package com.zhuli.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批次3 二轮：工具调用 ↔ 计划步骤的**准确关联**（不再把无关调用记到第一个 READY 步骤）。
 */
class PlanCallMappingTest {

    private fun step(
        id: String,
        deps: List<String> = emptyList(),
        tool: String = "",
        status: PlanStepStatus = PlanStepStatus.PENDING,
        result: String = "",
    ) = PlanStep(
        id = id, title = id, dependsOn = deps, toolHint = tool, status = status, result = result,
    )

    private fun plan(vararg steps: PlanStep) = AgentPlan(goal = "g", steps = steps.toList())

    private fun call(id: String, name: String) = ToolCall(id, name, "{}")

    @Test fun `精确命中 toolHint 的调用关联到该步骤`() {
        val p = plan(step("查天气", tool = "list_weather"), step("订票", deps = listOf("查天气"), tool = "book_flight"))
        val m = PlanGate.callMapping(p, listOf(call("c1", "list_weather")))
        assertEquals(PlanGate.CallBelonging.MATCHED, m.getValue("c1").belonging)
        assertEquals("查天气", m.getValue("c1").stepId)
    }

    @Test fun `找不到匹配的调用是 UNPLANNED 而不是记到第一个 READY`() {
        val p = plan(
            step("查天气", tool = "list_weather", status = PlanStepStatus.READY),
            step("订票", tool = "book_flight", status = PlanStepStatus.READY),
        )
        // 调用的是完全无关的工具
        val m = PlanGate.callMapping(p, listOf(call("c1", "list_courier")))
        assertEquals(PlanGate.CallBelonging.UNPLANNED, m.getValue("c1").belonging)
        assertNull("不能关联到任何步骤", m.getValue("c1").stepId)
    }

    @Test fun `两个 READY 步骤各自独立关联`() {
        val p = plan(
            step("查天气", tool = "list_weather", status = PlanStepStatus.READY),
            step("查快递", tool = "list_courier", status = PlanStepStatus.READY),
        )
        val m = PlanGate.callMapping(p, listOf(call("c1", "list_weather"), call("c2", "list_courier")))
        assertEquals("查天气", m.getValue("c1").stepId)
        assertEquals("查快递", m.getValue("c2").stepId)
        assertEquals(PlanGate.CallBelonging.MATCHED, m.getValue("c1").belonging)
        assertEquals(PlanGate.CallBelonging.MATCHED, m.getValue("c2").belonging)
    }

    @Test fun `依赖未满足的调用被关联到 FORBIDDEN`() {
        val p = plan(step("查天气", tool = "list_weather"), step("订票", deps = listOf("查天气"), tool = "book_flight"))
        val m = PlanGate.callMapping(p, listOf(call("c1", "book_flight")))
        assertEquals(PlanGate.CallBelonging.FORBIDDEN, m.getValue("c1").belonging)
        assertTrue("原因应说明前置未完成", m.getValue("c1").reason().contains("前置"))
    }

    @Test fun `已完成步骤的调用被 FORBIDDEN（不重复执行）`() {
        val p = plan(step("建提醒", tool = "create_reminder", status = PlanStepStatus.DONE))
        val m = PlanGate.callMapping(p, listOf(call("c1", "create_reminder")))
        assertEquals(PlanGate.CallBelonging.FORBIDDEN, m.getValue("c1").belonging)
        assertTrue(m.getValue("c1").reason().contains("已经完成"))
    }

    @Test fun `currentStep 找不到调用匹配时返回 null（不推进）`() {
        val p = plan(
            step("查天气", tool = "list_weather", status = PlanStepStatus.READY),
            step("订票", tool = "book_flight", status = PlanStepStatus.READY),
        )
        // 调用与两个步骤的 toolHint 都不匹配
        assertNull(PlanGate.currentStep(p, listOf(call("c1", "list_courier"))))
    }

    @Test fun `currentStep 精确匹配时返回对应步骤`() {
        val p = plan(
            step("查天气", tool = "list_weather", status = PlanStepStatus.READY),
            step("订票", tool = "book_flight", status = PlanStepStatus.READY),
        )
        assertEquals("订票", PlanGate.currentStep(p, listOf(call("c1", "book_flight")))?.id)
    }

    @Test fun `syncStepFromResult 工具成功且命中 RUNNING 步骤才标 DONE`() {
        val p = plan(step("查天气", tool = "list_weather", status = PlanStepStatus.RUNNING))
        val done = PlanGate.syncStepFromResult(p, call("c1", "list_weather"), ToolResult.ok("晴"), 1_000L)
        assertEquals(PlanStepStatus.DONE, done.steps[0].status)
        assertEquals("晴", done.steps[0].result)
    }

    @Test fun `syncStepFromResult 结果未知标 FAILED 不标 DONE`() {
        val p = plan(step("查天气", tool = "list_weather", status = PlanStepStatus.RUNNING))
        val same = PlanGate.syncStepFromResult(p, call("c1", "list_weather"), ToolResult.fail("结果未知"), 1_000L)
        // ok=false → FAILED（不是 DONE）
        assertEquals(PlanStepStatus.FAILED, same.steps[0].status)
    }

    @Test fun `syncStepFromResult 工具名不匹配任何 RUNNING 步骤时不动状态`() {
        val p = plan(step("查天气", tool = "list_weather", status = PlanStepStatus.RUNNING))
        val same = PlanGate.syncStepFromResult(p, call("c1", "list_courier"), ToolResult.ok("x"), 1_000L)
        assertEquals(PlanStepStatus.RUNNING, same.steps[0].status)
    }

    @Test fun `syncStepFromResult 失败标 FAILED 并级联阻断下游`() {
        val p = plan(
            step("查天气", tool = "list_weather", status = PlanStepStatus.RUNNING),
            step("订票", deps = listOf("查天气"), tool = "book_flight"),
        )
        val failed = PlanGate.syncStepFromResult(p, call("c1", "list_weather"), ToolResult.fail("网络错误"), 1_000L)
        assertEquals(PlanStepStatus.FAILED, failed.steps[0].status)
        assertEquals("下游应阻断", PlanStepStatus.BLOCKED, failed.steps[1].status)
    }

    // ---------------------------------------------------------------- 重新规划身份

    @Test fun `改名后的已完成步骤仍被识别并保留 DONE`() {
        val oldSteps = listOf(
            step("查天气", tool = "list_weather", status = PlanStepStatus.DONE, result = "晴"),
        )
        val newSteps = listOf(
            PlanStep(id = "查天气", title = "查一下天气", toolHint = "list_weather", status = PlanStepStatus.PENDING),
        )
        val matched = PlanGate.matchSteps(oldSteps, newSteps)
        assertEquals(1, matched.size)
        assertTrue(matched.containsKey("查天气"))
        assertEquals(PlanStepStatus.DONE, matched.getValue("查天气").status)
        assertEquals("晴", matched.getValue("查天气").result)
    }

    @Test fun `工具不同则不继承 DONE（保守）`() {
        val oldSteps = listOf(step("查天气", tool = "list_weather", status = PlanStepStatus.DONE))
        val newSteps = listOf(PlanStep(id = "查天气", title = "查天气", toolHint = "list_courier"))
        assertTrue("工具不同绝不能继承 DONE", PlanGate.matchSteps(oldSteps, newSteps).isEmpty())
    }

    // ---------------------------------------------------------------- 四轮：映射一对一

    @Test fun `一个旧 DONE 步骤面对两个相似新步骤两者均不继承`() {
        val oldSteps = listOf(
            step("查快递", tool = "list_courier", status = PlanStepStatus.DONE, result = "8899"),
        )
        val newSteps = listOf(
            PlanStep(id = "n1", title = "查快递", toolHint = "list_courier"),
            PlanStep(id = "n2", title = "查一下快递", toolHint = "list_courier"),
        )
        val matched = PlanGate.matchSteps(oldSteps, newSteps)
        assertEquals("双方都有歧义 → 均不继承", 0, matched.size)
    }

    @Test fun `两个旧 DONE 步骤面对一个新步骤不继承`() {
        val oldSteps = listOf(
            step("查快递", tool = "list_courier", status = PlanStepStatus.DONE),
            step("查一下快递", tool = "list_courier", status = PlanStepStatus.DONE),
        )
        val newSteps = listOf(
            PlanStep(id = "n1", title = "查快递", toolHint = "list_courier"),
        )
        assertTrue("新步骤有两个旧候选 → 歧义不继承", PlanGate.matchSteps(oldSteps, newSteps).isEmpty())
    }

    @Test fun `两个旧 DONE 步骤面对两个新步骤正常一对一`() {
        val oldSteps = listOf(
            step("查快递", tool = "list_courier", status = PlanStepStatus.DONE),
            step("建提醒", tool = "create_reminder", status = PlanStepStatus.DONE),
        )
        val newSteps = listOf(
            PlanStep(id = "n1", title = "查快递", toolHint = "list_courier"),
            PlanStep(id = "n2", title = "建提醒", toolHint = "create_reminder"),
        )
        val matched = PlanGate.matchSteps(oldSteps, newSteps)
        assertEquals(2, matched.size)
        assertEquals(PlanStepStatus.DONE, matched.getValue("n1").status)
        assertEquals(PlanStepStatus.DONE, matched.getValue("n2").status)
    }

    @Test fun `改变新旧步骤列表顺序结果不变`() {
        val oldA = listOf(
            step("查快递", tool = "list_courier", status = PlanStepStatus.DONE),
            step("建提醒", tool = "create_reminder", status = PlanStepStatus.DONE),
        )
        val newA = listOf(
            PlanStep(id = "n1", title = "查快递", toolHint = "list_courier"),
            PlanStep(id = "n2", title = "建提醒", toolHint = "create_reminder"),
        )
        val reversedOld = oldA.reversed()
        val reversedNew = newA.reversed()
        assertEquals(
            "顺序无关：结果一致",
            PlanGate.matchSteps(oldA, newA),
            PlanGate.matchSteps(reversedOld, reversedNew),
        )
        assertEquals(2, PlanGate.matchSteps(oldA, newA).size)
    }

    @Test fun `候选标题相似但依赖不同不继承`() {
        val oldSteps = listOf(
            step("查快递", tool = "list_courier", status = PlanStepStatus.DONE),
        )
        // 新步骤标题相似、同工具，但前置依赖变了（多了一个前置）
        val newSteps = listOf(
            PlanStep(
                id = "n1", title = "查快递", toolHint = "list_courier",
                dependsOn = listOf("查路况"),
            ),
            PlanStep(id = "查路况", title = "查路况", toolHint = "list_traffic"),
        )
        assertTrue("依赖结构变了不能继承", PlanGate.matchSteps(oldSteps, newSteps).isEmpty())
    }

    @Test fun `新旧步骤数量变化不炸且保守`() {
        val oldSteps = listOf(
            step("查快递", tool = "list_courier", status = PlanStepStatus.DONE),
            step("建提醒", tool = "create_reminder", status = PlanStepStatus.DONE),
        )
        // 新计划只有一步（任务变简单了）
        val newSteps = listOf(
            PlanStep(id = "合并", title = "查快递", toolHint = "list_courier"),
        )
        val matched = PlanGate.matchSteps(oldSteps, newSteps)
        assertEquals(1, matched.size)
        assertEquals(PlanStepStatus.DONE, matched.getValue("合并").status)
    }

    // ---------------------------------------------------------------- 六轮：同工具消歧

    @Test fun `同工具只有一个可执行候选时唯一匹配`() {
        val p = plan(
            step("建提醒一", tool = "create_reminder", status = PlanStepStatus.DONE),
            step("建提醒二", deps = listOf("建提醒一"), tool = "create_reminder", status = PlanStepStatus.READY),
        )
        val m = PlanGate.callMapping(p, listOf(call("c1", "create_reminder")))
        assertEquals(PlanGate.CallBelonging.MATCHED, m.getValue("c1").belonging)
        assertEquals("建提醒二", m.getValue("c1").stepId)
    }

    @Test fun `同工具两个可执行候选且无法区分时阻断`() {
        val p = plan(
            step("建提醒一", tool = "create_reminder", status = PlanStepStatus.READY),
            step("建提醒二", tool = "create_reminder", status = PlanStepStatus.READY),
        )
        val m = PlanGate.callMapping(p, listOf(call("c1", "create_reminder")))
        assertEquals("歧义必须阻断", PlanGate.CallBelonging.FORBIDDEN, m.getValue("c1").belonging)
        assertTrue(m.getValue("c1").reason().contains("无法确定"))
    }

    @Test fun `第一个 DONE 第二个依赖满足时第二次调用匹配第二个`() {
        val p = plan(
            step("建提醒一", tool = "create_reminder", status = PlanStepStatus.DONE),
            step("建提醒二", deps = listOf("建提醒一"), tool = "create_reminder", status = PlanStepStatus.READY),
        )
        // 第一个调用匹配"建提醒一"？不 —— 建提醒一已 DONE → 不可执行 → 落在唯一可执行的建提醒二
        val m1 = PlanGate.callMapping(p, listOf(call("c1", "create_reminder")))
        assertEquals("建提醒二", m1.getValue("c1").stepId)
        // 建提醒二完成后，再来一次 → 两个都 DONE → FORBIDDEN（不重复执行）
        val p2 = p.copy(steps = p.steps.map { st ->
            if (st.id == "建提醒二") st.copy(status = PlanStepStatus.DONE) else st
        })
        val m2 = PlanGate.callMapping(p2, listOf(call("c2", "create_reminder")))
        assertEquals(PlanGate.CallBelonging.FORBIDDEN, m2.getValue("c2").belonging)
    }

    @Test fun `applyResult 失败时优先记在 RUNNING 步骤上`() {
        val p = plan(
            step("建提醒一", tool = "create_reminder", status = PlanStepStatus.DONE),
            step("建提醒二", tool = "create_reminder", status = PlanStepStatus.RUNNING),
        )
        val failed = PlanGate.applyResult(p, call("c1", "create_reminder"), ToolResult.fail("用户拒绝"), 1_000L)
        assertEquals("失败必须记在 RUNNING 的建提醒二", PlanStepStatus.FAILED, failed.steps[1].status)
        assertEquals("建提醒一不受影响", PlanStepStatus.DONE, failed.steps[0].status)
        assertTrue(failed.steps[1].error.contains("用户拒绝"))
    }

    @Test fun `applyResult 多个候选且都不是 RUNNING 时保守不动`() {
        val p = plan(
            step("建提醒一", tool = "create_reminder", status = PlanStepStatus.READY),
            step("建提醒二", tool = "create_reminder", status = PlanStepStatus.READY),
        )
        val same = PlanGate.applyResult(p, call("c1", "create_reminder"), ToolResult.fail("失败"), 1_000L)
        assertEquals("歧义不得标错步骤", PlanStepStatus.READY, same.steps[0].status)
        assertEquals(PlanStepStatus.READY, same.steps[1].status)
    }

    @Test fun `依赖变化（换成不同操作）不继承 DONE`() {
        val oldSteps = listOf(
            step("查天气", tool = "list_weather", status = PlanStepStatus.DONE),
            step("订票", deps = listOf("查天气"), tool = "book_flight", status = PlanStepStatus.DONE),
        )
        // 新计划里"订票"的前置从 list_weather 换成 list_courier —— 依赖操作变了
        val newSteps = listOf(
            PlanStep(id = "订票", title = "订票", toolHint = "book_flight",
                dependsOn = listOf("查路况"), status = PlanStepStatus.PENDING),
            PlanStep(id = "查路况", title = "查路况", toolHint = "list_traffic"),
        )
        val matched = PlanGate.matchSteps(oldSteps, newSteps)
        assertTrue("依赖操作变了绝不能继承 DONE", matched.isEmpty())
    }

    @Test fun `标题完全不同不继承 DONE`() {
        val oldSteps = listOf(step("订票", tool = "book_flight", status = PlanStepStatus.DONE))
        val newSteps = listOf(PlanStep(id = "x", title = "买手机", toolHint = "book_flight"))
        assertTrue(PlanGate.matchSteps(oldSteps, newSteps).isEmpty())
    }

    // ---------------------------------------------------------------- 三轮新增

    @Test fun `同一工具对应两个步骤时关联到可执行的那个`() {
        val p = plan(
            // 第一个同名步骤：依赖未完成（不可执行）
            step("查一次", deps = listOf("前置"), tool = "list_weather", status = PlanStepStatus.READY),
            // 第二个同名步骤：依赖已完成（可执行）
            step("再查一次", deps = listOf("前置"), tool = "list_weather", status = PlanStepStatus.READY),
            step("前置", tool = "list_courier", status = PlanStepStatus.DONE),
        )
        // 让"再查一次"的依赖满足：前置 DONE
        val p2 = p.copy(steps = p.steps.map { st ->
            if (st.id == "查一次") st.copy(status = PlanStepStatus.BLOCKED) else st
        })
        val m = PlanGate.callMapping(p2, listOf(call("c1", "list_weather")))
        assertEquals("应关联到可执行的同名步骤", "再查一次", m.getValue("c1").stepId)
    }

    @Test fun `READY 状态但依赖未完成仍被 FORBIDDEN（依赖核验）`() {
        val p = plan(
            step("前置", tool = "list_courier", status = PlanStepStatus.READY),
            step("订票", deps = listOf("前置"), tool = "book_flight", status = PlanStepStatus.READY),
        )
        // 依赖是 READY（不是 DONE）→ 订票必须被阻断
        val m = PlanGate.callMapping(p, listOf(call("c1", "book_flight")))
        assertEquals(PlanGate.CallBelonging.FORBIDDEN, m.getValue("c1").belonging)
    }

    @Test fun `依赖 id 不存在时保守阻断`() {
        val p = plan(step("订票", deps = listOf("不存在的依赖"), tool = "book_flight"))
        val m = PlanGate.callMapping(p, listOf(call("c1", "book_flight")))
        assertEquals(PlanGate.CallBelonging.FORBIDDEN, m.getValue("c1").belonging)
    }

    @Test fun `depsSatisfied 只有全部 DONE 才算满足`() {
        val p = plan(
            step("a", status = PlanStepStatus.DONE),
            step("b", status = PlanStepStatus.DONE),
            step("c", deps = listOf("a", "b")),
        )
        assertTrue(PlanGate.depsSatisfied(p, p.stepById.getValue("c")))
        // 把 b 变回 RUNNING → 不再满足
        val p2 = p.copy(steps = p.steps.map { st ->
            if (st.id == "b") st.copy(status = PlanStepStatus.RUNNING) else st
        })
        assertFalse(PlanGate.depsSatisfied(p2, p2.stepById.getValue("c")))
    }

    @Test fun `无法匹配的新步骤不继承任何旧状态`() {
        val oldSteps = listOf(
            step("a", tool = "t1", status = PlanStepStatus.DONE),
            step("b", tool = "t2", status = PlanStepStatus.FAILED),
        )
        val newSteps = listOf(
            PlanStep(id = "n1", title = "全新步骤", toolHint = "t9"),
        )
        assertTrue(PlanGate.matchSteps(oldSteps, newSteps).isEmpty())
    }
}
