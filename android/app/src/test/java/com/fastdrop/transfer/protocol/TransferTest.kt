package com.fastdrop.transfer.protocol

import com.fastdrop.transfer.platform.QrCodeUtils
import org.junit.*
import org.junit.Assert.*
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.net.*
import java.io.*
import java.nio.file.Files
import java.security.*
import java.security.spec.ECGenParameterSpec
import java.util.Date
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import javax.security.auth.x500.X500Principal
import javax.net.ssl.*

class TransferTest {
    private class Disk : PlatformFileSink, TransferPersistenceStore {
        override val stagingDir = Files.createTempDirectory("fd-v3").toFile()
        val saved = ConcurrentHashMap<String,ByteArray>()
        @Volatile var target = ReceiveTarget()
        @Volatile var ask = false
        override fun askTarget() = ask
        override fun defaultTarget() = target
        override fun createAt(target: ReceiveTarget,meta: FileMeta) =
            createIncomingFile(meta.name,meta.mimeType,meta.size,
                if (target.custom) listOf(target.label,meta.folder).filter { it.isNotEmpty() }.joinToString("/") else meta.folder)
        var free = 100L shl 30
        val commits = AtomicInteger()
        val aborts = AtomicInteger()
        var fail = false
        @Volatile var rows: List<TransferRecord> = emptyList()
        @Volatile var trusted: List<TrustedDevice> = emptyList()
        override fun readSaved(uri: String): InputStream = saved.getValue(uri.removePrefix("memory://")).inputStream()
        override fun publishedExists(uri: String, length: Long) =
            saved[uri.removePrefix("memory://")]?.size?.toLong() == length
        override fun freeBytes() = free
        override fun createIncomingFile(fileName: String, mimeType: String, expectedSize: Long, folder: String) =
            object : SavedFileHandle {
                override val displayPath = if (folder.isBlank()) fileName else "$folder/$fileName"
                override val savedUriString = "memory://$displayPath"
                override val outputStream = ByteArrayOutputStream()
                override fun commit() {
                    check(!fail)
                    saved[displayPath] = outputStream.toByteArray()
                    commits.incrementAndGet()
                }
                override fun abort() { aborts.incrementAndGet() }
            }
        override fun loadRecords() = rows
        override fun saveRecords(records: List<TransferRecord>) { rows = records }
        override fun loadTrustedDevices() = trusted
        override fun saveTrustedDevices(devices: List<TrustedDevice>) { trusted = devices }
    }
    private fun keys(): TransportSecurity {
        val k = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val dn = X500Principal("CN=FastDrop")
        val b = JcaX509v3CertificateBuilder(dn, BigInteger.ONE, Date(0), Date(4102444800000L), dn, k.public)
        val cert = JcaX509CertificateConverter().getCertificate(b.build(JcaContentSignerBuilder("SHA256withECDSA").build(k.private)))
        return TransportSecurity(k.private,cert)
    }
    private val loop = InetAddress.getByName("127.0.0.1")
    private val src = Disk()
    private val dst = Disk()
    private val a = keys()
    private val b = keys()
    private var hide = false
    private val tx = TransferEngine(a,"sender","A", fileSink = src, persistenceStore = src,
        autoClearQueueProvider = { true }, privateMode = { hide })
    private val rx = TransferEngine(b,"receiver","B", fileSink = dst, persistenceStore = dst)
    private lateinit var peer: PeerDevice
    private fun file(name: String, bytes: ByteArray = byteArrayOf(1), folder: String = "") =
        SendableFile(randomId(), name, bytes.size.toLong(), MIME, folder = folder) { bytes.inputStream() }
    private fun waitUntil(test: () -> Boolean) {
        val end = System.currentTimeMillis() + 10000
        while (!test()) {
            if (System.currentTimeMillis() > end)
                fail("timeout tx=${tx.statusBanner.value} rx=${rx.statusBanner.value} records=${tx.records.value.take(2)}")
            Thread.sleep(15)
        }
    }
    private fun approve(receiver: TransferEngine = rx, trust: Boolean = false, select: (FileMeta) -> Boolean = { true }) {
        waitUntil { receiver.pendingOffer.value != null }
        val offer = receiver.pendingOffer.value!!
        offer.onDecision(offer.files.filter(select).map { it.id }.toSet(), trust)
    }
    private fun send(vararg files: SendableFile) {
        tx.addQueuedFiles(files.toList())
        tx.sendQueuedFilesToPeer(peer)
    }
    private fun done() { waitUntil { !tx.isBusyTransferring.value && !rx.isBusyTransferring.value } }
    @Before fun init() {
        rx.start(0,loop,false)
        peer = PeerDevice(b.pin,"receiver","B","JVM",requireNotNull(loop.hostAddress),rx.serverPort.value)
    }
    @After fun close() {
        tx.shutdown()
        rx.shutdown()
        src.stagingDir.deleteRecursively()
        dst.stagingDir.deleteRecursively()
    }

    @Test fun concurrentRecipientsKeepSourceUntilRetryAndConsentIsIndependent() {
        val other = Disk()
        val identity = keys()
        val second = TransferEngine(identity, "receiver2", "C", fileSink = other, persistenceStore = other)
        try {
            second.start(0, loop, false)
            val one = peer.copy(streaming = true)
            val two = one.copy(deviceId = identity.pin, deviceName = "receiver2", port = second.serverPort.value)
            val disposed = AtomicInteger()
            val bytes = ByteArray(4 * 1024 * 1024 + 13) { it.toByte() }
            val source = file("group.bin", bytes).copy(dispose = { disposed.incrementAndGet() })
            tx.addQueuedFiles(listOf(source))
            assertFalse(tx.sendMany(listOf(one, two), listOf("missing"), null))
            assertTrue(tx.sendMany(listOf(one, two, one), listOf(source.id), null))
            waitUntil { rx.pendingOffer.value != null && second.pendingOffer.value != null }
            assertEquals(2, tx.records.value.map { it.sessionId }.distinct().size)
            val offer = rx.pendingOffer.value!!
            offer.onDecision(setOf(source.id), true, autoReceive = false)
            waitUntil { tx.queuedFiles.value.isEmpty() }
            assertArrayEquals(bytes, dst.saved["group.bin"])
            assertFalse(rx.trustedDevices.value.single().autoReceive)
            assertEquals(0, disposed.get())
            second.pendingOffer.value!!.onDecision(null, false)
            done()
            val failed = tx.records.value.single { it.peerName == "receiver2" }
            assertEquals(TransferStatus.FAILED, failed.status)
            assertEquals(0, disposed.get())
            tx.retryTransfer(failed.id)
            approve(second)
            done()
            waitUntil { disposed.get() == 1 }
            assertEquals(1, dst.commits.get())
            assertArrayEquals(bytes, other.saved["group.bin"])
            rx.setAutoReceive(tx.deviceId, true)
            val message = "并发文本"
            assertTrue(tx.sendMany(listOf(one, two), emptyList(), message))
            approve(second)
            done()
            waitUntil { listOf(second, rx).all { r -> r.records.value.any { it.textContent == message } } }
            rx.setAutoReceive(tx.deviceId, false)
            assertFalse(rx.trustedDevices.value.single().autoReceive)
        } finally {
            second.shutdown()
            other.stagingDir.deleteRecursively()
        }
    }

    @Test fun pausedGroupKeepsAllDestinationsWhenHistoryWouldNormallyTrim() {
        val disks = List(3) { Disk() }
        val extra = disks.map { TransferEngine(keys(), "peer", "C", fileSink = it, persistenceStore = it) }
        try {
            extra.forEach { it.start(0, loop, false) }
            val targets = (extra + rx).mapIndexed { i, r ->
                peer.copy(deviceId = r.deviceId, deviceName = "receiver$i", port = r.serverPort.value, streaming = true)
            }
            val files = List(125) { file("item$it.txt") }
            tx.addQueuedFiles(files)
            assertTrue(tx.sendMany(targets, files.map { it.id }, null))
            waitUntil { (extra + rx).count { it.pendingOffer.value != null } == 3 }
            assertEquals(4, tx.records.value.map { it.sessionId }.distinct().size)
            tx.pauseAll()
            waitUntil { tx.records.value.none { it.active } }
            assertEquals(500, tx.records.value.count { it.status == TransferStatus.PAUSED && it.canRetry })
        } finally {
            extra.forEach { it.shutdown() }
            disks.forEach { it.stagingDir.deleteRecursively() }
        }
    }

    @Test fun discoveryAdaptsWithoutMissingWindowsTimeout() {
        assertEquals(2000L, beaconIntervalMs(9999, true, true))
        assertEquals(5000L, beaconIntervalMs(10000, true, false))
        assertEquals(6000L, beaconIntervalMs(10000, true, true))
        for (known in listOf(true,false)) {
            val idle = beaconIntervalMs(30000, false, known)
            assertTrue(idle > beaconIntervalMs(30000,true,known))
            assertTrue(2 * idle < 18000L)
        }
    }

