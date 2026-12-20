package tv.prism.sources

import android.content.Context
import android.content.SharedPreferences
import tv.prism.library.RestoreJournal
import android.util.AtomicFile
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import tv.prism.library.readBackupFile

/** The index is atomic; installed scripts are immutable, content-addressed files. */
internal class PluginStorage(context: Context) {
    private val index = AtomicFile(File(context.filesDir, "plugins.json"))
    private val directory = File(context.filesDir, "installed-plugin-sources")
    private val hashPattern = Regex("[0-9a-f]{64}")
    private data class SourceRef(val source: String, val hash: String)
    private var refs: Map<String, SourceRef> = emptyMap()

    fun read(): JSONObject? {
        val raw = readBackupFile(index) ?: return null
        val root = JSONObject(raw.toString(Charsets.UTF_8))
        val plugins = root.optJSONArray("plugins") ?: return root
        val loaded = mutableMapOf<String, SourceRef>()
        for (i in 0 until plugins.length()) {
            val plugin = plugins.getJSONObject(i)
            if (!plugin.has("sourceSha256")) continue // Older installations store source inline.
            val hash = plugin.getString("sourceSha256")
            val source = readSource(hash)
            plugin.put("source", source).remove("sourceSha256")
            loaded[plugin.getString("id")] = SourceRef(source, hash)
        }
        refs = loaded
        return root
    }

    private fun sourceFile(hash: String): File {
        require(hashPattern.matches(hash)) { "插件源码标识无效" }
        return File(directory, "$hash.js")
    }

    private fun readSource(hash: String): String {
        val bytes = readBackupFile(AtomicFile(sourceFile(hash))) ?: error("插件源码缺失")
        require(bytes.size <= Plugins.MAX_SCRIPT && PluginSources.digest(bytes) == hash) { "插件源码校验失败" }
        return bytes.toString(Charsets.UTF_8)
    }

    private fun saveSource(source: String): String {
        val bytes = source.toByteArray(Charsets.UTF_8)
        require(bytes.size <= Plugins.MAX_SCRIPT) { "插件文件过大" }
        val hash = PluginSources.digest(bytes)
        val target = AtomicFile(sourceFile(hash))
        if (readBackupFile(target)?.let { it.contentEquals(bytes) } == true) return hash
        check(directory.isDirectory || directory.mkdirs()) { "无法保存插件源码" }
        val output = target.startWrite()
        try {
            output.write(bytes)
            target.finishWrite(output)
        } catch (failure: Exception) {
            target.failWrite(output)
            throw failure
        }
        check(readBackupFile(target)?.contentEquals(bytes) == true) { "无法保存插件源码" }
        return hash
    }

    private fun prepare(state: PluginsState): Pair<ByteArray, Map<String, SourceRef>> {
        val updated = mutableMapOf<String, SourceRef>()
        val plugins = JSONArray()
        state.plugins.forEach { plugin ->
            require(plugin.id !in updated) { "音源标识重复" }
            val hash = refs[plugin.id]?.takeIf {
                it.source === plugin.source && sourceFile(it.hash).isFile
            }?.hash ?: saveSource(plugin.source)
            updated[plugin.id] = SourceRef(plugin.source, hash)
            plugins.put(JSONObject().put("id", plugin.id).put("url", plugin.url).put("sourceSha256", hash)
                .put("metadata", plugin.metadata).put("variables", plugin.variables)
                .put("enabled", plugin.enabled).put("origin", plugin.origin).put("pinnedVersion", plugin.pinnedVersion))
        }
        val removed = JSONObject().apply { state.removed.forEach { (url, id) -> put(url, id) } }
        val root = JSONObject().put("plugins", plugins).put("subscriptions", JSONArray(state.subscriptions))
            .put("removed", removed).put("subscriptionDescriptions", JSONObject(state.subscriptionDescriptions))
        return root.toString().toByteArray(Charsets.UTF_8) to updated
    }

    private fun writeIndex(bytes: ByteArray) {
        val stream = index.startWrite()
        try {
            stream.write(bytes)
            index.finishWrite(stream)
        } catch (failure: Exception) {
            index.failWrite(stream)
            throw failure
        }
        // AtomicFile may only log a failed rename, so verify the committed index.
        check(readBackupFile(index)?.contentEquals(bytes) == true) { "无法保存插件索引" }
    }

    private fun rollback(previous: ByteArray?, previousRefs: Map<String, SourceRef>, indexAttempted: Boolean, failure: Exception): Nothing {
        if (indexAttempted) {
            runCatching {
                if (previous == null) {
                    index.delete()
                    check(readBackupFile(index) == null) { "无法撤销插件索引写入" }
                } else writeIndex(previous)
            }.exceptionOrNull()?.let { failure.addSuppressed(it) }
        }
        refs = previousRefs
        throw failure
    }

    fun write(state: PluginsState) {
        val previous = readBackupFile(index)
        val previousRefs = refs
        var indexAttempted = false
        try {
            val (bytes, updated) = prepare(state)
            indexAttempted = true
            writeIndex(bytes)
            refs = updated
        } catch (failure: Exception) {
            rollback(previous, previousRefs, indexAttempted, failure)
        }
        pruneUnusedSources()
    }

    suspend fun replace(
        state: PluginsState, journal: RestoreJournal, preferences: Map<String, SharedPreferences>,
        afterWrite: suspend () -> Unit,
    ) {
        val previous = readBackupFile(index)
        val previousRefs = refs
        val (bytes, updated) = prepare(state)
        journal.prepare(previous, preferences)
        try {
            writeIndex(bytes)
            refs = updated
            afterWrite()
        } catch (failure: Exception) {
            try {
                rollback(previous, previousRefs, true, failure)
            } finally {
                if (failure.suppressed.isEmpty()) journal.finish()
            }
        }
        journal.finish()
        pruneUnusedSources()
    }

    private fun pruneUnusedSources() {
        val active = refs.values.mapTo(hashSetOf()) { it.hash }
        directory.listFiles()?.forEach { file ->
            if (file.extension == "js" && hashPattern.matches(file.nameWithoutExtension) && file.nameWithoutExtension !in active) {
                runCatching { AtomicFile(file).delete() }
            }
        }
    }
}
