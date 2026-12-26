package com.fastdrop.transfer.protocol

import kotlinx.serialization.encodeToString
import java.io.*
import java.net.*
import javax.net.SocketFactory
import javax.net.ssl.SSLSocket

data class Header(val start: String, val fields: Map<String,String>) {
    val length: Long get() = fields["content-length"]?.toLongOrNull()?.also { require(it >= 0) }
        ?: error("缺少数据长度")
    fun read(input: InputStream, limit: Int = MAX_CONTROL): String {
        require(length in 0..limit.toLong()) { "消息过长" }
        val data = ByteArray(length.toInt())
        DataInputStream(input).readFully(data)
        return data.toString(Charsets.UTF_8)
    }
}

fun readHeader(input: InputStream): Header {
    val out = ByteArrayOutputStream()
    var tail = 0
    while (true) {
        val b = input.read()
        if (b < 0) throw EOFException("连接中断")
        require(out.size() < 32768)
        out.write(b)
        tail = (tail shl 8) or b
        if (tail == 0x0d0a0d0a) break
    }
    val lines = out.toString("UTF-8").trimEnd('\r','\n').split("\r\n")
    val map = mutableMapOf<String,String>()
    for (line in lines.drop(1)) {
        val key = line.substringBefore(':').trim().lowercase()
        require(':' in line && key != "transfer-encoding" && (key !in setOf("content-length","host","origin","x-session","connection") || key !in map))
        map[key] = line.substringAfter(':').trim()
    }
    return Header(lines.first(), map)
}

// One sequential exchange at a time. Never replay an upload on a stale socket.
class BatchConnection : Closeable {
    private var socket: SSLSocket? = null
    private var writer: BufferedOutputStream? = null
    fun output() = requireNotNull(writer)
    private var reader: BufferedInputStream? = null
    private var target: Triple<String,Int,String>? = null
    private var lastUsed = 0L
    var openings = 0
        private set
    fun <T> exchange(sec: TransportSecurity, peer: PeerDevice, factory: SocketFactory?, w: Work,
                     block: (SSLSocket,BufferedInputStream,String) -> T): T {
        val endpoint = Triple(peer.ip,peer.port,peer.deviceId)
        w.check()
        try {
            if (socket?.isClosed != false || target != endpoint || System.nanoTime() - lastUsed > 50_000_000_000L) {
                close()
                val raw = factory?.createSocket() ?: Socket()
                try {
                    w.attach(raw)
                    raw.tcpNoDelay = true
                    raw.sendBufferSize = 512 * 1024
                    raw.receiveBufferSize = 512 * 1024
                    raw.connect(InetSocketAddress(peer.ip,peer.port),6500)
                    raw.soTimeout = 15000
                    socket = sec.open(raw,peer.ip,peer.port,peer.deviceId.ifBlank { null })
                    reader = BufferedInputStream(socket!!.inputStream,BUF)
                    writer = BufferedOutputStream(socket!!.outputStream,64 * 1024)
                    target = endpoint
                    openings++
                } catch (e: Exception) { raw.close(); throw e }
            }
            val tls = requireNotNull(socket)
            w.attach(tls)
            return block(tls,requireNotNull(reader),tls.session.peerCertificates.first().encoded.sha()).also { lastUsed = System.nanoTime() }
        } catch (e: Exception) { close(); throw e }
        finally { w.socket = null }
    }
    override fun close() {
        runCatching { socket?.close() }
        socket = null
        writer = null
        reader = null
        target = null
    }
}

