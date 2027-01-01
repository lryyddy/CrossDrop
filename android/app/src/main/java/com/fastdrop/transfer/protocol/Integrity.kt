package com.fastdrop.transfer.protocol

import java.io.*
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

internal fun File.replaceAtomically(body: String) {
    val temp = File(parentFile,"$name.next")
    temp.writeText(body)
    Files.move(temp.toPath(),toPath(),StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE)
}

private fun readBlock(src: InputStream, length: Long, buf: ByteArray, hash: MessageDigest) {
    var left = length
    while (left > 0) {
        val n = src.read(buf,0,minOf(left,buf.size.toLong()).toInt())
        if (n <= 0) throw EOFException("文件长度已变化")
        hash.update(buf,0,n)
        left -= n
    }
}

// Private sidecar entries are fixed-size, indexed by block. Append only the
// new hashes before publishing a checkpoint. A torn tail is never trusted.
internal class BlockLedger(private val file: File, offset: Long) {
    private val queued = ByteArrayOutputStream()
    private var cursor = offset / BLOCK_SIZE * 32
    private val complete = MessageDigest.getInstance("SHA-256")
    init {
        if (cursor > 0) file.inputStream().buffered().use { input ->
            val buffer = ByteArray(8192)
            var left = cursor
            while (left > 0) {
                val n = input.read(buffer,0,minOf(left,8192L).toInt())
                check(n > 0) { "断点摘要缺失" }
                complete.update(buffer,0,n)
                left -= n
            }
        }
    }
    fun add(hash: ByteArray) {
        complete.update(hash)
        queued.write(hash)
    }
    fun flush() {
        if (queued.size() == 0) return
        RandomAccessFile(file,"rw").use {
            it.seek(cursor)
            it.write(queued.toByteArray())
            cursor = it.filePointer
        }
        queued.reset()
    }
    fun digest() = complete.digest().hex()
}

internal data class ValidPrefix(val bytes: Long, val boundary: String)

internal fun verifyPrefix(sink: PlatformFileSink, item: PendingEntry, ledger: File,
                          progress: (Long) -> Unit = {}): ValidPrefix {
    // v1.2.4 only authenticated the last full block. Only a single-block
    // checkpoint can be upgraded without trusting unauthenticated data.
    if (!item.hasLedger) {
        if (item.progress != BLOCK_SIZE.toLong() || !sink.verifyPending(item.uri,item.progress,item.boundary))
            return ValidPrefix(0,"")
        ledger.writeBytes(item.boundary.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
        return ValidPrefix(item.progress,item.boundary)
    }
    if (!ledger.isFile) return ValidPrefix(0,"")
    val buf = ByteArray(BUF)
    val expected = ByteArray(32)
    val digest = MessageDigest.getInstance("SHA-256")
    var last = ValidPrefix(0,"")
    sink.readSaved(item.uri).use { input ->
        DataInputStream(ledger.inputStream().buffered()).use { hashes ->
            while (last.bytes < item.progress) {
                try {
                    hashes.readFully(expected)
                } catch (_: EOFException) { break }
                // Short provider reads may be temporary. Keep the last known checkpoint.
                readBlock(input,BLOCK_SIZE.toLong(),buf,digest)
                if (!MessageDigest.isEqual(expected,digest.digest())) break
                val end = last.bytes + BLOCK_SIZE
                if (end == item.progress && expected.hex() != item.boundary) break
                last = ValidPrefix(end,expected.hex())
                progress(end)
            }
        }
    }
    return last
}

@Serializable
private data class Completion(val uri: String, val route: String, val length: Long,
                              val path: String, val digest: String, val version: String?)

// A receipt is only consulted on the original batch's retry. New transfers
// never reopen the destination to compute this digest.
internal class Completions(private val sink: PlatformFileSink) {
    private fun file(peer: String,m: FileMeta,batch: String,to: ReceiveTarget): File {
        val key = "$peer|$batch|${m.id}|${m.digest}|${m.source}${to.suffix}".toByteArray().sha()
        return File(sink.stagingDir,"$key.ok")
    }
    fun record(peer: String,m: FileMeta,batch: String,to: ReceiveTarget,saved: Published) {
        val uri = saved.uri ?: return
        val digest = saved.fullDigest
        if (!digest.isPin()) return
        val version = if (m.size >= BLOCK_SIZE) runCatching { sink.versionOf(uri) }.getOrNull() else null
        val row = Completion(uri,to.suffix,m.size,m.path,digest,version)
        file(peer,m,batch,to).replaceAtomically(wireJson.encodeToString(row))
    }
    fun matches(peer: String,m: FileMeta,batch: String,to: ReceiveTarget,verify: Boolean): Boolean {
        val file = file(peer,m,batch,to)
        if (!file.isFile || System.currentTimeMillis()-file.lastModified() !in 0L until PART_TTL) return false
        return runCatching {
            val row = wireJson.decodeFromString<Completion>(file.readText())
            if (row.length != m.size || row.route != to.suffix || row.path != m.path ||
                !sink.publishedExists(row.uri,m.size)) return false
            if (row.version != null && row.version != sink.versionOf(row.uri)) return false
            if (!verify) return true
            val hash = MessageDigest.getInstance("SHA-256")
            val block = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(minOf(BUF.toLong(),m.size.coerceAtLeast(1)).toInt())
            sink.readSaved(row.uri).use { input ->
                if (m.source.isEmpty()) readBlock(input,m.size,buf,hash)
                else {
                    var left = m.size
                    while (left > 0) {
                        val n = minOf(left,BLOCK_SIZE.toLong())
                        readBlock(input,n,buf,block)
                        hash.update(block.digest())
                        left -= n
                    }
                }
                input.read() == -1 && hash.digest().hex() == row.digest &&
                    (row.version == null || row.version == sink.versionOf(row.uri))
            }
        }.getOrDefault(false)
    }
}
