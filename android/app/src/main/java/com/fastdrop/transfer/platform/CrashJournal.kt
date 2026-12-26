package com.fastdrop.transfer.platform

import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReferenceArray

private const val LIMIT = 5
private const val KEEP_MS = 14L * 86_400_000
private const val MAX_CHARS = 24_000
private val timestamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss XXX", Locale.ROOT)
internal fun reportTime(time: Long): String = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).format(timestamp)

internal data class CrashReport(val time: Long, val pid: Int, val title: String, val content: String) {
    val key get() = "$time-$pid"
    val fileName get() = "CrossDrop-$key.txt"
}

internal data class ExitSummary(val time: Long, val pid: Int, val reason: String)

// Never add remote names, transfer content, exception messages or system trace files here.
internal enum class CrashEvent {
    START, VISIBLE, BACKGROUND, SCAN, OFFER_AUTO, OFFER_CONFIRM, VERIFY, BUSY, IDLE,
    SERVICE_REQUEST, SERVICE_PROMOTED, SERVICE_FAILED, SERVICE_STOP
}

/** In-memory only. The crash handler does not acquire any transfer or UI locks. */
internal class CrashTrail {
    private val next = AtomicLong()
    private val events = AtomicReferenceArray<Pair<Long, CrashEvent>>(16)
    fun mark(event: CrashEvent) {
        events.set((next.getAndIncrement() % events.length()).toInt(), System.currentTimeMillis() to event)
    }
    fun format(now: Long): String = (0 until events.length()).mapNotNull { events.get(it) }
        .sortedBy { it.first }.joinToString("\n") { "${it.first - now} ms  ${it.second.name}" }
}

internal class CrashJournal(
    private val dir: File,
    private val shares: File,
    private val version: String,
    private val device: String,
    private val pid: Int
) {
    val trail = CrashTrail()
    private val writing = AtomicBoolean()
    private val cleared get() = File(dir, "cleared")
    private val filePattern = Regex("([0-9]{1,16})-([0-9]{1,10})[.]txt")

    fun handler(previous: Thread.UncaughtExceptionHandler, main: Thread) =
        Thread.UncaughtExceptionHandler { thread, failure ->
            try {
                if (writing.compareAndSet(false, true)) {
                    try {
                        record(failure, if (thread === main) "main" else "worker", System.currentTimeMillis())
                    } finally {
                        writing.set(false)
                    }
                }
            } catch (_: Throwable) {
                // The system's handler must still see the original exception on IO failure or OOM.
            } finally {
                previous.uncaughtException(thread, failure)
            }
        }

    private fun record(error: Throwable, thread: String, now: Long) {
        val report = buildString {
            appendLine(error.javaClass.name.take(200))
            appendLine("CrossDrop Android $version")
            appendLine(reportTime(now))
            appendLine("$device · $thread")
            appendLine("运行事件（相对崩溃时间）")
            appendLine(trail.format(now))
            appendLine("异常堆栈（已省略异常消息）")
            var current: Throwable? = error
            var depth = 0
            while (current != null && depth < 8) {
                val cause = current
                if (depth++ != 0) append("Caused by: ")
                appendLine(cause.javaClass.name.take(200))
                // Keep symbols and original line numbers for R8 retrace. Omit arbitrary source paths.
                for (frame in cause.stackTrace.take(40)) {
                    if (length >= MAX_CHARS) break
                    append("\tat ").append(frame.className.take(220)).append('.').append(frame.methodName.take(120))
                    appendLine(if (frame.isNativeMethod) "(Native Method)" else "(SourceFile:${frame.lineNumber})")
                }
                current = cause.cause
                if (current === cause || length >= MAX_CHARS) break
            }
        }.take(MAX_CHARS)
        writeAtomic(File(dir, "$now-$pid.txt"), report)
        prune(now)
    }

    private fun writeAtomic(target: File, text: String) {
        check(dir.isDirectory || dir.mkdirs())
        val tmp = File.createTempFile("entry", ".tmp", dir)
        try {
            FileOutputStream(tmp).use { it.write(text.toByteArray()); it.fd.sync() }
            check(tmp.renameTo(target))
        } finally {
            tmp.delete()
        }
    }

    private fun files() = dir.listFiles().orEmpty().filter { filePattern.matches(it.name) }
        .sortedByDescending { it.nameWithoutExtension.substringBefore('-').toLong() }

    fun prune(now: Long = System.currentTimeMillis()) {
        files().forEachIndexed { i, f ->
            if (i >= LIMIT || f.name.substringBefore('-').toLong() < now - KEEP_MS) f.delete()
        }
        dir.listFiles()?.filter { it.extension == "tmp" && it.lastModified() < now - 86_400_000 }?.forEach { it.delete() }
        shares.listFiles()?.filter { it.lastModified() < now - 86_400_000 }?.forEach { it.delete() }
    }

    fun reports(exits: List<ExitSummary>, now: Long = System.currentTimeMillis()): List<CrashReport> {
        prune(now)
        val since = maxOf(now - KEEP_MS, if (cleared.exists()) cleared.readText().toLong() else 0L)
        val local = files().mapNotNull { f ->
            val (time, process) = f.nameWithoutExtension.split('-')
            if (f.length() !in 1L..(MAX_CHARS * 4L) || time.toLong() <= since) return@mapNotNull null
            val text = runCatching { f.readText() }.getOrNull() ?: return@mapNotNull null
            CrashReport(time.toLong(), process.toInt(), text.substringBefore('\n').substringAfterLast('.'), text)
        }
        val system = exits.filter { e ->
            e.time > since && local.none { it.pid == e.pid && kotlin.math.abs(it.time - e.time) < 30_000 }
        }.map { e ->
            val title = "系统记录 · ${e.reason}"
            CrashReport(e.time, e.pid, title, "$title\n${reportTime(e.time)}\n" +
                "CrossDrop Android · 退出时的应用版本未知\n当前设备 $device\n仅有系统退出原因，没有可用的应用堆栈。")
        }
        return (local + system).sortedByDescending { it.time }.distinctBy { it.key }.take(LIMIT)
    }

    fun clear(now: Long = System.currentTimeMillis()) {
        // System exit records belong to Android. Hide old ones after the user clears the list.
        writeAtomic(cleared, now.toString())
        val old = files().filter { it.name.substringBefore('-').toLong() <= now }
        val toDelete = old + shares.listFiles().orEmpty() + dir.listFiles().orEmpty().filter { it.extension == "tmp" }
        check(toDelete.map { it.delete() || !it.exists() }.all { it })
    }

    fun shareCopy(report: CrashReport): File {
        check(shares.isDirectory || shares.mkdirs())
        return File(shares, report.fileName).apply { writeText(report.content) }
    }
}
