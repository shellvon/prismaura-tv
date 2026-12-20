package tv.prism.library

import android.content.Context
import android.util.AtomicFile
import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import org.json.JSONArray
import org.json.JSONObject
import tv.prism.playback.PinnedSources
import java.io.File
import java.io.FileNotFoundException

private const val FAVORITES = "favorites"
private const val RECENT = "recent"
private const val LISTENS = "listens"
private fun playlist(id: String) = "playlist:$id"

private fun Map<Long, Int>.encodeDays() = JSONObject(mapKeys { it.key.toString() }).toString()
internal fun JSONObject.listenDays(): Map<Long, Int> = keys().asSequence().associate { it.toLong() to getInt(it) }

private suspend fun Song.row(group: String, position: Long, listen: ListenedTrack? = null): TrackRow {
    val summary = summary()
    val days = listen?.days?.encodeDays()
    val chars = with(summary) {
        title.length.toLong() + artist.length + album.length + artwork.length + artistId.length +
            artistArtwork.length + details.length + key.length + pluginId.length + sourceName.length + legacyDisambiguator.length
    }
    require(chars + days.orEmpty().length <= PAYLOAD_WINDOW) { "曲目展示信息过大，无法安全保存" }
    return TrackRow(group, TrackInfo(key, position, pluginId, sourceName, legacyDisambiguator, summary,
        days, listen?.lastPlayed), encoded())
}

/** StateFlow is the UI snapshot. This is the only writer; publish a new snapshot only after COMMIT. */
internal class LibraryStore(private val context: Context) {
    private val helper = LibraryOpenHelper()
    val damaged get() = helper.damaged
    private val database = lazy { LibraryDatabase.open(context, helper) }
    private val db by database
    private val dao by lazy { db.library() }
    private val payloads by lazy { TrackPayloads(dao) }
    private val legacy = AtomicFile(File(context.filesDir, "music-library.json"))

    private var legacyPins = emptyMap<String, List<PinnedSources.LegacyCompositeMatcher>>()

    fun close() { if (database.isInitialized()) db.close() }

    private suspend fun stored(info: TrackInfo, id: Long, bytes: ByteArray? = null): Song {
        val ref = payloads.Ref(id)
        if (bytes != null && bytes.size > PAYLOAD_WINDOW) {
            // Exercise the same bounded reads used by playback before retiring the source.
            for (offset in bytes.indices step PAYLOAD_WINDOW) {
                val part = dao.part(id, offset + 1)
                check(part.size == minOf(PAYLOAD_WINDOW, bytes.size - offset) &&
                    part.indices.all { part[it] == bytes[offset + it] }) { "无法校验大曲目数据" }
            }
        }
        legacyPins[info.pluginId]?.let { matchers ->
            // Cache negative matches too. Legacy pins can only arrive during a full restore,
            // which replaces all rows. Normal pin/unpin uses stable song keys.
            if (info.pinKeys == null) {
                val data = JSONObject((bytes ?: ref.copyBytes()).toString(Charsets.UTF_8))
                ref.legacyPins = matchers.filter { it.matches(data) }.mapTo(mutableSetOf()) { it.key }
                val encoded = JSONArray(ref.legacyPins.toList()).toString()
                // If a legacy pin contains a huge composite key, keep the match in memory
                // only. An oversized cache entry must never block opening the library.
                if (encoded.length <= PAYLOAD_WINDOW) dao.savePins(id, encoded)
            } else {
                val keys = JSONArray(info.pinKeys)
                ref.legacyPins = (0 until keys.length()).mapTo(mutableSetOf()) { keys.getString(it) }
            }
        }
        return Song.stored(info, ref)
    }

    suspend fun open(coldStart: Boolean): LibraryState {
        legacyPins = PinnedSources.legacyMatchers(context)
        if (coldStart) dao.purgeOnStartup()
        if (!dao.initialized()) {
            check(LibraryDatabase.recoveryName(context) == null) { "恢复未完成，请重新导入备份" }
            importLegacy()
        }
        val snapshot = db.useWriterConnection { connection ->
            connection.immediateTransaction { read() }
        }
        // Retire the source only after a successful read. The marker, not deletion, prevents replay.
        if (legacy.baseFile.exists()) legacy.delete()
        return snapshot
    }

