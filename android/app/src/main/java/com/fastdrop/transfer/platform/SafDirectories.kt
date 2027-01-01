package com.fastdrop.transfer.platform

import androidx.core.net.toUri
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract as DC
import android.provider.DocumentsContract.Document
import android.system.Os
import android.system.OsConstants
import com.fastdrop.transfer.protocol.*
import java.io.File
import java.io.IOException
import java.io.FileNotFoundException

private const val EXTERNAL = "com.android.externalstorage.documents"
private const val GRANTS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
private const val RESELECT = "接收目录不可用，请重新选择并授权"
private const val UNSUPPORTED = "目录不支持直接续写或重命名，请改选本地文件夹"

internal class SafDirectories(private val context: Context) {
    private val resolver = context.contentResolver
    private val trees = object : LinkedHashMap<String,Documents>(8,0.75f,true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String,Documents>?) = size > 12
    }
    private fun treeFor(doc: Uri) = DC.buildTreeDocumentUri(requireNotNull(doc.authority),DC.getTreeDocumentId(doc))
    private fun hasGrant(tree: Uri) = resolver.persistedUriPermissions.any {
        it.uri == tree && it.isReadPermission && it.isWritePermission
    }
    @Synchronized private fun access(uri: Uri) = trees.getOrPut(uri.toString()) { Documents(uri) }

    fun choose(tree: Uri): ReceiveTarget {
        require(tree.scheme == "content" && DC.isTreeUri(tree) && treeFor(tree) == tree) { RESELECT }
        val known = hasGrant(tree)
        val hadRead = resolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission }
        try {
            resolver.takePersistableUriPermission(tree,GRANTS)
            require(hasGrant(tree)) { RESELECT }
            val docs = Documents(tree)
            docs.validate()
            val available = docs.probe()
            require(available.usable > 0) { "目标存储空间不足，请更换目录" }
            synchronized(this) { trees[tree.toString()] = docs }
            return ReceiveTarget(tree.toString(),docs.label)
        } catch (e: Exception) {
            if (!known) runCatching { resolver.releasePersistableUriPermission(tree,if (hadRead) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else GRANTS) }
            throw friendly(e)
        }
    }

    private fun friendly(e: Exception): Exception = when (e) {
        is IllegalStateException, is IllegalArgumentException -> if (e.message?.any { it.code > 127 } == true) e else IOException(RESELECT,e)
        is android.system.ErrnoException -> IOException(UNSUPPORTED,e)
        else -> IOException(RESELECT,e)
    }

    fun space(target: ReceiveTarget) = try { access(target.tree.toUri()).space() }
        catch (e: Exception) { throw friendly(e) }

    fun create(target: ReceiveTarget, meta: FileMeta): SavedFileHandle = try {
        access(target.tree.toUri()).writer.open(meta)
    } catch (e: Exception) { throw friendly(e) }

    // Run at process start only. Keep default, pending and recent history trees
    // available for reopening. Reclaim unused one-off grants after the resume TTL.
    fun cleanUnused(default: String, documents: List<String>) {
        val keep = documents.filter { isTree(it) }.mapTo(hashSetOf()) { treeFor(it.toUri()).toString() }
        keep.add(default)
        resolver.persistedUriPermissions.filter {
            it.isWritePermission && DC.isTreeUri(it.uri) && it.uri.toString() !in keep &&
                System.currentTimeMillis()-it.persistedTime > PART_TTL
        }.forEach { runCatching { resolver.releasePersistableUriPermission(it.uri,GRANTS) } }
    }

    fun isTree(uri: String) = DC.isTreeUri(uri.toUri())
    private fun docs(uri: String) = access(treeFor(uri.toUri()))
    fun published(uri: String,length: Long): Boolean = runCatching {
        val d = docs(uri)
        !d.temporary(uri) && d.size(uri) == length
    }.getOrDefault(false)
    fun canResume(uri: String,position: Long): Boolean = try {
        val d = docs(uri)
        d.temporary(uri) && d.size(uri).also { require(it >= 0) { RESELECT } } >= position
    } catch (_: FileNotFoundException) {
        // A removed card or revoked grant can look like a missing child.
        docs(uri).validate()
        false
    } catch (e: Exception) { throw friendly(e) }
    fun verify(uri: String,position: Long,boundary: String): Boolean = try {
        val fd = resolver.openFileDescriptor(uri.toUri(),"r") ?: error(RESELECT)
        ParcelFileDescriptor.AutoCloseInputStream(fd).use { verifyCheckpoint(it,position,boundary) }
    } catch (e: Exception) { throw friendly(e) }
    fun reopen(meta: FileMeta,uri: String,position: Long): SavedFileHandle = try {
        require(canResume(uri,position)) { RESELECT }
        docs(uri).writer.open(meta,uri,position)
    } catch (e: Exception) { throw friendly(e) }
    fun discard(uri: String) {
        val d = docs(uri)
        // A provider can keep the same document ID after publication.
        try { if (d.temporary(uri)) d.delete(uri) }
        catch (_: FileNotFoundException) { d.validate() }
    }

    fun open(target: ReceiveTarget): Boolean {
        val uri = if (target.custom) access(target.tree.toUri()).root.toUri() else
            DC.buildDocumentUri(EXTERNAL,"primary:${Environment.DIRECTORY_DOWNLOADS}/极速互传")
        return runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri,Document.MIME_TYPE_DIR)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (target.custom) addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
            true
        }.getOrElse {
            if (target.custom) runCatching {
                context.startActivity(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(DC.EXTRA_INITIAL_URI,uri)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
                true
            }.getOrDefault(false) else runCatching {
                context.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            }.getOrDefault(false)
        }
    }

    private inner class Documents(private val tree: Uri) : TreeBackend {
        private val id = DC.getTreeDocumentId(tree)
        private fun child(id: String) = DC.buildDocumentUriUsingTree(tree,id).toString()
        override val root = child(id)
        val label by lazy {
            if (tree.authority == EXTERNAL) {
                val volume = if (id.startsWith("primary:")) "内部存储" else id.substringBefore(':')
                "$volume/${id.substringAfter(':')}".trimEnd('/')
            } else name(root)
        }
        val writer by lazy { TreeWriter(this,label) }
        @Volatile private var tryHidden = true
        private val localVolume: File? by lazy {
            if (tree.authority != EXTERNAL) null
            else if (id.startsWith("primary:")) context.getExternalFilesDir(null)
            else context.getExternalFilesDirs(null).filterNotNull().firstOrNull { dir ->
                context.getSystemService(android.os.storage.StorageManager::class.java)
                    .getStorageVolume(dir)?.uuid.equals(id.substringBefore(':'),ignoreCase = true)
            }
        }
        private val volume = if (tree.authority == EXTERNAL && id.startsWith("primary:")) LOCAL_VOLUME
            else tree.authority + ":" + id.substringBefore(':')
        private var checkedAt = 0L
        private var lastSpace: VolumeSpace? = null

        fun validate() {
            require(hasGrant(tree)) { RESELECT }
            resolver.query(root.toUri(),arrayOf(Document.COLUMN_MIME_TYPE,Document.COLUMN_FLAGS),
                null,null,null)?.use {
                require(it.moveToFirst() && it.getString(0) == Document.MIME_TYPE_DIR &&
                    it.getInt(1) and Document.FLAG_DIR_SUPPORTS_CREATE != 0) { RESELECT }
            } ?: error(RESELECT)
        }
        @Synchronized fun space(): VolumeSpace {
            val now = System.nanoTime()
            if (now - checkedAt < (if (localVolume == null) 30_000_000_000L else 1_000_000_000L)) lastSpace?.let { return it }
            validate()
            val free = localVolume?.let { remaining(Os.statvfs(it.absolutePath)) }
            return (if (free != null) VolumeSpace(volume,free) else measureFree()).also {
                lastSpace = it
                checkedAt = now
            }
        }
        private fun remaining(v: android.system.StructStatVfs): Long {
            val block = v.f_frsize.takeIf { it > 0 } ?: v.f_bsize
            return v.f_bavail.coerceAtLeast(0L) * block
        }
        private fun available(fd: java.io.FileDescriptor) = remaining(Os.fstatvfs(fd))
        // Non-standard providers may not expose a storage volume. Check
        // capacity on one short-lived descriptor, not a full seek/rename probe.
        private fun measureFree(): VolumeSpace {
            val temp = create(root,"fd-${randomId()}.part")
            try {
                val fd = resolver.openFileDescriptor(temp.toUri(),"rw") ?: error(UNSUPPORTED)
                return fd.use { VolumeSpace(volume,available(it.fileDescriptor)) }
            } finally { delete(temp) }
        }
        fun probe(): VolumeSpace {
            var temp = create(root,"fd-${randomId()}.part")
            try {
                require(temporary(temp)) { UNSUPPORTED }
                val free = output(temp,0,2).use { out ->
                    out.write(byteArrayOf(3,7))
                    out.flush()
                    available(out.fd)
                }
                output(temp,1,1).use { it.write(11) }
                val read = resolver.openFileDescriptor(temp.toUri(),"r") ?: error(UNSUPPORTED)
                ParcelFileDescriptor.AutoCloseInputStream(read).use {
                    it.channel.position(1)
                    require(it.read() == 11 && it.channel.size() == 2L) { UNSUPPORTED }
                }
                temp = rename(temp,"fd-${randomId()}.part")
                return VolumeSpace(volume,free).also { lastSpace = it; checkedAt = System.nanoTime() }
            } finally { delete(temp) }
        }

        override fun scan(parent: String, visit: (TreeNode) -> Unit) {
            val address = DC.buildChildDocumentsUriUsingTree(tree,DC.getDocumentId(parent.toUri()))
            val projection = arrayOf(Document.COLUMN_DOCUMENT_ID,Document.COLUMN_DISPLAY_NAME,Document.COLUMN_MIME_TYPE)
            return resolver.query(address,projection,null,null,null)?.use { cursor ->
                check(!cursor.extras.getBoolean(DC.EXTRA_LOADING,false)) { "目录加载中，请稍后重试" }
                while (cursor.moveToNext()) {
                    val name = cursor.getString(1) ?: continue
                    val dir = cursor.getString(2) == Document.MIME_TYPE_DIR
                    visit(TreeNode(if (dir) child(cursor.getString(0)) else "",name,dir))
                }
            } ?: error(RESELECT)
        }
        override fun name(uri: String) = resolver.query(uri.toUri(),arrayOf(Document.COLUMN_DISPLAY_NAME),
            null,null,null)?.use {
                check(!it.extras.getBoolean(DC.EXTRA_LOADING, false) && it.extras.getString(DC.EXTRA_ERROR) == null)
                if (it.moveToFirst()) it.getString(0) else throw FileNotFoundException()
            } ?: error(RESELECT)
        fun temporary(uri: String) = tempPattern.matches(name(uri))
        override fun mkdir(parent: String,name: String) =
            DC.createDocument(resolver,parent.toUri(),Document.MIME_TYPE_DIR,name)?.toString() ?: error(RESELECT)
        override fun create(parent: String,name: String): String {
            if (tryHidden) {
                val uri = runCatching { DC.createDocument(resolver,parent.toUri(),MIME,".$name") }.getOrNull()
                if (uri != null) {
                    if (runCatching { temporary(uri.toString()) }.getOrDefault(false)) return uri.toString()
                    delete(uri.toString())
                }
                tryHidden = false
            }
            val uri = DC.createDocument(resolver,parent.toUri(),MIME,name)?.toString() ?: error(RESELECT)
            if (!runCatching { temporary(uri) }.getOrDefault(false)) {
                delete(uri)
                error(UNSUPPORTED)
            }
            return uri
        }
        override fun size(uri: String) = resolver.openFileDescriptor(uri.toUri(),"r")?.use { it.statSize }
            ?: error(RESELECT)
        override fun output(uri: String,position: Long,remaining: Long): ParcelFileDescriptor.AutoCloseOutputStream {
            val fd = resolver.openFileDescriptor(uri.toUri(),"rw") ?: error(UNSUPPORTED)
            val out = object : ParcelFileDescriptor.AutoCloseOutputStream(fd) {
                override fun write(buffer: ByteArray, offset: Int, count: Int) {
                    try { super.write(buffer,offset,count) }
                    catch (e: IOException) {
                        when ((e.cause as? android.system.ErrnoException)?.errno) {
                            OsConstants.EFBIG -> throw IOException("文件超出存储设备的单文件限制，请改选内部存储或其他磁盘",e)
                            OsConstants.ENOSPC -> throw IOException("目标存储空间不足，请更换目录或释放空间",e)
                            else -> throw e
                        }
                    }
                }
            }
            try {
                require(out.channel.size() >= position) { "断点文件已变化" }
                val current = available(out.fd)
                synchronized(this) { lastSpace = VolumeSpace(volume,current) }
                require(remaining <= current - RESERVE) { "目标存储空间不足" }
                out.channel.truncate(position).position(position)
                return out
            } catch (e: Exception) {
                out.close()
                throw e
            }
        }
        override fun rename(uri: String,name: String) =
            DC.renameDocument(resolver,uri.toUri(),name)?.toString() ?: error("重命名失败，请检查接收目录")
        override fun delete(uri: String) {
            check(DC.deleteDocument(resolver,uri.toUri())) { "无法清理临时文件" }
        }
    }
}
