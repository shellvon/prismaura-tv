package tv.prism.remote

import android.util.JsonWriter
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import tv.prism.library.writeJson
import tv.prism.library.LibraryBackup
import tv.prism.library.LibraryDocument
import tv.prism.library.headerJson
import tv.prism.library.forEachWithPayload
import tv.prism.library.toLibraryJson

/** Stage the response on an unlinked private file. Even a process death cannot leave credentials behind. */
internal fun sendBackupDownload(
    cacheDir: File,
    root: LibraryDocument,
    download: Boolean,
    send: (length: Long, input: InputStream) -> Unit,
) {
    val file = File.createTempFile("backup-", ".tmp", cacheDir)
    try {
        file.inputStream().use { input ->
            file.outputStream().use { output ->
                check(file.delete()) { "无法创建临时备份" }
                val target = output.buffered()
                if (!download) target.write("{\"ok\":true,\"data\":\"".toByteArray())
                JsonWriter(BackupOutput(target, download).bufferedWriter()).use { it.writeDocument(root) }
                if (!download) target.write("\"}".toByteArray())
                target.flush()
                send(output.channel.size(), input)
            }
        }
    } finally {
        file.delete()
    }
}

// Count the actual UTF-8 backup, excluding the JSON envelope used by older remote pages.
private class BackupOutput(private val target: OutputStream, private val download: Boolean) : OutputStream() {
    private var size = 0L

    override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)

    override fun write(bytes: ByteArray, off: Int, len: Int) {
        size += len
        require(size <= LibraryBackup.MAX_BACKUP_BYTES) { "备份超过 32 MiB 恢复上限，请精简后再导出" }
        var start = off
        if (!download) {
            // Compact JsonWriter output has already escaped all control characters.
            for (i in off until off + len) {
                if (bytes[i] == '"'.code.toByte() || bytes[i] == '\\'.code.toByte()) {
                    target.write(bytes, start, i - start)
                    target.write('\\'.code)
                    start = i
                }
            }
        }
        target.write(bytes, start, off + len - start)
    }
}

private fun JsonWriter.writeDocument(document: LibraryDocument) {
    beginObject()
    document.header.keys().forEach { name(it).writeJson(document.header.get(it)) }
    name("library").beginObject()
    val state = document.library
    name("favorites").beginArray()
    state.favorites.forEachWithPayload { song, item -> writeJson(song.toLibraryJson(item)) }
    endArray()
    name("recent").beginArray()
    state.recent.forEachWithPayload { song, item -> writeJson(song.toLibraryJson(item)) }
    endArray()
    name("playlists").beginArray()
    state.playlists.forEach { list ->
        beginObject()
        val header = list.headerJson()
        header.keys().forEach { name(it).writeJson(header.get(it)) }
        name("songs").beginArray()
        list.songs.forEachWithPayload { song, item -> writeJson(song.toLibraryJson(item)) }
        endArray()
        endObject()
    }
    endArray()
    name("subjects").beginArray()
    state.subjects.forEach { writeJson(it.toLibraryJson()) }
    endArray()
    name("listens").beginArray()
    var index = 0
    state.listens.map { it.song }.forEachWithPayload { _, item -> writeJson(state.listens[index++].toLibraryJson(item)) }
    endArray()
    endObject()
    endObject()
}

// Never read beyond the declared body or close the socket before the HTTP response.
internal fun backupReader(input: InputStream, length: Int) = object : InputStream() {
    private var remaining = length
    override fun read(): Int {
        if (remaining == 0) return -1
        val value = input.read()
        require(value >= 0) { "请求中断" }
        remaining--
        return value
    }
    override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
        if (count == 0) return 0
        if (remaining == 0) return -1
        val n = input.read(bytes, offset, minOf(remaining, count))
        require(n > 0) { "请求中断" }
        remaining -= n
        return n
    }
}.reader()
