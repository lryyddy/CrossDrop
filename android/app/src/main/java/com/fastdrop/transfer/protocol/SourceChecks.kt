package com.fastdrop.transfer.protocol

import java.io.FileInputStream
import java.nio.ByteBuffer
import java.security.MessageDigest

class ShareBudget(private val max: Long = 128L shl 20) {
    private var used = 0L
    @Synchronized fun reserve(size: Long, free: Long): Boolean {
        if (size !in 0..(32L shl 20) || size > max - used || size > free - RESERVE) return false
        used += size
        return true
    }
    @Synchronized fun release(size: Long) { used = (used - size).coerceAtLeast(0L) }
}

// Only for seekable sources without a provider revision. This is a matching hint,
// never a substitute for validating the received blocks or the resume boundary.
fun sampleSource(input: FileInputStream, size: Long): String {
    val channel = input.channel
    require(channel.size() == size && size > BLOCK_SIZE)
    val buf = ByteBuffer.allocate(64 * 1024)
    val hash = MessageDigest.getInstance("SHA-256")
    for (position in listOf(0L,(size - buf.capacity()) / 2,size - buf.capacity())) {
        buf.clear()
        channel.position(position)
        while (buf.hasRemaining()) require(channel.read(buf) > 0)
        hash.update(buf.array())
    }
    return hash.digest().hex()
}
fun verifyCheckpoint(input: FileInputStream, position: Long, expected: String): Boolean {
    if (position < BLOCK_SIZE || input.channel.size() < position) return false
    input.channel.position(position - BLOCK_SIZE)
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(BUF)
    var left = BLOCK_SIZE
    while (left > 0) {
        val n = input.read(buffer,0,minOf(left,buffer.size))
        if (n <= 0) return false
        digest.update(buffer,0,n)
        left -= n
    }
    return digest.digest().hex() == expected
}
