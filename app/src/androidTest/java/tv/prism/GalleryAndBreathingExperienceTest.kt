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
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.tv.material3.MaterialTheme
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
import org.junit.Assert.assertFalse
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
import tv.prism.ui.playback.AmbientGallery
import tv.prism.ui.playback.GalleryStyle
import tv.prism.ui.playback.Immersion
import tv.prism.ui.playback.lyricSizes
import tv.prism.ui.widgets.LocalPrismColors
import tv.prism.ui.widgets.prismColors
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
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
        instrumentation.setInTouchMode(false)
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

    private suspend fun label(name: String, focused: Boolean = false): AccessibilityNodeInfo = await(name) {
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

    private fun injectTouch(downTime: Long, eventTime: Long, action: Int, x: Float, y: Float) {
        val props = arrayOf(MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            pressure = if (action == MotionEvent.ACTION_UP) 0f else 1f
            size = 1f
        })
        val ev = MotionEvent.obtain(
            downTime, eventTime, action, 1, props, coords,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        try {
            instrumentation.uiAutomation.injectInputEvent(ev, false)
        } finally {
            ev.recycle()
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
    fun galleryStylesSettingsNavigationPlayerSwitchFastScrubAndQuietBreathingState() = runBlocking<Unit> {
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

            // 1) Settings -> 外观: verify Left/Right traversal across ALL 3 gallery preview cards -> rail.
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

            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
            label("建筑画框", focused = true)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
            label("黑胶唱机", focused = true)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
            label("静夜画报", focused = true)
            // Step left through all 3 cards back to left Settings rail ("外观")!
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT)
            label("黑胶唱机", focused = true)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT)
            label("建筑画框", focused = true)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT)
            label("外观", focused = true)

            // Re-enter and select "黑胶唱机"
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
            label("极夜暖金", focused = true)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
            label("建筑画框", focused = true)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
            label("黑胶唱机", focused = true)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            await("galleryStyle persisted to vinyl") { true.takeIf { activity.galleryStyle == "vinyl" } }

            // 2) Open Player: verify fast 25ms progress-rail flick accuracy (P1) AND live hint sync (#6)!
            val vocalSong = Song(
                "demo",
                JSONObject()
                    .put("id", "track-vinyl")
                    .put("title", "夜的第七章")
                    .put("artist", "周杰伦")
                    .put("album", "依然范特西")
                    .put("artwork", server.url("/cover-a.png").toString())
                    .put("duration", 180),
                "无损音源",
            )
            instrumentation.runOnMainSync {
                activity.queue = listOf(vocalSong)
                activity.queueIndex = 0
                activity.durationMs = 180_000L
                activity.positionMs = 30_000L
                activity.streamSeekable = true
                activity.streamFormat = "FLAC 24-bit / 96kHz"
                activity.playbackPhase = PlaybackPhase.Ready
                activity.playbackDetail = ""
                activity.lyrics = listOf(
                    LyricLine(88_000L, "1983年小巷 12月晴朗"),
                    LyricLine(94_000L, "如果邪恶 是华丽残酷的乐章"),
                    LyricLine(150_000L, "它的终场 我会亲手写上"),
                )
                activity.lyricStatus = LyricStatus.Ready
                activity.playing = true
                activity.playerOpen = true
            }
            val railNode = label("播放进度", focused = true)
            val railBounds = Rect().also(railNode::getBoundsInScreen)
            assertTrue("Rail must have valid width: $railBounds", railBounds.width() > 200)

            // Inject a sub-30ms fast horizontal swipe from 18% -> 52% -> 78% of rail width.
            val startX = railBounds.left + railBounds.width() * 0.18f
            val midX = railBounds.left + railBounds.width() * 0.52f
            val endX = railBounds.left + railBounds.width() * 0.78f
            val railY = railBounds.exactCenterY()
            val downAt = SystemClock.uptimeMillis()
            injectTouch(downAt, downAt, MotionEvent.ACTION_DOWN, startX, railY)
            injectTouch(downAt, downAt + 8L, MotionEvent.ACTION_MOVE, midX, railY)
            injectTouch(downAt, downAt + 16L, MotionEvent.ACTION_MOVE, endX, railY)
            injectTouch(downAt, downAt + 24L, MotionEvent.ACTION_UP, endX, railY)

            val expectedSeekMs = (180_000L * 0.78).toLong() // 140_400ms
            await("fast 24ms drag commits target ~78% ($expectedSeekMs ms)") {
                true.takeIf { abs(activity.positionMs - expectedSeekMs) <= 6_500L }
            }
            instrumentation.setInTouchMode(false)
            instrumentation.waitForIdleSync()

            // Restore D-pad focus to 画框 and verify live hint sync when Phone H5 changes galleryStyle!
            val galleryBtn = await("gallery button focusable") {
                nodes().firstOrNull { it.contentDescription?.toString() == "画框" && it.isFocusable }
            }
            assertTrue(galleryBtn.performAction(AccessibilityNodeInfo.ACTION_FOCUS))
            label("画框", focused = true)
            label("氛围画框 · 黑胶唱机")

            // Simulate Phone H5 changing galleryStyle while TV focus remains on 画框!
            instrumentation.runOnMainSync {
                activity.updatePreference("galleryStyle", "poster")
            }
            label("氛围画框 · 静夜画报")
            instrumentation.runOnMainSync {
                activity.updatePreference("galleryStyle", "vinyl")
            }
            label("氛围画框 · 黑胶唱机")

            // 3) Enter Vinyl gallery, then verify Poster (no clock/date + lyricStatus differentiation) & Architect (long orchestral artist)!
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            label("周杰伦 · 依然范特西")
            await("Vinyl clock date visible") {
                nodes().firstOrNull {
                    val t = it.text?.toString().orEmpty()
                    t.contains("月") && t.contains("日")
                }
            }

            // Switch to Poster ("静夜画报") and verify Crossfade settles with NO clock/date node!
            instrumentation.runOnMainSync {
                activity.updatePreference("galleryStyle", "poster")
            }
            await("Poster unmounts clock/date after Crossfade") {
                true.takeIf {
                    nodes().none {
                        val t = it.text?.toString().orEmpty()
                        t.contains("月") && t.contains("日")
                    }
                }
            }
            // Verify Poster distinguishes LyricStatus.Loading vs Error vs Empty (#7)!
            instrumentation.runOnMainSync {
                activity.lyrics = emptyList()
                activity.lyricStatus = LyricStatus.Loading
            }
            await("Poster loading hides premature 静听此刻") {
                true.takeIf { nodes().none { it.text?.toString() == "静听此刻" } }
            }
            instrumentation.runOnMainSync {
                activity.lyricStatus = LyricStatus.Error
            }
            label(LyricStatus.Error.message)
            instrumentation.runOnMainSync {
                activity.lyricStatus = LyricStatus.Empty("暂无歌词")
            }
            label("静听此刻")

            // Switch to Architect ("建筑画框") with a very long orchestral artist (#5) and verify song title stays wide & visible!
            val orchestralSong = Song(
                "demo",
                JSONObject()
                    .put("id", "track-orch")
                    .put("title", "第九交响曲")
                    .put("artist", "柏林爱乐乐团 / 赫伯特·冯·卡拉扬 / 维也纳歌唱协会合唱团 / 欧洲音乐节联合交响乐团")
                    .put("artwork", server.url("/cover-a.png").toString())
                    .put("duration", 420),
                "古典音源",
            )
            instrumentation.runOnMainSync {
                activity.queue = listOf(orchestralSong)
                activity.queueIndex = 0
                activity.updatePreference("galleryStyle", "architect")
            }
            await("Architect clock date restored") {
                nodes().firstOrNull {
                    val t = it.text?.toString().orEmpty()
                    t.contains("月") && t.contains("日")
                }
            }
            val titleNode = label("第九交响曲")
            val titleRect = Rect().also(titleNode::getBoundsInScreen)
            val minTitlePx = (60 * context.resources.displayMetrics.density).roundToInt()
            assertTrue("Song title must remain clearly visible alongside long artist: $titleRect", titleRect.width() >= minTitlePx)

            // Exit gallery back to Standard Player with Back key!
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            label("画框", focused = true)

            // 4) Verify Instrumental Quiet Breathing State & occluded semantics isolation in Immersion!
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
            label("纯音乐 · 静听此刻")
            label("纯音乐 · 暂无歌词")

            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT)
            label("沉浸", focused = true)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            await("Immersion foreground owns sole quiet-breathing accessibility node") {
                val matches = nodes().filter { it.text?.toString() == "纯音乐 · 静听此刻" }
                true.takeIf { matches.size == 1 }
            }
            label("纯音乐 · 暂无歌词")
        } finally {
            runCatching { server.shutdown() }
        }
    }

    @Test
    fun compact640x360AndScaledFont115NeverOverlapProgressRail() = runBlocking<Unit> {
        val activity = startIsolated()
        await("appReady") { true.takeIf { activity.appReady } }

        val song = Song(
            "local",
            JSONObject()
                .put("id", "compact-track")
                .put("title", "Merry Christmas Mr. Lawrence")
                .put("artist", "坂本龙一")
                .put("album", "1996")
                .put("duration", 276),
            "本地音乐",
        )
        val showPoster = mutableStateOf(false)
        val lyricState = mutableStateOf<LyricStatus>(LyricStatus.Empty("本地文件暂无歌词", local = true))
        val clockState = mutableLongStateOf(92_000L)

        instrumentation.runOnMainSync {
            activity.setContent {
                val base = LocalDensity.current
                val compactScaledDensity = Density(density = base.density, fontScale = 1.15f)
                CompositionLocalProvider(
                    LocalDensity provides compactScaledDensity,
                    LocalPrismColors provides prismColors("gold"),
                ) {
                    MaterialTheme {
                        Box(Modifier.size(640.dp, 360.dp), contentAlignment = Alignment.Center) {
                            val focus = remember { FocusRequester() }
                            if (!showPoster.value) {
                                Immersion(
                                    song = song,
                                    lyrics = emptyList(),
                                    lyricStatus = lyricState.value,
                                    showLyricPane = false,
                                    clock = clockState,
                                    lyricClock = clockState,
                                    duration = 276_000L,
                                    active = -1,
                                    sizes = lyricSizes("标准", immersion = true),
                                    subLyrics = true,
                                    playing = true,
                                    phase = PlaybackPhase.Ready,
                                    level = 0,
                                    barVisible = true,
                                    motion = false,
                                    focus = focus,
                                    onPlay = {},
                                    onInteraction = {},
                                    seekHint = "",
                                    message = "",
                                    canSeek = true,
                                    oledPixelShift = false,
                                )
                            } else {
                                AmbientGallery(
                                    song = song,
                                    lyrics = emptyList(),
                                    lyricStatus = lyricState.value,
                                    active = -1,
                                    clock = clockState,
                                    duration = 276_000L,
                                    playing = true,
                                    phase = PlaybackPhase.Ready,
                                    level = 0,
                                    barVisible = true,
                                    motion = false,
                                    focus = focus,
                                    onPlay = {},
                                    onInteraction = {},
                                    seekHint = "",
                                    message = "",
                                    canSeek = true,
                                    oledPixelShift = false,
                                    galleryStyle = GalleryStyle.Poster.id,
                                )
                            }
                        }
                    }
                }
            }
        }

        // 1) Compact 640x360 @ 1.15x fontScale in Immersion ("本地文件暂无歌词"): must sit strictly above bottom deck!
        val immersionCaption = label("本地文件暂无歌词")
        val immersionClock = label("01:32")
        val immCapRect = Rect().also(immersionCaption::getBoundsInScreen)
        val immClockRect = Rect().also(immersionClock::getBoundsInScreen)
        val railClearancePx = (16 * context.resources.displayMetrics.density).roundToInt()
        assertTrue(
            "Immersion caption ($immCapRect) must sit cleanly above progress rail & clock ($immClockRect)",
            immCapRect.bottom <= immClockRect.top - railClearancePx,
        )

        // 2) Compact 640x360 @ 1.15x fontScale in Poster gallery ("静听此刻"): must also sit strictly above bottom deck!
        instrumentation.runOnMainSync {
            lyricState.value = LyricStatus.Empty("暂无歌词")
            showPoster.value = true
        }
        val posterCaption = label("静听此刻")
        val posterClock = label("01:32")
        val posterCapRect = Rect().also(posterCaption::getBoundsInScreen)
        val posterClockRect = Rect().also(posterClock::getBoundsInScreen)
        assertTrue(
            "Poster quiet caption ($posterCapRect) must sit cleanly above progress rail & clock ($posterClockRect)",
            posterCapRect.bottom <= posterClockRect.top - railClearancePx,
        )
    }

    @Test
    fun consecutiveFocusLossBackKeysDoNotStickSwallowedFlag() = runBlocking<Unit> {
        val activity = startIsolated()
        await("appReady") { true.takeIf { activity.appReady } }

        val backCount = AtomicInteger(0)
        instrumentation.runOnMainSync {
            activity.onBackPressedDispatcher.addCallback(
                activity,
                object : OnBackPressedCallback(true) {
                    override fun handleOnBackPressed() {
                        backCount.incrementAndGet()
                    }
                },
            )
        }

        val throwNoFocus: (KeyEvent) -> Boolean = {
            throw IllegalStateException("Event can't be processed because we do not have an active focus target.")
        }

        // First focus-loss BACK press (DOWN throws -> wakeKeys records BACK -> UP consumed by wakeKeys)
        instrumentation.runOnMainSync {
            val t1 = SystemClock.uptimeMillis()
            assertTrue(activity.handleActivityKeyEvent(KeyEvent(t1, t1, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0), throwNoFocus))
            assertTrue(activity.handleActivityKeyEvent(KeyEvent(t1, t1 + 20L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0), throwNoFocus))
            assertFalse("swallowedBackDown must reset after wakeKeys absorbs ACTION_UP", activity.swallowedBackDown)
            assertFalse("observedBackDown must reset after wakeKeys absorbs ACTION_UP", activity.observedBackDown)
        }
        assertEquals(1, backCount.get())

        // Second consecutive focus-loss BACK press in the same window must still fire onBackPressed!
        instrumentation.runOnMainSync {
            val t2 = SystemClock.uptimeMillis()
            assertTrue(activity.handleActivityKeyEvent(KeyEvent(t2, t2, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0), throwNoFocus))
            assertTrue(activity.handleActivityKeyEvent(KeyEvent(t2, t2 + 20L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0), throwNoFocus))
            assertFalse(activity.swallowedBackDown)
        }
        assertEquals("Second focus-loss BACK must not be eaten", 2, backCount.get())
    }
}
