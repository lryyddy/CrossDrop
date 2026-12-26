package com.fastdrop.transfer.platform

import android.app.PendingIntent
import android.content.*
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import androidx.core.net.toUri
import android.os.Build
import android.provider.Settings
import com.fastdrop.transfer.FastDropApp
import com.fastdrop.transfer.protocol.*
import java.io.File
import java.util.zip.ZipFile

// Only called from an explicit tap on a completed .apks record. Android's installer
// validates every split's package, version and signer together at atomic commit.
@Suppress("DEPRECATION")
fun installArchive(app: FastDropApp, source: String, bytes: Long): String {
    val pm = app.packageManager
    val installer = pm.packageInstaller
    var pending: Int? = null
    return try {
        if (!pm.canRequestPackageInstalls()) {
            app.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,"package:${app.packageName}".toUri())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return "如需安装，请允许此来源后返回，再点安装应用"
        }
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
        val id = installer.createSession(params)
        pending = id
        installer.openSession(id).use { session ->
            val abis = mutableSetOf<String>()
            val uri = source.toUri()
            require(uri.scheme == "content")
            val input = app.contentResolver.openInputStream(uri) ?: error("文件不可用")
            input.use {
                val tmp = File(app.cacheDir,"share_${randomId()}.apk")
                val cap = minOf(bytes,app.cacheDir.availableBytes() - RESERVE)
                ApkArchive.read(it,tmp,cap) { name, apk ->
                    ZipFile(apk).use { zip ->
                        require(zip.getEntry("AndroidManifest.xml") != null) { "子包格式不正确" }
                        zip.entries().asSequence().map { entry -> entry.name }
                            .filter { path -> path.startsWith("lib/") && path.endsWith(".so") }
                            .forEach { path -> abis.add(path.substringAfter('/').substringBefore('/')) }
                    }
                    if (name == "base.apk") {
                        // Metadata is advisory. The system installer checks signatures of the whole set.
                        val base = runCatching { pm.getPackageArchiveInfo(apk.path,0) }.getOrNull()
                        require((base?.applicationInfo?.minSdkVersion ?: 1) <= Build.VERSION.SDK_INT) { "此应用需要更高版本的 Android" }
                    }
                    session.openWrite(name,0,apk.length()).use { output ->
                        apk.inputStream().use { data -> data.copyTo(output,BUF) }
                        session.fsync(output)
                    }
                }
            }
            require(abis.isEmpty() || Build.SUPPORTED_ABIS.any { it in abis }) { "安装包与本机 CPU 架构不兼容" }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val result = PendingIntent.getBroadcast(app,id,Intent(app,InstallResult::class.java),flags)
            session.commit(result.intentSender)
        }
        pending = null
        "已提交系统安装器，请核对应用来源并确认"
    } catch (e: Exception) {
        pending?.let { runCatching { installer.abandonSession(it) } }
        if (e is IllegalArgumentException && e.message?.any { it.code > 127 } == true) e.message!!
        else "无法提交安装，检查文件、剩余空间和安装授权"
    }
}

class InstallResult : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as FastDropApp
        if (!app.initialized) return
        val message = when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS,PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val action = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                runCatching { context.startActivity(requireNotNull(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    .fold({ "请在系统安装界面确认" },{ "无法打开系统安装界面，请回到前台重试" })
            }
            PackageInstaller.STATUS_SUCCESS -> "安装成功"
            PackageInstaller.STATUS_FAILURE_ABORTED -> "已取消安装"
            PackageInstaller.STATUS_FAILURE_INVALID -> "系统校验未通过，请检查主包、子包和签名是否完整一致"
            PackageInstaller.STATUS_FAILURE_STORAGE -> "安装空间不足"
            PackageInstaller.STATUS_FAILURE_CONFLICT -> "与已安装版本或签名冲突"
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "安装包与当前设备不兼容"
            else -> "系统拒绝安装，请检查子包是否完整、包名、版本和签名是否一致"
        }
        app.engine.setBanner(message)
    }
}
