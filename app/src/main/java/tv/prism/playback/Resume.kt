package tv.prism.playback

import android.content.Context
import android.util.AtomicFile
import android.util.JsonReader
import android.util.JsonToken
import android.util.JsonWriter
import tv.prism.library.readValue
import tv.prism.library.writeJson
import tv.prism.library.toLibraryJson
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import tv.prism.library.Song
import tv.prism.library.forEachWithPayload

data class PlaybackResume(
    val songs: List<Song>,
    val index: Int,
    val position: Long,
    val radio: Boolean = false,
    val radioRecent: List<String> = emptyList(),
    val shuffleOrder: List<Int> = emptyList(),
    val finished: Boolean = false,
    val personalRadar: PersonalRadarSession? = null,
    val collectionId: String = "",
)

/** Last queue and position, so the next launch can put the needle back down where it stopped. */
class ResumeStore(context: Context) {
    private val file = AtomicFile(File(context.filesDir, "playback-resume.json"))

    fun read(): PlaybackResume? =
        synchronized(fileLock) {
            runCatching {
                val root = JSONObject()
                val entries = mutableListOf<Pair<Int, Song>>()
                var count = 0
                file.openRead().bufferedReader().use { input ->
                    val json = JsonReader(input)
                    json.beginObject()
                    while (json.hasNext()) {
                        val name = json.nextName()
                        if (name != "queue") {
                            root.put(name, json.readValue())
                            continue
                        }
                        json.beginArray()
                        while (json.hasNext()) {
                            val oldIndex = count++
                            val entry = json.readValue() as? JSONObject ?: continue
                            val pluginId = (entry.opt("pluginId") as? String)?.takeIf { it.isNotBlank() } ?: continue
                            val data = entry.optJSONObject("data")?.takeIf { it.length() > 0 } ?: continue
                            entries.add(oldIndex to Song(pluginId, data, entry.optString("sourceName"), entry.optString("legacyKey")))
                        }
                        json.endArray()
                    }
                    json.endObject()
                    check(json.peek() == JsonToken.END_DOCUMENT)
                }
                if (entries.isEmpty()) return@runCatching null
                val remapped = entries.withIndex().associate { (index, entry) -> entry.first to index }
                val savedIndex = root.optInt("index", 0).coerceIn(0, count - 1)
                val current = remapped[savedIndex]
                val index = current ?: entries.indexOfFirst { it.first > savedIndex }.takeIf { it >= 0 } ?: entries.lastIndex
                val recent = root.optJSONArray("radioRecent") ?: JSONArray()
                val order = root.optJSONArray("shuffleOrder") ?: JSONArray()
                val shuffle = (0 until minOf(order.length(), MAX))
                    .mapNotNull { remapped[order.optInt(it, -1)] }.distinct()
                val isRadio = root.optBoolean("radio")
                val radarObj = if (isRadio) null else root.optJSONObject("personalRadar")
                val restoredRadar = radarObj?.let { obj ->
                    val pid = obj.optString("pluginId").trim()
                    val nextPage = obj.optInt("nextPage", 0)
                    if (pid.isNotBlank() && nextPage >= 1) {
                        PersonalRadarSession(
                            pluginId = pid,
                            revision = "",
                            nextPage = nextPage,
                            hasMore = obj.optBoolean("hasMore", true),
                            sourceName = obj.optString("sourceName"),
                        )
                    } else null
                }
                PlaybackResume(
                    entries.map { it.second }, index,
                    if (current != null) root.optLong("position", 0L).coerceAtLeast(0L) else 0L,
                    isRadio,
                    (0 until minOf(recent.length(), 80)).mapNotNull { recent.opt(it) as? String },
                    shuffle.takeIf { it.size == entries.size }.orEmpty(),
                    current != null && root.optBoolean("finished"),
                    personalRadar = restoredRadar,
                    collectionId = if (isRadio || restoredRadar != null) "" else root.optString("collectionId"),
                )
            }.getOrNull()
        }

    internal fun enqueueWrite(resume: PlaybackResume) {
        writer.launch {
            val sig = buildSignature(
                resume.songs,
                resume.index,
                resume.position,
                resume.radio,
                resume.radioRecent,
                resume.shuffleOrder,
                resume.finished,
                resume.personalRadar,
                resume.collectionId,
            )
            synchronized(fileLock) {
                if (sig == lastPeriodicSignature && (resume.songs.isEmpty() == !file.baseFile.exists())) {
                    return@launch
                }
            }
            write(
                resume.songs,
                resume.index,
                resume.position,
                resume.radio,
                resume.radioRecent,
                resume.shuffleOrder,
                resume.finished,
                resume.personalRadar,
                resume.collectionId,
            )
        }
    }

