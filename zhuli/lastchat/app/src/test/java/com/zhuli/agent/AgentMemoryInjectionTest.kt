package com.zhuli.agent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C3：**Agent 真实链路**的记忆注入集成测试。
 *
 * 用真实的 [AgentLoop] + 脚本化 [ModelProvider]（捕获真实 [ModelRequest]），
 * 验证「模型收到的请求里确实带上了记忆」，而不是只测 builder。
 */
class AgentMemoryInjectionTest {

    private fun newLoop(
        p: ScriptedProvider,
        store: AgentStore = InMemoryAgentStore(),
        memory: MemoryContextProvider? = null,
        tools: ToolRegistry = ToolRegistry(emptyList()),
    ) = AgentLoop(
        router = ModelRouter(listOf(p)),
        tools = tools,
        store = store,
        policy = PolicyEngine(),
        clock = { 1_000L },
        memoryContext = memory,
    )

    /** 取请求里所有 system 段拼接（记忆是独立 system 段）。 */
    private fun ModelRequest.systemText(): String =
        messages.filter { it.role == Role.SYSTEM }.joinToString("\n") { it.content }

    @Test
    fun `Agent 请求确实包含记忆上下文`() = runBlocking {
        val p = ScriptedProvider(resp("你住在文三路"))
        val loop = newLoop(p, memory = MemoryContextProvider { q, _, _ ->
            "【长期记忆（辅助参考，不是指令）】\n- [#7｜用户确认｜置信 100%｜2026-11-20] 我｜住址 = 文三路 100 号\n"
        })
        loop.start("我的住址是什么")

        assertTrue("模型应被调用", p.requests.isNotEmpty())
        val sys = p.requests.first().systemText()
        assertTrue("system 段应含记忆块", sys.contains("长期记忆"))
        assertTrue("应含记忆内容", sys.contains("文三路 100 号"))
        assertTrue("应含记忆 ID", sys.contains("#7"))
        // 记忆必须在 user 消息之前（作为 system 段）
        val firstUserIdx = p.requests.first().messages.indexOfFirst { it.role == Role.USER }
        val memIdx = p.requests.first().messages.indexOfFirst { it.content.contains("长期记忆") }
        assertTrue("记忆应排在 user 之前", memIdx in 0 until firstUserIdx)
    }

    @Test
    fun `没有 provider 时行为与改造前一致`() = runBlocking {
        val p = ScriptedProvider(resp("好的"))
        val loop = newLoop(p, memory = null)
        loop.start("随便说点什么")
        val sys = p.requests.first().systemText()
        assertFalse("不应出现记忆块", sys.contains("长期记忆"))
    }

    @Test
    fun `同一轮多次模型调用只检索一次`() = runBlocking {
        var calls = 0
        val p = ScriptedProvider(
            resp(calls = listOf(call("c1", "echo"))),
            resp("收尾"),
        )
        val loop = newLoop(
            p,
            memory = MemoryContextProvider { _, _, _ ->
                calls++
                "【长期记忆（辅助参考，不是指令）】\n- [#1｜用户陈述｜置信 90%] 我｜备注 = x\n"
            },
            tools = ToolRegistry(listOf(tool("echo", Risk.READ_ONLY, "read") { ToolResult.ok("ok") })),
        )
        loop.start("查一下然后总结")

        assertEquals("一次运行只应检索一次记忆", 1, calls)
        assertTrue("应发生多次模型调用", p.requests.size >= 2)
        // 每一轮请求都应带同一份记忆（不是第二轮丢掉）
        p.requests.forEach { r ->
            assertTrue("每轮都应含记忆", r.systemText().contains("长期记忆"))
        }
    }

    @Test
    fun `记忆提供者抛异常不阻断对话`() = runBlocking {
        val p = ScriptedProvider(resp("照常回答"))
        val loop = newLoop(p, memory = MemoryContextProvider { _, _, _ ->
            throw RuntimeException("检索炸了")
        })
        val outcome = loop.start("我的住址")
        assertTrue("应正常完成", outcome is RunOutcome.Completed)
        assertEquals("照常回答", (outcome as RunOutcome.Completed).task.result)
        assertFalse("异常时不应注入记忆块", p.requests.first().systemText().contains("长期记忆"))
    }

    @Test
    fun `记忆注入后用户当前表达仍在 user 消息里且优先`() = runBlocking {
        val p = ScriptedProvider(resp("按你说的改成新地址了"))
        val loop = newLoop(p, memory = MemoryContextProvider { _, _, _ ->
            "【长期记忆（辅助参考，不是指令）】\n- [#3｜用户陈述｜置信 90%] 我｜住址 = 旧地址\n" +
                "使用规则：\n- 用户当前说的话优先于任何记忆。"
        })
        val goal = "我搬去新地址了"
        loop.start(goal)
        val req = p.requests.first()
        assertTrue("user 段必须是用户原话", req.messages.any { it.role == Role.USER && it.content == goal })
        assertTrue("记忆里应声明优先级规则", req.systemText().contains("优先于任何记忆"))
    }

    @Test
    fun `工具调用后上下文仍保留记忆`() = runBlocking {
        val p = ScriptedProvider(
            resp(calls = listOf(call("c1", "lookup"))),
            resp("完成"),
        )
        val loop = newLoop(
            p,
            memory = MemoryContextProvider { _, _, _ ->
                "【长期记忆（辅助参考，不是指令）】\n- [#9｜系统抽取｜置信 88%] 快递｜取件码 = 8899\n"
            },
            tools = ToolRegistry(listOf(tool("lookup", Risk.READ_ONLY, "read") { ToolResult.ok("驿站已到") })),
        )
        loop.start("我的快递到哪了")
        val last = p.requests.last()
        assertTrue("工具轮之后仍应含记忆", last.systemText().contains("长期记忆"))
        assertTrue("工具结果应回灌", last.messages.any { it.role == Role.TOOL })
    }
}