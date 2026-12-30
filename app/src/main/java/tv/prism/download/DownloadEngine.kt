package tv.prism.download

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import tv.prism.playback.Qmc2Cipher
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

/**
 * 原生 OkHttp 断点续传下载引擎
 */
internal class DownloadEngine(
    private val client: OkHttpClient = defaultClient(),
) {
    companion object {
        private const val BUFFER_SIZE = 32 * 1024
        private const val PROGRESS_INTERVAL_MS = 500L

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()

        internal fun sanitizeHeaders(raw: Map<String, String>): Map<String, String> =
            raw.filterKeys { key ->
                val lower = key.trim().lowercase()
                lower.isNotEmpty() && lower != "range" && lower != "accept-encoding"
            }

        /**
         * 解析 HTTP Content-Range 响应头，返回 (startOffset, totalLength)
         */
        internal fun parseContentRange(header: String?): Pair<Long, Long>? {
            if (header.isNullOrBlank()) return null
            val match = Regex("^bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)$", RegexOption.IGNORE_CASE)
                .matchEntire(header.trim()) ?: return null
            val start = match.groupValues[1].toLongOrNull() ?: return null
            val total = match.groupValues[3].toLongOrNull() ?: -1L
            return start to total
        }
    }

    sealed class Outcome {
        data class Completed(val file: File, val fileSize: Long, val extension: String) : Outcome()
        data object PausedOrCanceled : Outcome()
        data class Failed(val reason: DownloadFailureReason, val message: String) : Outcome()
    }

    /**
     * 执行单文件下载（支持断点续传、容器嗅探与原子落盘）
     */
    fun download(
        url: String,
        headers: Map<String, String>,
        partFile: File,
        destDir: File,
        baseName: String,
        ekey: String? = null,
        isStopped: () -> Boolean,
        onCallCreated: (Call) -> Unit,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): Outcome {
        val cipher = if (!ekey.isNullOrBlank()) {
            try {
                Qmc2Cipher.fromEkey(ekey)
            } catch (_: IllegalArgumentException) {
                return Outcome.Failed(DownloadFailureReason.DRM_PROTECTED, "加密音频密钥无效，暂不支持下载")
            }
        } else {
            null
        }
        destDir.mkdirs()
        partFile.parentFile?.mkdirs()

        var existingSize = if (partFile.isFile) partFile.length() else 0L
        val requestBuilder = Request.Builder()
            .url(url)
            .header("Accept-Encoding", "identity")
        sanitizeHeaders(headers).forEach { (k, v) -> requestBuilder.header(k, v) }
        if (existingSize > 0L) {
            requestBuilder.header("Range", "bytes=$existingSize-")
        }

        val call = client.newCall(requestBuilder.build())
        onCallCreated(call)

        val response: Response = try {
            call.execute()
        } catch (e: IOException) {
            return if (isStopped() || call.isCanceled()) {
                Outcome.PausedOrCanceled
            } else {
                Outcome.Failed(DownloadFailureReason.NETWORK, e.message ?: "网络连接失败")
            }
        }

        response.use { res ->
            if (isStopped()) return Outcome.PausedOrCanceled

            val code = res.code
            val contentType = res.header("Content-Type")
            var totalBytes = -1L

            when (code) {
                200 -> {
                    // 服务端忽略 Range 返回整包时必须从头覆盖，防止字节错位
                    existingSize = 0L
                    totalBytes = res.header("Content-Length")?.toLongOrNull() ?: -1L
                }
                206 -> {
                    val range = parseContentRange(res.header("Content-Range"))
                    if (range == null || range.first != existingSize) {
                        partFile.delete()
                        return Outcome.Failed(DownloadFailureReason.RANGE_MISMATCH, "断点续传区间不匹配")
                    }
                    totalBytes = range.second
                }
                416 -> {
                    val contentRange = res.header("Content-Range").orEmpty()
                    val fullLength = Regex("^bytes\\s+\\*/(\\d+)$", RegexOption.IGNORE_CASE)
                        .matchEntire(contentRange.trim())?.groupValues?.get(1)?.toLongOrNull()
                    if (fullLength != null && fullLength == existingSize && existingSize > 0L) {
                        return finalizeFile(partFile, destDir, baseName, contentType, url, existingSize)
                    }
                    partFile.delete()
                    return Outcome.Failed(DownloadFailureReason.RANGE_MISMATCH, "断点长度无效，请重试")
                }
                in 400..599 -> {
                    return Outcome.Failed(DownloadFailureReason.SERVER, "服务端返回 HTTP $code")
                }
                else -> {
                    return Outcome.Failed(DownloadFailureReason.SERVER, "不支持的响应码 HTTP $code")
                }
            }

            val body = res.body ?: return Outcome.Failed(DownloadFailureReason.SERVER, "响应内容为空")
            var written = existingSize
            var lastEmit = 0L

            try {
                RandomAccessFile(partFile, "rw").use { raf ->
                    if (code == 200) raf.setLength(0L)
                    raf.seek(existingSize)
                    val buffer = ByteArray(BUFFER_SIZE)
                    body.byteStream().use { input ->
                        while (true) {
                            if (isStopped()) return Outcome.PausedOrCanceled
                            val read = input.read(buffer)
                            if (read <= 0) break
                            // 按密文流绝对偏移原地解密，落盘为标准明文音频以兼容所有播放器
                            cipher?.decrypt(written, buffer, 0, read)
                            raf.write(buffer, 0, read)
                            written += read
                            val now = System.currentTimeMillis()
                            if (now - lastEmit >= PROGRESS_INTERVAL_MS) {
                                lastEmit = now
                                onProgress(written, totalBytes)
                            }
                        }
                    }
                    raf.fd.sync()
                }
            } catch (e: IOException) {
                return if (isStopped() || call.isCanceled()) {
                    Outcome.PausedOrCanceled
                } else {
                    Outcome.Failed(DownloadFailureReason.DISK_ERROR, e.message ?: "写入文件失败")
                }
            }

            onProgress(written, totalBytes)
            if (written <= 0L) {
                partFile.delete()
                return Outcome.Failed(DownloadFailureReason.SERVER, "下载文件为空")
            }
            if (totalBytes > 0L && written != totalBytes) {
                return Outcome.Failed(DownloadFailureReason.NETWORK, "文件下载不完整，请重试")
            }
            return finalizeFile(partFile, destDir, baseName, contentType, url, written)
        }
    }

    private fun finalizeFile(
        partFile: File,
        destDir: File,
        baseName: String,
        contentType: String?,
        url: String,
        fileSize: Long,
    ): Outcome {
        val header = ByteArray(ContainerSniffer.HEADER_BYTES)
        val headerLen = try {
            FileInputStream(partFile).use { it.read(header) }.coerceAtLeast(0)
        } catch (e: IOException) {
            return Outcome.Failed(DownloadFailureReason.DISK_ERROR, e.message ?: "读取校验失败")
        }

        val ext = when (val sniff = ContainerSniffer.sniff(header, headerLen, contentType, url)) {
            is ContainerSniffer.SniffResult.Audio -> sniff.extension
            is ContainerSniffer.SniffResult.Unknown -> sniff.fallbackExtension
            ContainerSniffer.SniffResult.NotAudio -> {
                partFile.delete()
                return Outcome.Failed(DownloadFailureReason.NOT_AUDIO, "返回内容不是有效音频文件")
            }
        }

        val target = DownloadStore.resolveUniqueFile(destDir, baseName, ext)
        if (!partFile.renameTo(target)) {
            try {
                partFile.copyTo(target, overwrite = true)
                partFile.delete()
            } catch (e: IOException) {
                target.delete()
                return Outcome.Failed(DownloadFailureReason.DISK_ERROR, e.message ?: "保存音频文件失败")
            }
        }
        return Outcome.Completed(target, fileSize, ext)
    }
}
