package tv.prism.download

import org.json.JSONObject
import tv.prism.library.Song
import java.util.Locale

/**
 * 下载任务状态
 */
enum class DownloadState(val id: String) {
    PENDING("pending"),
    RESOLVING("resolving"),
    DOWNLOADING("downloading"),
    PAUSED("paused"),
    FAILED("failed"),
    ;

    val isActive: Boolean get() = this == RESOLVING || this == DOWNLOADING

    companion object {
        fun fromId(id: String?): DownloadState = entries.firstOrNull { it.id == id } ?: PENDING
    }
}

/**
 * 下载失败原因分类
 */
enum class DownloadFailureReason(val label: String) {
    NETWORK("网络异常"),
    SERVER("服务端拒绝"),
    SOURCE_UNAVAILABLE("未找到可下载直链"),
    STREAM_ONLY("仅支持流媒体，暂不支持下载"),
    DRM_PROTECTED("受 DRM 保护，暂不支持离线下载"),
    NOT_AUDIO("返回内容不是有效音频"),
    RANGE_MISMATCH("断点校验失败"),
    DISK_ERROR("存储写入失败"),
    UNKNOWN("下载失败"),
}

/**
 * 首选音质不可用时的回退策略
 */
enum class DownloadQualityOrder(val id: String, val label: String) {
    DESC("desc", "优先更低音质"),
    ASC("asc", "优先更高音质"),
    ;

    companion object {
        fun fromId(id: String?): DownloadQualityOrder =
            entries.firstOrNull { it.id == id?.trim()?.lowercase(Locale.ROOT) } ?: DESC
    }
}

/**
 * 下载运行时配置快照
 */
data class DownloadConfig(
    val quality: String = "standard",
    val maxConcurrent: Int = 2,
    val qualityOrder: DownloadQualityOrder = DownloadQualityOrder.DESC,
    val allowCellular: Boolean = false,
)

/**
 * 下载结果一次性提示事件（不重放）
 */
sealed class DownloadEvent {
    data class Completed(val title: String, val quality: String) : DownloadEvent()
    data class Failed(val title: String, val reason: String) : DownloadEvent()
    data class BatchFinished(val succeeded: Int, val failed: Int) : DownloadEvent()
}

/**
 * 活动下载任务记录
 */
data class DownloadTask(
    val songKey: String,
    val title: String,
    val artist: String,
    val album: String,
    val artwork: String,
    val durationSeconds: Double,
    val pluginId: String,
    val sourceName: String,
    val songJson: String,
    val requestedQuality: String,
    val resolvedQuality: String = "",
    val state: DownloadState = DownloadState.PENDING,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = -1L,
    val stagingKey: String = "",
    val failureReason: DownloadFailureReason? = null,
    val errorMessage: String = "",
    val enqueuedAt: Long = System.currentTimeMillis(),
    // 运行时状态（不持久化）：因仅 Wi-Fi 闸门暂缓
    val waitingWifi: Boolean = false,
) {
    val progress: Float?
        get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else null

    fun toSong(): Song = Song(pluginId, JSONObject(songJson), sourceName)

    fun toJson(): JSONObject = JSONObject().apply {
        put("songKey", songKey)
        put("title", title)
        put("artist", artist)
        put("album", album)
        put("artwork", artwork)
        put("durationSeconds", durationSeconds)
        put("pluginId", pluginId)
        put("sourceName", sourceName)
        put("songJson", songJson)
        put("requestedQuality", requestedQuality)
        put("resolvedQuality", resolvedQuality)
        put("state", if (state.isActive) DownloadState.PENDING.id else state.id)
        put("downloadedBytes", downloadedBytes)
        put("totalBytes", totalBytes)
        put("stagingKey", stagingKey)
        failureReason?.let { put("failureReason", it.name) }
        put("errorMessage", errorMessage)
        put("enqueuedAt", enqueuedAt)
    }

    companion object {
        fun fromJson(json: JSONObject): DownloadTask {
            val reasonName = json.optString("failureReason")
            val reason = DownloadFailureReason.entries.firstOrNull { it.name == reasonName }
            return DownloadTask(
                songKey = json.getString("songKey"),
                title = json.optString("title", "未知歌曲"),
                artist = json.optString("artist", "未知歌手"),
                album = json.optString("album"),
                artwork = json.optString("artwork"),
                durationSeconds = json.optDouble("durationSeconds", 0.0),
                pluginId = json.optString("pluginId"),
                sourceName = json.optString("sourceName"),
                songJson = json.optString("songJson", "{}"),
                requestedQuality = json.optString("requestedQuality", "standard"),
                resolvedQuality = json.optString("resolvedQuality"),
                state = DownloadState.fromId(json.optString("state")),
                downloadedBytes = json.optLong("downloadedBytes", 0L).coerceAtLeast(0L),
                totalBytes = json.optLong("totalBytes", -1L),
                stagingKey = json.optString("stagingKey"),
                failureReason = reason,
                errorMessage = json.optString("errorMessage"),
                enqueuedAt = json.optLong("enqueuedAt", 0L),
            )
        }
    }
}

/**
 * 已下载曲目记录
 */
