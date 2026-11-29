package com.zhuli.memory

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A 组：来源映射的 7 步判定（JVM 纯函数，无需设备）。
 * 12 个正式值逐条覆盖，重点钉住 E-15 会踩坑的 CHAT_MESSAGE / USER_MESSAGE 分叉。
 */
class MemorySourceMappingTest {

    private fun map(legacy: String?, text: String = "普通内容", sid: Long = 0L, carrier: String? = null) =
        MemoryMigrator.mapSourceType(legacy, text, sid, carrier)

    @Test fun `A01 inferred 优先于载体`() =
        assertEquals(SourceTypes.MODEL_INFERENCE, map("INFERRED", sid = 1, carrier = "chat"))

    @Test fun `A02 system 归 agent task`() =
        assertEquals(SourceTypes.AGENT_TASK, map("SYSTEM"))

    @Test fun `A03 用户纠正文本优先`() =
        assertEquals(SourceTypes.USER_CONFIRMATION, map("USER", "用户纠正：地址改成 B"))

    @Test fun `A04 chat 载体`() =
        assertEquals(SourceTypes.CHAT_MESSAGE, map("USER", sid = 7, carrier = "chat"))

    @Test fun `A05 notification 载体`() =
        assertEquals(SourceTypes.INBOX_NOTIFICATION, map("INBOX", sid = 7, carrier = "notification"))

    @Test fun `A06 share 载体`() =
        assertEquals(SourceTypes.INBOX_SHARE, map("INBOX", sid = 7, carrier = "share"))

    @Test fun `A07 link 载体`() =
        assertEquals(SourceTypes.INBOX_SHARE, map("INBOX", sid = 7, carrier = "link"))

    @Test fun `A08 sms 载体`() =
        assertEquals(SourceTypes.INBOX_SMS, map("INBOX", sid = 7, carrier = "sms"))

    @Test fun `A09 USER 无载体落 user message`() =
        assertEquals(SourceTypes.USER_MESSAGE, map("USER"))

    @Test fun `A10 INBOX 无载体落 notification`() =
        assertEquals(SourceTypes.INBOX_NOTIFICATION, map("INBOX"))

    @Test fun `A11 null 与空串安全回落`() {
        assertEquals(SourceTypes.INBOX_NOTIFICATION, map(null))
        assertEquals(SourceTypes.INBOX_NOTIFICATION, map(""))
    }

    @Test fun `A12 未知 legacy 且无载体仍可迁移`() =
        assertEquals(SourceTypes.INBOX_NOTIFICATION, map("WEIRD"))

    @Test fun `A13 未知载体不假装是 chat`() =
        assertEquals(SourceTypes.INBOX_NOTIFICATION, map("USER", sid = 9, carrier = "pigeon"))

    @Test fun `A14 映射结果都是 12 个正式值`() {
        val inputs = listOf(
            "INFERRED", "SYSTEM", "USER", "INBOX", "", null, "WEIRD",
        )
        for (legacy in inputs) {
            for (sid in listOf(0L, 5L)) {
                for (carrier in listOf(null, "chat", "sms", "link", "pigeon")) {
                    assert(SourceTypes.isValid(map(legacy, sid = sid, carrier = carrier)))
                }
            }
        }
    }
}
