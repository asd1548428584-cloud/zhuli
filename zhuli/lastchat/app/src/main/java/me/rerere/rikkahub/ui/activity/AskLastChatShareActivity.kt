package me.rerere.rikkahub.ui.activity

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.highlight.Highlighter
import me.rerere.highlight.LocalHighlighter
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.share.ResolvedSharePayload
import me.rerere.rikkahub.share.resolveSharePayload
import me.rerere.rikkahub.share.toRawSharePayload
import me.rerere.rikkahub.ui.components.textselection.TextSelectionSheet
import me.rerere.rikkahub.ui.components.ui.AppToasterHost
import me.rerere.rikkahub.ui.components.ui.rememberAppToasterState
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.RikkahubTheme
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel

/**
 * 「划词/分享提问」入口。
 *
 * 批次5 D2/D3：
 * - 入库用**原始正文**（[ShareEntry]），不再用解析后的 `payload.text`；
 * - `onCreate` / `onNewIntent` 共用一个处理入口，同一 Intent 只处理一次；
 * - 连续收到多次分享时，入库各记各的（收件箱不丢），界面上展示最后一次 ——
 *   这个 Activity 本身就是"一次性提问面板"，不是列表。
 */
/**
 * `open` 仅用于让 JVM 测试子类替换 [present]：Activity 本身仍按原样注册与使用。
 */
open class AskLastChatShareActivity : ComponentActivity() {
    private val highlighter by inject<Highlighter>()
    private val settingsStore by inject<SettingsStore>()
    private val viewModel: TextSelectionVM by viewModel()

    /** 面板只搭一次；第二次分享只更新输入内容，不重复 setContent。 */
    private var uiReady = false

    /**
     * 每次分享的序号（批次5 补强）。
     *
     * 连续分享 A、B 时，A 的附件复制可能比 B 慢；如果谁最后完成谁写 UI，
     * 输入框就会停在 A（旧内容）。这里给每次分享编号，**只有仍然是最新一次的结果才允许更新 UI**，
     * 收件箱不受影响（每份都独立入库）。
     */
    private val updateGate = ShareUpdateGate()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShare(intent)
    }

    private fun handleShare(incoming: Intent) {
        if (incoming.getBooleanExtra(EXTRA_SHARE_HANDLED, false)) return
        incoming.putExtra(EXTRA_SHARE_HANDLED, true)

        val raw = incoming.toRawSharePayload()
        android.util.Log.i(
            "zhuli.share",
            "share activity received: textLen=${raw.text.length} subject=${raw.subject != null} " +
                "streams=${raw.streamUris.size} mime=${raw.mimeType}",
        )
        if (!raw.hasContent()) {
            if (!uiReady) finish()
            return
        }

        // 1) 入库：原始正文（含 URL），不依赖本 Activity 存活
        ShareEntry.ingestAsync(this, raw)

        // 2) 展示：解析只做附件复制，不联网；只有最新一次的结果能写 UI
        val seq = updateGate.next()
        lifecycleScope.launch {
            // 附件复制是 IO，不能占着主线程；也让并发分享的完成顺序不再等于到达顺序，
            // 这正是 ShareUpdateGate 要挡住的情况。
            val payload = withContext(Dispatchers.IO) {
                resolveSharePayload(applicationContext, raw)
            }
            if (!updateGate.isLatest(seq)) {
                // 已经被更新的一次分享取代：不覆盖输入框
                return@launch
            }
            if (!payload.hasContent()) {
                if (!uiReady) finish()
                return@launch
            }
            present(payload)
        }
    }

    /**
     * 把一份分享展示到提问面板。
     *
     * 单独抽成可覆盖方法，是为了让 Robolectric 能驱动 onCreate/onNewIntent 的**真实系统路径**：
     * 测试子类替换这里即可观察"哪份分享最终写进输入框"，不必启动 Koin / Firebase / WorkManager。
     */
    internal open fun present(payload: ResolvedSharePayload) {
        viewModel.updateInput(
            QuickAskInputData(
                text = payload.text,
                attachments = payload.attachments.map { attachment ->
                    QuickAskAttachment(
                        uri = attachment.uri,
                        fileName = attachment.fileName,
                        mimeType = attachment.mimeType
                    )
                }
            )
        )

        if (uiReady) return
        uiReady = true
        setContent {
            val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
            val toastState = rememberAppToasterState()

            RikkahubTheme {
                CompositionLocalProvider(
                    LocalSettings provides settings,
                    LocalHighlighter provides highlighter,
                    LocalToaster provides toastState,
                ) {
                    TextSelectionSheet(
                        viewModel = viewModel,
                        onDismiss = { finish() },
                        onContinueInApp = {
                            val continuationData = viewModel.buildContinuationData()
                            val routeIntent =
                                Intent(this@AskLastChatShareActivity, RouteActivity::class.java).apply {
                                    flags =
                                        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                                    putQuickAskContinuationData(continuationData)
                                }
                            startActivity(routeIntent)
                            finish()
                        }
                    )
                    AppToasterHost(state = toastState)
                }
            }
        }
    }
}
