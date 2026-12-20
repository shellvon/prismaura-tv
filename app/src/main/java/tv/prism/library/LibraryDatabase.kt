package tv.prism.library

import android.content.Context
import android.util.AtomicFile
import java.util.UUID
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import org.json.JSONObject
import java.io.File

// A song can carry different plugin data in two playlists. Identity is local to a collection.
@Entity(tableName = "tracks", indices = [Index("collection", "songKey", unique = true), Index("collection", "position", unique = true)])
internal data class TrackRow(
    val collection: String?,
    @Embedded val info: TrackInfo,
    val payload: ByteArray,
    @PrimaryKey(autoGenerate = true) val rowId: Long = 0,
)

internal data class TrackInfo(
    val songKey: String,
    val position: Long,
    val pluginId: String,
    val sourceName: String,
    val legacyKey: String,
    @Embedded val summary: TrackSummary,
    val days: String? = null,
    val lastPlayed: Long? = null,
    val pinKeys: String? = null,
)

internal data class TrackEntry(val rowId: Long, @Embedded val info: TrackInfo)
internal data class TrackBytes(val rowId: Long, val payload: ByteArray?, val size: Int)

// CursorWindow must fit a whole result row. Read larger BLOBs in byte ranges.
internal const val PAYLOAD_WINDOW = 256 * 1024
private const val PAYLOAD_SELECT = "SELECT rowId, length(payload) AS size, " +
    "CASE WHEN length(payload) <= $PAYLOAD_WINDOW THEN payload END AS payload FROM tracks "


@Entity(tableName = "playlists", indices = [Index("playlistId", unique = true)])
internal data class PlaylistRow(
    val playlistId: String,
    val name: String,
    val platform: String,
    val artwork: String,
    @PrimaryKey(autoGenerate = true) val position: Long = 0,
)

@Entity(tableName = "subjects")
internal data class SubjectRow(
    @PrimaryKey val subjectKey: String,
    val position: Long,
    val pluginId: String,
    val kind: String,
    val sourceName: String,
    val legacyKey: String,
    val payload: String,
)

// Empty is a valid, already migrated library. Never infer migration state from row counts.
@Entity(tableName = "library_metadata")
internal data class LibraryMetadata(@PrimaryKey val id: Int = 1, val restoreToken: String? = null)

@Dao
internal interface LibraryDao {
    @Query("SELECT EXISTS(SELECT 1 FROM library_metadata WHERE id = 1)")
    suspend fun initialized(): Boolean
    @Query("SELECT restoreToken FROM library_metadata WHERE id = 1") suspend fun restoreToken(): String?
    @Query("UPDATE library_metadata SET restoreToken = :token WHERE id = 1") suspend fun markRestore(token: String)
    @Insert suspend fun markInitialized(metadata: LibraryMetadata)

    @Query("SELECT * FROM playlists ORDER BY position") suspend fun playlists(): List<PlaylistRow>
    @Insert suspend fun create(row: PlaylistRow)
    @Query("UPDATE playlists SET name = :name WHERE playlistId = :id") suspend fun rename(id: String, name: String)
    @Query("DELETE FROM playlists WHERE playlistId = :id") suspend fun deletePlaylist(id: String)
    @Query("DELETE FROM playlists") suspend fun clearPlaylists()

    @Query("SELECT * FROM subjects ORDER BY position") suspend fun subjects(): List<SubjectRow>
    @Query("SELECT COALESCE(MIN(position), 0) - 1 FROM subjects") suspend fun firstSubjectPosition(): Long
    @Query("SELECT COALESCE(MAX(position), 0) + 1 FROM subjects") suspend fun nextSubjectPosition(): Long
    @Insert suspend fun saveSubjects(rows: List<SubjectRow>)
    @Query("DELETE FROM subjects WHERE subjectKey IN (:keys)") suspend fun removeSubjects(keys: List<String>)
    @Query("DELETE FROM subjects") suspend fun clearSubjects()

    @Query("SELECT rowId, songKey, position, pluginId, sourceName, legacyKey, days, lastPlayed, pinKeys, " +
        "title, artist, album, artwork, artistId, artistArtwork, durationSeconds, details " +
        "FROM tracks WHERE collection = :collection AND position > :after ORDER BY position LIMIT 100")
    suspend fun page(collection: String, after: Long): List<TrackEntry>
    @Query(PAYLOAD_SELECT + "WHERE rowId = :id") suspend fun payload(id: Long): TrackBytes?
    @Query(PAYLOAD_SELECT + "WHERE rowId IN (:ids)") fun batch(ids: List<Long>): List<TrackBytes>
    @Query("SELECT substr(payload, :start, $PAYLOAD_WINDOW) FROM tracks WHERE rowId = :id")
    suspend fun part(id: Long, start: Int): ByteArray
    @Query("SELECT substr(payload, :start, $PAYLOAD_WINDOW) FROM tracks WHERE rowId = :id")
    fun partBlocking(id: Long, start: Int): ByteArray
    @Query("UPDATE tracks SET pinKeys = :keys WHERE rowId = :id") suspend fun savePins(id: Long, keys: String)
    @Query("SELECT COALESCE(MAX(position), 0) + 1 FROM tracks WHERE collection = :collection")
    suspend fun nextPosition(collection: String): Long
    @Insert suspend fun insert(rows: List<TrackRow>): List<Long>
    @Query("UPDATE tracks SET collection = NULL WHERE collection = :collection AND songKey IN (:keys)")
    suspend fun remove(collection: String, keys: List<String>)
    @Query("UPDATE tracks SET days = :days WHERE collection = 'listens' AND songKey = :key")
    suspend fun pruneDays(key: String, days: String)
    @Query("UPDATE tracks SET collection = NULL WHERE collection = :collection") suspend fun removeCollection(collection: String)
    @Query("UPDATE tracks SET collection = NULL WHERE collection IS NOT NULL") suspend fun clearTracks()
    @Query("DELETE FROM tracks WHERE collection IS NULL") suspend fun purgeOnStartup()
    @Query("DELETE FROM tracks WHERE collection IS NULL AND rowId IN (:ids)") suspend fun purge(ids: List<Long>)
}

