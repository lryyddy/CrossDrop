package com.fastdrop.transfer

import androidx.core.net.toUri
import android.Manifest
import android.provider.DocumentsContract
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Settings
import com.fastdrop.transfer.ui.FoldAlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.activity.viewModels
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import com.fastdrop.transfer.ui.AppPickerState
import com.fastdrop.transfer.ui.TransferShell
import com.fastdrop.transfer.ui.LocalFold
import com.fastdrop.transfer.ui.LocalQrImages
import com.fastdrop.transfer.ui.QrImages
import com.fastdrop.transfer.ui.QrSlot
import com.fastdrop.transfer.ui.separatingFold
import com.fastdrop.transfer.platform.QrCodeUtils
import com.fastdrop.transfer.platform.QrScannerDialog
import com.fastdrop.transfer.protocol.IncomingTransferOffer
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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

// Transient, potentially large or sensitive selections stay out of the saved-state Bundle.
internal class IncomingSelection(val id: String, val all: Set<String>) {
    val selected = mutableStateOf(all)
    val trust = mutableStateOf(false)
    val automatic = mutableStateOf(false)
    var alternate by mutableStateOf<SavePreview?>(null)
}

// Credentials and trust choices live only as long as their exact request.
internal sealed interface HotspotRequest {
    data object Create : HotspotRequest
    class Join(val payload: QrDirectPayload) : HotspotRequest
}

internal class SendConfirmation(val peer: PeerDevice, val text: String?, files: List<SendableFile>,
                                val recipients: List<PeerDevice> = listOf(peer)) {
    val fileIds = if (text == null) files.map { it.id } else emptyList()
    val bytes = text?.toByteArray()?.size?.toLong() ?: files.sumOf { it.size }
    var rememberDevice by mutableStateOf(false)
}

internal class TransferUiState : ViewModel() {
    val qrImages = QrImages()
    val sharedIntents = ArrayDeque<Intent>()
    val tab = MutableStateFlow(0)
    val draft = MutableStateFlow("")
    var hotspotRequest: HotspotRequest? = null
    var chosen by mutableStateOf<Set<String>?>(null)
    val confirmSend = mutableStateOf<SendConfirmation?>(null)
    val scan = mutableStateOf<kotlinx.coroutines.Job?>(null)
    val countScanned = mutableIntStateOf(0)
    val checkingFolder = mutableStateOf(false)
    val parts = mutableStateOf<List<PendingEntry>?>(null)
    var picker by mutableStateOf<AppPickerState?>(null)
    private var incoming: IncomingSelection? = null

    fun selectionFor(offer: IncomingTransferOffer?): IncomingSelection? {
        if (offer == null) incoming = null
        else if (incoming?.id != offer.offerId) {
            incoming = IncomingSelection(offer.offerId, offer.files.mapTo(hashSetOf()) { it.id })
        }
        return incoming
    }
}

class MainActivity : ComponentActivity() {

    private val app by lazy { application as FastDropApp }
    private val ui by viewModels<TransferUiState>()
    private val sharedIntents get() = ui.sharedIntents