class FastHttpClient(private val security: TransportSecurity) {
    private fun <T> request(peer: PeerDevice, path: String, work: Work, factory: SocketFactory?,
                            payload: ByteArray? = null, token: String = "", file: SendableFile? = null,
                            meta: FileMeta? = null, offset: Long = 0,
                            extendedOffer: Boolean = false, result: (Header,InputStream,String) -> T): T {
        require(peer.protocolVersion == PROTOCOL_VERSION) { UPGRADE }
        require(peer.deviceId.isPin() || path == "/info") { UPGRADE }
        require(peer.port in 1..65535 && NetworkUtils.allowed(peer.ip)) { "仅支持本地网络地址" }
        require(payload == null || payload.size <= MAX_CONTROL) { "清单过大，请分批传输" }
        val reuse = work.session != null && peer.streaming
        val connection = work.session ?: BatchConnection()
        return connection.exchange(security,peer,factory,work) { tls,input,pin ->
                work.check()
                // An accepted offer may need to verify a large interrupted prefix
                // or reconcile an already saved file before returning offsets.
                tls.soTimeout = when {
                    extendedOffer -> 900_000
                    path == "/offer" || path.startsWith("/manifest") -> 180_000
                    else -> 60_000
                }
                val out = connection.output()
                val method = if (file == null && payload == null) "GET" else "POST"
                val size = if (file != null) requireNotNull(meta).wireLength(offset) else payload?.size?.toLong() ?: 0L
                val header = buildString {
                    append("$method $path HTTP/1.1\r\nHost: ${peer.ip}:${peer.port}\r\n")
                    append("Content-Length: $size\r\n")
                    if (token.isNotEmpty()) {
                        require(token.isId())
                        append("X-Session: $token\r\n")
                    }
                    append("Connection: ${if (reuse) "keep-alive" else "close"}\r\n\r\n")
                }
                out.write(header.toByteArray())
                if (payload != null) out.write(payload)
                if (file != null) {
                    requireNotNull(meta)
                    if (meta.source.isNotEmpty()) work.digest = file.sendFrames(out,offset,work,meta)
                    else file.writeBody(out,meta,offset,work)
                }
                out.flush()
                val head = readHeader(input)
                val status = head.start.split(" ").getOrNull(1)?.toIntOrNull()
                if (status != 200) error(head.read(input, 1024).ifBlank { "连接失败 ($status)" })
                val value = result(head,input,pin)
                if (!reuse || head.fields["connection"] != "keep-alive") connection.close()
                value
        }
    }

    fun fetchPeerInfo(ip: String, port: Int, pin: String = "", factory: SocketFactory? = null): PeerDevice {
        val remote = PeerDevice(pin, "", "", "", ip, port)
        return request(remote, "/info", Work(randomId()), factory) { head, input, verified ->
            val ann = wireJson.decodeFromString<DeviceAnnouncement>(head.read(input, 4096))
            require(ann.deviceId == verified && ann.protocolVersion == PROTOCOL_VERSION) { UPGRADE }
            remote.copy(deviceId = verified, deviceName = ann.deviceName.take(60), brand = ann.brand.take(50),
                platform = ann.platform.take(40), manual = true, streaming = ann.streaming, verifiedByQr = pin.isPin())
        }
    }
    fun prepare(peer: PeerDevice, req: PrepareRequest, w: Work, factory: SocketFactory?) =
        request(peer, "/offer", w, factory, wireJson.encodeToString(req).toByteArray(),
            extendedOffer = req.files.sumOf { it.size } >= (256L shl 20)) { h,i,_ ->
            wireJson.decodeFromString<PrepareResponse>(h.read(i))
        }
    fun text(peer: PeerDevice, session: String, text: String, w: Work, factory: SocketFactory?) {
        val bytes = text.toByteArray()
        request(peer, "/text", w, factory, bytes, session) { h,i,_ ->
            check(wireJson.decodeFromString<Receipt>(h.read(i)) == Receipt(bytes.size.toLong(), bytes.sha()))
        }
    }
    fun upload(peer: PeerDevice, session: String, file: SendableFile, meta: FileMeta, offset: Long,
               w: Work, factory: SocketFactory?) {
        require(offset in 0..file.size)
        request(peer, "/upload?id=${file.id}&offset=$offset", w, factory, token = session,
            file = file, meta = meta, offset = offset) { h,i,_ ->
            check(wireJson.decodeFromString<Receipt>(h.read(i)) == Receipt(file.size, meta.digest.ifEmpty { w.digest })) { "文件回执不一致" }
        }
    }
    fun cancel(peer: PeerDevice, token: String, id: String, factory: SocketFactory?, pause: Boolean = false) {
        request(peer,"/cancel?id=$id&pause=${if (pause) 1 else 0}",Work(randomId()),factory,byteArrayOf(),token) { h,i,_ -> h.read(i) }
    }
    fun manifest(peer: PeerDevice, token: String, w: Work, factory: SocketFactory?) =
        request(peer, "/manifest?frames=1", w, factory, token = token) { h,i,pin ->
            wireJson.decodeFromString<DirectManifest>(h.read(i)).also {
                require(it.deviceId == pin)
                it.files.validateList()
            }
        }
    fun pull(peer: PeerDevice, token: String, meta: FileMeta, w: Work, factory: SocketFactory?, sink: FilePipeline,
             batch: String, target: ReceiveTarget = sink.defaultTarget()): Published {
        val offset = sink.offset(peer.deviceId, meta,target)
        return request(peer, "/pull?id=${meta.id}&offset=$offset&frames=${if (meta.source.isNotEmpty()) 1 else 0}", w, factory, token = token) { h,i,_ ->
            require(h.length == meta.wireLength(offset)) { "清单长度与文件不一致" }
            sink.receive(i, peer.deviceId, meta, offset, w, batch,target = target)
        }
    }
}
