package com.fastdrop.transfer.protocol

import org.junit.*
import org.junit.Assert.*
import java.io.*
import java.nio.file.Files
import java.util.concurrent.CompletableFuture

class ReceiveFolderTest {
    private val base = Files.createTempDirectory("fd-receive-").toFile()
    private val parts = File(base,"parts").apply { mkdir() }
    private val first = ReceiveTarget("tree-1","文档")
    private val other = ReceiveTarget("tree-2","视频")
    private val peer = "sender"
    @After fun cleanup() { base.deleteRecursively() }

    private inner class Fs(val dest: ReceiveTarget) : TreeBackend {
        override val root = File(base,dest.tree).apply { mkdir() }.path
        val written = java.util.concurrent.atomic.AtomicLong()
        var creations = 0
        var scans = 0
        var renames = 0
        var lastOffset = -1L
        var locked = false
        var failRename = false
        var failDelete = false
        override fun scan(parent: String, visit: (TreeNode) -> Unit) {
            scans++
            File(parent).listFiles()!!.forEach { visit(TreeNode(it.path,it.name,it.isDirectory)) }
        }
        override fun mkdir(parent: String,name: String) = File(parent,name).apply { check(mkdir()) }.path
        override fun create(parent: String,name: String): String {
            creations++
            return File(parent,name).apply { check(createNewFile()) }.path
        }
        override fun output(uri: String,position: Long,remaining: Long): OutputStream {
            if (locked) error("目录无权限")
            lastOffset = position
            val f = RandomAccessFile(uri,"rw")
            check(f.length() >= position)
            f.setLength(position)
            f.seek(position)
            return object : OutputStream() {
                override fun write(b: Int) = f.write(b)
                override fun write(b: ByteArray, off: Int, len: Int) { f.write(b,off,len); written.addAndGet(len.toLong()) }
                override fun close() = f.close()
            }
        }
        override fun name(uri: String) = File(uri).name
        override fun size(uri: String) = File(uri).length()
        override fun rename(uri: String,name: String): String {
            check(!failRename)
            renames++
            val dest = File(File(uri).parentFile,name)
            check(!dest.exists())
            return Files.move(File(uri).toPath(),dest.toPath()).toString()
        }
        override fun delete(uri: String) { check(!failDelete && uri.endsWith(".part")); File(uri).delete() }
    }
    private val fs = Fs(first)
    private val second = Fs(other)
    private var internal = 8L shl 30
    private var custom = 8L shl 30
    private fun backend(target: ReceiveTarget) = if (target.tree == first.tree) fs else second
    private inner class LocalSink : PlatformFileSink {
        override val stagingDir get() = parts
        val writers = mapOf(first.tree to TreeWriter(fs,first.label),other.tree to TreeWriter(second,other.label))
        override fun freeBytes() = internal
        override fun defaultTarget() = first
        override fun space(target: ReceiveTarget): VolumeSpace {
            if (!target.custom) return VolumeSpace(LOCAL_VOLUME,internal)
            check(!backend(target).locked) { "目录无权限" }
            return VolumeSpace("card",custom)
        }
        override fun createIncomingFile(fileName: String,mimeType: String,expectedSize: Long,folder: String): SavedFileHandle =
            error("unexpected default sink")
        override fun createAt(target: ReceiveTarget,meta: FileMeta) = writers.getValue(target.tree).open(meta)
        override fun canResume(uri: String,position: Long) = File(uri).length() >= position
        override fun verifyPending(uri: String,position: Long,boundary: String) =
            File(uri).inputStream().use { verifyCheckpoint(it,position,boundary) }
        override fun reopen(meta: FileMeta,uri: String,position: Long) =
            writers.getValue(if (uri.startsWith(fs.root)) first.tree else other.tree).open(meta,uri,position)
        override fun discardPending(uri: String) { fs.delete(uri) }
        override fun readSaved(uri: String): InputStream = File(uri).inputStream()
        override fun publishedExists(uri: String,length: Long) = File(uri).isFile && File(uri).length() == length
    }
    private val pipe = FilePipeline(LocalSink())
    private fun source(data: ByteArray, folder: String = "") =
        SendableFile(randomId(),"文件.bin",data.size.toLong(),MIME,folder = folder) { data.inputStream() }
    private fun frames(file: SendableFile,pos: Long = 0): ByteArray {
        val out = ByteArrayOutputStream()
        file.sendFrames(out,pos,Work("send"),file.streamingMeta())
        return out.toByteArray()
    }
    @Test fun nestedTreeResumeAcrossRestartAndPermissionLoss() {
        val bytes = ByteArray(2*BLOCK_SIZE+321) { (it%239).toByte() }
        val file = source(bytes,"照片/原图")
        val meta = file.streamingMeta()
        val raw = frames(file)
        custom = RESERVE + meta.size
        internal = RESERVE + 4096
        assertThrows(EOFException::class.java) {
            pipe.receive(raw.inputStream(0,2*BLOCK_SIZE+90),peer,meta,0,Work("rx"))
        }
        val pos = 2L*BLOCK_SIZE
        val restarted = FilePipeline(LocalSink())
        assertEquals(pos,restarted.offset(peer,meta))
        assertEquals(0,restarted.offset(peer,meta,other))
        assertEquals(first.label,restarted.pending().single().destination)
        assertFalse(parts.listFiles()!!.any { it.extension == "part" || it.length() > 4096 })
        fs.locked = true
        assertThrows(IllegalStateException::class.java) {
            restarted.receive(ByteArray(0).inputStream(),peer,meta,pos,Work("offline"))
        }
        assertEquals(pos,restarted.pending().single().progress)
        fs.locked = false
        custom = RESERVE + meta.size-pos
        val result = restarted.receive(frames(file,pos).inputStream(),peer,meta,pos,Work("rx"),"batch")
        assertEquals("文档/照片/原图/文件.bin",result.path)
        assertArrayEquals(bytes,File(result.uri!!).readBytes())
        assertEquals(1,fs.creations)
        assertEquals(pos,fs.lastOffset)
        assertEquals(1,fs.renames)
        assertTrue(restarted.pending().isEmpty())
        assertTrue(restarted.issued(peer,meta,"batch"))
        assertFalse(restarted.issued(peer,meta,"batch",other))
    }
    @Test fun changingTargetDoesNotDestroyFirstCheckpoint() {
        val f = source(ByteArray(BLOCK_SIZE+400))
        val m = f.streamingMeta()
        val wire = frames(f)
        assertThrows(EOFException::class.java) {
            pipe.receive(wire.inputStream(0,BLOCK_SIZE+49),peer,m,0,Work("rx"))
        }
        pipe.receive(wire.inputStream(),peer,m,0,Work("other"),target = other)
        assertEquals(BLOCK_SIZE.toLong(),pipe.offset(peer,m,first))
        assertEquals(0L,pipe.offset(peer,m,other))
        pipe.discard(pipe.pending().single().key)
        assertTrue(File(fs.root).listFiles()!!.isEmpty())
        assertTrue(File(second.root,m.name).exists())
    }
    @Test fun corruptBlockOrTrailerDoesNotPublish() {
        val f = source(byteArrayOf(3,1,4))
        val body = frames(f)
        for (pos in listOf(0,3,body.lastIndex)) {
            val damaged = body.clone()
            damaged[pos] = (damaged[pos]+1).toByte()
            assertThrows(IllegalStateException::class.java) {
                pipe.receive(damaged.inputStream(),peer,f.streamingMeta(),0,Work("rx"))
            }
            assertTrue(File(fs.root).listFiles()!!.isEmpty())
            assertEquals(0,fs.renames)
        }
    }
    @Test fun publishFailureDoesNotIssueReceipt() {
        val f = source(byteArrayOf(6))
        fs.failRename = true
        assertThrows(IllegalStateException::class.java) {
            pipe.receive(frames(f).inputStream(),peer,f.streamingMeta(),0,Work("rx"),"batch")
        }
        assertFalse(pipe.issued(peer,f.streamingMeta(),"batch"))
        assertTrue(File(fs.root).listFiles()!!.isEmpty())
    }
    @Test fun parallelSameNameProtectsExistingFileAndReusesDirectory() {
        val old = File(fs.root,"folder/文件.bin")
        requireNotNull(old.parentFile).mkdirs()
        old.writeText("original")
        val tasks = (1..10).map { n ->
            CompletableFuture.supplyAsync {
                val f = source(byteArrayOf(n.toByte()),"folder")
                pipe.receive(frames(f).inputStream(),peer,f.streamingMeta(),0,Work("rx"))
            }
        }
        val results = tasks.map { it.get() }
        assertEquals(10,results.map { it.uri }.distinct().size)
        results.forEachIndexed { i,v -> assertEquals(i+1,File(v.uri!!).readBytes().single().toInt()) }
        assertEquals("original",old.readText())
        assertEquals(2,fs.scans)
    }
    @Test fun galleryRoutingAndPerBatchOverride() {
        val media = first.copy(gallery = true)
        for (type in listOf("image/jpeg","video/mp4","audio/flac")) {
            assertFalse(media.route("",type).custom)
            assertTrue(media.route("album",type).custom)
            assertEquals(first,first.route("",type))
        }
        assertEquals(media,media.route("","application/pdf"))
        assertFalse(ReceiveTarget().custom)
    }
    @Test fun checkSpaceSeparatelyForMediaAndRemovableStorage() {
        internal = RESERVE + 10
        custom = RESERVE + 30
        val media = FileMeta("m","pic",11,"image/jpeg",source = "0".repeat(64))
        val data = media.copy(id = "d",name = "doc",mimeType = MIME,size = 29)
        val list = listOf(media,data)
        val check = pipe.preview(peer,list,first.copy(gallery = true))
        assertTrue(check.fits(listOf(data)))
        assertFalse(check.fits(list))
        assertFalse(pipe.preview(peer,list,first).fits(list))
        val staged = data.copy(source = "",digest = "a".repeat(64))
        assertFalse(pipe.preview(peer,listOf(staged),first).fits(listOf(staged)))
        assertTrue(pipe.preview(peer,listOf(staged),first,web = true).fits(listOf(staged)))
    }
    @Test fun refusesTraversalAndConflictingFolder() {
        val writer = TreeWriter(fs,first.label)
        val meta = FileMeta("1","item",0,folder = "../escape")
        assertThrows(IllegalArgumentException::class.java) { writer.open(meta) }
        File(fs.root,"clash").writeText("ok")
        assertThrows(IllegalArgumentException::class.java) { writer.open(meta.copy(folder="clash")) }
        assertEquals(0,fs.creations)
    }
    @Test fun sharedReservationsAndZeroLengthAreReleased() {
        val pool = SpaceReservations()
        val free = mapOf("card" to 99L,"primary" to 77L)
        pool.use(free,mapOf("card" to 88L)) {
            pool.use(free,mapOf("card" to 0L)) {}
            pool.use(free,mapOf("primary" to 33L)) {}
            assertThrows(IllegalArgumentException::class.java) { pool.use(free,mapOf("card" to 12L)) {} }
        }
        pool.use(free,mapOf("card" to 99L)) {}
        val f = source(byteArrayOf())
        val empty = pipe.receive(frames(f).inputStream(),peer,f.streamingMeta(),0,Work("zero"))
        assertTrue(File(empty.uri!!).isFile)
    }

