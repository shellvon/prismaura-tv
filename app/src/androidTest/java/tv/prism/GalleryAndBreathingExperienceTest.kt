package tv.prism

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context.MODE_PRIVATE
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import tv.prism.library.MusicLibrary
import tv.prism.library.Song
import tv.prism.lyrics.LyricLine
import tv.prism.lyrics.LyricStatus
import tv.prism.playback.ActiveQueue
import tv.prism.playback.PlaybackPhase
import tv.prism.playback.ResumeStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlin.math.abs
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class GalleryAndBreathingExperienceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val searchPreferencesName = "test-gallery-search-${UUID.randomUUID()}"
    private val isolatedStorageDir by lazy {
        File(context.cacheDir, "tv-gallery-storage-${UUID.randomUUID()}").apply { mkdirs() }
    }
    private val isolatedStorageContext by lazy {
        object : ContextWrapper(context) {
            override fun getFilesDir(): File = isolatedStorageDir
        }
    }
    private val startedActivities = mutableListOf<MainActivity>()
    private var savedAppearanceSnapshot: Map<String, *>? = null

    @Before
    fun setUp() {
        val appearance = context.getSharedPreferences("appearance", MODE_PRIVATE)
        savedAppearanceSnapshot = HashMap(appearance.all)
        instrumentation.setInTouchMode(false)
        resetSharedQueueState()
    }

    @After
    fun tearDown() {
        instrumentation.waitForIdleSync()
        val deadline = SystemClock.uptimeMillis() + 1_500L
        for (activity in startedActivities) {
            if (!activity.isFinishing && !activity.isDestroyed) {
                instrumentation.runOnMainSync { activity.finish() }
            }
            while (!activity.isDestroyed && SystemClock.uptimeMillis() < deadline) {
                Thread.sleep(20)
            }
        }
        startedActivities.clear()
        resetSharedQueueState()
        savedAppearanceSnapshot?.let { snapshot ->
            val editor = context.getSharedPreferences("appearance", MODE_PRIVATE).edit().clear()
            snapshot.forEach { (k, v) ->
                when (v) {
                    is Boolean -> editor.putBoolean(k, v)
                    is Int -> editor.putInt(k, v)
                    is Long -> editor.putLong(k, v)
                    is Float -> editor.putFloat(k, v)
                    is String -> editor.putString(k, v)
                    is Set<*> -> editor.putStringSet(k, v.filterIsInstance<String>().toSet())
                }
            }
            editor.commit()
        }
        context.getSharedPreferences(searchPreferencesName, MODE_PRIVATE).edit().clear().commit()
        if (Build.VERSION.SDK_INT >= 24) {
            context.deleteSharedPreferences(searchPreferencesName)
        }
        File(context.cacheDir, "gallery-shots").deleteRecursively()
        isolatedStorageDir.deleteRecursively()
    }

    private fun resetSharedQueueState() {
        instrumentation.runOnMainSync {
            ActiveQueue.songs = emptyList()
            ActiveQueue.index = -1
            ActiveQueue.radio = false
            ActiveQueue.personalRadar = null
            ActiveQueue.source = null
            ActiveQueue.failureDetail = ""
            ActiveQueue.phase = PlaybackPhase.Connecting
            ActiveQueue.radioRecent = emptyList()
            ActiveQueue.listenKey = ""
            ActiveQueue.listenMs = 0L
            ActiveQueue.listenCounted = false
        }
    }

    private fun startIsolated(): MainActivity {
        val preferences = context.getSharedPreferences(searchPreferencesName, MODE_PRIVATE)
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val isolateState = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.PRE_ON_CREATE && activity is MainActivity) {
                activity.searchPreferences = preferences
                activity.resumeStore = ResumeStore(isolatedStorageContext)
                activity.library = MusicLibrary(isolatedStorageContext)
            }
        }
        monitor.addLifecycleCallback(isolateState)
        return try {
            instrumentation.setInTouchMode(false)
            (instrumentation.startActivitySync(
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ) as MainActivity).also { activity ->
                startedActivities += activity
                val automation = instrumentation.uiAutomation
                val focusDeadline = SystemClock.uptimeMillis() + 3_000L
                while (SystemClock.uptimeMillis() < focusDeadline) {
                    val windowFocusedInWm = automation.windows?.any {
                        it.isFocused && it.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                            it.root?.packageName == context.packageName
                    } == true
                    if (activity.hasWindowFocus() && windowFocusedInWm) {
                        instrumentation.setInTouchMode(false)
                        if (!activity.window.decorView.isInTouchMode) break
                    }
                    Thread.sleep(20)
                }
                instrumentation.waitForIdleSync()
            }
        } finally {
            monitor.removeLifecycleCallback(isolateState)
        }
    }

    private fun nodes(): List<AccessibilityNodeInfo> {
        val automation = instrumentation.uiAutomation
        automation.serviceInfo?.let { info ->
            info.flags = info.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            automation.serviceInfo = info
        }
        val activeRoot = automation.rootInActiveWindow ?: automation.windows
            ?.asSequence()
            ?.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            ?.sortedByDescending { it.layer }
            ?.mapNotNull { it.root }
            ?.firstOrNull { it.packageName?.toString() == context.packageName }
        val found = mutableListOf<AccessibilityNodeInfo>()
        activeRoot?.let(found::add)
        var index = 0
        while (index < found.size) {
            val node = found[index++]
            repeat(node.childCount) { child -> node.getChild(child)?.let(found::add) }
        }
        return found
    }

    private suspend fun <T : Any> await(label: String, timeout: Long = 8_000, find: () -> T?): T {
        try {
            return withTimeout(timeout) {
                var match = find()
                while (match == null) {
                    delay(50)
                    match = find()
                }
                match
            }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("Expected $label; visible " + nodes().mapNotNull {
                val text = it.text ?: it.contentDescription
                if (it.isFocused) "[$text]" else text?.toString()
            }.take(45), e)
        }
    }

    private suspend fun label(name: String, focused: Boolean = false) = await(name) {
        val all = nodes()
        val matches = all.filter { it.text?.toString() == name || it.contentDescription?.toString() == name }
        if (!focused) matches.firstOrNull() else matches.firstOrNull { labelNode ->
            val labelBounds = Rect().also { labelNode.getBoundsInScreen(it) }
            val owner = generateSequence(labelNode) { it.parent }.firstOrNull { it.isFocusable }
            val bounds = owner?.let { Rect().also(it::getBoundsInScreen) }
            val tolerance = (context.resources.displayMetrics.density * 2f).roundToInt().coerceAtLeast(2)
            owner?.isFocused == true || all.any { target ->
                if (!target.isFocused || bounds == null) false else {
                    val actual = Rect().also(target::getBoundsInScreen)
                    actual.contains(labelBounds.centerX(), labelBounds.centerY()) &&
                        abs(actual.left - bounds.left) <= tolerance &&
                        abs(actual.top - bounds.top) <= tolerance &&
                        abs(actual.right - bounds.right) <= tolerance &&
                        abs(actual.bottom - bounds.bottom) <= tolerance
                }
            }
        }
    }

    private fun buildAlbumArtPngBytes(warmAmber: Boolean = true): ByteArray {
        val size = 720
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, size.toFloat(), size.toFloat(),
                if (warmAmber) intArrayOf(0xFF142130.toInt(), 0xFF35495E.toInt(), 0xFF7B5338.toInt(), 0xFFD9A45B.toInt())
                else intArrayOf(0xFF101C2B.toInt(), 0xFF233B53.toInt(), 0xFF4D6B7E.toInt(), 0xFFC79B5E.toInt()),
                floatArrayOf(0f, 0.38f, 0.72f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), bgPaint)

        val sunX = size * 0.66f
        val sunY = size * 0.34f
        val sunPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                sunX, sunY, size * 0.32f,
                intArrayOf(0xFFFFF4DA.toInt(), 0xFFE7BD74.toInt(), 0x00E7BD74),
                floatArrayOf(0f, 0.42f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawCircle(sunX, sunY, size * 0.32f, sunPaint)

        val horizonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x55FFF0D2
            strokeWidth = 2.5f
        }
        canvas.drawLine(size * 0.12f, size * 0.74f, size * 0.88f, size * 0.74f, horizonPaint)

        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 96, out)
        bmp.recycle()
        return out.toByteArray()
    }

    @Test
    fun galleryStylesSettingsNavigationPlayerSwitchAndQuietBreathingState() = runBlocking {
        val coverA = buildAlbumArtPngBytes(warmAmber = true)
        val coverB = buildAlbumArtPngBytes(warmAmber = false)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/cover-a.png" -> MockResponse().setResponseCode(200)
                    .addHeader("Content-Type", "image/png")
                    .setBody(Buffer().write(coverA))
                "/cover-b.png" -> MockResponse().setResponseCode(200)
                    .addHeader("Content-Type", "image/png")
                    .setBody(Buffer().write(coverB))
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        try {
            val activity = startIsolated()
            await("appReady") { true.takeIf { activity.appReady } }

            // 1) Navigate to Settings -> 外观 and verify peer SettingsCard("氛围画框") D-pad navigation.
            instrumentation.runOnMainSync {
                activity.updatePreference("theme", "gold")
                activity.updatePreference("galleryStyle", "architect")
                activity.updatePreference("reduceMotion", "false")
                activity.settingsViewModel.open("外观")
                activity.page = "plugins"
            }
            val firstThemeCard = await("first theme card") {
                nodes().filter { it.text?.toString() == "极夜暖金" }.firstNotNullOfOrNull { node ->
                    generateSequence(node) { it.parent }.firstOrNull { it.isClickable }
                }
            }
            assertTrue(firstThemeCard.performAction(AccessibilityNodeInfo.ACTION_FOCUS))
            label("极夜暖金", focused = true)
            label("建筑画框")
            label("黑胶唱机")
            label("静夜画报")

            // Move focus down into 氛围画框: 极夜暖金 -> Down -> 建筑画框 -> Left -> 外观 -> Right -> 极夜暖金 -> Down -> 建筑画框 -> Right -> 黑胶唱机 -> OK
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
            label("建筑画框", focused = true)
            // Left from leftmost gallery card must return directly to left Settings rail ("外观")!
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT)
            label("外观", focused = true)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
            label("极夜暖金", focused = true)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
            label("建筑画框", focused = true)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
            label("黑胶唱机", focused = true)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            await("galleryStyle persisted to vinyl") { true.takeIf { activity.galleryStyle == "vinyl" } }

            // 2) Open Player with a lyrical track and verify 画框 button directly enters 黑胶唱机!
            val vocalSong = Song(
                "demo",
                JSONObject()
                    .put("id", "track-vinyl")
                    .put("title", "夜的第七章")
                    .put("artist", "周杰伦")
                    .put("album", "依然范特西")
                    .put("artwork", server.url("/cover-a.png").toString())
                    .put("duration", 228),
                "无损音源",
            )
            instrumentation.runOnMainSync {
                activity.queue = listOf(vocalSong)
                activity.queueIndex = 0
                activity.durationMs = 228_000L
                activity.positionMs = 96_000L
                activity.streamSeekable = true
                activity.streamFormat = "FLAC 24-bit / 96kHz"
                activity.playbackPhase = PlaybackPhase.Ready
                activity.playbackDetail = ""
                activity.lyrics = listOf(
                    LyricLine(88_000L, "1983年小巷 12月晴朗"),
                    LyricLine(94_000L, "如果邪恶 是华丽残酷的乐章"),
                    LyricLine(102_000L, "它的终场 我会亲手写上"),
                )
                activity.lyricStatus = LyricStatus.Ready
                activity.playing = true
                activity.playerOpen = true
            }
            label("播放进度", focused = true)
            // Move Up to top chrome: immersive -> Right -> gallery ("画框")
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_UP)
            label("沉浸", focused = true)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
            label("画框", focused = true)
            label("氛围画框 · 黑胶唱机")
            // Press OK to enter Vinyl Turntable gallery directly!
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            label("周杰伦 · 依然范特西")
            label("如果邪恶 是华丽残酷的乐章")

            // Pause playback to verify paused badge & tonearm lift state!
            instrumentation.runOnMainSync {
                activity.playing = false
            }
            label("已暂停 · 按确定继续")

            // Live-switch galleryStyle to Poster ("静夜画报") & Architect ("建筑画框")!
            instrumentation.runOnMainSync {
                activity.playing = true
                activity.updatePreference("galleryStyle", "poster")
            }
            label("周杰伦 · 依然范特西")

            instrumentation.runOnMainSync {
                activity.updatePreference("galleryStyle", "architect")
            }
            label("周杰伦")

            // Exit gallery back to Standard Player with Back key!
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            label("画框", focused = true)
            label("氛围画框 · 建筑画框")

            // 3) Verify Instrumental / No-Lyric Quiet Breathing State in Standard & Immersion!
            val instSong = Song(
                "demo",
                JSONObject()
                    .put("id", "track-inst")
                    .put("title", "Merry Christmas Mr. Lawrence")
                    .put("artist", "坂本龙一")
                    .put("album", "1996")
                    .put("artwork", server.url("/cover-b.png").toString())
                    .put("duration", 276),
                "无损音源",
            )
            instrumentation.runOnMainSync {
                activity.queue = listOf(instSong)
                activity.queueIndex = 0
                activity.durationMs = 276_000L
                activity.positionMs = 92_000L
                activity.lyrics = emptyList()
                activity.lyricStatus = LyricStatus.Empty("纯音乐 · 暂无歌词")
                activity.playing = true
            }
            // Both visual quiet caption AND legacy accessibility contentDescription must resolve!
            label("纯音乐 · 静听此刻")
            label("纯音乐 · 暂无歌词")

            // Enter Immersion to verify Immersion Quiet Breathing State!
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT)
            label("沉浸", focused = true)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            label("纯音乐 · 静听此刻")
            label("纯音乐 · 暂无歌词")

            assertEquals("architect", activity.galleryStyle)
            assertTrue(activity.playerOpen)
        } finally {
            runCatching { server.shutdown() }
        }
    }
}
