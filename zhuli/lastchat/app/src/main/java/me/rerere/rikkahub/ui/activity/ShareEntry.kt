package me.rerere.rikkahub.ui.activity

import android.app.Activity
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.zhuli.core.ShareIntake
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.share.RawSharePayload
import me.rerere.rikkahub.share.copyShareGrantFlagsFrom
import me.rerere.rikkahub.share.putResolvedSharePayload
import me.rerere.rikkahub.share.resolveSharePayload
import java.util.concurrent.atomic.AtomicInteger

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
 * 关键口径：
 * 1. 入库用**原始分享正文**（`RawSharePayload.text`），不是 `resolveSharePayload()` 的产物；
 * 2. 纯文字 / 普通链接 / 视频链接的分流全部交给 `ShareIntake` 内部判断，这里不二次判断、不联网；
 * 3. 入库走 `ShareIntake` 自己的单线程池，**不挂在 Activity 生命周期上**：
 *    用户分享完立刻退出、或系统回收 Activity，都不会把已经接到的分享丢掉。
 */
internal object ShareEntry {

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
 * 「只认最新一次」的闸门（批次5 补强，给 [AskLastChatShareActivity] 用）。
 *
 * 连续分享 A、B 时，A 的附件复制可能比 B 慢。谁最后完成谁写 UI 就会出现"输入框停在旧内容"。
 * 每次分享领一个递增序号，写 UI 前必须确认自己仍是最新 —— 不是就安静退出。
 * 收件箱不受影响：每份分享都独立入库。
 */
internal class ShareUpdateGate {
    private val seq = AtomicInteger(0)

    fun next(): Int = seq.incrementAndGet()

    fun isLatest(token: Int): Boolean = token == seq.get()
}

/**
 * 「打开聊天」的启动器（批次5 补强，替换掉原来的应用级后台队列）。
 *
 * 为什么不能再从后台线程用 ApplicationContext 启动：
 * Android 10（API 29）起限制后台启动 Activity，Android 14 更严。原来的
 * `CoroutineScope(IO) + applicationContext.startActivity()` 在分享 Activity 已经 `finish()`
 * 之后才执行，等于"后台启动"—— 系统可以直接丢弃这次启动，而且**不抛异常**，
 * 表现就是"收件箱有记录，但聊天没打开"。
 *
 * 现在的做法：
 * 1. 启动器**绑在还活着的分享 Activity 上**，用 `Dispatchers.Main.immediate` 在 Activity 线程发起启动；
 * 2. 分享 Activity **不提前 finish** —— 由 [pending] 计数保证所有排队的分享都处理完再 finish，
 *    这样任何一次 `startActivity` 都发生在 Activity 可见（未结束）的时候；
 * 3. 多个分享按到达顺序 `Mutex` 串行启动，不会出现后一个盖掉前一个、或并发启动错序；
 * 4. 附件解析放到 IO，但**启动动作回到主线程**；解析失败只丢附件，不影响正文与启动。
 */
internal class ShareLauncher(private val activity: Activity) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutex = Mutex()
    private val pending = AtomicInteger(0)
    private val main = Handler(Looper.getMainLooper())

    /**
     * 排一次「带着这份分享打开聊天」。
     *
     * @param onAllDone 所有排队项都处理完（无论成功失败）后回调，由调用方决定是否 finish。
     */
    fun launch(incoming: Intent, raw: RawSharePayload, onAllDone: () -> Unit) {
        pending.incrementAndGet()
        scope.launch {
            try {
                mutex.withLock {
                    val payload = withContext(Dispatchers.IO) {
                        runCatching { resolveSharePayload(activity.applicationContext, raw) }
                            .onFailure { t ->
                                android.util.Log.w(TAG, "resolve share failed", t)
                                runCatching {
                                    com.zhuli.core.DiagnosticStore.report(
                                        activity.applicationContext,
                                        com.zhuli.core.DiagnosticStore.Event(
                                            module = "share", kind = "SHARE_ATTACHMENT_FAILED",
                                            message = "分享附件解析失败", throwable = t,
                                            level = com.zhuli.core.DiagnosticStore.Level.WARN,
                                        ),
                                    )
                                }
                            }
                            .getOrNull()
                    }
                    if (payload == null || !payload.hasContent()) {
                        android.util.Log.w(TAG, "share payload empty, skip opening chat")
                        return@withLock
                    }
                    val routeIntent = Intent(activity, RouteActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        type = payload.mimeType
                        putResolvedSharePayload(payload)
                        // 附件授权：原始 Intent 的 grant flags + ClipData 必须跟着走
                        copyShareGrantFlagsFrom(incoming)
                    }
                    // 此刻 activity 仍然存活（调用方保证没提前 finish），属于前台启动，不受后台限制
                    activity.startActivity(routeIntent)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                android.util.Log.e(TAG, "open chat failed", t)
                runCatching {
                    com.zhuli.core.DiagnosticStore.report(
                        activity.applicationContext,
                        com.zhuli.core.DiagnosticStore.Event(
                            module = "share", kind = "SHARE_OPEN_CHAT_FAILED",
                            message = "分享后打开聊天失败", throwable = t,
                        ),
                    )
                }
            } finally {
                if (pending.decrementAndGet() == 0) {
                    // 回到主线程再回调，避免在锁内做 finish 之类的生命周期动作。
                    // 再查一次 pending：post 与执行之间若又收到一次分享，不能提前 finish，
                    // 否则后一次 startActivity 会变成后台启动（正是本次要修的缺陷）。
                    main.post {
                        if (pending.get() == 0) runCatching { onAllDone() }
                    }
                }
            }
        }
    }

    /** Activity 销毁时收尾：未启动的分享不再尝试（收件箱已经写完了）。 */
    fun cancel() {
        runCatching { scope.cancel() }
    }

    private companion object {
        const val TAG = "ShareLauncher"
    }
}
