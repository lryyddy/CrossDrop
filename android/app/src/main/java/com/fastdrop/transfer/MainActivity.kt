package com.fastdrop.transfer

import androidx.core.net.toUri
import android.Manifest
import android.provider.DocumentsContract
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.heightIn
import com.fastdrop.transfer.protocol.*
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.WifiTethering
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.fastdrop.transfer.platform.QrCodeUtils
import com.fastdrop.transfer.platform.QrScannerDialog
import com.fastdrop.transfer.platform.TransferForegroundService
import com.fastdrop.transfer.protocol.IncomingTransferOffer
import com.fastdrop.transfer.protocol.TransferStatus
import com.fastdrop.transfer.protocol.formatBytes
import com.fastdrop.transfer.ui.HotspotDirectTab
import com.fastdrop.transfer.ui.InstalledAppsPickerDialog
import com.fastdrop.transfer.ui.ReceiveTab
import com.fastdrop.transfer.ui.SendTab
import com.fastdrop.transfer.ui.SettingsDialog
import com.fastdrop.transfer.ui.CrashLogEntry
import com.fastdrop.transfer.platform.CrashEvent
import com.fastdrop.transfer.ui.WebTransferTab
import com.fastdrop.transfer.ui.theme.CrossDropTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val app by lazy { application as FastDropApp }
    private val sharedIntents = ArrayDeque<Intent>()
    private val selectedTabState = MutableStateFlow(0)
    private val pendingTextDraftState = MutableStateFlow("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) sharedIntents.add(intent)
        setContent {
            CrossDropTheme {
                val ready by app.ready.collectAsState()
                if (ready == null) {
                    Column(Modifier.padding(32.dp)) { Text("正在准备安全连接…") }
                    return@CrossDropTheme
                }
                if (ready != true) {
                    var confirm by remember { mutableStateOf(false) }
                    fun tryKey(temporary: Boolean = false, reset: Boolean = false) {
                        app.retryIdentity(temporary,reset)
                    }
                    Column(Modifier.padding(32.dp)) {
                        Text("系统密钥库暂不可用",style = MaterialTheme.typography.titleLarge)
                        Text("请解锁后重试。临时身份仅在本次运行有效，仍使用加密连接，需重新核对设备码。")
                        Button(onClick = { tryKey() }) { Text("重试") }
                        CrashLogEntry()
                        TextButton(onClick = { tryKey(temporary = true) }) { Text("本次使用临时身份") }
                        TextButton(onClick = { confirm = true }) { Text("重建设备身份") }
                    }
                    if (confirm) AlertDialog(onDismissRequest = { confirm = false },title = { Text("重建设备身份？") },
                        text = { Text("旧身份将永久失效，其他手机需重新验证本机。") },
                        confirmButton = { Button(onClick = { confirm = false; tryKey(reset = true) }) { Text("确定重建") } },
                        dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } })
                    return@CrossDropTheme
                }
                LaunchedEffect(Unit) {
                    while (sharedIntents.isNotEmpty()) handleShareIntent(sharedIntents.removeFirst())
                }
                CrossDropMainScreen(
                    app = app,
                    externalTabFlow = selectedTabState,
                    pendingTextFlow = pendingTextDraftState,
                    onKeepScreenOnChanged = { keepOn ->
                        if (keepOn) {
                            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        } else {
                            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        }
                    },
                    onCopyToClipboard = { label, text ->
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText(label, text))
                        Toast.makeText(this, "已复制到剪贴板", Toast.LENGTH_SHORT).show()
                    },
                    onReadClipboard = {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
                    },
                    onShowToast = { msg -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (app.initialized) handleShareIntent(intent) else sharedIntents.add(intent)
    }

    override fun onStart() {
        super.onStart()
        app.visibilityChanged(true)
    }
    override fun onStop() {
        if (!isChangingConfigurations) app.visibilityChanged(false)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (app.initialized) app.engine.refreshPeers()
    }

    private fun handleShareIntent(intent: Intent?) {
        if (!app.initialized) return
        val action = intent?.action ?: return
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return

        lifecycleScope.launch(Dispatchers.IO) {
            val sharedFiles = app.fileStorage.extractSharedFiles(intent)
            if (sharedFiles.isNotEmpty()) {
                val added = app.engine.addQueuedFiles(sharedFiles, replaceExisting = false)
                app.engine.setBanner("已从系统分享导入 $added 个文件，重复或超限 ${sharedFiles.size - added} 个，点击下方设备或无网直连即可发送")
                selectedTabState.value = 0
                return@launch
            }

            val sharedText = app.fileStorage.extractSharedText(intent)
            if (!sharedText.isNullOrBlank()) {
                pendingTextDraftState.value = sharedText
                app.engine.setBanner("已从系统分享导入文本，点击下方设备「发文本」即可秒传")
                selectedTabState.value = 0
            } else {
                app.engine.setBanner("未能读取系统分享的内容，请重试或从「已装应用」直接选择")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CrossDropMainScreen(
    app: FastDropApp,
    externalTabFlow: MutableStateFlow<Int>,
    pendingTextFlow: MutableStateFlow<String>,
    onKeepScreenOnChanged: (Boolean) -> Unit,
    onCopyToClipboard: (label: String, text: String) -> Unit,
    onReadClipboard: () -> String,
    onShowToast: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    var currentTab by remember { mutableIntStateOf(0) }
    val externalTab by externalTabFlow.collectAsState()
    LaunchedEffect(externalTab) {
        currentTab = externalTab
    }

    val pendingTextDraft by pendingTextFlow.collectAsState()
    val settings by app.settingsStore.settings.collectAsState()
    val deviceName by app.engine.deviceName.collectAsState()
    val localIp by app.engine.localIp.collectAsState()
    val serverPort by app.engine.serverPort.collectAsState()
    val queuedFiles by app.engine.queuedFiles.collectAsState()
    val peers by app.engine.peers.collectAsState()
    val records by app.engine.records.collectAsState()
    val trustedDevices by app.engine.trustedDevices.collectAsState()
    val pendingOffer by app.engine.pendingOffer.collectAsState()
    val webEnabled by app.engine.webPortalEnabled.collectAsState()
    val directToken by app.engine.directToken.collectAsState()
    val statusBanner by app.engine.statusBanner.collectAsState()
    val isBusyTransferring by app.engine.isBusyTransferring.collectAsState()

    val activeHotspot by app.hotspotManager.activeHotspot.collectAsState()
    val hotspotError by app.hotspotManager.hotspotError.collectAsState()
    val clientState by app.hotspotManager.clientState.collectAsState()

    var showAppsPicker by remember { mutableStateOf(false) }
    var showQrScanner by remember { mutableStateOf(false) }
    var showSettings by rememberSaveable { mutableStateOf(false) }

    // Keep screen on dynamically while transferring or running offline hotspot if enabled in Settings
    val keepScreenOn = settings.keepScreenOnDuringTransfer && (isBusyTransferring || activeHotspot != null)
    LaunchedEffect(keepScreenOn) {
        onKeepScreenOnChanged(keepScreenOn)
    }

    val trustedIdSet = remember(trustedDevices) { trustedDevices.map { it.deviceId }.toSet() }

    // Runtime permissions helper
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    var qrWaiting by remember { mutableStateOf<QrDirectPayload?>(null) }
    fun connectHotspot(payload: QrDirectPayload) {
        app.engine.setBanner("正在连接 ${payload.ssid}，请在系统弹窗确认")
        app.hotspotManager.connectToHotspot(payload.ssid, payload.password, payload.security,
            onConnected = { socketFactory, gateway ->
                app.engine.pullFromDirectHost(
                    ip = gateway ?: payload.ip, port = payload.port, token = payload.token,
                    fallbackDeviceName = payload.deviceName, pin = payload.pin, socketFactory = socketFactory
                )
                externalTabFlow.value = 1
            },
            onFailed = { app.engine.setBanner(it) })
    }
    val wifiPerms = if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        else arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
    fun wifiReady() = wifiPerms.all { ContextCompat.checkSelfPermission(app, it) == PackageManager.PERMISSION_GRANTED }
    fun wifiGranted(payload: QrDirectPayload?) {
        if (payload == null) app.hotspotManager.startLocalHotspot() else connectHotspot(payload)
    }
    val hotspotPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val pending = qrWaiting
        qrWaiting = null
        if (wifiReady()) wifiGranted(pending)
        else app.engine.setBanner(if (Build.VERSION.SDK_INT >= 33) "请在系统设置允许附近设备权限，或改用同一 Wi-Fi 传输"
            else "临时热点需要精确位置权限，请开启定位并授予精确位置，或改用同一 Wi-Fi 传输")
    }
    fun requestHotspot(payload: QrDirectPayload?) {
        if (wifiReady()) wifiGranted(payload)
        else {
            qrWaiting = payload
            hotspotPermLauncher.launch(wifiPerms)
        }
    }

    val cameraPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            showQrScanner = true
        } else {
            onShowToast("需要相机权限才能扫描二维码")
        }
    }

    var requestedNotifications by remember { mutableStateOf(false) }
    val needsNotice = settings.standbyEnabled || webEnabled || activeHotspot != null ||
        clientState is com.fastdrop.transfer.platform.HotspotClientState.Connected || isBusyTransferring
    LaunchedEffect(needsNotice) {
        if (!needsNotice || requestedNotifications) return@LaunchedEffect
        requestedNotifications = true
        val perms = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.filter {
            ContextCompat.checkSelfPermission(app, it) != PackageManager.PERMISSION_GRANTED
        }
        if (perms.isNotEmpty()) {
            permissionLauncher.launch(perms.toTypedArray())
        }
    }

    var scan by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var countScanned by remember { mutableIntStateOf(0) }
    if (scan != null) AlertDialog(onDismissRequest = { scan?.cancel() },title = { Text("正在扫描文件夹") },
        text = { Text("已找到 $countScanned 项") },
        confirmButton = { TextButton(onClick = { scan?.cancel() }) { Text("取消") } })
    var folderRequest by rememberSaveable { mutableStateOf<String?>(null) }
    var checkingFolder by remember { mutableStateOf(false) }
    var alternate by remember(pendingOffer?.offerId) { mutableStateOf<SavePreview?>(null) }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val request = folderRequest
        folderRequest = null
        if (uri != null && request != null) {
            val offer = app.engine.pendingOffer.value?.takeIf { it.offerId == request }
            if (request == "default" || offer != null) {
                checkingFolder = true
                scope.launch {
                    try {
                        val where = withContext(Dispatchers.IO) { app.fileStorage.chooseFolder(uri) }
                        if (offer == null) {
                            app.settingsStore.updateSettings { it.copy(receiveTree = where.tree,receiveLabel = where.label) }
                            onShowToast("接收目录已更新")
                        } else {
                            val preview = withContext(Dispatchers.IO) { offer.inspect(where) }
                            if (app.engine.pendingOffer.value === offer) alternate = preview
                        }
                    } catch (e: Exception) {
                        onShowToast(e.message ?: "请重新选择可写的本地目录")
                    } finally { checkingFolder = false }
                }
            }
        }
    }
    fun pickFolder(request: String, current: ReceiveTarget) {
        if (checkingFolder || folderRequest != null) return
        folderRequest = request
        try {
            val initial = if (current.custom) {
                val tree = current.tree.toUri()
                DocumentsContract.buildDocumentUriUsingTree(tree,DocumentsContract.getTreeDocumentId(tree))
            } else null
            folderPicker.launch(initial)
        } catch (_: Exception) {
            folderRequest = null
            onShowToast("系统文件选择器不可用")
        }
    }
    fun openFolder() {
        val where = settings.destination
        scope.launch {
            val error = withContext(Dispatchers.IO) {
                runCatching { app.fileStorage.space(where) }.exceptionOrNull()
            }
            if (error != null) onShowToast("目录不可用，请在设置中重新选择")
            else if (!app.fileStorage.openFolder(where)) onShowToast("系统无法直接打开，请在文件管理器查看 ${where.label}")
        }
    }
    val treePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            countScanned = 0
            scan = scope.launch {
                try {
                    val (files,errors) = withContext(Dispatchers.IO) {
                        app.fileStorage.resolveTree(uri) { n -> ensureActive(); countScanned = n }
                    }
                    val count = app.engine.addQueuedFiles(files)
                    app.engine.setBanner("文件夹已加入 $count 项 · 跳过 ${errors + files.size - count} 项（不可读、重复或超限）")
                } catch (_: kotlinx.coroutines.CancellationException) { app.engine.setBanner("已取消扫描") }
                catch (_: Exception) { app.engine.setBanner("无法读取文件夹，请检查授权") }
                finally { scan = null }
            }
        }
    }
    // File Picker
    val filePickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            scope.launch(Dispatchers.IO) {
                val items = uris.mapNotNull { app.fileStorage.resolveUri(it, sourceLabel = "文件") }
                val count = app.engine.addQueuedFiles(items)
                if (count < uris.size) app.engine.setBanner("已加入 $count 项 · 不可读 ${uris.size - items.size} 项 · 重复或超限 ${items.size - count} 项")
            }
        }
    }

    // Native Android Photo Picker (P0-3)
    val photoPickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris ->
        if (uris.isNotEmpty()) {
            scope.launch(Dispatchers.IO) {
                val items = uris.mapNotNull { app.fileStorage.resolveUri(it, sourceLabel = "相册") }
                val count = app.engine.addQueuedFiles(items)
                if (count < uris.size) app.engine.setBanner("已加入 $count 项 · 不可读 ${uris.size - items.size} 项 · 重复或超限 ${items.size - count} 项")
            }
        }
    }

    fun openQrScannerWithPermission() {
        app.crashLogs?.mark(CrashEvent.SCAN)
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            showQrScanner = true
        } else {
            try {
                cameraPermLauncher.launch(Manifest.permission.CAMERA)
            } catch (_: RuntimeException) {
                onShowToast("无法请求相机权限，请在系统设置中允许使用相机，或手动输入 IP 连接")
            }
        }
    }

    var confirmSend by remember { mutableStateOf<Pair<PeerDevice, String?>?>(null) }
    fun send(peer: PeerDevice, text: String?) {
        if (text == null) app.engine.sendQueuedFilesToPeer(peer)
        else { app.engine.sendTextToPeer(peer,text); pendingTextFlow.value = "" }
        currentTab = 1
        externalTabFlow.value = 1
    }
    fun requestSend(peer: PeerDevice, text: String?) {
        when {
            peer.protocolVersion != PROTOCOL_VERSION -> app.engine.setBanner(UPGRADE)
            text != null && text.toByteArray().size > MAX_TEXT -> app.engine.setBanner("文字超过 128 KB，请改为文件发送")
            peer.verifiedByQr || (!app.temporaryIdentity && peer.deviceId in trustedIdSet) -> send(peer,text)
            else -> confirmSend = peer to text
        }
    }
    confirmSend?.let { (peer, text) ->
        var rememberPeer by remember(peer.deviceId) { mutableStateOf(false) }
        AlertDialog(onDismissRequest = { confirmSend = null },
            title = { Text("确认接收设备") },
            text = { Column {
                val remote = peer.deviceId.shortPin()
                val local = app.engine.deviceId.shortPin()
                Text("请核对 ${peer.deviceName} 接收页的设备码\n$remote\n\n本机设备码 $local")
                if (!peer.streaming) Text("若对方未显示 6 位设备码，请扫码连接或升级后再核对。")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(rememberPeer,{ rememberPeer = it })
                    Text("记住此设备，下次发送免确认")
                }
            } },
            confirmButton = { Button(onClick = {
                confirmSend = null
                if (rememberPeer) app.engine.rememberRecipient(peer)
                send(peer,text)
            }) { Text("一致，发送") } },
            dismissButton = { TextButton(onClick = { confirmSend = null }) { Text("取消") } })
    }
    val diagnostics by app.engine.diagnostic.collectAsState()
    val webSession by app.engine.webSession.collectAsState()
    val webPort by app.engine.webPort.collectAsState()
    val sharedCount by app.engine.sharedCount.collectAsState()
    val canRefreshHost by app.engine.canRefreshHost.collectAsState()
    webSession?.let { session ->
        val request by session.request.collectAsState()
        request?.let { req ->
            AlertDialog(onDismissRequest = { req.decision.complete(false) },
                title = { Text("允许这台电脑连接？") },
                text = { Text("请核对电脑 IP  ${req.ip}\n允许上传文件和文字，下载已共享的 ${session.files.size} 项。" +
                    if (session.plain) "\n便捷模式未加密，请仅在可信网络使用。" else "") },
                confirmButton = { Button(onClick = { req.decision.complete(true) }) { Text("允许") } },
                dismissButton = { TextButton(onClick = { req.decision.complete(false) }) { Text("拒绝") } })
        }
    }
    var parts by remember { mutableStateOf<List<PendingEntry>?>(null) }
    parts?.let { entries ->
        AlertDialog(onDismissRequest = { parts = null },title = { Text("未完成文件") },
            text = { Column {
                Text("共 ${entries.size} 项 · 约占用 ${formatBytes(entries.sumOf { it.occupied })}。超过 24 小时的断点将在下次启动时尝试清理。")
                LazyColumn(Modifier.heightIn(max = 300.dp)) {
                    items(entries,key = { it.key }) { entry ->
                        Text(entry.path)
                        if (entry.destination.isNotEmpty()) Text(entry.destination,style = MaterialTheme.typography.bodySmall)
                        if (entry.progress == 0L) Text("等待清理")
                        else if (!entry.hasLedger && entry.progress > BLOCK_SIZE) Text("旧版缺少完整校验记录，需重新接收")
                        else Text("可续传 ${formatBytes(entry.progress)}")
                        TextButton(onClick = {
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    val ok = runCatching { app.engine.discardPartial(entry.key) }.isSuccess
                                    app.engine.partials() to ok
                                }
                                parts = result.first
                                onShowToast(if (result.second) "清理完成" else "清理失败，请重新授权原接收目录后重试")
                            }
                        }) { Text("清除 ${formatBytes(entry.occupied)}") }
                    }
                }
            } },confirmButton = { TextButton(onClick = { parts = null }) { Text("完成") } })
    }
    val activeTransferCount = records.count {
        it.status == TransferStatus.TRANSFERRING || it.status == TransferStatus.PENDING
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(androidx.compose.ui.res.stringResource(R.string.app_name), style = MaterialTheme.typography.titleLarge)
                        Text(
                            text = if (localIp != null) "$deviceName  ·  $localIp" else "$deviceName  ·  等待网络",
                            maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { showSettings = true }) {
                        Icon(Icons.Default.Settings, contentDescription = "设置")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        },
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
                NavigationBarItem(
                    selected = currentTab == 0,
                    onClick = { currentTab = 0; externalTabFlow.value = 0 },
                    icon = {
                        BadgedBox(badge = {
                            if (queuedFiles.isNotEmpty()) Badge { Text("${queuedFiles.size}") }
                        }) {
                            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "发送")
                        }
                    },
                    label = { Text("发送") }
                )
                NavigationBarItem(
                    selected = currentTab == 1,
                    onClick = { currentTab = 1; externalTabFlow.value = 1 },
                    icon = {
                        BadgedBox(badge = {
                            if (activeTransferCount > 0) Badge { Text("$activeTransferCount") }
                        }) {
                            Icon(Icons.Default.Download, contentDescription = "接收")
                        }
                    },
                    label = { Text("接收") }
                )
                NavigationBarItem(
                    selected = currentTab == 2,
                    onClick = { currentTab = 2; externalTabFlow.value = 2 },
                    icon = { Icon(Icons.Default.WifiTethering, contentDescription = "无网直连") },
                    label = { Text("无网直连") }
                )
                NavigationBarItem(
                    selected = currentTab == 3,
                    onClick = { currentTab = 3; externalTabFlow.value = 3 },
                    icon = { Icon(Icons.Default.Computer, contentDescription = "网页互传") },
                    label = { Text("网页互传") }
                )
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            if (!statusBanner.isNullOrBlank()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.primaryContainer)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = statusBanner!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = { app.engine.clearBanner() }) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = "关闭提示",
                            tint = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                }
            }

            Box(modifier = Modifier.weight(1f)) {
                when (currentTab) {
                    0 -> SendTab(
                        localIp = localIp,
                        queuedFiles = queuedFiles,
                        pendingTextDraft = pendingTextDraft,
                        peers = peers,
                        trustedDeviceIds = trustedIdSet,
                        onFolder = { treePicker.launch(null) },
                        diagnostics = diagnostics,
                        onDiagnose = {
                            val cm = app.getSystemService(android.net.ConnectivityManager::class.java)
                            val connected = cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
                            val wifi = if (connected) "Wi-Fi 已连接" else "默认网络不是 Wi-Fi"
                            app.engine.diagnose("$wifi · 热点权限" + (if (wifiReady()) "已授权" else "未授权") +
                                (if (activeHotspot != null) " · 热点已开启" else ""))
                        },
                        onPickFiles = { filePickerLauncher.launch(arrayOf("*/*")) },
                        onPickMedia = {
                            photoPickerLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                            )
                        },
                        onPickApps = { showAppsPicker = true },
                        onPendingTextChange = { pendingTextFlow.value = it },
                        onPasteClipboard = {
                            val clip = onReadClipboard()
                            if (clip.isNotBlank()) {
                                pendingTextFlow.value = clip
                            } else {
                                onShowToast("剪贴板为空")
                            }
                        },
                        onRemoveFile = { app.engine.removeQueuedFile(it) },
                        onClearFiles = { app.engine.clearQueuedFiles() },
                        onRefreshPeers = { app.engine.refreshPeers() },
                        onScanPeerQr = { openQrScannerWithPermission() },
                        onManualConnect = { ip, port ->
                            app.engine.connectManualIp(ip, port) {}
                        },
                        onSendFilesToPeer = { requestSend(it,null) },
                        onSendTextToPeer = { peer, text -> requestSend(peer,text) },
                        onJumpHotspotDirect = { currentTab = 2; externalTabFlow.value = 2 },
                        onJumpWebTransfer = { currentTab = 3; externalTabFlow.value = 3 }
                    )

                    1 -> ReceiveTab(
                        pin = app.engine.deviceId,
                        onRetryFailed = { app.engine.retryFailed() },
                        onResumeAll = app.engine::resumeAll,
                        onPauseAll = { scope.launch(Dispatchers.IO) { app.engine.pauseAll() } },
                        deviceName = deviceName,
                        localIp = localIp,
                        port = serverPort,
                        destinationLabel = settings.destination.description,
                        onOpenFolder = ::openFolder,
                        trustedCount = trustedDevices.size,
                        records = records,
                        onOpenSettings = { showSettings = true },
                        onOpenReceivedFile = { record ->
                            if (record.fileName.endsWith(".apks",true)) {
                                val uri = record.savedUriString
                                if (uri != null) scope.launch {
                                    app.engine.setBanner("正在检查拆分安装包…")
                                    val msg = withContext(Dispatchers.IO) {
                                        com.fastdrop.transfer.platform.installArchive(app,uri,record.totalBytes)
                                    }
                                    app.engine.setBanner(msg)
                                }
                            } else {
                            val ok = app.fileStorage.openReceivedFile(record.savedUriString, record.mimeType)
                            if (!ok) {
                                onShowToast("无法直接打开，文件已保存在 ${record.savedDisplayPath ?: "Download/极速互传"}")
                            }
                            }
                        },
                        onCopyText = { text -> onCopyToClipboard("极速互传文本", text) },
                        onOpenUrl = { url ->
                            if (!app.fileStorage.openUrl(url)) {
                                onShowToast("无法打开链接：$url")
                            }
                        },
                        onPauseRecord = { id -> scope.launch(Dispatchers.IO) { app.engine.pauseTransfer(id) } },
                        onCancelBatch = { id -> scope.launch(Dispatchers.IO) { app.engine.cancelBatch(id) } },
                        onCancelRecord = { id -> scope.launch(Dispatchers.IO) { app.engine.cancelTransfer(id) } },
                        onCancelAll = { scope.launch(Dispatchers.IO) { app.engine.cancelAllActiveTransfers() } },
                        onRetryRecord = { app.engine.retryTransfer(it) },
                        onDeleteRecord = { app.engine.deleteRecord(it) },
                        onClearCompleted = { app.engine.clearCompletedRecords() }
                    )

                    2 -> HotspotDirectTab(
                        pin = app.engine.deviceId,
                        deviceName = deviceName,
                        port = serverPort,
                        queuedFiles = queuedFiles,
                        sharedCount = sharedCount,
                        canRefresh = canRefreshHost,
                        onRefresh = app.engine::refreshHost,
                        onPublish = app.engine::publishDirect,
                        directToken = directToken,
                        activeHotspot = activeHotspot,
                        hotspotError = hotspotError,
                        clientState = clientState,
                        onStartHotspot = { requestHotspot(null) },
                        onStopHotspot = {
                            app.hotspotManager.stopLocalHotspot()
                            app.engine.clearDirectToken()
                        },
                        onStartQrScan = { openQrScannerWithPermission() },
                        onDisconnectClient = { app.hotspotManager.disconnectFromHotspot() },
                        onGoPickFiles = { currentTab = 0; externalTabFlow.value = 0 }
                    )

                    3 -> WebTransferTab(
                        pin = app.engine.deviceId,
                        session = webSession,
                        localIp = activeHotspot?.ip ?: localIp,
                        port = webPort,
                        webEnabled = webEnabled,
                        queuedFiles = queuedFiles,
                        onToggleWeb = { enabled,only,plain ->
                            scope.launch(Dispatchers.IO) { app.engine.setWebPortalEnabled(enabled,only,plain) }
                        },
                        onPublish = app.engine::publishWeb,
                        onRefreshIp = { app.engine.refreshLocalIp() },
                        onGoPickFiles = { currentTab = 0; externalTabFlow.value = 0 },
                        onCopyUrl = { url -> onCopyToClipboard("极速互传网址", url) }
                    )
                }
            }
        }
    }

    if (showSettings) {
        SettingsDialog(
            deviceName = deviceName,
            settings = settings,
            trustedDevices = trustedDevices,
            onRenameDevice = {
                app.saveDeviceName(it)
                onShowToast("设备名称已更新")
            },
            onUpdateSettings = { transform ->
                app.settingsStore.updateSettings(transform)
                app.engine.manualOnly = app.temporaryIdentity || app.settingsStore.settings.value.manualOnly
            },
            onChooseFolder = { pickFolder("default",settings.destination) },
            onOpenFolder = ::openFolder,
            checkingFolder = checkingFolder,
            onManageParts = {
                showSettings = false
                scope.launch { parts = withContext(Dispatchers.IO) { app.engine.partials() } }
            },
            onRemoveTrustedDevice = { app.engine.removeTrustedDevice(it) },
            onDismiss = { showSettings = false }
        )
    }

    if (showAppsPicker) {
        InstalledAppsPickerDialog(
            provider = app.installedAppsProvider,
            onConfirm = { files ->
                showAppsPicker = false
                if (files.isNotEmpty()) {
                    val added = app.engine.addQueuedFiles(files)
                    onShowToast("已添加 $added 个应用安装包")
                }
            },
            onDismiss = { showAppsPicker = false }
        )
    }

    if (showQrScanner) {
        QrScannerDialog(
            onScanned = { raw ->
                showQrScanner = false
                val payload = QrCodeUtils.decodeDirectPayload(raw)
                if (payload == null) {
                    onShowToast("未识别到有效的「极速互传」二维码")
                    return@QrScannerDialog
                }
                when {
                    payload.pin.isEmpty() -> onShowToast(UPGRADE)
                    payload.kind == "LAN_DIRECT" -> app.engine.connectManualIp(payload.ip, payload.port, payload.pin) { peer ->
                        if (peer != null) externalTabFlow.value = 0
                    }
                    else -> requestHotspot(payload)
                }
            },
            onDismiss = { showQrScanner = false }
        )
    }

    pendingOffer?.let { offer ->
        androidx.compose.runtime.key(offer.offerId) {
            val preview = alternate ?: offer.preview
            IncomingOfferDialog(offer,preview,checkingFolder,
                onChoose = { pickFolder(offer.offerId,preview.target) },onReset = { alternate = null },
                onUseDownloads = {
                    checkingFolder = true
                    scope.launch {
                        try {
                            val result = withContext(Dispatchers.IO) { offer.inspect(ReceiveTarget()) }
                            if (app.engine.pendingOffer.value === offer) alternate = result
                        } finally { checkingFolder = false }
                    }
                })
        }
    }
}

