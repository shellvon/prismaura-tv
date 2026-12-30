package tv.prism.download

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale

/**
 * 下载队列与已下载曲目索引持久化
 * 使用 AtomicFile 写入独立 JSON，避免改动 Room schema 或影响原有备份兼容
 */
internal class DownloadStore(private val baseDir: File, private val downloadDir: File) {
    private val queueFile = AtomicFile(File(baseDir, "download_queue.json"))
    private val completedFile = AtomicFile(File(baseDir, "downloaded_tracks.json"))

    companion object {
        const val PUBLIC_SUBDIR = "PrismAura"
        private val ORPHAN_PART_REGEX = Regex("^[0-9a-f]{64}\\.part$")
        private val ILLEGAL_CHARS_REGEX = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+")
        private const val MAX_NAME_BYTES = 200

        fun defaultDownloadDir(context: Context): File {
            val external = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC)
            val root = if (external != null && (external.exists() || external.mkdirs())) external else context.filesDir
            return File(root, "downloads").apply { mkdirs() }
        }

        private fun mimeTypeForExtension(extension: String): String = when (extension.lowercase(Locale.ROOT)) {
            "flac" -> "audio/flac"
            "m4a", "mp4" -> "audio/mp4"
            "aac" -> "audio/aac"
            "ogg" -> "audio/ogg"
            "opus" -> "audio/opus"
            "wav" -> "audio/wav"
            "ape" -> "audio/x-ape"
            "wma" -> "audio/x-ms-wma"
            else -> "audio/mpeg"
        }