    @Test fun largeTransferWritesExactlyOneFileLengthAndNoPrivateCopy() {
        val size = 128L shl 20
        internal = RESERVE + 4096L
        custom = RESERVE + size
        val data = SendableFile(randomId(),"large.bin",size,MIME) {
            object : InputStream() {
                var pos = 0L
                override fun read(): Int = if (pos >= size) -1 else (pos++ and 255).toInt()
                override fun read(buf: ByteArray, off: Int, len: Int): Int {
                    if (pos >= size) return -1
                    val n = minOf(size-pos,len.toLong()).toInt()
                    buf.fill((pos/BLOCK_SIZE).toByte(),off,off+n)
                    pos += n
                    return n
                }
            }
        }
        val meta = data.streamingMeta()
        val input = PipedInputStream(1024*1024)
        val output = PipedOutputStream(input)
        val sender = CompletableFuture.supplyAsync { output.use { data.sendFrames(it,0,Work("send"),meta) } }
        val result = input.use { pipe.receive(it,peer,meta,0,Work("receive")) }
        assertEquals(sender.get(),result.digest)
        assertEquals(size,File(result.uri!!).length())
        assertEquals(size,fs.written.get())
        assertEquals(1,fs.creations)
        assertEquals(1,fs.renames)
        assertTrue(parts.listFiles()!!.isEmpty())
    }

