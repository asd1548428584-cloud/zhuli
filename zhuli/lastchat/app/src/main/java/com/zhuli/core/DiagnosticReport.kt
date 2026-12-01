package com.zhuli.core

import android.content.Context
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 诊断报告生成（批次5 收尾）。
 *
 * 纯数据转换：输入 [DiagnosticStore.Record] 列表 + 环境信息，输出**已脱敏**的文本 / JSON。
 * 所有字段都来自 DiagnosticStore（写入时已脱敏），这里再兜一层 [DiagnosticStore.sanitize]，
 * 确保导出文件不含聊天正文 / 短信 / 联系人 / 密钥 / URL 敏感参数。
 *
 * 报告必须可读：开头有"这是什么、怎么读"的说明，不是一堆裸堆栈。
 */
object DiagnosticReport {

    enum class Range(val hours: Long, val label: String) {
        H24(24, "最近 24 小时"),
        D3(72, "最近 3 天"),
        D7(168, "最近 7 天"),
    }

    data class Environment(
        val appVersion: String,
        val versionCode: Int,
        val osVersion: String,
        val device: String,
        val privacyMode: String,
        val captureEnabled: Boolean,
    )

    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    /** 文本报告：给人看，带解释。 */
    fun toText(
        records: List<DiagnosticStore.Record>,
        env: Environment,
        range: Range,
        now: Long = System.currentTimeMillis(),
    ): String = buildString {
        appendLine("=== zhuli 问题与运行诊断报告 ===")
        appendLine("生成时间：${fmt.format(Date(now))}")
        appendLine("范围：${range.label}")
        appendLine()
        appendLine("【怎么读这份报告】")
        appendLine("本文件只记录应用运行时的技术故障元数据（模块、级别、错误类型、脱敏后的错误文本与堆栈），")
        appendLine("不含聊天正文、短信正文、联系人、位置、媒体内容或密钥。URL 已去掉参数，敏感串已替换为占位符。")
        appendLine("「严重」= 会影响功能完成的错误；「警告」= 功能降级但仍可用；「待排查」= 尚未确认已恢复。")
        appendLine()
        appendLine("【环境信息】")
        appendLine("应用版本：${env.appVersion} (${env.versionCode})")
        appendLine("系统版本：${env.osVersion}")
        appendLine("设备：${env.device}")
        appendLine("隐私模式：${env.privacyMode}；采集开关：${if (env.captureEnabled) "开" else "关"}")
        appendLine()
        appendLine("【能力边界】")
        appendLine("本模块通过未捕获异常处理器记录 Java 层崩溃，并在下次启动时补记。")
        appendLine("ANR（应用无响应）、系统低内存强杀、进程被第三方终止、断电等情况不会触发该处理器，无法可靠记录。")
        appendLine()
        appendLine("【问题摘要】")
        appendLine("问题条数：${records.size}；严重（ERROR）：${records.count { it.level == "ERROR" }}")
        if (records.isEmpty()) {
            appendLine("该范围内没有记录到问题。")
        } else {
            val byModule = records.groupBy { it.module }.mapValues { it.value.size }
            appendLine("按模块：" + byModule.entries.sortedByDescending { it.value }
                .joinToString("、") { "${it.key} ${it.value} 条" })
        }
        appendLine()
        appendLine("【问题明细】（按时间倒序）")
        records.forEachIndexed { idx, r ->
            appendLine("--- #${idx + 1} ${r.level} / ${r.module} / ${r.kind} ---")
            appendLine("发生时间：${fmt.format(Date(r.at))}${if (r.lastAt != r.at) "（最近一次 ${fmt.format(Date(r.lastAt))}）" else ""}")
            appendLine("状态：${r.status}；已发生 ${r.occurrences} 次；重试 ${r.retries} 次")
            if (r.refId.isNotBlank()) appendLine("关联 ID：${DiagnosticStore.sanitize(r.refId)}")
            appendLine("原因：${DiagnosticStore.sanitize(r.message)}")
            if (r.resolution.isNotBlank()) appendLine("处理结果：${DiagnosticStore.sanitize(r.resolution)}")
            if (r.stack.isNotBlank()) {
                appendLine("堆栈（脱敏）：")
                appendLine(DiagnosticStore.sanitize(r.stack).take(3000))
            }
            appendLine()
        }
        appendLine("—— 报告结束 ——")
    }

    /** JSON 报告：给工具解析。同样全量脱敏。 */
    fun toJson(
        records: List<DiagnosticStore.Record>,
        env: Environment,
        range: Range,
        now: Long = System.currentTimeMillis(),
    ): String {
        val obj = buildJsonObject {
            put("type", "zhuli-diagnostic-report")
            put("generatedAt", now)
            put("range", range.name)
            put("rangeLabel", range.label)
            put("note", "只含技术故障元数据与脱敏文本；不含聊天/短信/联系人/位置/媒体/密钥；ANR 与系统强杀无法可靠捕获")
            put("environment", buildJsonObject {
                put("appVersion", DiagnosticStore.sanitize(env.appVersion))
                put("versionCode", env.versionCode)
                put("osVersion", DiagnosticStore.sanitize(env.osVersion))
                put("device", DiagnosticStore.sanitize(env.device))
                put("privacyMode", DiagnosticStore.sanitize(env.privacyMode))
                put("captureEnabled", env.captureEnabled)
            })
            put("summary", buildJsonObject {
                put("count", records.size)
                put("severe", records.count { it.level == "ERROR" })
            })
            put("items", buildJsonArray {
                records.forEach { r ->
                    add(buildJsonObject {
                        put("at", r.at)
                        put("lastAt", r.lastAt)
                        put("module", DiagnosticStore.sanitize(r.module))
                        put("level", r.level)
                        put("kind", DiagnosticStore.sanitize(r.kind))
                        put("message", DiagnosticStore.sanitize(r.message))
                        put("stack", DiagnosticStore.sanitize(r.stack).take(3000))
                        put("refId", DiagnosticStore.sanitize(r.refId))
                        put("status", r.status)
                        put("retries", r.retries)
                        put("occurrences", r.occurrences)
                        put("resolution", DiagnosticStore.sanitize(r.resolution))
                    })
                }
            })
        }
        return json.encodeToString(obj)
    }

    /** 从 Application Context 读取环境信息（只取版本/系统，不取任何用户数据）。 */
    fun environment(context: Context): Environment {
        val app = context.applicationContext
        val pkg = try {
            app.packageManager.getPackageInfo(app.packageName, 0)
        } catch (_: Throwable) { null }
        @Suppress("DEPRECATION")
        val code = pkg?.versionCode ?: 0
        val name = pkg?.versionName ?: ""
        val privacyMode = try {
            com.zhuli.core.AssistantPrefs.privacyModeLabel(app)
        } catch (_: Throwable) { "未知" }
        return Environment(
            appVersion = name,
            versionCode = code,
            osVersion = "Android ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})",
            device = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}",
            privacyMode = privacyMode,
            captureEnabled = try { CapturePrefs.enabled(app) } catch (_: Throwable) { false },
        )
    }
}