        /**
         * 将已下载完成的临时音频文件发布到 SD 卡公共 Music/PrismAura 目录
         * API 29+ 通过 MediaStore 免权限写入；低版本优先公共目录并在无权限时保留原路径
         */
        fun publishToPublicMusic(
            context: Context,
            sourceFile: File,
            displayTitle: String,
            artist: String,
            album: String,
            extension: String,
        ): String {
            if (!sourceFile.isFile) return sourceFile.absolutePath
            val safeExt = extension.lowercase(Locale.ROOT).ifBlank { "mp3" }
            val fileName = "${sanitizeBaseName(displayTitle, artist)}.$safeExt"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val relativePath = "${Environment.DIRECTORY_MUSIC}/$PUBLIC_SUBDIR/"
                val values = ContentValues().apply {
                    put(MediaStore.Audio.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Audio.Media.TITLE, displayTitle)
                    if (artist.isNotBlank() && artist != "未知歌手") put(MediaStore.Audio.Media.ARTIST, artist)
                    if (album.isNotBlank()) put(MediaStore.Audio.Media.ALBUM, album)
                    put(MediaStore.Audio.Media.MIME_TYPE, mimeTypeForExtension(safeExt))
                    put(MediaStore.Audio.Media.RELATIVE_PATH, relativePath)
                    put(MediaStore.Audio.Media.IS_MUSIC, 1)
                    put(MediaStore.Audio.Media.IS_PENDING, 1)
                }
                val uri = runCatching {
                    resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                }.getOrNull() ?: return sourceFile.absolutePath
                return try {
                    resolver.openOutputStream(uri)?.use { out ->
                        sourceFile.inputStream().use { input -> input.copyTo(out) }
                    } ?: error("无法打开公共目录写入流")
                    val doneValues = ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }
                    resolver.update(uri, doneValues, null, null)
                    sourceFile.delete()
                    uri.toString()
                } catch (_: Exception) {
                    runCatching { resolver.delete(uri, null, null) }
                    sourceFile.absolutePath
                }
            }
            @Suppress("DEPRECATION")
            val publicDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), PUBLIC_SUBDIR)
            if (publicDir.exists() || publicDir.mkdirs()) {
                val target = resolveUniqueFile(publicDir, sanitizeBaseName(displayTitle, artist), safeExt)
                val copied = runCatching {
                    sourceFile.copyTo(target, overwrite = true)
                    sourceFile.delete()
                    target.absolutePath
                }.getOrNull()
                if (copied != null) return copied
            }
            return sourceFile.absolutePath
        }

        /**
         * 检查本地已下载记录（支持 content:// MediaStore URI 与普通文件路径）是否仍然存在
         */
        fun exists(context: Context?, storedPath: String): Boolean {
            if (storedPath.isBlank()) return false
            if (storedPath.startsWith("content://")) {
                val resolver = context?.contentResolver ?: return false
                return runCatching {
                    resolver.openFileDescriptor(Uri.parse(storedPath), "r")?.use { it.statSize > 0L } ?: false
                }.getOrDefault(false)
            }
            val file = File(storedPath)
            return file.isFile && file.length() > 0L
        }

        /**
         * 删除已下载记录对应的公共 MediaStore 条目或磁盘文件
         */
        fun deleteStoredFile(context: Context?, storedPath: String) {
            if (storedPath.isBlank()) return
            if (storedPath.startsWith("content://")) {
                runCatching { context?.contentResolver?.delete(Uri.parse(storedPath), null, null) }
            } else {
                runCatching { File(storedPath).delete() }
            }
        }

        fun stagingKeyOf(songKey: String, quality: String, pluginId: String, ekeyHash: String = ""): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val input = "$songKey::$quality::$pluginId::$ekeyHash".toByteArray(Charsets.UTF_8)
            return digest.digest(input).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        }

        /**
         * 清洗最终文件名并按 UTF-8 字节上限截断，避免长中文标题越界
         */
        fun sanitizeBaseName(title: String, artist: String): String {
            val raw = if (artist.isNotBlank() && artist != "未知歌手") "$title - $artist" else title
            val cleaned = raw.replace(ILLEGAL_CHARS_REGEX, "_").trim().trim('.')
            if (cleaned.isEmpty()) return "download"
            val bytes = cleaned.toByteArray(Charsets.UTF_8)
            if (bytes.size <= MAX_NAME_BYTES) return cleaned
            var len = MAX_NAME_BYTES
            while (len > 0 && (bytes[len].toInt() and 0xC0) == 0x80) len--
            return String(bytes, 0, len, Charsets.UTF_8).trim().trim('.').ifEmpty { "download" }
        }

        /**
         * 生成不与已有文件冲突的目标文件路径
         */
        fun resolveUniqueFile(dir: File, baseName: String, extension: String): File {
            dir.mkdirs()
            val candidate = File(dir, "$baseName.$extension")
            if (!candidate.exists()) return candidate
            for (i in 1..9999) {
                val numbered = File(dir, "$baseName ($i).$extension")
                if (!numbered.exists()) return numbered
            }
            return File(dir, "$baseName-${System.currentTimeMillis()}.$extension")
        }
    }

    fun downloadsDir(): File = downloadDir.apply { mkdirs() }

    fun partFile(stagingKey: String): File = File(downloadsDir(), "$stagingKey.part")

    fun loadQueue(): List<DownloadTask> = readArray(queueFile) { DownloadTask.fromJson(it) }

    fun loadCompleted(): List<DownloadedTrack> = readArray(completedFile) { DownloadedTrack.fromJson(it) }

    fun saveQueue(tasks: List<DownloadTask>) {
        writeArray(queueFile, tasks.map { it.toJson() })
    }

    fun saveCompleted(tracks: List<DownloadedTrack>) {
        writeArray(completedFile, tracks.map { it.toJson() })
    }

    /**
     * 清理无活任务引用的 64 位 SHA256 孤儿 `.part` 断点文件
     */
    fun cleanupOrphanParts(activeStagingKeys: Set<String>) {
        val dir = downloadDir
        if (!dir.isDirectory) return
        dir.listFiles()?.forEach { file ->
            if (!file.isFile || !ORPHAN_PART_REGEX.matches(file.name)) return@forEach
            val key = file.name.removeSuffix(".part")
            if (key !in activeStagingKeys) {
                file.delete()
            }
        }
    }

    private fun <T> readArray(file: AtomicFile, parse: (JSONObject) -> T): List<T> {
        if (!file.baseFile.isFile) return emptyList()
        return runCatching {
            val text = file.openRead().use { it.readBytes().toString(Charsets.UTF_8) }
            val array = JSONArray(text)
            buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    runCatching { add(parse(obj)) }
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun writeArray(file: AtomicFile, items: List<JSONObject>) {
        baseDir.mkdirs()
        val array = JSONArray()
        items.forEach { array.put(it) }
        val payload = array.toString().toByteArray(Charsets.UTF_8)
        val out = file.startWrite()
        try {
            out.write(payload)
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
    }
}
