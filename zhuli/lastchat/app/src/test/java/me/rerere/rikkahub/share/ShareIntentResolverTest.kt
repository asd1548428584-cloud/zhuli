package me.rerere.rikkahub.share

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 批次5 D1/D2：分享解析层的行为约束。
 *
 * 这一层最容易出错的地方不是"解析失败"，而是**越权做事** ——
 * 以前它会替用户把分享里的 URL 抓一遍，还顺手把 URL 从正文里删掉。
 * 这里逐条钉死：正文原样保留、URL 不丢、不再有解析期网络路径。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.zhuli.testutil.PlainTestApp::class)
class ShareIntentResolverTest {

    private fun sendIntent(text: String?, subject: String? = null, mime: String = "text/plain") =
        Intent(Intent.ACTION_SEND).apply {
            type = mime
            if (text != null) putExtra(Intent.EXTRA_TEXT, text)
            if (subject != null) putExtra(Intent.EXTRA_SUBJECT, subject)
        }

    @Test
    fun `原始文本与标题都被保留`() {
        val raw = sendIntent("正文在这里", "标题在这里").toRawSharePayload()
        assertEquals("正文在这里", raw.text)
        assertEquals("标题在这里", raw.subject)
        assertEquals("text/plain", raw.mimeType)
    }

    @Test
    fun `分享里的 URL 原样保留 不会被改写`() {
        val text = "看这个 https://www.bilibili.com/video/BV1xx411c7mD 很有意思"
        val raw = sendIntent(text).toRawSharePayload()
        assertEquals("解析层不许改写正文", text, raw.text)
        assertTrue("URL 必须完整保留", raw.text.contains("BV1xx411c7mD"))
    }

    @Test
    fun `敏感链接同样原样保留 不做任何裁剪`() {
        val url = "https://example.com/order?token=abcdefghijk&session=xyz"
        val raw = sendIntent(url).toRawSharePayload()
        assertEquals(url, raw.text)
    }

    @Test
    fun `EXTRA_STREAM 与 ClipData 里的 uri 都会被收集`() {
        val intent = sendIntent("带附件", mime = "image/*").apply {
            putExtra(Intent.EXTRA_STREAM, Uri.parse("content://media/1"))
            clipData = ClipData.newRawUri("img", Uri.parse("content://media/2"))
        }
        val raw = intent.toRawSharePayload()
        assertEquals(listOf("content://media/1", "content://media/2"), raw.streamUris)
    }

    @Test
    fun `空 Intent 不炸且内容为空`() {
        val raw = (null as Intent?).toRawSharePayload()
        assertTrue(raw.text.isEmpty())
        assertNull(raw.subject)
        assertTrue(!raw.hasContent())
    }

    // ---------------------------------------------------------------- resolveSharePayload

    @Test
    fun `解析后正文仍然是原始文本 URL 不丢`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val text = "https://example.com/p?token=abcdefghijk 这段描述要留着"
        val payload = resolveSharePayload(ctx, sendIntent(text, "分享标题").toRawSharePayload())
        assertEquals("正文必须与原始输入逐字一致", text, payload.text)
        assertTrue(payload.hasContent())
        assertTrue("没有附件时不能凭空造附件", payload.attachments.isEmpty())
    }

    @Test
    fun `正文为空时退回标题`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val payload = resolveSharePayload(ctx, sendIntent("", "只有标题").toRawSharePayload())
        assertEquals("只有标题", payload.text)
    }

    @Test
    fun `交给聊天的载荷里 URL 原样保留（put_read 往返）`() {
        val text = "https://www.bilibili.com/video/BV1xx411c7mD 这是描述"
        val payload = ResolvedSharePayload(text = text, mimeType = "text/plain")
        val carrier = Intent()
        carrier.putResolvedSharePayload(payload)

        val back = carrier.readResolvedSharePayload()
        assertEquals("往返之后正文必须一致", text, back?.text)
        assertTrue("URL 不能被丢掉", back!!.text.contains("BV1xx411c7mD"))
    }

    @Test
    fun `纯文字分享不产生附件也不改写正文`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val payload = resolveSharePayload(ctx, sendIntent("明天下午三点开会").toRawSharePayload())
        assertEquals("明天下午三点开会", payload.text)
        assertTrue(payload.attachments.isEmpty())
    }
}
