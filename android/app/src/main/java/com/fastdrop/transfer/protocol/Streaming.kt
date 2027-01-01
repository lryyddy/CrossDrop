package com.fastdrop.transfer.protocol

import java.io.*
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

fun checkpointDue(previous: Long, current: Long, elapsedMs: Long) =
    previous == 0L || current - previous >= (16L shl 20) || elapsedMs >= 2000L

const val BLOCK_SIZE = 4 * 1024 * 1024
private const val HASH = 32
private fun digest() = MessageDigest.getInstance("SHA-256")
fun FileMeta.wireLength(offset: Long): Long {
    require(offset in 0..size)
    if (source.isEmpty()) return size - offset
    require(offset % BLOCK_SIZE == 0L)
    val n = size - offset
    return n + HASH * ((n + BLOCK_SIZE - 1) / BLOCK_SIZE + 1 + if (offset > 0) 1 else 0)
}
private fun InputStream.readHash(): ByteArray = ByteArray(HASH).also { DataInputStream(this).readFully(it) }
private fun InputStream.advance(n: Long, w: Work) {
    var remaining = n
    while (remaining > 0) {
        w.check()
        val skipped = skip(remaining)
        if (skipped == 0L && read() < 0) throw EOFException("源文件变短")
        remaining -= maxOf(skipped,1L)
    }
}
private fun copyBlock(input: InputStream, out: OutputStream?, length: Long, base: Long,
                      buf: ByteArray, work: Work): ByteArray {
    val hash = digest()
    var count = 0L
    while (count < length) {
        work.check()
        val n = input.read(buf,0,minOf(buf.size.toLong(), length - count).toInt())
        if (n <= 0) throw EOFException("传输中断，已保留校验通过的断点")
        hash.update(buf,0,n)
        out?.write(buf,0,n)
        count += n
        if (out != null) work.progress(base + count)
    }
    return hash.digest()
}

// Each block is followed by its fixed-length SHA-256. The final trailer commits
// the ordered block digests for this stream, including the resume boundary.
fun SendableFile.sendFrames(out: OutputStream, offset: Long, work: Work, meta: FileMeta): String {
    require(meta == streamingMeta() && checkSource()) { "源文件已变化，请重新选择" }
    meta.wireLength(offset)
    val begin = (offset - BLOCK_SIZE).coerceAtLeast(0)
    val src = if (begin > 0) openAt?.invoke(begin) ?: openStream().also {
        try { it.advance(begin, work) } catch (e: Exception) { it.close(); throw e }
    } else openStream()
    val root = digest()
    val buf = ByteArray(minOf(BUF.toLong(),size.coerceAtLeast(1)).toInt())
    src.use {
        work.progress(offset,true)
        if (offset > 0) {
            val last = copyBlock(it,null,BLOCK_SIZE.toLong(),begin,buf,work)
            out.write(last)
            root.update(last)
        }
        var pos = offset
        while (pos < size) {
            val amount = minOf(BLOCK_SIZE.toLong(),size-pos)
            val hash = copyBlock(it,out,amount,pos,buf,work)
            out.write(hash)
            root.update(hash)
            pos += amount
        }
        check(it.read() == -1 && checkSource()) { "源文件已变化，请重新选择" }
        work.check()
        val trailer = root.digest()
        out.write(trailer)
        out.flush()
        return trailer.hex()
    }
}

@Serializable
data class PendingEntry(val key: String, val uri: String, val path: String, val progress: Long,
                        val length: Long, val boundary: String, val updated: Long = System.currentTimeMillis(), val attempt: String = "",
                        val destination: String = "", val hasLedger: Boolean = false,
                        val occupied: Long = progress)

