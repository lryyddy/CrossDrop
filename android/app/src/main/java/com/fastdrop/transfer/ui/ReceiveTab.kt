package com.fastdrop.transfer.ui

import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.combinedClickable
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.automirrored.filled.TextSnippet
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fastdrop.transfer.platform.QrCodeUtils
import com.fastdrop.transfer.protocol.QrDirectPayload
import com.fastdrop.transfer.protocol.TransferDirection
import com.fastdrop.transfer.protocol.TransferRecord
import com.fastdrop.transfer.protocol.TransferStatus
import com.fastdrop.transfer.protocol.extractFirstUrl
import com.fastdrop.transfer.protocol.formatBytes
import com.fastdrop.transfer.protocol.formatSpeed
import com.fastdrop.transfer.protocol.shortPin

@Composable
fun ReceiveTab(
    pin: String,
    onRetryFailed: () -> Unit,
    onPauseAll: () -> Unit,
    onResumeAll: () -> Unit,
    deviceName: String,
    localIp: String?,
    port: Int,
    destinationLabel: String,
    onOpenFolder: () -> Unit,
    trustedCount: Int,
    records: List<TransferRecord>,
    onOpenSettings: () -> Unit,
    onOpenReceivedFile: (TransferRecord) -> Unit,
    onCopyText: (String) -> Unit,
    onOpenUrl: (String) -> Unit,
    onPauseRecord: (String) -> Unit,
    onCancelBatch: (String) -> Unit,
    onCancelRecord: (String) -> Unit,
    onCancelAll: () -> Unit,
    onRetryRecord: (String) -> Unit,
    onDeleteRecord: (String) -> Unit,
    onClearCompleted: () -> Unit,
    summary: com.fastdrop.transfer.protocol.TransferSummary = com.fastdrop.transfer.protocol.TransferSummary.from(records),
    onRequeue: (TransferRecord) -> Unit = {}
) {
    var qrPreference by rememberSaveable { mutableStateOf<Boolean?>(null) }
    val showLanQr = qrPreference ?: expandedWindow

    val qrData = remember(showLanQr, localIp, port, deviceName, pin) {
        if (showLanQr && !localIp.isNullOrBlank()) {
            val payload = QrDirectPayload(
                kind = "LAN_DIRECT", streaming = true,
                pin = pin,
                ip = localIp,
                port = port,
                deviceName = deviceName
            )
            QrCodeUtils.encodeDirectPayload(payload)
        } else {
            null
        }
    }



    val headers = buildList {
        if (summary.active > 0) add("right:progress")
        add("right:history")
        if (summary.canPause || summary.canResume) add("right:controls")
        if (summary.canRetry) add("right:retry")
    }
    val lanQrBitmap = rememberQrBitmap(QrSlot.LAN, qrData, 480)
    TransferPanes(firstFraction = .41f, locate = { key, _ ->
        if (key.startsWith("right:record:")) {
            val id = key.removePrefix("right:record:")
            val index = records.indexOfFirst { it.id == id }
            if (index < 0) 0 else headers.size + index
        } else headers.indexOf(key).takeIf { it >= 0 }
    }, primary = {
        // Device status & same-Wi-Fi QR code card
        item {
            Card(
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "设备码  ${pin.shortPin()}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.secondary
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = deviceName,
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = if (localIp != null) "局域网地址：$localIp:$port" else "未连接 Wi-Fi（仍可通过无网热点直连）",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (!localIp.isNullOrBlank()) {
                            FilledTonalButton(
                                onClick = { qrPreference = !showLanQr },
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Icon(Icons.Default.QrCode2, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(if (showLanQr) "收起" else "二维码", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }

                    if (showLanQr && lanQrBitmap != null) {
                        Spacer(modifier = Modifier.height(12.dp))
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                                .padding(14.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Color.White)
                                    .padding(10.dp)
                            ) {
                                QrImage(lanQrBitmap, "同 Wi-Fi 扫码直连二维码", qrSide(180.dp))
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "在另一台设备的「发送」页扫码，连接后双方都可以发送文件。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "接收目录 · $destinationLabel" +
                                "\n信任设备 $trustedCount 台",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onOpenFolder) { Text("打开目录") }
                        TextButton(onClick = onOpenSettings) {
                            Text("设置")
                        }
                    }
                }
            }
        }

    }) {
        // Batch Overall Progress Banner (P1-4)
        if (summary.active > 0) {
            item(key = "right:progress") {
                val live = summary.live
                val totalBytes = summary.total
                val doneBytes = summary.done
                val totalSpeed = summary.speed
                val overallProgress = if (totalBytes > 0L) (doneBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f

                Card(
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "${summary.active} 项进行中 · ${(overallProgress * 100).toInt()}%",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            TextButton(onClick = onCancelAll) {
                                Text("全部取消", color = MaterialTheme.colorScheme.error)
                            }
                        }
                        val sample by androidx.compose.runtime.rememberUpdatedState(doneBytes)
                        var eta by remember(live) { mutableStateOf("正在估算") }
                        androidx.compose.runtime.LaunchedEffect(live, totalBytes) {
                            val samples = ArrayDeque<Long>()
                            samples.add(sample)
                            while (true) {
                                kotlinx.coroutines.delay(1000)
                                samples.add(sample)
                                if (samples.size > 6) samples.removeFirst()
                                val speed = (sample - samples.first()) / (samples.size-1)
                                eta = if (speed <= 0) "正在估算" else {
                                    val seconds = ((totalBytes - sample).coerceAtLeast(0) + speed - 1) / speed
                                    "${seconds / 60} 分 ${seconds % 60} 秒"
                                }
                            }
                        }
                        Text("预计剩余 $eta", style = MaterialTheme.typography.bodySmall)
                        LinearProgressIndicator(
                            progress = { overallProgress },
                            modifier = Modifier.fillMaxWidth().height(7.dp)
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "${formatBytes(doneBytes)} / ${formatBytes(totalBytes)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Text(
                                text = formatSpeed(totalSpeed),
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
        }

        item(key = "right:history") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "传输记录 (${records.size})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                if (records.size > summary.active) {
                    TextButton(onClick = onClearCompleted) {
                        Text("清除历史")
                    }
                }
            }
        }

        if (summary.canPause || summary.canResume) {
            item(key = "right:controls") {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (summary.canPause) TextButton(onClick = onPauseAll) { Text("暂停全部") }
                    if (summary.canResume)
                        FilledTonalButton(onClick = onResumeAll) { Text("继续全部") }
                }
            }
        }
        if (summary.canRetry) {
            item(key = "right:retry") { TextButton(onClick = onRetryFailed) { Text("重试最近一批失败项") } }
        }
        if (records.isEmpty()) {
            item(key = "right:empty") {
                Card(
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = "暂无传输记录",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "可在这里打开收到的文件、复制文字或重试。中断的文件保留续传进度 24 小时。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        } else {
            items(records, key = { "right:record:${it.id}" }) { record ->
                TransferRecordCard(
                    record = record,
                    onOpen = { onOpenReceivedFile(record) },
                    onRequeue = { onRequeue(record) },
                    onCopyText = { onCopyText(record.textContent.orEmpty()) },
                    onOpenUrl = { url -> onOpenUrl(url) },
                    onPause = { onPauseRecord(record.id) },
                    onCancelBatch = { onCancelBatch(record.sessionId) },
                    onCancel = { onCancelRecord(record.id) },
                    onRetry = { onRetryRecord(record.id) },
                    onDelete = { onDeleteRecord(record.id) }
                )
            }
        }
    }
}

@Composable
private fun TransferRecordCard(
    record: TransferRecord,
    onOpen: () -> Unit,
    onRequeue: () -> Unit,
    onCopyText: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onPause: () -> Unit,
    onCancelBatch: () -> Unit,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onDelete: () -> Unit
) {
    var showActions by remember(record.id) { mutableStateOf(false) }
    val isReceive = record.direction == TransferDirection.RECEIVE
    val isApk = record.fileName.endsWith(".apk", true) || record.fileName.endsWith(".apks",true)
    val firstUrl = remember(record.textContent) {
        record.textContent?.let { extractFirstUrl(it) }
    }

    val available = record.isTextMessage || if (isReceive)
        record.status == TransferStatus.COMPLETED && record.savedUriString != null else record.sourceUri != null
    Card(
        modifier = if (available) Modifier.combinedClickable(
            onClickLabel = "更多操作", onClick = { showActions = true },
            onLongClick = { showActions = true }) else Modifier,
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        if (showActions && available) DropdownMenu(expanded = true, onDismissRequest = { showActions = false }) {
            DropdownMenuItem(text = { Text("重新加入发送列表") }, onClick = { showActions = false; onRequeue() })
            if (record.isTextMessage) DropdownMenuItem(text = { Text("复制文本") },
                onClick = { showActions = false; onCopyText() })
            else if (isReceive) DropdownMenuItem(text = { Text("打开文件") },
                onClick = { showActions = false; onOpen() })
        }
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = when {
                        record.isTextMessage -> Icons.AutoMirrored.Filled.TextSnippet
                        isReceive -> Icons.Default.ArrowDownward
                        else -> Icons.Default.ArrowUpward
                    },
                    contentDescription = null,
                    tint = if (isReceive) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = record.fileName,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = (if (isReceive) "来自 " else "发给 ") + record.peerName,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                when (record.status) {
                    TransferStatus.COMPLETED -> {
                        Icon(Icons.Default.CheckCircle, contentDescription = "完成", tint = MaterialTheme.colorScheme.secondary)
                        IconButton(onClick = onDelete, modifier = Modifier.size(48.dp)) {
                            Icon(
                                Icons.Default.DeleteOutline,
                                contentDescription = "删除记录",
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    TransferStatus.PAUSED -> {
                        Text("已暂停",style = MaterialTheme.typography.labelLarge,color = MaterialTheme.colorScheme.primary)
                        IconButton(onClick = onDelete) {
                            Icon(Icons.Default.DeleteOutline,contentDescription = "删除暂停记录")
                        }
                    }
                    TransferStatus.FAILED, TransferStatus.CANCELLED, TransferStatus.SKIPPED -> {
                        Icon(Icons.Default.ErrorOutline, contentDescription = "未完成", tint = MaterialTheme.colorScheme.error)
                        IconButton(onClick = onDelete, modifier = Modifier.size(48.dp)) {
                            Icon(
                                Icons.Default.DeleteOutline,
                                contentDescription = "删除记录",
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    else -> {
                        Text(
                            text = "${(record.progress * 100).toInt()}%",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            // Text / Clipboard message body
            if (record.isTextMessage && !record.textContent.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = record.textContent,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                        .padding(10.dp),
                    maxLines = 6,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        onClick = onCopyText,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("一键复制", style = MaterialTheme.typography.labelMedium)
                    }
                    if (!firstUrl.isNullOrBlank()) {
                        OutlinedButton(
                            onClick = { onOpenUrl(firstUrl) },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Icon(Icons.Default.Link, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("打开链接", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }

            // Active progress bar + Cancel button
            if (record.status == TransferStatus.TRANSFERRING || record.status == TransferStatus.PENDING) {
                Spacer(modifier = Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = { record.progress },
                    modifier = Modifier.fillMaxWidth().height(6.dp)
                )
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "${formatBytes(record.transferredBytes)} / ${formatBytes(record.totalBytes)} · ${formatSpeed(record.speedBytesPerSec)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    TextButton(
                        onClick = onCancel,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Icon(Icons.Default.Cancel, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("取消", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelMedium)
                    }
                }
                if (record.canPause || record.batchSize > 1) {
                    Row {
                        if (record.canPause)
                            TextButton(onClick = onPause) { Text("暂停") }
                        if (record.batchSize > 1) TextButton(onClick = onCancelBatch) { Text("取消这批") }
                    }
                }
            } else if (record.status == TransferStatus.COMPLETED && !record.isTextMessage) {
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = buildString {
                            append(formatBytes(record.totalBytes))
                            if (!record.savedDisplayPath.isNullOrBlank()) {
                                append(" · ${record.savedDisplayPath}")
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (isReceive && !record.savedUriString.isNullOrBlank()) {
                        Spacer(modifier = Modifier.width(8.dp))
                        FilledTonalButton(
                            onClick = onOpen,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(if (isApk) "安装应用" else "打开", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            } else if (record.status == TransferStatus.PAUSED || record.status == TransferStatus.FAILED || record.status == TransferStatus.CANCELLED || record.status == TransferStatus.SKIPPED) {
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = record.errorMessage ?: if (record.status == TransferStatus.CANCELLED) "已取消" else "传输失败",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (record.status == TransferStatus.PAUSED) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f)
                    )
                    if (record.retrying) {
                        Text("正在重新连接…", style = MaterialTheme.typography.labelMedium)
                    } else if (record.canRetry) {
                        FilledTonalButton(
                            onClick = onRetry,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Icon(Icons.Default.Replay, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(if (record.status == TransferStatus.PAUSED) "继续" else "重试", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
    }
}