@Database(entities = [TrackRow::class, PlaylistRow::class, SubjectRow::class, LibraryMetadata::class], version = 3)
internal abstract class LibraryDatabase : RoomDatabase() {
    abstract fun library(): LibraryDao

    companion object {
        private fun active(context: Context) = AtomicFile(File(context.filesDir, "library.active"))

        fun recoveryName(context: Context): String? = readBackupFile(active(context))?.let {
            "music-library-${UUID.fromString(it.toString(Charsets.UTF_8))}.db"
        }

        // Only called after explicit restore confirmation. The damaged database and its
        // sidecars remain together, with their original names, for offline recovery.
        fun selectFreshDatabase(context: Context) {
            val id = UUID.randomUUID().toString()
            active(context).writeVerified { it.write(id.toByteArray()) }
            check(recoveryName(context) == "music-library-$id.db")
        }

        fun open(context: Context, helper: LibraryOpenHelper = LibraryOpenHelper()): LibraryDatabase {
            val path = File(context.filesDir, recoveryName(context) ?: "music-library.db").absolutePath
            return Room.databaseBuilder(context.applicationContext, LibraryDatabase::class.java, path)
                .openHelperFactory(helper)
                .addMigrations(ADD_TRACK_REFERENCES, ADD_RECOVERY_STATE)
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                .build()
        }
    }
}

// Upgrade the first Room layout without building an in-memory copy of the library.
private val ADD_TRACK_REFERENCES = object : Migration(1, 2) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE tracks RENAME TO tracks_v1")
        connection.execSQL("""CREATE TABLE tracks (
            rowId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, collection TEXT, songKey TEXT NOT NULL,
            position INTEGER NOT NULL, pluginId TEXT NOT NULL, sourceName TEXT NOT NULL, legacyKey TEXT NOT NULL,
            payload BLOB NOT NULL, days TEXT, lastPlayed INTEGER, title TEXT NOT NULL, artist TEXT NOT NULL,
            album TEXT NOT NULL, artwork TEXT NOT NULL, artistId TEXT NOT NULL, artistArtwork TEXT NOT NULL,
            durationSeconds REAL NOT NULL, details TEXT NOT NULL)""")
        connection.execSQL("""INSERT INTO tracks SELECT rowid, collection, songKey, position, pluginId,
            sourceName, legacyKey, payload, days, lastPlayed, title, artist, album, artwork, artistId,
            artistArtwork, durationSeconds, '{}' FROM tracks_v1""")
        connection.prepare("SELECT rowid, length(payload) FROM tracks_v1").use { rows ->
            connection.prepare("UPDATE tracks SET details = ? WHERE rowId = ?").use { update ->
                while (rows.step()) {
                    update.bindText(1, trackDetails(JSONObject(connection.readPayload(rows.getLong(0), rows.getLong(1).toInt()).toString(Charsets.UTF_8))))
                    update.bindLong(2, rows.getLong(0))
                    update.step()
                    update.reset()
                }
            }
        }
        connection.execSQL("DROP TABLE tracks_v1")
        connection.execSQL("CREATE UNIQUE INDEX index_tracks_collection_songKey ON tracks(collection, songKey)")
        connection.execSQL("CREATE UNIQUE INDEX index_tracks_collection_position ON tracks(collection, position)")
    }
}

private fun SQLiteConnection.readPayload(id: Long, size: Int): ByteArray =
    prepare("SELECT substr(payload, ?, $PAYLOAD_WINDOW) FROM tracks WHERE rowId = ?").use { statement ->
        readParts(size) { start ->
            statement.reset()
            statement.bindLong(1, start.toLong())
            statement.bindLong(2, id)
            check(statement.step())
            statement.getBlob(0)
        }
    }

internal inline fun readParts(size: Int, part: (Int) -> ByteArray): ByteArray {
    val result = ByteArray(size)
    var offset = 0
    while (offset < size) {
        val bytes = part(offset + 1) // SQLite substr is one-based.
        check(bytes.size == minOf(PAYLOAD_WINDOW, size - offset)) { "曲目数据不完整" }
        bytes.copyInto(result, offset)
        offset += bytes.size
    }
    return result
}

private val ADD_RECOVERY_STATE = object : Migration(2, 3) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE tracks ADD COLUMN pinKeys TEXT")
        connection.execSQL("ALTER TABLE library_metadata ADD COLUMN restoreToken TEXT")
        // Older snapshots used the entire JSON as the key of an item without an id.
        connection.prepare("""SELECT rowId, length(payload), pluginId, legacyKey FROM tracks
            WHERE substr(songKey, length(pluginId)+2, 1) = '{' """).use { rows ->
            connection.prepare("UPDATE tracks SET songKey = ? WHERE rowId = ?").use { update ->
                while (rows.step()) {
                    val id = rows.getLong(0)
                    val bytes = connection.readPayload(id, rows.getLong(1).toInt())
                    val data = JSONObject(bytes.toString(Charsets.UTF_8))
                    val key = Song(rows.getText(2), data, legacyDisambiguator = rows.getText(3)).key
                    update.bindText(1, key)
                    update.bindLong(2, id)
                    update.step()
                    update.reset()
                }
            }
        }
    }
}
