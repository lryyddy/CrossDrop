package com.fastdrop.transfer.platform

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import com.fastdrop.transfer.protocol.SendableFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.util.UUID

data class InstalledAppItem(
    val packageName: String,
    val appName: String,
    val versionName: String,
    val apkPath: String,
    val apkSize: Long,
    val isSystemApp: Boolean,
    val isSplitApk: Boolean,
    val splits: List<String>,
    val splitCount: Int
) {
    fun toSendableFile(): SendableFile {
        val safeName = appName.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { packageName }
        val safeVer = versionName.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        val fileName = if (safeVer.isNotBlank()) "${safeName}_v${safeVer}.apk" else "${safeName}.apk"
        val file = File(apkPath)
        return SendableFile(
            id = UUID.randomUUID().toString(),
            name = fileName,
            size = file.length(),
            mimeType = "application/vnd.android.package-archive",
            sourceLabel = "已安装应用", revision = file.lastModified(),
            openAt = { pos -> file.inputStream().apply { channel.position(pos) } },
            sourceKey = packageName + ":" + versionName,
            warningNote = if (isSplitApk) "拆分包应用（含 $splitCount 个子包）：仅传主 APK 可能无法在对方手机安装" else null,
            openStream = { file.inputStream() }
        )
    }
}

class InstalledAppsProvider(private val context: Context) {

    suspend fun export(items: List<InstalledAppItem>, baseOnly: Boolean) = withContext(Dispatchers.IO) {
        val result = mutableListOf<SendableFile>()
        try {
            for (item in items) {
                val base = item.toSendableFile()
                if (baseOnly || !item.isSplitApk) { result += base; continue }
                val file = File(context.cacheDir,"share_${base.id}")
                try {
                    check(item.apkSize < context.cacheDir.availableBytes() - com.fastdrop.transfer.protocol.RESERVE) { "空间不足，无法打包拆分应用" }
                    com.fastdrop.transfer.protocol.ApkArchive.write((listOf(item.apkPath) + item.splits).map { File(it) },file)
                    result += base.copy(name = base.name + "s",size = file.length(),mimeType = "application/octet-stream",
                        warningNote = "含 ${item.splitCount} 个子包，请在接收记录中安装",
                        sourceKey = base.sourceKey + ":splits",revision = file.lastModified(),dispose = { file.delete() },
                        openAt = { pos -> file.inputStream().apply { channel.position(pos) } },openStream = { file.inputStream() })
                } catch (e: Exception) { file.delete(); throw e }
            }
            result.toList()
        } catch (e: Exception) { result.forEach { it.dispose() }; throw e }
    }
    suspend fun loadInstalledApps(includeSystemApps: Boolean = false): List<InstalledAppItem> =
        withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val packages = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledPackages(0)
            }

            packages.mapNotNull { pkg ->
                ensureActive()
                val appInfo = pkg.applicationInfo ?: return@mapNotNull null
                val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                if (!includeSystemApps && isSystem) return@mapNotNull null
                val sourceDir = appInfo.sourceDir ?: return@mapNotNull null
                val apkFile = File(sourceDir)
                if (!apkFile.exists() || !apkFile.canRead()) return@mapNotNull null

                val label = runCatching { pm.getApplicationLabel(appInfo).toString() }
                    .getOrDefault(pkg.packageName)
                val splitCount = appInfo.splitSourceDirs?.size ?: 0

                InstalledAppItem(
                    packageName = pkg.packageName,
                    appName = label,
                    versionName = pkg.versionName.orEmpty(),
                    apkPath = sourceDir,
                    apkSize = apkFile.length() + appInfo.splitSourceDirs.orEmpty().sumOf { File(it).length() },
                    splits = appInfo.splitSourceDirs.orEmpty().toList(),
                    isSystemApp = isSystem,
                    isSplitApk = splitCount > 0,
                    splitCount = splitCount
                )
            }.sortedBy { it.appName.lowercase() }
        }

    private val iconDispatcher = Dispatchers.IO.limitedParallelism(3)

    suspend fun loadIcon(packageName: String): Bitmap? = withContext(iconDispatcher) {
        try {
            drawableToBitmap(context.packageManager.getApplicationIcon(packageName), 96)
        } catch (_: Exception) { null }
    }

    private fun drawableToBitmap(drawable: Drawable, sizePx: Int): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            return drawable.bitmap.scale(sizePx, sizePx, true)
        }
        val bitmap = createBitmap(sizePx, sizePx)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        return bitmap
    }
}
