package com.fastdrop.transfer.protocol

import java.io.OutputStream
import java.util.Locale

/** Operations are confined to a single user-authorized document tree. */
internal interface TreeBackend {
    val root: String
    fun scan(parent: String, visit: (TreeNode) -> Unit)
    fun mkdir(parent: String, name: String): String
    fun create(parent: String, name: String): String
    fun output(uri: String, position: Long, remaining: Long): OutputStream
    fun size(uri: String): Long
    fun rename(uri: String, name: String): String
    fun delete(uri: String)
    fun name(uri: String): String
}

internal data class TreeNode(val uri: String, val name: String, val directory: Boolean)

internal val tempPattern = Regex("[.]?fd-[0-9a-f]{32}[.]part(?:[.][a-zA-Z0-9_-]{1,16})?")
internal fun safeLocalName(raw: String): String {
    val name = raw.replace(Regex("[\\\\/:*?\"<>|]"),"_").trim().trimEnd('.')
    require(name.safeSegment()) { "文件名或目录名无效" }
    return name
}

internal fun uniqueName(original: String, taken: Set<String>): String {
    if (original.lowercase(Locale.ROOT) !in taken) return original
    val dot = original.lastIndexOf('.')
    val ext = if (dot > 0 && original.length-dot < 32) original.substring(dot) else ""
    val base = original.removeSuffix(ext)
    var n = 1
    while (true) {
        val tail = " (${n++})$ext"
        var prefix = base
        while ((prefix+tail).toByteArray().size > 240)
            prefix = prefix.substring(0,prefix.offsetByCodePoints(prefix.length,-1))
        val name = prefix+tail
        if (name.lowercase(Locale.ROOT) !in taken) return name
    }
}

internal class TreeWriter(private val docs: TreeBackend, private val label: String) {
    // A cursor can contain hundreds of thousands of documents. Bound both
    // retained names and folders. The overflow bitmap only rules out misses.
    private inner class Index(val dir: String) {
        val folders = mutableMapOf<String,String>()
        val names = hashSetOf<String>()
        var overflow: java.util.BitSet? = null
        val loaded = System.nanoTime()
        fun add(node: TreeNode) {
            val key = node.name.lowercase(Locale.ROOT)
            if (names.size < 2048) {
                names.add(key)
                if (node.directory) folders[node.name] = node.uri
            } else {
                val bits = overflow ?: java.util.BitSet(1 shl 20).also { overflow = it }
                bits.set(key.hashCode() and 0xfffff)
            }
        }
        fun exists(key: String): Boolean {
            if (key in names) return true
            if (overflow?.get(key.hashCode() and 0xfffff) != true) return false
            var found = false
            docs.scan(dir) {
                if (it.name.lowercase(Locale.ROOT) == key) {
                    found = true
                    if (it.directory && folders.size < 4096) folders[it.name] = it.uri
                }
            }
            return found
        }
        fun folder(name: String): String? {
            folders[name]?.let { return it }
            if (!exists(name.lowercase(Locale.ROOT))) return null
            folders[name]?.let { return it }
            var actual: String? = null
            docs.scan(dir) { if (it.name == name && it.directory) actual = it.uri }
            return requireNotNull(actual) { "目录存在同名文件或大小写冲突" }
        }
        fun fresh(name: String) = uniqueName(name,object : Set<String> by names {
            override fun contains(element: String) = exists(element)
        })
    }
    private val index = object : LinkedHashMap<String,Index>(16,0.75f,true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String,Index>?) = size > 12
    }
    private fun listing(parent: String): Index {
        index[parent]?.let { if (System.nanoTime()-it.loaded < 10_000_000_000L) return it }
        return Index(parent).also { docs.scan(parent,it::add); index[parent] = it }
    }

    @Synchronized private fun parent(folder: String, create: Boolean): String {
        var dir = docs.root
        if (folder.isNotEmpty()) for (segment in folder.split('/')) {
            require(segment.safeSegment())
            val name = safeLocalName(segment)
            val children = listing(dir)
            dir = children.folder(name) ?: run {
                require(create) { "目录不存在或有同名文件，请检查保存位置" }
                val sub = docs.mkdir(dir,name)
                children.add(TreeNode(sub,name,true))
                sub
            }
        }
        return dir
    }
    @Synchronized private fun publish(parent: String, uri: String, name: String): Pair<String,String> {
        repeat(3) { round ->
            val children = listing(parent)
            val fresh = children.fresh(name)
            val result = try { docs.rename(uri,fresh) } catch (e: Exception) {
                index.remove(parent)
                if (round == 2 || !listing(parent).exists(fresh.lowercase(Locale.ROOT))) throw e
                return@repeat
            }
            val actual = runCatching { docs.name(result) }.getOrDefault(fresh)
            children.add(TreeNode(result,actual,false))
            return result to actual
        }
        error("无法解决同名文件冲突")
    }
    fun open(meta: FileMeta, pending: String? = null, offset: Long = 0): SavedFileHandle {
        require(meta.name.safeSegment() && offset in 0..meta.size)
        val name = safeLocalName(meta.name).let { if (tempPattern.matches(it) || it.equals(".nomedia",true)) "received-$it" else it }
        var folder = parent(meta.folder, pending == null)
        val temp = pending ?: try {
            docs.create(folder,"fd-${randomId()}.part")
        } catch (e: java.io.FileNotFoundException) {
            synchronized(this) { index.clear() }
            folder = parent(meta.folder,true)
            docs.create(folder,"fd-${randomId()}.part")
        }
        val out = try {
            docs.output(temp,offset,meta.size-offset)
        } catch (e: Exception) {
            if (pending == null) runCatching { docs.delete(temp) }
            throw e
        }
        return object : SavedFileHandle {
            private var saved: Pair<String,String>? = null
            override val outputStream = out
            override val savedUriString get() = saved?.first ?: temp
            override val displayPath get() = listOf(label,meta.folder,saved?.second ?: name)
                .filter { it.isNotEmpty() }.joinToString("/")
            override fun commit() {
                check(saved == null && docs.size(temp) == meta.size) { "写入长度不一致，未发布文件" }
                saved = publish(folder,temp,name)
            }
            override fun abort() {
                if (saved == null) docs.delete(temp)
            }
        }
    }
}