    private fun interruptAt(blocks: Int): Pair<SendableFile,File> {
        val f = source(ByteArray(blocks*BLOCK_SIZE+333) { (it%137).toByte() })
        val data = frames(f)
        assertThrows(EOFException::class.java) {
            pipe.receive(data.inputStream(0,blocks*(BLOCK_SIZE+32)+9),peer,f.streamingMeta(),0,Work("rx"))
        }
        return f to File(pipe.pending().single().uri)
    }

    @Test fun transientProviderFailuresCannotOverwriteOrForgetAVerifiedPrefix() {
        val (f,path) = interruptAt(2)
        val m = f.streamingMeta()
        val start = 2L * BLOCK_SIZE
        val outage = FilePipeline(object : PlatformFileSink by LocalSink() {
            override fun canResume(uri: String,position: Long): Boolean = throw IOException("offline")
        })
        assertThrows(IOException::class.java) { outage.offset(peer,m) }
        val denied = FilePipeline(object : PlatformFileSink by LocalSink() {
            override fun readSaved(uri: String): InputStream = throw SecurityException("temporarily unavailable")
        })
        assertThrows(SecurityException::class.java) { denied.offset(peer,m) }
        val locked = FilePipeline(object : PlatformFileSink by LocalSink() {
            override fun reopen(meta: FileMeta,uri: String,position: Long): SavedFileHandle? = null
        })
        assertEquals(start,locked.offset(peer,m))
        assertThrows(IllegalStateException::class.java) {
            locked.receive(frames(f,start).inputStream(),peer,m,start,Work("rx"))
        }
        assertThrows(IllegalStateException::class.java) {
            locked.receive(ByteArrayInputStream(byteArrayOf()),peer,m,0,Work("rx"))
        }
        assertTrue(path.exists())
        assertEquals(start,pipe.offset(peer,m))
        val saved = pipe.receive(frames(f,start).inputStream(),peer,m,start,Work("rx"))
        assertArrayEquals(f.openStream().readBytes(),File(saved.uri!!).readBytes())
    }

