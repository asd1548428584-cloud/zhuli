package me.rerere.rikkahub.ui.activity

import android.app.Activity
import android.content.Context
import android.content.Intent
import com.zhuli.core.ShareIntake
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.share.RawSharePayload
import me.rerere.rikkahub.share.copyShareGrantFlagsFrom
import me.rerere.rikkahub.share.putResolvedSharePayload
import me.rerere.rikkahub.share.resolveSharePayload

/**
 * 标记「这个 Intent 已经被处理过」。
 *
 * `onCreate` 与 `onNewIntent` 共用同一个处理入口后，必须防止同一个 Intent 被处理两遍
 * （那会直接表现为重复入库，只在 10 分钟去重窗口内被偶然挡住，换个内容就露馅）。
 * 标记写在 Intent 自身而不是 Activity 字段：进程内多个入口实例互不干扰。
 */
internal const val EXTRA_SHARE_HANDLED = "me.rerere.rikkahub.extra.SHARE_HANDLED"

/**
 * 分享入口的**统一处理点**（批次5 D2/D3）。
 *
 * 两个分享 Activity（`ShareWithCharacterActivity` / `AskLastChatShareActivity`）的
 * 首次启动、`onNewIntent` 都必须走这里，避免"两套逻辑、两种行为"。
 *
 * 关键口径：
 * 1. 入库用**原始分享正文**（`RawSharePayload.text`），不是 `resolveSharePayload()` 的产物 ——
 *    后者虽然现在已不再改写正文，但语义上仍是"给聊天用的载荷"，不该作为记忆的权威来源；
 * 2. 纯文字 / 普通链接 / 视频链接的分流全部交给 `ShareIntake` 内部判断，
 *    这里不做二次判断，也不发起任何网络请求；
 * 3. 入库走 `ShareIntake` 自己的单线程池，**不挂在 Activity 生命周期上**：
 *    用户分享完立刻退出、或系统回收 Activity，都不会把已经接到的分享丢掉。
 */
internal object ShareEntry {

    /**
     * 把一次分享写进收件箱（同步，供测试与需要结果的调用方使用）。
     *
     * @return 没有可入库内容时返回 null（例如只分享了图片，或调用方已经处理过同一 Intent）
     */
    fun ingest(activity: Activity, raw: RawSharePayload): ShareIntake.Result? {
        val text = shareBodyOf(raw)
        if (text.isBlank()) return null
        val pkg = ShareIntake.resolveSourcePackage(activity)
        val label = ShareIntake.labelOf(activity, pkg)
        return ShareIntake.ingest(
            ctx = activity.applicationContext,
            rawText = text,
            subject = raw.subject.orEmpty(),
            pkg = pkg,
            label = label,
        )
    }

    /** 同上，但立刻返回（Activity 里用这个，别阻塞主线程）。 */
    fun ingestAsync(activity: Activity, raw: RawSharePayload) {
        val text = shareBodyOf(raw)
        if (text.isBlank()) return
        val pkg = ShareIntake.resolveSourcePackage(activity)
        val label = ShareIntake.labelOf(activity, pkg)
        ShareIntake.ingestAsync(
            ctx = activity.applicationContext,
            rawText = text,
            subject = raw.subject.orEmpty(),
            pkg = pkg,
            label = label,
        )
    }

    /** 入库正文：优先原文，原文为空才退回标题（与 `buildResolvedShareText` 同口径）。 */
    fun shareBodyOf(raw: RawSharePayload): String =
        raw.text.ifBlank { raw.subject.orEmpty() }.trim()
}

/**
 * 分享 → 聊天 的路由队列（批次5 D3）。
 *
 * 为什么要队列而不是直接 `lifecycleScope.launch`：
 * - 连续两次分享会各自解析附件（IO），并发跑会互相插队；
 * - `lifecycleScope` 随 Activity 销毁而取消，用户分享完立刻返回上一页，
 *   正在复制附件的协程会被掐掉 —— 附件就没了。
 *
 * 这里用**应用级单消费者**按到达顺序逐个处理：不丢、不并发、不依赖 Activity 存活。
 */
internal object ShareRouting {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Channel<Job>(Channel.UNLIMITED)

    private data class Job(
        val context: Context,
        val incoming: Intent,
        val raw: RawSharePayload,
    )

    init {
        scope.launch {
            for (job in queue) {
                runCatching { deliver(job) }
                    .onFailure { android.util.Log.w("ShareRouting", "deliver share failed", it) }
            }
        }
    }

    /** 排队一次"打开聊天并带上这份分享"。调用方保证 `incoming` 是本次收到的那个 Intent。 */
    fun enqueue(activity: Activity, incoming: Intent, raw: RawSharePayload) {
        queue.trySend(Job(activity.applicationContext, incoming, raw))
    }

    private suspend fun deliver(job: Job) {
        val payload = resolveSharePayload(job.context, job.raw)
        if (!payload.hasContent()) return
        val routeIntent = Intent(job.context, RouteActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            type = payload.mimeType
            putResolvedSharePayload(payload)
            // 附件授权：把原始 Intent 的 grant flags 与 ClipData 一起带过去，否则聊天侧读不到 uri
            copyShareGrantFlagsFrom(job.incoming)
        }
        job.context.startActivity(routeIntent)
    }
}
