package tv.prism.download

import java.util.Locale

/**
 * 音频容器魔数嗅探器
 * 用于拦截 HTTP 200 返回 HTML/JSON 错误页的伪音频，并确定真实扩展名
 */
internal object ContainerSniffer {
    const val HEADER_BYTES = 64

    /**
     * 根据文件头、Content-Type 和 URL 推断扩展名；若识别为文本错误页则返回 null 并标记 [isTextError]
     */
    fun sniff(header: ByteArray, length: Int, contentType: String?, url: String?): SniffResult {
        val len = length.coerceAtMost(header.size)
        if (len <= 0) return SniffResult.Unknown(fallbackExtension(contentType, url))

        if (looksLikeTextError(header, len)) return SniffResult.NotAudio

        val offset = skipId3v2(header, len)
        if (offset < len) {
            detectAudioByMagic(header, offset, len)?.let { return SniffResult.Audio(it) }
        }
        detectAudioByMagic(header, 0, len)?.let { return SniffResult.Audio(it) }
        return SniffResult.Unknown(fallbackExtension(contentType, url))
    }

    private fun skipId3v2(data: ByteArray, len: Int): Int {
        if (len < 10) return 0
        if (data[0] != 'I'.code.toByte() || data[1] != 'D'.code.toByte() || data[2] != '3'.code.toByte()) {
            return 0
        }
        // ID3v2 长度采用 synchsafe integer（每字节低 7 位有效）
        val size = ((data[6].toInt() and 0x7F) shl 21) or
            ((data[7].toInt() and 0x7F) shl 14) or
            ((data[8].toInt() and 0x7F) shl 7) or
            (data[9].toInt() and 0x7F)
        return (10 + size).coerceAtLeast(0)
    }

    private fun detectAudioByMagic(data: ByteArray, start: Int, len: Int): String? {
        val remain = len - start
        if (remain < 2) return null

        fun b(i: Int): Int = data[start + i].toInt() and 0xFF
        fun matchesAscii(text: String): Boolean {
            if (remain < text.length) return false
            for (i in text.indices) {
                if (data[start + i] != text[i].code.toByte()) return false
            }
            return true
        }

        if (matchesAscii("fLaC")) return "flac"
        if (matchesAscii("OggS")) {
            val probe = String(data, start, remain, Charsets.ISO_8859_1)
            return if (probe.contains("OpusHead")) "opus" else "ogg"
        }
        if (remain >= 12 && matchesAscii("RIFF") &&
            b(8) == 'W'.code && b(9) == 'A'.code && b(10) == 'V'.code && b(11) == 'E'.code
        ) return "wav"
        if (remain >= 8 && b(4) == 'f'.code && b(5) == 't'.code && b(6) == 'y'.code && b(7) == 'p'.code) {
            return "m4a"
        }
        if (matchesAscii("MAC ")) return "ape"
        if (remain >= 4 && b(0) == 0x30 && b(1) == 0x26 && b(2) == 0xB2 && b(3) == 0x75) return "wma"
        if (b(0) == 0xFF && (b(1) and 0xF6) == 0xF0) return "aac"
        if (b(0) == 0xFF && (b(1) and 0xE0) == 0xE0) return "mp3"
        // 带 ID3v2 标签但跳过后已超出探测窗口时，默认按 mp3 处理
        if (start == 0 && remain >= 10 && matchesAscii("ID3")) return "mp3"
        return null
    }

    private fun looksLikeTextError(data: ByteArray, len: Int): Boolean {
        var idx = 0
        while (idx < len && (data[idx] == ' '.code.toByte() || data[idx] == '\t'.code.toByte() ||
                data[idx] == '\r'.code.toByte() || data[idx] == '\n'.code.toByte())
        ) {
            idx++
        }
        if (idx >= len) return false
        val head = String(data, idx, (len - idx).coerceAtMost(32), Charsets.UTF_8).lowercase(Locale.ROOT)
        return head.startsWith("{") ||
            head.startsWith("<!doctype") ||
            head.startsWith("<html") ||
            head.startsWith("<?xml") ||
            head.startsWith("<error")
    }

    private fun fallbackExtension(contentType: String?, url: String?): String {
        val mime = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        when (mime) {
            "audio/flac", "audio/x-flac" -> return "flac"
            "audio/mpeg", "audio/mp3" -> return "mp3"
            "audio/mp4", "audio/x-m4a", "audio/aac" -> return "m4a"
            "audio/ogg", "application/ogg" -> return "ogg"
            "audio/opus" -> return "opus"
            "audio/wav", "audio/x-wav" -> return "wav"
            "audio/x-ms-wma" -> return "wma"
            "audio/x-ape" -> return "ape"
        }
        val path = url?.substringBefore('?')?.substringBefore('#')?.lowercase(Locale.ROOT).orEmpty()
        val ext = path.substringAfterLast('.', "")
        return if (ext in SUPPORTED_EXTENSIONS) ext else "mp3"
    }

    private val SUPPORTED_EXTENSIONS = setOf("mp3", "flac", "m4a", "aac", "ogg", "opus", "wav", "ape", "wma")

    sealed class SniffResult {
        data class Audio(val extension: String) : SniffResult()
        data class Unknown(val fallbackExtension: String) : SniffResult()
        data object NotAudio : SniffResult()
    }
}
