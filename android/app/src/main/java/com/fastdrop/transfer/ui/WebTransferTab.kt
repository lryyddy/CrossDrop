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
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.fastdrop.transfer.platform.QrCodeUtils
import com.fastdrop.transfer.protocol.SendableFile

@Composable
fun WebTransferTab(
    pin: String,
    session: com.fastdrop.transfer.protocol.WebShare?,
    localIp: String?,
    port: Int,
    webEnabled: Boolean,
    queuedFiles: List<SendableFile>,
    onToggleWeb: (Boolean, Boolean, Boolean) -> Unit,
    onPublish: () -> Unit,
    onRefreshIp: () -> Unit,
    onGoPickFiles: () -> Unit,
    onCopyUrl: (String) -> Unit
) {
    var uploadOnly by remember { androidx.compose.runtime.mutableStateOf(false) }
    var plain by remember(session) { androidx.compose.runtime.mutableStateOf(session?.plain == true) }
    val shared = session?.sharedCount?.collectAsStateWithLifecycle()?.value ?: 0
    val paired = session?.pairedAddress?.collectAsStateWithLifecycle()?.value.orEmpty()
    val webUrl = remember(localIp, port, plain) {
        if (!localIp.isNullOrBlank() && port != 0) "${if (plain) "http" else "https"}://$localIp:$port" else null
    }
    val qrBitmap = remember(webUrl, webEnabled) {
        if (webEnabled && webUrl != null) QrCodeUtils.generateQrBitmap(webUrl, 520) else null
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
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
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Default.Computer, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "网页免装互传（Windows / iPhone）",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        Switch(checked = webEnabled, onCheckedChange = { onToggleWeb(it,uploadOnly,plain) })
                    }

                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "默认关闭。电脑打开下方地址后，点「请求手机授权」，在手机确认即可，闲置 10 分钟自动关闭。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Spacer(modifier = Modifier.height(14.dp))

                    if (!webEnabled) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            androidx.compose.material3.Checkbox(checked = uploadOnly, onCheckedChange = { uploadOnly = it })
                            Text("仅允许上传，不共享待发文件")
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            androidx.compose.material3.Checkbox(checked = plain,onCheckedChange = { plain = it })
                            Text("便捷模式（HTTP，仅限可信 Wi-Fi 或热点）")
                        }
                        if (plain) Text("文件、文字和凭据均不加密，可能被他人读取或篡改。请勿传输敏感内容。", color = MaterialTheme.colorScheme.error)
                    } else if (session != null) {
                        Text(if (paired.isEmpty()) "等待浏览器请求授权" else "已授权  $paired",
                            style = MaterialTheme.typography.titleMedium)
                        if (session.plain) Text("便捷模式 · 未加密",color = MaterialTheme.colorScheme.error)
                        else {
                            Text("加密模式使用自签名证书，浏览器可能提示警告。请先核对 SHA-256 指纹。",style = MaterialTheme.typography.bodySmall)
                            Text(pin.uppercase().chunked(8).joinToString(" "), style = MaterialTheme.typography.labelSmall)
                            if (paired.isEmpty()) Text("备用一次性配对码  ${session.code}")
                        }
                    }
                    if (!webEnabled) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                                .padding(16.dp)
                        ) {
                            Text(
                                text = "网页互传当前已关闭，打开右上角开关后即可在电脑浏览器访问并双向互传文件与文本。",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    } else if (webUrl == null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "未检测到局域网 IP，请先连接 Wi-Fi 或开启个人热点",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(onClick = onRefreshIp) {
                                Icon(Icons.Default.Refresh, contentDescription = "刷新")
                            }
                        }
                    } else {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f))
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = webUrl,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Row {
                                    IconButton(onClick = { onCopyUrl(webUrl) }) {
                                        Icon(Icons.Default.ContentCopy, contentDescription = "复制网址")
                                    }
                                    IconButton(onClick = onRefreshIp) {
                                        Icon(Icons.Default.Refresh, contentDescription = "刷新地址")
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(16.dp))

                            if (qrBitmap != null) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(Color.White)
                                        .padding(14.dp)
                                ) {
                                    Image(
                                        bitmap = qrBitmap.asImageBitmap(),
                                        contentDescription = "网页互传二维码",
                                        modifier = Modifier.size(210.dp)
                                    )
                                }
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = "其他手机用系统相机/浏览器扫码即可打开互传网页",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }

        item {
            Card(
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "网页已共享 $shared 项 · 待发 ${queuedFiles.size} 项",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = if (session?.uploadOnly == true) "本次仅允许上传" else "新选文件需点更新共享，更换浏览器请关闭后重开。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    if (session != null && !session.uploadOnly) FilledTonalButton(onClick = onPublish) {
                        Text("更新共享")
                    }
                    FilledTonalButton(onClick = onGoPickFiles, shape = RoundedCornerShape(10.dp)) {
                        Text("去添加")
                    }
                }
            }
        }
    }
}