    private suspend fun importLegacy() = ImportPayloads(context.cacheDir).use { staging ->
        val imported = try {
            legacy.openRead().bufferedReader().use { readLegacyLibrary(it, staging) }
        } catch (e: FileNotFoundException) {
            if (legacy.baseFile.exists() || File(legacy.baseFile.path + ".bak").exists()) throw e
            LibraryState()
        }
        db.useWriterConnection { connection ->
            connection.immediateTransaction {
                if (!dao.initialized()) {
                    populate(imported)
                    dao.markInitialized(LibraryMetadata())
                }
            }
        }
    }

    private suspend fun read(): LibraryState {
        val listens = mutableListOf<ListenedTrack>()
        suspend fun songs(group: String): List<Song> {
            val result = mutableListOf<Song>()
            var cursor = 0L
            while (true) {
                val page = dao.page(group, cursor)
                if (page.isEmpty()) break
                for ((id, row) in page) {
                    val song = stored(row, id)
                    if (group == LISTENS) {
                        listens += ListenedTrack(song, JSONObject(checkNotNull(row.days)).listenDays(), checkNotNull(row.lastPlayed))
                    } else result += song
                }
                cursor = page.last().info.position
            }
            return result
        }
        songs(LISTENS)
        return LibraryState(
            favorites = songs(FAVORITES),
            recent = songs(RECENT).asReversed(),
            playlists = dao.playlists().map {
                MusicPlaylist(it.playlistId, it.name, songs(playlist(it.playlistId)), it.platform, it.artwork)
            },
            subjects = dao.subjects().map {
                SavedSubject(it.pluginId, it.kind, JSONObject(it.payload), it.sourceName, it.legacyKey)
            },
            listens = listens,
        )
    }

    suspend fun replace(old: LibraryState, next: LibraryState, token: String?, afterWrite: suspend () -> Unit): LibraryState {
        val previousPins = legacyPins
        val saved: LibraryState = try {
            db.useWriterConnection { connection ->
                connection.immediateTransaction {
                    payloads.collect()
                    old.favorites.forEach(payloads::retire)
                    old.recent.forEach(payloads::retire)
                    old.playlists.forEach { it.songs.forEach(payloads::retire) }
                    old.listens.forEach { payloads.retire(it.song) }
                    dao.clearTracks()
                    dao.clearPlaylists()
                    dao.clearSubjects()
                    afterWrite()
                    legacyPins = PinnedSources.legacyMatchers(context)
                    val restored = populate(next)
                    if (!dao.initialized()) dao.markInitialized(LibraryMetadata())
                    if (token != null) dao.markRestore(token)
                    restored
                }
            }
        } catch (failure: Throwable) {
            legacyPins = previousPins
            throw failure
        }
        legacy.delete()
        return saved
    }

    suspend fun commit(old: LibraryState, next: LibraryState): LibraryState =
        db.useWriterConnection { connection ->
            connection.immediateTransaction {
                payloads.collect()
                check(!damaged) { "曲库损坏，已停止写入" }
                update(old, next)
            }
        }

    private suspend fun populate(next: LibraryState): LibraryState = update(LibraryState(), next)

    // Limit raw data held by a write batch. A single large item is inserted on its own.
    private suspend fun insertTracks(
        group: String, indices: IntProgression, song: (Int) -> Song,
        listen: (Int) -> ListenedTrack? = { null }, publish: (Int, Song) -> Unit,
    ) {
        if (indices.isEmpty()) return
        var position = dao.nextPosition(group)
        val rows = ArrayList<TrackRow>(100)
        var size = 0
        var start = indices.first
        suspend fun flush() {
            val ids = dao.insert(rows)
            rows.forEachIndexed { i, row ->
                publish(start + i * indices.step, stored(row.info, ids[i], row.payload))
            }
            rows.clear()
            size = 0
        }
        for (index in indices) {
            val track = song(index)
            if (rows.isNotEmpty() && (rows.size == 100 || size + (track.stagedSize ?: 0) >= PAYLOAD_WINDOW)) flush()
            if (rows.isEmpty()) start = index
            val row = track.row(group, position++, listen(index))
            rows.add(row)
            size += row.payload.size
        }
        if (rows.isNotEmpty()) flush()
    }

    // Favorites and playlists only append or remove. Recent only prepends one song or
    // removes rows. Use that invariant instead of allocating a key map on each toggle.
    private suspend fun syncSongs(group: String, old: List<Song>, next: List<Song>): List<Song> {
        if (old === next) return old
        val recent = group == RECENT
        val prepend = recent && old.isNotEmpty() && next.isNotEmpty() && next.first() !== old.first() &&
            (next.first().key == old.first().key || next.getOrNull(1) === old.first())
        val removed = mutableListOf<String>()
        var cursor = if (prepend) 1 else 0
        for (song in old) {
            if (next.getOrNull(cursor) === song) {
                cursor++
            } else {
                payloads.retire(song)
                removed.add(song.key)
            }
        }
        removed.chunked(500).forEach { dao.remove(group, it) }
        if (cursor == next.size && !prepend) return next
        val indices = when {
            prepend -> 0..0
            recent -> next.indices.reversed()
            else -> cursor until next.size
        }
        val result = next.toMutableList()
        insertTracks(group, indices, next::get) { index, song -> result[index] = song }
        return result
    }

