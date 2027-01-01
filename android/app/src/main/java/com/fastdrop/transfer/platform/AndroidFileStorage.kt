package com.fastdrop.transfer.platform

import androidx.core.net.toUri
import android.provider.DocumentsContract
import android.system.Os
import android.provider.DocumentsContract.Document
import android.os.ParcelFileDescriptor
import java.io.InputStream
import java.util.concurrent.CancellationException
import com.fastdrop.transfer.protocol.*
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import com.fastdrop.transfer.protocol.PlatformFileSink
import com.fastdrop.transfer.protocol.SavedFileHandle
import com.fastdrop.transfer.protocol.SendableFile
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.UUID

/**
 * Android 10+ (API 29+) file storage and System Share Sheet resolver.
 * Uses MediaStore cleanly with user-configurable Gallery vs Download routing.
 */
class AndroidFileStorage(
    private val context: Context,
    private val settings: () -> AppSettings = { AppSettings() }
) : PlatformFileSink {

    private val directories = SafDirectories(context)
    override fun defaultTarget() = settings().destination
    override fun askTarget() = settings().askDestination
    fun chooseFolder(tree: Uri) = directories.choose(tree)
    fun openFolder(target: ReceiveTarget) = directories.open(target)
    override fun space(target: ReceiveTarget) = if (target.custom) directories.space(target)
        else VolumeSpace(LOCAL_VOLUME,freeBytes())
    override fun route(target: ReceiveTarget, meta: FileMeta) =
        target.route(meta.folder,resolveMimeType(meta.name,meta.mimeType.cleanMime()))
    override fun createAt(target: ReceiveTarget, meta: FileMeta) =
        if (target.custom) directories.create(target,meta)
        else createMedia(meta.name,meta.mimeType.cleanMime(),meta.size,meta.folder,target.gallery)

    private val shareBudget = ShareBudget()
    private val grants = mutableMapOf<Uri,Int>()
    @Synchronized private fun retain(uri: Uri): Boolean {
        if (uri !in grants) {
            try { context.contentResolver.takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            catch (_: Exception) { return false }
        }
        grants[uri] = (grants[uri] ?: 0) + 1
        return true
    }
    @Synchronized private fun release(uri: Uri) {
        val count = grants[uri] ?: return
        if (count > 1) { grants[uri] = count-1; return }
        grants.remove(uri)
        runCatching {
            val resolver = context.contentResolver
            if (resolver.persistedUriPermissions.none { it.uri == uri && it.isWritePermission })
                resolver.releasePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
    @Synchronized fun cleanOldGrants(history: () -> List<TransferRecord>) {
        // The send queue is process-scoped. Release grants left by an interrupted process.
        val resolver = context.contentResolver
        runCatching {
            if (resolver.persistedUriPermissions.any { it.isWritePermission && DocumentsContract.isTreeUri(it.uri) }) {
                val saved = history().mapNotNull { it.savedUriString }
                directories.cleanUnused(settings().receiveTree,saved + PendingFiles(this).pendingUris())
            }
            resolver.persistedUriPermissions.filter { it.isReadPermission && !it.isWritePermission && it.uri !in grants }.forEach {
                runCatching { resolver.releasePersistableUriPermission(it.uri,Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            }
        }
    }

    override val stagingDir = File(context.noBackupFilesDir, "parts")
    override fun freeBytes(): Long = minOf(context.filesDir.availableBytes(), context.getExternalFilesDir(null)?.availableBytes() ?: Long.MAX_VALUE)
    fun cleanCache() {
        context.cacheDir.listFiles()?.filter { it.name.startsWith("share_") && System.currentTimeMillis() - it.lastModified() > PART_TTL }
            ?.forEach { it.delete() }
    }
    override fun createIncomingFile(
        fileName: String,
        mimeType: String,
        expectedSize: Long, folder: String
    ): SavedFileHandle {
        val meta = FileMeta(randomId(),fileName,expectedSize,mimeType,folder)
        return createAt(route(defaultTarget(),meta),meta)
    }
    private fun createMedia(fileName: String, mimeType: String, expectedSize: Long, folder: String,
                            toGallery: Boolean): SavedFileHandle {
        require(folder.isEmpty() || folder.split('/').all { it.safeSegment() })
        require(fileName.safeSegment() && expectedSize <= freeBytes()) { "文件名无效或空间不足" }
        val safeName = sanitizeFileName(fileName)
        val resolvedMime = resolveMimeType(safeName, mimeType)
        val resolver = context.contentResolver

        val (collection, relativePath) = when {
            folder.isNotEmpty() -> MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to
                "${Environment.DIRECTORY_DOWNLOADS}/极速互传/$folder"
            toGallery && resolvedMime.startsWith("image/") -> {
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to
                    "${Environment.DIRECTORY_PICTURES}/极速互传"
            }
            toGallery && resolvedMime.startsWith("video/") -> {
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to
                    "${Environment.DIRECTORY_MOVIES}/极速互传"
            }
            toGallery && resolvedMime.startsWith("audio/") -> {
                MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to
                    "${Environment.DIRECTORY_MUSIC}/极速互传"
            }
            else -> {
                MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to
                    "${Environment.DIRECTORY_DOWNLOADS}/极速互传"
            }
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
            put(MediaStore.MediaColumns.MIME_TYPE, resolvedMime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val uri = resolver.insert(collection, values)
            ?: throw IllegalStateException("无法创建保存文件：$safeName")
        val out = try {
            resolver.openOutputStream(uri) ?: error("无法打开写入流：$safeName")
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
        return handle(uri,out,relativePath,safeName)
    }

    private fun mediaState(raw: String, pending: Boolean, length: Long? = null): Boolean = runCatching {
        val uri = raw.toUri()
        require(uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY)
        context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.IS_PENDING, OpenableColumns.SIZE),
            null,null,null)?.use {
            it.moveToFirst() && it.getInt(0) == (if (pending) 1 else 0) &&
                (length == null || (!it.isNull(1) && it.getLong(1) == length))
        } == true
    }.getOrDefault(false)

    override fun readSaved(uri: String) = ParcelFileDescriptor.AutoCloseInputStream(
        context.contentResolver.openFileDescriptor(uri.toUri(),"r") ?: error("文件不可读取，请重新授权"))
    override fun savedLength(uri: String) =
        context.contentResolver.openFileDescriptor(uri.toUri(),"r")?.use { it.statSize.takeIf { n -> n >= 0 } }
    override fun versionOf(uri: String): String? = runCatching {
        context.contentResolver.openFileDescriptor(uri.toUri(),"r")?.use {
            val v = Os.fstat(it.fileDescriptor)
            // Only reuse a just-verified prefix on a stable, high-resolution local file.
            if (v.st_ino == 0L || v.st_ctim.tv_nsec == 0L) null else
                "${v.st_dev}:${v.st_ino}:${v.st_size}:${v.st_ctim.tv_sec}:${v.st_ctim.tv_nsec}:${v.st_mtim.tv_sec}:${v.st_mtim.tv_nsec}"
        }
    }.getOrNull()
    override fun legacyRoute(uri: String): String? {
        require(uri.toUri().authority == MediaStore.AUTHORITY)
        return context.contentResolver.query(uri.toUri(),arrayOf(MediaStore.MediaColumns.RELATIVE_PATH),null,null,null)
            ?.use {
                if (!it.moveToFirst()) return@use null
                when (it.getString(0)?.substringBefore('/')) {
                    Environment.DIRECTORY_DOWNLOADS -> ReceiveTarget().suffix
                    Environment.DIRECTORY_PICTURES -> ReceiveTarget.GALLERY.suffix
                    Environment.DIRECTORY_MOVIES -> ReceiveTarget.MOVIES.suffix
                    Environment.DIRECTORY_MUSIC -> ReceiveTarget.MUSIC.suffix
                    else -> null
                }
            }
    }
    override fun publishedExists(uri: String, length: Long) = if (directories.isTree(uri))
        directories.published(uri,length) else mediaState(uri,false,length)
    override fun discardPending(uri: String) {
        if (directories.isTree(uri)) return directories.discard(uri)
        val parsed = uri.toUri()
        require(parsed.authority == MediaStore.AUTHORITY)
        val pending = context.contentResolver.query(parsed,arrayOf(MediaStore.MediaColumns.IS_PENDING),null,null,null)
            ?.use { it.moveToFirst() && it.getInt(0) == 1 } ?: error("无法确认未完成文件状态")
        if (pending) check(context.contentResolver.delete(parsed,null,null) == 1) { "无法删除未完成的文件" }
    }
    // false means a proven missing, published or truncated file. Exceptions mean
    // "cannot tell yet" and must reach the caller before any replacement is made.
    override fun canResume(uri: String, position: Long): Boolean {
        if (directories.isTree(uri)) return directories.canResume(uri, position)
        val target = uri.toUri()
        require(target.authority == MediaStore.AUTHORITY)
        try {
            val resolver = context.contentResolver
            val pending = resolver.query(target, arrayOf(MediaStore.MediaColumns.IS_PENDING),
                null, null, null)?.use { cursor ->
                check(!cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING, false))
                if (!cursor.moveToFirst()) return false
                check(!cursor.isNull(0))
                cursor.getInt(0) == 1
            } ?: error("无法查询未完成文件")
            if (!pending) return false
            val length = resolver.openFileDescriptor(target, "r")?.use { it.statSize }
            check(length != null && length >= 0)
            return length >= position
        } catch (e: Exception) {
            throw java.io.IOException("暂时无法访问接收文件，已保留断点，请检查存储和权限后重试", e)
        }
    }

    override fun verifyPending(uri: String, position: Long, boundary: String): Boolean {
        if (directories.isTree(uri)) return directories.verify(uri, position, boundary)
        val fd = context.contentResolver.openFileDescriptor(uri.toUri(), "r")
            ?: error("无法读取接收文件，已保留断点")
        return ParcelFileDescriptor.AutoCloseInputStream(fd).use { verifyCheckpoint(it, position, boundary) }
    }

    override fun reopen(meta: FileMeta, uri: String, position: Long): SavedFileHandle? {
        if (directories.isTree(uri)) return directories.reopen(meta,uri,position)
        if (!canResume(uri,position)) return null
        val target = uri.toUri()
        val resolver = context.contentResolver
        val folder = resolver.query(target,arrayOf(MediaStore.MediaColumns.RELATIVE_PATH),null,null,null)
            ?.use { if (it.moveToFirst()) it.getString(0).trimEnd('/') else null } ?: return null
        val out = ParcelFileDescriptor.AutoCloseOutputStream(resolver.openFileDescriptor(target,"rw") ?: return null)
        return try {
            require(out.channel.size() >= position)
            out.channel.truncate(position).position(position)
            handle(target,out,folder,meta.name)
        } catch (_: Exception) { out.close(); null }
    }

    private fun handle(uri: Uri, out: OutputStream, relativePath: String, safeName: String): SavedFileHandle {
        val resolver = context.contentResolver
        return object : SavedFileHandle {
            override var displayPath: String = "$relativePath/$safeName"
            private var published = false
            override val savedUriString: String = uri.toString()
            override val outputStream: OutputStream = out

            override fun commit() {
                val doneValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                check(resolver.update(uri, doneValues, null, null) == 1) { "文件发布失败" }
                published = true
                runCatching {
                    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) displayPath = "$relativePath/${it.getString(0)}"
                    }
                }
            }

            override fun abort() {
                if (published) return
                runCatching { resolver.delete(uri, null, null) }
            }
        }
    }

    private fun column(uri: Uri, name: String) = runCatching {
        context.contentResolver.query(uri,arrayOf(name),null,null,null)?.use {
            val idx = it.getColumnIndex(name)
            if (idx >= 0 && it.moveToFirst() && !it.isNull(idx)) it.getLong(idx) else null
        }
    }.getOrNull()?.takeIf { it > 0 }

    private fun modification(uri: Uri): Long {
        if (uri.authority == MediaStore.AUTHORITY) {
            if (Build.VERSION.SDK_INT >= 30) {
                column(uri,MediaStore.MediaColumns.GENERATION_MODIFIED)?.let { return it }
            }
            return column(uri,MediaStore.MediaColumns.DATE_MODIFIED)?.times(1000L) ?: 0L
        }
        return column(uri,Document.COLUMN_LAST_MODIFIED) ?: 0L
    }
    private fun sample(uri: Uri,size: Long): String = runCatching {
        val fd = context.contentResolver.openFileDescriptor(uri,"r") ?: return ""
        ParcelFileDescriptor.AutoCloseInputStream(fd).use { sampleSource(it,size) }
    }.getOrDefault("")

    private fun openAt(uri: Uri, at: Long): InputStream {
        val stream = ParcelFileDescriptor.AutoCloseInputStream(
            context.contentResolver.openFileDescriptor(uri,"r") ?: error("无法读取源文件"))
        try { stream.channel.position(at); return stream }
        catch (_: Exception) { stream.close() }
        val fallback = context.contentResolver.openInputStream(uri) ?: error("源文件已失效")
        try {
            var left = at
            val buf = ByteArray(BUF)
            while (left > 0) {
                val n = fallback.read(buf,0,minOf(left,buf.size.toLong()).toInt())
                require(n > 0) { "源文件已变化" }
                left -= n
            }
            return fallback
        } catch (e: Exception) { fallback.close(); throw e }
    }

    fun fromHistory(record: TransferRecord): SendableFile? {
        val raw = if (record.direction == com.fastdrop.transfer.protocol.TransferDirection.SEND)
            record.sourceUri else record.savedUriString?.takeIf {
                record.status == com.fastdrop.transfer.protocol.TransferStatus.COMPLETED
            }
        val uri = raw?.toUri() ?: return null
        if (uri.scheme != "content") return null
        val file = resolve(uri, "传输记录") ?: return null
        if (file.size != record.totalBytes || !runCatching { file.openStream().use { true } }.getOrDefault(false)) {
            file.dispose()
            return null
        }
        return file
    }

    fun resolveUri(uri: Uri, sourceLabel: String = "文件") = resolve(uri,sourceLabel)

    private fun resolve(uri: Uri, sourceLabel: String, knownName: String? = null,
                        knownSize: Long = -1L, knownMime: String? = null, modified: Long? = null,
                        persistable: Boolean = sourceLabel == "相册" || sourceLabel == "文件"): SendableFile? {
        return runCatching {
            if (uri.scheme != "content" || uri.authority == context.packageName + ".fileprovider") return null
            val resolver = context.contentResolver
            var name = knownName
            var size = knownSize
            if (knownName == null) {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                    ?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                            if (nameIdx >= 0) name = cursor.getString(nameIdx)
                            if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                        }
                    }
                if (size < 0L) {
                    runCatching {
                        resolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                            if (afd.length >= 0L) size = afd.length
                        }
                    }
                }
            }

            val mime = knownMime ?: resolver.getType(uri)
                ?: resolveMimeType(name.orEmpty(), "application/octet-stream")
            val finalName = sanitizeFileName(
                name?.takeIf { it.isNotBlank() }
                    ?: guessNameFromUriAndMime(uri, mime)
            )

            if (!finalName.safeSegment()) return null
            val shared = sourceLabel == "系统分享"
            val reserved = shared && size >= 0 && shareBudget.reserve(size,freeBytes())
            val id = randomId()
            if (size < 0L || reserved) {
                val f = File(context.cacheDir, "share_$id")
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                try {
                    val limit = freeBytes() - RESERVE
                    resolver.openInputStream(uri)?.use { input ->
                        FileOutputStream(f).use { output ->
                            val b = ByteArray(128 * 1024)
                            var n = 0L
                            while (true) {
                                val read = input.read(b)
                                if (read < 0) break
                                n += read
                                require(n <= limit)
                                digest.update(b,0,read)
                                output.write(b, 0, read)
                            }
                        }
                    } ?: error("来源不可读取")
                    require(size < 0 || f.length() == size)
                } catch (e: Exception) { f.delete(); if (reserved) shareBudget.release(size); throw e }
                SendableFile(id, finalName, f.length(), mime.cleanMime(), sourceLabel,
                    sourceKey = uri.toString(), previewUri = Uri.fromFile(f).toString(), sample = digest.digest().hex(),
                    dispose = { f.delete(); if (reserved) shareBudget.release(size) },
                    openAt = { pos -> f.inputStream().apply { channel.position(pos) } }) { f.inputStream() }
            } else {
                val rev = if (size > BLOCK_SIZE) modified ?: modification(uri) else 0L
                val hint = if (size > BLOCK_SIZE && rev == 0L) sample(uri,size) else ""
                if (shared && hint.isBlank()) {
                    (resolver.openInputStream(uri) ?: error("来源已失效")).close()
                }
                val retained = persistable && retain(uri)
                SendableFile(id, finalName, size, mime.cleanMime(), sourceLabel, sourceKey = uri.toString(),
                    previewUri = uri.toString(), sample = hint, dispose = { if (retained) release(uri) },
                    revision = rev, openAt = { at -> openAt(uri,at) },
                    checkSource = {
                        when {
                            rev > 0L -> modification(uri) == rev
                            hint.isNotEmpty() -> sample(uri,size) == hint
                            else -> true
                        }
                    }) {
                    resolver.openInputStream(uri) ?: error("来源已失效，请重新选择：$finalName")
                }
            }
        }.getOrNull()
    }

    fun resolveTree(uri: Uri, progress: (Int) -> Unit = {}): Pair<List<SendableFile>, Int> {
        val resolver = context.contentResolver
        val root = DocumentsContract.getTreeDocumentId(uri)
        fun doc(id: String) = DocumentsContract.buildDocumentUriUsingTree(uri,id)
        val rootName = resolver.query(doc(root), arrayOf(Document.COLUMN_DISPLAY_NAME), null,null,null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "文件夹"
        val result = mutableListOf<SendableFile>()
        val visited = hashSetOf<String>()
        val projection = arrayOf(Document.COLUMN_DOCUMENT_ID,Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_SIZE,Document.COLUMN_MIME_TYPE,Document.COLUMN_LAST_MODIFIED)
        var skipped = 0
        fun visit(id: String, path: String, depth: Int) {
            progress(result.size)
            if (!visited.add(id) || depth > 24 || path.toByteArray().size > 1024 ||
                !path.split('/').all { it.safeSegment() }) { skipped++; return }
            val folders = mutableListOf<Pair<String,String>>()
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(uri,id)
            try {
                resolver.query(children,projection,null,null,null)?.use { c ->
                    val cols = projection.map { c.getColumnIndex(it) }
                    while (c.moveToNext()) {
                        if (result.size >= MAX_FILES) { skipped++; break }
                        if (result.size % 16 == 0) progress(result.size)
                        val child = c.getString(cols[0]) ?: continue
                        val name = c.getString(cols[1]) ?: continue
                        val mime = c.getString(cols[3])
                        fun value(i: Int, default: Long) = if (cols[i] < 0 || c.isNull(cols[i])) default else c.getLong(cols[i])
                        if (mime == Document.MIME_TYPE_DIR) folders += child to sanitizeFileName(name)
                        else {
                            val f = resolve(doc(child),"文件夹",name,value(2,-1),mime,value(4,0))
                            if (f == null) skipped++ else result += f.copy(folder = path)
                        }
                    }
                } ?: skipped++
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { skipped++ }
            for ((child,name) in folders) {
                if (result.size >= MAX_FILES) { skipped++; break }
                visit(child,"$path/$name",depth+1)
            }
        }
        try { visit(root,sanitizeFileName(rootName),0); progress(result.size) }
        catch (e: Exception) { result.forEach { it.dispose() }; throw e }
        return result to skipped
    }

    /**
     * Parses ACTION_SEND / ACTION_SEND_MULTIPLE stream URIs from the Android System Share Sheet.
     */
    fun extractSharedFiles(intent: Intent?): List<SendableFile> {
        if (intent == null) return emptyList()
        val action = intent.action ?: return emptyList()
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return emptyList()

        val uris = linkedSetOf<Uri>()
        if (action == Intent.ACTION_SEND) {
            @Suppress("DEPRECATION")
            val stream = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            if (stream != null) uris.add(stream)
        } else if (action == Intent.ACTION_SEND_MULTIPLE) {
            @Suppress("DEPRECATION")
            val streams = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            }
            streams?.let { uris.addAll(it) }
        }

        val clipData = intent.clipData
        if (clipData != null) {
            for (i in 0 until clipData.itemCount) {
                clipData.getItemAt(i).uri?.let { uris.add(it) }
            }
        }

        val offered = intent.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0
        return uris.take(MAX_FILES).mapNotNull { resolve(it,"系统分享",persistable = offered) }
    }

    /**
     * Extracts plain shared text/URL from ACTION_SEND when no file stream is attached.
     */
    fun extractSharedText(intent: Intent?): String? {
        if (intent == null || intent.action != Intent.ACTION_SEND) return null
        return intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun openReceivedFile(uriString: String?, mimeType: String): Boolean {
        if (uriString.isNullOrBlank()) return false
        return runCatching {
            val uri = uriString.toUri()
            val resolvedMime = mimeType.ifBlank { "application/octet-stream" }
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, context.contentResolver.getType(uri) ?: resolvedMime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(viewIntent)
            true
        }.getOrDefault(false)
    }

    fun openUrl(url: String): Boolean {
        return runCatching {
            val viewIntent = Intent(Intent.ACTION_VIEW, url.toUri()).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(viewIntent)
            true
        }.getOrDefault(false)
    }

    private fun guessNameFromUriAndMime(uri: Uri, mime: String): String {
        val seg = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
        return when {
            seg != null && seg.contains('.') -> seg
            seg != null && !ext.isNullOrBlank() -> "$seg.$ext"
            !ext.isNullOrBlank() -> "file_${System.currentTimeMillis()}.$ext"
            else -> "file_${System.currentTimeMillis()}.bin"
        }
    }

    private fun resolveMimeType(fileName: String, fallback: String): String {
        if (fileName.endsWith(".apk", ignoreCase = true)) {
            return "application/vnd.android.package-archive"
        }
        if (fallback.isNotBlank() && fallback != "application/octet-stream" && fallback != "*/*") {
            return fallback
        }
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    private fun sanitizeFileName(raw: String): String {
        return raw.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifBlank { "file_${System.currentTimeMillis()}" }
    }
}

// Use immediately available space for the actual volume. Reclaimable cache is
// not guaranteed to be available to a concurrent stream or a document provider.
internal fun File.availableBytes(): Long = android.os.StatFs(absolutePath).availableBytes
