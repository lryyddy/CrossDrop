package com.fastdrop.transfer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AddLink
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material.icons.filled.WifiTethering
import androidx.compose.material3.AlertDialog
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import com.fastdrop.transfer.protocol.DEFAULT_HTTP_PORT
import com.fastdrop.transfer.protocol.PeerDevice
import com.fastdrop.transfer.protocol.displayNameWithCompatibility
import com.fastdrop.transfer.protocol.SendableFile
import com.fastdrop.transfer.protocol.formatBytes

@Composable
fun SendTab(
    localIp: String?,
    queuedFiles: List<SendableFile>,
    pendingTextDraft: String,
    peers: List<PeerDevice>,
    trustedDeviceIds: Set<String>,
    onFolder: () -> Unit,
    diagnostics: String,
    onDiagnose: () -> Unit,
    onPickFiles: () -> Unit,
    onPickMedia: () -> Unit,
    onPickApps: () -> Unit,
    onPendingTextChange: (String) -> Unit,
    onPasteClipboard: () -> Unit,
    onRemoveFile: (String) -> Unit,
    onClearFiles: () -> Unit,
    onRefreshPeers: () -> Unit,
    onScanPeerQr: () -> Unit,
    onManualConnect: (String, Int) -> Unit,
    onSendFilesToPeer: (PeerDevice) -> Unit,
    onSendTextToPeer: (PeerDevice, String) -> Unit,
    onJumpHotspotDirect: () -> Unit,
    onJumpWebTransfer: () -> Unit
) {
    var manage by remember { mutableStateOf(false) }
    if (manage && queuedFiles.isNotEmpty()) {
        val groups = remember(queuedFiles) { queuedFiles.groupBy { it.folder.ifBlank { "单独添加" } } }
        AlertDialog(onDismissRequest = { manage = false },
            title = { Text("待发文件 · ${queuedFiles.size} 项") },
            text = {
                LazyColumn(Modifier.heightIn(max = 410.dp)) {
                    groups.forEach { (folder,itemsInFolder) ->
                        item { Text("$folder · ${itemsInFolder.size} 项 · ${formatBytes(itemsInFolder.sumOf { it.size })}",
                            style = MaterialTheme.typography.labelLarge,modifier = Modifier.padding(vertical = 8.dp)) }
                        items(itemsInFolder,key = { it.id }) { f -> QueuedFileRow(f) {
                            if (queuedFiles.size == 1) manage = false
                            onRemoveFile(f.id)
                        } }
                    }
                }
            },confirmButton = { TextButton(onClick = { manage = false }) { Text("完成") } })
    }
    var showManualDialog by remember { mutableStateOf(false) }
    var showTextComposer by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Quick selection card
        item {
            Card(
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "选择内容",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (queuedFiles.isNotEmpty()) {
                            TextButton(onClick = onClearFiles) {
                                Icon(Icons.Default.DeleteOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("清空")
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        QuickPickTile(
                            icon = Icons.Default.FolderOpen,
                            label = "文件",
                            onClick = onPickFiles,
                            modifier = Modifier.weight(1f)
                        )
                        QuickPickTile(
                            icon = Icons.Default.PhotoLibrary,
                            label = "相册",
                            onClick = onPickMedia,
                            modifier = Modifier.weight(1f)
                        )
                        QuickPickTile(
                            icon = Icons.Default.Apps,
                            label = "已装应用",
                            onClick = onPickApps,
                            modifier = Modifier.weight(1f)
                        )
                        QuickPickTile(
                            icon = Icons.Default.TextFields,
                            label = "文本",
                            onClick = { showTextComposer = !showTextComposer },
                            modifier = Modifier.weight(1f)
                        )
                    }

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(onClick = onFolder) { Text("添加文件夹") }
                        TextButton(onClick = onDiagnose) { Text("连接诊断") }
                    }
                    if (diagnostics.isNotEmpty()) Text(diagnostics, style = MaterialTheme.typography.bodySmall)
                    // Inline text / clipboard composer when toggled or populated from system share
                    if (showTextComposer || pendingTextDraft.isNotBlank()) {
                        Spacer(modifier = Modifier.height(12.dp))
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                                .padding(10.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "待发文本 / 链接（点下方设备「发文本」即达）",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Row {
                                    TextButton(
                                        onClick = onPasteClipboard,
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                    ) {
                                        Icon(Icons.Default.ContentPaste, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("粘贴", style = MaterialTheme.typography.labelMedium)
                                    }
                                    if (pendingTextDraft.isNotBlank()) {
                                        IconButton(
                                            onClick = { onPendingTextChange(""); showTextComposer = false },
                                            modifier = Modifier.size(28.dp)
                                        ) {
                                            Icon(Icons.Default.Close, contentDescription = "清除文本", modifier = Modifier.size(16.dp))
                                        }
                                    }
                                }
                            }
                            OutlinedTextField(
                                value = pendingTextDraft,
                                onValueChange = onPendingTextChange,
                                modifier = Modifier.fillMaxWidth(),
                                placeholder = { Text("输入或粘贴文字、网址、验证码...") },
                                maxLines = 4,
                                shape = RoundedCornerShape(10.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "也可从相册或其他应用分享至「极速互传」",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    if (queuedFiles.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(12.dp))
                        val totalSize = remember(queuedFiles) { queuedFiles.sumOf { it.size.coerceAtLeast(0L) } }
                        Text(
                            text = "待发送 ${queuedFiles.size} 项  ·  ${formatBytes(totalSize)}",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text("支持断点续传 · 照片原件 · 文件夹保留层级", style = MaterialTheme.typography.bodySmall)
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = onJumpHotspotDirect,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Icon(Icons.Default.WifiTethering, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("无网热点直传", style = MaterialTheme.typography.labelMedium)
                            }
                            OutlinedButton(
                                onClick = onJumpWebTransfer,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Icon(Icons.Default.Computer, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("发给电脑网页", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }
        }

        if (queuedFiles.size > 5) {
            item { OutlinedButton(onClick = { manage = true },modifier = Modifier.fillMaxWidth()) {
                Text("查看或移除待发文件（${queuedFiles.size} 项）")
            } }
        } else items(queuedFiles, key = { it.id }) { file ->
            QueuedFileRow(file = file, onRemove = { onRemoveFile(file.id) })
        }
        // Nearby peers section
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "附近设备",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = if (localIp != null) "同一局域网自动发现" else "未检测到 Wi-Fi，可使用「无网直连」",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Row {
                    IconButton(onClick = onScanPeerQr) {
                        Icon(Icons.Default.QrCodeScanner, contentDescription = "扫码直连设备")
                    }
                    IconButton(onClick = { showManualDialog = true }) {
                        Icon(Icons.Default.AddLink, contentDescription = "手动输入 IP")
                    }
                    IconButton(onClick = onRefreshPeers) {
                        Icon(Icons.Default.Refresh, contentDescription = "刷新附近设备")
                    }
                }
            }
        }

        if (peers.isEmpty()) {
            item {
                Card(
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(22.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(
                            Icons.Default.PhoneAndroid,
                            contentDescription = null,
                            modifier = Modifier.size(38.dp),
                            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "暂未发现同 Wi-Fi 下的设备",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "请确保对方也打开了「极速互传」并连在同一 Wi-Fi；\n若路由器屏蔽广播，可点右上角扫码图标扫描对方「接收」页的局域网二维码。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = onScanPeerQr) {
                                Icon(Icons.Default.QrCodeScanner, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("扫码添加")
                            }
                            Button(onClick = onJumpHotspotDirect) {
                                Text("无网直连")
                            }
                        }
                    }
                }
            }
        } else {
            items(peers, key = { it.deviceId }) { peer ->
                PeerDeviceCard(
                    peer = peer,
                    isTrusted = trustedDeviceIds.contains(peer.deviceId),
                    canSendFiles = queuedFiles.isNotEmpty(),
                    canSendText = pendingTextDraft.isNotBlank(),
                    onSendFiles = { onSendFilesToPeer(peer) },
                    onSendText = { onSendTextToPeer(peer, pendingTextDraft) }
                )
            }
        }
    }

    if (showManualDialog) {
        ManualIpDialog(
            onConfirm = { ip, port ->
                showManualDialog = false
                onManualConnect(ip, port)
            },
            onDismiss = { showManualDialog = false }
        )
    }
}

@Composable
private fun QuickPickTile(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    FilledTonalButton(
        onClick = onClick,
        modifier = modifier,
        colors = androidx.compose.material3.ButtonDefaults.filledTonalButtonColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.primary
        ),
        contentPadding = PaddingValues(vertical = 12.dp, horizontal = 2.dp),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(modifier = Modifier.height(4.dp))
            Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 2, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
    }
}

@Composable
private fun QueuedFileRow(
    file: SendableFile,
    onRemove: () -> Unit
) {
    val icon = when {
        file.name.endsWith(".apk", ignoreCase = true) -> Icons.Default.Android
        file.mimeType.startsWith("image/") -> Icons.Default.Image
        file.mimeType.startsWith("video/") -> Icons.Default.VideoFile
        else -> Icons.Default.Description
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = file.path,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = buildString {
                    append(formatBytes(file.size))
                    if (file.sourceLabel.isNotBlank()) append(" · ${file.sourceLabel}")
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (!file.warningNote.isNullOrBlank()) {
                Text(
                    text = file.warningNote,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary
                )
            }
        }
        IconButton(onClick = onRemove, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Default.Close, contentDescription = "移除", modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun PeerDeviceCard(
    peer: PeerDevice,
    isTrusted: Boolean,
    canSendFiles: Boolean,
    canSendText: Boolean,
    onSendFiles: () -> Unit,
    onSendText: () -> Unit
) {
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (peer.platform.contains("Windows", ignoreCase = true)) {
                            Icons.Default.Computer
                        } else {
                            Icons.Default.PhoneAndroid
                        },
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = peer.displayNameWithCompatibility(),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (isTrusted) {
                            Spacer(modifier = Modifier.width(6.dp))
                            Icon(
                                Icons.Default.VerifiedUser,
                                contentDescription = "已信任",
                                tint = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                    Text(
                        text = "${peer.brand} · ${peer.ip}:${peer.port}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (canSendText) {
                        FilledTonalButton(
                            onClick = onSendText,
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                        ) {
                            Text("发文本", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    Button(
                        onClick = onSendFiles,
                        enabled = canSendFiles,
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("发送", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

@Composable
private fun ManualIpDialog(
    onConfirm: (String, Int) -> Unit,
    onDismiss: () -> Unit
) {
    var ip by remember { mutableStateOf("192.168.") }
    var portText by remember { mutableStateOf(DEFAULT_HTTP_PORT.toString()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("手动添加局域网设备") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "若路由器屏蔽了局域网广播，可输入对方「接收」页显示的 IP 地址直连（或直接扫对方接收页的二维码）：",
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedTextField(
                    value = ip,
                    onValueChange = { ip = it },
                    label = { Text("对方 IP 地址") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it.filter { c -> c.isDigit() } },
                    label = { Text("端口") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val p = portText.toIntOrNull() ?: DEFAULT_HTTP_PORT
                    onConfirm(ip.trim(), p)
                },
                enabled = com.fastdrop.transfer.protocol.NetworkUtils.allowed(ip.trim()) && portText.toIntOrNull() in 1..65535
            ) {
                Text("连接")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}
