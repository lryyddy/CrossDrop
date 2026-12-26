package com.fastdrop.transfer.ui

import androidx.compose.foundation.Image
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material.icons.filled.WifiTethering
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.fastdrop.transfer.platform.ActiveHotspotInfo
import com.fastdrop.transfer.platform.HotspotClientState
import com.fastdrop.transfer.platform.QrCodeUtils
import com.fastdrop.transfer.protocol.QrDirectPayload
import com.fastdrop.transfer.protocol.SendableFile

@Composable
fun HotspotDirectTab(
    pin: String,
    deviceName: String,
    port: Int,
    queuedFiles: List<SendableFile>,
    sharedCount: Int,
    onPublish: () -> Unit,
    canRefresh: Boolean,
    onRefresh: () -> Unit,
    directToken: String?,
    activeHotspot: ActiveHotspotInfo?,
    hotspotError: String?,
    clientState: HotspotClientState,
    onStartHotspot: () -> Unit,
    onStopHotspot: () -> Unit,
    onStartQrScan: () -> Unit,
    onDisconnectClient: () -> Unit,
    onGoPickFiles: () -> Unit
) {
    val qrBitmap = remember(activeHotspot, directToken, sharedCount, port, deviceName, pin) {
        if (activeHotspot != null && !directToken.isNullOrBlank()) {
            val payload = QrDirectPayload(
                kind = "HOTSPOT_DIRECT",
                pin = pin,
                security = activeHotspot.security,
                ssid = activeHotspot.ssid,
                password = activeHotspot.password,
                ip = activeHotspot.ip,
                port = port,
                token = directToken,
                deviceName = deviceName,
                fileCount = sharedCount, streaming = true
            )
            QrCodeUtils.generateQrBitmap(QrCodeUtils.encodeDirectPayload(payload), 560)
        } else {
            null
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Sender card: create local-only hotspot & show QR
        item {
            Card(
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.WifiTethering, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "我是发送方（无网开热点生成二维码）",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "无需路由器、不耗手机流量。开启热点后仍可调整文件，点更新共享后让对方刷新。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "当前待发：${queuedFiles.size} 个文件/应用",
                            style = MaterialTheme.typography.labelLarge,
                            color = if (queuedFiles.isNotEmpty()) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        FilledTonalButton(onClick = onGoPickFiles, shape = RoundedCornerShape(10.dp)) {
                            Text(if (queuedFiles.isEmpty()) "去选文件/应用" else "调整列表")
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    if (activeHotspot == null) {
                        Button(
                            onClick = onStartHotspot,
                            modifier = Modifier.fillMaxWidth().height(48.dp),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Default.WifiTethering, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("开启无网临时热点并生成二维码")
                        }
                    } else {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            if (qrBitmap != null) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(Color.White)
                                        .padding(14.dp)
                                ) {
                                    Image(
                                        bitmap = qrBitmap.asImageBitmap(),
                                        contentDescription = "热点直连二维码",
                                        modifier = Modifier.size(220.dp)
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                text = "热点名称：${activeHotspot.ssid}",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "密码：${activeHotspot.password}   |   IP：${activeHotspot.ip}:$port",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "已共享 $sharedCount 项，限一台设备。更新后对方无需重新扫码。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.secondary
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            FilledTonalButton(onClick = onPublish, modifier = Modifier.fillMaxWidth()) {
                                Text("更新共享（${queuedFiles.size} 项）")
                            }
                            OutlinedButton(
                                onClick = onStopHotspot,
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Icon(Icons.Default.WifiOff, contentDescription = null)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("关闭临时热点")
                            }
                        }
                    }

                    if (!hotspotError.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = hotspotError,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }

        // Receiver card: scan QR to auto-join hotspot and pull files
        item {
            Card(
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.QrCodeScanner, contentDescription = null, tint = MaterialTheme.colorScheme.secondary)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "我是接收方（扫码一键连热点收文件）",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "扫描发送方屏幕上的二维码，系统会弹出「连接此网络」确认框，连接后可选择要接收的文件。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(12.dp))

                    when (clientState) {
                        is HotspotClientState.Connecting -> {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                                Spacer(modifier = Modifier.width(10.dp))
                                Text("正在连接热点：${clientState.ssid} ...", style = MaterialTheme.typography.bodyMedium)
                            }
                            Spacer(modifier = Modifier.height(10.dp))
                        }
                        is HotspotClientState.Connected -> {
                            Text(
                                text = "已连接到热点：${clientState.ssid}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.secondary,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            if (canRefresh) {
                                FilledTonalButton(onClick = onRefresh,modifier = Modifier.fillMaxWidth()) { Text("刷新对方共享列表") }
                                Text("反向发送请在「发送」页选择已连接的热点设备",style = MaterialTheme.typography.bodySmall)
                            }
                            OutlinedButton(
                                onClick = onDisconnectClient,
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text("断开热点直连")
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                        }
                        is HotspotClientState.Failed -> {
                            Text(
                                text = clientState.reason,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                        }
                        HotspotClientState.Idle -> {}
                    }

                    Button(
                        onClick = onStartQrScan,
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.QrCodeScanner, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("扫描发送方二维码")
                    }
                }
            }
        }
    }
}
