package com.zhuli.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批次3 修复：计划依赖由**程序执行层**校验（不靠提示词）。
 *
 * 纯 JVM，无数据库：这里只验证依赖/阻断/状态派生的判定逻辑本身。
 */
class PlanGateTest {

    private fun step(
        id: String,
        deps: List<String> = emptyList(),
        tool: String = "",
        status: PlanStepStatus = PlanStepStatus.PENDING,
    ) = PlanStep(id = id, title = id, dependsOn = deps, toolHint = tool, status = status)

    private fun plan(vararg steps: PlanStep) = AgentPlan(goal = "g", steps = steps.toList())

    // ---------------------------------------------------------------- 环检测

    @Test fun `无依赖的计划没有环`() {
        assertTrue(PlanGate.cycles(plan(step("a"), step("b"))).isEmpty())
    }

    @Test fun `直接环形依赖被识别`() {
        val p = plan(step("a", deps = listOf("b")), step("b", deps = listOf("a")))
        val cyc = PlanGate.cycles(p)
        assertTrue("应识别出环", cyc.contains("a") && cyc.contains("b"))
    }

    @Test fun `自依赖被识别为环`() {
        assertTrue(PlanGate.cycles(plan(step("a", deps = listOf("a")))).contains("a"))
    }

    @Test fun `三角环被识别`() {
        val p = plan(
            step("a", deps = listOf("c")),
            step("b", deps = listOf("a")),
            step("c", deps = listOf("b")),
        )
        assertEquals(setOf("a", "b", "c"), PlanGate.cycles(p))
    }

    // ---------------------------------------------------------------- 阻断传播

    @Test fun `前置失败时下游全部阻断`() {
        val p = plan(
            step("a", status = PlanStepStatus.FAILED),
            step("b", deps = listOf("a")),
            step("c", deps = listOf("b")),
            step("d"),   // 与 a 无关，不该被阻断
        )
        val blocked = PlanGate.blocked(p)
        assertTrue("b 应阻断", blocked.contains("b"))
        assertTrue("c 应阻断（多级传播）", blocked.contains("c"))
        assertFalse("无关步骤不该阻断", blocked.contains("d"))
    }

    @Test fun `悬空依赖按阻断处理`() {
        val p = plan(step("a", deps = listOf("不存在的步骤")))
        assertTrue(PlanGate.blocked(p).contains("a"))
    }

    @Test fun `前置已完成不算阻断`() {
        val p = plan(
            step("a", status = PlanStepStatus.DONE),
            step("b", deps = listOf("a")),
        )
        assertTrue(PlanGate.blocked(p).isEmpty())
    }

    // ---------------------------------------------------------------- 可执行步骤

    @Test fun `依赖未完成的步骤不是可执行步骤`() {
        val p = plan(
            step("a"),
            step("b", deps = listOf("a")),
        )
        assertEquals("a", PlanGate.currentStep(p)?.id)
    }

    @Test fun `前置完成后才轮到后续步骤`() {
        val p = plan(
            step("a", status = PlanStepStatus.DONE),
            step("b", deps = listOf("a")),
        )
        assertEquals("b", PlanGate.currentStep(p)?.id)
    }

    @Test fun `全部完成时没有可执行步骤`() {
        val p = plan(step("a", status = PlanStepStatus.DONE))
        assertNull(PlanGate.currentStep(p))
    }

    @Test fun `多个独立步骤按计划顺序取第一个`() {
        val p = plan(step("x", tool = "tx"), step("y", tool = "ty"), step("z", tool = "tz"))
        assertEquals("x", PlanGate.currentStep(p, listOf(ToolCall("c1", "tx", "{}")))?.id)
    }

    // ---------------------------------------------------------------- 工具调用拦截

    @Test fun `依赖未满足的工具调用被拦截`() {
        val p = plan(
            step("查天气", tool = "list_weather"),
            step("订票", deps = listOf("查天气"), tool = "book_flight"),
        )
        val calls = listOf(ToolCall("c1", "book_flight", "{}"))
        val v = PlanGate.callMapping(p, calls)
        assertEquals("应拦截订票", PlanGate.CallBelonging.FORBIDDEN, v.getValue("c1").belonging)
        assertTrue("原因应提到前置", v.getValue("c1").reason().contains("前置"))
    }

    @Test fun `当前可执行步骤的工具调用放行`() {
        val p = plan(
            step("查天气", tool = "list_weather"),
            step("订票", deps = listOf("查天气"), tool = "book_flight"),
        )
        val m = PlanGate.callMapping(p, listOf(ToolCall("c1", "list_weather", "{}")))
        assertEquals(PlanGate.CallBelonging.MATCHED, m.getValue("c1").belonging)
    }

    @Test fun `已完成步骤的工具不允许重跑`() {
        val p = plan(step("建提醒", tool = "create_reminder", status = PlanStepStatus.DONE))
        val v = PlanGate.callMapping(p, listOf(ToolCall("c1", "create_reminder", "{}")))
        assertTrue("已完成不许重跑", v.containsKey("c1"))
        assertTrue("原因应提到已完成", v.getValue("c1").reason().contains("已经完成"))
    }

