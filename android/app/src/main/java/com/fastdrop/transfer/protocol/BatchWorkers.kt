package com.fastdrop.transfer.protocol

import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicInteger

internal fun parallelEligible(files: List<FileMeta>): Boolean =
    files.size >= 8 && files.all { it.source.isNotEmpty() && it.size <= 8L * 1024 * 1024 } &&
        files.map { it.path.lowercase() }.distinct().size == files.size

/** One connection per worker. The first worker drains the uncancelled queue, including
 * when a hot device or a slow destination causes the second worker to retire. */
internal suspend fun transferBatch(files: List<FileMeta>, control: Work, negotiated: Boolean,
                                   allowParallel: () -> Boolean,
                                   transfer: (FileMeta,BatchConnection?) -> Unit) = coroutineScope {
    if (!negotiated || !parallelEligible(files) || !allowParallel()) {
        for (file in files) {
            if (control.cancelled) break
            transfer(file,control.session)
        }
        return@coroutineScope
    }
    val cursor = AtomicInteger()
    fun drain(connection: BatchConnection?, extra: Boolean) {
        while (!control.cancelled) {
            val index = cursor.getAndIncrement()
            if (index >= files.size || control.cancelled) return
            val start = System.nanoTime()
            transfer(files[index],connection)
            if (extra && (System.nanoTime() - start > 2_000_000_000L ||
                    (index % 4 == 0 && !allowParallel()))) return
        }
    }
    val second = launch(Dispatchers.IO) { BatchConnection().use { drain(it,true) } }
    drain(control.session,false)
    second.join()
}