    @Test fun onlyFiniteIdleNeedsAStandbyTimer() {
        val policy = StandbyPolicy()
        policy.evaluate(0,true,false,10,false)
        assertNull(policy.nextCheckMs)
        policy.evaluate(100,false,false,10,false)
        assertEquals(60000L, policy.nextCheckMs)
        policy.evaluate(60100,false,false,10,false)
        assertNull(policy.nextCheckMs)
        for (m in listOf(3,10,30)) {
            policy.evaluate(0,false,true,m,true)
            assertNull(policy.nextCheckMs)
            policy.evaluate(500,false,true,m,false)
            assertEquals(m*60000L,policy.nextCheckMs)
            assertFalse(policy.evaluate(500+m*60000L,false,true,m,false).listen)
            assertNull(policy.nextCheckMs)
        }
        assertTrue(policy.evaluate(2000000,false,true,0,false).notify)
        assertNull(policy.nextCheckMs)
        policy.evaluate(2100000,false,false,10,false,true)
        assertNull(policy.nextCheckMs)
    }

    @Test fun discoveryRespondsImmediatelyInBackgroundAndRestarts() {
        val port = DatagramSocket(0,loop).use { it.localPort }
        val owner = kotlinx.coroutines.SupervisorJob()
        val scope = kotlinx.coroutines.CoroutineScope(owner)
        val scans = AtomicInteger()
        val lan = LanDiscovery(a.pin,{"local"},"A","Android",{53317},port) {
            scans.incrementAndGet()
            emptyList()
        }
        try {
            lan.setVisible(false)
            lan.start(scope)
            waitUntil { scans.get() > 0 }
            DatagramSocket(0,loop).use { client ->
                client.soTimeout = 2500
                val data = kotlinx.serialization.json.Json.encodeToString(
                    DeviceAnnouncement.serializer(),DeviceAnnouncement("DISCOVER",b.pin,"Windows","PC","Windows",53317,streaming=true)
                ).toByteArray()
                client.send(DatagramPacket(data,data.size,loop,port))
                val response = DatagramPacket(ByteArray(4096),4096)
                client.receive(response)
                assertTrue(String(response.data,0,response.length).contains(a.pin))
                assertEquals(b.pin,lan.peers.value.single().deviceId)
            }
            lan.setVisible(true)
            waitUntil { scans.get() >= 2 }
            lan.triggerScan()
            waitUntil { scans.get() >= 3 }
            lan.stop()
            assertTrue(lan.peers.value.isEmpty())
            val before = scans.get()
            lan.start(scope)
            waitUntil { scans.get() > before }
        } finally { lan.stop(); owner.cancel() }
    }

    @Test fun idleEngineHasNoExpiryAndSharedFilesAreReleasedOnClose() {
        val maintenance = TransferEngine::class.java.getDeclaredMethod("maintain").apply { isAccessible=true }
        assertNull(maintenance.invoke(rx))
        val released = AtomicInteger()
        rx.addQueuedFiles(listOf(file("photo.jpg").copy(dispose={released.incrementAndGet()})))
        rx.setWebPortalEnabled(true)
        val portal = requireNotNull(rx.web())
        assertEquals(1,portal.sharedCount.value)
        rx.clearQueuedFiles()
        Thread.sleep(750)
        assertEquals(0,released.get())
        assertTrue(maintenance.invoke(rx) as Long in 1L..600001L)
        portal.lastUsed=System.currentTimeMillis()-610000
        assertNull(maintenance.invoke(rx))
        assertNull(rx.web())
        waitUntil { released.get()==1 }
    }

    @Test fun discoveryAndPin() {
        val c = FastHttpClient(a)
        assertEquals(b.pin,c.fetchPeerInfo(peer.ip,peer.port).deviceId)
        assertThrows(SSLPeerUnverifiedException::class.java) { c.fetchPeerInfo(peer.ip,peer.port,a.pin) }
        assertTrue(tx.trustedDevices.value.isEmpty())
    }
    @Test fun windowsQrAddsVerifiedPeerWithoutSendingOrTrusting() {
        // Wire format emitted by CrossDrop-PC/src/ui.rs, using the loopback test server.
        val raw = """FASTDROP:{"deviceName":"书房电脑","ip":"${peer.ip}","kind":"LAN_DIRECT","pin":"${b.pin}","port":${peer.port},"streaming":true}"""
        val code = requireNotNull(QrCodeUtils.decodeDirectPayload(raw))
        assertEquals("LAN_DIRECT", code.kind)
        assertEquals("书房电脑", code.deviceName)
        assertTrue(code.streaming)
        val result = CompletableFuture<PeerDevice?>()
        tx.connectManualIp(code.ip, code.port, code.pin) { result.complete(it) }
        val added = requireNotNull(result.get(10, TimeUnit.SECONDS))
        assertEquals(b.pin, added.deviceId)
        assertTrue(added.verifiedByQr)
        assertTrue(tx.peers.value.any { it.deviceId == b.pin && it.verifiedByQr })
        assertTrue(tx.trustedDevices.value.isEmpty() && rx.trustedDevices.value.isEmpty())
        assertTrue(tx.records.value.isEmpty() && rx.records.value.isEmpty())
        assertNull(rx.pendingOffer.value)
    }

    @Test fun malformedOrUnrelatedQrCannotStartLanConnection() {
        val valid = """FASTDROP:{"kind":"LAN_DIRECT","ip":"192.168.5.4","port":53317,"pin":"${b.pin}","deviceName":"PC","streaming":true}"""
        assertNotNull(QrCodeUtils.decodeDirectPayload(valid))
        for (invalid in listOf(valid.replace(b.pin, "123456"), valid.replace("53317", "65536"),
            valid.replace("192.168.5.4", "example.com"), valid.dropLast(1), "https://example.com")) {
            assertNull(QrCodeUtils.decodeDirectPayload(invalid))
        }
    }

    @Test fun hotspotQrKeepsItsOwnConnectionFlow() {
        val hotspot = QrDirectPayload(ip = "192.168.43.1", ssid = "CrossDrop", password = "demo0123",
            pin = b.pin, deviceName = "手机", token = randomId(), security = "WPA3")
        val decoded = QrCodeUtils.decodeDirectPayload(QrCodeUtils.encodeDirectPayload(hotspot))
        assertEquals("HOTSPOT_DIRECT", decoded?.kind)
        assertEquals(hotspot, decoded)
    }

    @Test fun upgradeHintsDependOnProtocolNotAppVersion() {
        assertEquals(peer.deviceName, peer.displayNameWithCompatibility())
        for (version in listOf(PROTOCOL_VERSION - 1, PROTOCOL_VERSION + 1)) {
            val pc = peer.copy(protocolVersion = version, deviceName = "我的电脑", platform = "Windows")
            assertEquals("我的电脑 · 版本不兼容，请更新", pc.displayNameWithCompatibility())
        }
        assertTrue(UPGRADE.contains("设备"))
        assertFalse(UPGRADE.any { it.isDigit() })
    }
    @Test fun rejectLegacy() {
        tx.addQueuedFiles(listOf(file("a")))
        tx.sendQueuedFilesToPeer(peer.copy(protocolVersion=2))
        assertEquals(UPGRADE,tx.statusBanner.value)
        assertTrue(rx.records.value.isEmpty())
    }
    @Test fun tlsUnicodeFolderEmptyAndLarge() {
        val bytes = ByteArray(2*1024*1024+17) { (it % 197).toByte() }
        send(file("空.bin",byteArrayOf()),file("风景 01.jpg",bytes,"照片/冬天"))
        approve()
        done()
        assertArrayEquals(bytes,dst.saved["照片/冬天/风景 01.jpg"])
        assertEquals(0,dst.saved["空.bin"]!!.size)
        assertEquals(2,tx.records.value.count { it.status==TransferStatus.COMPLETED })
    }
    @Test fun duplicatesAndSelectiveQueue() {
        val first = file("a",byteArrayOf(1))
        val second = file("a",byteArrayOf(2))
        send(first,second)
        waitUntil { rx.pendingOffer.value != null }
        assertEquals(2,rx.pendingOffer.value!!.files.size)
        val extra = file("extra")
        tx.addQueuedFiles(listOf(extra))
        approve { it.id == second.id }
        done()
        assertEquals(listOf(first,extra),tx.queuedFiles.value)
        assertArrayEquals(byteArrayOf(2),dst.saved["a"])
        assertEquals(1,tx.records.value.count { it.status==TransferStatus.SKIPPED })
    }
    @Test fun cancelBeforeConfirmation() {
        send(file("one"))
        waitUntil { rx.pendingOffer.value != null }
        val offer = rx.pendingOffer.value!!
        tx.cancelAllActiveTransfers()
        offer.onDecision(offer.files.map { it.id }.toSet(),false)
        done()
        assertTrue(dst.saved.isEmpty())
        assertEquals(TransferStatus.CANCELLED,tx.records.value.single().status)
    }
    @Test fun manyItemsCancellable() {
        val start = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val f = file("first").copy(openStream = { start.countDown(); gate.await(5,TimeUnit.SECONDS); byteArrayOf(1).inputStream() })
        send(f,*(2..121).map { file("file$it") }.toTypedArray())
        assertTrue(start.await(5,TimeUnit.SECONDS))
        assertEquals(121,tx.records.value.count { it.active })
        tx.cancelAllActiveTransfers()
        gate.countDown()
        done()
        assertTrue(dst.saved.isEmpty())
        assertTrue(tx.records.value.none { it.active })
    }
    @Test fun twoPhaseText() {
        val value = "跨品牌 🐱 你好"
        tx.sendTextToPeer(peer,value)
        waitUntil { rx.pendingOffer.value != null }
        assertTrue(rx.records.value.isEmpty())
        approve(trust = true)
        done()
        assertEquals(value,rx.records.value.single().textContent)
        assertTrue(rx.isTrustedDevice(a.pin))
        tx.sendTextToPeer(peer,"again")
        done()
        assertEquals("again",rx.records.value.first().textContent)
        rx.removeTrustedDevice(a.pin)
        assertFalse(rx.isTrustedDevice(a.pin))
    }
    @Test fun cancelTextNeverSendsBody() {
        tx.sendTextToPeer(peer,"sensitive")
        waitUntil { rx.pendingOffer.value != null }
        val old = rx.pendingOffer.value!!
        tx.cancelAllActiveTransfers()
        old.onDecision(emptySet(),false)
        done()
        assertTrue(rx.records.value.isEmpty())
    }
    @Test fun rejectAndConcurrentDoNotReplace() {
        tx.sendTextToPeer(peer,"one")
        waitUntil { rx.pendingOffer.value != null }
        val old = rx.pendingOffer.value!!
        tx.sendTextToPeer(peer,"two")
        waitUntil { tx.records.value.any { it.status==TransferStatus.FAILED } }
        assertSame(old,rx.pendingOffer.value)
        old.onDecision(null,false)
        done()
        tx.sendTextToPeer(peer,"three")
        waitUntil { rx.pendingOffer.value != null }
        old.onDecision(null,false)
        assertNotNull(rx.pendingOffer.value)
        approve()
        done()
        assertEquals("three",rx.records.value.single().textContent)
    }
    @Test fun detectGrowingOrChangedSource() {
        val f = file("growing",byteArrayOf(1,2)).copy(size=1)
        send(f)
        done()
        assertEquals(TransferStatus.FAILED,tx.records.value.single().status)
        assertTrue(dst.saved.isEmpty())
        val mutable = byteArrayOf(1,2,3)
        tx.clearQueuedFiles()
        send(file("changed",mutable))
        waitUntil { rx.pendingOffer.value != null }
        mutable[1] = 0
        approve()
        done()
        assertTrue(dst.saved.isEmpty())
        assertTrue(tx.records.value.none { it.status==TransferStatus.COMPLETED })
    }

