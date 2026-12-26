package com.fastdrop.transfer.protocol

import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
import java.io.*
import java.net.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import javax.net.ssl.*

class FastHttpServer(private val sec: TransportSecurity, private val pipe: FilePipeline, private val events: ServerEvents,
                     private val allowParallel: () -> Boolean = { true },
                     private val reschedule: () -> Unit = {}) {
    private val permits = Semaphore(12)
    private class Upload(val pin: String,val file: FileMeta,val target: ReceiveTarget) {
        @Volatile var worker: Work? = null
        @Volatile var stop: Boolean? = null
        @Volatile var endedAt = 0L
        fun interrupt(pause: Boolean) {
            stop = pause
            worker?.let { it.paused = pause; it.cancel() }
        }
    }
    // A separate authenticated control request can arrive just after the data socket closes.
    private val uploads = ConcurrentHashMap<Pair<String,String>,Upload>()
    private val sessions = ConcurrentHashMap<String, Reception>()
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val portals = ConcurrentHashMap<Socket, Any>()
    @Volatile private var listener: SSLServerSocket? = null
    private var webListener: ServerSocket? = null
    @Synchronized fun startWeb(scope: CoroutineScope, web: WebShare): Int {
        stopWeb()
        val socket = if (web.plain) ServerSocket() else sec.listener(false)
        try { socket.bind(InetSocketAddress(requireNotNull(listener).inetAddress,0)) }
        catch (e: Exception) { socket.close(); throw e }
        webListener = socket
        listen(scope,socket,web)
        return socket.localPort
    }
    @Synchronized fun stopWeb() {
        runCatching { webListener?.close() }
        webListener = null
    }
    @Synchronized fun start(scope: CoroutineScope, preferred: Int, address: InetAddress? = null): Int {
        listener?.let { return it.localPort }
        val ss = sec.listener()
        ss.reuseAddress = true
        try { ss.bind(InetSocketAddress(address, preferred)) }
        catch (_: BindException) { ss.bind(InetSocketAddress(address, 0)) }
        listener = ss
        listen(scope,ss,null)
        return ss.localPort
    }

    private fun listen(scope: CoroutineScope, ss: ServerSocket, web: WebShare?) {
        scope.launch(Dispatchers.IO) {
            while (isActive && !ss.isClosed) {
                val client = try { ss.accept() } catch (_: IOException) { break }
                if (!permits.tryAcquire()) { runCatching { client.close() }; continue }
                sockets += client
                if (ss.isClosed || !isActive) {
                    sockets.remove(client)
                    permits.release()
                    runCatching { client.close() }
                    break
                }
                launch(Dispatchers.IO) {
                    try { client.use { serve(it,web) } } catch (_: Exception) {
                        // A disconnected client cannot invalidate a committed local result.
                    } finally {
                        sockets.remove(client)
                        portals.remove(client)
                        permits.release()
                    }
                }
            }
        }
    }
    fun revoke(share: Any?) {
        if (share != null) portals.forEach { (s,v) -> if (v === share) runCatching { s.close() } }
    }
    fun cancelAll() {
        sessions.clear()
        uploads.clear()
        reschedule()
        // A concurrent close can remove the last socket between toList()'s
        // size check and next(). Snapshot via the concurrent key set's toArray().
        for (socket in sockets.toTypedArray()) runCatching { socket.close() }
    }
    @Synchronized fun stop() {
        runCatching { listener?.close() }
        listener = null
        stopWeb()
        cancelAll()
    }
    fun nextExpiryMs(): Long? {
        val now = System.currentTimeMillis()
        val nanos = System.nanoTime()
        val session = sessions.values.asSequence().filter { it.active.get() == 0 }
            .minOfOrNull { 900_001L - (now - it.updated) }
        val upload = uploads.values.asSequence().map { it.endedAt }.filter { it > 0L }
            .minOfOrNull { 60_001L - (nanos - it) / 1_000_000L }
        return listOfNotNull(session, upload).minOrNull()?.coerceAtLeast(1L)
    }
    fun expire() {
        uploads.entries.removeIf { it.value.endedAt > 0 && System.nanoTime() - it.value.endedAt > 60_000_000_000L }
        sessions.entries.removeIf { it.value.active.get() == 0 && System.currentTimeMillis() - it.value.updated > 15 * 60_000L }
    }

    private fun serve(s: Socket, web: WebShare?) {
        s.soTimeout = 12000
        s.tcpNoDelay = true
        s.sendBufferSize = 512 * 1024
        s.receiveBufferSize = 512 * 1024
        if (s is SSLSocket) s.startHandshake()
        val ip = s.inetAddress.hostAddress ?: return
        if (!NetworkUtils.allowed(ip)) return
        val input = BufferedInputStream(s.inputStream, BUF)
        val out = BufferedOutputStream(s.outputStream,64 * 1024)
        do {
            var again = false
            dispatch(s,web,input,out,ip) { again = it }
            if (!again) return
            s.soTimeout = 60000
        } while (!s.isClosed)
    }
    private fun dispatch(s: Socket, portal: WebShare?, input: InputStream, out: OutputStream, ip: String, keep: (Boolean) -> Unit) {
        val h = readHeader(input)
        val requestLine = h.start.split(" ")
        require(requestLine.size == 3)
        val method = requestLine.first()
        val path = requestLine[1].substringBefore("?")
        val params = requestLine[1].substringAfter("?", "").split("&").filter { it.isNotEmpty() }.associate {
            it.substringBefore("=") to URLDecoder.decode(it.substringAfter("=", ""), "UTF-8")
        }
        var sent = false
        fun header(status: Int, mime: String, length: Long, extra: String = "") {
            sent = true
            val reuse = status == 200 && portal == null && h.fields["connection"] == "keep-alive" &&
                (method != "GET" || h.length == 0L)
            keep(reuse)
            val msg = "HTTP/1.1 $status " + (if (status == 200) "OK" else "Error") +
                "\r\nContent-Type: $mime\r\nContent-Length: $length\r\nCache-Control: no-store\r\n" +
                "X-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\n" +
                "Content-Security-Policy: default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'\r\n" +
                extra + "Connection: ${if (reuse) "keep-alive" else "close"}\r\n\r\n"
            out.write(msg.toByteArray())
        }
        fun reply(body: String, status: Int = 200, mime: String = "application/json; charset=utf-8", extra: String = "") {
            val bytes = body.toByteArray()
            require(bytes.size <= MAX_CONTROL)
            header(status, mime, bytes.size.toLong(), extra)
            out.write(bytes)
            out.flush()
        }
        fun deny(msg: String = "未授权或会话已过期，请重新配对", code: Int = 403) =
            reply(msg, code, "text/plain; charset=utf-8")
        fun receive(peer: String, name: String, batch: String, meta: FileMeta, pos: Long, target: ReceiveTarget, web: Boolean = false, upload: Upload? = null) {
            require(h.length == meta.wireLength(pos)) { "文件长度不符合已确认清单" }
            val w = events.inbound(name, batch, meta, false, s)
            if (upload != null) {
                w.attempt = h.fields["x-session"].orEmpty()
                upload.worker = w
                upload.stop?.let { upload.interrupt(it) }
            }
            val saved = try {
                w.check()
                pipe.receive(input, peer, meta, pos, w, batch, web,target)
            } catch (e: Exception) { events.ended(w, null, e); throw e }
            events.ended(w, saved, null)
            reply(wireJson.encodeToString(Receipt(meta.size, saved.digest)))
        }
        fun download(file: SendableFile, meta: FileMeta?, label: String) {
            val pos = if (meta == null) 0L else params["offset"]?.toLongOrNull() ?: error("缺少续传位置")
            require(pos in 0..file.size)
            val w = events.inbound(label, randomId(), file.toMeta(), true, s)
            try {
                val m = meta ?: file.toMeta()
                val encoded = URLEncoder.encode(file.name, "UTF-8").replace("+", "%20")
                header(200, m.mimeType.cleanMime(), m.wireLength(pos),
                    "Content-Disposition: attachment; filename*=UTF-8''$encoded\r\n")
                when {
                    meta == null -> {
                        require(file.checkSource())
                        file.openStream().use { src ->
                            val buffer = ByteArray(BUF)
                            var pos = 0L
                            while (pos < file.size) {
                                w.check()
                                val n = src.read(buffer,0,minOf(buffer.size.toLong(),file.size-pos).toInt())
                                require(n > 0)
                                out.write(buffer,0,n)
                                pos += n
                                w.progress(pos)
                            }
                            out.flush()
                        }
                    }
                    m.source.isNotEmpty() -> file.sendFrames(out,pos,w,m)
                    else -> file.writeBody(out,m,pos,w)
                }
                events.ended(w, null, null)
            } catch (e: Exception) { events.ended(w, null, e); throw e }
        }
        s.soTimeout = 60000
        try {
            if (portal != null) {
                val web = events.web()?.takeUnless { it.expired } ?: return deny("请先在手机开启网页互传", 503)
                portals[s] = web
                if (portal !== web || web !== events.web() || !validWebHost(h,s)) return deny()
                if (path == "/" && method == "GET") return reply(WebPortalHtml.buildHtml("极速互传"), mime = "text/html; charset=utf-8")
                if (method == "POST" && path in setOf("/api/web/request","/api/web/pair")) {
                    val secret = if (path.endsWith("request")) {
                        if (h.fields["x-fastdrop"] != "1" || h.length != 0L) return deny()
                        web.ask(ip)
                    } else if (!web.plain) web.pair(h.read(input,12),ip) else null
                    if (secret == null || events.web() !== web) return deny("未获授权，配对已过期或已连接其他设备")
                    val secure = if (web.plain) "" else " Secure;"
                    return reply("{}", extra = "Set-Cookie: ${web.cookieName}=$secret; Path=/;$secure HttpOnly; SameSite=Strict\r\n")
                }
                if (!web.allow(h.fields["cookie"], ip)) return deny()
                if (method == "POST" && h.fields["x-fastdrop"] != "1") return deny()
                web.active.incrementAndGet()
                try { when ("$method $path") {
                    "GET /api/web/files" -> reply(wireJson.encodeToString(web.files.map { it.toMeta() }))
                    "GET /api/web/download" -> download(web.files.firstOrNull { it.id == params["id"] } ?: return deny(), null, "浏览器 $ip")
                    "POST /api/web/text" -> {
                        val text = h.read(input, MAX_TEXT)
                        require(text.isNotBlank())
                        events.incomingText("浏览器 $ip", text)
                        reply("{}")
                    }
                    "POST /api/web/prepare" -> {
                        val files = wireJson.decodeFromString<List<FileMeta>>(h.read(input))
                        require(files.size in 1..MAX_FILES && files.map { it.id }.distinct().size == files.size)
                        files.forEach {
                            require(it.folder.isEmpty() && it.digest.isEmpty() && it.source.isEmpty())
                            it.validate(true)
                        }
                        val choice = events.decide(PrepareRequest(randomId(),"浏览器","",files),ip,web = true) {
                            Thread.sleep(120)
                            web === events.web() && !s.isClosed
                        } ?: return deny("手机未确认接收，请重试")
                        if (web !== events.web()) return deny()
                        val chosen = files.filter { it.id in choice.ids }
                        require(chosen.isNotEmpty())
                        pipe.preview("",chosen,choice.target,web = true).check(chosen)
                        val batch = web.reserve(chosen,choice.target)
                        reply(wireJson.encodeToString(PrepareResponse(true,batch,offsets = chosen.associate { it.id to 0L })))
                    }
                    "POST /api/web/upload" -> {
                        val meta = FileMeta(params["id"] ?: randomId(),params["name"].orEmpty(),h.length,
                            params["mime"].orEmpty().cleanMime())
                        meta.validate(true)
                        val batch = params["batch"]
                        val target = if (batch == null) {
                            if (pipe.askTarget()) return deny("请刷新网页并在手机确认保存位置")
                            pipe.defaultTarget()
                        } else web.claim(batch,meta) ?: return deny("上传授权已失效")
                        try { receive(randomId(), "浏览器 $ip", batch ?: randomId(),meta,0,target,true) }
                        finally { if (batch != null) web.finish(batch) }
                    }
                    "POST /api/web/cancel" -> {
                        if (h.length != 0L) return deny()
                        web.revoke(params["batch"] ?: return deny(),params["id"])
                        reply("{}")
                    }
                    else -> deny()
                } } finally { web.lastUsed = System.currentTimeMillis(); if (web.active.decrementAndGet() == 0) reschedule() }
                return
            }
            val pin = try { (s as SSLSocket).session.peerCertificates.first().encoded.sha() }
                catch (_: SSLPeerUnverifiedException) { return deny() }
            val token = h.fields["x-session"].orEmpty()
            when ("$method $path") {
                "GET /info" -> reply(wireJson.encodeToString(events.info()))
                "POST /offer" -> {
                    val req = wireJson.decodeFromString<PrepareRequest>(h.read(input))
                    require(req.senderId == pin && req.batch.isId() && req.senderName.length in 1..80 &&
                        req.senderBrand.length <= 60 && !req.senderName.any { it.code < 32 })
                    req.files.validateList()
                    require((req.files.isEmpty() && req.textBytes in 1..MAX_TEXT) ||
                        (req.files.isNotEmpty() && req.textBytes == 0))
                    expire()
                    require(sessions.size < 32) { "接收忙，请稍后重试" }
                    s.soTimeout = 200
                    val accepted = events.decide(req, ip) {
                        try { input.read(); false } catch (_: SocketTimeoutException) { true } catch (_: IOException) { false }
                    }
                    if (accepted == null) return reply(wireJson.encodeToString(PrepareResponse(false, message = "对方拒绝、正忙或请求已超时")))
                    val target = accepted.target
                    val chosen = req.files.filter { it.id in accepted.ids }
                    require(req.textBytes > 0 || chosen.isNotEmpty())
                    val verifying = chosen.any { it.size >= BLOCK_SIZE }
                    if (verifying) events.verifying(true)
                    val done = mutableSetOf<String>()
                    val offsets = mutableMapOf<String,Long>()
                    val pending = mutableListOf<FileMeta>()
                    try {
                        for (file in chosen) {
                            if (pipe.issued(pin,file,req.batch,target)) done.add(file.id)
                            else {
                                pending.add(file)
                                offsets[file.id] = pipe.offset(pin,file,target)
                            }
                        }
                        pipe.preview(pin,pending,target,offsets = offsets).check(pending)
                    } finally { if (verifying) events.verifying(false) }
                    val id = randomId()
                    if (pending.isNotEmpty() || req.textBytes > 0) {
                        sessions[id] = Reception(req, ConcurrentHashMap(pending.associateBy { it.id }), offsets,target)
                        reschedule()
                    }
                    reply(wireJson.encodeToString(PrepareResponse(true, id, offsets = offsets, completed = done, parallel = allowParallel())))
                }
                "POST /cancel" -> {
                    if (!token.isId() || h.length != 0L) return deny()
                    val id = params["id"].orEmpty()
                    val pause = params["pause"] == "1"
                    val session = sessions[token]
                    if (session != null && session.request.senderId != pin) return deny()
                    if (session != null) synchronized(session) {
                        if (id.isEmpty()) session.files.clear() else session.files.remove(id)
                        if (session.files.isEmpty()) sessions.remove(token,session)
                    }
                    val attempts = uploads.entries.filter { (key,value) ->
                        key.first == token && (id.isEmpty() || key.second == id) && value.pin == pin
                    }
                    if (session == null && attempts.isEmpty()) return deny()
                    for ((key,u) in attempts) {
                        u.interrupt(pause)
                        if (u.endedAt != 0L) {
                            if (!pause) pipe.discardTransfer(pin,u.file,token,u.target)
                            uploads.remove(key,u)
                        }
                    }
                    reply("{}")
                }
                "POST /text", "POST /upload" -> {
                    val session = sessions[token] ?: return deny()
                    val req = session.request
                    if (req.senderId != pin || System.currentTimeMillis() - session.updated > 15 * 60_000L) return deny()
                    session.updated = System.currentTimeMillis()
                    if (path == "/text") {
                        require(req.textBytes > 0 && h.length == req.textBytes.toLong() && sessions.remove(token, session))
                        val text = h.read(input, MAX_TEXT)
                        require(text.isNotBlank())
                        events.incomingText(req.senderName, text)
                        reply(wireJson.encodeToString(Receipt(h.length, text.toByteArray().sha())))
                    } else {
                        val key = token to params["id"].orEmpty()
                        val upload = synchronized(session) {
                            val file = session.files.remove(key.second) ?: return deny()
                            session.active.incrementAndGet()
                            Upload(pin,file,session.target).also { uploads[key] = it }
                        }
                        var success = false
                        try {
                            val offset = session.offsets.getValue(upload.file.id)
                            require(params["offset"]?.toLongOrNull() == offset)
                            receive(pin,req.senderName,req.batch,upload.file,offset,session.target,upload = upload)
                            success = true
                        } finally {
                            upload.worker = null
                            upload.endedAt = System.nanoTime()
                            if (upload.stop == false) pipe.discardTransfer(pin,upload.file,token,upload.target)
                            if (success || upload.stop != null || uploads.size > 128) uploads.remove(key,upload)
                            session.updated = System.currentTimeMillis()
                            if (session.active.decrementAndGet() == 0) {
                                if (session.files.isEmpty()) sessions.remove(token,session)
                                reschedule()
                            } else if (!success) reschedule()
                        }
                    }
                }
                "GET /manifest", "GET /pull" -> {
                    val share = events.direct() ?: return deny()
                    portals[s] = share
                    if (share !== events.direct() || !share.allow(token, pin)) return deny()
                    if (path == "/manifest") {
                        val metas = synchronized(share) {
                            if (params["frames"] == "1") share.files.map { it.streamingMeta() } else share.metas ?: share.files.map { it.inspect(Work(it.id)) }.also { share.metas = it }
                        }
                        val info = events.info()
                        reply(wireJson.encodeToString(DirectManifest(info.deviceId, info.deviceName, info.brand, metas,parallel = allowParallel())))
                    } else {
                        val file = share.files.firstOrNull { it.id == params["id"] } ?: return deny()
                        val meta = if (params["frames"] == "1") file.streamingMeta() else share.metas?.firstOrNull { it.id == file.id } ?: return deny()
                        download(file, meta, "直连设备 $ip")
                        share.lastUsed = System.currentTimeMillis()
                    }
                }
                else -> deny()
            }
        } catch (e: Exception) {
            keep(false)
            if (!sent) deny(if (e is IllegalStateException || e is IllegalArgumentException)
                e.message?.takeIf { it.length <= 80 && it.any { c -> c.code > 127 } } ?: "请求无效" else "传输中断或存储失败", 400)
        }
    }
}

// Accept numeric spellings of this interface only. Never resolve a hostname from Host.
internal fun validWebHost(h: Header, s: Socket): Boolean = runCatching {
    val scheme = if (s is SSLSocket) "https" else "http"
    fun matches(value: String): Boolean {
        val uri = URI(value)
        val host = uri.host?.removeSurrounding("[","]") ?: return false
        return uri.scheme.equals(scheme,true) && uri.port == s.localPort && uri.rawUserInfo == null &&
            uri.rawPath.isNullOrEmpty() && uri.query == null && uri.fragment == null &&
            host.matches(Regex("[0-9a-fA-F:.]+")) && (':' in host || host.matches(Regex("[0-9.]+"))) &&
            InetAddress.getByName(host) == s.localAddress
    }
    matches("$scheme://${h.fields["host"]}") && h.fields["origin"]?.let { matches(it) } != false
}.getOrDefault(false)
