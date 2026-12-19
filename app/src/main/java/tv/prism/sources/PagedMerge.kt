package tv.prism.sources

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import tv.prism.library.Song

internal data class PagedMergeResult<T>(
    val items: List<T>,
    val added: List<T>,
    val hasMore: Boolean,
    val truncated: Boolean = false,
)

internal fun jsonPagedItemKey(item: JSONObject, fallbackTitle: Boolean = true): String {
    val id = item.optString("id").trim()
    if (id.isNotEmpty()) return id
    if (!fallbackTitle) return ""
    return item.optString("title").trim().ifBlank { item.optString("name").trim() }
}

/**
 * Deduplicates an incoming page against [existing] (when [append] is true) and within itself,
 * applies an optional [maxItems] cap, and stops pagination when an append page yields no new items.
 */
internal fun <T> mergePagedItems(
    existing: List<T>,
    incoming: List<T>,
    append: Boolean,
    upstreamHasMore: Boolean,
    keyOf: (T) -> String,
    maxItems: Int = Int.MAX_VALUE,
): PagedMergeResult<T> {
    val base = if (append) existing else emptyList()
    val remaining = (maxItems.coerceAtLeast(0) - base.size).coerceAtLeast(0)
    val seen = base.mapTo(HashSet(base.size + incoming.size)) { keyOf(it) }.apply { remove("") }
    val unique = if (remaining == 0) {
        emptyList()
    } else {
        incoming.filter { item ->
            val key = keyOf(item)
            key.isEmpty() || seen.add(key)
        }
    }
    val added = if (unique.size > remaining) unique.take(remaining) else unique
    val merged = if (added.isEmpty()) base else base + added
    val hasMore = upstreamHasMore && merged.size < maxItems && (!append || added.isNotEmpty())
    val truncated = unique.size > remaining || (remaining == 0 && incoming.isNotEmpty()) ||
        (upstreamHasMore && !hasMore)
    return PagedMergeResult(merged, added, hasMore, truncated)
}

/** A page boundary belongs to the source, independent of the phone's display window. */
internal const val MAX_SUBJECT_PAGE_SONGS = 5_000

internal data class SubjectPage(
    val number: Int,
    val response: JSONObject,
    val songs: List<Song>,
    val hasMore: Boolean,
    val truncated: Boolean,
)

internal suspend fun PluginClient.subjectPage(
    plugin: Plugin, kind: String, item: JSONObject, page: Int, priority: CallPriority = CallPriority.CATALOG,
): SubjectPage {
    val method = when (kind) {
        "artist" -> "getArtistWorks"
        "album" -> "getAlbumInfo"
        else -> "getMusicSheetInfo"
    }
    val key = if (kind == "artist") "data" else "musicList"
    val loaded = callPage(plugin, method, page, key, priority = priority) { p ->
        JSONArray().put(item).put(p).apply { if (kind == "artist") put("music") }
    }
    return withContext(Dispatchers.Default) {
        val items = loaded.response.optJSONArray(key)
        val count = items?.length() ?: 0
        val songs = (0 until minOf(count, MAX_SUBJECT_PAGE_SONGS)).mapNotNull {
            items?.optJSONObject(it)?.let(plugin::song)
        }
        SubjectPage(loaded.number, loaded.response, songs, !loaded.response.optBoolean("isEnd", true),
            count > MAX_SUBJECT_PAGE_SONGS || songs.size < count)
    }
}