    private fun buildSignature(
        songs: List<Song>,
        index: Int,
        position: Long,
        radio: Boolean,
        radioRecent: List<String>,
        shuffleOrder: List<Int>,
        finished: Boolean,
        personalRadar: PersonalRadarSession? = null,
        collectionId: String = "",
    ): String {
        if (songs.isEmpty()) return "empty"
        val currentKey = songs.getOrNull(index)?.key.orEmpty()
        var queueHash = 1125899906842597L
        for (i in songs.indices) {
            val s = songs[i]
            queueHash = 31L * queueHash + s.key.hashCode()
            queueHash = 31L * queueHash + s.sourceName.hashCode()
        }
        var recentHash = 1L
        val recentStart = (radioRecent.size - 80).coerceAtLeast(0)
        for (i in recentStart until radioRecent.size) {
            recentHash = 31L * recentHash + radioRecent[i].hashCode()
        }
        val radarSig = if (!radio && personalRadar != null) {
            "${personalRadar.pluginId}:${personalRadar.nextPage}:${personalRadar.hasMore}:${personalRadar.sourceName}"
        } else ""
        return "${songs.size}|$index|$currentKey|$queueHash|${position.coerceAtLeast(0L)}|$radio|$finished|${radioRecent.size}|$recentHash|${shuffleOrder.hashCode()}|$radarSig|$collectionId"
    }

    fun write(
        songs: List<Song>,
        index: Int,
        position: Long,
        radio: Boolean = false,
        radioRecent: List<String> = emptyList(),
        shuffleOrder: List<Int> = emptyList(),
        finished: Boolean = false,
    ) = writeInternal(songs, index, position, radio, radioRecent, shuffleOrder, finished, null)

    internal fun write(
        songs: List<Song>,
        index: Int,
        position: Long,
        radio: Boolean = false,
        radioRecent: List<String> = emptyList(),
        shuffleOrder: List<Int> = emptyList(),
        finished: Boolean = false,
        personalRadar: PersonalRadarSession? = null,
        collectionId: String = "",
    ) = writeInternal(songs, index, position, radio, radioRecent, shuffleOrder, finished, personalRadar, collectionId)

    private fun writeInternal(
        songs: List<Song>,
        index: Int,
        position: Long,
        radio: Boolean = false,
        radioRecent: List<String> = emptyList(),
        shuffleOrder: List<Int> = emptyList(),
        finished: Boolean = false,
        personalRadar: PersonalRadarSession? = null,
        collectionId: String = "",
    ) {
        synchronized(fileLock) {
            runCatching {
                val nextSignature = buildSignature(songs, index, position, radio, radioRecent, shuffleOrder, finished, personalRadar, collectionId)
                if (songs.isEmpty()) {
                    file.delete()
                    if (!file.baseFile.exists()) {
                        lastPeriodicSignature = nextSignature
                    }
                    return@runCatching
                }
                /* A resume point only needs the neighbourhood of the current track; an enormous
                imported sheet would otherwise be rewritten on every save. Use playback order
                for this window, then retain source order within the saved subset. */
                val current = index.coerceIn(0, songs.lastIndex.coerceAtLeast(0))
                val shuffled =
                    shuffleOrder.size == songs.size &&
                        shuffleOrder.toSet().size == songs.size &&
                        shuffleOrder.all { it in songs.indices }
                val order = if (shuffled) shuffleOrder else songs.indices.toList()
                val cursor = order.indexOf(current).coerceAtLeast(0)
                val start =
                    (cursor - MAX / 2)
                        .coerceAtLeast(0)
                        .coerceAtMost((songs.size - MAX).coerceAtLeast(0))
                val retained = order.drop(start).take(MAX).sorted()
                val remapped = retained.withIndex().associate { it.value to it.index }
                val savedOrder = if (shuffled) order.mapNotNull { remapped[it] } else emptyList()
                val root =
                    JSONObject()
                        .put("index", remapped[current] ?: 0)
                        .put("position", position.coerceAtLeast(0L))
                        .put("radio", radio)
                        .put("finished", finished)
                        .put("radioRecent", JSONArray(radioRecent.takeLast(80)))
                        .put("shuffleOrder", JSONArray(savedOrder))
                        .apply {
                            // A cropped queue no longer has the original collection's slot indices or end.
                            if (collectionId.isNotBlank() && retained.size == songs.size) put("collectionId", collectionId)
                            if (!radio && personalRadar != null) {
                                put(
                                    "personalRadar",
                                    JSONObject()
                                        .put("pluginId", personalRadar.pluginId)
                                        .put("nextPage", personalRadar.nextPage)
                                        .put("hasMore", personalRadar.hasMore)
                                        .put("sourceName", personalRadar.sourceName),
                                )
                            }
                        }
                val stream = file.startWrite()
                try {
                    val writer = JsonWriter(stream.bufferedWriter())
                    writer.beginObject()
                    root.keys().forEach { name -> writer.name(name).writeJson(root.get(name)) }
                    writer.name("queue").beginArray()
                    retained.map { songs[it] }.forEachWithPayload { song, item ->
                        writer.writeJson(song.toLibraryJson(item))
                    }
                    writer.endArray().endObject()
                    writer.flush()
                    file.finishWrite(stream)
                    lastPeriodicSignature = nextSignature
                } catch (e: Exception) {
                    file.failWrite(stream)
                    throw e
                }
            }
        }
    }

    private var lastPeriodicSignature: String? = null

    companion object {
        private const val MAX = 300
        private val fileLock = Any()

        // Outlives an Activity rotation so the last snapshot still reaches disk.
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        private val writer = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    }
}
