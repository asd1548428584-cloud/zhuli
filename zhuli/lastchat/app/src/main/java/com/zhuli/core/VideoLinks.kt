package com.zhuli.core

/**
 * 视频链接识别（批次5 修复 P1）。
 *
 * **只做识别，不做抓取。** 工程里目前**没有**视频链路：
 * - `PrivacyRouter.Task.VIDEO` 只是隐私分类枚举，没有任何实现；
 * - 本地 STT（sherpa）与云端 `/audio/transcriptions` 都是"已有音频文件"的转写，
 *   没有"从视频链接取音轨/字幕"的能力（无 bilibili/YouTube API，无 yt-dlp）。
 *
 * 所以这里的作用是**分流**：认出是视频链接后，不把它交给 [LinkExtractor] 的通用网页摘要
 * （那会把播放页 HTML 当文章读，摘要出来一堆导航栏文字，纯噪音），而是在收件箱里留一条
 * 明确的「待处理」记录 —— 用户知道它被记下了，也知道为什么没有内容。
 *
 * 产品规则（已确定，未来实现时按此执行，本轮不伪造）：
 * - B 站链接先取时长；≤10 分钟才尝试字幕，无字幕再考虑本地 ASR；
 * - >10 分钟只取标题，不抓整段音轨、不做完整转写；
 * - 字幕是临时数据，不写入长期记忆原文。
 */
object VideoLinks {

    enum class Kind(val label: String) {
        BILIBILI("B站"),
        YOUTUBE("YouTube"),
        CN_VIDEO("视频站"),
        NONE(""),
    }

    /** 域名 → 类型。子域名用 `endsWith(".$host")` 匹配，避免 `evilbilibili.com` 命中。 */
    private val HOSTS: List<Pair<String, Kind>> = listOf(
        "bilibili.com" to Kind.BILIBILI,
        "b23.tv" to Kind.BILIBILI,
        "bili2233.cn" to Kind.BILIBILI,
        "youtube.com" to Kind.YOUTUBE,
        "youtu.be" to Kind.YOUTUBE,
        "douyin.com" to Kind.CN_VIDEO,
        "iesdouyin.com" to Kind.CN_VIDEO,
        "kuaishou.com" to Kind.CN_VIDEO,
        "ixigua.com" to Kind.CN_VIDEO,
        "v.qq.com" to Kind.CN_VIDEO,
        "youku.com" to Kind.CN_VIDEO,
        "iqiyi.com" to Kind.CN_VIDEO,
        "mgtv.com" to Kind.CN_VIDEO,
    )

    private val URL_RE = Regex("https?://[^\\s\"<>\\\\]+", RegexOption.IGNORE_CASE)

    /** 单个 URL 的类型（不是视频返回 [Kind.NONE]）。 */
    fun kindOf(url: String): Kind {
        val host = hostOf(url) ?: return Kind.NONE
        for ((suffix, kind) in HOSTS) {
            if (host == suffix || host.endsWith(".$suffix")) return kind
        }
        return Kind.NONE
    }

    /** 这段文本里第一条视频链接；没有返回 null。 */
    fun firstVideo(text: String): Pair<String, Kind>? {
        for (m in URL_RE.findAll(text)) {
            val url = m.value.trimEnd('.', ',', '，', '。', ')', '）', ']', '】', '"', '\'')
            val kind = kindOf(url)
            if (kind != Kind.NONE) return url to kind
        }
        return null
    }

    private fun hostOf(url: String): String? {
        val noScheme = url.substringAfter("://", "")
        if (noScheme.isEmpty()) return null
        val hostPort = noScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        val host = hostPort.substringBefore(':').lowercase()
        return host.ifBlank { null }
    }
}
