package tv.prism.updates

import android.app.Activity
import android.content.Context
import tv.prism.ui.resolveDeviceProfile
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Looper
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import tv.prism.AppPreferences
import tv.prism.BuildConfig

internal data class AppRelease(
    val tag: String, val notes: String, val downloadUrl: String, val size: Long,
    val sha256: String, val pageUrl: String, val source: String,
    val manifest: String = "",
)
internal data class AppUpdateState(
    val release: AppRelease? = null, val message: String = "可检查新版本并查看更新说明",
    val checking: Boolean = false, val downloading: Boolean = false,
    val received: Long = 0, val total: Long = 0, val ready: AppRelease? = null, val skipped: Boolean = false,
    val downloadSource: String? = null,
    val remind: Boolean = true, val downloadFailed: Boolean = false,
    val bothSourcesFailed: Boolean = false,
    val upToDate: Boolean = false,
) {
    val busy get() = downloading || (checking && ready == null)
    val newerAvailable get() = ready != null && release != null && ready.tag != release.tag
}

/** Owns release metadata, network fallback, APK verification and the installer handoff. */
internal class AppUpdates(
    private val context: Context,
    private val repository: String = BuildConfig.UPDATE_REPOSITORY,
    private val mirrorBase: String = BuildConfig.UPDATE_MIRROR_BASE,
) {
    private val mutex = Mutex()
    private val prefs = context.getSharedPreferences(prefsName(repository, mirrorBase), Context.MODE_PRIVATE)
    private val http by lazy { OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.MINUTES).followSslRedirects(false).build() }
    @Volatile private var activeCall: Call? = null
    private val directory = File(context.cacheDir, "app-updates/downloads")
    private val apk = File(directory, APK_NAME)
    private val mutable = MutableStateFlow(AppUpdateState(remind = AppPreferences.safeBoolean(prefs, REMIND_PREFERENCE, true)))
    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == REMIND_PREFERENCE) syncFromPrefs()
    }
    val state: StateFlow<AppUpdateState> = mutable
    val releasePage get() = "https://github.com/$repository/releases/latest"
    private val githubMetadata get() = "https://api.github.com/repos/$repository/releases/latest"
    private val mirrorMetadata get() = mirrorBase.takeIf { it.isNotBlank() }?.let { "$it/latest.json" }

    init {
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
    }

    fun syncFromPrefs() {
        val remind = AppPreferences.safeBoolean(prefs, REMIND_PREFERENCE, true)
        mutable.update { if (it.remind == remind) it else it.copy(remind = remind) }
    }

    fun cancelNetwork() {
        val call = activeCall ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Thread({ runCatching { call.cancel() } }, "prism-update-cancel").apply { isDaemon = true }.start()
        } else {
            runCatching { call.cancel() }
        }
    }
    fun skip() {
        val release = mutable.value.release ?: return
        prefs.edit().putString("skip", release.tag).apply()
        mutable.update { current ->
            if (current.release?.tag != release.tag) current
            else current.copy(skipped = true, message = if (current.busy) current.message else "已跳过此版本")
        }
    }
    fun setRemind(value: Boolean) {
        prefs.edit().putBoolean(REMIND_PREFERENCE, value).apply()
        mutable.update { it.copy(remind = value) }
    }

    private fun rememberPackage(release: AppRelease) {
        prefs.edit().putString("ready_digest", release.sha256)
            .putString("ready_manifest", release.manifest).putString("ready_source", release.source).apply()
    }

    private fun forgetPackage() {
        apk.delete()
        prefs.edit().remove("ready_digest").remove("ready_manifest").remove("ready_source").apply()
    }

    // The HTTP cache can advance independently of the one verified APK on disk.
    private fun localPackage(cached: AppRelease?): AppRelease? {
        val raw = prefs.getString("ready_manifest", null)
        val local = if (raw == null) cached else runCatching {
            parse(JSONObject(raw), prefs.getString("ready_source", null) ?: return null)
        }.getOrNull()
        if (local == null || prefs.getString("ready_digest", null) != local.sha256) return null
        if (!apk.isFile || apk.length() != local.size ||
            (compareVersions(local.tag, BuildConfig.VERSION_NAME) ?: 0) <= 0) {
            forgetPackage()
            return null
        }
        if (raw == null) rememberPackage(local)
        return local
    }

    private fun availableUpdate(remote: AppRelease?, local: AppRelease?): AppUpdateState {
        val release = when {
            local == null -> remote
            remote != null && (compareVersions(remote.tag, local.tag) ?: 0) > 0 -> remote
            else -> local
        }
        return AppUpdateState(
            release = release,
            upToDate = release == null,
            message = when {
                release == null -> "当前已是最新版本"
                local == null -> "发现新版本 ${release.tag}"
                release == local -> "安装包已下载，可以安装"
                else -> "本地已有 ${local.tag}，可直接安装"
            },
            ready = local,
            skipped = release != null && prefs.getString("skip", "") == release.tag,
            remind = mutable.value.remind,
        )
    }

    suspend fun check(force: Boolean = false) = mutex.withLock {
        val now = System.currentTimeMillis()
        val last = prefs.getLong("attempt", 0)
        val useCache = !force && now >= last && now - last < DAY
        val cachedUrl = prefs.getString("last_url", "").orEmpty()
        val cachedSource = if (cachedUrl == githubMetadata) "GitHub" else "备用站"
        val cached = prefs.getString("body_${cachedUrl.hashCode()}", null)
            ?.let { runCatching { parse(JSONObject(it), cachedSource) }.getOrNull() }
        val local = localPackage(cached)
        val latest = cached?.takeIf { (compareVersions(it.tag, BuildConfig.VERSION_NAME) ?: 0) > 0 }
        val known = availableUpdate(latest, local)
        if (useCache) {
            if (cached != null || local != null) mutable.value = known
            return@withLock
        }
        prefs.edit().putLong("attempt", now).apply()
        mutable.value = known.copy(checking = true, upToDate = false, message = if (local != null) known.message else "正在检查更新…")
        try {
            var metadataUrl = githubMetadata
            var source = "GitHub"
            val root = try { metadata(metadataUrl) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                metadataUrl = mirrorMetadata ?: throw e; source = "备用站"
                if (local == null) mutable.value = mutable.value.copy(message = "正在尝试备用更新站…")
                metadata(metadataUrl)
            }
            val release = try { parse(root, source) } catch (e: Exception) {
                val mirror = mirrorMetadata
                if (source != "GitHub" || mirror == null) throw e
                currentCoroutineContext().ensureActive()
                metadataUrl = mirror; source = "备用站"
                parse(metadata(mirror), source)
            }
            prefs.edit().putString("last_url", metadataUrl).apply()
            val difference = compareVersions(release.tag, BuildConfig.VERSION_NAME) ?: error("发布版本号格式无效")
            mutable.value = availableUpdate(release.takeIf { difference > 0 }, local)
        } catch (e: CancellationException) {
            mutable.value = mutable.value.copy(checking = false, message = "已取消检查")
            throw e
        } catch (e: Exception) {
            val hint = if (resolveDeviceProfile(context).isHandset) "请稍后重试" else "可稍后重试或用手机下载"
            val message = if (mutable.value.ready != null) "检查更新失败，仍可安装已下载的版本"
                else "检查失败：${e.message ?: "网络不可用"}；$hint"
            mutable.value = mutable.value.copy(checking = false, message = message)
        } finally { activeCall = null }
    }

    private fun safeUrl(value: String): String {
        val url = value.toHttpUrlOrNull() ?: error("更新地址无效")
        val localPreview = BuildConfig.DEBUG && url.host in setOf("127.0.0.1", "localhost", "10.0.2.2")
        require((url.isHttps || localPreview) && url.username.isEmpty() && url.password.isEmpty()) { "更新地址必须使用 HTTPS" }
        return url.toString()
    }

    private suspend fun metadata(url: String): JSONObject = withContext(Dispatchers.IO) {
        val address = safeUrl(url)
        val key = address.hashCode().toString()
        val request = Request.Builder().url(address).header("Accept", "application/vnd.github+json")
            .header("User-Agent", "PrismAura/${BuildConfig.VERSION_NAME}")
        prefs.getString("etag_$key", null)?.let { request.header("If-None-Match", it) }
        val call = http.newCall(request.build()); call.timeout().timeout(12, TimeUnit.SECONDS); activeCall = call
        try {
            call.execute().use { response ->
                if (response.code == 304) {
                    val cached = prefs.getString("body_$key", null)?.let { runCatching { JSONObject(it) }.getOrNull() }
                    if (cached == null) {
                        prefs.edit().remove("etag_$key").remove("body_$key").apply()
                        throw IOException("更新缓存已失效，请重试")
                    }
                    return@withContext cached
                }
                if (!response.isSuccessful) throw IOException(when (response.code) {
                    404 -> "仓库或正式 Release 尚未发布"
                    403, 429 -> "更新服务暂时限流"
                    else -> "更新服务返回 HTTP ${response.code}"
                })
                safeUrl(response.request.url.toString())
                val body = response.body ?: throw IOException("更新信息为空")
                require(body.contentLength() <= MAX_METADATA) { "更新信息过大" }
                val bytes = body.byteStream().use { stream ->
                    val output = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = stream.read(buffer); if (count < 0) break
                        require(output.size() + count <= MAX_METADATA) { "更新信息过大" }
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray()
                }
                val raw = bytes.toString(Charsets.UTF_8)
                val result = JSONObject(raw)
                prefs.edit().putString("body_$key", raw).putString("etag_$key", response.header("ETag")).apply()
                result
            }
        } finally { activeCall = null }
    }

    internal fun parse(root: JSONObject, source: String): AppRelease {
        require(!root.optBoolean("draft") && !root.optBoolean("prerelease")) { "当前仅接收正式版" }
        val tag = root.optString("tag_name")
        require(tag.length <= 64 && tag.matches(Regex("v?\\d+\\.\\d+\\.\\d+(?:\\+[0-9A-Za-z.-]+)?"))) { "版本标签需为 v主.次.修订号" }
        val assets = root.optJSONArray("assets") ?: error("Release 没有 APK 附件")
        val apk = (0 until assets.length()).mapNotNull { assets.optJSONObject(it) }
            .firstOrNull { it.optString("name") == APK_NAME && it.optString("state", "uploaded") == "uploaded" }
            ?: error("Release 缺少 $APK_NAME")
        val digest = apk.optString("digest").removePrefix("sha256:").lowercase()
        require(digest.matches(Regex("[0-9a-f]{64}"))) { "APK 缺少有效 SHA-256 摘要" }
        val size = apk.optLong("size")
        require(size in 1..MAX_APK) { "APK 大小无效或超过 256 MiB" }
        val download = safeUrl(apk.optString("browser_download_url"))
        if (source == "GitHub") {
            val path = download.toHttpUrlOrNull()!!
            require(path.host == "github.com" && path.encodedPath.startsWith("/$repository/releases/download/")) { "APK 不属于配置的发布仓库" }
        }
        val page = root.optString("html_url").takeIf { it.isNotBlank() && it != "null" }
            ?.let { runCatching { safeUrl(it) }.getOrNull() } ?: releasePage
        val notes = root.optString("body").takeUnless { it == "null" }.orEmpty().take(16_000)
        val manifest = JSONObject().put("tag_name", tag).put("body", notes).put("html_url", page)
            .put("assets", org.json.JSONArray().put(apk)).toString()
        return AppRelease(tag, notes, download, size, digest, page, source, manifest)
    }

    val hasMirror get() = mirrorMetadata != null

    private fun downloadError(e: Exception): String = when {
        e is java.net.SocketTimeoutException || e.message == "timeout" -> "网络超时"
        e is java.net.UnknownHostException -> "无法解析域名"
        e is IOException && e.message?.contains("stream was reset") == true -> "连接中断"
        e is java.net.ConnectException -> "连接失败"
        e is javax.net.ssl.SSLException -> "安全连接失败"
        else -> e.message?.take(48) ?: "网络不可用"
    }

    private class CacheWriteFailure(cause: Exception) : IOException(cause)

    // Only wrap local operations. Network reads must remain eligible for fallback.
    private inline fun <T> writeCache(block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        throw CacheWriteFailure(e)
    } catch (e: SecurityException) {
        throw CacheWriteFailure(e)
    }

    suspend fun download(otherSource: Boolean = false) = mutex.withLock {
        val release = mutable.value.release ?: return@withLock
        if (mutable.value.ready != null && !mutable.value.newerAvailable) return@withLock
        val preferred = mutable.value.downloadSource ?: release.source
        val other = if (preferred == "GitHub") "备用站" else "GitHub"
        val sources = when {
            !hasMirror -> listOf("GitHub")
            otherSource -> listOf(other, preferred)
            else -> listOf(preferred, other)
        }
        val part = File(directory, "update.part")
        var firstFailure: String? = null
        var bothFailed = false
        var contentVerified = false
        try {
            writeCache { if (!directory.isDirectory && !directory.mkdirs()) throw IOException("无法创建更新缓存") }
            for (source in sources) {
                mutable.update { it.copy(downloading = true, downloadSource = source, downloadFailed = false, bothSourcesFailed = false,
                    received = 0, total = release.size,
                    message = firstFailure?.let { reason -> "$reason，正在切换到$source…" } ?: "正在从${source}下载…") }
                writeCache { if (part.exists() && !part.delete()) throw IOException("无法清理更新缓存") }
                try {
                    val candidate = if (source == release.source) release else {
                        val url = if (source == "GitHub") githubMetadata else requireNotNull(mirrorMetadata)
                        parse(metadata(url), source).also {
                            require(it.tag == release.tag && it.sha256 == release.sha256 && it.size == release.size) {
                                "版本、大小或摘要不一致，已停止下载"
                            }
                        }
                    }
                    transfer(candidate, part)
                    verifyDigest(part, release)
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (e is CacheWriteFailure) throw e
                    if (source == sources.last()) {
                        bothFailed = firstFailure != null
                        throw e
                    }
                    firstFailure = "$source：${downloadError(e)}"
                }
            }
            // Mirrors have the same digest. A different source cannot fix APK compatibility.
            contentVerified = true
            verifyCompatibility(part, release)
            writeCache { if (!part.renameTo(apk)) throw IOException("无法保存安装包") }
            rememberPackage(release)
            mutable.value = mutable.value.copy(downloading = false, ready = release, message = "下载与校验完成，可以安装")
        } catch (e: CancellationException) {
            mutable.value = mutable.value.copy(downloading = false, downloadSource = preferred, message = "已取消下载")
            throw e
        } catch (e: Exception) {
            mutable.update { state ->
                if (e is CacheWriteFailure) {
                    return@update state.copy(downloading = false, downloadSource = preferred,
                        downloadFailed = true, bothSourcesFailed = false,
                        message = "无法保存安装包，请检查设备存储空间后重试")
                }
                if (contentVerified) {
                    return@update state.copy(downloading = false, downloadSource = preferred,
                        downloadFailed = true, bothSourcesFailed = false,
                        message = "安装包校验失败：${e.message ?: "无法读取安装包"}")
                }
                val reason = "${state.downloadSource ?: release.source}：${downloadError(e)}"
                val failures = listOfNotNull(firstFailure, reason).joinToString("；")
                val hint = when {
                    !resolveDeviceProfile(context).isHandset -> "可重试或用手机下载"
                    hasMirror -> "请重试或切换下载源"
                    else -> "请重试"
                }
                val message = if (bothFailed) "两个下载源均失败\n$firstFailure · $reason"
                    else "下载失败：$failures；$hint"
                state.copy(downloading = false, downloadSource = preferred, downloadFailed = true,
                    bothSourcesFailed = bothFailed, message = message)
            }
        } finally { runCatching { part.delete() }; activeCall = null }
    }

    private suspend fun transfer(release: AppRelease, file: File) = withContext(Dispatchers.IO) {
        val call = http.newCall(Request.Builder().url(safeUrl(release.downloadUrl)).header("User-Agent", "PrismAura/${BuildConfig.VERSION_NAME}").build())
        activeCall = call
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) throw IOException("下载服务返回 HTTP ${response.code}")
                safeUrl(response.request.url.toString())
                val body = response.body ?: throw IOException("下载内容为空")
                val declared = body.contentLength()
                require(declared < 0 || declared == release.size) { "安装包长度与更新信息不一致" }
                body.byteStream().use { input ->
                    val output = writeCache { file.outputStream() }
                    Closeable { writeCache { output.close() } }.use {
                        val buffer = ByteArray(32 * 1024)
                        var received = 0L; var lastProgress = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer); if (count < 0) break
                            received += count
                            require(received <= release.size && received <= MAX_APK) { "安装包超过声明大小" }
                            writeCache { output.write(buffer, 0, count) }
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (now - lastProgress >= 150) {
                                mutable.update { it.copy(received = received) }; lastProgress = now
                            }
                        }
                        if (received != release.size) throw IOException("下载未完成")
                        mutable.update { it.copy(received = received) }
                    }
                }
            }
        } finally { activeCall = null }
    }

    @Suppress("DEPRECATION")
    private fun signatures(info: PackageInfo): Set<String> =
        (if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures)
            ?.map { signature -> hex(MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())) }?.toSet().orEmpty()

    private suspend fun verifyDigest(file: File, release: AppRelease) = withContext(Dispatchers.IO) {
        require(file.isFile && file.length() == release.size) { "安装包已丢失或不完整，请重新下载" }
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(32 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer); if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        require(hex(digest.digest()) == release.sha256) { "SHA-256 校验失败，已拒绝安装" }
    }

    @Suppress("DEPRECATION")
    private suspend fun verifyCompatibility(file: File, release: AppRelease) = withContext(Dispatchers.IO) {
        // Some Android versions only collect archive certificates when GET_SIGNATURES is also set.
        val flags = PackageManager.GET_SIGNATURES or
            (if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else 0)
        val archive = context.packageManager.getPackageArchiveInfo(file.absolutePath, flags) ?: error("文件不是有效的 APK")
        val installed = context.packageManager.getPackageInfo(context.packageName, flags)
        require(archive.packageName == context.packageName) { "APK 包名不匹配" }
        require(archive.versionName?.removePrefix("v") == release.tag.removePrefix("v")) { "APK 版本与更新信息不一致" }
        require(PackageInfoCompat.getLongVersionCode(archive) > PackageInfoCompat.getLongVersionCode(installed)) { "APK versionCode 未递增，已拒绝覆盖" }
        if (Build.VERSION.SDK_INT >= 24) require((archive.applicationInfo?.minSdkVersion ?: 0) <= Build.VERSION.SDK_INT) { "新版本不支持此 Android 系统" }
        val current = signatures(installed)
        require(current.isNotEmpty() && signatures(archive) == current) { "APK 签名与当前应用不一致，无法直接升级" }
    }

    suspend fun install(activity: Activity) {
        val release = mutable.value.ready ?: return
        try {
            verifyDigest(apk, release)
            verifyCompatibility(apk, release)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            forgetPackage()
            mutable.value = mutable.value.copy(ready = null, message = "安装校验失败：${e.message}；请重新下载")
            return
        }
        try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", apk)
            // Let the system installer own source permission and confirmation on each TV firmware.
            mutable.value = mutable.value.copy(message = "请在系统安装器中确认；如有提示，请允许安装此来源的应用")
            activity.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { mutable.value = mutable.value.copy(message = "无法安装：${e.message ?: "系统未提供安装器"}") }
    }

    companion object {
        const val APK_NAME = "PrismAura.apk"
        internal const val REMIND_PREFERENCE = "remind_updates"
        private const val DAY = 24 * 60 * 60 * 1000L
        private const val MAX_METADATA = 256 * 1024L
        private const val MAX_APK = 256 * 1024 * 1024L
        private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }

        internal fun prefsName(
            repository: String = BuildConfig.UPDATE_REPOSITORY,
            mirrorBase: String = BuildConfig.UPDATE_MIRROR_BASE,
        ): String = "app_updates_${repository.hashCode()}_${mirrorBase.hashCode()}"

        internal fun readRemindPreference(
            context: Context,
            repository: String = BuildConfig.UPDATE_REPOSITORY,
            mirrorBase: String = BuildConfig.UPDATE_MIRROR_BASE,
        ): Boolean = AppPreferences.safeBoolean(
            context.getSharedPreferences(prefsName(repository, mirrorBase), Context.MODE_PRIVATE),
            REMIND_PREFERENCE,
            true,
        )
    }
}

