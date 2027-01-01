package com.fastdrop.transfer.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.TextButton
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.fastdrop.transfer.platform.AppSettings
import com.fastdrop.transfer.protocol.TrustedDevice

@Composable
fun SettingsDialog(
    deviceName: String,
    settings: AppSettings,
    trustedDevices: List<TrustedDevice>,
    onRenameDevice: (String) -> Unit,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit,
    onManageParts: () -> Unit,
    onChooseFolder: () -> Unit,
    onOpenFolder: () -> Unit,
    checkingFolder: Boolean,
    onRemoveTrustedDevice: (String) -> Unit,
    onAutomatic: (String, Boolean) -> Unit = { _, _ -> },
    onDismiss: () -> Unit
) {
    var nameDraft by rememberSaveable(deviceName) { mutableStateOf(deviceName) }

    FoldDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth(0.96f)
                .fillMaxHeight(0.86f),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "设置与偏好",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "关闭")
                    }
                }

                HorizontalDivider()

                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    item {
                        Text("CrossDrop  ·  v${com.fastdrop.transfer.BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "本机名称",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = nameDraft,
                                onValueChange = { nameDraft = it.take(60) },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Button(
                                onClick = { onRenameDevice(nameDraft) },
                                enabled = nameDraft.isNotBlank() && nameDraft.trim() != deviceName,
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text("保存")
                            }
                        }
                    }

                    item {
                        HorizontalDivider()
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "传输与保存设置",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }

                    item {
                        Column {
                            Text("默认接收目录",style = MaterialTheme.typography.titleSmall)
                            Text(if (checkingFolder) "正在验证目录读写与续传能力…" else settings.receiveLabel,
                                style = MaterialTheme.typography.bodyMedium,color = MaterialTheme.colorScheme.primary)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                TextButton(onClick = onChooseFolder, enabled = !checkingFolder) { Text("选择目录") }
                                TextButton(onClick = onOpenFolder, enabled = !checkingFolder) { Text("打开目录") }
                                if (settings.receiveTree.isNotEmpty()) TextButton(onClick = {
                                    onUpdateSettings { it.copy(receiveTree = "",receiveLabel = "Download/极速互传") }
                                }, enabled = !checkingFolder) { Text("恢复默认") }
                            }
                            Text("请选择本机或存储卡上的可写子目录。续传请使用原目录，勿移动临时文件。云盘速度和可用空间取决于服务商。",
                                style = MaterialTheme.typography.bodySmall,color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    item {
                        SettingSwitchRow(
                            title = "接收前选择保存位置",
                            subtitle = "每批文件都可临时换目录，包括信任设备和网页上传。临时选择仅本批有效。",
                            checked = settings.askDestination,
                            onCheckedChange = { v -> onUpdateSettings { it.copy(askDestination = v) } }
                        )
                    }
                    item {
                        SettingSwitchRow(
                            title = "媒体自动归类",
                            subtitle = "图片、视频、音频分别存入系统图片、影片和音乐目录。关闭后统一存入接收目录。整文件夹保留层级，临时选择的目录优先。",

                            checked = settings.saveMediaToGallery,
                            onCheckedChange = { v -> onUpdateSettings { it.copy(saveMediaToGallery = v) } }
                        )
                    }

                    item {
                        SettingSwitchRow(
                            title = "发送完成后自动清空待发列表",
                            subtitle = "全部文件发送成功时自动清空队列，避免下次误重复发送",
                            checked = settings.autoClearQueueOnSend,
                            onCheckedChange = { v -> onUpdateSettings { it.copy(autoClearQueueOnSend = v) } }
                        )
                    }

                    item {
                        SettingSwitchRow(
                            title = "传输期间保持屏幕常亮",
                            subtitle = "传输或开启热点时保持亮屏。关闭可省电，传输性能锁仍会启用。",
                            checked = settings.keepScreenOnDuringTransfer,
                            onCheckedChange = { v -> onUpdateSettings { it.copy(keepScreenOnDuringTransfer = v) } }
                        )
                    }

                    item {
                        SettingSwitchRow(
                            title = "传输完成轻震提示",
                            subtitle = "文件/文本发送或接收完成时轻震一下提醒",
                            checked = settings.vibrateOnComplete,
                            onCheckedChange = { v -> onUpdateSettings { it.copy(vibrateOnComplete = v) } }
                        )
                    }

                    item {
                        SettingSwitchRow(
                            title = "临时隐私模式",
                            subtitle = "新传输和文本只在本次运行中展示，收到的文件仍正常保存",
                            checked = settings.privateMode,
                            onCheckedChange = { v -> onUpdateSettings { it.copy(privateMode = v) } }
                        )
                    }
                    item {
                        SettingSwitchRow(
                            title = "后台接收待命",
                            subtitle = if (settings.standbyEnabled) "锁屏或切换应用后仍可接收，通知栏可随时停止。时长从后台空闲时算起。"
                                else "关闭时，离开应用空闲约 1 分钟后停止发现。正在传输、热点和网页共享不受影响。",
                            checked = settings.standbyEnabled,
                            onCheckedChange = { value -> onUpdateSettings { it.copy(standbyEnabled = value) } }
                        )
                        if (settings.standbyEnabled) Row {
                            for (minutes in listOf(3,10,30,0)) {
                                androidx.compose.material3.TextButton(onClick = { onUpdateSettings { it.copy(standbyMinutes = minutes) } }) {
                                    val label = if (minutes == 0) "常开" else "$minutes 分"
                                    Text(if (settings.standbyMinutes == minutes) "✓$label" else label)
                                }
                            }
                        }
                        androidx.compose.material3.TextButton(onClick = onManageParts) { Text("管理未完成文件") }
                    }
                    item {
                        SettingSwitchRow(
                            title = "每次接收都确认",
                            subtitle = "开启后，已验证的信任设备也必须逐次确认",
                            checked = settings.manualOnly,
                            onCheckedChange = { v -> onUpdateSettings { it.copy(manualOnly = v) } }
                        )
                    }
                    item { CrashLogEntry() }

                    item {
                        HorizontalDivider()
                        Spacer(modifier = Modifier.height(4.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Default.VerifiedUser,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.secondary
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "信任设备白名单 (${trustedDevices.size})",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.secondary
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "发送时记住设备只免除发送确认。右侧开关允许自动接收文件和文本。逐次确认和每批选择目录仍优先。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    if (trustedDevices.isEmpty()) {
                        item {
                            Text(
                                text = "暂无信任设备",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 8.dp)
                            )
                        }
                    } else {
                        items(trustedDevices, key = { it.deviceId }) { dev ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(dev.deviceName, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                    Text(
                                        text = dev.brand + if (dev.autoReceive) " · 自动接收" else " · 仅发送免确认",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Switch(checked = dev.autoReceive, onCheckedChange = { onAutomatic(dev.deviceId, it) })
                        IconButton(onClick = { onRemoveTrustedDevice(dev.deviceId) }) {
                                    Icon(Icons.Default.DeleteOutline, contentDescription = "移除信任")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(text = title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