    @Test fun stagedResumeAndReceipt() {
        val pipe = FilePipeline(dst)
        val payload = ByteArray(400002) { it.toByte() }
        val meta = file("staged",payload).inspect(Work("scan"))
        assertThrows(EOFException::class.java) {
            pipe.receive(payload.take(10000).toByteArray().inputStream(),a.pin,meta,0,Work("a"),"batch")
        }
        assertEquals(10000L,pipe.offset(a.pin,meta))
        assertTrue(dst.saved.isEmpty())
        val result = pipe.receive(payload.inputStream(10000,payload.size-10000), a.pin,meta,10000,Work("a"),"batch")
        assertEquals(meta.digest,result.digest)
        assertTrue(pipe.issued(a.pin,meta,"batch"))
        assertEquals(0L,pipe.offset(a.pin,meta))
        assertArrayEquals(payload,dst.saved["staged"])
    }
    @Test fun corruptAndFailedPublish() {
        val pipe = FilePipeline(dst)
        val meta = file("safe").inspect(Work("scan"))
        assertThrows(IllegalStateException::class.java) {
            pipe.receive(byteArrayOf(2).inputStream(),a.pin,meta,0,Work("a"))
        }
        assertTrue(dst.saved.isEmpty())
        dst.fail = true
        assertThrows(IllegalStateException::class.java) {
            pipe.receive(byteArrayOf(1).inputStream(),a.pin,meta,0,Work("a"))
        }
        assertEquals(1,dst.aborts.get())
        assertFalse(pipe.issued(a.pin,meta,"batch"))
    }
    @Test fun limitedStorageAndBadPath() {
        dst.free = RESERVE
        send(file("sample"))
        approve()
        done()
        assertTrue(dst.saved.isEmpty())
        assertEquals(TransferStatus.FAILED,tx.records.value.single().status)
        assertThrows(IllegalArgumentException::class.java) { file("a",folder="../other").inspect(Work("b")) }
        assertEquals(8L*1024*1024*1024, listOf(FileMeta("f","a",4L*1024*1024*1024)).requiredBytes())
    }
    @Test fun directPullAndRevoke() {
        val payload = ByteArray(456789) { it.toByte() }
        val f = file("direct",payload)
        rx.addQueuedFiles(listOf(f))
        rx.setHotspotActive(true)
        val key = rx.directToken.value!!
        tx.pullFromDirectHost(peer.ip,peer.port,key,peer.deviceName,b.pin)
        approve(tx)
        done()
        assertArrayEquals(payload,src.saved["direct"])
        rx.setHotspotActive(false)
        assertNull(rx.directToken.value)
        assertThrows(IllegalStateException::class.java) { FastHttpClient(a).manifest(peer,key,Work("w"),null) }
    }
    @Test fun cancelDirectBatch() {
        val counter = AtomicInteger()
        val gate = CountDownLatch(1)
        val started = CountDownLatch(1)
        val f = file("first").copy(openStream = {
            check(counter.incrementAndGet() == 1)
            started.countDown(); gate.await(5,TimeUnit.SECONDS)
            byteArrayOf(1).inputStream()
        })
        rx.addQueuedFiles(listOf(f,file("second")))
        rx.setHotspotActive(true)
        tx.pullFromDirectHost(peer.ip,peer.port,rx.directToken.value!!,peer.deviceName,b.pin)
        approve(tx)
        assertTrue(started.await(5,TimeUnit.SECONDS))
        tx.cancelAllActiveTransfers()
        gate.countDown()
        done()
        assertTrue(src.saved.isEmpty())
        assertTrue(tx.records.value.all { it.status == TransferStatus.CANCELLED })
        assertTrue(tx.statusBanner.value!!.contains("成功 0 / 2"))
    }
    @Test fun completedOffersDoNotWakeMaintenance() {
        val pipe = FilePipeline(dst)
        val calls = AtomicInteger()
        val server = FastHttpServer(b, pipe, rx, reschedule = { calls.incrementAndGet() })
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
        try {
            val endpoint = peer.copy(port = server.start(scope, 0, loop))
            rx.manualOnly = false
            rx.trustedDevices.value = listOf(TrustedDevice(a.pin, "A", "test"))
            val content = byteArrayOf(1, 2, 3)
            val meta = file("received", content).inspect(Work("inspect"))
            val req = PrepareRequest(a.pin, "A", "test", listOf(meta))
            pipe.receive(content.inputStream(), a.pin, meta, 0, Work("receive"), req.batch)
            val client = FastHttpClient(a)
            val retry = client.prepare(endpoint, req, Work("retry"), null)
            assertEquals(setOf(meta.id), retry.completed)
            assertEquals(0, calls.get())
            assertNull(server.nextExpiryMs())
            client.prepare(endpoint, req.copy(batch = randomId()), Work("file"), null)
            client.prepare(endpoint, PrepareRequest(a.pin, "A", "test", emptyList(), 3), Work("text"), null)
            assertEquals(2, calls.get())
            assertNotNull(server.nextExpiryMs())
        } finally {
            server.stop()
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }
    @Test fun resumeOverTlsAndReceiptRetry() {
        val bytes = ByteArray(1000000) { (it % 251).toByte() }
        val f = file("resume",bytes)
        val meta = f.inspect(Work("test"))
        val pipe = FilePipeline(dst)
        assertThrows(EOFException::class.java) {
            pipe.receive(bytes.inputStream(0,20000),a.pin,meta,0,Work("partial"))
        }
        rx.manualOnly = false
        rx.trustedDevices.value = listOf(TrustedDevice(a.pin,"A","test"))
        val req = PrepareRequest(a.pin,"A","test",listOf(meta))
        val c = FastHttpClient(a)
        val grant = c.prepare(peer,req,Work("w"),null)
        assertEquals(20000L,grant.offsets[meta.id])
        c.upload(peer,grant.sessionId,f,meta,20000,Work("upload"),null)
        assertArrayEquals(bytes,dst.saved["resume"])
        val retry = c.prepare(peer,req,Work("retry"),null)
        assertTrue(retry.completed.contains(f.id))
        assertEquals(1,dst.commits.get())
        assertEquals(0,dst.aborts.get())
    }
    @Test fun webPairAndSnapshot() {
        rx.addQueuedFiles(listOf(file("one")))
        rx.setWebPortalEnabled(true)
        val web = rx.web()!!
        rx.addQueuedFiles(listOf(file("two")))
        assertEquals(1,web.files.size)
        assertFalse(web.allow(null,peer.ip))
        assertNull(web.pair("bad",peer.ip))
        val secret = web.pair(web.code,peer.ip)
        assertNotNull(secret)
        assertNull(web.pair(web.code,peer.ip))
        assertTrue(web.allow("fd=$secret",peer.ip))
        assertFalse(web.allow("fd=$secret","10.0.0.2"))
        web.lastUsed = 0
        assertFalse(web.allow("fd=$secret",peer.ip))
        rx.setWebPortalEnabled(true,true)
        assertTrue(rx.web()!!.files.isEmpty())
        rx.setWebPortalEnabled(false)
        assertNull(rx.web())
    }
    @Test fun manualDeviceAndPermissions() {
        val lan = LanDiscovery(a.pin,{"test"},"brand",httpPortProvider={ 53317 })
        lan.addOrUpdateManualPeer(peer.copy(lastSeenAt = System.currentTimeMillis() - 11000))
        LanDiscovery::class.java.getDeclaredMethod("pruneStalePeers").apply { isAccessible = true }.invoke(lan)
        assertTrue(lan.peers.value.single().manual)
        assertTrue(NetworkUtils.allowed("192.168.70.22"))
        assertFalse(NetworkUtils.allowed("192.168.500.0"))
        assertFalse(NetworkUtils.allowed("example.com"))
    }
    @Test fun noHistoryInPrivacyMode() {
        hide = true
        tx.sendTextToPeer(peer,"hidden")
        approve()
        done()
        Thread.sleep(200)
        assertTrue(src.rows.isEmpty())
    }

    @Test fun browserHttpsPairUploadAndRevoke() {
        val ca = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null); setCertificateEntry("phone", b.certificate) }
        val tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ca) }
        val tls = SSLContext.getInstance("TLS").apply { init(emptyArray(), tm.trustManagers, null) }
        fun call(path: String, body: String? = null, cookie: String = ""): Pair<Header,String> {
            (tls.socketFactory.createSocket(peer.ip,rx.webPort.value) as SSLSocket).use { s ->
                s.soTimeout = 5000
                val line = if (body == null) "GET" else "POST"
                val req = "$line $path HTTP/1.1\r\nHost: ${peer.ip}:${rx.webPort.value}\r\nContent-Length: ${body?.toByteArray()?.size ?: 0}\r\n" +
                    "X-FastDrop: 1\r\nCookie: $cookie\r\nConnection: close\r\n\r\n" + body.orEmpty()
                s.outputStream.write(req.toByteArray())
                s.outputStream.flush()
                val input = s.inputStream.buffered()
                val head = readHeader(input)
                return head to head.read(input)
            }
        }
        val f = file("hello.txt","hello".toByteArray())
        rx.addQueuedFiles(listOf(f))
        rx.setWebPortalEnabled(true)
        val endpoint = "/api/web/"
        assertTrue(call("/").second.contains("一次性配对码"))
        assertTrue(call(endpoint+"files").first.start.contains("403"))
        val paired = call(endpoint+"pair",rx.web()!!.code)
        val cookie = paired.first.fields.getValue("set-cookie").substringBefore(';')
        assertTrue(call(endpoint+"files",cookie=cookie).second.contains("hello.txt"))
        assertEquals("hello",call(endpoint+"download?id="+f.id,cookie=cookie).second)
        assertTrue(call(endpoint+"upload?name=upload.txt","重庆",cookie).first.start.contains("200"))
        assertArrayEquals("重庆".toByteArray(),dst.saved["upload.txt"])
        assertTrue(call(endpoint+"text","收到",cookie).first.start.contains("200"))
        assertEquals("收到",rx.records.value.first().textContent)
        rx.setWebPortalEnabled(false)
        assertEquals(0,rx.webPort.value)
        assertThrows(IOException::class.java) { call(endpoint+"files",cookie=cookie) }
        rx.setWebPortalEnabled(true)
        assertTrue(call(endpoint+"files",cookie=cookie).first.start.contains("403"))
    }

    @Test fun failedItemsRetryOnly() {
        dst.fail = true
        send(file("resume1"),file("resume2"))
        approve(trust = true)
        done()
        assertEquals(2,tx.records.value.count { it.canRetry })
        dst.fail = false
        tx.retryFailed()
        done()
        assertEquals(2,dst.commits.get())
        assertTrue(tx.queuedFiles.value.isEmpty())
    }

    @Test fun oneConnectionSingleReadAndMissingReceipt() {
        val streamingPeer = peer.copy(streaming = true)
        rx.trustedDevices.value = listOf(TrustedDevice(a.pin,"A","test"))
        val counter = AtomicInteger()
        val files = List(500) { n ->
            val bytes = ByteArray(n * 8) { it.toByte() }
            file("piece$n",bytes).copy(openStream = { counter.incrementAndGet(); bytes.inputStream() })
        }
        val metas = files.map { it.streamingMeta() }
        assertEquals(0,counter.get())
        val request = PrepareRequest(a.pin,"A","test",metas)
        val client = FastHttpClient(a)
        BatchConnection().use { conn ->
            fun work() = Work(randomId()).apply { session = conn }
            val grant = client.prepare(streamingPeer,request,work(),null)
            assertTrue(grant.accepted)
            assertEquals(0,counter.get())
            files.forEachIndexed { i,f -> client.upload(streamingPeer,grant.sessionId,f,metas[i],0,work(),null) }
            assertEquals(1,conn.openings)
            assertEquals(files.size,counter.get())
            assertEquals(files.size,dst.saved.size)
            val retry = client.prepare(streamingPeer,request,work(),null)
            assertEquals(files.size,retry.completed.size)
            dst.saved.remove(files.first().name)
            val missing = client.prepare(streamingPeer,request,work(),null)
            assertEquals(setOf(files.first().id),missing.offsets.keys)
            assertEquals(1,conn.openings)
        }
    }
    @Test fun queuedCancelDoesNotReadOrBlockOtherFiles() {
        val started = CountDownLatch(1)
        val allow = CountDownLatch(1)
        val counter = AtomicInteger()
        val first = file("first").copy(openStream = {
            started.countDown()
            allow.await(8,TimeUnit.SECONDS)
            byteArrayOf(1).inputStream()
        })
        val skip = file("skip").copy(openStream = { counter.incrementAndGet(); byteArrayOf(1).inputStream() })
        tx.addQueuedFiles(listOf(first,skip,file("last")))
        tx.sendQueuedFilesToPeer(peer.copy(streaming = true))
        approve()
        assertTrue(started.await(5,TimeUnit.SECONDS))
        val id = tx.records.value.single { it.fileName == "skip" }.id
        tx.cancelTransfer(id)
        assertEquals(TransferStatus.CANCELLED,tx.records.value.single { it.id == id }.status)
        allow.countDown()
        done()
        assertEquals(0,counter.get())
        assertEquals(setOf("first","last"), dst.saved.keys)
    }
    @Test fun streamingCheckpointAndSeek() {
        val durable = object : PlatformFileSink by dst {
            override fun createAt(target: ReceiveTarget,meta: FileMeta) =
                createIncomingFile(meta.name,meta.mimeType,meta.size,meta.folder)
            val path = File(dst.stagingDir,"pending")
            var committed = false
            fun handle(append: Boolean) = object : SavedFileHandle {
                override val savedUriString = "test://file"
                override val displayPath = "big"
                override val outputStream = FileOutputStream(path,append)
                override fun commit() { committed = true }
                override fun abort() { path.delete() }
            }
            override fun createIncomingFile(fileName: String,mimeType: String,expectedSize: Long,folder: String) = handle(false)
            override fun readSaved(uri: String): InputStream = path.inputStream()
            override fun canResume(uri: String,position: Long) = path.length() >= position
            override fun verifyPending(uri: String,position: Long,boundary: String) =
                path.inputStream().use { verifyCheckpoint(it,position,boundary) }
            override fun reopen(meta: FileMeta,uri: String,position: Long): SavedFileHandle {
                RandomAccessFile(path,"rw").use { it.setLength(position) }
                return handle(true)
            }
        }
        val bytes = ByteArray(BLOCK_SIZE*3+43) { (it % 251).toByte() }
        var seek = 0L
        val f = file("big",bytes).copy(openAt = { at ->
            seek = at
            bytes.inputStream(at.toInt(),bytes.size-at.toInt())
        })
        val meta = f.streamingMeta()
        val pipe = FilePipeline(durable)
        dst.free = RESERVE + f.size
        val body = ByteArrayOutputStream()
        f.sendFrames(body,0,Work("send"),meta)
        assertEquals(meta.wireLength(0),body.size().toLong())
        assertThrows(EOFException::class.java) {
            pipe.receive(body.toByteArray().inputStream(0,BLOCK_SIZE*2+500),a.pin,meta,0,Work("receive"))
        }
        assertFalse(durable.committed)
        val offset = pipe.offset(a.pin,meta)
        assertEquals(BLOCK_SIZE*2L,offset)
        assertEquals(0,pipe.offset(a.pin,f.copy(revision = 1).streamingMeta()))
        dst.free = RESERVE + f.size - offset
        body.reset()
        val receipt = f.sendFrames(body,offset,Work("resume"),meta)
        assertEquals(BLOCK_SIZE.toLong(),seek)
        val saved = pipe.receive(body.toByteArray().inputStream(),a.pin,meta,offset,Work("receive"))
        assertTrue(durable.committed)
        assertEquals(receipt,saved.digest)
        assertArrayEquals(bytes,durable.path.readBytes())
        assertTrue(pipe.pending().isEmpty())
    }
    @Test fun corruptStreamIsNotPublished() {
        val f = file("bad",byteArrayOf(1,2))
        val meta = f.streamingMeta()
        val out = ByteArrayOutputStream()
        f.sendFrames(out,0,Work("send"),meta)
        val pipe = FilePipeline(dst)
        for (i in listOf(0,2,out.size()-1)) {
            val bytes = out.toByteArray()
            bytes[i] = (bytes[i]+1).toByte()
            assertThrows(IllegalStateException::class.java) {
                pipe.receive(bytes.inputStream(),a.pin,meta,0,Work("test"))
            }
        }
        assertTrue(dst.saved.isEmpty())
        assertEquals(3,dst.aborts.get())
        assertEquals(f.size,listOf(meta).requiredBytes())
    }
    @Test fun hotspotPublishAfterConnect() {
        rx.setHotspotActive(true)
        val token = rx.directToken.value!!
        val client = FastHttpClient(a)
        assertTrue(client.manifest(peer,token,Work("read"),null).files.isEmpty())
        rx.addQueuedFiles(listOf(file("later")))
        assertTrue(client.manifest(peer,token,Work("read"),null).files.isEmpty())
        rx.publishDirect()
        assertEquals("later",client.manifest(peer,token,Work("read"),null).files.single().name)
        assertEquals(token,rx.directToken.value)
        assertThrows(IllegalStateException::class.java) { FastHttpClient(keys()).manifest(peer,token,Work("read"),null) }
    }
    @Test fun phoneApprovalAndOriginCheck() {
        rx.setWebPortalEnabled(true,true,true)
        val port = rx.webPort.value
        fun call(path: String, cookie: String = "",host: String = "[::ffff:127.0.0.1]:$port", origin: String = "http://127.0.0.1:$port"): Pair<Header,String> {
            Socket(loop,port).use { socket ->
                val method = if (path.endsWith("request")) "POST" else "GET"
                socket.soTimeout = 5000
                val line = "$method $path HTTP/1.1\r\nHost: $host\r\nOrigin: $origin\r\nX-FastDrop: 1\r\nContent-Length: 0\r\nCookie: $cookie\r\n\r\n"
                socket.outputStream.write(line.toByteArray())
                val input = socket.inputStream.buffered()
                val head = readHeader(input)
                return head to head.read(input)
            }
        }
        assertTrue(call("/",host = "test.example:$port").first.start.contains("403"))
        assertTrue(call("/",origin = "http://test.example:$port").first.start.contains("403"))
        assertTrue(call("/info").first.start.contains("403"))
        val result = CompletableFuture.supplyAsync { call("/api/web/request") }
        waitUntil { rx.web()!!.request.value != null }
        rx.web()!!.request.value!!.decision.complete(true)
        val cookie = result.get(5,TimeUnit.SECONDS).first.fields.getValue("set-cookie").substringBefore(';')
        rx.addQueuedFiles(listOf(file("hidden")))
        rx.publishWeb()
        assertEquals("[]",call("/api/web/files",cookie).second)
        assertTrue(call("/api/web/files").first.start.contains("403"))
    }
    @Test fun apkSetRoundTripAndLimits() {
        val items = List(3) { i -> File(src.stagingDir,"app$i").apply { writeText("apk$i") } }
        val target = File(src.stagingDir,"archive")
        val temp = File(dst.stagingDir,"temp")
        ApkArchive.write(items,target)
        val entries = linkedMapOf<String,String>()
        ApkArchive.read(target.inputStream(),temp,12) { name,file -> entries[name] = file.readText() }
        assertEquals("apk0",entries["base.apk"])
        assertEquals("apk2",entries["split_2.apk"])
        assertThrows(IllegalArgumentException::class.java) { ApkArchive.read(target.inputStream(),temp,5) { _,_ -> } }
        assertFalse(temp.exists())
    }
    @Test fun temporaryIdentityUsesDistinctKeysAndMutualTls() {
        val temp = com.fastdrop.transfer.platform.DeviceIdentity.temporary()
        val other = com.fastdrop.transfer.platform.DeviceIdentity.temporary()
        assertNotEquals(temp.pin, other.pin)
        assertEquals(peer.deviceId,FastHttpClient(temp).fetchPeerInfo(peer.ip,peer.port,peer.deviceId).deviceId)
    }
    @Test fun sendTrustCannotGrantIncomingAccess() {
        rx.rememberRecipient(peer.copy(deviceId = a.pin))
        assertTrue(rx.isTrustedDevice(a.pin))
        send(file("inbound"))
        waitUntil { rx.pendingOffer.value != null }
        assertTrue(dst.saved.isEmpty())
        rx.pendingOffer.value!!.onDecision(null,false)
        done()
        assertTrue(dst.saved.isEmpty())
    }
    @Test fun revokeSingleGrantWithoutClosingBatch() {
        rx.trustedDevices.value = listOf(TrustedDevice(a.pin,"A","test"))
        val client = FastHttpClient(a)
        val first = file("1")
        val second = file("2")
        val req = PrepareRequest(a.pin,"A","test",listOf(first.streamingMeta(),second.streamingMeta()))
        val grant = client.prepare(peer,req,Work("grant"),null)
        client.cancel(peer,grant.sessionId,first.id,null)
        assertThrows(Exception::class.java) {
            client.upload(peer,grant.sessionId,first,first.streamingMeta(),0,Work("invalid"),null)
        }
        client.upload(peer,grant.sessionId,second,second.streamingMeta(),0,Work("valid"),null)
        assertEquals(setOf("2"),dst.saved.keys)
    }
    @Test fun droppedAndChangedSourceIsRejected() {
        val bytes = ByteArray(9)
        val f = file("truncated",bytes)
        val pipe = FilePipeline(dst)
        val meta = f.streamingMeta()
        val out = ByteArrayOutputStream()
        f.sendFrames(out,0,Work("send"),meta)
        assertThrows(EOFException::class.java) {
            pipe.receive(out.toByteArray().inputStream(0,out.size()-2),a.pin,meta,0,Work("rx"))
        }
        assertTrue(dst.saved.isEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            f.copy(checkSource = { false }).sendFrames(out,0,Work("retry"),meta)
        }
        assertNotEquals(meta.source, f.copy(id = randomId()).streamingMeta().source)
        assertEquals(f.copy(revision = 77).streamingMeta().source,
            f.copy(id = randomId(),revision = 77).streamingMeta().source)
    }
    @Test fun apkArchiveRejectsUnexpectedPaths() {
        val archive = ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(archive).use { zip ->
            for (name in listOf("base.apk","../unwanted.apk")) {
                zip.putNextEntry(java.util.zip.ZipEntry(name))
                zip.write(5)
                zip.closeEntry()
            }
        }
        val temp = File(dst.stagingDir,"temp")
        assertThrows(IllegalArgumentException::class.java) {
            ApkArchive.read(archive.toByteArray().inputStream(),temp,64) { _,_ -> }
        }
        assertFalse(temp.exists())
    }
    @Test fun standbyIsOptInAndReversesOnReturn() {
        val policy = StandbyPolicy()
        fun state(now: Long, screen: Boolean = false, enabled: Boolean = false, active: Boolean = false,
                  minutes: Int = 10, waiting: Boolean = false) =
            policy.evaluate(now,screen,enabled,minutes,active,waiting)
        assertEquals(StandbyPolicy.Decision(true,false),state(0,screen = true))
        assertEquals(StandbyPolicy.Decision(true,false),state(1))
        assertEquals(StandbyPolicy.Decision(true,false),state(59_000))
        assertEquals(StandbyPolicy.Decision(false,false),state(61_000))
        assertEquals(StandbyPolicy.Decision(true,false),state(62_000,screen = true))
        assertTrue(state(63_000,active = true).notify)
        assertFalse(state(64_000,screen = true).notify)
        assertTrue(state(65_000,enabled = true).notify)
        assertFalse(state(666_000,enabled = true).notify)
        assertTrue(state(667_000,enabled = true,minutes = 0).notify)
        assertTrue(state(800_000,waiting = true).listen)
        assertFalse(state(900_000).notify)
    }
    @Test fun cacheBudgetIsBoundedAndReturned() {
        val quota = ShareBudget()
        val size = 32L shl 20
        assertFalse(quota.reserve(size+1,Long.MAX_VALUE))
        assertFalse(quota.reserve(size,RESERVE+size-1))
        repeat(4) { assertTrue(quota.reserve(size,Long.MAX_VALUE)) }
        assertFalse(quota.reserve(1,Long.MAX_VALUE))
        quota.release(size)
        assertTrue(quota.reserve(size,Long.MAX_VALUE))
    }
    @Test fun noRevisionSourceCanBeReselectedWithStableHint() {
        val path = File(src.stagingDir,"sample")
        val size = 6L shl 20
        RandomAccessFile(path,"rw").use { it.setLength(size) }
        fun source() = SendableFile(randomId(),"movie",size,MIME,sourceKey = "picker://42",
            sample = path.inputStream().use { sampleSource(it,size) }) { path.inputStream() }.streamingMeta().source
        val first = source()
        assertEquals(first,source())
        RandomAccessFile(path,"rw").use { it.seek(size-10); it.write(1) }
        assertNotEquals(first,source())
    }
    @Test fun checkpointIntervalAndLocalDamage() {
        assertTrue(checkpointDue(0,BLOCK_SIZE.toLong(),10))
        assertFalse(checkpointDue(1L*BLOCK_SIZE,2L*BLOCK_SIZE,100))
        assertTrue(checkpointDue(1L*BLOCK_SIZE,2L*BLOCK_SIZE,2000))
        assertTrue(checkpointDue(1L*BLOCK_SIZE,5L*BLOCK_SIZE,300))
        val data = ByteArray(BLOCK_SIZE+512) { it.toByte() }
        val file = file("damage",data)
        val path = File(dst.stagingDir,"partial")
        val store = object : PlatformFileSink by dst {
            override fun createAt(target: ReceiveTarget,meta: FileMeta) =
                createIncomingFile(meta.name,meta.mimeType,meta.size,meta.folder)
            override fun createIncomingFile(fileName: String,mimeType: String,expectedSize: Long,folder: String) =
                object : SavedFileHandle {
                    override val displayPath = "partial"
                    override val savedUriString = "test://partial"
                    override val outputStream = path.outputStream()
                    override fun commit() = error("corruption must not commit")
                    override fun abort() { path.delete() }
                }
            override fun readSaved(uri: String): InputStream = path.inputStream()
            override fun canResume(uri: String,position: Long) = path.length() >= position
            override fun verifyPending(uri: String,position: Long,boundary: String) =
                path.inputStream().use { verifyCheckpoint(it,position,boundary) }
            override fun discardPending(uri: String) { path.delete() }
        }
        val meta = file.streamingMeta()
        val body = ByteArrayOutputStream()
        file.sendFrames(body,0,Work("send"),meta)
        val pipe = FilePipeline(store)
        assertThrows(EOFException::class.java) {
            pipe.receive(body.toByteArray().inputStream(0,BLOCK_SIZE+128),a.pin,meta,0,Work("receive"))
        }
        val pos = pipe.offset(a.pin,meta)
        assertEquals(BLOCK_SIZE.toLong(),pos)
        RandomAccessFile(path,"rw").use { it.seek(pos-3); it.write(91) }
        val error = assertThrows(IllegalStateException::class.java) {
            pipe.receive(byteArrayOf().inputStream(),a.pin,meta,pos,Work("retry"))
        }
        assertTrue(error.message.orEmpty().contains("本地断点校验失败"))
        assertFalse(path.exists())
        assertTrue(pipe.pending().isEmpty())
    }
    @Test fun passiveDownloadsCannotBePaused() {
        val socket = Socket()
        val task = tx.inbound("browser","batch",file("a").toMeta(),true,socket)
        assertFalse(tx.records.value.single().canPause)
        tx.pauseTransfer(task.id)
        tx.pauseAll()
        assertFalse(task.cancelled)
        tx.cancelTransfer(task.id)
        assertTrue(task.cancelled)
        tx.ended(task,null,IOException())
        assertFalse(tx.records.value.single().canRetry)
    }
    @Test fun pausedItemsCanResumeWithoutRevivingCancelledItems() {
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val f = file("first").copy(openStream = {
            entered.countDown()
            gate.await(5,TimeUnit.SECONDS)
            byteArrayOf(1).inputStream()
        })
        tx.addQueuedFiles(listOf(f,file("paused"),file("cancelled")))
        tx.sendQueuedFilesToPeer(peer.copy(streaming = true))
        approve(trust = true)
        assertTrue(entered.await(5,TimeUnit.SECONDS))
        fun item(name: String) = tx.records.value.first { it.fileName == name }
        tx.pauseTransfer(item("paused").id)
        tx.cancelTransfer(item("cancelled").id)
        assertEquals(TransferStatus.PAUSED,item("paused").status)
        assertTrue(item("paused").canRetry)
        assertFalse(item("cancelled").canRetry)
        gate.countDown()
        done()
        tx.resumeAll()
        done()
        assertEquals(setOf("first","paused"),dst.saved.keys)
    }
    @Test fun pauseWholeBatchBeforeDecisionAndContinue() {
        tx.addQueuedFiles(List(10) { file("piece$it") })
        tx.sendQueuedFilesToPeer(peer.copy(streaming = true))
        waitUntil { rx.pendingOffer.value != null }
        tx.pauseAll()
        done()
        waitUntil { rx.pendingOffer.value == null }
        assertEquals(10,tx.records.value.count { it.status == TransferStatus.PAUSED && it.canRetry })
        tx.resumeAll()
        approve()
        done()
        assertEquals(10,dst.commits.get())
    }
    @Test fun parallelBatchSupportsTwoIndependentConnections() {
        val overlap = CountDownLatch(2)
        val concurrent = AtomicInteger()
        val peak = AtomicInteger()
        val files = List(500) { n ->
            val bytes = ByteArray(n+1) { (n+it).toByte() }
            file("img$n",bytes).copy(openStream = {
                val active = concurrent.incrementAndGet()
                peak.updateAndGet { old -> maxOf(old,active) }
                try {
                    overlap.countDown()
                    check(overlap.await(4,TimeUnit.SECONDS)) { "two transfers should overlap" }
                } finally { concurrent.decrementAndGet() }
                bytes.inputStream()
            })
        }
        tx.addQueuedFiles(files)
        tx.sendQueuedFilesToPeer(peer.copy(streaming = true))
        approve()
        done()
        assertEquals(2,peak.get())
        assertEquals(500,dst.commits.get())
        for (n in files.indices) assertArrayEquals(ByteArray(n+1) { (n+it).toByte() },dst.saved["img$n"])
        assertTrue(tx.queuedFiles.value.isEmpty())
    }
    @Test fun serialFallbackForLargeOrDuplicateFiles() {
        val files = List(8) { file("f$it").streamingMeta() }
        assertTrue(parallelEligible(files))
        assertFalse(parallelEligible(files + files.first()))
        assertFalse(parallelEligible(files + files.first().copy(name = "F0")))
        assertFalse(parallelEligible(files + files.first().copy(name = "big",size = 9L shl 20)))
        val control = Work("test").apply { session = BatchConnection() }
        for ((negotiated,cool) in listOf(false to true,true to false)) {
            val order = mutableListOf<FileMeta>()
            kotlinx.coroutines.runBlocking {
                transferBatch(files,control,negotiated,{ cool }) { meta,conn ->
                    assertSame(control.session,conn)
                    order.add(meta)
                }
            }
            assertEquals(files,order)
        }
    }
    private fun stopDuringUpload(pause: Boolean) {
        val gate = CountDownLatch(1)
        val reached = CountDownLatch(1)
        val bytes = ByteArray(BLOCK_SIZE + 4*BUF) { (it % 251).toByte() }
        val stream = object : ByteArrayInputStream(bytes) {
            override fun read(out: ByteArray, off: Int, len: Int): Int {
                if (pos >= BLOCK_SIZE + BUF && reached.count > 0) {
                    reached.countDown()
                    gate.await(5,TimeUnit.SECONDS)
                }
                return super.read(out,off,len)
            }
        }
        val f = file("partial",bytes).copy(openStream = { stream })
        tx.addQueuedFiles(listOf(f))
        tx.sendQueuedFilesToPeer(peer.copy(streaming = true))
        approve()
        assertTrue(reached.await(8,TimeUnit.SECONDS))
        try {
            waitUntil { dst.stagingDir.listFiles().orEmpty().any { it.extension == "resume" } }
            val id = tx.records.value.first().id
            if (pause) tx.pauseTransfer(id) else tx.cancelTransfer(id)
        } finally { gate.countDown() }
        done()
        assertTrue(dst.saved.isEmpty())
        if (pause) {
            assertEquals(TransferStatus.PAUSED,tx.records.value.first().status)
            assertEquals(BLOCK_SIZE.toLong(),rx.partials().single().progress)
        } else {
            assertEquals(TransferStatus.CANCELLED,tx.records.value.first().status)
            waitUntil { rx.partials().isEmpty() }
        }
    }
    @Test fun explicitPauseKeepsRemoteCheckpoint() = stopDuringUpload(true)
    @Test fun explicitCancelRemovesRemoteCheckpoint() = stopDuringUpload(false)
    @Test fun parallelHotspotPullAndExactContent() {
        val files = List(16) { n -> file("hot$n",ByteArray(n + 512) { n.toByte() }) }
        rx.addQueuedFiles(files)
        rx.setHotspotActive(true)
        tx.pullFromDirectHost(peer.ip,peer.port,rx.directToken.value!!,peer.deviceName,b.pin)
        approve(tx)
        done()
        assertEquals(files.size,src.commits.get())
        files.forEachIndexed { n,f -> assertArrayEquals(ByteArray(n+512) { n.toByte() },src.saved[f.name]) }
    }

    @Test fun onlySixDigitDeviceCodes() {
        assertEquals("000 001",("0".repeat(63)+"1").shortPin())
        assertTrue(a.pin.shortPin().matches(Regex("[0-9]{3} [0-9]{3}")))
        assertEquals("待验证","012345678901".shortPin())
        assertEquals(64,a.pin.length)
    }

    @Test fun serialAndParallelStopClaimingCancelledWork() {
        val files = List(200) { file("piece$it").streamingMeta() }
        for (parallel in listOf(false,true)) {
            val control = Work(randomId())
            val count = AtomicInteger()
            kotlinx.coroutines.runBlocking {
                transferBatch(files,control,parallel,{ true }) { _,_ ->
                    if (count.incrementAndGet() == 10) control.cancel()
                }
                transferBatch(files,control,parallel,{ true }) { _,_ -> fail("already cancelled") }
            }
            // A second worker may already have claimed one item when cancellation races it.
            assertTrue(count.get() in 10..(if (parallel) 11 else 10))
        }
    }

    private fun stopParallelBatch(pause: Boolean) {
        val opened = AtomicInteger()
        val entered = CountDownLatch(2)
        val gate = CountDownLatch(1)
        tx.addQueuedFiles(List(200) { i -> file("photo$i").copy(openStream = {
            if (opened.incrementAndGet() > 8) {
                entered.countDown()
                check(gate.await(10,TimeUnit.SECONDS))
            }
            byteArrayOf(1).inputStream()
        }) })
        tx.sendQueuedFilesToPeer(peer.copy(streaming = true))
        approve()
        try {
            assertTrue(entered.await(10,TimeUnit.SECONDS))
            if (pause) tx.pauseAll() else tx.cancelBatch(tx.records.value.first().sessionId)
        } finally { gate.countDown() }
        done()
        assertEquals(10,opened.get())
        assertEquals(8,dst.commits.get())
        assertFalse(tx.records.value.any { it.active })
        val message = tx.statusBanner.value!!
        assertTrue(message,message.contains("成功 8 / 200"))
        assertTrue(message,message.contains(if (pause) "暂停 192" else "取消 192"))
        assertFalse(message,message.contains("失败"))
        assertEquals(if (pause) 192 else 0,tx.records.value.count { it.canRetry })
    }
    @Test fun parallelCancelCountsOnceBeforeHistoryTrimming() = stopParallelBatch(false)
    @Test fun parallelPauseCountsOnceAndKeepsAllRows() = stopParallelBatch(true)

    @Test fun mixedFailureAndPauseSummary() {
        val entered = CountDownLatch(2)
        val gate = CountDownLatch(1)
        tx.addQueuedFiles(List(10) { n -> file("mixed$n").copy(openStream = {
            entered.countDown()
            check(gate.await(10,TimeUnit.SECONDS))
            if (n == 0) throw IOException("测试读取失败")
            byteArrayOf(1).inputStream()
        }) })
        tx.sendQueuedFilesToPeer(peer.copy(streaming = true))
        approve()
        try {
            assertTrue(entered.await(10,TimeUnit.SECONDS))
            tx.pauseTransfer(tx.records.value.single { it.fileName == "mixed9" }.id)
        } finally { gate.countDown() }
        done()
        val message = tx.statusBanner.value!!
        listOf("成功 8 / 10","暂停 1","失败 1","测试读取失败").forEach { assertTrue(message,message.contains(it)) }
        assertFalse(message.contains("取消"))
    }

    private fun pausedPull(count: Int = 1, trust: Boolean = false): List<SendableFile> {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val files = listOf(file("start").copy(openStream = {
            entered.countDown()
            check(gate.await(10,TimeUnit.SECONDS))
            byteArrayOf(1).inputStream()
        })) + List(count) { i -> file("paused$i") }
        val complete = CompletableFuture<String>()
        rx.addQueuedFiles(files)
        rx.setHotspotActive(true)
        tx.pullFromDirectHost(peer.ip,peer.port,rx.directToken.value!!,peer.deviceName,b.pin) { _,s -> complete.complete(s) }
        approve(tx,trust)
        try {
            assertTrue(entered.await(10,TimeUnit.SECONDS))
            tx.records.value.filter { it.fileName.startsWith("paused") }.forEach { tx.pauseTransfer(it.id) }
        } finally { gate.countDown() }
        done()
        val msg = complete.get(5,TimeUnit.SECONDS)
        assertEquals(msg,tx.statusBanner.value)
        assertTrue(msg,msg.contains("暂停 $count"))
        assertFalse(msg.contains("取消"))
        return files
    }

    private fun assertRecoverable(id: String) {
        val row = tx.records.value.single { it.id == id }
        assertTrue(row.canRetry)
        assertFalse(row.retrying)
    }
    @Test fun untrustedPullResumeDoesNotPromptAgain() {
        pausedPull()
        val id = tx.records.value.single { it.status == TransferStatus.PAUSED }.id
        tx.retryTransfer(id)
        tx.retryTransfer(id)
        done()
        assertEquals(2,src.commits.get())
        assertEquals("已成功接收 1 个文件",tx.statusBanner.value)
        assertFalse(tx.records.value.any { it.id == id })
        assertTrue(tx.trustedDevices.value.isEmpty())
    }
    @Test fun manualConfirmationAndDismissPreserveRetry() {
        pausedPull()
        val id = tx.records.value.single { it.status == TransferStatus.PAUSED }.id
        tx.manualOnly = true
        tx.resumeAll()
        waitUntil { tx.pendingOffer.value != null }
        tx.retryTransfer(id)
        tx.pendingOffer.value!!.onDecision(null,false)
        done()
        assertRecoverable(id)
        assertEquals(1,src.commits.get())
        tx.resumeAll()
        approve(tx)
        done()
        assertEquals(2,src.commits.get())
    }
    @Test fun changedManifestPromptsEvenIfTrustedAndPreservesOmittedRows() {
        val original = pausedPull(2,true)
        val changed = original[1].copy(name = "changed", revision = 123L)
        rx.addQueuedFiles(listOf(original[0],changed,original[2],file("new")),true)
        rx.publishDirect()
        val keep = tx.records.value.single { it.fileName == "paused1" }.id
        tx.resumeAll()
        waitUntil { tx.pendingOffer.value != null }
        assertEquals(setOf("changed","paused1"),tx.pendingOffer.value!!.files.map { it.name }.toSet())
        approve(tx) { it.id == changed.id }
        done()
        assertRecoverable(keep)
        assertEquals(setOf("start","changed"),src.saved.keys)
        assertTrue(tx.statusBanner.value!!.contains("跳过 1"))
    }
    @Test fun expiredDirectSessionRetainsPausedRecord() {
        pausedPull()
        val id = tx.records.value.single { it.status == TransferStatus.PAUSED }.id
        rx.setHotspotActive(false)
        tx.resumeAll()
        done()
        assertRecoverable(id)
        assertFalse(tx.statusBanner.value!!.contains("0 / 0"))
    }
    @Test fun unavailableFileAndInsufficientSpaceCanRetryAgain() {
        val files = pausedPull()
        val id = tx.records.value.single { it.status == TransferStatus.PAUSED }.id
        rx.clearQueuedFiles()
        rx.publishDirect()
        tx.retryTransfer(id)
        done()
        assertRecoverable(id)
        rx.addQueuedFiles(files)
        rx.publishDirect()
        src.free = 0
        tx.retryTransfer(id)
        done()
        assertRecoverable(id)
        assertTrue(tx.statusBanner.value!!.contains("空间不足"))
        src.free = 100L shl 30
        tx.retryTransfer(id)
        done()
        assertEquals(2,src.commits.get())
    }
    @Test fun failedDirectPullCanDismissThenRetryWithoutPrompt() {
        src.fail = true
        rx.addQueuedFiles(listOf(file("broken")))
        rx.setHotspotActive(true)
        tx.pullFromDirectHost(peer.ip,peer.port,rx.directToken.value!!,peer.deviceName,b.pin)
        approve(tx)
        done()
        val row = tx.records.value.single()
        assertEquals(TransferStatus.FAILED,row.status)
        tx.manualOnly = true
        tx.retryFailed()
        waitUntil { tx.pendingOffer.value != null }
        tx.pendingOffer.value!!.onDecision(null,false)
        done()
        assertRecoverable(row.id)
        tx.manualOnly = false
        src.fail = false
        tx.retryFailed()
        done()
        assertEquals(1,src.commits.get())
        assertFalse(tx.records.value.any { it.canRetry })
    }

    @Test fun pairedAgainUsesNewSessionOnlyAfterConfirmation() {
        val files = pausedPull(trust = true)
        val prior = tx.records.value.single { it.status == TransferStatus.PAUSED }.id
        val token = rx.directToken.value!!
        rx.setHotspotActive(false)
        rx.clearQueuedFiles()
        rx.setHotspotActive(true)
        assertNotEquals(token,rx.directToken.value)
        tx.pullFromDirectHost(peer.ip,peer.port,rx.directToken.value!!,peer.deviceName,b.pin)
        done()
        rx.addQueuedFiles(files)
        rx.publishDirect()
        tx.retryTransfer(prior)
        waitUntil { tx.pendingOffer.value != null }
        assertEquals("paused0",tx.pendingOffer.value!!.files.single().name)
        assertEquals(1,src.commits.get())
        approve(tx)
        done()
        assertEquals(2,src.commits.get())
        assertFalse(tx.records.value.any { it.id == prior })
    }
    @Test fun retryPermissionBoundToFullPinTokenAndAllMetadata() {
        val meta = file("same").streamingMeta()
        val manifest = DirectManifest(b.pin,"peer","B", listOf(meta))
        val prior = DirectRetry("sameToken",b.pin,mapOf(meta.id to meta),mapOf(meta.id to "row"))
        assertTrue(prior.unchanged("sameToken",manifest))
        assertFalse(prior.unchanged("otherToken",manifest))
        assertFalse(prior.unchanged("sameToken",manifest.copy(deviceId = a.pin)))
        for (other in listOf(meta.copy(size = 2),meta.copy(folder = "other"),meta.copy(source = a.pin),
                meta.copy(id = randomId()),meta.copy(mimeType = "text/plain"))) {
            assertFalse(prior.unchanged("sameToken",manifest.copy(files = listOf(other))))
        }
    }
    @Test fun mixedSummaryCountsEachOutcomeAndIncludesMultipleCauses() {
        val result = summarizeBatch("peer",true,listOf(
            ItemOutcome(TransferStatus.PAUSED),ItemOutcome(TransferStatus.COMPLETED),
            ItemOutcome(TransferStatus.CANCELLED),ItemOutcome(TransferStatus.SKIPPED),
            ItemOutcome(TransferStatus.FAILED,"无法读取"),ItemOutcome(TransferStatus.FAILED,"连接中断")
        ),declined = 1)
        assertEquals(1,result.completed)
        for (text in listOf("成功 1 / 7","失败 2","暂停 1","取消 1","跳过 2","无法读取","连接中断"))
            assertTrue(result.message,result.message.contains(text))
    }

    @Test fun stopWhileLastTlsConnectionIsClosingThenRestart() {
        val client = FastHttpClient(a)
        repeat(32) {
            val port = rx.serverPort.value
            assertEquals(b.pin,client.fetchPeerInfo(peer.ip,port,b.pin).deviceId)
            rx.stop()
            assertFalse(rx.isListening)
            rx.start(0,loop,false)
            assertTrue(rx.isListening)
        }
    }

    @Test fun destinationCapturedAtConfirmationForWholeBatch() {
        dst.target = ReceiveTarget("one","资料")
        tx.addQueuedFiles(List(16) { file("p$it") })
        tx.sendQueuedFilesToPeer(peer.copy(streaming = true))
        waitUntil { rx.pendingOffer.value != null }
        val offer = rx.pendingOffer.value!!
        assertEquals(dst.target,offer.preview.target)
        dst.target = ReceiveTarget("next","后来")
        offer.onDecision(offer.files.map { it.id }.toSet(),false)
        done()
        assertEquals(16,dst.saved.size)
        assertTrue(dst.saved.keys.all { it.startsWith("资料/") })
    }

    @Test fun trustedSenderCanUseOneTimeFolderWithoutChangingDefault() {
        val default = ReceiveTarget("one","已有")
        val once = ReceiveTarget("two","本次")
        dst.target = default
        rx.trustedDevices.value = listOf(TrustedDevice(a.pin,"tx","A"))
        dst.ask = true
        tx.addQueuedFiles(listOf(file("x",folder = "dir")))
        tx.sendQueuedFilesToPeer(peer.copy(streaming = true))
        waitUntil { rx.pendingOffer.value != null }
        val offer = rx.pendingOffer.value!!
        assertTrue(offer.askLocation)
        assertTrue(offer.inspect(once).fits(offer.files))
        offer.onDecision(offer.files.map { it.id }.toSet(),false,once)
        done()
        assertEquals(default,dst.target)
        assertEquals(setOf("本次/dir/x"),dst.saved.keys)
        dst.ask = false
        send(file("y"))
        done()
        assertTrue("已有/y" in dst.saved.keys)
    }

    @Test fun hotspotOneTimeFolderSurvivesRetryAndSettingChanges() {
        src.ask = true
        val once = ReceiveTarget("temp","临时")
        val first = file("first")
        rx.addQueuedFiles(listOf(first))
        rx.setHotspotActive(true)
        src.fail = true
        tx.pullFromDirectHost(peer.ip,peer.port,rx.directToken.value!!,peer.deviceName,b.pin)
        waitUntil { tx.pendingOffer.value != null }
        tx.pendingOffer.value!!.onDecision(setOf(first.id),false,once)
        done()
        assertEquals(TransferStatus.FAILED,tx.records.value.first().status)
        src.target = ReceiveTarget("other","变更")
        src.ask = false
        src.fail = false
        tx.retryFailed()
        done()
        assertEquals(setOf("临时/first"),src.saved.keys)
    }

    @Test fun webDirectoryConsentIsBatchScopedAndCannotBeBypassed() {
        dst.ask = true
        rx.setWebPortalEnabled(true,true,true)
        val port = rx.webPort.value
        var cookie = ""
        fun post(path: String,body: String = ""): Pair<Header,String> {
            Socket(loop,port).use { socket ->
                socket.soTimeout = 10000
                val line = "POST /api/web/$path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nOrigin: http://127.0.0.1:$port\r\n" +
                    "X-FastDrop: 1\r\nContent-Length: ${body.toByteArray().size}\r\nCookie: $cookie\r\n\r\n"
                socket.outputStream.write((line+body).toByteArray())
                val input = socket.inputStream.buffered()
                val head = readHeader(input)
                return head to head.read(input)
            }
        }
        val pair = CompletableFuture.supplyAsync { post("request") }
        waitUntil { rx.web()!!.request.value != null }
        rx.web()!!.request.value!!.decision.complete(true)
        cookie = pair.get(10,TimeUnit.SECONDS).first.fields.getValue("set-cookie").substringBefore(';')
        assertTrue(post("upload?name=one","a").first.start.contains("403"))
        val json = """[{"id":"0","name":"one","size":1},{"id":"1","name":"two","size":1}]"""
        val plan = CompletableFuture.supplyAsync { post("prepare",json) }
        waitUntil { rx.pendingOffer.value != null }
        val offer = rx.pendingOffer.value!!
        assertTrue(offer.browser)
        offer.onDecision(setOf("0"),true,ReceiveTarget("web","电脑"))
        val response = plan.get(10,TimeUnit.SECONDS)
        assertTrue(response.first.start.contains("200"))
        assertFalse(response.second.contains("电脑"))
        val decision = wireJson.decodeFromString<PrepareResponse>(response.second)
        assertEquals(setOf("0"),decision.offsets.keys)
        val upload = "upload?batch=${decision.sessionId}"
        assertTrue(post("$upload&id=1&name=two","a").first.start.contains("403"))
        assertTrue(post("$upload&id=0&name=other","a").first.start.contains("403"))
        assertTrue(post("$upload&id=0&name=one","a").first.start.contains("200"))
        assertTrue(post("$upload&id=0&name=one","a").first.start.contains("403"))
        assertTrue(rx.trustedDevices.value.isEmpty())
        assertEquals(setOf("电脑/one"),dst.saved.keys)
    }

    @Test fun repeatedLanOfferSuggestsOnlyPreviouslyApprovedFolder() {
        dst.ask = true
        val once = ReceiveTarget("once","只存本批")
        val one = file("one").streamingMeta()
        val two = file("two").streamingMeta()
        val original = PrepareRequest(a.pin,"sender","A",listOf(one,two))
        fun decide(req: PrepareRequest,want: ReceiveTarget,confirm: ReceiveTarget) {
            val answer = CompletableFuture.supplyAsync { rx.decide(req,"127.0.0.1") { Thread.sleep(10); true } }
            waitUntil { rx.pendingOffer.value != null }
            val offer = rx.pendingOffer.value!!
            assertEquals(want,offer.preview.target)
            offer.onDecision(setOf(req.files.first().id),false,confirm)
            assertEquals(confirm,answer.get(3,TimeUnit.SECONDS)!!.target)
        }
        decide(original,dst.target,once)
        decide(original.copy(files = listOf(one)),once,once)
        decide(original.copy(files = listOf(one),batch = randomId()),dst.target,dst.target)
        decide(original.copy(files = listOf(two)),dst.target,dst.target)
    }

    @Test fun localVerifierRejectsExpiredAndWronglySignedCertificates() {
        val generator = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        val pair = generator.generateKeyPair()
        fun certificate(end: Date,key: PrivateKey): java.security.cert.X509Certificate {
            val dn = X500Principal("CN=Test")
            val builder = JcaX509v3CertificateBuilder(dn,BigInteger.TEN,Date(0),end,dn,pair.public)
            return JcaX509CertificateConverter().getCertificate(
                builder.build(JcaContentSignerBuilder("SHA256withECDSA").build(key)))
        }
        val expired = certificate(Date(1000),pair.private)
        val invalid = certificate(Date(4102444800000L),generator.generateKeyPair().private)
        for (bad in listOf(expired,invalid)) {
            assertThrows(java.security.cert.CertificateException::class.java) {
                a.tm.checkClientTrusted(arrayOf(bad),"EC")
            }
            assertThrows(java.security.cert.CertificateException::class.java) {
                a.tm.checkServerTrusted(arrayOf(bad),"EC")
            }
        }
        a.tm.checkServerTrusted(arrayOf(b.certificate),"EC")
    }
}
