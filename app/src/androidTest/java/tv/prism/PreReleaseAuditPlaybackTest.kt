package tv.prism

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tv.prism.library.MusicLibrary
import tv.prism.playback.ActiveQueue
import tv.prism.playback.PinnedSources
import tv.prism.playback.PlaybackPhase
import tv.prism.playback.ResumeStore
import tv.prism.playback.SourceRecovery
import tv.prism.sources.PluginClient
import tv.prism.sources.Plugins
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(AndroidJUnit4::class)
class PreReleaseAuditPlaybackTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun isolatedStorage(): Context = object : ContextWrapper(context) {
        private val suffix = UUID.randomUUID().toString()
        private val root = File(context.cacheDir, "audit-playback-$suffix").apply { mkdirs() }
        private val cache = File(root, "cache").apply { mkdirs() }
        override fun getFilesDir(): File = root
        override fun getCacheDir(): File = cache
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            context.getSharedPreferences("audit_${suffix}_$name", mode)
    }

    /** 16 kHz 16-bit signed mono PCM WAV (120s = 3.84 MB, 32 KB/s). */
    private fun pcm16Wave(seconds: Int): ByteArray {
        val sampleRate = 16_000
        val samples = sampleRate * seconds
        return ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(36 + samples * 2)
            put("WAVEfmt ".toByteArray())
            putInt(16)
            putShort(1) // PCM
            putShort(1) // mono
            putInt(sampleRate)
            putInt(sampleRate * 2)
            putShort(2) // blockAlign
            putShort(16) // 16-bit
            put("data".toByteArray())
            putInt(samples * 2)
        }.array()
    }

    @Test
    fun manualSimilarVersionAuditionPlaysToReadyWithoutPinningAndSeekOverridesZeroRangeHeader() = runBlocking {
        val audioBytes = pcm16Wave(seconds = 120)
        val rangeHeaders = CopyOnWriteArrayList<String>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path?.startsWith("/live.wav") != true) {
                    return MockResponse().setResponseCode(404)
                }
                val range = request.getHeader("Range").orEmpty()
                rangeHeaders += range
                val match = Regex("^bytes=(\\d+)-(\\d*)$").matchEntire(range)
                return if (match != null) {
                    val start = match.groupValues[1].toInt().coerceIn(0, audioBytes.size - 1)
                    val end = match.groupValues[2].toIntOrNull()?.coerceIn(start, audioBytes.size - 1) ?: (audioBytes.size - 1)
                    val sliceLen = end - start + 1
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("Accept-Ranges", "bytes")
                        .setHeader("Content-Type", "audio/wav")
                        .setHeader("Content-Range", "bytes $start-$end/${audioBytes.size}")
                        .throttleBody(256 * 1024, 1, java.util.concurrent.TimeUnit.SECONDS)
                        .setBody(Buffer().write(audioBytes, start, sliceLen))
                } else {
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Accept-Ranges", "bytes")
                        .setHeader("Content-Type", "audio/wav")
                        .throttleBody(256 * 1024, 1, java.util.concurrent.TimeUnit.SECONDS)
                        .setBody(Buffer().write(audioBytes))
                }
            }
        }
        server.start()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val store = isolatedStorage()
        val repo = Plugins(store, PluginClient(context))
        val liveUrl = server.url("/live.wav").toString()
        repo.importSource(
            """
            module.exports = {
              platform: 'OrigFailSource',
              version: '1.0.0',
              async getMediaSource() { return null; }
            };
            """.trimIndent(),
        )
        repo.importSource(
            """
            module.exports = {
              platform: 'LiveAuditionSource',
              version: '1.0.0',
              async getMediaSource() {
                return { url: ${JSONObject.quote(liveUrl)}, headers: { Range: 'bytes=0-' } };
              }
            };
            """.trimIndent(),
        )
        val origPlugin = repo.state.value.plugins.first { it.name == "OrigFailSource" }
        val livePlugin = repo.state.value.plugins.first { it.name == "LiveAuditionSource" }
        val originalSong = origPlugin.song(
            JSONObject().put("id", "orig-1").put("title", "审计测试曲").put("artist", "测试歌手").put("duration", 240),
        )
        val similarLiveSong = livePlugin.song(
            JSONObject().put("id", "live-1").put("title", "审计测试曲 (Live)").put("artist", "测试歌手").put("duration", 120),
        )

        val activity = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as MainActivity
        suspend fun awaitMain(label: String, check: () -> Boolean) {
            try {
                withTimeout(20_000) {
                    while (true) {
                        var ok = false
                        instrumentation.runOnMainSync { ok = check() }
                        if (ok) return@withTimeout
                        delay(40)
                    }
                }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                throw AssertionError(
                    "$label: phase=${activity.playbackPhase} status=${activity.status} pos=${activity.controller?.currentPosition} ranges=$rangeHeaders",
                    e,
                )
            }
        }
        awaitMain("controller connected") { activity.controller != null }
        val savedPlugins = activity.plugins
        val savedLibrary = activity.library
        val savedResume = activity.resumeStore
        val savedPinned = activity.pinnedSources
        val savedFallback = activity.autoSourceFallback
        val testPins = PinnedSources(store)
        try {
            instrumentation.runOnMainSync {
                activity.plugins = repo
                activity.library = MusicLibrary(store)
                activity.resumeStore = ResumeStore(store)
                activity.pinnedSources = testPins
                activity.setAutoSourceFallback(true, persist = false)
                activity.queue = listOf(originalSong)
                ActiveQueue.replace(listOf(originalSong), start = 0, radioMode = false, shuffle = false)
                activity.queueIndex = 0
                activity.playAlternateSource(
                    original = originalSong,
                    candidateSong = similarLiveSong,
                    matchesRecording = false,
                    targetQueueIndex = 0,
                    preservePauseState = false,
                )
            }
            awaitMain("similar version audition reaches Ready without rejection") {
                activity.playbackPhase == PlaybackPhase.Ready &&
                    activity.loadedKey == originalSong.key &&
                    activity.playbackSong()?.key == similarLiveSong.key &&
                    activity.controller?.isPlaying == true
            }
            assertNull("Ephemeral similar-version audition must never overwrite PinnedSources", testPins.resolve(originalSong, repo.state.value.plugins))

            // Seek to 90s (well past initial 256 KB/s buffered window) on a stream whose plugin specified
            // headers: { Range: "bytes=0-" }: SafeRedirectHttpDataSource MUST override Range: bytes=0-!
            instrumentation.runOnMainSync {
                activity.controller!!.seekTo(90_000L)
            }
            awaitMain("seek to 90s succeeds with non-zero HTTP Range request") {
                (activity.controller?.currentPosition ?: 0L) >= 88_000L &&
                    rangeHeaders.any { it.startsWith("bytes=") && !it.startsWith("bytes=0-") }
            }
        } finally {
            instrumentation.runOnMainSync {
                activity.pauseRecoveryIfPending()
                activity.exitingAfterResumeSave = true
                activity.resetStream(activity.controller)
                activity.playbackPhase = PlaybackPhase.Idle
                activity.queue = emptyList()
                activity.queueIndex = -1
                activity.setAutoSourceFallback(savedFallback, persist = false)
                activity.plugins = savedPlugins
                activity.library = savedLibrary
                activity.resumeStore = savedResume
                activity.pinnedSources = savedPinned
                activity.finish()
            }
            server.shutdown()
        }
    }

    @Test
    fun sourceRecoveryReturnsToHealthySlowPrimaryWhenFastBackupPluginExhaustsTiers() = runBlocking {
        val store = isolatedStorage()
        val repo = Plugins(store, PluginClient(context))
        // Primary A takes 260ms (> 100ms headStartMs) and succeeds.
        repo.importSource(
            """
            module.exports = {
              platform: 'SlowHealthyPrimary',
              version: '1.0.0',
              async getMediaSource() {
                await new Promise(r => setTimeout(r, 260));
                return { url: 'https://primary.example.test/ok.mp3' };
              }
            };
            """.trimIndent(),
        )
        // Backup B wins first race in 15ms on 'standard' (which later fails playback), and returns null on remaining tiers.
        repo.importSource(
            """
            module.exports = {
              platform: 'FastBrokenBackupB',
              version: '1.0.0',
              async search() {
                return { isEnd: true, data: [{ id: 'b1', title: '竞速回归曲', artist: '测试歌手', duration: 200, qualities: { standard: {}, low: {} } }] };
              },
              async getMediaSource(item, quality) {
                if (quality === 'standard') return { url: 'https://backup-b.example.test/bad-403.mp3' };
                return null;
              }
            };
            """.trimIndent(),
        )
        // Backup C takes 2,500ms to search; primary A MUST NOT be starved behind C after B fails!
        repo.importSource(
            """
            module.exports = {
              platform: 'VerySlowBackupC',
              version: '1.0.0',
              async search() {
                await new Promise(r => setTimeout(r, 2500));
                return { isEnd: true, data: [{ id: 'c1', title: '竞速回归曲', artist: '测试歌手', duration: 200 }] };
              },
              async getMediaSource() {
                return { url: 'https://backup-c.example.test/slow.mp3' };
              }
            };
            """.trimIndent(),
        )
        val pluginA = repo.state.value.plugins.first { it.name == "SlowHealthyPrimary" }
        val pluginB = repo.state.value.plugins.first { it.name == "FastBrokenBackupB" }
        val original = pluginA.song(
            JSONObject().put("id", "a1").put("title", "竞速回归曲").put("artist", "测试歌手").put("duration", 200),
        )
        val recovery = SourceRecovery(
            plugins = repo,
            original = original,
            primary = original,
            preferred = "standard",
            allowCrossSource = true,
            headStartMs = 100L,
        )

        // 1st attempt: B wins head-start race while A is still resolving.
        val first = recovery.next()
        assertNotNull(first)
        assertEquals(pluginB.id, first!!.plugin.id)

        // Simulate ExoPlayer HTTP 403 failure on B's 'standard' stream:
        recovery.failed(RuntimeException("HTTP 403"))
        val t0 = android.os.SystemClock.elapsedRealtime()
        val second = recovery.next()
        val elapsedMs = android.os.SystemClock.elapsedRealtime() - t0

        assertNotNull(second)
        assertEquals("After B exhausts its remaining tiers, SourceRecovery must race back to healthy Primary A instead of marching to slow C", pluginA.id, second!!.plugin.id)
        assertTrue("Expected recovery to Primary A in < 1500ms without waiting for C's 2500ms search, took ${elapsedMs}ms", elapsedMs < 1_500L)
    }

    @Test
    fun relaunchingMainActivityWhilePlayingKeepsSingleHostAndUpdatesLyricsOnAutoAdvance() = runBlocking {
        val shortWave = pcm16Wave(seconds = 3)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/s1.wav", "/s2.wav" -> MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "audio/wav")
                    .setBody(Buffer().write(shortWave))
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val store = isolatedStorage()
        val repo = Plugins(store, PluginClient(context))
        val url1 = server.url("/s1.wav").toString()
        val url2 = server.url("/s2.wav").toString()
        repo.importSource(
            """
            module.exports = {
              platform: 'LyricSwitchSource',
              version: '1.0.0',
              async getMediaSource(item) {
                return { url: item.id === 's1' ? '$url1' : '$url2' };
              },
              async getLyric(item) {
                return { rawLrc: item.id === 's1' ? '[00:00.10]第一首歌词' : '[00:00.10]第二首歌词' };
              }
            };
            """.trimIndent(),
        )
        val plugin = repo.state.value.plugins.first { it.name == "LyricSwitchSource" }
        val song1 = plugin.song(JSONObject().put("id", "s1").put("title", "第一首").put("artist", "歌手甲").put("duration", 3))
        val song2 = plugin.song(JSONObject().put("id", "s2").put("title", "第二首").put("artist", "歌手乙").put("duration", 3))

        val activity = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as MainActivity
        suspend fun await(label: String, check: () -> Boolean) {
            withTimeout(20_000) {
                while (true) {
                    var ok = false
                    instrumentation.runOnMainSync { ok = check() }
                    if (ok) return@withTimeout
                    delay(50)
                }
            }
        }
        await("controller connected") { activity.controller != null && activity.appReady }
        val originalPlugins = activity.plugins
        val originalLibrary = activity.library
        val originalResume = activity.resumeStore
        val originalPinned = activity.pinnedSources
        val originalFallback = activity.autoSourceFallback
        val originalLrclib = activity.lyricLrclib
        val originalKugou = activity.lyricKugou
        val originalNetease = activity.lyricNetease
        try {
            val isolatedLib = MusicLibrary(store)
            instrumentation.runOnMainSync {
                activity.plugins = repo
                activity.library = isolatedLib
                activity.resumeStore = ResumeStore(store)
                activity.pinnedSources = PinnedSources(store)
                activity.setAutoSourceFallback(false, false)
                activity.lyricLrclib = false
                activity.lyricKugou = false
                activity.lyricNetease = false
                activity.playQueue(listOf(song1, song2), index = 0)
            }
            await("song1 playing with song1 lyrics") {
                activity.loadedKey == song1.key &&
                    activity.lyricSongKey == song1.key &&
                    activity.lyrics.any { it.text.contains("第一首歌词") }
            }

            // Simulate launcher / media-card re-launching MainActivity without FLAG_ACTIVITY_SINGLE_TOP.
            // With singleTask, Android must deliver onNewIntent to the existing instance instead of stacking a duplicate host.
            context.startActivity(
                Intent(context, MainActivity::class.java)
                    .setAction(tv.prism.playback.ACTION_OPEN_PLAYER)
                    .putExtra(tv.prism.playback.EXTRA_OPEN_PLAYER, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            await("singleTask delivers onNewIntent without creating a second MainActivity") {
                val monitor = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                val alive = listOf(
                    androidx.test.runner.lifecycle.Stage.CREATED,
                    androidx.test.runner.lifecycle.Stage.STARTED,
                    androidx.test.runner.lifecycle.Stage.RESUMED,
                    androidx.test.runner.lifecycle.Stage.PAUSED,
                    androidx.test.runner.lifecycle.Stage.STOPPED,
                ).flatMap { monitor.getActivitiesInStage(it) }.filterIsInstance<MainActivity>()
                activity.playerOpen && alive.size == 1 && alive.single() === activity
            }
            assertTrue("Active host ownership must stay with the sole MainActivity", ActiveQueue.isActiveHost(activity.hostId))

            // Let song1 finish naturally (3s WAV) and auto-advance to song2; lyrics and recent must both update.
            await("song2 auto-advances with song2 lyrics") {
                activity.queueIndex == 1 &&
                    activity.loadedKey == song2.key &&
                    activity.lyricSongKey == song2.key &&
                    activity.lyrics.any { it.text.contains("第二首歌词") } &&
                    activity.lyrics.none { it.text.contains("第一首歌词") }
            }
            await("both songs recorded in recent") {
                val keys = isolatedLib.state.value.recent.map { it.key }
                song1.key in keys && song2.key in keys
            }
        } finally {
            instrumentation.runOnMainSync {
                activity.pauseRecoveryIfPending()
                activity.exitingAfterResumeSave = true
                activity.resetStream(activity.controller)
                activity.playbackPhase = PlaybackPhase.Idle
                activity.queue = emptyList()
                activity.queueIndex = -1
                activity.plugins = originalPlugins
                activity.library = originalLibrary
                activity.resumeStore = originalResume
                activity.pinnedSources = originalPinned
                activity.setAutoSourceFallback(originalFallback, false)
                activity.lyricLrclib = originalLrclib
                activity.lyricKugou = originalKugou
                activity.lyricNetease = originalNetease
                activity.finish()
            }
            server.shutdown()
        }
    }
}