    private suspend fun syncSubjects(old: List<SavedSubject>, next: List<SavedSubject>) {
        if (old === next) return
        val keys = old.mapTo(HashSet()) { it.key }
        val removed = keys - next.mapTo(HashSet()) { it.key }
        removed.chunked(500).forEach { dao.removeSubjects(it) }
        val added = next.filter { it.key !in keys }
        if (added.isEmpty()) return
        // A manual favorite is prepended, MusicFree imports are appended.
        var position = if (old.isNotEmpty() && next.first().key !in keys)
            dao.firstSubjectPosition() - added.size + 1 else dao.nextSubjectPosition()
        added.chunked(100).forEach { batch ->
            dao.saveSubjects(batch.map {
                val payload = it.data.toString()
                require(payload.length.toLong() + it.key.length + it.pluginId.length + it.kind.length +
                    it.sourceName.length + it.legacyDisambiguator.length <= PAYLOAD_WINDOW) { "收藏信息过大，无法安全保存" }
                SubjectRow(it.key, position++, it.pluginId, it.kind, it.sourceName, it.legacyDisambiguator, payload)
            })
        }
    }

    private suspend fun syncListens(old: List<ListenedTrack>, next: List<ListenedTrack>): List<ListenedTrack> {
        if (old === next) return old
        if (old.isEmpty()) {
            val result = next.toMutableList()
            insertTracks(LISTENS, next.indices, { next[it].song }, next::get) { index, song ->
                result[index] = next[index].copy(song = song)
            }
            return result
        }
        val previous = old.associateBy { it.song.key }
        val keep = next.mapTo(HashSet()) { it.song.key }
        val last = next.lastOrNull()?.song?.key
        val removed = previous.keys.filter { it !in keep || it == last }
        removed.forEach { payloads.retire(previous.getValue(it).song) }
        removed.chunked(500).forEach { dao.remove(LISTENS, it) }
        val added = mutableListOf<Int>()
        val result = next.toMutableList()
        next.forEachIndexed { index, track ->
            val key = track.song.key
            val prior = previous[key]
            when {
                prior == null || key == last -> added.add(index)
                prior.days != track.days -> dao.pruneDays(key, track.days.encodeDays())
                else -> result[index] = prior
            }
        }
        var position = dao.nextPosition(LISTENS)
        added.chunked(100).forEach { batch ->
            val rows = batch.map { next[it].song.row(LISTENS, position++, next[it]) }
            val ids = dao.insert(rows)
            batch.forEachIndexed { i, index ->
                result[index] = next[index].copy(song = stored(rows[i].info, ids[i], rows[i].payload))
            }
        }
        return result
    }

    private suspend fun update(old: LibraryState, next: LibraryState): LibraryState {
        val playlists = if (old.playlists === next.playlists) old.playlists else {
            val previous = old.playlists.associateBy { it.id }
            val keep = next.playlists.mapTo(HashSet()) { it.id }
            for (id in previous.keys - keep) {
                previous.getValue(id).songs.forEach(payloads::retire)
                dao.removeCollection(playlist(id))
                dao.deletePlaylist(id)
            }
            next.playlists.map { list ->
                val prior = previous[list.id]
                if (prior === list) return@map list
                require(list.id.length.toLong() + list.name.length + list.platform.length + list.artwork.length <= PAYLOAD_WINDOW) {
                    "歌单信息过大，无法安全保存"
                }
                if (prior == null) dao.create(PlaylistRow(list.id, list.name, list.platform, list.artwork))
                else if (prior.name != list.name) dao.rename(list.id, list.name)
                list.copy(songs = syncSongs(playlist(list.id), prior?.songs.orEmpty(), list.songs))
            }
        }
        syncSubjects(old.subjects, next.subjects)
        return next.copy(
            favorites = syncSongs(FAVORITES, old.favorites, next.favorites),
            recent = syncSongs(RECENT, old.recent, next.recent),
            playlists = playlists,
            listens = syncListens(old.listens, next.listens),
        )
    }
}
