package me.rerere.rikkahub.ui.activity

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import me.rerere.rikkahub.share.toRawSharePayload

/**
 * 「分享给角色」入口。
 *
 * 批次5 D3：`onCreate` 与 `onNewIntent` 走**同一个** [handleShare]，
 * 用 Intent 上的 [EXTRA_SHARE_HANDLED] 保证同一 Intent 只处理一次。
 *
 * 批次5 补强：不再在 `finish()` 之后用后台线程启动聊天（Android 10+ 会静默拒绝后台启动，
 * 表现为"收件箱有记录但聊天没打开"）。现在由 [ShareLauncher] 在**本 Activity 仍存活**时、
 * 在主线程串行启动聊天，全部排队的分享处理完才 finish。
 */
class ShareWithCharacterActivity : ComponentActivity() {

    private lateinit var launcher: ShareLauncher

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launcher = ShareLauncher(this)
        handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // 必须 setIntent：否则后面的 getIntent() 还是旧的那个，二次分享会读到上一次的内容
        setIntent(intent)
        handleShare(intent)
    }

    override fun onDestroy() {
        launcher.cancel()
        super.onDestroy()
    }

    // internal 而不是 private：Robolectric 用例要覆盖"第二次分享"这条路径
    internal fun handleShare(incoming: Intent) {
        if (incoming.getBooleanExtra(EXTRA_SHARE_HANDLED, false)) return
        incoming.putExtra(EXTRA_SHARE_HANDLED, true)

        val raw = incoming.toRawSharePayload()
        // 首次安装排查用：哪怕后面什么都没做成，也先留下"确实收到了这次分享"的痕迹
        android.util.Log.i(
            "zhuli.share",
            "share activity received: textLen=${raw.text.length} subject=${raw.subject != null} " +
                "streams=${raw.streamUris.size} mime=${raw.mimeType}",
        )
        if (!raw.hasContent()) {
            finish()
            return
        }

        // 1) 先入库（原始正文，含 URL）：走 ShareIntake 自己的线程池，不随 Activity 销毁而取消
        ShareEntry.ingestAsync(this, raw)

        // 2) 再串行打开聊天；等所有排队项处理完才 finish（保证启动发生在 Activity 存活期间）
        launcher.launch(incoming, raw) { finish() }
    }
}
