package tv.prism.library

import android.util.LruCache
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import tv.prism.sources.MusicPlatform

// Queue items, open menus and in-flight exports can outlive the collection that supplied them.
// A row is immutable by id, even if a later import reuses both the playlist and song keys.
internal class TrackPayloads(private val dao: LibraryDao) {
    private val cache = object : LruCache<Long, ByteArray>(512 * 1024) {
        override fun sizeOf(key: Long, value: ByteArray) = value.size
    }

    private val details = LruCache<Long, JSONObject>(128)

    private suspend fun read(id: Long): ByteArray {
        val row = checkNotNull(dao.payload(id))
        return row.payload ?: readParts(row.size) { dao.part(id, it) }
    }

    inner class Ref(val id: Long) {
        var legacyPins: Set<String> = emptySet()
        val owner get() = this@TrackPayloads
        fun displayData(json: String): JSONObject = details.get(id) ?: JSONObject(json).also { details.put(id, it) }

        suspend fun load(): JSONObject = withContext(Dispatchers.IO) {
            val bytes = cache.get(id) ?: read(id).also { cache.put(id, it) }
            JSONObject(bytes.toString(Charsets.UTF_8))
        }

        // Already in a writer transaction. Never dispatch or open a blocking reader here.
        suspend fun copyBytes() = cache.get(id) ?: read(id)

        fun readBlocking() = readBatch(listOf(id)).getValue(id).bytes(dao)
    }

    fun readBatch(ids: List<Long>) = dao.batch(ids).associateBy { it.rowId }
    fun decode(row: TrackBytes) = JSONObject(row.bytes(dao).toString(Charsets.UTF_8))

    // Only detached rows need tracking. LibraryStore serializes these operations.
    private val released = ReferenceQueue<Ref>()
    private class Retired(ref: Ref, queue: ReferenceQueue<Ref>) : WeakReference<Ref>(ref, queue) {
        val id = ref.id
    }
    private val detached = mutableMapOf<Long, Retired>()

    fun retire(song: Song) {
        val ref = song.ref ?: return
        detached[ref.id] = Retired(ref, released)
    }

    suspend fun collect() {
        val expired = mutableListOf<Long>()
        while (true) {
            val retired = released.poll() as? Retired ?: break
            if (detached[retired.id] !== retired) continue
            detached.remove(retired.id)
            cache.remove(retired.id)
            details.remove(retired.id)
            expired += retired.id
        }
        // If a transaction rolls back, startup still reclaims all unowned rows.
        expired.chunked(500).forEach { dao.purge(it) }
    }
}

// Whitelist only the small fields needed synchronously by TV, phone, and queue controls.
// Never copy stream URLs, embedded lyrics or opaque plugin objects into the snapshot.
internal fun trackDetails(data: JSONObject): String = JSONObject().apply {
    for (key in listOf("id", "albumId", "mvId", "mv", "vip", "platform", "source", "uri", "persisted")) {
        val value = data.opt(key)
        if (value is String || value is Number || value is Boolean) put(key, value)
    }
    val nested = data.optJSONObject("_rawData")?.opt("source")
    if (nested is String) put("_rawData", JSONObject().put("source", nested))
    for (field in listOf("qualities", "source")) {
        val tiers = data.optJSONObject(field) ?: continue
        val summary = JSONObject()
        for (key in tiers.keys()) {
            val tier = tiers.optJSONObject(key)
            val levels = JSONObject()
            for (level in listOf("loudness", "peak")) {
                val value = tier?.opt(level)
                if (value is Number) levels.put(level, value)
            }
            summary.put(key, levels)
        }
        put(field, summary)
    }
    val platform = detectTrackPlatform(data)
    if (platform != MusicPlatform.OTHER) put("_detected", platform.name)
    if (embeddedLyric(data).isNotEmpty()) put("_hasLyrics", true)
}.toString()

internal fun detectTrackPlatform(data: JSONObject) = MusicPlatform.identify(
    data.optString("source"), data.optString("platform"),
    data.optJSONObject("_rawData")?.optString("source").orEmpty(), data.optString("url"),
)

internal fun embeddedLyric(data: JSONObject): String {
    val raw = (data.opt("rawLrc") as? String)?.trim().orEmpty()
    if (raw.isNotBlank()) return raw
    val lrc = (data.opt("lrc") as? String)?.trim().orEmpty()
    return if (lrc.startsWith("http://", true) || lrc.startsWith("https://", true)) "" else lrc
}

private fun TrackBytes.bytes(dao: LibraryDao) = payload ?: readParts(size) { dao.partBlocking(rowId, it) }

// Worker-side exports and resume snapshots read bounded batches in the caller's order.
// Keep the owning song alive until the batch has been consumed, including duplicate queue entries.
internal fun List<Song>.forEachWithPayload(consume: (Song, JSONObject) -> Unit) {
    for (start in indices step 32) {
        val page = subList(start, minOf(size, start + 32))
        val batches = page.mapNotNull { it.ref }.groupBy { it.owner }
            .mapValues { (owner, refs) -> owner.readBatch(refs.map { it.id }) }
        for (song in page) {
            val ref = song.ref
            val data = if (ref == null) song.data else
                ref.owner.decode(batches.getValue(ref.owner).getValue(ref.id))
            consume(song, data)
        }
    }
}