    override fun onKeyShortcut(keyCode: Int, event: android.view.KeyEvent): Boolean {
        val tab = keyCode - android.view.KeyEvent.KEYCODE_1
        if (event.hasModifiers(android.view.KeyEvent.META_CTRL_ON) && tab in 0..3) {
            if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) ui.tab.value = tab
            return true
        }
        return super.onKeyShortcut(keyCode, event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) sharedIntents.add(intent)
        setContent {
            CrossDropTheme {
                androidx.compose.runtime.CompositionLocalProvider(
                    LocalFold provides separatingFold(), LocalQrImages provides ui.qrImages
                ) {
                    val ready by app.ready.collectAsState()
                    if (ready == null) {
                        Column(Modifier.padding(32.dp)) { Text("正在准备安全连接…") }
                        return@CompositionLocalProvider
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
                        if (confirm) FoldAlertDialog(onDismissRequest = { confirm = false },title = { Text("重建设备身份？") },
                            text = { Text("旧身份将永久失效，其他手机需重新验证本机。") },
                            confirmButton = { Button(onClick = { confirm = false; tryKey(reset = true) }) { Text("确定重建") } },
                            dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } })
                        return@CompositionLocalProvider
                    }
                    LaunchedEffect(Unit) {
                        while (sharedIntents.isNotEmpty()) handleShareIntent(sharedIntents.removeFirst())
                    }
                    CrossDropMainScreen(
                        app = app,
                        ui = ui,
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

        val app = this.app
        val state = ui
        state.viewModelScope.launch(Dispatchers.IO) {
            val sharedFiles = app.fileStorage.extractSharedFiles(intent)
            if (sharedFiles.isNotEmpty()) {
                val added = app.engine.addQueuedFiles(sharedFiles, replaceExisting = false)
                app.engine.setBanner("已从系统分享导入 $added 个文件，重复或超限 ${sharedFiles.size - added} 个，点击附近设备或无网直连即可发送")
                state.tab.value = 0
                return@launch
            }

            val sharedText = app.fileStorage.extractSharedText(intent)
            if (!sharedText.isNullOrBlank()) {
                state.draft.value = sharedText
                app.engine.setBanner("已从系统分享导入文本，点击附近设备「发文本」即可秒传")
                state.tab.value = 0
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
    ui: TransferUiState,
    onKeepScreenOnChanged: (Boolean) -> Unit,
    onCopyToClipboard: (label: String, text: String) -> Unit,
    onReadClipboard: () -> String,
    onShowToast: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    val externalTabFlow = ui.tab
    val pendingTextFlow = ui.draft
    val currentTab by externalTabFlow.collectAsState()
    val tabState = rememberSaveableStateHolder()

    val pendingTextDraft by pendingTextFlow.collectAsState()
    val settings by app.settingsStore.settings.collectAsState()
    val deviceName by app.engine.deviceName.collectAsState()
    val localIp by app.engine.localIp.collectAsState()
    val serverPort by app.engine.serverPort.collectAsState()
    val queuedFiles by app.engine.queuedFiles.collectAsState()
    val peers by app.engine.peers.collectAsState()
    val activeTransferCount by app.engine.activeTransfers.collectAsStateWithLifecycle()
    val trustedDevices by app.engine.trustedDevices.collectAsState()
    val pendingOffer by app.engine.pendingOffer.collectAsState()
    val webEnabled by app.engine.webPortalEnabled.collectAsState()
    val directToken by app.engine.directToken.collectAsState()
    val statusBanner by app.engine.statusBanner.collectAsState()
    val isBusyTransferring by app.engine.isBusyTransferring.collectAsState()

    val activeHotspot by app.hotspotManager.activeHotspot.collectAsState()
    androidx.compose.runtime.SideEffect {
        if (activeHotspot == null || directToken.isNullOrBlank()) ui.qrImages.clear(QrSlot.HOTSPOT)
        if (!webEnabled) ui.qrImages.clear(QrSlot.WEB)
    }
    val hotspotError by app.hotspotManager.hotspotError.collectAsState()
    val clientState by app.hotspotManager.clientState.collectAsState()

    var showQrScanner by rememberSaveable { mutableStateOf(false) }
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
    fun executeHotspot(request: HotspotRequest) {
        when (request) {
            HotspotRequest.Create -> app.hotspotManager.startLocalHotspot()
            is HotspotRequest.Join -> connectHotspot(request.payload)
        }
    }
    val hotspotPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val request = ui.hotspotRequest
        ui.hotspotRequest = null
        when {
            request == null -> app.engine.setBanner("上次热点操作已失效，请重新扫码或开启热点")
            wifiReady() -> executeHotspot(request)
            else -> app.engine.setBanner(if (Build.VERSION.SDK_INT >= 33) "请在系统设置允许附近设备权限，或改用同一 Wi-Fi 传输"
                else "临时热点需要精确位置权限，请开启定位并授予精确位置，或改用同一 Wi-Fi 传输")
        }
    }
    fun requestHotspot(request: HotspotRequest) {
        if (ui.hotspotRequest != null) return
        if (wifiReady()) executeHotspot(request)
        else {
            ui.hotspotRequest = request
            try { hotspotPermLauncher.launch(wifiPerms) }
            catch (_: RuntimeException) {
                ui.hotspotRequest = null
                app.engine.setBanner("无法请求热点权限，请检查系统设置后重试")
            }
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

    var requestedNotifications by rememberSaveable { mutableStateOf(false) }
    val lifecycle by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val needsNotice = settings.standbyEnabled || webEnabled || activeHotspot != null ||
        clientState is com.fastdrop.transfer.platform.HotspotClientState.Connected || isBusyTransferring || pendingOffer != null
    LaunchedEffect(needsNotice, lifecycle) {
        if (lifecycle != androidx.lifecycle.Lifecycle.State.RESUMED || !needsNotice || requestedNotifications) return@LaunchedEffect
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

    var scan by ui.scan
    var countScanned by ui.countScanned
    if (scan != null) FoldAlertDialog(onDismissRequest = { scan?.cancel() },title = { Text("正在扫描文件夹") },
        text = { Text("已找到 $countScanned 项") },
        confirmButton = { TextButton(onClick = { scan?.cancel() }) { Text("取消") } })
    var folderRequest by rememberSaveable { mutableStateOf<String?>(null) }
    var checkingFolder by ui.checkingFolder
    val incoming = remember(pendingOffer?.offerId) { ui.selectionFor(pendingOffer) }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val request = folderRequest
        folderRequest = null
        if (uri != null && request != null) {
            val offer = app.engine.pendingOffer.value?.takeIf { it.offerId == request }
            if (request == "default" || offer != null) {
                checkingFolder = true
                ui.viewModelScope.launch {
                    try {
                        val where = withContext(Dispatchers.IO) { app.fileStorage.chooseFolder(uri) }
                        if (offer == null) {
                            app.settingsStore.updateSettings { it.copy(receiveTree = where.tree,receiveLabel = where.label) }
                        Toast.makeText(app, "接收目录已更新", Toast.LENGTH_SHORT).show()
                        } else {
                            val preview = withContext(Dispatchers.IO) { offer.inspect(where) }
                        if (app.engine.pendingOffer.value === offer) ui.selectionFor(offer)?.alternate = preview
                        }
                    } catch (e: Exception) {
                    Toast.makeText(app, e.message ?: "请重新选择可写的本地目录", Toast.LENGTH_SHORT).show()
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
            scan = ui.viewModelScope.launch {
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
            ui.viewModelScope.launch(Dispatchers.IO) {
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
            ui.viewModelScope.launch(Dispatchers.IO) {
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

    var confirmSend by ui.confirmSend
    fun send(request: SendConfirmation) {
        if (!app.engine.sendMany(request.recipients, request.fileIds, request.text)) return
        request.text?.let { pendingTextFlow.compareAndSet(it, "") }
        if (request.rememberDevice) request.recipients.forEach(app.engine::rememberRecipient)
        ui.chosen = null
        externalTabFlow.value = 1
    }
    fun verified(peer: PeerDevice) =
        peer.verifiedByQr || (!app.temporaryIdentity && peer.deviceId in trustedIdSet)
    fun requestSend(devices: List<PeerDevice>, text: String?) {
        val targets = devices.distinctBy { it.deviceId }
        if (targets.isEmpty()) return
        val request = SendConfirmation(targets.first(), text, queuedFiles, targets)
        when {
            targets.any { it.protocolVersion != PROTOCOL_VERSION } -> app.engine.setBanner(UPGRADE)
            text != null && request.bytes > MAX_TEXT -> app.engine.setBanner("文字超过 128 KB，请改为文件发送")
            targets.all(::verified) -> send(request)
            else -> confirmSend = request
        }
    }
    confirmSend?.let { request ->
        FoldAlertDialog(onDismissRequest = { confirmSend = null },
            title = { Text("确认接收设备 · ${request.recipients.size} 台") },
            text = { LazyColumn(Modifier.heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    Text(if (request.text == null) "每台发送 ${request.fileIds.size} 个文件 · ${formatBytes(request.bytes)}"
                        else "每台发送文本 · ${formatBytes(request.bytes)}")
                    Text("本机设备码 ${app.engine.deviceId.shortPin()}，请核对接收端设备码。")
                }
                items(request.recipients, key = { it.deviceId }) { device ->
                    Text("${device.deviceName} · ${device.deviceId.shortPin()}" + if (verified(device)) " · 已验证" else "")
                    if (!device.streaming) Text("若对方未显示 6 位设备码，请扫码连接或升级后再核对。")
                }
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(request.rememberDevice, { request.rememberDevice = it })
                        Text("记住这些设备，下次发送免确认")
                    }
                }
            } },
            confirmButton = { Button(onClick = {
                confirmSend = null
                send(request)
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
            FoldAlertDialog(onDismissRequest = { req.decision.complete(false) },
                title = { Text("允许这台电脑连接？") },
                text = { Text("请核对电脑 IP  ${req.ip}\n允许上传文件和文字，下载已共享的 ${session.files.size} 项。" +
                    if (session.plain) "\n便捷模式未加密，请仅在可信网络使用。" else "") },
                confirmButton = { Button(onClick = { req.decision.complete(true) }) { Text("允许") } },
                dismissButton = { TextButton(onClick = { req.decision.complete(false) }) { Text("拒绝") } })
        }
    }
    var parts by ui.parts
    parts?.let { entries ->
        FoldAlertDialog(onDismissRequest = { parts = null },title = { Text("未完成文件") },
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


    TransferShell(
        tab = currentTab, queued = queuedFiles.size, active = activeTransferCount,
        select = { externalTabFlow.value = it },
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
                    modifier = Modifier.weight(1f).heightIn(max = 80.dp).verticalScroll(rememberScrollState())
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

        VerificationStatus(app.engine)
        Box(modifier = Modifier.weight(1f)) {
            tabState.SaveableStateProvider(currentTab) {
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
                        onPickApps = { ui.picker = AppPickerState() },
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
                        onSendFilesToPeer = { requestSend(listOf(it),null) },
                        onSendTextToPeer = { peer, text -> requestSend(listOf(peer),text) },
                        chosen = ui.chosen,
                        onChoose = { ui.chosen = it },
                        onSendMany = ::requestSend,
                        onJumpHotspotDirect = { externalTabFlow.value = 2 },
                        onJumpWebTransfer = { externalTabFlow.value = 3 }
                    )

                    1 -> ReceiveTab(
                        pin = app.engine.deviceId,
                        onRetryFailed = { app.engine.retryFailed() },
                        onResumeAll = app.engine::resumeAll,
                        onPauseAll = { ui.viewModelScope.launch(Dispatchers.IO) { app.engine.pauseAll() } },
                        deviceName = deviceName,
                        localIp = localIp,
                        port = serverPort,
                        destinationLabel = settings.destination.description,
                        onOpenFolder = ::openFolder,
                        trustedCount = trustedDevices.size,
                        records = app.engine.records.collectAsStateWithLifecycle().value,
                        summary = app.engine.overview.collectAsStateWithLifecycle().value,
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
                        onPauseRecord = { id -> ui.viewModelScope.launch(Dispatchers.IO) { app.engine.pauseTransfer(id) } },
                        onCancelBatch = { id -> ui.viewModelScope.launch(Dispatchers.IO) { app.engine.cancelBatch(id) } },
                        onCancelRecord = { id -> ui.viewModelScope.launch(Dispatchers.IO) { app.engine.cancelTransfer(id) } },
                        onCancelAll = { ui.viewModelScope.launch(Dispatchers.IO) { app.engine.cancelAllActiveTransfers() } },
                        onRetryRecord = { app.engine.retryTransfer(it) },
                        onDeleteRecord = { app.engine.deleteRecord(it) },
                        onRequeue = { row ->
                            val message = row.textContent
                            if (message != null) {
                                if (pendingTextFlow.compareAndSet("", message) || pendingTextFlow.value == message)
                                    externalTabFlow.value = 0
                                else onShowToast("已有待发文字，请先处理草稿")
                            } else ui.viewModelScope.launch {
                                val added = withContext(Dispatchers.IO) {
                                    val file = app.fileStorage.fromHistory(row) ?: return@withContext null
                                    app.engine.addQueuedFiles(listOf(file))
                                }
                                if (added == null) app.engine.setBanner("原文件已变更、不可读或授权已过期，请重新选择")
                                else externalTabFlow.value = 0
                            }
                        },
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
                        onStartHotspot = { requestHotspot(HotspotRequest.Create) },
                        onStopHotspot = {
                            app.hotspotManager.stopLocalHotspot()
                            app.engine.clearDirectToken()
                        },
                        onStartQrScan = { openQrScannerWithPermission() },
                        onDisconnectClient = { app.hotspotManager.disconnectFromHotspot() },
                        onGoPickFiles = { externalTabFlow.value = 0 }
                    )

                    3 -> WebTransferTab(
                        pin = app.engine.deviceId,
                        session = webSession,
                        localIp = activeHotspot?.ip ?: localIp,
                        port = webPort,
                        webEnabled = webEnabled,
                        queuedFiles = queuedFiles,
                        onToggleWeb = { enabled,only,plain ->
                            ui.viewModelScope.launch(Dispatchers.IO) { app.engine.setWebPortalEnabled(enabled,only,plain) }
                        },
                        onPublish = app.engine::publishWeb,
                        onRefreshIp = { app.engine.refreshLocalIp() },
                        onGoPickFiles = { externalTabFlow.value = 0 },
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
                ui.viewModelScope.launch { parts = withContext(Dispatchers.IO) { app.engine.partials() } }
            },
            onRemoveTrustedDevice = { app.engine.removeTrustedDevice(it) },
            onAutomatic = app.engine::setAutoReceive,
            onDismiss = { showSettings = false }
        )
    }

    ui.picker?.let { picker ->
        InstalledAppsPickerDialog(
            provider = app.installedAppsProvider,
            state = picker,
            scope = ui.viewModelScope,
            onConfirm = { files ->
                if (ui.picker !== picker) {
                    // Closed while the package was being built. Do not populate a new selection.
                    ui.viewModelScope.launch(Dispatchers.IO) { files.forEach { it.dispose() } }
                } else {
                    picker.close(); ui.picker = null
                    val added = app.engine.addQueuedFiles(files)
                    Toast.makeText(app, "已添加 $added 个应用安装包", Toast.LENGTH_SHORT).show()
                }
            },
            onDismiss = { picker.close(); ui.picker = null }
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
                    else -> requestHotspot(HotspotRequest.Join(payload))
                }
            },
            onDismiss = { showQrScanner = false }
        )
    }

    val offer = pendingOffer
    if (offer != null && incoming != null && incoming.id == offer.offerId) {
        androidx.compose.runtime.key(offer.offerId) {
            val selection = incoming
            val preview = selection.alternate ?: offer.preview
            IncomingOfferDialog(offer, selection, preview, checkingFolder,
                reason = when {
                    offer.browser -> ""
                    app.engine.manualOnly -> "已启用逐次确认"
                    offer.askLocation -> "已启用每批选择保存目录"
                    !offer.preview.fits(offer.files) -> "默认目录不可用或空间不足"
                    trustedDevices.any { it.deviceId == offer.senderId && !it.autoReceive } -> "已记住此设备，尚未允许自动接收"
                    else -> ""
                },
                onChoose = { pickFolder(offer.offerId,preview.target) },onReset = { selection.alternate = null },
                onUseDownloads = {
                    checkingFolder = true
                    ui.viewModelScope.launch {
                        try {
                            val result = withContext(Dispatchers.IO) { offer.inspect(ReceiveTarget()) }
                            if (app.engine.pendingOffer.value === offer) selection.alternate = result
                        } finally { checkingFolder = false }
                    }
                })
        }
    }
}

@Composable
private fun VerificationStatus(engine: TransferEngine) {
    val state by engine.verification.collectAsStateWithLifecycle()
    state?.let { value ->
        val seconds = value.seconds
        val eta = if (seconds == null) "正在估算" else "约 ${seconds / 60} 分 ${seconds % 60} 秒"
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
            Text("正在校验断点  ${formatBytes(value.done)} / ${formatBytes(value.total)}  ·  $eta",
                style = MaterialTheme.typography.bodySmall)
            androidx.compose.material3.LinearProgressIndicator(
                progress = { (value.done.toFloat() / value.total).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
        }
    }
}

@Composable
private fun IncomingOfferDialog(offer: IncomingTransferOffer, selection: IncomingSelection, preview: SavePreview, checking: Boolean, reason: String,
                                onChoose: () -> Unit, onReset: () -> Unit, onUseDownloads: () -> Unit) {
    var trust by selection.trust
    var automatic by selection.automatic
    val all = selection.all
    var selected by selection.selected
    val files = offer.files.filter { it.id in selected }
    val fits = preview.fits(files)
    val changed = preview !== offer.preview
    FoldAlertDialog(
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
                    if (reason.isNotBlank()) Text(reason, style = MaterialTheme.typography.bodySmall)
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
                    if (!offer.browser) item { TrustOption(trust, automatic, { trust = it; if (!it) automatic = false }, { automatic = it; if (it) trust = true }) }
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
                if (offer.isTextOffer) item { TrustOption(trust, automatic, { trust = it; if (!it) automatic = false }, { automatic = it; if (it) trust = true }) }
            }
        },
        confirmButton = {
            Button(onClick = { offer.onDecision(selected,trust,preview.target,automatic) },
                enabled = offer.isTextOffer || (!checking && fits && selected.isNotEmpty())) {
                Text(when { preview.error != null -> "目录不可用"; !fits -> "空间不足"; else -> "接收" })
            }
        },
        dismissButton = { TextButton(onClick = { offer.onDecision(null,false) }) { Text("拒绝") } }
    )
}

@Composable
private fun TrustOption(trust: Boolean, automatic: Boolean, change: (Boolean) -> Unit, onAuto: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(trust,change)
        Text("已核对设备码，记住设备，发送免确认",style = MaterialTheme.typography.bodySmall)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(automatic,onAuto)
        Text("同时允许自动接收文件和文本",style = MaterialTheme.typography.bodySmall)
    }
}
