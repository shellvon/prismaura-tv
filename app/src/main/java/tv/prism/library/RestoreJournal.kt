package tv.prism.library

import android.content.Context
import android.content.SharedPreferences
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import android.util.JsonReader
import android.util.JsonWriter
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

// The Room transaction is the commit point. Plugin scripts are immutable and PluginStorage
// retains the previous files until that transaction returns. Save the old index and affected
// preferences before the first write, so process death can be handled like an exception.
internal class RestoreJournal(private val context: Context) {
    private val file = AtomicFile(File(context.filesDir, "restore.pending"))
    val token = UUID.randomUUID().toString()

    private fun exists() = file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()

    fun prepare(previousIndex: ByteArray?, preferences: Map<String, SharedPreferences>) {
        check(!exists()) { "上次恢复未完成，请重启应用" }
        file.writeVerified { out ->
            out.writeUTF(token)
            out.writeInt(previousIndex?.size ?: -1)
            if (previousIndex != null) out.write(previousIndex)
            val json = JsonWriter(out.bufferedWriter())
            json.beginObject()
            for ((name, prefs) in preferences) {
                json.name(name).beginObject()
                for ((key, value) in prefs.all) {
                    json.name(key).beginArray()
                    when (value) {
                        is Boolean -> json.value("boolean").value(value)
                        is Int -> json.value("int").value(value.toLong())
                        is Long -> json.value("long").value(value.toString())
                        is Float -> json.value("float").value(value.toString())
                        is String -> json.value("string").value(value)
                        is Set<*> -> {
                            json.value("set").beginArray()
                            value.forEach { json.value(it as String) }
                            json.endArray()
                        }
                        else -> error("无法备份原设置")
                    }
                    json.endArray()
                }
                json.endObject()
            }
            json.endObject()
            json.flush()
        }
    }

    fun finish() = file.delete()

    internal fun recover() {
        // A crash while preparing the journal precedes every external mutation.
        File(file.baseFile.path + ".preparing").delete()
        if (!exists()) return
        DataInputStream(file.openRead().buffered()).use { input ->
            val expected = input.readUTF()
            val committed = runBlocking(Dispatchers.IO) {
                val db = LibraryDatabase.open(context)
                try { db.library().restoreToken() == expected } finally { db.close() }
            }
            if (!committed) {
                val index = AtomicFile(File(context.filesDir, "plugins.json"))
                val size = input.readInt()
                if (size == -1) {
                    index.delete()
                    check(readBackupFile(index) == null)
                } else {
                    require(size >= 0 && size <= file.baseFile.length())
                    val bytes = ByteArray(size).also(input::readFully)
                    index.writeVerified { it.write(bytes) }
                }
                val json = JsonReader(input.bufferedReader())
                json.beginObject()
                while (json.hasNext()) {
                    val prefs = context.getSharedPreferences(json.nextName(), Context.MODE_PRIVATE)
                    val edit = prefs.edit().clear()
                    json.beginObject()
                    while (json.hasNext()) {
                        val key = json.nextName()
                        json.beginArray()
                        when (json.nextString()) {
                            "boolean" -> edit.putBoolean(key, json.nextBoolean())
                            "int" -> edit.putInt(key, json.nextInt())
                            "long" -> edit.putLong(key, json.nextString().toLong())
                            "float" -> edit.putFloat(key, json.nextString().toFloat())
                            "string" -> edit.putString(key, json.nextString())
                            "set" -> {
                                val set = mutableSetOf<String>()
                                json.beginArray()
                                while (json.hasNext()) set.add(json.nextString())
                                json.endArray()
                                edit.putStringSet(key, set)
                            }
                            else -> error("无法读取原设置")
                        }
                        json.endArray()
                    }
                    json.endObject()
                    check(edit.commit()) { "恢复原设置失败" }
                }
                json.endObject()
            }
        }
        finish()
    }

    companion object {
        // The Activity and WorkManager can race to be the first main-process reader.
        @Volatile private var ready = false
        @Synchronized fun beforeFirstRead(context: Context) {
            if (ready) return
            RestoreJournal(context.applicationContext).recover()
            ready = true
        }
    }
}

// Older Android AtomicFile versions can expose a partial first write. Publish a fully
// synced file with a same-directory rename, then sync the directory before proceeding.
internal inline fun AtomicFile.writeVerified(write: (DataOutputStream) -> Unit) {
    val temp = File(baseFile.path + ".preparing")
    try {
        FileOutputStream(temp).use { stream ->
            val out = DataOutputStream(stream.buffered())
            write(out)
            out.flush()
            stream.fd.sync()
        }
        Os.rename(temp.path, baseFile.path)
        val directory = Os.open(baseFile.parent, OsConstants.O_RDONLY, 0)
        try { Os.fsync(directory) } finally { Os.close(directory) }
    } finally {
        temp.delete()
    }
}
