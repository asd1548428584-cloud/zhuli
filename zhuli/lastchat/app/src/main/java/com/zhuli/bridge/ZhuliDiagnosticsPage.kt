package com.zhuli.bridge

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.zhuli.core.DiagnosticReport
import com.zhuli.core.DiagnosticStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 「问题与运行诊断」页（批次5 收尾）。
 *
 * 服务于真实用户体验阶段：连续用几天后能快速看到"哪里出过错、能不能恢复、怎么把诊断发给别人"。
 * 风格完全沿用 [ZhuliScaffold] / [ZhuliUi] 组件，不新造视觉体系。
 * 数据全部来自 [DiagnosticStore]（写入时已脱敏），导出前由 [DiagnosticReport] 再脱敏一次。
 */
@Composable
fun ZhuliDiagnosticsScreen() {
    val context = LocalContext.current
    val app = context.applicationContext
    val scope = rememberCoroutineScope()

    var tick by remember { mutableIntStateOf(0) }
    var moduleFilter by remember { mutableStateOf("全部") }
    var detail by remember { mutableStateOf<DiagnosticStore.Record?>(null) }
    var showFeedback by remember { mutableStateOf(false) }
    var showExport by remember { mutableStateOf(false) }

    val records by produceState<List<DiagnosticStore.Record>>(initialValue = emptyList(), tick) {
        value = withContext(Dispatchers.IO) { DiagnosticStore.recent(app, 500) }
    }
    val stats by produceState(initialValue = DiagnosticStore.Stats(0, 0, 0, 0, 0), tick) {
        value = withContext(Dispatchers.IO) { DiagnosticStore.stats(app) }
    }
    val modules = remember(records) { listOf("全部") + records.map { it.module }.distinct().sorted() }
    val shown = remember(records, moduleFilter) {
        if (moduleFilter == "全部") records else records.filter { it.module == moduleFilter }
    }
    val refresh = { tick++ }

    ZhuliScaffold(
        title = "问题与运行诊断",
        subtitle = "本地记录 · 不上传 · 只存脱敏的技术信息",
        actions = {
            TextButton(onClick = { showFeedback = true }) { Text("提交体验问题") }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(
                start = ZhuliStyle.ScreenPadding, end = ZhuliStyle.ScreenPadding,
                top = 4.dp, bottom = 28.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(ZhuliStyle.Gap),
        ) {
            item {
                ZhuliHero(
                    eyebrow = "运行健康",
                    title = if (stats.severe == 0) "暂无严重问题" else "${stats.severe} 个严重问题待排查",
                    subtitle = "共 ${stats.total} 条记录 · 最近异常 ${DiagnosticStore.formatTime(stats.lastAt)}",
                    icon = if (stats.severe == 0) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                    tone = if (stats.severe == 0) ZhuliTone.OK else ZhuliTone.BAD,
                )
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(ZhuliStyle.Gap)) {
                    ZhuliStat(stats.last24h.toString(), "24 小时内", Modifier.weight(1f))
                    ZhuliStat(stats.last7d.toString(), "7 天内", Modifier.weight(1f))
                    ZhuliStat(stats.severe.toString(), "严重问题", Modifier.weight(1f), ZhuliTone.BAD)
                }
            }
            item {
                ZhuliSection(title = "导出与反馈", subtitle = "导出前可预览；只有你确认后才会生成并分享") {
                    ZhuliRow(
                        icon = Icons.Rounded.Description,
                        title = "生成诊断报告",
                        subtitle = "选择范围与问题，预览确认后通过系统分享",
                        onClick = { showExport = true },
                    )
                    ZhuliRow(
                        icon = Icons.Rounded.BugReport,
                        title = "提交体验问题",
                        subtitle = "写下你遇到的问题，可关联最近的诊断记录",
                        onClick = { showFeedback = true },
                    )
                }
            }
            item {
                ZhuliSection(
                    title = "问题列表",
                    subtitle = "按时间倒序 · 点击查看详情与处理状态",
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        modules.take(6).forEach { m ->
                            FilterChip(
                                selected = moduleFilter == m,
                                onClick = { moduleFilter = m },
                                label = { Text(m) },
                                leadingIcon = if (moduleFilter == m) {
                                    { androidx.compose.material3.Icon(Icons.Rounded.FilterList, null) }
                                } else null,
                                colors = FilterChipDefaults.filterChipColors(),
                            )
                        }
                    }
                    if (shown.isEmpty()) {
                        ZhuliEmpty(
                            icon = Icons.Rounded.CheckCircle,
                            title = "没有记录到问题",
                            hint = "应用运行正常；新的故障会出现在这里",
                        )
                    } else {
                        shown.forEach { r ->
                            ZhuliRow(
                                icon = if (r.level == "ERROR") Icons.Rounded.ErrorOutline else Icons.Rounded.BugReport,
                                title = "${r.level} · ${r.module} · ${r.kind}",
                                subtitle = "${DiagnosticStore.formatTime(r.lastAt)} · ${r.message} · 共 ${r.occurrences} 次 · ${r.status}",
                                tint = if (r.level == "ERROR") MaterialTheme.colorScheme.error
                                else zhuliToneColor(ZhuliTone.WARN),
                                onClick = { detail = r },
                            )
                        }
                    }
                }
            }
            item {
                Text(
                    text = "能力边界：本模块记录 Java 层未捕获异常与业务失败。ANR、系统强杀、断电不会触发异常处理器，无法可靠记录；这里不会伪造这些结果。所有内容仅保存在本机，不自动上传。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        }
    }

    detail?.let { record ->
        DetailDialog(record = record, onClose = { detail = null }, onStatus = { status ->
            DiagnosticStore.updateStatus(app, record.id, status)
            detail = null
            refresh()
            Toast.makeText(context, "已更新处理状态", Toast.LENGTH_SHORT).show()
        })
    }
    if (showFeedback) {
        FeedbackDialog(
            records = records,
            onClose = { showFeedback = false },
            onSubmit = { title, desc, whenText, module, reproducible, linked ->
                scope.launch(Dispatchers.IO) {
                    val body = buildString {
                        append("用户反馈：").append(title)
                        append("。描述：").append(desc)
                        if (whenText.isNotBlank()) append("。时间：").append(whenText)
                        if (module.isNotBlank()) append("。模块：").append(module)
                        append("。可稳定复现：").append(if (reproducible) "是" else "否")
                        if (linked.isNotEmpty()) {
                            append("。关联诊断记录：").append(linked.joinToString("、") { "#${it.id} ${it.kind}" })
                        }
                    }
                    DiagnosticStore.reportSync(app, DiagnosticStore.Event(
                        module = "feedback", kind = "USER_FEEDBACK", message = body,
                        level = DiagnosticStore.Level.INFO, status = DiagnosticStore.Status.PENDING,
                    ))
                    withContext(Dispatchers.Main) {
                        showFeedback = false
                        refresh()
                        Toast.makeText(context, "体验问题已保存在本机", Toast.LENGTH_SHORT).show()
                    }
                }
            },
        )
    }
    if (showExport) {
        ExportDialog(
            records = records,
            appContext = app,
            onClose = { showExport = false },
            onShare = { range, selectedIds, asJson ->
                scope.launch(Dispatchers.IO) {
                    val now = System.currentTimeMillis()
                    val since = now - range.hours * 60 * 60 * 1000L
                    val chosen = if (selectedIds == null) {
                        DiagnosticStore.recent(app, 500, since)
                    } else {
                        DiagnosticStore.recent(app, 500, since).filter { it.id in selectedIds }
                    }
                    val env = DiagnosticReport.environment(app)
                    val content = if (asJson) DiagnosticReport.toJson(chosen, env, range, now)
                    else DiagnosticReport.toText(chosen, env, range, now)
                    val ext = if (asJson) "json" else "txt"
                    val file = File(app.cacheDir, "zhuli-diagnostic-$now.$ext")
                    runCatching { file.writeText(content, Charsets.UTF_8) }
                    val uri = try {
                        FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", file)
                    } catch (_: Throwable) { null }
                    withContext(Dispatchers.Main) {
                        showExport = false
                        if (uri == null) {
                            Toast.makeText(context, "生成失败，请稍后重试", Toast.LENGTH_SHORT).show()
                        } else {
                            val intent = Intent(Intent.ACTION_SEND).apply {
                                type = if (asJson) "application/json" else "text/plain"
                                putExtra(Intent.EXTRA_STREAM, uri)
                                putExtra(Intent.EXTRA_SUBJECT, "zhuli 诊断报告 ${range.label}")
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            runCatching {
                                context.startActivity(Intent.createChooser(intent, "分享诊断报告"))
                            }.onFailure {
                                Toast.makeText(context, "没有可用的分享应用", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
            },
        )
    }
}

@Composable
private fun DetailDialog(
    record: DiagnosticStore.Record,
    onClose: () -> Unit,
    onStatus: (DiagnosticStore.Status) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("${record.level} · ${record.module}") },
        text = {
            Column(Modifier.fillMaxWidth()) {
                Text(record.kind, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(6.dp))
                Text("发生：${DiagnosticStore.formatTime(record.at)}；最近：${DiagnosticStore.formatTime(record.lastAt)}")
                Text("状态：${record.status} · 发生 ${record.occurrences} 次 · 重试 ${record.retries} 次")
                if (record.refId.isNotBlank()) Text("关联：${record.refId}")
                Spacer(Modifier.height(6.dp))
                Text(DiagnosticStore.sanitize(record.message))
                if (record.resolution.isNotBlank()) Text("处理结果：${DiagnosticStore.sanitize(record.resolution)}")
                if (record.stack.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text("堆栈（脱敏）", style = MaterialTheme.typography.labelMedium)
                    Text(
                        DiagnosticStore.sanitize(record.stack).take(1200),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onStatus(DiagnosticStore.Status.RECOVERED) }) { Text("标记已恢复") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { onStatus(DiagnosticStore.Status.IGNORED) }) { Text("忽略") }
                TextButton(onClick = onClose) { Text("关闭") }
            }
        },
    )
}

@Composable
private fun FeedbackDialog(
    records: List<DiagnosticStore.Record>,
    onClose: () -> Unit,
    onSubmit: (String, String, String, String, Boolean, List<DiagnosticStore.Record>) -> Unit,
) {
    var title by remember { mutableStateOf("") }
    var desc by remember { mutableStateOf("") }
    var whenText by remember { mutableStateOf("") }
    var module by remember { mutableStateOf("") }
    var reproducible by remember { mutableStateOf(false) }
    var linked by remember { mutableStateOf<Set<Long>>(emptySet()) }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("提交体验问题") },
        text = {
            Column(Modifier.fillMaxWidth()) {
                OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("问题标题") }, singleLine = true)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(value = desc, onValueChange = { desc = it }, label = { Text("问题描述") }, minLines = 3)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(value = whenText, onValueChange = { whenText = it }, label = { Text("大致发生时间（可留空）") }, singleLine = true)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(value = module, onValueChange = { module = it }, label = { Text("功能模块（可选）") }, singleLine = true)
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = reproducible, onCheckedChange = { reproducible = it })
                    Text("可以稳定复现")
                }
                if (records.isNotEmpty()) {
                    Text("关联最近的诊断记录（会一并记下，提交后可在此查看）", style = MaterialTheme.typography.labelMedium)
                    records.take(5).forEach { r ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = r.id in linked,
                                onCheckedChange = { checked ->
                                    linked = if (checked) linked + r.id else linked - r.id
                                },
                            )
                            Text("#${r.id} ${r.module}/${r.kind} ${DiagnosticStore.formatTime(r.lastAt)}",
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (title.isBlank() || desc.isBlank()) return@Button
                    onSubmit(title, desc, whenText, module, reproducible, records.filter { it.id in linked })
                },
                enabled = title.isNotBlank() && desc.isNotBlank(),
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("取消") } },
    )
}

@Composable
private fun ExportDialog(
    records: List<DiagnosticStore.Record>,
    appContext: android.content.Context,
    onClose: () -> Unit,
    onShare: (DiagnosticReport.Range, Set<Long>?, Boolean) -> Unit,
) {
    var range by remember { mutableStateOf(DiagnosticReport.Range.H24) }
    var asJson by remember { mutableStateOf(false) }
    var onlySelected by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var preview by remember { mutableStateOf<String?>(null) }

    val now = System.currentTimeMillis()
    val since = now - range.hours * 60 * 60 * 1000L
    val inRange = records.filter { it.lastAt >= since }

    fun buildPreview(): String {
        val chosen = if (onlySelected) inRange.filter { it.id in selected } else inRange
        val env = DiagnosticReport.environment(appContext)
        return if (asJson) DiagnosticReport.toJson(chosen, env, range, now)
        else DiagnosticReport.toText(chosen, env, range, now)
    }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("生成诊断报告") },
        text = {
            Column(Modifier.fillMaxWidth()) {
                Text("选择范围：", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DiagnosticReport.Range.entries.forEach { r ->
                        FilterChip(
                            selected = range == r,
                            onClick = { range = r; preview = null },
                            label = { Text(r.label) },
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = asJson, onCheckedChange = { asJson = it; preview = null })
                    Text("JSON 格式（默认是可读文本）")
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = onlySelected, onCheckedChange = { onlySelected = it; preview = null })
                    Text("仅导出我勾选的问题")
                }
                if (onlySelected) {
                    inRange.take(8).forEach { r ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = r.id in selected,
                                onCheckedChange = { c -> selected = if (c) selected + r.id else selected - r.id },
                            )
                            Text("#${r.id} ${r.module}/${r.kind}", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                Text("范围内 ${inRange.size} 条记录。导出前可预览内容。", style = MaterialTheme.typography.bodySmall)
                preview?.let { p ->
                    Spacer(Modifier.height(6.dp))
                    Text("内容预览：", style = MaterialTheme.typography.labelMedium)
                    Text(p.take(900), style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                }
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = { preview = buildPreview() }) { Text("预览") }
                Button(
                    onClick = {
                        onShare(range, if (onlySelected) selected else null, asJson)
                    },
                    enabled = preview != null && (!onlySelected || selected.isNotEmpty()),
                ) { Text("确认并分享") }
            }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("取消") } },
    )
}
