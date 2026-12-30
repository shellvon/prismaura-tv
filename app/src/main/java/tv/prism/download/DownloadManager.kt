package tv.prism.download

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import org.json.JSONObject
import tv.prism.library.Song
import tv.prism.playback.Qmc2Cipher
import tv.prism.playback.qualityOptions
import tv.prism.sources.CallPriority
import tv.prism.sources.Plugin
import tv.prism.sources.Plugins
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 音乐下载调度管理器
 * 负责队列持久化、去重与只升不降升级、音质回退、QMC2 流式解密、网络闸门与结果事件广播
 */
class DownloadManager internal constructor(
    private val store: DownloadStore,
    private val engine: DownloadEngine,
    private val pluginsProvider: () -> Plugins?,
    private val configProvider: () -> DownloadConfig,
    private val appContext: Context? = null,
) {
    constructor(context: Context, pluginsProvider: () -> Plugins?, configProvider: () -> DownloadConfig) : this(
        store = DownloadStore(context.filesDir, DownloadStore.defaultDownloadDir(context)),
        engine = DownloadEngine(),
        pluginsProvider = pluginsProvider,
        configProvider = configProvider,
        appContext = context.applicationContext,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateMutex = Mutex()
    private val queueMap = LinkedHashMap<String, DownloadTask>()
    private val completedMap = LinkedHashMap<String, DownloadedTrack>()
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val activeCalls = ConcurrentHashMap<String, Call>()
    private val stopFlags = ConcurrentHashMap<String, AtomicBoolean>()
    private val initialized = AtomicBoolean(false)
    private val networkCallbackRegistered = AtomicBoolean(false)

    // 批量结果防刷屏计数器
    private val batchSucceeded = AtomicInteger(0)
    private val batchFailed = AtomicInteger(0)
    private val batchTotal = AtomicInteger(0)

    private val _state = MutableStateFlow(DownloadSnapshot())
    val state: StateFlow<DownloadSnapshot> = _state.asStateFlow()

    private val _events = MutableSharedFlow<DownloadEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<DownloadEvent> = _events.asSharedFlow()

    /**
     * 启动初始化：恢复队列与已下载索引、清理孤儿 `.part` 文件并注册网络监听
     */
    fun initialize() {
        if (!initialized.compareAndSet(false, true)) return
        registerNetworkCallback()
        scope.launch {
            stateMutex.withLock {
                store.loadQueue().forEach { task ->
                    val normalized = if (task.state.isActive) task.copy(state = DownloadState.PENDING) else task
                    queueMap[normalized.songKey] = normalized
                }
                store.loadCompleted().forEach { track ->
                    completedMap[track.songKey] = track
                }
                val activeKeys = queueMap.values
                    .map { it.stagingKey }
                    .filter { it.isNotBlank() }
                    .toSet()
                store.cleanupOrphanParts(activeKeys)
                publishLocked()
            }
            pump()
        }
    }

    /**
     * 批量入队下载（去重 + 本地曲目跳过 + 已下载只升不降）
     */
    suspend fun enqueue(songs: List<Song>, requestedQuality: String? = null): EnqueueResult {
        initialize()
        val config = configProvider()
        val targetQuality = requestedQuality?.takeIf { it.isNotBlank() } ?: config.quality
        var accepted = 0
        var skippedLocal = 0
        var skippedQueued = 0
        var skippedDownloaded = 0

        stateMutex.withLock {
            for (song in songs) {
                if (song.pluginId == "local") {
                    skippedLocal++
                    continue
                }
                val key = song.key
                if (queueMap.containsKey(key)) {
                    skippedQueued++
                    continue
                }
                val existing = completedMap[key]
                if (existing != null && DownloadStore.exists(appContext, existing.filePath) &&
                    !isQualityBelow(existing.quality, targetQuality)
                ) {
                    skippedDownloaded++
                    continue
                }
                val task = DownloadTask(
                    songKey = key,
                    title = song.title,
                    artist = song.artist,
                    album = song.album,
                    artwork = song.artwork,
                    durationSeconds = song.durationSeconds,
                    pluginId = song.pluginId,
                    sourceName = song.sourceName,
                    songJson = song.loadData().toString(),
                    requestedQuality = targetQuality,
                    state = DownloadState.PENDING,
                    waitingWifi = !canDownloadNow(config),
                )
                queueMap[key] = task
                accepted++
            }
            if (accepted > 0) {
                if (accepted > 1) batchTotal.addAndGet(accepted)
                store.saveQueue(queueMap.values.toList())
                publishLocked()
            }
        }
        if (accepted > 0) pump()
        return EnqueueResult(accepted, skippedLocal, skippedQueued, skippedDownloaded)
    }

    /**
     * 查找已下载且真实存在的本地 URI（兼容 content:// MediaStore 与普通文件路径）
     */
    fun findLocalUri(song: Song): Uri? {
        if (song.pluginId == "local") return null
        val track = _state.value.completed.firstOrNull { it.songKey == song.key } ?: return null
        if (DownloadStore.exists(appContext, track.filePath)) {
            return if (track.filePath.startsWith("content://")) {
                Uri.parse(track.filePath)
            } else {
                Uri.fromFile(File(track.filePath))
            }
        }
        scope.launch {
            stateMutex.withLock {
                if (completedMap.remove(song.key) != null) {
                    store.saveCompleted(completedMap.values.toList())
                    publishLocked()
                }
            }
        }
        return null
    }

    /**
     * 查询某首歌曲的当前下载状态（供菜单与列表展示）
     */
    fun statusOf(songKey: String): Pair<DownloadTask?, DownloadedTrack?> {
        val snapshot = _state.value
        val task = snapshot.queue.firstOrNull { it.songKey == songKey }
        val done = snapshot.completed.firstOrNull { it.songKey == songKey }
        return task to done
    }

    /**
     * 暂停指定任务（保留 `.part` 断点文件）
     */
    fun pause(songKey: String) {
        scope.launch {
            stopFlags[songKey]?.set(true)
            activeCalls[songKey]?.cancel()
            stateMutex.withLock {
                val task = queueMap[songKey] ?: return@withLock
                if (task.state == DownloadState.PAUSED || task.state == DownloadState.FAILED) return@withLock
                queueMap[songKey] = task.copy(state = DownloadState.PAUSED, waitingWifi = false)
                store.saveQueue(queueMap.values.toList())
                publishLocked()
            }
        }
    }

    /**
     * 恢复或重试指定任务
     */
    fun resume(songKey: String) {
        scope.launch {
            val allowed = canDownloadNow(configProvider())
            stateMutex.withLock {
                val task = queueMap[songKey] ?: return@withLock
                if (task.state.isActive) return@withLock
                queueMap[songKey] = task.copy(
                    state = DownloadState.PENDING,
                    failureReason = null,
                    errorMessage = "",
                    waitingWifi = !allowed,
                )
                store.saveQueue(queueMap.values.toList())
                publishLocked()
            }
            pump()
        }
    }

    /**
     * 取消并移除队列任务，同时删除对应的 `.part` 断点文件
     */
    fun cancel(songKey: String) {
        scope.launch {
            stopFlags[songKey]?.set(true)
            activeCalls[songKey]?.cancel()
            activeJobs[songKey]?.cancel()
            stateMutex.withLock {
                val removed = queueMap.remove(songKey) ?: return@withLock
                if (removed.stagingKey.isNotBlank()) {
                    store.partFile(removed.stagingKey).delete()
                }
                store.saveQueue(queueMap.values.toList())
                publishLocked()
            }
            pump()
        }
    }

    /**
     * 删除已下载歌曲记录及磁盘文件
     */
    fun deleteDownloaded(songKey: String) {
        scope.launch {
            stateMutex.withLock {
                val removed = completedMap.remove(songKey) ?: return@withLock
                DownloadStore.deleteStoredFile(appContext, removed.filePath)
                store.saveCompleted(completedMap.values.toList())
                publishLocked()
            }
        }
    }

    /**
     * 配置或网络变化后重新评估队列（仅 Wi-Fi/有线网放行或用户允许移动网络）
     */
    fun reevaluateNetworkGate() {
        scope.launch {
            val config = configProvider()
            val allowed = canDownloadNow(config)
            if (!allowed) {
                stateMutex.withLock {
                    var changed = false
                    queueMap.entries.toList().forEach { (key, task) ->
                        when {
                            task.state.isActive -> {
                                stopFlags[key]?.set(true)
                                activeCalls[key]?.cancel()
                                queueMap[key] = task.copy(state = DownloadState.PENDING, waitingWifi = true)
                                changed = true
                            }
                            task.state == DownloadState.PENDING && !task.waitingWifi -> {
                                queueMap[key] = task.copy(waitingWifi = true)
                                changed = true
                            }
                        }
                    }
                    if (changed) {
                        store.saveQueue(queueMap.values.toList())
                        publishLocked()
                    }
                }
            } else {
                stateMutex.withLock {
                    var changed = false
                    queueMap.entries.toList().forEach { (key, task) ->
                        if (task.state == DownloadState.PENDING && task.waitingWifi) {
                            queueMap[key] = task.copy(waitingWifi = false)
                            changed = true
                        }
                    }
                    if (changed) publishLocked()
                }
                pump()
            }
        }
    }

    /**
     * 触发队列调度，按并发上限与网络闸门拉起 Pending 任务
     */
    fun pump() {
        scope.launch {
            val plugins = pluginsProvider() ?: return@launch
            val config = configProvider()
            if (!canDownloadNow(config)) {
                stateMutex.withLock {
                    var changed = false
                    queueMap.entries.toList().forEach { (key, task) ->
                        if (task.state == DownloadState.PENDING && !task.waitingWifi) {
                            queueMap[key] = task.copy(waitingWifi = true)
                            changed = true
                        }
                    }
                    if (changed) publishLocked()
                }
                return@launch
            }

            val maxConcurrent = config.maxConcurrent.coerceIn(1, 4)
            stateMutex.withLock {
                val running = activeJobs.size
                val slots = (maxConcurrent - running).coerceAtLeast(0)
                if (slots == 0) return@withLock
                val toLaunch = queueMap.values
                    .filter { it.state == DownloadState.PENDING && !activeJobs.containsKey(it.songKey) }
                    .sortedBy { it.enqueuedAt }
                    .take(slots)
                    .map { task ->
                        val resolving = task.copy(
                            state = DownloadState.RESOLVING,
                            failureReason = null,
                            errorMessage = "",
                            waitingWifi = false,
                        )
                        queueMap[task.songKey] = resolving
                        resolving
                    }
                if (toLaunch.isEmpty()) return@withLock
                publishLocked()
                toLaunch.forEach { task ->
                    val stopFlag = AtomicBoolean(false)
                    stopFlags[task.songKey] = stopFlag
                    val job = scope.launch {
                        try {
                            executeTask(plugins, task, stopFlag, config.qualityOrder)
                        } catch (_: CancellationException) {
                            // 取消由 cancel/pause 统一更新状态
                        } finally {
                            activeJobs.remove(task.songKey)
                            activeCalls.remove(task.songKey)
                            stopFlags.remove(task.songKey)
                            pump()
                        }
                    }
                    activeJobs[task.songKey] = job
                }
            }
        }
    }

    private suspend fun executeTask(
        plugins: Plugins,
        task: DownloadTask,
        stopFlag: AtomicBoolean,
        qualityOrder: DownloadQualityOrder,
    ) {
        val song = task.toSong()
        val plugin = plugins.state.value.plugins.firstOrNull { it.id == task.pluginId && it.enabled }
        val resolution = resolveDownloadSource(plugins, plugin, song, task.requestedQuality, qualityOrder)

        if (stopFlag.get()) {
            pauseOrWaitWifi(task.songKey)
            return
        }

        val resolved = when (resolution) {
            is SourceResolution.Ok -> resolution.source
            SourceResolution.DrmOnly -> {
                markFailed(task.songKey, task.title, DownloadFailureReason.DRM_PROTECTED, "该歌曲受 DRM 保护，暂不支持离线下载")
                return
            }
            SourceResolution.Unavailable -> {
                markFailed(task.songKey, task.title, DownloadFailureReason.SOURCE_UNAVAILABLE, "当前音源未返回可下载直链")
                return
            }
        }

        if (!isProgressiveAudioUrl(resolved.url)) {
            markFailed(task.songKey, task.title, DownloadFailureReason.STREAM_ONLY, "该歌曲仅返回流媒体地址，暂不支持离线下载")
            return
        }

        val ekeyHash = resolved.ekey?.takeIf { it.isNotBlank() }?.let(::sha256Short).orEmpty()
        val stagingKey = DownloadStore.stagingKeyOf(task.songKey, resolved.quality, task.pluginId, ekeyHash)
        val partFile = store.partFile(stagingKey)

        stateMutex.withLock {
            val current = queueMap[task.songKey] ?: return
            if (current.state == DownloadState.PAUSED || (current.state == DownloadState.PENDING && current.waitingWifi)) return
            // 若解析出的音质或密钥与旧断点不同，必须清理旧断点防止混拼字节
            if (current.stagingKey.isNotBlank() && current.stagingKey != stagingKey) {
                store.partFile(current.stagingKey).delete()
            }
            queueMap[task.songKey] = current.copy(
                state = DownloadState.DOWNLOADING,
                resolvedQuality = resolved.quality,
                stagingKey = stagingKey,
                waitingWifi = false,
            )
            store.saveQueue(queueMap.values.toList())
            publishLocked()
        }

        val baseName = DownloadStore.sanitizeBaseName(task.title, task.artist)
        val outcome = engine.download(
            url = resolved.url,
            headers = resolved.headers,
            partFile = partFile,
            destDir = store.downloadsDir(),
            baseName = baseName,
            ekey = resolved.ekey,
            isStopped = { stopFlag.get() },
            onCallCreated = { call -> activeCalls[task.songKey] = call },
            onProgress = { downloaded, total ->
                scope.launch {
                    stateMutex.withLock {
                        val current = queueMap[task.songKey] ?: return@withLock
                        if (current.state != DownloadState.DOWNLOADING) return@withLock
                        queueMap[task.songKey] = current.copy(
                            downloadedBytes = downloaded,
                            totalBytes = total,
                        )
                        publishLocked()
                    }
                }
            },
        )

        when (outcome) {
            is DownloadEngine.Outcome.Completed -> {
                val publishedPath = appContext?.let { ctx ->
                    DownloadStore.publishToPublicMusic(
                        context = ctx,
                        sourceFile = outcome.file,
                        displayTitle = task.title,
                        artist = task.artist,
                        album = task.album,
                        extension = outcome.extension,
                    )
                } ?: outcome.file.absolutePath
                stateMutex.withLock {
                    val superseded = completedMap[task.songKey]
                    val completed = DownloadedTrack(
                        songKey = task.songKey,
                        title = task.title,
                        artist = task.artist,
                        album = task.album,
                        artwork = task.artwork,
                        durationSeconds = task.durationSeconds,
                        pluginId = task.pluginId,
                        sourceName = task.sourceName,
                        songJson = task.songJson,
                        quality = resolved.quality,
                        filePath = publishedPath,
                        fileSize = outcome.fileSize,
                        extension = outcome.extension,
                    )
                    queueMap.remove(task.songKey)
                    completedMap[task.songKey] = completed
                    if (superseded != null && superseded.filePath != completed.filePath) {
                        DownloadStore.deleteStoredFile(appContext, superseded.filePath)
                    }
                    store.saveQueue(queueMap.values.toList())
                    store.saveCompleted(completedMap.values.toList())
                    publishLocked()
                }
                emitOutcomeEvent(success = true, title = task.title, qualityOrReason = resolved.quality)
            }
            DownloadEngine.Outcome.PausedOrCanceled -> pauseOrWaitWifi(task.songKey)
            is DownloadEngine.Outcome.Failed -> markFailed(task.songKey, task.title, outcome.reason, outcome.message)
        }
    }

    private suspend fun resolveDownloadSource(
        plugins: Plugins,
        plugin: Plugin?,
        song: Song,
        preferredQuality: String,
        qualityOrder: DownloadQualityOrder,
    ): SourceResolution {
        var sawDrm = false
        if (plugin != null) {
            val attempts = downloadQualityAttempts(qualityOptions(plugin, song), preferredQuality, qualityOrder)
            for (tier in attempts) {
                val result = runCatching {
                    plugins.mediaSource(plugin, song, tier, refresh = false, priority = CallPriority.BACKGROUND)
                }.getOrNull() ?: continue
                val url = result.optString("url").trim()
                if (url.isBlank()) continue
                // CENC ClearKey DRM 无法解密成通用明文文件，跳过该档继续尝试其他档位
                val cek = (result.opt("cek") as? String)?.trim().orEmpty()
                if (cek.isNotBlank()) {
                    sawDrm = true
                    continue
                }
                val ekey = (result.opt("ekey") as? String)?.trim()?.takeIf { it.isNotBlank() }
                if (ekey != null) {
                    val valid = runCatching { Qmc2Cipher.fromEkey(ekey) }.isSuccess
                    if (!valid) {
                        sawDrm = true
                        continue
                    }
                }
                return SourceResolution.Ok(
                    ResolvedSource(
                        url = url,
                        headers = extractHeaders(result),
                        quality = result.optString("quality").ifBlank { tier },
                        ekey = ekey,
                    ),
                )
            }
        }
        val fallbackUrl = song.displayData.optString("url").trim()
        if (fallbackUrl.isNotBlank()) {
            return SourceResolution.Ok(ResolvedSource(fallbackUrl, extractHeaders(song.displayData), "standard", null))
        }
        return if (sawDrm) SourceResolution.DrmOnly else SourceResolution.Unavailable
    }

    private fun extractHeaders(json: JSONObject): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        val raw = json.optJSONObject("headers")
        raw?.keys()?.forEach { key ->
            val value = raw.optString(key)
            if (value.isNotBlank()) result[key] = value
        }
        val userAgent = json.optString("userAgent").trim()
        if (userAgent.isNotBlank() && result.keys.none { it.equals("user-agent", ignoreCase = true) }) {
            result["User-Agent"] = userAgent
        }
        return result
    }

    private suspend fun pauseOrWaitWifi(songKey: String) {
        stateMutex.withLock {
            val task = queueMap[songKey] ?: return@withLock
            if (task.state == DownloadState.PAUSED) return@withLock
            if (task.waitingWifi) {
                queueMap[songKey] = task.copy(state = DownloadState.PENDING)
            } else {
                queueMap[songKey] = task.copy(state = DownloadState.PAUSED)
            }
            store.saveQueue(queueMap.values.toList())
            publishLocked()
        }
    }

    private suspend fun markFailed(songKey: String, title: String, reason: DownloadFailureReason, message: String) {
        stateMutex.withLock {
            val task = queueMap[songKey] ?: return@withLock
            queueMap[songKey] = task.copy(
                state = DownloadState.FAILED,
                failureReason = reason,
                errorMessage = message,
                waitingWifi = false,
            )
            store.saveQueue(queueMap.values.toList())
            publishLocked()
        }
        emitOutcomeEvent(success = false, title = title, qualityOrReason = message.ifBlank { reason.label })
    }

    private fun emitOutcomeEvent(success: Boolean, title: String, qualityOrReason: String) {
        val isBatch = batchTotal.get() > 1
        if (!isBatch) {
            if (success) _events.tryEmit(DownloadEvent.Completed(title, qualityOrReason))
            else _events.tryEmit(DownloadEvent.Failed(title, qualityOrReason))
            return
        }
        val ok = if (success) batchSucceeded.incrementAndGet() else batchSucceeded.get()
        val fail = if (!success) batchFailed.incrementAndGet() else batchFailed.get()
        val hasMorePendingOrActive = _state.value.queue.any { it.state.isActive || it.state == DownloadState.PENDING }
        if (!hasMorePendingOrActive || ok + fail >= batchTotal.get()) {
            batchTotal.set(0)
            batchSucceeded.set(0)
            batchFailed.set(0)
            _events.tryEmit(DownloadEvent.BatchFinished(ok, fail))
        }
    }

    private fun canDownloadNow(config: DownloadConfig): Boolean {
        if (config.allowCellular) return true
        val ctx = appContext ?: return true
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        // TV/车机有线网同样视作免流量网络
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    private fun registerNetworkCallback() {
        val ctx = appContext ?: return
        if (!networkCallbackRegistered.compareAndSet(false, true)) return
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        runCatching {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = reevaluateNetworkGate()
                override fun onLost(network: Network) = reevaluateNetworkGate()
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = reevaluateNetworkGate()
            })
        }
    }

    private fun publishLocked() {
        _state.value = DownloadSnapshot(
            queue = queueMap.values.sortedByDescending { it.enqueuedAt },
            completed = completedMap.values.sortedByDescending { it.completedAt },
        )
    }

    private fun sha256Short(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    private sealed class SourceResolution {
        data class Ok(val source: ResolvedSource) : SourceResolution()
        data object DrmOnly : SourceResolution()
        data object Unavailable : SourceResolution()
    }

    private data class ResolvedSource(
        val url: String,
        val headers: Map<String, String>,
        val quality: String,
        val ekey: String?,
    )
}
