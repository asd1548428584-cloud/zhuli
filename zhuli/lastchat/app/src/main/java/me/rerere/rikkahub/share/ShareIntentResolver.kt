package me.rerere.rikkahub.share

import android.content.Intent
import android.net.Uri
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import me.rerere.rikkahub.data.repository.ChatAttachmentManager
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.getFileMimeType
import me.rerere.rikkahub.utils.getFileNameFromUri

private const val TAG = "ShareIntentResolver"

private const val SHARE_PERMISSION_FLAGS =
    Intent.FLAG_GRANT_READ_URI_PERMISSION or
        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
        Intent.FLAG_GRANT_PREFIX_URI_PERMISSION

internal const val EXTRA_RESOLVED_SHARE_PAYLOAD = "me.rerere.rikkahub.extra.RESOLVED_SHARE_PAYLOAD"

@Serializable
internal data class ShareAttachment(
    val uri: String,
    val fileName: String,
    val mimeType: String? = null,
)

@Serializable
internal data class ResolvedSharePayload(
    val text: String = "",
    val mimeType: String? = null,
    val attachments: List<ShareAttachment> = emptyList(),
) {
    fun hasContent(): Boolean {
        return text.isNotBlank() || attachments.isNotEmpty()
    }

    fun attachmentUris(): List<String> {
        return attachments.map { it.uri }
    }
}

internal data class RawSharePayload(
    val text: String = "",
    val subject: String? = null,
    val mimeType: String? = null,
    val streamUris: List<String> = emptyList(),
) {
    fun hasContent(): Boolean {
        return text.isNotBlank() || !subject.isNullOrBlank() || streamUris.isNotEmpty()
    }
}

internal fun buildRawSharePayload(
    text: String?,
    subject: String?,
    mimeType: String?,
    streamUris: List<String>,
): RawSharePayload {
    return RawSharePayload(
        text = text.orEmpty(),
        subject = subject?.takeIf { it.isNotBlank() },
        mimeType = mimeType?.takeIf { it.isNotBlank() },
        streamUris = streamUris
            .map(String::trim)
            .filter(String::isNotBlank)
            .distinct()
    )
}

internal fun buildResolvedShareText(text: String, subject: String?): String {
    return text.ifBlank { subject.orEmpty() }
}

internal fun combineSharedStreamUris(
    singleStreamUri: String?,
    multipleStreamUris: List<String>,
    clipDataUris: List<String>,
): List<String> {
    return buildList {
        singleStreamUri?.takeIf { it.isNotBlank() }?.let(::add)
        addAll(multipleStreamUris.filter { it.isNotBlank() })
        addAll(clipDataUris.filter { it.isNotBlank() })
    }.distinct()
}

internal fun Intent?.toRawSharePayload(): RawSharePayload {
    if (this == null) {
        return RawSharePayload()
    }

    val sharedText = runCatching {
        getStringExtra(Intent.EXTRA_TEXT)
            ?: getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
            ?: getStringExtra(Intent.EXTRA_HTML_TEXT)
            ?: ""
    }.getOrElse {
        android.util.Log.w(TAG, "Failed to parse shared text extra", it)
        ""
    }
    val sharedSubject = runCatching {
        getStringExtra(Intent.EXTRA_SUBJECT)?.takeIf { it.isNotBlank() }
    }.getOrElse {
        android.util.Log.w(TAG, "Failed to parse shared subject extra", it)
        null
    }
    val streamUris = runCatching {
        val clipDataUris = buildList {
            clipData?.let { clip ->
                for (index in 0 until clip.itemCount) {
                    clip.getItemAt(index).uri?.toString()?.let(::add)
                }
            }
        }
        combineSharedStreamUris(
            singleStreamUri = runCatching {
                @Suppress("DEPRECATION")
                getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.toString()
                    ?: getStringExtra(Intent.EXTRA_STREAM)
            }.getOrNull(),
            multipleStreamUris = runCatching {
                @Suppress("DEPRECATION")
                getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                    ?.map(Uri::toString)
                    .orEmpty()
            }.getOrDefault(emptyList()),
            clipDataUris = clipDataUris
        )
    }.getOrElse {
        android.util.Log.w(TAG, "Failed to parse shared stream extras", it)
        emptyList()
    }

    return buildRawSharePayload(
        text = sharedText,
        subject = sharedSubject,
        mimeType = type,
        streamUris = streamUris
    )
}

