package com.fastdrop.transfer.protocol

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.*
import java.util.concurrent.*
import javax.net.SocketFactory
import java.io.*

enum class ReceivePhase { AUTOMATIC, CONFIRM, VERIFY }

class TransferEngine(
    private val security: TransportSecurity,
    initialDeviceName: String, val brand: String, val platform: String = "Android",
    fileSink: PlatformFileSink, private val persistenceStore: TransferPersistenceStore,
    private val autoClearQueueProvider: () -> Boolean = { false },
    private val onForegroundNeededChanged: (Boolean, String) -> Unit = { _, _ -> },
    private val onTransferFinishedFeedback: (Boolean, String) -> Unit = { _, _ -> },
    private val privateMode: () -> Boolean = { false },
    private val allowParallel: () -> Boolean = { true },
    private val onReceivePhase: (ReceivePhase) -> Unit = {}
) : ServerEvents {
    val deviceId = security.pin
    val deviceName = MutableStateFlow(initialDeviceName.take(60))
    val queuedFiles = MutableStateFlow<List<SendableFile>>(emptyList())
    val records = MutableStateFlow<List<TransferRecord>>(emptyList())
    private val summary = MutableStateFlow(TransferSummary.from(emptyList()))
    val overview = summary.asStateFlow()
    private val activeCount = MutableStateFlow(0)
    val activeTransfers = activeCount.asStateFlow()

    private fun publish(rows: List<TransferRecord>, totals: TransferSummary = TransferSummary.from(rows)) {
        summary.value = totals
        activeCount.value = totals.active
        records.value = rows
    }
    val trustedDevices = MutableStateFlow<List<TrustedDevice>>(emptyList())
    val pendingOffer = MutableStateFlow<IncomingTransferOffer?>(null)
    val webPort = MutableStateFlow(0)
    val sharedCount = MutableStateFlow(0)
    val canRefreshHost = MutableStateFlow(false)
    private data class DirectHost(val ip: String, val port: Int, val token: String,
                                  val name: String, val pin: String, val factory: SocketFactory?)
    @Volatile private var directHost: DirectHost? = null
    fun refreshHost() {
        if (controls.isEmpty()) directHost?.let { pullDirect(it,null,randomId()) }
    }
    fun forgetHost() { directHost = null; canRefreshHost.value = false }
    fun socketFor(peer: PeerDevice) = directHost?.takeIf { it.pin == peer.deviceId }?.factory
    fun partials() = pipe.pending()
    fun discardPartial(key: String) = pipe.discard(key)
    val webPortalEnabled = MutableStateFlow(false)
    val webSession = MutableStateFlow<WebShare?>(null)
    val directToken = MutableStateFlow<String?>(null)
    val hotspotActive = MutableStateFlow(false)
    val statusBanner = MutableStateFlow<String?>(null)
    val serverPort = MutableStateFlow(DEFAULT_HTTP_PORT)
    val localIp = MutableStateFlow<String?>(null)
    val isBusyTransferring = MutableStateFlow(false)
    val diagnostic = MutableStateFlow("")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pipe = FilePipeline(fileSink)
    val verification get() = pipe.verification
    private val expiry = Channel<Unit>(Channel.CONFLATED)
    private val garbage = Channel<Unit>(Channel.CONFLATED)
    private fun reschedule() { expiry.trySend(Unit) }
    private fun collectLater() { if (owned.isNotEmpty()) garbage.trySend(Unit) }
    private val server = FastHttpServer(security, pipe, this, allowParallel, ::reschedule)
    private val client = FastHttpClient(security)
    private val lan = LanDiscovery(deviceId, { deviceName.value }, brand, platform, { serverPort.value })
    val peers = lan.peers
    private val jobs = ConcurrentHashMap<String,Work>()
    private val controls = ConcurrentHashMap<String,Work>()
    private val retries = ConcurrentHashMap<String,(Set<String>) -> Unit>()
    private val directDecisions = Mutex()
    private val owned = ConcurrentHashMap<String,SendableFile>()
    private val privateRecords = ConcurrentHashMap.newKeySet<String>()
    private val fileRefs = ConcurrentHashMap<String,String>()
    private val dirty = Channel<Unit>(Channel.CONFLATED)
    
    @Volatile private var share: DirectShare? = null
    @Volatile private var started = false
    val isListening get() = started
    @Volatile private var discovery = false
    @Volatile var manualOnly = false
    
    @Volatile private var lastForeground: String? = null

    init {
        scope.launch {
            try {
                val loaded = persistenceStore.loadRecords().map {
                    if (it.active || it.status == TransferStatus.PAUSED) it.copy(status = TransferStatus.FAILED, speedBytesPerSec = 0, errorMessage = "上次传输已中断，重新选择原文件可续传")
                    else it
                }
                synchronized(this@TransferEngine) { publish(records.value + loaded.take(100)) }
                trustedDevices.value = persistenceStore.loadTrustedDevices().filter { it.deviceId.isPin() }
                pipe.clean()
            } catch (_: Exception) { setBanner("历史记录读取失败") }
            for (signal in dirty) {
                try {
                    persistenceStore.saveRecords(records.value.filterNot { it.id in privateRecords }.take(100))
                    persistenceStore.saveTrustedDevices(trustedDevices.value)
                } catch (_: Exception) { setBanner("历史记录或信任设置保存失败，请检查存储空间") }
                delay(80)
            }
        }
        scope.launch {
            // No timer when there is no session with a deadline. Recheck after a
            // transfer completes, because its final activity may extend the lease.
            while (isActive) {
                val wait = maintain()
                if (wait == null) expiry.receive()
                else withTimeoutOrNull(wait) { expiry.receive() }
            }
        }
        scope.launch {
            for (signal in garbage) {
                delay(500) // coalesce edits to a batch without scanning on every progress tick
                releaseUnused()
            }
        }
    }
    private fun maintain(): Long? {
        server.expire()
        val next = server.nextExpiryMs()
        return synchronized(this) {
            if (web()?.expired == true) {
                setWebPortalEnabled(false)
                setBanner("网页共享闲置超时，已关闭")
            }
            val now = System.currentTimeMillis()
            if (!isBusyTransferring.value && share?.let { now - it.lastUsed > 30 * 60_000L } == true) {
                clearDirectToken()
                setBanner("热点分享已过期，请重新开启热点")
            }
            val webDelay = web()?.takeIf { it.active.get() == 0 }?.let { 600_001L - (now - it.lastUsed) }
            val directDelay = share?.takeIf { !isBusyTransferring.value }?.let { 1_800_001L - (now - it.lastUsed) }
            listOfNotNull(next, webDelay, directDelay).minOrNull()?.coerceAtLeast(1L)
        }
    }
    private fun persist() { dirty.trySend(Unit) }
    override fun info() = DeviceAnnouncement("HELLO", deviceId, deviceName.value, brand, platform, serverPort.value, streaming = true)
    override fun web() = webSession.value
    override fun direct() = if (hotspotActive.value) share else null
    @Synchronized fun start(port: Int = DEFAULT_HTTP_PORT, bind: InetAddress? = null, discover: Boolean = true) {
        if (started) return
        try {
            serverPort.value = server.start(scope, port, bind)
            discovery = discover
            if (discover) lan.start(scope)
            started = true
            refreshLocalIp()
        } catch (e: Exception) { server.stop(); setBanner("本地服务未能启动，请检查网络后刷新") }
    }
    @Synchronized fun stop() {
        started = false
        if (discovery) lan.stop()
        cancelAllActiveTransfers()
        setWebPortalEnabled(false)
        forgetHost()
        server.stop()
    }
    fun shutdown() { stop(); scope.cancel() }
    fun refreshLocalIp() {
        scope.launch { localIp.value = runCatching { NetworkUtils.getBestLocalIp() }.getOrNull() }
    }
    fun setDiscoveryVisible(visible: Boolean) = lan.setVisible(visible)
    fun refreshPeers() { refreshLocalIp(); lan.triggerScan() }
    fun setDeviceName(value: String) {
        deviceName.value = value.trim().take(60)
        lan.triggerScan()
    }
    fun setBanner(msg: String) { statusBanner.value = msg.take(250) }
    fun clearBanner() { statusBanner.value = null }
    @Synchronized fun setWebPortalEnabled(enabled: Boolean, uploadOnly: Boolean = false, plain: Boolean = false) {
        val old = webSession.value
        webSession.value = null
        old?.close()
        server.stopWeb()
        server.revoke(old)
        webPort.value = 0
        if (enabled) {
            val current = WebShare(if (uploadOnly) emptyList() else queuedFiles.value.toList(),uploadOnly,plain)
            try {
                webPort.value = server.startWeb(scope,current)
                webSession.value = current
            } catch (_: Exception) { setBanner("网页服务启动失败，请刷新网络后重试") }
        }
        webPortalEnabled.value = web() != null
        collectLater()
        reschedule()
        foreground()
    }
    @Synchronized fun publishWeb() {
        val portal = web() ?: return
        if (portal.uploadOnly) return
        portal.publish(queuedFiles.value.toList())
        collectLater()
        setBanner("已更新 ${portal.files.size} 项，请在网页刷新列表")
    }
    @Synchronized fun publishDirect() {
        val current = direct() ?: return
        current.publish(queuedFiles.value.toList())
        collectLater()
        sharedCount.value = current.files.size
        setBanner("已更新热点共享，请对方刷新列表")
    }
    @Synchronized fun setHotspotActive(active: Boolean) {
        clearDirectToken()
        hotspotActive.value = active
        if (active) {
            val session = DirectShare(randomId(), queuedFiles.value.toList())
            share = session
            sharedCount.value = session.files.size
            directToken.value = session.token
        }
        foreground()
    }
    @Synchronized fun clearDirectToken() {
        val old = share
        share = null
        sharedCount.value = 0
        directToken.value = null
        server.revoke(old)
        collectLater()
        reschedule()
    }
    fun setAutoReceive(id: String, enabled: Boolean) {
        trustedDevices.update { list -> list.map { if (it.deviceId == id) it.copy(autoReceive = enabled) else it } }
        persist()
    }

    fun removeTrustedDevice(id: String) {
        trustedDevices.update { all -> all.filterNot { it.deviceId == id } }
        persist()
    }
    fun rememberRecipient(peer: PeerDevice) {
        if (!peer.deviceId.isPin() || isTrustedDevice(peer.deviceId)) return
        trustedDevices.update { (listOf(TrustedDevice(peer.deviceId,peer.deviceName,peer.brand,autoReceive = false)) +
            it.filterNot { old -> old.deviceId == peer.deviceId }).take(100) }
        persist()
    }
    fun isTrustedDevice(id: String) = id.isPin() && trustedDevices.value.any { it.deviceId == id }

    @Synchronized fun addQueuedFiles(files: List<SendableFile>, replaceExisting: Boolean = false): Int {
        val before = if (replaceExisting) emptyList() else queuedFiles.value
        val list = (before + files).distinctBy { it.sourceKey to it.folder }.take(MAX_FILES)
        list.forEach { owned[it.id] = it }
        queuedFiles.value = list
        if (replaceExisting) collectLater()
        val added = list.size - before.size
        val ids = list.mapTo(hashSetOf()) { it.id }
        files.filter { it.id !in ids }.forEach { f -> scope.launch { f.dispose() } }
        if (added < files.size) setBanner("加入 $added 项，跳过 ${files.size - added} 项重复或超出上限的文件")
        return added
    }
    @Synchronized fun removeQueuedFile(id: String) { queuedFiles.update { list -> list.filterNot { it.id == id } }; collectLater() }
    @Synchronized fun clearQueuedFiles() { queuedFiles.value = emptyList(); collectLater() }
    private fun releaseUnused() {
        val unused = synchronized(this) {
        val used = (queuedFiles.value + web()?.files.orEmpty() + share?.files.orEmpty()).mapTo(hashSetOf()) { it.id }
        used.addAll(fileRefs.values)
        owned.keys.filterNot { it in used }.mapNotNull { owned.remove(it) }
        }
        unused.forEach { f -> runCatching { f.dispose() } }
    }

    private data class RecentFolder(val target: ReceiveTarget, val approved: Set<FileMeta>,
                                    val time: Long = System.nanoTime())
    private val folders = linkedMapOf<Pair<String,String>,RecentFolder>()

    override fun decide(request: PrepareRequest, ip: String, web: Boolean, alive: () -> Boolean): ReceiveChoice? {
        val default = pipe.defaultTarget()
        if (web || request.files.isEmpty() || !pipe.askTarget())
            return selectFiles(request,ip,false,web,default,alive)
        // A repeated LAN offer can preselect its previous folder. This never
        // approves a transfer, and new files or another sender get the default.
        val key = request.senderId to request.batch
        val previous = synchronized(folders) {
            folders.entries.removeIf { System.nanoTime()-it.value.time > PART_TTL * 1_000_000L }
            folders[key]
        }
        val initial = previous?.takeIf { it.approved.containsAll(request.files) }?.target ?: default
        val choice = selectFiles(request,ip,true,false,initial,alive) ?: return null
        synchronized(folders) {
            folders.remove(key)
            if (choice.target != default) {
                if (folders.size >= 5) folders.remove(folders.keys.first())
                folders[key] = RecentFolder(choice.target,request.files.filterTo(hashSetOf()) { it.id in choice.ids })
            }
        }
        return choice
    }

    private fun selectFiles(request: PrepareRequest, ip: String, forceDialog: Boolean,
                            web: Boolean = false, initial: ReceiveTarget = pipe.defaultTarget(),
                            alive: () -> Boolean): ReceiveChoice? {
        val files = request.files
        val ask = files.isNotEmpty() && pipe.askTarget()
        fun inspect(where: ReceiveTarget): SavePreview = try {
            pipe.preview(request.senderId,files,where,web,batch = request.batch)
        } catch (e: Exception) {
            SavePreview(where,error = e.message?.take(120) ?: "保存目录不可用，请重新选择")
        }
        val preview = inspect(initial)
        val automatic = web || (!manualOnly && trustedDevices.value.any { it.deviceId == request.senderId && it.autoReceive })
        if (!forceDialog && !ask && automatic && preview.fits(files)) {
            onReceivePhase(ReceivePhase.AUTOMATIC)
            return ReceiveChoice(files.mapTo(hashSetOf()) { it.id },initial)
        }
        val answer = CompletableFuture<Pair<ReceiveChoice?, Boolean>>()
        val offer = IncomingTransferOffer(randomId(),request.senderId,request.senderName,request.senderBrand,
            ip,files,request.textBytes,preview,web,ask,::inspect) { choice,trust -> answer.complete(choice to trust) }
        if (!pendingOffer.compareAndSet(null, offer)) return null
        try {
            onReceivePhase(ReceivePhase.CONFIRM)
            val deadline = System.nanoTime() + 120_000_000_000L
            while (!answer.isDone && System.nanoTime() < deadline) {
                if (!alive()) return null
            }
            val (selection, trust) = answer.getNow(null) ?: return null
            if (selection != null && !web && trust && request.senderId.isPin()) {
                trustedDevices.update { current ->
                    val enabled = selection.autoReceive || current.any { it.deviceId == request.senderId && it.autoReceive }
                (listOf(TrustedDevice(request.senderId, request.senderName, request.senderBrand, autoReceive = enabled)) +
                        current.filterNot { it.deviceId == request.senderId }).take(100)
                }
                persist()
            }
            return selection
        } finally { pendingOffer.compareAndSet(offer, null) }
    }

    private var lastNotification = 0L
    private val indices = mutableMapOf<String,Int>()
    @Synchronized private fun change(transform: (List<TransferRecord>) -> List<TransferRecord>, save: Boolean = true) {
        val next = transform(records.value)
        val open = next.filter { it.active }.mapTo(hashSetOf()) { it.sessionId }
        var retained = 0
        // Keep the last three user selections, not just three of their destinations.
        val retryable = next.asSequence().filter { it.canRetry }.map { it.sendGroup ?: it.sessionId }
            .distinct().take(3).toSet()
        val result = next.filter { it.retrying || it.sessionId in open || (it.canRetry && (it.sendGroup ?: it.sessionId) in retryable) || ++retained <= 120 }
        if (save) {
            val ids = result.mapTo(hashSetOf()) { it.id }
            retries.keys.removeIf { it !in ids }
            fileRefs.keys.removeIf { it !in ids && !jobs.containsKey(it) }
            privateRecords.removeIf { it !in ids }
        }
        indices.clear()
        result.forEachIndexed { i,r -> indices[r.id] = i }
        publish(result)
        if (save) { persist(); collectLater() }
        foreground()
    }
    private var verifications = 0
    @Synchronized override fun verifying(start: Boolean) {
        if (start) onReceivePhase(ReceivePhase.VERIFY)
        verifications += if (start) 1 else -1
        foreground()
    }
    @Synchronized private fun foreground() {
        val totals = summary.value
        val busy = totals.active > 0 || controls.isNotEmpty() || verifications > 0
        if (isBusyTransferring.value != busy) reschedule()
        isBusyTransferring.value = busy
        val msg = when {
            verifications > 0 && totals.active == 0 -> "正在校验已接收的数据"
            busy -> {
                val pct = (totals.done.toDouble() * 100 / totals.total.coerceAtLeast(1L)).toInt().coerceIn(0,100)
                if (totals.active == 0) "正在连接设备" else "传输中 · 剩余 ${totals.active} 项 · $pct% · ${formatSpeed(totals.speed)}"
            }
            hotspotActive.value -> "临时热点已开启"
            webPortalEnabled.value -> "网页共享已开启 · 闲置 10 分钟后关闭"
            else -> null
        }
        if (msg != lastForeground) {
            lastForeground = msg
            onForegroundNeededChanged(msg != null, msg.orEmpty())
        }
    }
    @Synchronized private fun update(id: String, save: Boolean = false, op: (TransferRecord) -> TransferRecord) {
        val list = records.value
        val index = indices[id]?.takeIf { list.getOrNull(it)?.id == id } ?: list.indexOfFirst { it.id == id }
        if (index < 0 || !list[index].active) return
        val row = list[index]
        val next = op(row)
        if (next == row) return
        if (save && !controls.containsKey(row.sessionId)) {
            change({ all -> all.toMutableList().apply { set(index,next) } })
            return
        }
        // Batch membership stays stable until the last worker exits. Prune history only then.
        val rows = list.toMutableList().apply { set(index,next) }
        if (next.active) publish(rows, summary.value.progress(row, next)) else publish(rows)
        if (System.nanoTime() - lastNotification > 750_000_000L) {
            lastNotification = System.nanoTime()
            if (save) persist()
            foreground()
        }
    }
    private fun newWork(id: String): Work = Work(id) { n, speed ->
        update(id) { it.copy(transferredBytes = n, speedBytesPerSec = speed) }
    }.also { jobs[id] = it }
    // Publish the new rows and retire only their predecessors in one state change.
    // Until this point a retry (including a rejected confirmation) is reversible.
    @Synchronized private fun put(list: List<TransferRecord>, replacing: Set<String> = emptySet(),
                                  retry: ((Set<String>) -> Unit)? = null) {
        if (privateMode()) privateRecords.addAll(list.map { it.id })
        if (retry != null) list.forEach { retries[it.id] = retry }
        replacing.forEach { retries.remove(it); fileRefs.remove(it) }
        change({ old ->
            if (replacing.isEmpty()) list + old
            else list + old.mapNotNull {
                when {
                    it.id !in replacing -> it
                    it.status == TransferStatus.PAUSED -> null
                    else -> it.copy(canRetry = false, retrying = false)
                }
            }
        })
    }
    private fun startItem(w: Work) {
        w.check()
        update(w.id) { it.copy(status = TransferStatus.TRANSFERRING) }
    }
    @Synchronized private fun finish(w: Work, state: TransferStatus, message: String? = null, saved: Published? = null) {
        if (jobs[w.id] !== w) return
        w.outcome = ItemOutcome(state,message)
        val ok = state == TransferStatus.COMPLETED
        val retry = state in listOf(TransferStatus.FAILED,TransferStatus.PAUSED) && retries.containsKey(w.id)
        if (!retry) { retries.remove(w.id); fileRefs.remove(w.id) }
        update(w.id, true) { r -> r.copy(status = state, canPause = false, speedBytesPerSec = 0L, errorMessage = message, canRetry = retry,
            transferredBytes = if (ok) r.totalBytes else r.transferredBytes,
            savedDisplayPath = saved?.path, savedUriString = saved?.uri) }
        jobs.remove(w.id)
    }
    private fun failure(w: Work, e: Exception) {
        val msg = if (w.paused) (if (retries.containsKey(w.id)) "已暂停，点继续可恢复" else "对方已暂停，等待对方继续") else if (w.cancelled) "已取消" else when (e) {
            is SocketTimeoutException -> "等待超时，检查对方连接后重试"
            is ConnectException -> "设备不可达，请检查同网及路由器隔离设置"
            else -> e.message?.take(140) ?: "传输中断"
        }
        finish(w, if (w.paused) TransferStatus.PAUSED else if (w.cancelled) TransferStatus.CANCELLED else TransferStatus.FAILED, msg)
    }
    override fun inbound(name: String, session: String, file: FileMeta, sending: Boolean, socket: Socket): Work {
        val id = randomId()
        val w = newWork(id)
        w.attach(socket)
        put(listOf(TransferRecord(id, session, file.path, file.mimeType, name, if (sending) TransferDirection.SEND else TransferDirection.RECEIVE,
            file.size, status = TransferStatus.TRANSFERRING)))
        return w
    }
    override fun ended(work: Work, result: Published?, failure: Exception?) {
        if (failure == null) {
            finish(work, TransferStatus.COMPLETED, saved = result)
            if (result != null) onTransferFinishedFeedback(true, "接收成功")
        } else failure(work, failure)
    }
    override fun incomingText(name: String, text: String) {
        val n = text.toByteArray().size.toLong()
        put(listOf(TransferRecord(randomId(), randomId(), "文本消息", "text/plain", name, TransferDirection.RECEIVE,
            n, n, status = TransferStatus.COMPLETED, textContent = text)))
        onTransferFinishedFeedback(true, "收到文本")
    }

    fun pauseTransfer(id: String) {
        if (records.value.none { it.id == id && it.canPause && it.active }) return
        stopOne(id,true)
    }
    fun pauseAll() {
        records.value.filter { it.active && it.canPause }.map { it.sessionId }.distinct().forEach { cancelGroup(it,true) }
    }
    private fun cancelGroup(batch: String?, pause: Boolean = false) {
        val current = records.value.filter { it.active && (batch == null || batch == it.sessionId) }
        val selected = current.mapNotNull { jobs[it.id] }
        selected.forEach { it.paused = pause }
        controls.forEach { (id,control) -> if (batch == null || id == batch) {
            control.paused = pause
            control.cancel()
        } }
        selected.forEach { it.cancel() }
        settleWaiting(selected)
    }

    // Both the action handler and the last worker may arrive here first. Claim
    // each queued item once under the same lock as finish(), then publish once.
    @Synchronized private fun settleWaiting(items: Collection<Work>) {
        val stopped = items.asSequence().filter { it.cancelled && it.outcome == null && !it.committed }
            .mapTo(hashSetOf()) { it.id }
        if (stopped.isEmpty()) return
        change({ all -> all.map { row ->
            if (row.id !in stopped || row.status != TransferStatus.PENDING) return@map row
            val w = jobs.remove(row.id) ?: return@map row
            val state = if (w.paused) TransferStatus.PAUSED else TransferStatus.CANCELLED
            val message = if (w.paused) "已暂停" else "已取消"
            w.outcome = ItemOutcome(state,message)
            if (!w.paused) { retries.remove(row.id); fileRefs.remove(row.id) }
            row.copy(status = state, errorMessage = message, speedBytesPerSec = 0,
                canPause = false, canRetry = w.paused && retries.containsKey(row.id))
        } })
    }
    fun cancelBatch(id: String) = cancelGroup(id)
    fun cancelTransfer(recordId: String) = stopOne(recordId,false)
    private fun stopOne(recordId: String,pause: Boolean) {
        val w = jobs[recordId] ?: return
        val record = records.value.firstOrNull { it.id == recordId } ?: return
        w.paused = pause
        w.cancel()
        if (!w.committed && record.status == TransferStatus.PENDING)
            finish(w, if (pause) TransferStatus.PAUSED else TransferStatus.CANCELLED, if (pause) "已暂停" else "已取消")
        if (records.value.none { it.sessionId == record.sessionId && it.active && jobs[it.id]?.cancelled == false })
            controls[record.sessionId]?.let { it.paused = pause; it.cancel() }
    }
    fun cancelAllActiveTransfers() {
        cancelGroup(null)
        pendingOffer.value?.onDecision(null,false)
        server.cancelAll()
    }
    fun deleteRecord(id: String) {
        if (jobs.containsKey(id)) { cancelTransfer(id); return }
        change({ list -> list.filterNot { it.id == id && !it.retrying } })
    }
    fun clearCompletedRecords() {
        change({ list -> list.filter { it.active || it.retrying || it.status == TransferStatus.PAUSED || controls.containsKey(it.sessionId) } })
    }
    @Synchronized private fun retrySelected(ids: Set<String>) {
        val rows = records.value.filter { it.id in ids && it.canRetry && !it.retrying }
        val first = rows.firstOrNull() ?: return
        val action = retries[first.id] ?: return
        val selected = rows.filter { it.sessionId == first.sessionId }.mapTo(hashSetOf()) { it.id }
        change({ list -> list.map { if (it.id in selected) it.copy(retrying = true) else it } },save = false)
        try { action(selected) }
        catch (e: Exception) {
            releaseRetry(selected)
            setBanner(e.message ?: "暂时无法重试")
        }
    }

    @Synchronized private fun releaseRetry(ids: Set<String>) {
        if (records.value.none { it.retrying && it.id in ids }) return
        change({ rows -> rows.map { if (it.id in ids) it.copy(retrying = false) else it } },save = false)
    }

    fun retryTransfer(id: String) = retrySelected(setOf(id))
    fun resumeAll() {
        records.value.filter { it.canRetry && !it.retrying && it.status == TransferStatus.PAUSED }
            .groupBy { it.sessionId }.values.forEach { rows -> retrySelected(rows.mapTo(hashSetOf()) { it.id }) }
    }
    fun retryFailed() {
        val failed = records.value.filter { it.canRetry && !it.retrying && it.status == TransferStatus.FAILED }
        val batch = failed.firstOrNull()?.sessionId ?: return
        retrySelected(failed.filter { it.sessionId == batch }.mapTo(hashSetOf()) { it.id })
    }

    private fun endBatch(control: Work, name: String, sending: Boolean, items: Collection<Work>,
                         error: Exception?, declined: Int = 0): BatchResult {
        // A dispatch loop can stop before the UI has marked all pending jobs.
        if (control.cancelled) {
            for (item in items) if (item.outcome == null && !item.cancelled) {
                item.paused = control.paused
                item.cancel()
            }
            settleWaiting(items)
        }
        for (item in items) if (item.outcome == null) failure(item,error ?: IOException("传输中断"))
        val reason = when {
            control.cancelled -> if (control.paused) "已暂停" else "已取消"
            error != null -> error.message ?: "连接失败，请重试"
            else -> null
        }
        val result = summarizeBatch(name,sending,items.mapNotNull { it.outcome },declined,reason)
        control.session?.close()
        setBanner(result.message)
        controls.remove(control.id)
        change({ it })
        return result
    }

    // Pin the approved references before a concurrent queue edit can release them.
    private class SendGroup {
        val id = randomId()
        val slots = kotlinx.coroutines.sync.Semaphore(3)
    }

    @Synchronized fun sendSelection(peer: PeerDevice, ids: List<String>) =
        sendMany(listOf(peer), ids, null)

    // Register every recipient's file references under one lock, before any
    // fast receiver can clear the queue or release a shared temporary file.
    @Synchronized fun sendMany(recipients: List<PeerDevice>, ids: List<String>, text: String?): Boolean {
        val targets = recipients.distinctBy { it.deviceId }
        val files = if (text == null) confirmedFiles(queuedFiles.value, ids) else emptyList()
        if (targets.isEmpty() || targets.any { it.protocolVersion != PROTOCOL_VERSION || !it.deviceId.isPin() } ||
            files == null || (text == null && files.isEmpty()) ||
            (text != null && (text.isBlank() || text.toByteArray().size > MAX_TEXT))) {
            setBanner("待发内容或设备已变化，请重新选择并确认发送")
            return false
        }
        val group = if (targets.size > 1) SendGroup() else null
        for (peer in targets) {
            if (text == null) sendFiles(peer, files, socketFor(peer), group = group)
            else sendText(peer, text, socketFor(peer), emptySet(), group)
        }
        return true
    }

    fun sendQueuedFilesToPeer(peer: PeerDevice, socketFactory: SocketFactory? = null) =
        sendFiles(peer, queuedFiles.value, socketFactory ?: socketFor(peer))
    private fun sendFiles(peer: PeerDevice, files: List<SendableFile>, factory: SocketFactory?,
                          receiptKey: String = randomId(), replacing: Set<String> = emptySet(),
                          group: SendGroup? = null) {
        if (peer.protocolVersion != PROTOCOL_VERSION || files.isEmpty()) {
            releaseRetry(replacing)
            return setBanner(if (files.isEmpty()) "请先选择文件" else UPGRADE)
        }
        val batch = randomId()
        val control = Work(batch)
        controls[batch] = control
        if (peer.streaming) control.session = BatchConnection()
        val work = files.associate { it.id to newWork(randomId()).apply { session = control.session } }
        val rows = files.map { file ->
            val id = work.getValue(file.id).id
            fileRefs[id] = file.id
            TransferRecord(id, batch, file.path, file.mimeType, peer.deviceName, TransferDirection.SEND,
                file.size, batchSize = files.size, canPause = true,
                sendGroup = group?.id, sourceUri = file.sourceKey.takeIf { it.startsWith("content://") })
        }
        put(rows,replacing) { ids ->
            sendFiles(peer,files.filter { work.getValue(it.id).id in ids },factory,receiptKey,ids,group)
        }
        scope.launch {
            val sent = ConcurrentHashMap.newKeySet<String>()
            var error: Exception? = null
            group?.slots?.acquire()
            try {
                val metadata = linkedMapOf<String, FileMeta>()
                for ((index, file) in files.withIndex()) {
                    control.check()
                    val w = work.getValue(file.id)
                    if (w.cancelled) continue
                    if (!peer.streaming) setBanner("校验源文件 ${index + 1}/${files.size} · ${file.name}")
                    try { metadata[file.id] = if (peer.streaming) file.streamingMeta() else file.inspect(w) }
                    catch (e: Exception) {
                        failure(w, e)
                    }
                }
                metadata.keys.removeIf { work.getValue(it).cancelled }
                if (metadata.isEmpty()) return@launch
                control.check()
                setBanner("等待 ${peer.deviceName} 确认接收")
                val prep = client.prepare(peer, PrepareRequest(deviceId, deviceName.value, brand, metadata.values.toList(),
                    batch = receiptKey), control, factory)
                require(prep.accepted) { prep.message }
                if (peer.streaming && prep.offsets.isNotEmpty()) {
                    fun revoke(id: String,pause: Boolean = control.paused) {
                        scope.launch { runCatching { client.cancel(peer,prep.sessionId,id,factory,pause) } }
                    }
                    control.onCancel = { revoke("") }
                    if (control.cancelled) revoke("")
                    for (id in prep.offsets.keys) {
                        val pending = work[id] ?: continue
                        pending.onCancel = { if (!control.cancelled) revoke(id,pending.paused) }
                        if (pending.cancelled) pending.onCancel?.invoke()
                    }
                }
                val sources = files.associateBy { it.id }
                transferBatch(metadata.values.toList(),control,prep.parallel && peer.streaming,allowParallel) { meta,connection ->
                    val file = sources.getValue(meta.id)
                    val w = work.getValue(file.id)
                    w.session = connection
                    try {
                        control.check()
                        startItem(w)
                        if (file.id !in prep.completed && file.id !in prep.offsets) {
                            finish(w, TransferStatus.SKIPPED, "对方未选择")
                            return@transferBatch
                        }
                        if (file.id !in prep.completed)
                            client.upload(peer, prep.sessionId, file, meta, prep.offsets.getValue(file.id), w, factory)
                        sent.add(file.id)
                        finish(w, TransferStatus.COMPLETED)
                    } catch (e: Exception) {
                        if (control.cancelled) w.cancel()
                        failure(w, e)
                    }
                }
            } catch (e: Exception) {
                error = e
            } finally {
                group?.slots?.release()
                if (sent.isNotEmpty() && autoClearQueueProvider()) synchronized(this@TransferEngine) {
                    queuedFiles.update { list -> list.filterNot { it.id in sent } }
                }
                collectLater()
                val result = endBatch(control,peer.deviceName,true,work.values,error)
                if (result.completed > 0) onTransferFinishedFeedback(false,result.message)
            }
        }
    }

    fun sendTextToPeer(peer: PeerDevice, text: String, factory: SocketFactory? = socketFor(peer)) =
        sendText(peer,text,factory,emptySet())

    private fun sendText(peer: PeerDevice, text: String, factory: SocketFactory?, replacing: Set<String>,
                         group: SendGroup? = null) {
        if (peer.protocolVersion != PROTOCOL_VERSION) return setBanner(UPGRADE)
        val n = text.toByteArray().size
        if (text.isBlank() || n > MAX_TEXT) return setBanner("文本为空或超过 128 KB")
        val id = randomId()
        val w = newWork(id)
        if (peer.streaming) w.session = BatchConnection()
        put(listOf(TransferRecord(id,id,"文本消息","text/plain",peer.deviceName,TransferDirection.SEND,
            n.toLong(),textContent = text,sendGroup = group?.id)),replacing) { ids -> sendText(peer,text,factory,ids,group) }
        scope.launch {
            group?.slots?.acquire()
            try {
                w.check()
                val response = client.prepare(peer, PrepareRequest(deviceId, deviceName.value, brand, emptyList(), n), w, factory)
                require(response.accepted) { response.message }
                startItem(w)
                client.text(peer, response.sessionId, text, w, factory)
                finish(w, TransferStatus.COMPLETED)
                setBanner("文本已发送")
                onTransferFinishedFeedback(false, "发送成功")
            } catch (e: Exception) { failure(w, e) }
            finally { group?.slots?.release(); w.session?.close() }
        }
    }

    fun pullFromDirectHost(ip: String, port: Int, token: String, fallbackDeviceName: String,
                           pin: String, socketFactory: SocketFactory? = null,
                           onComplete: (Boolean,String) -> Unit = { _, _ -> }) =
        pullDirect(DirectHost(ip,port,token,fallbackDeviceName,pin,socketFactory),null,randomId(),onComplete)

    private fun pullDirect(host: DirectHost, retry: DirectRetry?, receiptKey: String,
                           onComplete: (Boolean,String) -> Unit = { _, _ -> }) {
        val (ip,port,token,fallbackDeviceName,pin,socketFactory) = host
        val batch = randomId()
        val control = Work(batch)
        controls[batch] = control
        foreground()
        scope.launch {
            var items: Collection<Work> = emptyList()
            var skipped = 0
            var issue: Exception? = null
            try {
                setBanner("正在获取已校验的文件清单")
                control.session = BatchConnection()
                var peer = PeerDevice(pin,fallbackDeviceName,"","Android",ip,port,streaming = true,verifiedByQr = true)
                val manifest = client.manifest(peer,token,control,socketFactory)
                control.check()
                peer = peer.copy(streaming = manifest.files.all { it.source.isNotEmpty() })
                if (retry == null) {
                    directHost = host
                    canRefreshHost.value = true
                }
                lan.addOrUpdateManualPeer(peer.copy(deviceName = manifest.deviceName, brand = manifest.brand))
                val files = manifest.files.filter { retry == null || it.id in retry.rowsByFile }
                require(files.isNotEmpty()) {
                    if (retry == null) "已连接，发送方尚未共享文件，请对方更新共享后点刷新"
                    else "原文件已不在共享清单中，请刷新后重新选择"
                }
                val same = retry?.unchanged(token,manifest) == true
                val initial = retry?.target ?: pipe.defaultTarget()
                val canReuse = same && !manualOnly && !pipe.askTarget() &&
                    (!initial.custom || runCatching { pipe.preview(pin,files,initial).fits(files) }.getOrDefault(false))
                val selection = if (canReuse)
                    ReceiveChoice(files.mapTo(hashSetOf()) { it.id },initial)
                else {
                    if (retry != null && !same) setBanner("共享会话或文件清单已变化，请重新确认")
                    // If several batches resume together, only one can show the selection UI.
                    directDecisions.withLock {
                        control.check()
                        selectFiles(PrepareRequest(pin,manifest.deviceName,manifest.brand,files),ip,
                            forceDialog = retry != null, initial = initial) {
                            Thread.sleep(100)
                            !control.cancelled
                        }
                    } ?: error(if (retry == null) "未确认接收" else "未确认接收，已保留原任务")
                }
                val chosen = files.filter { it.id in selection.ids }
                val destination = selection.target
                control.check()
                require(chosen.isNotEmpty()) { "未选择文件" }
                pipe.preview(pin,chosen,destination).check(chosen)
                control.check()
                skipped = files.size - chosen.size
                val work = chosen.associate { it.id to newWork(randomId()).apply { session = control.session } }
                items = work.values
                val oldRows = chosen.mapNotNullTo(hashSetOf()) { retry?.rowsByFile?.get(it.id) }
                val approved = manifest.files.associateBy { it.id }
                val rowIds = work.mapValues { it.value.id }
                put(chosen.map { meta ->
                    TransferRecord(rowIds.getValue(meta.id),batch,meta.path,meta.mimeType,manifest.deviceName,
                        TransferDirection.RECEIVE,meta.size,batchSize = chosen.size,canPause = true)
                },oldRows) { ids ->
                    val prior = DirectRetry(token,pin,approved,rowIds.filterValues { it in ids },destination)
                    // A re-scan may change the gateway, socket factory or token. Never move
                    // retry permission to a different pin. A new token forces selection.
                    val next = directHost ?: host
                    require(next.pin == pin) { "请重新连接原发送设备后再试" }
                    pullDirect(next,prior,receiptKey)
                }
                transferBatch(chosen,control,manifest.parallel && peer.streaming,allowParallel) { meta,connection ->
                    val w = work.getValue(meta.id)
                    w.session = connection
                    try {
                        control.check()
                        startItem(w)
                        val saved = client.pull(peer, token, meta, w, socketFactory, pipe, receiptKey,destination)
                        finish(w, TransferStatus.COMPLETED, saved = saved)
                    } catch (e: Exception) {
                        if (control.cancelled) w.cancel()
                        failure(w,e)
                    }
                }
            } catch (e: Exception) {
                issue = e
            } finally {
                if (retry != null) releaseRetry(retry.rowIds)
                val result = endBatch(control,"直连接收",false,items,issue,skipped)
                if (result.completed > 0) onTransferFinishedFeedback(true,result.message)
                onComplete(result.completed > 0,result.message)
            }
        }
    }

    fun connectManualIp(ip: String, port: Int, pin: String = "", onResult: (PeerDevice?) -> Unit) {
        scope.launch {
            val peer = runCatching { client.fetchPeerInfo(ip, port, pin) }.getOrNull()
            if (peer != null) {
                lan.addOrUpdateManualPeer(peer)
                setBanner("已发现 ${peer.deviceName}，核对码 ${peer.deviceId.shortPin()}")
            } else setBanner("连接失败，请核对同一 Wi-Fi、地址与端口，确认双方均为 v1.2.0 或更高版本，或改用无网直连")
            onResult(peer)
        }
    }
    fun diagnose(network: String) {
        diagnostic.value = "正在检查网络与对端…"
        scope.launch {
            val devices = peers.value
            val peer = devices.firstOrNull { it.protocolVersion == PROTOCOL_VERSION }
            val ip = runCatching { NetworkUtils.getBestLocalIp() }.getOrNull()
            localIp.value = ip
            lan.triggerScan()
            val msg = when {
                !started -> "监听未启动，请退到后台重新打开"
                devices.isNotEmpty() && peer == null -> UPGRADE
                peer != null -> if (runCatching { client.fetchPeerInfo(peer.ip, peer.port, peer.deviceId) }.isSuccess)
                    "已验证 ${peer.deviceName} 的安全连接" else "设备不可达，请检查访客网络隔离或重新扫码"
                ip == null -> "无局域网 IPv4 地址，请连 Wi-Fi 或用无网直连"
                else -> "暂未收到广播，请保持对方在前台，尝试扫码或手动输入 IP。若网络隔离请切换热点"
            }
            diagnostic.value = "$network\n$msg"
        }
    }
}
