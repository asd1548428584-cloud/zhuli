package com.zhuli.core

import android.content.Context
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 崩溃恢复记录（批次5 收尾）。
 *
 * 关键约束：
 * 1. **不吞异常**：本 handler 记完标记后一定把异常交给链上的下一个 handler（最终是系统默认），
 *    崩溃表现（进程退出、系统弹窗）与未安装本模块时完全一致；
 * 2. **避免二次崩溃**：崩溃线程上只做"一次文件写入 + 委托"，不碰 Koin / Room / SQLite /
 *    WorkManager / Compose —— 那些可能在崩溃时正处于坏状态。所有操作 AtomicBoolean 防重入 + try-catch 全包；
 * 3. **下次启动补记**：启动时读标记 → 写进 [DiagnosticStore]（此时 DB/Koin 已就绪）→ 删除标记。
 *
 * 能力边界（不能夸大）：本机制只能捕获**未捕获异常**，即 Java 层 UncaughtException。
 * ANR、系统低内存强杀、进程被第三方杀死、断电等**不会**走 UEH，无法可靠记录；
 * 诊断页对此有明确文案，不伪造"捕获了 ANR"。
 */
object CrashRecovery {
    private const val DIR = "crash"
    private const val PENDING = "pending.crash"
    private const val MAX_STACK_CHARS = 3000
    private val guard = AtomicBoolean(false)
    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault())

    /** 在现有 UEH 之前安装，使本 handler 先于系统默认 handler 执行。 */
    fun install(app: Context) {
        runCatching {
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                runCatching { onCrash(app.applicationContext, thread, throwable) }
                previous?.uncaughtException(thread, throwable)
            }
        }
    }

    /** UEH 内调用：只写标记文件，绝不碰 DB / Koin。 */
    private fun onCrash(app: Context, thread: Thread, t: Throwable) {
        if (!guard.compareAndSet(false, true)) return
        try {
            val d = File(app.filesDir, DIR)
            if (!d.exists() && !d.mkdirs()) return
            val sw = java.io.StringWriter()
            t.printStackTrace(java.io.PrintWriter(sw))
            val stack = sw.toString().takeLast(MAX_STACK_CHARS)
            val body = buildString {
                append("at=").append(System.currentTimeMillis()).append('\n')
                append("thread=").append(safeLine(thread.name)).append('\n')
                append("type=").append(safeLine(t.javaClass.name)).append('\n')
                append("message=").append(safeLine(DiagnosticStore.sanitize(t.message ?: ""))).append('\n')
                append("stack=").append(DiagnosticStore.sanitize(stack).replace('\n', ' ')).append('\n')
            }
            FileWriter(File(d, PENDING), false).use { it.write(body) }
            // 同步落一份人类可读崩溃文件（复用既有设施）
            runCatching { ZhuliLog.recordCrash(t, "uncaught:${thread.name}") }
        } catch (_: Throwable) {
            // 记录失败也不能改变崩溃行为
        } finally {
            guard.set(false)
        }
    }

    /**
     * 启动时补记上次崩溃。必须在 Koin 与 DB 就绪后调用（建议放在 IO 线程）。
     * @return 是否确实补记了一条
     */
    fun recoverIfNeeded(app: Context): Boolean {
        val d = File(app.applicationContext.filesDir, DIR)
        val marker = File(d, PENDING)
        if (!marker.exists()) return false
        // 先删标记再写库：即使写库失败也不会每次启动都重复补记
        val raw = try { marker.readText() } catch (_: Throwable) { "" }
        runCatching { marker.delete() }
        if (raw.isBlank()) return false
        val at = raw.lineSequence().firstOrNull { it.startsWith("at=") }
            ?.removePrefix("at=")?.toLongOrNull() ?: System.currentTimeMillis()
        val thread = raw.lineSequence().firstOrNull { it.startsWith("thread=") }?.removePrefix("thread=").orEmpty()
        val type = raw.lineSequence().firstOrNull { it.startsWith("type=") }?.removePrefix("type=").orEmpty()
        val message = raw.lineSequence().firstOrNull { it.startsWith("message=") }?.removePrefix("message=").orEmpty()
        val stack = raw.lineSequence().firstOrNull { it.startsWith("stack=") }?.removePrefix("stack=").orEmpty()

        val event = DiagnosticStore.Event(
            module = "crash",
            kind = "APP_CRASH",
            level = DiagnosticStore.Level.ERROR,
            message = "上次异常退出（线程 $thread）：${type}: $message",
            throwable = null,
            refId = "crash@$at",
            status = DiagnosticStore.Status.PENDING,
            at = at,
        )
        // 堆栈已脱敏且写进 message 会超长；单独用 reportSync 写一条带 stack 的记录
        val id = DiagnosticStore.reportSync(app, event)
        if (id >= 0 && stack.isNotBlank()) {
            // stack 已随崩溃落盘在 crash-*.txt（ZhuliLog.recordCrash），这里不重复堆积
            runCatching { ZhuliLog.i("zhuli.diag", "crash recovered id=$id stack chars=${stack.length}") }
        }
        return id >= 0
    }

    private fun safeLine(s: String): String = s.replace('\r', ' ').replace('\n', ' ').take(200)
}
