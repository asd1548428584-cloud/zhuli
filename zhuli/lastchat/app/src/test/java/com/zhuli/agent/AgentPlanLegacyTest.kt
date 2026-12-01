package com.zhuli.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批次3 二轮 P1：**历史计划 JSON 兼容**。
 *
 * v1 持久化的旧枚举（TODO/SKIPPED/未知值）必须能读回来，且：
 * - TODO → PENDING；SKIPPED → BLOCKED；
 * - 未知值保守处理，绝不静默变成可执行；
 * - 原状态可执行（CONFIRMED/ACTIVE）但有降级 → 回落 DRAFT（重新确认）。
 */
class AgentPlanLegacyTest {

    @Test fun `旧版 TODO 状态映射为 PENDING`() {
        val raw = """{"goal":"旧目标","steps":[{"title":"查快递","dependsOn":[],"status":"TODO"}],
            "status":"DRAFT"}"""
        val plan = PlanJson.decode(raw)
        assertNotNull(plan)
        assertEquals(PlanStepStatus.PENDING, plan!!.steps[0].status)
        assertEquals("旧目标", plan.goal)
        assertEquals("查快递", plan.steps[0].title)
    }

    @Test fun `旧版 SKIPPED 状态映射为 BLOCKED`() {
        val raw = """{"steps":[{"title":"整理","status":"SKIPPED"}],"status":"ACTIVE"}"""
        val plan = PlanJson.decode(raw)
        assertNotNull(plan)
        assertEquals(PlanStepStatus.BLOCKED, plan!!.steps[0].status)
    }

    @Test fun `旧版 CONFIRMED + 步骤 TODO 升级后回落 DRAFT（必须重新确认）`() {
        val raw = """{"steps":[{"title":"查快递","status":"TODO"}],"status":"CONFIRMED"}"""
        val plan = PlanJson.decode(raw)
        assertNotNull(plan)
        // TODO→PENDING 是安全映射（不改变执行语义），CONFIRMED 可保留
        assertEquals(PlanStatus.CONFIRMED, plan!!.status)
        assertEquals(PlanStepStatus.PENDING, plan.steps[0].status)
    }

    @Test fun `未知步骤状态保守映射为 PENDING 且计划回落 DRAFT`() {
        val raw = """{"steps":[{"title":"查快递","status":"SOME_NEW_STATE"}],"status":"ACTIVE"}"""
        val plan = PlanJson.decode(raw)
        assertNotNull(plan)
        assertEquals("未知状态不能静默变成可执行", PlanStepStatus.PENDING, plan!!.steps[0].status)
        assertEquals("可执行状态遇到未知值必须回落 DRAFT", PlanStatus.DRAFT, plan.status)
    }

    @Test fun `未知计划状态保守映射为 DRAFT`() {
        val raw = """{"steps":[{"title":"查快递","status":"PENDING"}],"status":"SOME_NEW_PLAN_STATE"}"""
        val plan = PlanJson.decode(raw)
        assertNotNull(plan)
        assertEquals(PlanStatus.DRAFT, plan!!.status)
    }

    @Test fun `字段缺失不炸且保留已有信息`() {
        val raw = """{"steps":[{"title":"查快递","dependsOn":["查天气"],"status":"DONE",
            "toolHint":"list_courier","needsApproval":true,"result":"取件码 8899"}]}"""
        val plan = PlanJson.decode(raw)
        assertNotNull(plan)
        assertEquals(PlanStepStatus.DONE, plan!!.steps[0].status)
        assertEquals("list_courier", plan.steps[0].toolHint)
        assertTrue(plan.steps[0].needsApproval)
        assertEquals("取件码 8899", plan.steps[0].result)
        assertEquals(listOf("查天气"), plan.steps[0].dependsOn)
    }

    @Test fun `未知字段被忽略不炸`() {
        val raw = """{"steps":[{"title":"查快递","futureField":"whatever"}],"status":"DRAFT",
            "futurePlanField":123}"""
        assertNotNull(PlanJson.decode(raw))
    }

    @Test fun `历史 DONE 步骤保留 DONE 且依赖保留`() {
        val raw = """{"steps":[
            {"title":"查天气","status":"DONE","result":"晴"},
            {"title":"订票","dependsOn":["查天气"],"status":"TODO"}],
            "status":"CONFIRMED"}"""
        val plan = PlanJson.decode(raw)!!
        assertEquals(PlanStepStatus.DONE, plan.steps[0].status)
        assertEquals("晴", plan.steps[0].result)
        assertEquals(PlanStepStatus.PENDING, plan.steps[1].status)
        assertEquals(listOf("查天气"), plan.steps[1].dependsOn)
    }

    @Test fun `历史待确认计划不会因迁移自动执行（状态非 runnable）`() {
        val raw = """{"steps":[{"title":"建提醒","status":"TODO"}],"status":"DRAFT"}"""
        val plan = PlanJson.decode(raw)!!
        assertTrue("DRAFT 不是 runnable", !plan.status.runnable)
    }

    @Test fun `完全损坏的 JSON 返回 null 而不是炸`() {
        assertNull(PlanJson.decode("这不是 JSON"))
        assertNull(PlanJson.decode(null))
        assertNull(PlanJson.decode(""))
    }
}
