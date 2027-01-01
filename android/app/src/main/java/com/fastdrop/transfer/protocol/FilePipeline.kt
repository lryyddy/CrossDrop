package com.fastdrop.transfer.protocol

import java.io.*
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

const val BUF = 256 * 1024
val wireJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = true }
fun String.safeSegment() = isNotBlank() && this !in listOf(".", "..") && toByteArray().size <= 240 &&
    none { it.code < 32 || it in "\\/:*?\"<>|\u007f" || it in '\u202a'..'\u202e' }
fun FileMeta.validate(web: Boolean = false) {
    require(id.isId() && name.safeSegment() && size in 0..(16L shl 40) && (web || (source.isPin() && digest.isEmpty()) || (source.isEmpty() && digest.isPin()))) { "文件信息无效" }
    require(folder.toByteArray().size <= 1024 && (folder.isEmpty() || folder.split('/').all { it.safeSegment() })) { "目录无效" }
    require(mimeType.length <= 150 && mimeType.all { it.code in 32..126 }) { "无效文件类型" }
}
fun List<FileMeta>.validateList() {
    require(size <= MAX_FILES && map { it.id }.distinct().size == size) { "文件清单无效或过大" }
    forEach { it.validate() }
}
// A staged file and the published MediaStore copy coexist only while that file commits.
fun List<FileMeta>.requiredBytes(): Long = sumOf { it.size } + (filter { it.source.isEmpty() }.maxOfOrNull { it.size } ?: 0L)
fun String.cleanMime() = takeIf { it.matches(Regex("[a-zA-Z0-9.+_-]+/[a-zA-Z0-9.+_-]+")) } ?: MIME

class Work(val id: String, private val report: (Long,Long) -> Unit = { _, _ -> }) {
    @Volatile internal var outcome: ItemOutcome? = null
    @Volatile var socket: Socket? = null
    @Volatile var cancelled = false
    @Volatile var committed = false
    @Volatile var paused = false
    var attempt = ""
    var digest = ""
    @Volatile var onCancel: (() -> Unit)? = null
    var session: BatchConnection? = null
    private var last = System.nanoTime()
    private var prior = 0L
    fun check() { if (cancelled && !committed) throw InterruptedIOException("已取消") }
    fun attach(s: Socket) { socket = s; if (cancelled) { runCatching { s.close() }; check() } }
    fun cancel() {
        synchronized(this) {
            if (committed || cancelled) return
            cancelled = true
        }
        runCatching { socket?.close() }
        onCancel?.invoke()
    }
    fun progress(n: Long, force: Boolean = false) {
        check()
        val now = System.nanoTime()
        val elapsed = (now - last) / 1_000_000L
        if (force || elapsed >= 250L) {
            report(n, if (force) 0L else (n - prior).coerceAtLeast(0) * 1000L / elapsed.coerceAtLeast(1))
            last = now
            prior = n
        }
    }
}

fun SendableFile.inspect(work: Work): FileMeta {
    val md = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(BUF)
    var count = 0L
    work.check()
    openStream().use { input ->
        while (true) {
            work.check()
            val n = input.read(buf)
            if (n < 0) break
            count += n
            require(count <= size) { "源文件已变化，请重新选择" }
            md.update(buf, 0, n)
        }
    }
    require(count == size) { "源文件已变化，请重新选择" }
    return toMeta().copy(digest = md.digest().hex(), mimeType = mimeType.cleanMime()).also { it.validate() }
}

fun SendableFile.writeBody(output: OutputStream, meta: FileMeta, offset: Long, work: Work) {
    require(offset in 0..size && meta.size == size)
    val md = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(BUF)
    work.progress(offset, true)
    openStream().use { input ->
        var read = 0L
        do {
            work.check()
            val n = if (size == 0L) 0 else input.read(buf, 0, minOf(buf.size.toLong(), size - read).toInt())
            if (n < 0) throw EOFException("源文件变短，请重新选择")
            md.update(buf, 0, n)
            val skip = (offset - read).coerceIn(0L, n.toLong()).toInt()
            read += n
            // Hold the last chunk until the entire source matches the offered content.
            if (read == size) {
                require(input.read() == -1 && md.digest().hex() == meta.digest) { "源文件已变化，请重新选择" }
            }
            work.check()
            if (skip < n) {
                output.write(buf, skip, n - skip)
                work.progress(read)
            }
        } while (read < size)
        output.flush()
    }
}

