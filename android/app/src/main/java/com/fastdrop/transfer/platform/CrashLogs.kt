package com.fastdrop.transfer.platform

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Looper
import android.os.Process
import androidx.core.content.FileProvider
import com.fastdrop.transfer.BuildConfig
import com.fastdrop.transfer.MainActivity
import java.io.File

class CrashFileProvider : FileProvider()

internal class CrashLogs(private val context: Context) {
    private val journal = CrashJournal(
        File(context.noBackupFilesDir, "crashes"), File(context.cacheDir, "crash-exports"),
        "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
        "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
        Process.myPid()
    )

    fun install() {
        mark(CrashEvent.START)
        val previous = Thread.getDefaultUncaughtExceptionHandler() ?: return
        Thread.setDefaultUncaughtExceptionHandler(journal.handler(previous, Looper.getMainLooper().thread))
    }

    fun mark(event: CrashEvent) = journal.trail.mark(event)
    fun clean() = journal.prune()
    fun clear() = journal.clear()

    fun list(): List<CrashReport> {
        val exits = if (Build.VERSION.SDK_INT < 30) emptyList() else runCatching {
            context.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(context.packageName, 0, 12).mapNotNull { info ->
                    if (info.processName != context.packageName) return@mapNotNull null
                    val label = when (info.reason) {
                        ApplicationExitInfo.REASON_CRASH -> "应用崩溃"
                        ApplicationExitInfo.REASON_CRASH_NATIVE -> "原生代码崩溃"
                        ApplicationExitInfo.REASON_ANR -> "应用无响应"
                        ApplicationExitInfo.REASON_LOW_MEMORY -> "系统内存不足"
                        else -> return@mapNotNull null
                    }
                    ExitSummary(info.timestamp, info.pid, label)
                }
        }.getOrDefault(emptyList())
        return journal.reports(exits)
    }

    fun share(report: CrashReport): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.crashlogs", journal.shareCopy(report))
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri("CrossDrop", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, "分享崩溃日志").apply {
            putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(context, MainActivity::class.java)))
        }
    }
}