    @Test fun earlierDamageResumesAtFirstInvalidBlockAcrossRestart() {
        val (f,path) = interruptAt(3)
        val m = f.streamingMeta()
        RandomAccessFile(path,"rw").use { it.seek(BLOCK_SIZE+7L); it.write(255) }
        val restarted = FilePipeline(LocalSink())
        val start = restarted.offset(peer,m)
        assertEquals(BLOCK_SIZE.toLong(),start)
        val wire = frames(f,start)
        val saved = restarted.receive(wire.inputStream(),peer,m,start,Work("receive"),"id")
        assertArrayEquals(f.openStream().readBytes(),File(saved.uri!!).readBytes())
        assertEquals(wire.takeLast(32).toByteArray().hex(),saved.digest)
        assertTrue(restarted.issued(peer,m,"id"))
    }

    @Test fun changedFirstBlockCannotPassEvenWithMatchingBoundary() {
        val (f,path) = interruptAt(2)
        val m = f.streamingMeta()
        val pos = pipe.offset(peer,m)
        assertEquals(2L*BLOCK_SIZE,pos)
        RandomAccessFile(path,"rw").use { it.seek(15); it.write(99) }
        assertThrows(IllegalStateException::class.java) {
            pipe.receive(frames(f,pos).inputStream(),peer,m,pos,Work("rx"),"batch")
        }
        assertFalse(pipe.issued(peer,m,"batch"))
        assertEquals(0,fs.renames)
    }

