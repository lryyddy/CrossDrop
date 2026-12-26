package com.fastdrop.transfer.protocol

import java.io.*
import java.util.zip.*

// The archive contains only the installed variants. No path from a ZIP entry is used on disk.
object ApkArchive {
    private const val LIMIT = 256
    fun write(apks: List<File>, target: File) {
        require(apks.size in 2..LIMIT)
        ZipOutputStream(target.outputStream().buffered(BUF)).use { zip ->
            zip.setLevel(Deflater.NO_COMPRESSION)
            apks.forEachIndexed { index,apk ->
                val length = apk.length()
                require(length > 0)
                zip.putNextEntry(ZipEntry(if (index == 0) "base.apk" else "split_$index.apk"))
                apk.inputStream().use { check(it.copyTo(zip,BUF) == length) }
                zip.closeEntry()
            }
        }
    }
    fun read(src: InputStream, temp: File, limit: Long, accept: (String,File) -> Unit) {
        var total = 0L
        val names = mutableSetOf<String>()
        val buffer = ByteArray(BUF)
        ZipInputStream(src.buffered(BUF)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                require(names.size < LIMIT && !entry.isDirectory && entry.name.safeSegment() &&
                    entry.name.endsWith(".apk") && (names.isNotEmpty() || entry.name == "base.apk") &&
                    names.add(entry.name)) { "拆分包目录无效，请从极速互传重新导出" }
                try {
                    temp.outputStream().use { out ->
                        while (true) {
                            val n = zip.read(buffer)
                            if (n < 0) break
                            total += n
                            require(total <= limit) { "安装包过大或空间不足" }
                            out.write(buffer,0,n)
                        }
                    }
                    require(temp.length() > 0)
                    accept(entry.name,temp)
                } finally { temp.delete() }
            }
        }
        require(names.size > 1) { "缺少应用子包" }
    }
}
