package tv.prism.library

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile

// Old composite identities may collide across lists. Keep only the index in memory while
// resolving them. The private file has no directory entry, even if the process is killed.
internal class ImportPayloads(directory: File?) : Closeable {
    private val file = File.createTempFile("tracks-", ".tmp", directory).let { path ->
        val handle = RandomAccessFile(path, "rw")
        if (!path.delete()) {
            handle.close()
            error("无法创建曲库临时文件")
        }
        handle
    }

    inner class Item(private val offset: Long, val size: Int) {
        fun bytes(): ByteArray = synchronized(file) {
            file.seek(offset)
            ByteArray(size).also(file::readFully)
        }
    }

    fun append(bytes: ByteArray): Item {
        val item = Item(file.filePointer, bytes.size)
        file.write(bytes)
        return item
    }

    override fun close() = file.close()
}