@Composable
private fun IncomingOfferDialog(offer: IncomingTransferOffer, preview: SavePreview, checking: Boolean,
                                onChoose: () -> Unit, onReset: () -> Unit, onUseDownloads: () -> Unit) {
    var trust by remember { mutableStateOf(false) }
    val all = remember { offer.files.mapTo(hashSetOf()) { it.id } }
    var selected by remember { mutableStateOf<Set<String>>(all) }
    val files = offer.files.filter { it.id in selected }
    val fits = preview.fits(files)
    val changed = preview !== offer.preview
    AlertDialog(
        onDismissRequest = { offer.onDecision(null,false) },
        title = { Text(when {
            offer.isTextOffer -> "接收文本"
            offer.browser -> "接收网页上传"
            else -> "选择要接收的文件"
        }) },
        text = {
            LazyColumn(Modifier.heightIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                item {
                    Text("${offer.senderName} · ${offer.senderIp}",maxLines = 2)
                    if (!offer.browser) Text("请核对发送端设备码 ${offer.senderId.shortPin()}",
                        style = MaterialTheme.typography.labelMedium)
                }
                if (offer.isTextOffer) item {
                    Text("对方请求发送 ${formatBytes(offer.textBytes.toLong())} 的文字，确认后才传输正文。")
                } else {
                    item {
                        Text(if (checking) "正在检查目录…" else "保存至 ${preview.target.description}",
                            style = MaterialTheme.typography.bodyMedium,color = MaterialTheme.colorScheme.primary)
                        if (offer.askLocation || changed || !fits) Row {
                            TextButton(onClick = onChoose,enabled = !checking) { Text("仅本批换目录") }
                            if (changed) TextButton(onClick = onReset,enabled = !checking) { Text("用原设置") }
                            else if (preview.target.custom) TextButton(onClick = onUseDownloads,enabled = !checking) { Text("用下载目录") }
                        }
                        if (changed) Text("本批所有文件写入所选目录。换目录后已有断点保留在原位置。",
                            style = MaterialTheme.typography.bodySmall)
                        Text("已选 ${selected.size}/${all.size} · ${formatBytes(files.sumOf { it.size })}")
                        val needed = preview.required(files)
                        val spaceText = needed.entries.joinToString("\n") { (key,n) ->
                            val label = if (needed.size == 1) "" else if (key == LOCAL_VOLUME) "内部存储 " else "所选存储 "
                            "${label}可用 ${formatBytes(preview.free[key] ?: 0L)} · 需 ${formatBytes(n)}"
                        }
                        Text(preview.error ?: spaceText,style = MaterialTheme.typography.bodySmall,
                            color = if (fits) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
                        Row {
                            TextButton(onClick = { selected = if (selected.size == all.size) emptySet() else all }) {
                                Text(if (selected.size == all.size) "全不选" else "全选")
                            }
                            TextButton(onClick = { selected = offer.files.filter {
                                it.mimeType.startsWith("image/") || it.mimeType.startsWith("video/")
                            }.mapTo(hashSetOf()) { it.id } }) { Text("仅照片视频") }
                        }
                    }
                    if (!offer.browser) item { TrustOption(trust) { trust = it } }
                    items(offer.files,key = { it.id }) { f ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(f.id in selected,{ yes -> selected = if (yes) selected + f.id else selected - f.id })
                            Column {
                                Text(f.path, maxLines = 2, overflow = TextOverflow.Ellipsis,style = MaterialTheme.typography.bodySmall)
                                Text(formatBytes(f.size),style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
                if (offer.isTextOffer) item { TrustOption(trust) { trust = it } }
            }
        },
        confirmButton = {
            Button(onClick = { offer.onDecision(selected,trust,preview.target) },
                enabled = offer.isTextOffer || (!checking && fits && selected.isNotEmpty())) {
                Text(when { preview.error != null -> "目录不可用"; !fits -> "空间不足"; else -> "接收" })
            }
        },
        dismissButton = { TextButton(onClick = { offer.onDecision(null,false) }) { Text("拒绝") } }
    )
}

@Composable
private fun TrustOption(trust: Boolean, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(trust,change)
        Text("已核对设备码，以后信任此设备",style = MaterialTheme.typography.bodySmall)
    }
}
