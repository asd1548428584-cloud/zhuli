package me.rerere.rikkahub.ui.activity

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import me.rerere.rikkahub.share.toRawSharePayload

/**
 * 「分享给角色」入口。
 *
 * 批次5 D3：`onCreate` 与 `onNewIntent` 走**同一个** [handleShare]，
 * 并用 Intent 上的标记保证同一个 Intent 只处理一次（避免 onCreate/onNewIntent 重复入库）。
 *
 * 这里不再自己解析附件、也不再抓取网页：入库交给 [ShareEntry]，
 * 打开聊天交给 [ShareRouting]（应用级串行队列，Activity 立刻 finish 也不会丢）。
 */
class ShareWithCharacterActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // 必须 setIntent：否则后面的 getIntent() 还是旧的那个，二次分享会读到上一次的内容
        setIntent(intent)
        handleShare(intent)
    }

    // internal 而不是 private：Robolectric 用例要直接驱动"第二次分享"这个路径
    internal fun handleShare(incoming: Intent) {
        if (incoming.getBooleanExtra(EXTRA_SHARE_HANDLED, false)) return
        incoming.putExtra(EXTRA_SHARE_HANDLED, true)

        val raw = incoming.toRawSharePayload()
        if (!raw.hasContent()) {
            finish()
            return
        }

        // 1) 先入库（原始正文，含 URL）：走 ShareIntake 自己的线程池，不随 Activity 销毁而取消
        ShareEntry.ingestAsync(this, raw)

        // 2) 再排队打开聊天：串行、按到达顺序，附件授权随 Intent 一起带过去
        ShareRouting.enqueue(this, incoming, raw)

        finish()
    }
}
