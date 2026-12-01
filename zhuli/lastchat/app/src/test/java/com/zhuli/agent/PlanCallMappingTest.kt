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
    ) = PlanStep(id = id, title = id, dependsOn = deps, toolHint = tool, status = status)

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

    @Test fun `syncStepFromCall 工具成功且命中 RUNNING 步骤才标 DONE`() {
        val p = plan(step("查天气", tool = "list_weather", status = PlanStepStatus.RUNNING))
        val done = PlanGate.syncStepFromCall(p, "list_weather", ok = true, result = "晴", now = 1_000L)
        assertEquals(PlanStepStatus.DONE, done.steps[0].status)
        assertEquals("晴", done.steps[0].result)
    }

    @Test fun `syncStepFromCall 结果未知不标 DONE`() {
        val p = plan(step("查天气", tool = "list_weather", status = PlanStepStatus.RUNNING))
        val same = PlanGate.syncStepFromCall(p, "list_weather", ok = false, result = "结果未知", now = 1_000L)
        // ok=false → FAILED（不是 DONE）
        assertEquals(PlanStepStatus.FAILED, same.steps[0].status)
    }

    @Test fun `syncStepFromCall 工具名不匹配任何 RUNNING 步骤时不动状态`() {
        val p = plan(step("查天气", tool = "list_weather", status = PlanStepStatus.RUNNING))
        val same = PlanGate.syncStepFromCall(p, "list_courier", ok = true, now = 1_000L)
        assertEquals(PlanStepStatus.RUNNING, same.steps[0].status)
    }

    @Test fun `syncStepFromCall 失败标 FAILED 并级联阻断下游`() {
        val p = plan(
            step("查天气", tool = "list_weather", status = PlanStepStatus.RUNNING),
            step("订票", deps = listOf("查天气"), tool = "book_flight"),
        )
        val failed = PlanGate.syncStepFromCall(p, "list_weather", ok = false, result = "网络错误", now = 1_000L)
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

    @Test fun `标题完全不同不继承 DONE`() {
        val oldSteps = listOf(step("订票", tool = "book_flight", status = PlanStepStatus.DONE))
        val newSteps = listOf(PlanStep(id = "x", title = "买手机", toolHint = "book_flight"))
        assertTrue(PlanGate.matchSteps(oldSteps, newSteps).isEmpty())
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
