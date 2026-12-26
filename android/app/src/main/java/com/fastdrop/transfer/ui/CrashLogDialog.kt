package com.fastdrop.transfer.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.fastdrop.transfer.FastDropApp
import com.fastdrop.transfer.platform.CrashLogs
import com.fastdrop.transfer.platform.CrashReport
import com.fastdrop.transfer.platform.reportTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun CrashLogEntry() {
    val context = LocalContext.current
    val logs = (context.applicationContext as? FastDropApp)?.crashLogs
    var show by rememberSaveable { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().clickable {
        if (logs != null) show = true
        else Toast.makeText(context, "本机日志暂不可用", Toast.LENGTH_SHORT).show()
    }.padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("崩溃日志", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        Text("查看与导出", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
    }
    if (show && logs != null) CrashLogDialog(logs) { show = false }
}

@Composable
internal fun CrashLogDialog(logs: CrashLogs, dismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf<List<CrashReport>?>(null) }
    var error by remember { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingSave by rememberSaveable { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    val report = entries?.find { it.key == selected }
    fun toast(message: String) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    fun perform(failure: String, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { toast(failure) }
            finally { busy = false }
        }
    }
    LaunchedEffect(logs) {
        try { entries = withContext(Dispatchers.IO) { logs.list() } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = true }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val key = pendingSave
        pendingSave = null
        if (uri != null && key != null) perform("保存失败，请重新选择位置") {
            val cached = entries?.find { it.key == key }
            withContext(Dispatchers.IO) {
                val log = cached ?: logs.list().first { it.key == key }
                requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use {
                    it.write(log.content.toByteArray(Charsets.UTF_8))
                }
            }
            toast("日志已保存")
        }
    }
    fun back() {
        if (!busy) {
            if (report != null) selected = null else dismiss()
        }
    }
    Dialog(onDismissRequest = ::back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxWidth(0.94f).widthIn(max = 640.dp).fillMaxHeight(0.86f),
            shape = MaterialTheme.shapes.large) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (report == null) "崩溃日志" else "日志详情", Modifier.weight(1f),
                        style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = ::back, enabled = !busy) { Text(if (report == null) "关闭" else "返回") }
                }
                HorizontalDivider()
                if (report == null) {
                    LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                        item {
                            Text("仅在本机保留近 14 天内最近 5 条记录。包含版本、机型、运行步骤和异常堆栈，不自动上传。系统退出摘要可能没有堆栈。",
                                Modifier.padding(vertical = 12.dp), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (entries.isNullOrEmpty()) item {
                            Text(when {
                                error -> "日志读取失败，请重新打开"
                                entries == null -> "正在读取…"
                                else -> "暂无崩溃记录"
                            }, Modifier.padding(vertical = 16.dp))
                        }
                        items(entries.orEmpty(), key = { it.key }) { item ->
                            Column(Modifier.fillMaxWidth().clickable(enabled = !busy) {
                                selected = item.key
                            }.padding(vertical = 14.dp)) {
                                Text(item.title, style = MaterialTheme.typography.titleSmall)
                                Text(reportTime(item.time), style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            HorizontalDivider()
                        }
                    }
                    if (!entries.isNullOrEmpty()) TextButton(onClick = { confirmClear = true }, enabled = !busy) {
                        Text("清空日志", color = MaterialTheme.colorScheme.error)
                    }
                } else {
                    SelectionContainer(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
                        Text(report.content, modifier = Modifier.padding(vertical = 12.dp),
                            fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                    }
                    HorizontalDivider()
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically) {
                        TextButton(enabled = !busy, onClick = {
                            perform("复制失败") {
                                context.getSystemService(ClipboardManager::class.java)
                                    .setPrimaryClip(ClipData.newPlainText("CrossDrop", report.content))
                                toast("日志已复制")
                            }
                        }) { Text("复制") }
                        TextButton(enabled = !busy, onClick = {
                            pendingSave = report.key
                            try { save.launch(report.fileName) }
                            catch (_: RuntimeException) { pendingSave = null; toast("无法打开系统文件选择器") }
                        }) { Text("保存 TXT") }
                        Button(enabled = !busy, onClick = {
                            perform("无法分享，请尝试保存 TXT") {
                                val chooser = withContext(Dispatchers.IO) { logs.share(report) }
                                context.startActivity(chooser)
                            }
                        }) { Text("分享") }
                    }
                }
            }
        }
    }
    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text("清空崩溃日志？") },
        text = { Text("将删除应用内日志和分享缓存，并隐藏已有系统退出摘要。已经导出的文件不会删除。") },
        confirmButton = {
            TextButton(onClick = {
                confirmClear = false
                perform("部分日志未能清除，请重试") {
                    withContext(Dispatchers.IO) { logs.clear() }
                    entries = emptyList()
                }
            }) { Text("清空") }
        },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } }
    )
}