/** Numeric versions and SemVer prereleases; short legacy versions such as "1" stay usable. */
internal fun compareVersions(candidate: String, installed: String): Int? {
    val pattern = Regex("^v?(\\d+)(?:\\.(\\d+))?(?:\\.(\\d+))?(?:-([0-9A-Za-z.-]+))?(?:\\+[0-9A-Za-z.-]+)?$")
    fun parse(value: String) = pattern.matchEntire(value.ifBlank { "0.0.0" })
    val next = parse(candidate) ?: return null
    val old = parse(installed) ?: return null
    for (i in 1..3) {
        val difference = next.groupValues[i].ifBlank { "0" }.toBigInteger().compareTo(old.groupValues[i].ifBlank { "0" }.toBigInteger())
        if (difference != 0) return difference
    }
    val nextPre = next.groupValues[4]
    val oldPre = old.groupValues[4]
    if (nextPre == oldPre) return 0
    if (nextPre.isEmpty()) return 1
    if (oldPre.isEmpty()) return -1
    val left = nextPre.split('.')
    val right = oldPre.split('.')
    for (i in 0 until minOf(left.size, right.size)) {
        val a = left[i]; val b = right[i]
        val numberA = a.toBigIntegerOrNull(); val numberB = b.toBigIntegerOrNull()
        val difference = when {
            numberA != null && numberB != null -> numberA.compareTo(numberB)
            numberA != null -> -1
            numberB != null -> 1
            else -> a.compareTo(b)
        }
        if (difference != 0) return difference
    }
    return left.size.compareTo(right.size)
}
