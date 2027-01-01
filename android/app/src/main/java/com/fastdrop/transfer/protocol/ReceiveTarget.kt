package com.fastdrop.transfer.protocol

/** Local-only. A sender never supplies a destination URI. */
data class ReceiveTarget(val tree: String = "", val label: String = "Download/极速互传",
                         val gallery: Boolean = false) {
    val custom get() = tree.isNotEmpty()
    val description get() = label + if (gallery) " · 媒体单独归类" else ""
    val suffix: String by lazy {
        when {
            custom -> "|tree:$tree"
            gallery -> "|media:$collection"
            else -> "|downloads"
        }
    }
    private val collection get() = label.substringBefore('/')
    fun route(folder: String, mime: String): ReceiveTarget =
        if (gallery && folder.isEmpty() && mime.substringBefore('/') in setOf("image","video","audio"))
            when (mime.substringBefore('/')) {
                "image" -> GALLERY
                "video" -> MOVIES
                else -> MUSIC
            } else if (gallery && !custom) copy(gallery = false) else this
    companion object {
        val GALLERY = ReceiveTarget(label = "Pictures/极速互传",gallery = true)
        val MOVIES = ReceiveTarget(label = "Movies/极速互传",gallery = true)
        val MUSIC = ReceiveTarget(label = "Music/极速互传",gallery = true)
    }
}

data class ReceiveChoice(val ids: Set<String>, val target: ReceiveTarget, val autoReceive: Boolean = false)
data class VolumeSpace(val volume: String, val available: Long) {
    val usable get() = (available - RESERVE).coerceAtLeast(0L)
}
data class SpaceNeed(val volume: String, val bytes: Long, val staging: Long = 0)
data class SavePreview(val target: ReceiveTarget, val free: Map<String,Long> = emptyMap(),
                       val needs: Map<String,SpaceNeed> = emptyMap(), val error: String? = null) {
    fun required(files: List<FileMeta>): Map<String,Long> {
        val sums = mutableMapOf<String,Long>()
        var staging = 0L
        for (file in files) {
            val need = needs[file.id] ?: continue
            sums[need.volume] = (sums[need.volume] ?: 0) + need.bytes
            staging = maxOf(staging,need.staging)
        }
        if (staging > 0L) sums[LOCAL_VOLUME] = (sums[LOCAL_VOLUME] ?: 0) + staging
        return sums
    }
    fun fits(files: List<FileMeta>) = error == null && required(files).all { (k,n) -> n <= (free[k] ?: 0L) }
    fun check(files: List<FileMeta>) = require(fits(files)) { error ?: "目标存储空间不足，请更换目录或减少文件" }
}

const val LOCAL_VOLUME = "primary"

// Parallel transfers must reserve against their shared physical storage, even
// when the target directory and the MediaStore collection are different.
internal class SpaceReservations {
    private data class Pool(val capacity: Long, var used: Long = 0)
    private val pools = mutableMapOf<String,Pool>()
    fun <T> use(free: Map<String,Long>, needs: Map<String,Long>, write: () -> T): T {
        synchronized(this) {
            needs.forEach { (key,bytes) ->
                val pool = pools[key]
                require(bytes >= 0 && bytes <= free.getValue(key) && (pool == null || bytes <= pool.capacity - pool.used)) {
                    "目标存储空间不足，或正在同时接收其他文件"
                }
            }
            needs.filterValues { it > 0L }.forEach { (key,n) -> pools.getOrPut(key) { Pool(free.getValue(key)) }.used += n }
        }
        try { return write() }
        finally { synchronized(this) {
            needs.filterValues { it > 0L }.forEach { (key,n) ->
                val p = pools.getValue(key)
                p.used -= n
                if (p.used == 0L) pools.remove(key)
            }
        } }
    }
}
