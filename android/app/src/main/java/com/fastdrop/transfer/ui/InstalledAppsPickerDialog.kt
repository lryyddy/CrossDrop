package com.fastdrop.transfer.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.runtime.derivedStateOf
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import android.graphics.Bitmap
import androidx.compose.runtime.produceState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import com.fastdrop.transfer.platform.InstalledAppItem
import com.fastdrop.transfer.platform.InstalledAppsProvider
import com.fastdrop.transfer.protocol.SendableFile
import com.fastdrop.transfer.protocol.formatBytes

internal class AppPickerState {
    val includeSystem = mutableStateOf(false)
    val query = mutableStateOf("")
    val exporting = mutableStateOf(false)
    val failure = mutableStateOf("")
    val exportBase = mutableStateOf(false)
    val selectedPackages = mutableStateListOf<String>()
    var apps by mutableStateOf<List<InstalledAppItem>>(emptyList())
        private set
    var loading by mutableStateOf(true)
        private set
    private var scan: kotlinx.coroutines.Job? = null
    val icons = object : LinkedHashMap<String, Bitmap>(48, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?) = size > 48
    }

    fun load(scope: kotlinx.coroutines.CoroutineScope, provider: InstalledAppsProvider) {
        if (scan != null) return
        scan = scope.launch {
            try {
                apps = provider.loadInstalledApps(includeSystemApps = true)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failure.value = "无法读取已安装应用，请重新打开列表"
            } finally {
                loading = false
            }
        }
    }

    fun close() {
        scan?.cancel()
        icons.clear()
    }
}

@Composable
internal fun InstalledAppsPickerDialog(
    state: AppPickerState,
    scope: kotlinx.coroutines.CoroutineScope,
    provider: InstalledAppsProvider,
    onConfirm: (List<SendableFile>) -> Unit,
    onDismiss: () -> Unit
) {
    var includeSystem by state.includeSystem
    var query by state.query
    val loading = state.loading
    val apps = remember(state.apps, includeSystem) {
        if (includeSystem) state.apps else state.apps.filterNot { it.isSystemApp }
    }
    var exporting by state.exporting
    var failure by state.failure
    var exportBase by state.exportBase
    val selectedPackages = state.selectedPackages

    LaunchedEffect(state) { state.load(scope, provider) }

    val filtered = remember(apps, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) apps
        else apps.filter {
            it.appName.lowercase().contains(q) || it.packageName.lowercase().contains(q)
        }
    }

    val chosenCount by remember(apps, state) {
        derivedStateOf { apps.count { it.packageName in selectedPackages } }
    }
    val hasSelectedSplitApk by remember(apps, state) {
        derivedStateOf { apps.any { it.isSplitApk && it.packageName in selectedPackages } }
    }
    FoldDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .widthIn(max = 1024.dp)
                .fillMaxWidth(0.96f)
                .fillMaxHeight(0.86f),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface
        ) {
            Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "选择已安装应用",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "关闭")
                    }
                }

                LazyVerticalGrid(
                    columns = GridCells.Adaptive(286.dp),
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Column {
                            OutlinedTextField(
                                value = query,
                    readOnly = exporting,
                                onValueChange = { query = it },
                                modifier = Modifier.fillMaxWidth(),
                                placeholder = { Text("搜索应用名称或包名") },
                                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp)
                            )

                            Spacer(modifier = Modifier.height(8.dp))

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "共 ${filtered.size} 个应用",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("系统应用", style = MaterialTheme.typography.labelMedium)
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Switch(checked = includeSystem, enabled = !exporting, onCheckedChange = { includeSystem = it })
                                }
                            }

                            Spacer(modifier = Modifier.height(8.dp))
                            HorizontalDivider()
                        }
                    }
                    if (loading || filtered.isEmpty()) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            Box(Modifier.fillMaxWidth().padding(20.dp), contentAlignment = Alignment.Center) {
                                if (loading) CircularProgressIndicator()
                                else Text("没有匹配的应用")
                            }
                        }
                    } else {
                        items(filtered, key = { it.packageName }) { item ->
                            Column {
                                val checked = selectedPackages.contains(item.packageName)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable(enabled = !exporting) {
                                            if (checked) selectedPackages.remove(item.packageName)
                                            else selectedPackages.add(item.packageName)
                                        }
                                        .padding(vertical = 10.dp, horizontal = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    val icon = produceState<Bitmap?>(
                                        state.icons[item.packageName], state, item.packageName
                                    ) {
                                        if (value == null) provider.loadIcon(item.packageName)?.let {
                                            state.icons[item.packageName] = it
                                            value = it
                                        }
                                    }.value
                                    if (icon != null) {
                                        Image(
                                            bitmap = icon.asImageBitmap(),
                                            contentDescription = item.appName,
                                            modifier = Modifier.size(40.dp)
                                        )
                                    } else {
                                        Icon(
                                            Icons.Default.Android,
                                            contentDescription = null,
                                            modifier = Modifier.size(40.dp),
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                text = item.appName,
                                                style = MaterialTheme.typography.bodyLarge,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false)
                                            )
                                            if (item.isSplitApk) {
                                                Spacer(modifier = Modifier.width(6.dp))
                                                Text(
                                                    text = "拆分包",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                                    modifier = Modifier
                                                        .clip(RoundedCornerShape(6.dp))
                                                        .background(MaterialTheme.colorScheme.tertiaryContainer)
                                                        .padding(horizontal = 6.dp, vertical = 2.dp)
                                                )
                                            }
                                        }
                                        val extra = buildString {
                                            if (item.versionName.isNotBlank()) append("v${item.versionName} · ")
                                            append(formatBytes(item.apkSize))
                                            if (item.isSplitApk) append(" · 含 ${item.splitCount} 个子包")
                                        }
                                        Text(
                                            text = extra,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Checkbox(
                                        checked = checked,
                                        enabled = !exporting,
                                        onCheckedChange = { isChecked ->
                                            if (isChecked) {
                                                if (!selectedPackages.contains(item.packageName)) {
                                                    selectedPackages.add(item.packageName)
                                                }
                                            } else {
                                                selectedPackages.remove(item.packageName)
                                            }
                                        }
                                    )
                                }
                                HorizontalDivider(thickness = 0.5.dp)
                            }
                        }
                    }
                }
                if (hasSelectedSplitApk) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(exportBase, { exportBase = it }, enabled = !exporting)
                        Text("只导出主 APK（可能无法安装）", style = MaterialTheme.typography.bodySmall)
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))
                Button(
                    onClick = {
                        val chosen = apps.filter { it.packageName in selectedPackages }
                        val baseOnly = hasSelectedSplitApk && exportBase
                        exporting = true
                        failure = ""
                        scope.launch {
                            try { onConfirm(provider.export(chosen,baseOnly)) }
                            catch (_: Exception) { failure = "导出失败，请检查空间或应用是否已更新" }
                            finally { exporting = false }
                        }
                    },
                    enabled = chosenCount > 0 && !exporting && !loading,
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(if (exporting) "正在准备安装包…" else if (failure.isNotEmpty()) failure else "添加到发送列表（已选 $chosenCount 个）")
                }
            }
        }
    }
}