/**
 * 解析用户主动分享的内容：**复制附件 + 原样保留正文**，不做任何网络请求。
 *
 * 批次5 D1/D2 修复说明：
 * 这里原来会调用 `scrapeWebsiteShare()`，对分享文本里的第一个 URL 直接发起 HTTP GET
 * （或走配置的第三方 scraper），然后把该 URL 从正文里 `replace` 掉、把抓取结果挂成 markdown 附件。
 * 后果有两个，都是实测确认过的：
 *
 * 1. **隐私**：抓取发生在 `LinkExtractor` 的敏感链接判定之前 —— 带 `token`/`auth` 的私有链接
 *    会被提前发出去，"敏感链接只存不抓"的规则形同虚设；
 * 2. **功能**：URL 被从正文里删掉，导致（a）B 站等视频链接无法被 `VideoLinks` 识别，
 *    （b）普通网页链接无法进入 `LinkExtractor`，（c）抓取失败时正文可能被清空，用户分享被静默丢弃。
 *
 * 现在这儿**只做本地操作**（复制附件、保留原始正文），网页抓取统一由
 * `ShareIntake → LinkExtractor` 负责 —— 那里有 `PrivacyRouter` 闸门和敏感链接判定，
 * 且全链路只抓一次。视频链接由 `VideoLinks` 识别，不进入网页抓取。
 *
 * 本函数保留 `settingsStore` / `httpClient` 之外的旧调用形态已被移除：不再有"解析期网络"这条路径。
 */
internal suspend fun resolveSharePayload(
    context: android.content.Context,
    rawSharePayload: RawSharePayload,
): ResolvedSharePayload = withContext(Dispatchers.IO) {
    // 附件复制失败不能连累正文：逐个 try，失败的只是少一个附件
    val copiedAttachments = rawSharePayload.streamUris.mapNotNull { rawUri ->
        runCatching { context.copyShareAttachment(rawUri, rawSharePayload.mimeType) }
            .onFailure { android.util.Log.w(TAG, "copy share attachment failed: $rawUri", it) }
            .getOrNull()
    }
    ResolvedSharePayload(
        text = buildResolvedShareText(rawSharePayload.text, rawSharePayload.subject),
        mimeType = rawSharePayload.mimeType,
        attachments = copiedAttachments,
    )
}

internal fun Intent.putResolvedSharePayload(payload: ResolvedSharePayload) {
    putExtra(EXTRA_RESOLVED_SHARE_PAYLOAD, JsonInstant.encodeToString(payload))
}

internal fun Intent.readResolvedSharePayload(): ResolvedSharePayload? {
    val rawPayload = getStringExtra(EXTRA_RESOLVED_SHARE_PAYLOAD) ?: return null
    return runCatching {
        JsonInstant.decodeFromString<ResolvedSharePayload>(rawPayload)
    }.getOrElse {
        android.util.Log.w(TAG, "Failed to decode resolved share payload", it)
        null
    }
}

internal fun Intent.copyShareGrantFlagsFrom(source: Intent) {
    addFlags(source.flags and SHARE_PERMISSION_FLAGS)
    clipData = source.clipData
}

private suspend fun android.content.Context.copyShareAttachment(
    rawUri: String,
    fallbackMimeType: String?,
): ShareAttachment? {
    val sourceUri = rawUri.toUri()
    val copiedUri = ChatAttachmentManager.importChatFile(
        uri = sourceUri,
        fileNameHint = getFileNameFromUri(sourceUri),
        mimeHint = getFileMimeType(sourceUri) ?: fallbackMimeType,
    )?.uri ?: return null
    return ShareAttachment(
        uri = copiedUri.toString(),
        fileName = getFileNameFromUri(sourceUri) ?: "file",
        mimeType = getFileMimeType(sourceUri) ?: fallbackMimeType
    )
}
