package com.fastdrop.transfer.platform

import java.io.File
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CrashJournalTest {
    @get:Rule val temp = TemporaryFolder()
    private val folder get() = File(temp.root, "crashes")
    private val shares get() = File(temp.root, "exports")
    private fun newJournal(pid: Int = 100) = CrashJournal(folder, shares, "v1.2.10 (13)", "test phone", pid)

    @Test fun realUncaughtWorkerFailureDelegatesAndSurvivesRestartWithoutPayload() {
        val logs = newJournal()
        logs.trail.mark(CrashEvent.OFFER_AUTO)
        logs.trail.mark(CrashEvent.SERVICE_REQUEST)
        val sent = AtomicReference<Throwable>()
        val cause = IllegalArgumentException("content://private/file.jpg password=x")
        val original = IllegalStateException("192.168.1.2 secret-text", cause)
        val worker = Thread({ throw original }, "user-file-123")
        worker.uncaughtExceptionHandler = logs.handler({ _, error -> sent.set(error) }, Thread.currentThread())
        worker.start()
        worker.join(4000)
        assertSame(original, sent.get())
        val report = newJournal().reports(emptyList()).single()
        assertEquals("IllegalStateException", report.title)
        for (expected in listOf("v1.2.10", "test phone", "worker", "Caused by: java.lang.IllegalArgumentException",
                "OFFER_AUTO", "SERVICE_REQUEST", "CrashJournalTest.", "SourceFile:")) {
            assertTrue(expected, report.content.contains(expected))
        }
        for (secret in listOf("private", "file.jpg", "password", "192.168", "secret-text", "user-file-123"))
            assertFalse(secret, report.content.contains(secret))
        assertEquals(report.content, logs.shareCopy(report).readText())
    }

    @Test fun fullOrUnavailableStorageNeverSuppressesOriginalHandler() {
        folder.writeText("not a directory")
        val error = IllegalStateException()
        var calls = 0
        val main = Thread.currentThread()
        newJournal().handler({ thread, thrown ->
            assertSame(error, thrown)
            assertSame(main, thread)
            calls++
        }, main).uncaughtException(main, error)
        assertEquals(1, calls)
    }

    @Test fun deduplicatesSystemDeathAndClearCannotBringOldEntriesBack() {
        val main = Thread.currentThread()
        val logs = newJournal()
        logs.handler({ _, _ -> }, main).uncaughtException(main, RuntimeException())
        val report = logs.reports(emptyList()).single()
        assertTrue(report.content.contains("main"))
        val copy = logs.shareCopy(report)
        val time = report.time
        val exits = listOf(ExitSummary(time + 250, 100, "应用崩溃"), ExitSummary(time - 10, 99, "应用无响应"))
        val entries = logs.reports(exits, time + 500)
        assertEquals(2, entries.size)
        assertTrue(entries.last().title.contains("应用无响应"))
        logs.clear(time + 1000)
        assertFalse(copy.exists())
        assertTrue(newJournal().reports(exits, time + 2000).isEmpty())
        assertEquals(1, newJournal().reports(exits + ExitSummary(time + 1500, 44, "应用崩溃"), time + 2000).size)
    }

    @Test fun boundedHistoryAndTemporaryShareLifetime() {
        val now = System.currentTimeMillis()
        val logs = newJournal()
        folder.mkdirs()
        repeat(8) { File(folder, "${now - it}-10.txt").writeText("type$it") }
        val entries = logs.reports(emptyList(), now)
        assertEquals(5, entries.size)
        assertEquals("type0", entries.first().title)
        assertEquals(5, folder.listFiles()!!.size)
        val share = logs.shareCopy(entries.first())
        assertTrue(share.setLastModified(now - 90_000_000))
        logs.prune(now)
        assertFalse(share.exists())
        assertTrue(logs.reports(emptyList(), now + 15L * 86_400_000).isEmpty())
    }

    @Test fun repeatedEventsAndCyclicThrowableStayBounded() {
        val main = Thread.currentThread()
        val logs = newJournal()
        repeat(80) { logs.trail.mark(CrashEvent.BUSY) }
        assertEquals(16, logs.trail.format(System.currentTimeMillis()).lines().size)
        val first = IllegalStateException()
        val second = IllegalArgumentException(first)
        first.initCause(second)
        first.stackTrace = Array(400) { StackTraceElement("a".repeat(180),"method","/secret/file.jpg",15) }
        logs.handler({ _, _ -> }, main).uncaughtException(main, first)
        val report = logs.reports(emptyList()).single()
        assertTrue(report.content.length <= 24_000)
        assertFalse(report.content.contains("file.jpg"))
    }
}