data class DownloadedTrack(
    val songKey: String,
    val title: String,
    val artist: String,
    val album: String,
    val artwork: String,
    val durationSeconds: Double,
    val pluginId: String,
    val sourceName: String,
    val songJson: String,
    val quality: String,
    val filePath: String,
    val fileSize: Long,
    val extension: String,
    val completedAt: Long = System.currentTimeMillis(),
) {
    fun toSong(): Song = Song(pluginId, JSONObject(songJson), sourceName)

    fun toJson(): JSONObject = JSONObject().apply {
        put("songKey", songKey)
        put("title", title)
        put("artist", artist)
        put("album", album)
        put("artwork", artwork)
        put("durationSeconds", durationSeconds)
        put("pluginId", pluginId)
        put("sourceName", sourceName)
        put("songJson", songJson)
        put("quality", quality)
        put("filePath", filePath)
        put("fileSize", fileSize)
        put("extension", extension)
        put("completedAt", completedAt)
    }

    companion object {
        fun fromJson(json: JSONObject): DownloadedTrack = DownloadedTrack(
            songKey = json.getString("songKey"),
            title = json.optString("title", "未知歌曲"),
            artist = json.optString("artist", "未知歌手"),
            album = json.optString("album"),
            artwork = json.optString("artwork"),
            durationSeconds = json.optDouble("durationSeconds", 0.0),
            pluginId = json.optString("pluginId"),
            sourceName = json.optString("sourceName"),
            songJson = json.optString("songJson", "{}"),
            quality = json.optString("quality", "standard"),
            filePath = json.getString("filePath"),
            fileSize = json.optLong("fileSize", 0L).coerceAtLeast(0L),
            extension = json.optString("extension", "mp3"),
            completedAt = json.optLong("completedAt", 0L),
        )
    }
}

/**
 * 下载模块 UI 状态快照
 */
data class DownloadSnapshot(
    val queue: List<DownloadTask> = emptyList(),
    val completed: List<DownloadedTrack> = emptyList(),
) {
    val activeCount: Int get() = queue.count { it.state.isActive }
    val failedCount: Int get() = queue.count { it.state == DownloadState.FAILED }
}

/**
 * 下载入队结果汇总
 */
data class EnqueueResult(
    val accepted: Int = 0,
    val skippedLocal: Int = 0,
    val skippedQueued: Int = 0,
    val skippedDownloaded: Int = 0,
) {
    fun message(): String = when {
        accepted == 1 && skippedQueued == 0 && skippedDownloaded == 0 && skippedLocal == 0 -> "已加入下载队列"
        accepted > 0 -> "已加入 $accepted 首下载任务"
        skippedQueued > 0 -> if (skippedQueued == 1) "该歌曲已在下载队列中" else "所选歌曲已在下载队列中"
        skippedDownloaded > 0 -> if (skippedDownloaded == 1) "该歌曲已下载（当前音质已满足）" else "所选歌曲已下载"
        skippedLocal > 0 -> "本地歌曲无需下载"
        else -> "未添加下载任务"
    }
}

/**
 * 将音质标识映射为可比较的等级分值，用于「只升不降」判断
 */
internal fun qualityRank(tier: String): Int = when (val key = tier.trim().lowercase(Locale.ROOT)) {
    "low", "64k" -> 10
    "standard", "128k" -> 20
    "192k" -> 25
    "high", "320k", "mgg" -> 30
    "super", "flac" -> 40
    "flac24bit", "hires" -> 50
    "dolby", "atmos" -> 60
    "atmos_plus" -> 65
    "master" -> 70
    else -> Regex("^(\\d+)k$").matchEntire(key)?.groupValues?.get(1)?.toIntOrNull()
        ?.let {
            when {
                it <= 96 -> 10
                it <= 160 -> 20
                it <= 256 -> 25
                else -> 30
            }
        } ?: 20
}

/**
 * 判断已下载音质是否低于目标音质
 */
internal fun isQualityBelow(existing: String, target: String): Boolean =
    qualityRank(existing) < qualityRank(target)

/**
 * 判断 URL 是否为直链音频（排除 HLS/DASH 清单）
 */
internal fun isProgressiveAudioUrl(url: String): Boolean {
    val trimmed = url.trim()
    val lower = trimmed.lowercase(Locale.ROOT)
    if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
    val path = lower.substringBefore('?').substringBefore('#')
    return !path.endsWith(".m3u8") && !path.endsWith(".mpd")
}

/**
 * 按首选音质与回退方向生成候选音质尝试链
 * - DESC（优先更低）：[target, ...lowerDesc, ...higherAsc]
 * - ASC（优先更高）：[target, ...higherAsc, ...lowerDesc]
 */
internal fun downloadQualityAttempts(
    options: List<String>,
    preferred: String,
    order: DownloadQualityOrder,
): List<String> {
    if (options.isEmpty()) return listOf(preferred.ifBlank { "standard" })
    val sorted = options.distinct().sortedBy { qualityRank(it) }
    val targetRank = qualityRank(preferred)
    val exact = sorted.filter { it.equals(preferred, ignoreCase = true) }
    val higher = sorted.filter { qualityRank(it) > targetRank && it !in exact }
    val lower = sorted.filter { qualityRank(it) < targetRank && it !in exact }.reversed()
    val sameRankOther = sorted.filter { qualityRank(it) == targetRank && it !in exact }
    return when (order) {
        DownloadQualityOrder.ASC -> exact + sameRankOther + higher + lower
        DownloadQualityOrder.DESC -> exact + sameRankOther + lower + higher
    }.distinct()
}
