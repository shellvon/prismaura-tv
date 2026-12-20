package tv.prism.library

import android.util.JsonReader
import android.util.JsonToken
import android.util.JsonWriter
import java.io.Closeable
import java.io.File
import java.io.Reader
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject
import tv.prism.sources.PlaylistCovers

private fun canonicalJson(value: Any?): String = when (value) {
    null, JSONObject.NULL -> "null"
    is JSONObject -> {
        val keys = value.keys().asSequence().toList().sorted()
        keys.joinToString(",", "{", "}") { k -> "${JSONObject.quote(k)}:${canonicalJson(value.opt(k))}" }
    }
    is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { i -> canonicalJson(value.opt(i)) }
    is String -> JSONObject.quote(value)
    else -> value.toString()
}

// Hash the same serialized identity used by earlier versions, without keeping it in every key.
internal fun missingSongId(json: String): String = "noid-" +
    MessageDigest.getInstance("SHA-256").digest(json.toByteArray()).toHexString()

internal fun normalizeLegacySongKey(key: String): String {
    val marker = key.indexOf(":{")
    if (marker < 1) return key
    val end = key.lastIndexOf('}')
    if (end <= marker) return key
    val suffix = key.substring(end + 1)
    if (suffix.isNotEmpty() && !suffix.startsWith("#legacy:")) return key
    val item = key.substring(marker + 1, end + 1)
    val data = runCatching { JSONObject(item) }.getOrNull() ?: return key
    if (!data.isNull("id") && data.optString("id").isNotBlank()) return key
    return key.substring(0, marker + 1) + missingSongId(item) + suffix
}

