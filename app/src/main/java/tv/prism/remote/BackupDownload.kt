package tv.prism.remote

import android.util.JsonWriter
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import org.json.JSONArray
import org.json.JSONObject
import tv.prism.library.LibraryBackup

/** Stage the response on an unlinked private file. Even a process death cannot leave credentials behind. */
internal fun sendBackupDownload(
    cacheDir: File,
    root: JSONObject,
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
                JsonWriter(BackupOutput(target, download).bufferedWriter()).use { it.writeJson(root) }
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

private fun JsonWriter.writeJson(item: Any?) {
    when (item) {
        null, JSONObject.NULL -> nullValue()
        is JSONObject -> {
            beginObject()
            item.keys().forEach { key -> name(key).writeJson(item.get(key)) }
            endObject()
        }
        is JSONArray -> {
            beginArray()
            for (i in 0 until item.length()) writeJson(item.opt(i))
            endArray()
        }
        is Boolean -> value(item)
        is Number -> value(item)
        is String -> value(item)
        else -> error("备份包含不支持的数据类型")
    }
}