class PendingFiles(private val sink: PlatformFileSink) {
    private val active = ConcurrentHashMap.newKeySet<String>()
    private val checking = VerificationTracker()
    val verification get() = checking.progress
    private fun inspectPrefix(item: PendingEntry) = checking.track(item.key, item.progress) { report ->
        verifyPrefix(sink, item, ledger(item.key), report)
    }
    private val verified = ConcurrentHashMap<String,Pair<PendingEntry,String>>()
    private val folder get() = sink.stagingDir.apply { mkdirs() }
    private fun key(peer: String, meta: FileMeta, target: ReceiveTarget) =
        ("$peer|${meta.source}|${meta.path}|${meta.size}${target.suffix}").toByteArray().sha()
    private fun ledger(key: String) = File(folder,"$key.blocks")
    private fun forget(key: String) {
        verified.remove(key)
        val file = entry(key)
        check(!file.exists() || file.delete()) { "无法清理断点记录" }
        ledger(key).delete()
    }
    private fun entry(key: String) = File(folder,"$key.resume")
    private fun read(f: File) = runCatching { wireJson.decodeFromString<PendingEntry>(f.readText()) }.getOrNull()
    private fun entries(): List<PendingEntry> = folder.listFiles()?.filter { it.extension == "resume" && it.nameWithoutExtension !in active }
        ?.mapNotNull { read(it) } ?: emptyList()
    fun pendingUris() = entries().map { it.uri }
    fun list(): List<PendingEntry> = entries().map { row ->
        row.copy(occupied = runCatching { sink.savedLength(row.uri) }.getOrNull() ?: row.progress)
    }
    fun clean() {
        folder.listFiles()?.filter { it.extension == "blocks" && it.nameWithoutExtension.isPin() &&
            it.nameWithoutExtension !in active && !entry(it.nameWithoutExtension).exists() &&
            System.currentTimeMillis() - it.lastModified() > PART_TTL }?.forEach { it.delete() }
        entries().filter { it.progress == 0L || System.currentTimeMillis() - it.updated > PART_TTL }.forEach { runCatching { discard(it.key) } }
    }
    @Synchronized fun discard(key: String) {
        require(key.isPin() && key !in active) { "该文件正在使用" }
        if (entry(key).exists()) sink.discardPending(requireNotNull(read(entry(key))).uri)
        forget(key)
    }
    private fun save(state: PendingEntry) {
        entry(state.key).replaceAtomically(wireJson.encodeToString(state))
    }
    @Synchronized fun discardTransfer(peer: String, meta: FileMeta, attempt: String, target: ReceiveTarget) {
        val id = key(peer,meta,target)
        if (id !in active && attempt.isNotBlank() && readIfPresent(entry(id))?.attempt == attempt) discard(id)
    }
    private fun candidate(peer: String,meta: FileMeta,target: ReceiveTarget): PendingEntry? {
        val id = key(peer,meta,target)
        val file = entry(id)
        if (!file.isFile && !target.custom) migrate(peer,meta,target,id)
        val item = readIfPresent(file) ?: return null
        return item.takeIf { it.key == id && it.length == meta.size && it.path == meta.path &&
            it.progress in 1 until meta.size && it.progress % BLOCK_SIZE == 0L &&
            it.boundary.isPin() && System.currentTimeMillis()-it.updated in 0L until PART_TTL &&
            sink.canResume(it.uri,it.progress) }
    }
    private fun readIfPresent(f: File) = if (f.isFile) read(f) else null

    // Before v1.2.5 MediaStore routes shared one key. Recover by the real
    // pending URI's collection, never by the current media preference alone.
    @Synchronized private fun migrate(peer: String,m: FileMeta,to: ReceiveTarget,id: String) {
        val old = ("$peer|${m.source}|${m.path}|${m.size}").toByteArray().sha()
        val item = readIfPresent(entry(old)) ?: return
        if (id in active || entry(id).exists() || item.hasLedger || sink.legacyRoute(item.uri) != to.suffix) return
        save(item.copy(key = id))
        entry(old).delete()
    }
    fun estimate(peer: String,meta: FileMeta,target: ReceiveTarget): Long =
        candidate(peer,meta,target)?.takeIf { it.hasLedger || it.progress == BLOCK_SIZE.toLong() }?.progress ?: 0