private fun shortSha256(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        .take(6).joinToString("") { "%02x".format(it) }

private fun legacyPrimaryDisambiguator(entry: JSONObject, data: JSONObject): String {
    entry.optString("legacyKey").takeIf { it.isNotBlank() }?.let { return it }
    val keys = entry.optJSONArray("primaryKey") ?: return ""
    val names = (0 until keys.length()).mapNotNull { keys.opt(it) as? String }.filter { it.isNotBlank() }.distinct()
    if (names.isEmpty()) return ""
    val preferred = names.filterNot { it == "id" }.ifEmpty { names }
    return preferred.mapNotNull { field ->
        if (data.isNull(field)) null
        else data.optString(field).takeIf { it.isNotBlank() }?.let { "$field=$it" }
    }.joinToString("&")
}

private fun resolveSubjects(
    entries: List<JSONObject>,
    collidedBaseKeys: Set<String>,
): List<SavedSubject> {
    val initial = entries.map { entry ->
        val pluginId = entry.getString("pluginId")
        val kind = entry.getString("kind")
        val data = entry.getJSONObject("data")
        val sourceName = entry.optString("sourceName")
        val title = data.optString("title").ifBlank { data.optString("name").ifBlank { "未命名" } }
        val baseKey = "$pluginId:$kind:${itemIdentity(data) { title }}"
        val persisted = entry.optString("legacyKey")
        val disambiguator = when {
            persisted.isNotBlank() -> persisted
            baseKey in collidedBaseKeys -> legacyPrimaryDisambiguator(entry, data)
                .ifBlank { "hash=${shortSha256(canonicalJson(data))}" }
            else -> ""
        }
        entry to SavedSubject(pluginId, kind, data, sourceName, disambiguator)
    }
    val counts = initial.groupingBy { it.second.key }.eachCount()
    return initial.map { (entry, subject) ->
        if ((counts[subject.key] ?: 0) <= 1) subject
        else {
            val extra = legacyPrimaryDisambiguator(entry, subject.data)
                .takeIf { it.isNotBlank() && it != subject.legacyDisambiguator }
                ?: "hash=${shortSha256(canonicalJson(subject.data))}"
            subject.copy(legacyDisambiguator = extra)
        }
    }.distinctBy { it.key }
}

// The same legacy primary key may be spread across playlists. Remember only keys, never a
// second JSON tree, while collecting enough information to disambiguate old MusicFree items.
private class LegacyKeys {
    private val first = HashMap<String, String>()
    val collisions = HashSet<String>()

    fun note(base: String, key: String) {
        if (key.isNotBlank() && first.getOrPut(base) { key } != key) collisions.add(base)
    }
}

private class LibraryDecoder(private val staging: ImportPayloads? = null) {
    private val songKeys = LegacyKeys()
    private val subjectKeys = LegacyKeys()
    private val candidates = HashMap<Song, String>()
    private val favorites = mutableListOf<Song>()
    private val recent = mutableListOf<Song>()
    private val playlists = mutableListOf<MusicPlaylist>()
    private val subjects = mutableListOf<JSONObject>()
    private val listens = mutableListOf<ListenedTrack>()

    fun song(entry: JSONObject): Song {
        val data = entry.getJSONObject("data")
        val song = Song(entry.getString("pluginId"), data, entry.optString("sourceName"), entry.optString("legacyKey"))
            .let { if (staging == null) it else it.stage(staging) }
        val key = legacyPrimaryDisambiguator(entry, data)
        if (key.isNotBlank()) {
            songKeys.note(song.baseKey, key)
            candidates[song] = key
        }
        return song
    }

    fun add(field: String, entry: JSONObject) {
        when (field) {
            "favorites" -> favorites.add(song(entry))
            "recent" -> recent.add(song(entry))
            "listens" -> listens.add(ListenedTrack(song(entry), entry.getJSONObject("days").listenDays(), entry.getLong("lastPlayed")))
            "subjects" -> {
                val data = entry.getJSONObject("data")
                val subject = SavedSubject(entry.getString("pluginId"), entry.getString("kind"), data)
                subjectKeys.note(subject.baseKey, legacyPrimaryDisambiguator(entry, data))
                subjects.add(entry)
            }
        }
    }

    fun addPlaylist(entry: JSONObject, songs: List<Song>) {
        playlists.add(MusicPlaylist(entry.getString("id"), entry.getString("name"), songs,
            entry.optString("platform", "custom"), PlaylistCovers.validUrl(entry.opt("artwork") as? String)))
    }

    private fun resolve(items: List<Song>, deduplicate: Boolean = true): List<Song> {
        val initial = items.map { song ->
            if (song.legacyDisambiguator.isNotBlank() || song.baseKey !in songKeys.collisions) song
            else song.withLegacyKey(candidates[song] ?: "hash=${shortSha256(canonicalJson(song.data))}")
        }
        val counts = initial.groupingBy { it.key }.eachCount()
        val resolved = initial.mapIndexed { index, song ->
            if (counts.getValue(song.key) == 1) song
            else song.withLegacyKey(candidates[items[index]]?.takeIf { it != song.legacyDisambiguator }
                ?: "hash=${shortSha256(canonicalJson(song.data))}")
        }
        return if (deduplicate) resolved.distinctBy { it.key } else resolved
    }

    fun finish(): LibraryState {
        val history = resolve(listens.map { it.song }, deduplicate = false)
        return LibraryState(
            favorites = resolve(favorites),
            recent = resolve(recent),
            playlists = playlists.map { it.copy(songs = resolve(it.songs)) },
            subjects = resolveSubjects(subjects, subjectKeys.collisions),
            listens = listens.mapIndexed { index, track -> track.copy(song = history[index]) }.distinctBy { it.song.key },
        )
    }
}

private val sections = setOf("favorites", "recent", "playlists", "subjects", "listens")

internal fun decodeLibrary(root: JSONObject): LibraryState {
    val decoder = LibraryDecoder()
    for (field in sections) {
        val array = root.backupArray(field)
        for (i in 0 until array.length()) {
            val entry = array.getJSONObject(i)
            if (field == "playlists") {
                val songs = entry.backupArray("songs")
                decoder.addPlaylist(entry, List(songs.length()) { decoder.song(songs.getJSONObject(it)) })
            } else decoder.add(field, entry)
        }
    }
    return decoder.finish()
}

internal fun JsonReader.readValue(depth: Int = 0): Any {
    require(depth < 100) { "备份嵌套过深" }
    return when (peek()) {
        JsonToken.BEGIN_OBJECT -> JSONObject().also { obj ->
            beginObject()
            while (hasNext()) obj.put(nextName(), readValue(depth + 1))
            endObject()
        }
        JsonToken.BEGIN_ARRAY -> JSONArray().also { array ->
            beginArray()
            while (hasNext()) array.put(readValue(depth + 1))
            endArray()
        }
        JsonToken.NULL -> { nextNull(); JSONObject.NULL }
        JsonToken.BOOLEAN -> nextBoolean()
        JsonToken.NUMBER -> nextString().let { it.toLongOrNull() ?: it.toDouble() }
        JsonToken.STRING -> nextString()
        else -> error("备份数据格式错误")
    }
}

private fun JsonReader.readLibrary(staging: ImportPayloads): LibraryState {
    val decoder = LibraryDecoder(staging)
    val seen = hashSetOf<String>()
    beginObject()
    while (hasNext()) {
        val field = nextName()
        if (field !in sections) {
            skipValue()
            continue
        }
        require(seen.add(field)) { "曲库分组重复" }
        beginArray()
        while (hasNext()) {
            if (field == "playlists") {
                val playlist = JSONObject()
                val songs = mutableListOf<Song>()
                beginObject()
                while (hasNext()) {
                    val key = nextName()
                    if (key == "songs") {
                        beginArray()
                        while (hasNext()) songs.add(decoder.song(readValue() as JSONObject))
                        endArray()
                    } else playlist.put(key, readValue())
                }
                endObject()
                decoder.addPlaylist(playlist, songs)
            } else decoder.add(field, readValue() as JSONObject)
        }
        endArray()
    }
    endObject()
    return decoder.finish()
}

internal fun readLegacyLibrary(input: Reader, staging: ImportPayloads): LibraryState = JsonReader(input).use { reader ->
    val state = reader.readLibrary(staging)
    require(reader.peek() == JsonToken.END_DOCUMENT) { "曲库文件尾部异常" }
    state
}

internal fun Song.toLibraryJson(item: JSONObject = data) = JSONObject().put("pluginId", pluginId).put("data", item)
    .put("sourceName", sourceName)
    .apply { if (legacyDisambiguator.isNotBlank()) put("legacyKey", legacyDisambiguator) }

internal fun SavedSubject.toLibraryJson() = JSONObject().put("pluginId", pluginId)
    .put("kind", kind).put("data", data).put("sourceName", sourceName)
    .apply { if (legacyDisambiguator.isNotBlank()) put("legacyKey", legacyDisambiguator) }

internal fun MusicPlaylist.headerJson() = JSONObject().put("id", id).put("name", name)
    .put("platform", platform).apply { if (artwork.isNotEmpty()) put("artwork", artwork) }

internal fun ListenedTrack.toLibraryJson(item: JSONObject = song.data) = song.toLibraryJson(item)
    .put("days", JSONObject(days.mapKeys { it.key.toString() })).put("lastPlayed", lastPlayed)

internal fun LibraryState.toBackupJson(): JSONObject {
    fun tracks(songs: List<Song>) = JSONArray(songs.map { it.toLibraryJson() })
    return JSONObject().put("favorites", tracks(favorites)).put("recent", tracks(recent))
        .put("playlists", JSONArray(playlists.map { it.headerJson().put("songs", tracks(it.songs)) }))
        .put("subjects", JSONArray(subjects.map { it.toLibraryJson() }))
        .put("listens", JSONArray(listens.map { it.toLibraryJson() }))
}

/** The JSON envelope stays small even while the TV waits for restore confirmation. */
class LibraryDocument internal constructor(
    internal val header: JSONObject,
    internal val library: LibraryState,
    private val staging: ImportPayloads? = null,
) : Closeable {
    override fun close() { staging?.close() }
}

internal fun readLibraryDocument(input: Reader, directory: File? = null): LibraryDocument {
    val staging = ImportPayloads(directory)
    try {
        return parseDocument(input, staging)
    } catch (error: Throwable) {
        staging.close()
        throw error
    }
}

private fun parseDocument(input: Reader, staging: ImportPayloads): LibraryDocument = JsonReader(input).use { reader ->
    val header = JSONObject()
    var library: LibraryState? = null
    reader.beginObject()
    while (reader.hasNext()) {
        val key = reader.nextName()
        if (key == "library") {
            require(library == null) { "备份中包含多个曲库" }
            library = reader.readLibrary(staging)
        } else header.put(key, reader.readValue())
    }
    reader.endObject()
    require(reader.peek() == JsonToken.END_DOCUMENT) { "备份尾部异常" }
    LibraryDocument(header, requireNotNull(library) { "备份缺少曲库" }, staging)
}

internal fun JsonWriter.writeJson(item: Any?) {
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
