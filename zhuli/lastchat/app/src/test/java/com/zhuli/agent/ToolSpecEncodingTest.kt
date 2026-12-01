package com.zhuli.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批次4 验收回归：**工具载荷必须是 JSON 对象数组**。
 *
 * 事故背景：`CloudModelProvider` 曾用 `JSONArray(request.tools.map { it.toOpenAiJson() })`，
 * 得到的是 `["{\"type\":...}"]`（字符串数组）。严格校验的 OpenAI 兼容端点直接
 * 400 `Invalid Field [failed to parse request body]`，宽松端点则静默忽略 tools ——
 * 两种结果都表现为「云端工具调用从来没成功过，最后降级成本地纯文本」。
 *
 * 这里锁死编码结果的形状，避免以后又退回字符串数组。
 */
class ToolSpecEncodingTest {

    private fun spec(name: String) = ToolSpec(
        name = name,
        description = "测试工具 $name",
        parametersJson = """{"type":"object","properties":{"q":{"type":"string"}},"required":["q"]}""",
    )

    @Test
    fun `工具载荷是对象数组而不是字符串数组`() {
        val raw = ToolSpec.openAiToolsJson(listOf(spec("test_read"), spec("test_note")))
        assertTrue("必须是数组字面量：$raw", raw.startsWith("[") && raw.endsWith("]"))
        assertTrue("不能出现字符串化对象（[\"{\"），实际：$raw", !raw.contains("[\"{"))

        val arr = Json.parseToJsonElement(raw) as JsonArray
        assertEquals(2, arr.size)
        arr.forEach { e ->
            assertTrue("每个元素必须是对象，实际：$e", e is JsonObject)
            val fn = e.jsonObject["function"]?.jsonObject
            assertTrue("必须有 function 段", fn != null)
            assertEquals("function.type 必须是 function", "function", e.jsonObject["type"]?.jsonPrimitive?.content)
            assertTrue("function.name 不能为空", !fn!!["name"]?.jsonPrimitive?.content.isNullOrBlank())
        }
    }

    @Test
    fun `没有工具时返回空串`() {
        assertEquals("", ToolSpec.openAiToolsJson(emptyList()))
    }

    @Test
    fun `工具参数里的引号不会破坏 JSON`() {
        val tricky = ToolSpec(
            name = "tricky",
            description = "带\"引号\"和\\反斜杠 的描述",
            parametersJson = """{"type":"object","properties":{"q":{"type":"string","description":"他说\"好\""}}}""",
        )
        val raw = ToolSpec.openAiToolsJson(listOf(tricky))
        val arr = Json.parseToJsonElement(raw) as JsonArray
        assertEquals(1, arr.size)
        assertTrue(raw.contains("tricky"))
    }
}
