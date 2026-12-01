package com.zhuli.core

import android.app.Activity
import android.content.Context
import com.zhuli.core.ZhuliLog as Log
import java.util.concurrent.Executors

/**
 * 分享接入（批次5）：把「用户主动分享给 LastChat 的文字 / 链接 / 视频链接」落进收件箱。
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
 * 4. **视频链接单独分流**（[VideoLinks]）：不进通用网页摘要，落一条明确的"待处理"记录，
 *    因为本工程还没有取时长/字幕/音轨的能力（详见 [VideoLinks] 的类注释）；
 * 5. 普通网页链接交给 [LinkExtractor]（它自己抓摘要、走 PrivacyRouter、触发流水线）；
 * 6. 纯文字直接入库；图片不在本轮范围内，只有图片时明确跳过并留日志。
 */
object ShareIntake {

    private const val TAG = "zhuli.share"

    /** 文本保存上限（文字与链接统一用这一个值，去重与入库必须同源）。 */
    const val MAX_TEXT = 4_000

    /** 重复分享的判定窗口。 */
    const val DEDUPE_WINDOW_MS = 10 * 60 * 1000L

    /** 分享条目的来源显示名（收件箱 / 处理记录里用）。 */
    const val SOURCE_LABEL = "分享"

    /** 规范化 / 计数共用的 URL 片段（到空白为止；尾部标点留给 LinkExtractor 自己剥）。 */
    private val URL_RE = Regex("https?://\\S+", RegexOption.IGNORE_CASE)

    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "zhuli-share").apply { isDaemon = true }
    }

    sealed interface Result {
        /** 普通网页链接已入库（抓摘要由 LinkExtractor 随后异步完成）。 */
        data class Link(val urls: Int, val sensitive: Boolean) : Result

        /** 视频链接：已识别并入库，但**没有**抓取任何内容（能力未实现）。 */
        data class Video(val url: String, val kind: VideoLinks.Kind, val id: Long) : Result

        /** 纯文字已入库。 */
        data class Text(val id: Long) : Result

        /** 与 10 分钟内的某条重复，本次没写。 */
        data class Duplicate(val existingId: Long) : Result

        /** 空内容 / 只有图片 / 采集总开关关闭。 */
        data class Skipped(val why: String) : Result

        data class Failed(val why: String) : Result
    }

    /**
     * 规范化：去首尾空白 + 截断到 [MAX_TEXT]。
     *
     * **去重与入库必须用同一个返回值**：以前去重按截断后的串比、入库却按未截断的原文存，
     * 超长内容会"每次分享都像新的"，同一篇长文能被重复记很多条。
     * 截断点回退到最近的空白，避免把 URL 或英文单词切一半。
     */
    /**
     * 规范化：去首尾空白 + 截断到 [MAX_TEXT]。
     *
     * **去重与入库必须用同一个返回值**：以前去重按截断后的串比、入库却按未截断的原文存，
     * 超长内容会"每次分享都像新的"，同一篇长文能被重复记很多条。
     *
     * 截断规则（批次5 边界修复）：
     * - 先把文本切成「URL / 非 URL」两类片段，逐段填充；
     * - **URL 只在完整放得下时才收**，放不下就整条丢弃 —— 绝不截半截链接：
     *   `https://a.com/very/long` 被拦腰切成 `https://a.com/ver` 存进库，
     *   用户点开是 404，比不存更糟；
     * - 普通文字按字符截断（中文长段落没有空白，回退空白对它们没意义）；
     * - 丢弃一条超长 URL 后**继续**处理后面的内容，其余完整内容不受影响。
     */
    fun normalize(raw: String): String {
        val t = raw.trim()
        if (t.length <= MAX_TEXT) return t

        val sb = StringBuilder(MAX_TEXT)
        var dropped = 0
        var i = 0
        while (i < t.length && sb.length < MAX_TEXT) {
            val m = URL_RE.find(t, i)
            val urlStart = m?.range?.first ?: t.length

            // 1) URL 之前的普通文字：能放多少放多少，放不下就到此为止
            if (urlStart > i) {
                val gap = t.substring(i, urlStart)
                val remain = MAX_TEXT - sb.length
                if (gap.length <= remain) sb.append(gap) else { sb.append(gap, 0, remain); break }
            }
            if (m == null) break

            // 2) URL 片段：整条放得下才收，否则丢弃并继续后面的内容
            val url = m.value
            val remain = MAX_TEXT - sb.length
            if (url.length <= remain) {
                sb.append(url)
            } else {
                dropped++
            }
            i = m.range.last + 1
        }
        if (dropped > 0) {
            Log.i(TAG, "normalize: dropped $dropped over-long url(s) to avoid saving broken links")
        }
        return sb.toString().trim()
    }

    /**
     * 入口（阻塞，调用方负责放后台线程；[ingestAsync] 已代劳）。
     *
     * @param rawText 分享过来的正文（可能只是一条 URL，也可能是「标题+链接+一句话」）
     * @param subject 分享方给的标题（Intent.EXTRA_SUBJECT），没有就空
     * @param pkg     分享来源 App 包名（用 [resolveSourcePackage] 取，拿不到就空）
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
        val text = normalize(rawText)
        // 只有一条超过上限的链接时，规范化会把整条丢掉 —— 这跟"没分享文字"不是一回事，要说清楚
        if (text.isBlank()) {
            val tooLong = rawText.isNotBlank() && URL_RE.containsMatchIn(rawText)
            return Result.Skipped(
                if (tooLong) "分享内容只有超长链接（超过 $MAX_TEXT 字上限），已整条丢弃，未保存半截链接"
                else "没有可保存的文字（只有图片或空内容）"
            )
        }
        if (!CapturePrefs.enabled(app)) return Result.Skipped("采集总开关已关闭")

        val db = try {
            InboxDatabase(app)
        } catch (t: Throwable) {
            Log.e(TAG, "open db failed", t)
            return Result.Failed("打不开本地库：${t.message ?: t.javaClass.simpleName}")
        }
        try {
            val now = System.currentTimeMillis()
            // 去重：同一段内容重复分享（手滑点两次、分享完又点一次）只记一条
            val dup = runCatching { db.findRecentShareId(text, now - DEDUPE_WINDOW_MS) }.getOrNull()
            if (dup != null && dup > 0) {
                Log.i(TAG, "duplicate share ignored, existing id=$dup")
                return Result.Duplicate(dup)
            }

            val shownLabel = label.ifBlank { SOURCE_LABEL }

            // 视频链接：只识别、不抓取（本工程无取时长/字幕/音轨能力）
            val video = VideoLinks.firstVideo(text)
            if (video != null) {
                val (url, kind) = video
                val rec = InboxRecord(
                    source = InboxRecord.SOURCE_LINK,
                    packageName = pkg,
                    appLabel = shownLabel,
                    title = "视频链接·${kind.label}",
                    text = text,
                    receivedAt = now,
                    pendingExtract = 1,
                    url = url,
                    summary = "[${kind.label}视频·仅记录未抓取] 时长未探测，未取字幕/音轨；要内容请让助理明确处理",
                )
                val id = db.insert(rec)
                if (id <= 0) return Result.Failed("写入本地库失败")
                CapturePrefs.recordInserted(app, pkg, shownLabel, rec.title, rec.text.take(40))
                // 只跑本地分类（SOURCE_LINK 不联网），让条目在记忆/检索里有可读备注
                if (CapturePrefs.autoExtract(app)) ExtractPipeline.trigger(app)
                return Result.Video(url, kind, id)
            }

            // 普通网页链接：交给 LinkExtractor（隐私闸门 + 摘要 + 流水线都在它里面）
            if (LinkExtractor.hasUrl(text)) {
                val urls = countUrls(text)
                val sensitive = runCatching { LinkExtractor.isSensitive(text) }.getOrDefault(false)
                // handle 的 insert 是同步的，抓取在它自己的线程里跑，这里拿到时条目已经在库里
                LinkExtractor.handle(
                    app, text,
                    onToast = { msg -> Log.i(TAG, "link: $msg") },
                    pkg = pkg, label = shownLabel, title = subject,
                )
                CapturePrefs.recordInserted(app, pkg, shownLabel, subject.trim().ifBlank { "链接" }, text.take(40))
                return Result.Link(urls = urls, sensitive = sensitive)
            }

            val rec = InboxRecord(
                source = InboxRecord.SOURCE_SHARE,
                packageName = pkg,
                appLabel = shownLabel,
                title = subject.trim().ifBlank { SOURCE_LABEL },
                text = text,
                receivedAt = now,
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
            return Result.Failed("保存分享失败：${t.message ?: t::class.java.simpleName}")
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

    // ==================== 来源识别 ====================

    /**
     * 分享发起方包名。
     *
     * 注意：**`intent.`package`` 是"目标组件约束"字段，不是发起方** —— 拿它当来源会把
     * 每次分享都记成自己或记成空，属于伪造来源。这里按 Android 支持的顺序取：
     * 1. [Activity.getReferrer]：分享时系统会带 `android-app://<发起方包名>`；
     * 2. [Activity.getCallingPackage]（API 22+，34 起标记 deprecated 但仍可用）；
     * 3. 都拿不到 → 返回空串（调用方落"分享"这个中性来源，不编造）。
     */
    @Suppress("DEPRECATION")
    fun resolveSourcePackage(activity: Activity): String {
        val fromRef = runCatching { activity.referrer?.toString().orEmpty() }
            .getOrDefault("")
            .removePrefix("android-app://")
            .substringBefore('/')
            .substringBefore('?')
            .trim()
        if (fromRef.isNotBlank() && fromRef.contains('.') && fromRef != activity.packageName) return fromRef

        val calling = runCatching { activity.callingPackage }.getOrNull().orEmpty().trim()
        if (calling.isNotBlank() && calling != activity.packageName) return calling
        return ""
    }

    /** 包名 → 应用显示名；取不到返回空串（由调用方落 [SOURCE_LABEL]）。 */
    fun labelOf(ctx: Context, pkg: String): String {
        if (pkg.isBlank()) return ""
        return runCatching {
            val pm = ctx.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault("")
    }

    private fun countUrls(text: String): Int = URL_RE.findAll(text).count()
}
