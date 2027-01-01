package com.fastdrop.transfer

import androidx.core.content.edit
import android.app.Application
import android.os.SystemClock
import android.net.ConnectivityManager
import android.net.Network
import com.fastdrop.transfer.platform.HotspotClientState
import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.fastdrop.transfer.platform.AndroidFileStorage
import com.fastdrop.transfer.platform.AppSettingsStore
import com.fastdrop.transfer.platform.HotspotManager
import com.fastdrop.transfer.platform.InstalledAppsProvider
import com.fastdrop.transfer.platform.TransferForegroundService
import com.fastdrop.transfer.platform.ForegroundRequests
import com.fastdrop.transfer.platform.CrashEvent
import com.fastdrop.transfer.platform.CrashLogs
import com.fastdrop.transfer.protocol.ReceivePhase
import com.fastdrop.transfer.protocol.TransferEngine
import com.fastdrop.transfer.platform.DeviceIdentity
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.channels.Channel
import com.fastdrop.transfer.protocol.StandbyPolicy
import java.util.concurrent.atomic.AtomicBoolean

class FastDropApp : Application() {
    internal var crashLogs: CrashLogs? = null
        private set

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // Cover provider and application startup as well as activities and background workers.
        crashLogs = runCatching { CrashLogs(this).also { it.install() } }.getOrNull()
    }

    lateinit var settingsStore: AppSettingsStore
        private set

    lateinit var fileStorage: AndroidFileStorage
        private set

    lateinit var installedAppsProvider: InstalledAppsProvider
        private set

    lateinit var hotspotManager: HotspotManager
        private set

    lateinit var engine: TransferEngine
        private set

    val ready = MutableStateFlow<Boolean?>(null)
    val initialized get() = ready.value == true
    @Volatile private var lastServiceUpdateMs = 0L
    @Volatile var visible = false
    private val lifecycle = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    var temporaryIdentity = false
        private set
    private val signals = Channel<Unit>(Channel.CONFLATED)
    private val stopRequested = AtomicBoolean(false)
    internal val foregroundRequests = ForegroundRequests {
        crashLogs?.mark(CrashEvent.SERVICE_REQUEST)
        TransferForegroundService.launch(this).also { if (!it) crashLogs?.mark(CrashEvent.SERVICE_FAILED) }
    }
    private val promotionFailed = AtomicBoolean(false)
    private val policy = StandbyPolicy()
    private val offerAlert by lazy { com.fastdrop.transfer.platform.OfferAlert(this) }
    @Volatile private var status = ""
    @Volatile private var listening = false
    @Volatile private var seen = false
    private var deadline: Job? = null
    private fun schedule(ms: Long) {
        deadline?.cancel()
        deadline = lifecycle.launch { delay(ms); refresh() }
    }
    private var lastNotice = ""
    private var lastLock = false
    private var serviceFailed = false

    private fun refresh() { signals.trySend(Unit) }
    internal fun foregroundUnavailable() {
        crashLogs?.mark(CrashEvent.SERVICE_FAILED)
        promotionFailed.set(true)
        refresh()
    }
    fun visibilityChanged(active: Boolean) {
        crashLogs?.mark(if (active) CrashEvent.VISIBLE else CrashEvent.BACKGROUND)
        visible = active
        if (active) seen = true
        refresh()
    }

    // Only this worker starts/stops discovery. UI callbacks never wait for socket I/O.
    private suspend fun reconcile() {
        if (!seen || !initialized) return
        deadline?.cancel()
        deadline = null
        val failed = promotionFailed.getAndSet(false)
        if (failed) lastNotice = ""
        if (stopRequested.getAndSet(false)) {
            offerAlert.update(null)
            settingsStore.updateSettings { it.copy(standbyEnabled = false) }
            engine.cancelAllActiveTransfers()
            engine.setWebPortalEnabled(false)
            withContext(Dispatchers.Main) {
                hotspotManager.stopLocalHotspot()
                hotspotManager.disconnectFromHotspot()
            }
            engine.clearDirectToken()
            lastNotice = ""
            if (!visible) {
                engine.stop()
                listening = false
                return
            }
            engine.setBanner("已停止后台待命和当前任务，仍可在前台接收")
        }
        val now = SystemClock.elapsedRealtime()
        val settings = settingsStore.settings.value
        val client = hotspotManager.clientState.value
        val linked = client is HotspotClientState.Connected || client is HotspotClientState.Connecting
        val busy = engine.isBusyTransferring.value
        val active = busy || linked || engine.hotspotActive.value || engine.webPortalEnabled.value
        val offer = engine.pendingOffer.value
        val waiting = offer != null
        val decision = policy.evaluate(now,visible,settings.standbyEnabled,settings.standbyMinutes,active,waiting)
        offerAlert.update(offer?.offerId?.takeIf { decision.offerAlert })
        policy.nextCheckMs?.let(::schedule)
        engine.setDiscoveryVisible(visible)
        if (decision.listen && !listening && (visible || active)) {
            engine.start()
            listening = engine.isListening
            if (!listening) schedule(5000)
        } else if (!decision.listen && listening && !visible && !engine.isBusyTransferring.value) {
            engine.stop()
            listening = false
        }
        if (!decision.notify || !listening) {
            if (lastNotice.isNotEmpty()) withContext(Dispatchers.Main.immediate) {
                foregroundRequests.update(null)
            }
            lastNotice = ""
            serviceFailed = false
            return
        }
        val msg = when {
            engine.web()?.request?.value != null -> "浏览器请求连接，点此核对并授权"
            waiting -> "有设备请求发送，点此确认"
            status.isNotEmpty() -> status
            linked -> "已连接临时热点，可双向互传"
            else -> "后台接收待命中 · 点停止可退出"
        }
        if (lastLock == busy && msg == lastNotice) return
        if (lastLock == busy && now - lastServiceUpdateMs < 500 &&
            msg.startsWith("传输中") && lastNotice.startsWith("传输中")) {
            schedule(500 - (now - lastServiceUpdateMs))
            return
        }
        if (serviceFailed && !visible) return
        lastServiceUpdateMs = now
        if (!failed && withContext(Dispatchers.Main.immediate) { foregroundRequests.update(msg) }) {
            lastNotice = msg
            lastLock = busy
            serviceFailed = false
        } else {
            if (!serviceFailed) engine.setBanner("后台待命受限，请保持应用在前台")
            serviceFailed = true
            if (visible) schedule(5000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        offerAlert.clearStale()
        lifecycle.launch { runCatching { crashLogs?.clean() } }
        settingsStore = AppSettingsStore(this)
        fileStorage = AndroidFileStorage(
            context = this,
            settings = { settingsStore.settings.value }
        )
        installedAppsProvider = InstalledAppsProvider(this)

        hotspotManager = HotspotManager(
            context = this,
            onHotspotStateChanged = { active ->
                if (initialized) engine.setHotspotActive(active)
            }
        )

        lifecycle.launch { fileStorage.cleanOldGrants(settingsStore::loadRecords); ready.value = initialize(); refresh() }
    }
    fun retryIdentity(temporary: Boolean,reset: Boolean) {
        if (!ready.compareAndSet(false,null)) return
        lifecycle.launch {
            ready.value = initialize(temporary,reset)
            refresh()
        }
    }
    private fun initialize(temporary: Boolean = false, reset: Boolean = false): Boolean {
        val savedName = getSharedPreferences("fastdrop_prefs", Context.MODE_PRIVATE)
            .getString("device_name", null)?.takeIf { it.isNotBlank() } ?: buildDefaultDeviceName()
        val identity = runCatching {
            if (reset) DeviceIdentity.reset()
            if (temporary) DeviceIdentity.temporary() else DeviceIdentity.load()
        }.getOrNull() ?: return false
        engine = TransferEngine(
            security = identity,
            allowParallel = {
                val power = getSystemService(android.os.PowerManager::class.java)
                !power.isPowerSaveMode && power.currentThermalStatus < android.os.PowerManager.THERMAL_STATUS_MODERATE
            },
            privateMode = { settingsStore.settings.value.privateMode },
            initialDeviceName = savedName,
            brand = Build.MANUFACTURER.replaceFirstChar { it.uppercase() },
            platform = "Android ${Build.VERSION.RELEASE}",
            fileSink = fileStorage,
            persistenceStore = settingsStore,
            onReceivePhase = { phase ->
                crashLogs?.mark(when (phase) {
                    ReceivePhase.AUTOMATIC -> CrashEvent.OFFER_AUTO
                    ReceivePhase.CONFIRM -> CrashEvent.OFFER_CONFIRM
                    ReceivePhase.VERIFY -> CrashEvent.VERIFY
                })
            },
            autoClearQueueProvider = { settingsStore.settings.value.autoClearQueueOnSend },
            onForegroundNeededChanged = { needed, summary ->
                status = if (needed) summary else ""
                refresh()
            },
            onTransferFinishedFeedback = { _, _ ->
                if (settingsStore.settings.value.vibrateOnComplete) {
                    triggerGentleVibration()
                }
            }
        )
        temporaryIdentity = temporary
        engine.manualOnly = temporary || settingsStore.settings.value.manualOnly
        if (temporary) engine.setBanner("当前使用临时设备身份，本次需重新核对，重启后将重试系统密钥")
        lifecycle.launch {
            for (ignored in signals) {
                try { reconcile() }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { engine.setBanner("服务状态更新失败，请检查网络和后台权限") }
            }
        }
        lifecycle.launch {
            engine.isBusyTransferring.collectLatest {
                crashLogs?.mark(if (it) CrashEvent.BUSY else CrashEvent.IDLE)
                refresh()
            }
        }
        lifecycle.launch { engine.hotspotActive.collectLatest { refresh() } }
        lifecycle.launch {
            engine.webSession.collectLatest { portal ->
                refresh()
                portal?.request?.collect { refresh() }
            }
        }
        lifecycle.launch { settingsStore.settings.collectLatest { refresh() } }
        lifecycle.launch { engine.pendingOffer.collectLatest { refresh() } }
        lifecycle.launch {
            hotspotManager.clientState.collectLatest {
                if (it is HotspotClientState.Idle || it is HotspotClientState.Failed) engine.forgetHost()
                refresh()
            }
        }
        runCatching {
            getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) { if (listening) engine.refreshPeers() }
                    override fun onLost(network: Network) { if (listening) engine.refreshLocalIp() }
                })
        }
        CoroutineScope(Dispatchers.IO).launch { fileStorage.cleanCache() }
        CoroutineScope(Dispatchers.Main).launch {
            engine.directToken.collectLatest { token ->
                if (token == null && engine.hotspotActive.value) hotspotManager.stopLocalHotspot()
            }
        }
        return true
    }

    fun stopAllActiveForegroundModes() {
        if (!initialized) return
        stopRequested.set(true)
        refresh()
    }

    fun saveDeviceName(newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isNotEmpty()) {
            getSharedPreferences("fastdrop_prefs", Context.MODE_PRIVATE)
                .edit { putString("device_name", trimmed) }
            engine.setDeviceName(trimmed)
        }
    }

    private fun triggerGentleVibration() {
        runCatching {
            val effect = VibrationEffect.createOneShot(70L, VibrationEffect.DEFAULT_AMPLITUDE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.vibrate(effect)
            } else {
                @Suppress("DEPRECATION")
                val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                vibrator.vibrate(effect)
            }
        }
    }

    private fun buildDefaultDeviceName(): String {
        val brand = Build.BRAND.replaceFirstChar { it.uppercase() }
        val model = Build.MODEL
        return if (model.startsWith(brand, ignoreCase = true)) model else "$brand $model"
    }
}