    @Test fun noBlindResumeWithoutBlockRecords() {
        val (f,_) = interruptAt(2)
        parts.listFiles()!!.single { it.extension == "blocks" }.writeBytes(byteArrayOf())
        assertEquals(0L,pipe.offset(peer,f.streamingMeta()))
    }

    @Test fun oldSingleBlockCheckpointCanBeUpgraded() {
        val (f,_) = interruptAt(1)
        val entry = pipe.pending().single()
        val file = File(parts,"${entry.key}.resume")
        file.writeText(wireJson.encodeToString(PendingEntry.serializer(),entry.copy(hasLedger = false)))
        File(parts,"${entry.key}.blocks").delete()
        assertEquals(BLOCK_SIZE.toLong(),pipe.offset(peer,f.streamingMeta()))
        assertTrue(pipe.pending().single().hasLedger)
    }

    @Test fun sameLengthReceiptAndRetrySpace() {
        val f = source(ByteArray(3000))
        val m = f.streamingMeta()
        val saved = pipe.receive(frames(f).inputStream(),peer,m,0,Work("rx"),"batch")
        val all = listOf(m,source(ByteArray(200)).streamingMeta())
        custom = RESERVE + 300
        assertTrue(pipe.preview(peer,all,first,batch="batch").fits(all))
        assertFalse(pipe.preview(peer,all,first,batch="new").fits(all))
        assertTrue(pipe.issued(peer,m,"batch"))
        RandomAccessFile(saved.uri!!,"rw").use { it.write(1) }
        assertFalse(pipe.issued(peer,m,"batch"))
    }

    @Test fun failedSmallFileCleanupIsRetried() {
        val f = source(ByteArray(300))
        fs.failDelete = true
        assertThrows(EOFException::class.java) {
            pipe.receive(ByteArray(100).inputStream(),peer,f.streamingMeta(),0,Work("rx"))
        }
        val pending = pipe.pending().single()
        assertTrue(File(pending.uri).exists())
        assertEquals(0L,pending.progress)
        fs.failDelete = false
        FilePipeline(LocalSink()).clean()
        assertFalse(File(pending.uri).exists())
        assertTrue(pipe.pending().isEmpty())
    }

    @Test fun routesDoNotShareReceiptsOrCheckpoints() {
        val media = ReceiveTarget(gallery = true)
        val routes = listOf("image/jpeg","video/mp4","audio/flac",MIME).map { media.route("",it).suffix }
        assertEquals(4,routes.distinct().size)
        assertEquals(ReceiveTarget().suffix,media.route("folder","image/jpeg").suffix)
    }

    @Test fun refreshAfterExternalNameCollision() {
        val f = source(byteArrayOf(4))
        val writer = TreeWriter(fs,"docs")
        fun publish() {
            val item = writer.open(f.streamingMeta())
            item.outputStream.use { it.write(4) }
            item.commit()
        }
        publish()
        val old = File(fs.root,"文件 (1).bin").apply { writeText("old") }
        publish()
        assertEquals("old",old.readText())
        assertEquals(4,File(fs.root,"文件 (2).bin").readBytes().single().toInt())
    }

    @Test fun webGrantTimeoutCancellationAndLongUploads() {
        var time = 0L
        val web = WebShare(emptyList(),clock = { time })
        val a = source(byteArrayOf(1)).toMeta()
        val b = a.copy(id = "2")
        fun grant() = web.reserve(listOf(a,b),first)
        val stale = grant()
        time += 600001
        assertNull(web.claim(stale,a))
        val busy = grant()
        assertEquals(first,web.claim(busy,a))
        time += 900000
        web.finish(busy)
        assertEquals(first,web.claim(busy,b))
        web.finish(busy)
        val token = grant()
        web.revoke(token,a.id)
        assertNull(web.claim(token,a))
        web.revoke(token,null)
        assertNull(web.claim(token,b))
        val last = grant()
        web.close()
        assertNull(web.claim(last,b))
    }
}
