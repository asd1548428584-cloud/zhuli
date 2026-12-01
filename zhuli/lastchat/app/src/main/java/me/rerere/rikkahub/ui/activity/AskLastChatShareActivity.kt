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
import kotlinx.coroutines.launch
import me.rerere.highlight.Highlighter
import me.rerere.highlight.LocalHighlighter
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.data.datastore.SettingsStore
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
class AskLastChatShareActivity : ComponentActivity() {
    private val highlighter by inject<Highlighter>()
    private val settingsStore by inject<SettingsStore>()
    private val viewModel: TextSelectionVM by viewModel()

    /** 面板只搭一次；第二次分享只更新输入内容，不重复 setContent。 */
    private var uiReady = false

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
        if (!raw.hasContent()) {
            if (!uiReady) finish()
            return
        }

        // 1) 入库：原始正文（含 URL），不依赖本 Activity 存活
        ShareEntry.ingestAsync(this, raw)

        // 2) 展示：解析只做附件复制，不联网
        lifecycleScope.launch {
            val payload = resolveSharePayload(applicationContext, raw)
            if (!payload.hasContent()) {
                if (!uiReady) finish()
                return@launch
            }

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

            if (uiReady) return@launch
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
}
