package com.fastdrop.transfer.protocol

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * UDP LAN peer discovery (pure JVM, directly reusable on Windows Desktop).
 */
class LanDiscovery(
    private val deviceId: String,
    private val deviceNameProvider: () -> String,
    private val brand: String,
    private val platform: String = "Android",
    private val httpPortProvider: () -> Int,
    private val udpPort: Int = DISCOVERY_UDP_PORT,
    private val targets: () -> List<InetAddress> = NetworkUtils::getBroadcastTargets
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val peerMap = ConcurrentHashMap<String, PeerDevice>()
    private val _peers = MutableStateFlow<List<PeerDevice>>(emptyList())
    val peers: StateFlow<List<PeerDevice>> = _peers.asStateFlow()

    @Volatile private var visible = true
    @Volatile private var scans: Channel<Unit>? = null
    fun setVisible(value: Boolean) {
        if (visible == value) return
        visible = value
        if (value) scans?.trySend(Unit)
    }
    @Volatile private var socket: DatagramSocket? = null
    private var listenJob: Job? = null
    private var beaconJob: Job? = null

    fun start(scope: CoroutineScope) {
        if (listenJob?.isActive == true) return

        val udpSocket = runCatching {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(udpPort))
            }
        }.getOrElse {
            // Fallback ephemeral port if bound by another process
            DatagramSocket().apply {
                broadcast = true
            }
        }
        socket = udpSocket

        listenJob = scope.launch(Dispatchers.IO) {
            val buf = ByteArray(4096)
            while (isActive) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    udpSocket.receive(packet)
                    if (!isActive || socket !== udpSocket) break
                    val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val msg = runCatching { json.decodeFromString<DeviceAnnouncement>(text) }.getOrNull()
                        ?: continue
                    if (msg.deviceId == deviceId || msg.deviceId.length !in 1..80 || msg.port !in 1..65535 ||
                        msg.deviceName.length > 80 || msg.brand.length > 60 || msg.platform.length > 60 ||
                        (msg.protocolVersion == PROTOCOL_VERSION && !msg.deviceId.isPin())) continue

                    val senderIp = packet.address.hostAddress ?: continue
                    if (!NetworkUtils.allowed(senderIp) || peerMap[msg.deviceId]?.manual == true ||
                        (peerMap.size >= 128 && !peerMap.containsKey(msg.deviceId))) continue
                    when (msg.type) {
                        "BYE" -> {
                            peerMap.remove(msg.deviceId)
                            emitPeers()
                        }
                        "DISCOVER" -> {
                            upsertPeer(msg, senderIp)
                            // Reply unicast HELLO immediately for sub-second discovery
                            sendPacket("HELLO", packet.address, packet.port)
                        }
                        else -> {
                            upsertPeer(msg, senderIp)
                        }
                    }
                } catch (_: Exception) {
                    if (udpSocket.isClosed || !isActive) break
                    kotlinx.coroutines.delay(500) // Avoid a tight loop on transient network errors.
                }
            }
        }

        val requests = Channel<Unit>(Channel.CONFLATED)
        scans = requests
        beaconJob = scope.launch(Dispatchers.IO) {
            var scan = true
            var started = System.nanoTime()
            while (isActive && socket === udpSocket) {
                if (scan) started = System.nanoTime()
                pruneStalePeers()
                broadcast(if (scan) "DISCOVER" else "HELLO")
                val elapsed = (System.nanoTime() - started) / 1_000_000L
                val interval = beaconIntervalMs(elapsed, visible, peerMap.isNotEmpty())
                scan = withTimeoutOrNull(interval) { requests.receive(); true } ?: false
            }
        }
    }

    fun triggerScan() { scans?.trySend(Unit) }

    fun addOrUpdateManualPeer(peer: PeerDevice) {
        peerMap[peer.deviceId] = peer.copy(manual = true)
        emitPeers()
    }

    fun stop() {
        runCatching { broadcast("BYE") }
        scans = null
        listenJob?.cancel()
        beaconJob?.cancel()
        listenJob = null
        beaconJob = null
        runCatching { socket?.close() }
        socket = null
        peerMap.clear()
        emitPeers()
    }

    private fun upsertPeer(msg: DeviceAnnouncement, ip: String) {
        peerMap[msg.deviceId] = PeerDevice(
            deviceId = msg.deviceId,
            deviceName = msg.deviceName,
            brand = msg.brand,
            platform = msg.platform,
            ip = ip,
            port = msg.port,
            protocolVersion = msg.protocolVersion, streaming = msg.streaming,
            lastSeenAt = System.currentTimeMillis()
        )
        emitPeers()
    }

    private fun pruneStalePeers() {
        val now = System.currentTimeMillis()
        var changed = false
        for ((id, peer) in peerMap) {
            if (!peer.manual && now - peer.lastSeenAt > 20_000L) {
                if (peerMap.remove(id,peer)) changed = true
            }
        }
        if (changed) emitPeers()
    }

    private fun emitPeers() {
        _peers.value = peerMap.values.sortedBy { it.deviceName.lowercase() }
    }

    private fun broadcast(type: String) {
        for (target in targets()) {
            sendPacket(type, target)
        }
    }

    private fun sendPacket(type: String, target: InetAddress, targetPort: Int = udpPort) {
        val s = socket ?: return
        val payload = json.encodeToString(
            DeviceAnnouncement(
                type = type,
                deviceId = deviceId,
                deviceName = deviceNameProvider(),
                brand = brand,
                platform = platform,
                port = httpPortProvider(), streaming = true
            )
        ).toByteArray(Charsets.UTF_8)
        runCatching {
            val packet = DatagramPacket(payload, payload.size, target, targetPort)
            s.send(packet)
        }
    }
}

// Windows 1.0.1 ages out peers at 18 s. Leave room for one missed background beacon.
internal fun beaconIntervalMs(elapsed: Long, visible: Boolean, known: Boolean): Long = when {
    !visible -> 8_000L
    elapsed < 10_000 -> 2_000L
    known -> 6_000L
    else -> 5_000L
}
