package com.fastdrop.transfer.protocol

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal fun confirmedFiles(queue: List<SendableFile>, ids: List<String>): List<SendableFile>? {
    if (ids.isEmpty() || ids.size > queue.size || ids.distinct().size != ids.size) return null
    val byId = queue.associateBy { it.id }
    return ids.map { byId[it] ?: return null }
}

data class VerificationProgress(val done: Long, val total: Long, val seconds: Long?)

/** Observe already verified bytes; never opens or hashes the file itself. */
internal class VerificationTracker(private val clock: () -> Long = System::nanoTime) {
    private val jobs = linkedMapOf<String, VerificationProgress>()
    private val current = MutableStateFlow<VerificationProgress?>(null)
    val progress = current.asStateFlow()

    @Synchronized private fun publish(key: String, state: VerificationProgress?) {
        if (state == null) jobs.remove(key) else jobs[key] = state
        current.value = jobs.values.firstOrNull()
    }

    fun <T> track(key: String, total: Long, run: ((Long) -> Unit) -> T): T {
        val start = clock()
        var last = start
        try {
            return run { n ->
                val now = clock()
                // Skip the indicator entirely on fast checks, then limit UI updates to 3 Hz.
                if (now - last >= 350_000_000L && n > 0L && n < total) {
                    val seconds = (now - start) / 1e9 * (total - n) / n
                    publish(key, VerificationProgress(n, total,
                        if (now - start >= 1_000_000_000L) kotlin.math.ceil(seconds).toLong() else null))
                    last = now
                }
            }
        } finally {
            if (last != start) publish(key, null)
        }
    }
}

/** Recalculate membership on structural changes only. Ordinary progress uses deltas. */
data class TransferSummary(
    val live: Set<String>, val active: Int, val total: Long, val done: Long, val speed: Long,
    val canPause: Boolean, val canResume: Boolean, val canRetry: Boolean
) {
    fun progress(old: TransferRecord, next: TransferRecord) = copy(
        done = done - old.transferredBytes + next.transferredBytes,
        speed = speed - old.speedBytesPerSec + next.speedBytesPerSec
    )

    companion object {
        fun from(rows: List<TransferRecord>): TransferSummary {
            val live = hashSetOf<String>()
            var active = 0
            var speed = 0L
            var pause = false
            var resume = false
            var retry = false
            for (row in rows) {
                if (row.active) {
                    live.add(row.sessionId)
                    active++
                    speed += row.speedBytesPerSec
                    pause = pause || row.canPause
                } else if (row.canRetry && !row.retrying) {
                    resume = resume || row.status == TransferStatus.PAUSED
                    retry = retry || row.status == TransferStatus.FAILED
                }
            }
            var total = 0L
            var done = 0L
            if (live.isNotEmpty()) for (row in rows) {
                if (row.sessionId !in live || row.status == TransferStatus.SKIPPED) continue
                total += row.totalBytes.coerceAtLeast(0L)
                done += row.transferredBytes.coerceAtLeast(0L)
            }
            return TransferSummary(live, active, total, done, speed, pause, resume, retry)
        }
    }
}