data class Published(val uri: String?, val path: String, val digest: String, val fullDigest: String = digest)
class FilePipeline(private val sink: PlatformFileSink) {
    private val active = ConcurrentHashMap.newKeySet<String>()
    private val dir get() = sink.stagingDir.apply { mkdirs() }
    private fun file(peer: String, meta: FileMeta) =
        File(dir, ("$peer|${meta.path}|${meta.digest}|${meta.size}").toByteArray().sha() + ".part")
    private val streams = PendingFiles(sink)
    val verification get() = streams.verification
    private val receipts = Completions(sink)
    fun issued(peer: String, meta: FileMeta, batch: String, target: ReceiveTarget = sink.defaultTarget()) =
        receipts.matches(peer,meta,batch,sink.route(target,meta),verify = true)
    fun discardTransfer(peer: String, meta: FileMeta, attempt: String, target: ReceiveTarget) = streams.discardTransfer(peer,meta,attempt,sink.route(target,meta))
    fun pending() = streams.list()
    fun discard(key: String) = streams.discard(key)
    fun clean() {
        streams.clean()
        dir.listFiles()?.filter { it.extension in setOf("ok", "part", "next") && it.name !in active && System.currentTimeMillis() - it.lastModified() > PART_TTL }
            ?.forEach { it.delete() }
    }
    fun offset(peer: String, meta: FileMeta, target: ReceiveTarget = sink.defaultTarget()): Long {
        if (meta.source.isNotEmpty()) return streams.offset(peer, meta,sink.route(target,meta))
        val length = file(peer, meta).length()
        return if (length in 1 until meta.size) length else 0L
    }
    private val reservations = SpaceReservations()
    fun defaultTarget() = sink.defaultTarget()
    fun askTarget() = sink.askTarget()

    fun preview(peer: String, files: List<FileMeta>, target: ReceiveTarget,
                web: Boolean = false, offsets: Map<String,Long>? = null, batch: String? = null): SavePreview {
        val spaces = mutableMapOf<String,VolumeSpace>()
        fun measure(where: ReceiveTarget) = spaces.getOrPut(where.tree) { sink.space(where) }
        val needs = files.associate { meta ->
            val location = sink.route(target,meta)
            if (batch != null && !web && receipts.matches(peer,meta,batch,location,verify = false))
                return@associate meta.id to SpaceNeed(measure(location).volume,0L)
            val disk = measure(location)
            val pos = if (web) 0 else offsets?.get(meta.id) ?: if (meta.source.isEmpty()) offset(peer,meta,target) else streams.estimate(peer,meta,location)
            val staged = !web && meta.source.isEmpty()
            if (staged) measure(ReceiveTarget())
            meta.id to SpaceNeed(disk.volume, if (staged) meta.size else meta.size-pos,
                if (staged) meta.size-pos else 0L)
        }
        val free = mutableMapOf<String,Long>()
        spaces.values.forEach { free[it.volume] = minOf(free[it.volume] ?: Long.MAX_VALUE,it.usable) }
        return SavePreview(target,free,needs)
    }

    fun receive(input: InputStream, peer: String, meta: FileMeta, offset: Long, work: Work,
                batch: String = "", web: Boolean = false, target: ReceiveTarget = sink.defaultTarget()): Published {
        meta.validate(web)
        require(offset in 0..meta.size)
        val files = listOf(meta)
        val plan = preview(peer,files,target,web,mapOf(meta.id to offset))
        return reservations.use(plan.free,plan.required(files)) {
            receiveReserved(input,peer,meta,offset,work,batch,web,sink.route(target,meta))
        }
    }
    private fun receiveReserved(input: InputStream, peer: String, meta: FileMeta, offset: Long, work: Work,
                                batch: String, web: Boolean, target: ReceiveTarget): Published {
        if (meta.source.isNotEmpty() || web) {
            val published = streams.receive(input, peer, meta, offset, work, web,target)
            if (!web && batch.isNotBlank()) runCatching { receipts.record(peer,meta,batch,target,published) }
            return published
        }
        val part = file(peer, meta)
        require(active.add(part.name)) { "该文件正在接收" }
        try {
            require(offset == 0L || offset == offset(peer, meta)) { "续传位置已变化，请重试" }
            val buf = ByteArray(BUF)
            val md = MessageDigest.getInstance("SHA-256")
            if (offset > 0) part.inputStream().use { source ->
                while (true) {
                    work.check()
                    val n = source.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            var count = offset
            work.progress(offset, true)
            FileOutputStream(part, offset > 0).use { target ->
                while (count < meta.size) {
                    work.check()
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), meta.size - count).toInt())
                    if (n < 0) throw EOFException("传输中断，已保留续传进度")
                    target.write(buf, 0, n)
                    md.update(buf, 0, n)
                    count += n
                    work.progress(count)
                }
            }
            val digest = md.digest().hex()
            if (!web && digest != meta.digest) {
                part.delete()
                error("完整性校验失败，请重新传输")
            }
            work.check()
            val handle = sink.createAt(target,meta)
            try {
                handle.outputStream.use { out ->
                    part.inputStream().use { src ->
                        var written = 0L
                        while (true) {
                            work.check()
                            val n = src.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            written += n
                        }
                        require(written == meta.size)
                        out.flush()
                    }
                }
                synchronized(work) {
                    work.check()
                    handle.commit()
                    work.committed = true
                }
            } catch (e: Exception) {
                if (!work.committed) runCatching { handle.abort() }
                throw e
            }
            if (batch.isNotBlank()) runCatching { receipts.record(peer,meta,batch,target,Published(handle.savedUriString,handle.displayPath,digest)) }
            part.delete()
            return Published(handle.savedUriString, handle.displayPath, digest)
        } finally {
            active.remove(part.name)
            if (web) part.delete()
        }
    }
}
