package tv.prism.playback

import tv.prism.library.Song

/** Positions are in playback order. Include hidden songs, but never guess a missing duration. */
internal fun partyDurationsBefore(
    queue: List<Song>,
    order: List<Int>,
    cursor: Int,
    positions: List<Int>,
): Map<Int, Long?> {
    if (positions.isEmpty()) return emptyMap()
    val result = mutableMapOf<Int, Long?>()
    var next = cursor + 1
    var total = 0L
    var known = true
    for (target in positions) {
        while (known && next < target) {
            val ms = queue[order[next++]].knownDurationMs()
            if (ms == null) known = false else total += ms
        }
        result[target] = total.takeIf { known }
    }
    return result
}

internal fun partyWaitLabel(ahead: Int?, queuedMs: Long?, duration: Long, position: Long): String {
    if (ahead == null) return "当前单曲循环"
    if (ahead < 0) return "立即播放"
    val place = if (ahead == 0) "下一首" else "前面还有 $ahead 首"
    if (queuedMs == null || position !in 0L until duration) return place
    val wait = queuedMs + (duration - position)
    return "$place · ${durationText(wait, approximate = true)}"
}

private fun durationText(ms: Long, approximate: Boolean = false, compact: Boolean = false): String {
    if (ms < 60_000L) return "不到 1 分钟"
    val minutes = (ms + 30_000L) / 60_000L
    val prefix = if (approximate) "约 " else ""
    return prefix + when {
        minutes < 60 -> "$minutes 分钟"
        minutes % 60 == 0L -> "${minutes / 60} 小时"
        compact -> "${minutes / 60}小时${minutes % 60}分"
        else -> "${minutes / 60} 小时 ${minutes % 60} 分钟"
    }
}

private fun Song.knownDurationMs(): Long? =
    durationSeconds.takeIf { it > 0 && it <= 36_000 }?.let { (it * 1000).toLong() }

internal fun collectionSummary(
    songs: List<Song>,
    partial: Boolean = false,
    reportedTotal: Int = 0,
    compact: Boolean = false,
): String {
    val count = "${songs.size} 首"
    if (partial && compact) return "已加载 $count"
    if (partial && reportedTotal > songs.size) return "共 $reportedTotal 首 · 已加载 $count"
    val label = if (partial) "已加载 $count" else count
    if (songs.isEmpty()) return label
    var total = 0L
    for (song in songs) total += song.knownDurationMs() ?: return label
    return "$label · ${durationText(total, approximate = partial, compact = compact)}"
}

/** Cache the tail separately from the changing playhead. Count every queue slot, including repeats. */
internal fun queueTailMs(queue: List<Song>, order: List<Int>, cursor: Int): Long? {
    if (cursor !in order.indices) return null
    var total = 0L
    for (i in cursor + 1 until order.size) {
        total += queue.getOrNull(order[i])?.knownDurationMs() ?: return null
    }
    return total
}

internal fun queueRemainingLabel(tail: Long?, duration: Long, position: Long, mode: String): String {
    if (tail == null || position !in 0L until duration || mode == PlaybackMode.REPEAT_ONE.id) return ""
    val prefix = if (mode == PlaybackMode.SEQUENTIAL.id) "剩余" else "本轮剩余"
    return prefix + durationText(tail + duration - position, approximate = true)
}