    // Called after approval, before the peer starts uploading. A damaged
    // prefix is shortened to the last contiguous verified block.
    fun offset(peer: String, meta: FileMeta, target: ReceiveTarget): Long {
        val item = candidate(peer,meta,target) ?: return 0
        val id = item.key
        synchronized(this) { check(active.add(id)) { "该文件正在校验或接收" } }
        try {
            check(read(entry(id)) == item) { "断点已变化，请重试" }
            val before = sink.versionOf(item.uri)
            val valid = inspectPrefix(item)
            check(before == null || before == sink.versionOf(item.uri)) { "校验时文件已变化，请重试" }
            val checked = item.copy(progress = valid.bytes,boundary = valid.boundary,hasLedger = true)
            if (checked != item) save(checked)
            if (before != null && valid.bytes > 0) verified[id] = checked to before
            return valid.bytes
        } finally { active.remove(id) }
    }
    fun receive(input: InputStream, peer: String, meta: FileMeta, offset: Long, work: Work, web: Boolean, target: ReceiveTarget): Published {
        val key = key(peer,meta,target)
        synchronized(this) { require(active.add(key)) { "该文件已在接收" } }
        val f = entry(key)
        try {
            val old = if (f.isFile) read(f) else null
            if (offset == 0L && old != null) {
                // Another transfer or a temporarily missing provider may have recovered.
                if (old.progress > 0 && (old.hasLedger || old.progress == BLOCK_SIZE.toLong()) &&
                    candidate(peer,meta,target) != null) {
                    error("存在更新的断点，已保留，请重试续传")
                }
                sink.discardPending(old.uri)
                forget(key)
            }
            val blocks = if (web) null else BlockLedger(ledger(key),offset)
            val handle = if (offset > 0L) {
                require(!web && old != null && old.progress == offset && offset % BLOCK_SIZE == 0L)
                val checked = verified.remove(key)
                if (checked == null || checked.first != old || checked.second != sink.versionOf(old.uri)) {
                    val valid = inspectPrefix(old)
                    if (valid.bytes != offset) {
                        if (valid.bytes == 0L) {
                            sink.discardPending(old.uri)
                            forget(key)
                        } else save(old.copy(progress = valid.bytes,boundary = valid.boundary,hasLedger = true))
                        error("本地断点校验失败，请重试以恢复已验证的部分")
                    }
                }
                sink.reopen(meta,old.uri,offset) ?: run {
                    error("暂时无法续写，已保留断点，请检查接收目录和权限后重试")
                }
            } else sink.createAt(target,meta)
            var checkpoint = offset
            var lastSavedAt = System.nanoTime()
            var latest: PendingEntry? = null
            var valid = true
            val root = digest()
            val buf = ByteArray(minOf(BUF.toLong(),meta.size.coerceAtLeast(1)).toInt())
            try {
                handle.outputStream.use { out ->
                    // Recover orphaned SAF writes if killed before the first verified block.
                    if (target.custom && offset == 0L) {
                        handle.savedUriString?.let { uri ->
                            save(PendingEntry(key,uri,meta.path,0L,meta.size,"",attempt = work.attempt,destination = target.label))
                        }
                    }
                    if (offset > 0) {
                        val boundary = input.readHash()
                        if (boundary.hex() != old?.boundary) {
                            valid = false
                            error("源文件断点已变化，请从头重试")
                        }
                        root.update(boundary)
                    }
                    work.progress(offset,true)
                    var pos = offset
                    while (pos < meta.size) {
                        val length = minOf(BLOCK_SIZE.toLong(),meta.size-pos)
                        val hash = copyBlock(input,out,length,pos,buf,work)
                        if (!web && !MessageDigest.isEqual(hash,input.readHash())) {
                            valid = false
                            error("分块校验失败，已停止保存")
                        }
                        root.update(hash)
                        blocks?.add(hash)
                        pos += length
                        val uri = handle.savedUriString
                        if (!web && uri != null && pos < meta.size) {
                            val item = PendingEntry(key,uri,meta.path,pos,meta.size,hash.hex(),attempt = work.attempt,destination = if (target.custom) target.label else "",hasLedger = true)
                            latest = item
                            val now = System.nanoTime()
                            if (checkpointDue(checkpoint,pos,(now-lastSavedAt)/1_000_000L)) {
                                out.flush()
                                blocks?.flush()
                                save(item)
                                checkpoint = pos
                                lastSavedAt = now
                            }
                        }
                    }
                    out.flush()
                }
                val trailer = root.digest()
                if (!web && !MessageDigest.isEqual(trailer,input.readHash())) {
                    valid = false
                    error("文件结束校验不一致")
                }
                synchronized(work) { work.check(); handle.commit(); work.committed = true }
                runCatching { forget(key) }
                return Published(handle.savedUriString,handle.displayPath,trailer.hex(),blocks?.digest() ?: trailer.hex())
            } catch (e: Exception) {
                // On orderly interruption the data stream has closed, so publish the latest verified prefix.
                if (!work.committed && valid && !web && (!work.cancelled || work.paused)) {
                    latest?.takeIf { it.progress > checkpoint }?.let { state ->
                        runCatching { blocks?.flush(); save(state); checkpoint = state.progress }
                    }
                }
                if (!work.committed && (web || !valid || checkpoint == 0L || (work.cancelled && !work.paused))) {
                    if (runCatching { handle.abort() }.isSuccess) forget(key)
                    else handle.savedUriString?.let { uri ->
                        runCatching { save(PendingEntry(key,uri,meta.path,0L,meta.size,"",destination = target.label)) }
                    }
                }
                throw e
            }
        } finally { active.remove(key) }
    }
}