    @Test fun `被阻断步骤的工具不允许执行`() {
        val p = plan(
            step("a", status = PlanStepStatus.FAILED),
            step("b", deps = listOf("a"), tool = "book_flight"),
        )
        assertTrue(PlanGate.callMapping(p, listOf(ToolCall("c1", "book_flight", "{}"))).containsKey("c1"))
    }

    @Test fun `不在计划里的工具放行`() {
        val p = plan(step("查天气", tool = "list_weather"))
        val m = PlanGate.callMapping(p, listOf(ToolCall("c1", "list_courier", "{}")))
        assertEquals(PlanGate.CallBelonging.UNPLANNED, m.getValue("c1").belonging)
    }

    @Test fun `没有 toolHint 的步骤不拦任何工具`() {
        val p = plan(step("整理信息"))
        val m = PlanGate.callMapping(p, listOf(ToolCall("c1", "list_courier", "{}")))
        assertEquals(PlanGate.CallBelonging.UNPLANNED, m.getValue("c1").belonging)
    }

    // ---------------------------------------------------------------- 状态流转

    @Test fun `markReady 只标记依赖满足的步骤`() {
        val p = plan(
            step("a"),
            step("b", deps = listOf("a")),
        )
        val ready = PlanGate.markReady(p, 1_000L)
        assertEquals(PlanStepStatus.READY, ready.steps[0].status)
        assertEquals("b 依赖未完成，仍是 PENDING", PlanStepStatus.PENDING, ready.steps[1].status)
    }

    @Test fun `startStep 置 RUNNING 且同一时刻只有一个 RUNNING`() {
        val p = plan(step("a", status = PlanStepStatus.READY), step("b", status = PlanStepStatus.RUNNING))
        val started = PlanGate.startStep(p, "a", 1_000L)
        assertEquals(PlanStepStatus.RUNNING, started.steps[0].status)
        assertEquals("旧的 RUNNING 应回落 READY", PlanStepStatus.READY, started.steps[1].status)
    }

    @Test fun `completeStep 只改目标步骤`() {
        val p = plan(step("a", status = PlanStepStatus.RUNNING), step("b"))
        val done = PlanGate.completeStep(p, "a", "成功", 1_000L)
        assertEquals(PlanStepStatus.DONE, done.steps[0].status)
        assertEquals("成功摘要应记录", "成功", done.steps[0].result)
        assertEquals(PlanStepStatus.PENDING, done.steps[1].status)
    }

    @Test fun `failStep 级联阻断下游`() {
        val p = plan(
            step("a", status = PlanStepStatus.RUNNING),
            step("b", deps = listOf("a")),
        ).copy(status = PlanStatus.ACTIVE)
        val failed = PlanGate.failStep(p, "a", "工具失败", 1_000L)
        assertEquals(PlanStepStatus.FAILED, failed.steps[0].status)
        assertEquals("下游应阻断", PlanStepStatus.BLOCKED, failed.steps[1].status)
        assertEquals("计划应进入 ADJUSTING", PlanStatus.ADJUSTING, failed.status)
    }

    @Test fun `recoverRunning 把 RUNNING 回落 READY`() {
        val p = plan(step("a", status = PlanStepStatus.RUNNING))
        assertEquals(PlanStepStatus.READY, PlanGate.recoverRunning(p, 1_000L).steps[0].status)
    }

    @Test fun `recoverRunning 不动已完成步骤`() {
        val p = plan(step("a", status = PlanStepStatus.DONE))
        assertEquals(PlanStepStatus.DONE, PlanGate.recoverRunning(p, 1_000L).steps[0].status)
    }

    @Test fun `任务完成时计划同步 DONE`() {
        val p = plan(step("a", status = PlanStepStatus.RUNNING))
        assertEquals(PlanStatus.DONE, PlanGate.syncWithTask(p, TaskStatus.DONE, 1_000L).status)
    }

    @Test fun `任务取消时未完成步骤全部 CANCELLED`() {
        val p = plan(step("a", status = PlanStepStatus.RUNNING), step("b"))
        val synced = PlanGate.syncWithTask(p, TaskStatus.CANCELLED, 1_000L)
        assertEquals(PlanStatus.CANCELLED, synced.status)
        assertTrue(synced.steps.all { it.status == PlanStepStatus.CANCELLED })
    }

    @Test fun `任务失败时 RUNNING 步骤标 FAILED 并保留原因`() {
        val p = plan(step("a", status = PlanStepStatus.RUNNING))
        val synced = PlanGate.syncWithTask(p, TaskStatus.FAILED, 1_000L, "模型不可用")
        assertEquals(PlanStepStatus.FAILED, synced.steps[0].status)
        assertTrue(synced.steps[0].error.contains("模型不可用"))
    }

    @Test fun `暂停不改计划状态`() {
        val p = plan(step("a", status = PlanStepStatus.RUNNING)).copy(status = PlanStatus.ACTIVE)
        assertEquals(PlanStatus.ACTIVE, PlanGate.syncWithTask(p, TaskStatus.PAUSED, 1_000L).status)
    }

    @Test fun `写操作计划被判定为影响外部安排`() {
        assertTrue(PlanGate.touchesExternal(plan(step("建提醒", tool = "create_reminder"))))
        assertFalse(PlanGate.touchesExternal(plan(step("查快递", tool = "list_courier"))))
    }
}
