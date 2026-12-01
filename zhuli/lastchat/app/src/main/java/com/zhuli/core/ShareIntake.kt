package com.zhuli.core

import android.content.Context
import com.zhuli.core.ZhuliLog as Log
import java.util.concurrent.Executors

/**
 * 分享接入（批次5）：把「用户主动分享给 LastChat 的文字 / 链接」落进收件箱。
 *
 * 为什么单独一个模块：
 * [LinkExtractor] 从第 3 步起就写好了（隐私闸门、云摘要、本地兜底、敏感链接只存不抓），
 * 但**全工程没有任何调用点** —— 分享进来的链接从来没进过库，AI 自然也查不到。
 * 这里补的就是那个断点：分享 → 收件箱 → 提取流水线 → 记忆 → `search_memory` 可查。
 *
 * 口径（与采集通道对齐，不擅自放宽）：
 * 1. 只处理**用户主动分享**的内容，不读剪贴板、不扫后台；
 * 2. 受 [CapturePrefs.enabled] 总开关约束 —— 用户关掉采集，分享也不入库；
 * 3. 同一段内容 10 分钟内重复分享只记一次（去重只看 share/link 来源，不误伤通知）；
 * 4. 有链接交给 [LinkExtractor]（它会自己抓摘要、触发流水线）；纯文字直接入库；
 * 5. 图片不在本轮范围内：只分享图片、没有文字时明确跳过并留日志，不做半成品。
 */
object ShareIntake {

    private const val TAG = "zhuli.share"

    /** 纯文字的入库上限：够长到能摘要，又不至于把整篇小说塞进一行。 */
    const val MAX_TEXT = 4_000

    /** 重复分享的判定窗口。 */
    const val DEDUPE_WINDOW_MS = 10 * 60 * 1000L

    /** 分享条目的来源显示名（收件箱 / 处理记录里用）。 */
    const val SOURCE_LABEL = "分享"

    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "zhuli-share").apply { isDaemon = true }
    }

    sealed interface Result {
        /** 链接已入库（抓摘要/分类由 LinkExtractor 随后异步完成）。 */
        data class Link(val urls: Int, val sensitive: Boolean) : Result

        /** 纯文字已入库。 */
        data class Text(val id: Long) : Result

        /** 与 10 分钟内的某条重复，本次没写。 */
        data class Duplicate(val existingId: Long) : Result

        /** 空内容 / 只有图片 / 采集总开关关闭。 */
        data class Skipped(val why: String) : Result

        data class Failed(val why: String) : Result
    }

    /**
     * 入口（阻塞，调用方负责放后台线程；[ingestAsync] 已代劳）。
     *
     * @param rawText 分享过来的正文（可能只是一条 URL，也可能是「标题+链接+一句话」）
     * @param subject 分享方给的标题（Intent.EXTRA_SUBJECT），没有就空
     * @param pkg     分享来源 App 包名，用于收件箱/处理记录里展示来源
     * @param label   分享来源 App 名；为空时用 [SOURCE_LABEL]
     */
    fun ingest(
        ctx: Context,
        rawText: String,
        subject: String = "",
        pkg: String = "",
        label: String = "",
    ): Result {
        val app = ctx.applicationContext
        val text = rawText.trim()
        if (text.isBlank()) return Result.Skipped("没有可保存的文字（只有图片或空内容）")
        if (!CapturePrefs.enabled(app)) return Result.Skipped("采集总开关已关闭")

        val db = try {
            InboxDatabase(app)
        } catch (t: Throwable) {
            Log.e(TAG, "open db failed", t)
            return Result.Failed("打不开本地库：${t.message ?: t.javaClass.simpleName}")
        }
        try {
            // 去重：同一段内容重复分享（比如手滑点两次、或者分享完又点一次）只记一条
            val dup = runCatching {
                db.findRecentShareId(text.take(MAX_TEXT), System.currentTimeMillis() - DEDUPE_WINDOW_MS)
            }.getOrNull()
            if (dup != null && dup > 0) {
                Log.i(TAG, "duplicate share ignored, existing id=$dup")
                return Result.Duplicate(dup)
            }

            val shownLabel = label.ifBlank { SOURCE_LABEL }

            // 有链接：交给 LinkExtractor（自己 insert + 抓摘要 + 触发流水线）
            if (LinkExtractor.hasUrl(text)) {
                val urls = countUrls(text)
                val sensitive = runCatching { LinkExtractor.isSensitive(text) }.getOrDefault(false)
                // handle 的 insert 是同步的，抓取在它自己的线程里跑，这里拿到时条目已经在库里
                LinkExtractor.handle(app, text, onToast = { msg -> Log.i(TAG, "link: $msg") })
                CapturePrefs.recordInserted(app, pkg, shownLabel, subject.ifBlank { "链接" }, text.take(40))
                return Result.Link(urls = urls, sensitive = sensitive)
            }

            val rec = InboxRecord(
                source = InboxRecord.SOURCE_SHARE,
                packageName = pkg,
                appLabel = shownLabel,
                title = subject.trim().ifBlank { SOURCE_LABEL },
                text = text.take(MAX_TEXT),
                receivedAt = System.currentTimeMillis(),
                pendingExtract = 1,
            )
            val id = db.insert(rec)
            if (id <= 0) {
                Log.w(TAG, "insert returned $id")
                return Result.Failed("写入本地库失败")
            }
            CapturePrefs.recordInserted(app, pkg, shownLabel, rec.title, rec.text.take(40))
            if (CapturePrefs.autoExtract(app)) ExtractPipeline.trigger(app)
            return Result.Text(id)
        } catch (t: Throwable) {
            Log.e(TAG, "ingest failed", t)
            return Result.Failed("保存分享失败：${t.message ?: t.javaClass.simpleName}")
        } finally {
            runCatching { db.close() }
        }
    }

    /** 分享入口用：立刻返回，真正的入库在单线程里排队（不阻塞分享 UI、不并发抢库）。 */
    fun ingestAsync(
        ctx: Context,
        rawText: String,
        subject: String = "",
        pkg: String = "",
        label: String = "",
    ) {
        val app = ctx.applicationContext
        io.execute {
            val r = ingest(app, rawText, subject, pkg, label)
            Log.i(TAG, "share ingest → ${r::class.java.simpleName}")
        }
    }

    private fun countUrls(text: String): Int =
        Regex("https?://[^\\s\"<>\\\\]+", RegexOption.IGNORE_CASE).findAll(text).count()
}
