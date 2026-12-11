package tv.prism

import android.content.res.Configuration
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.prism.catalog.Discovery
import tv.prism.diagnostics.DiagnosticReportBuilder
import tv.prism.diagnostics.DiagnosticsCollector
import tv.prism.diagnostics.DiagnosticsTracker
import tv.prism.diagnostics.EnvironmentDiagnosticsSnapshot
import tv.prism.diagnostics.MemoryCacheSnapshot
import tv.prism.diagnostics.PlaybackDiagnosticsSnapshot
import tv.prism.diagnostics.PluginHealthStatus
import tv.prism.playback.PlaybackStallWatchdog
import tv.prism.playback.StallAction
import tv.prism.sources.Plugin
import tv.prism.ui.widgets.ActiveInputSession
import tv.prism.ui.widgets.shouldReportHardwareKeyboardSuppression

class TvFeedbackRegressionUnitTest {

    @Test
    fun tvNeverReportsHardwareKeyboardImeSuppressionEvenWithRemoteKeys() {
        assertFalse(
            shouldReportHardwareKeyboardSuppression(
                isTv = true,
                keyboard = Configuration.KEYBOARD_12KEY,
                hardKeyboardHidden = Configuration.HARDKEYBOARDHIDDEN_NO,
                hasPhysicalAlphabeticKeyboard = true,
                showImeWithHardKeyboard = false,
            ),
        )
        assertFalse(
            shouldReportHardwareKeyboardSuppression(
                isTv = true,
                keyboard = Configuration.KEYBOARD_QWERTY,
                hardKeyboardHidden = Configuration.HARDKEYBOARDHIDDEN_NO,
                hasPhysicalAlphabeticKeyboard = true,
                showImeWithHardKeyboard = false,
            ),
        )
        // Non-TV 12-key keypad (e.g. steering wheel buttons) must not be treated as a QWERTY keyboard.
        assertFalse(
            shouldReportHardwareKeyboardSuppression(
                isTv = false,
                keyboard = Configuration.KEYBOARD_12KEY,
                hardKeyboardHidden = Configuration.HARDKEYBOARDHIDDEN_NO,
                hasPhysicalAlphabeticKeyboard = true,
                showImeWithHardKeyboard = false,
            ),
        )
        // Non-TV without an actual non-virtual alphabetic keyboard must not blame external keyboard policy.
        assertFalse(
            shouldReportHardwareKeyboardSuppression(
                isTv = false,
                keyboard = Configuration.KEYBOARD_QWERTY,
                hardKeyboardHidden = Configuration.HARDKEYBOARDHIDDEN_NO,
                hasPhysicalAlphabeticKeyboard = false,
                showImeWithHardKeyboard = false,
            ),
        )
        // Non-TV with a real physical QWERTY keyboard and show_ime_with_hard_keyboard=0 still reports suppression.
        assertTrue(
            shouldReportHardwareKeyboardSuppression(
                isTv = false,
                keyboard = Configuration.KEYBOARD_QWERTY,
                hardKeyboardHidden = Configuration.HARDKEYBOARDHIDDEN_NO,
                hasPhysicalAlphabeticKeyboard = true,
                showImeWithHardKeyboard = false,
            ),
        )
        assertFalse(
            shouldReportHardwareKeyboardSuppression(
                isTv = false,
                keyboard = Configuration.KEYBOARD_QWERTY,
                hardKeyboardHidden = Configuration.HARDKEYBOARDHIDDEN_NO,
                hasPhysicalAlphabeticKeyboard = true,
                showImeWithHardKeyboard = true,
            ),
        )
    }

    @Test
    fun activeInputSessionTracksEditingRefCountSafely() {
        ActiveInputSession.resetForTest()
        try {
            assertFalse(ActiveInputSession.isEditing)
            ActiveInputSession.acquire()
            assertTrue(ActiveInputSession.isEditing)
            ActiveInputSession.acquire()
            ActiveInputSession.release()
            assertTrue(ActiveInputSession.isEditing)
            ActiveInputSession.release()
            assertFalse(ActiveInputSession.isEditing)
            ActiveInputSession.release()
            assertFalse(ActiveInputSession.isEditing)
        } finally {
            ActiveInputSession.resetForTest()
        }
    }

    @Test
    fun recommendationChoicesDropsDefaultRecommendDuplicateAndDuplicateTitles() {
        fun tag(id: String, title: String) = JSONObject().put("id", id).put("title", title)

        val tags = listOf(
            tag("rec-default", "推荐"),
            tag("p1", "华语"),
            tag("p2", "流行"),
            tag("p3", "轻音乐"),
            tag("dup-rec", " 推荐 "),
            tag("dup-pop", "流行"),
            tag("hot", "热门推荐"),
            tag("rock", "摇滚"),
        )

        val choices = Discovery.recommendationChoices(tags, pinnedCount = 4)
        assertEquals(listOf("华语", "流行", "轻音乐"), choices.take(3).map { it.first })
        assertEquals(listOf("热门推荐", "摇滚"), choices.drop(3).map { it.first })
        assertTrue(choices.none { it.first == "推荐" })
    }

    @Test
    fun duplicateTitleDoesNotPoisonSeenIdsForSubsequentTagWithSameId() {
        fun tag(id: String, title: String) = JSONObject().put("id", id).put("title", title)

        // (1, 流行) keeps id=1 & title=流行; (2, 流行) drops on duplicate title and must NOT poison id=2.
        val pinnedTags = listOf(tag("1", "流行"), tag("2", "流行"), tag("2", "摇滚"))
        assertEquals(
            listOf("流行", "摇滚"),
            Discovery.recommendationChoices(pinnedTags, pinnedCount = 3).map { it.first },
        )
        assertEquals(
            listOf("流行", "摇滚"),
            Discovery.recommendationChoices(pinnedTags, pinnedCount = 0).map { it.first },
        )

        val seenIds = HashSet<String>()
        val seenTitles = HashSet<String>()
        assertTrue(Discovery.acceptDistinctCategoryTag("1", "流行", seenIds, seenTitles))
        assertFalse(Discovery.acceptDistinctCategoryTag("2", "流行", seenIds, seenTitles))
        assertTrue("2" !in seenIds)
        assertTrue(Discovery.acceptDistinctCategoryTag("2", "摇滚", seenIds, seenTitles))
    }

    @Test
    fun disabledPluginsDoNotShowSeededLatencyOrAbnormalHealthInDiagnostics() {
        val tracker = DiagnosticsTracker(clockMs = { 1_735_000_000_000L })
        val enabledPlugin = Plugin(
            id = "p-enabled",
            url = "https://example.test/enabled.js",
            source = "module.exports = { platform: 'EnabledSource' };",
            metadata = JSONObject().put("platform", "EnabledSource").put("version", "1.0.0").put("search", true),
            variables = JSONObject(),
            enabled = true,
        )
        val disabledPlugin = Plugin(
            id = "p-disabled",
            url = "https://example.test/disabled.js",
            source = "module.exports = { platform: 'DisabledSource' };",
            metadata = JSONObject().put("platform", "DisabledSource").put("version", "1.0.0").put("search", true),
            variables = JSONObject(),
            enabled = false,
        )

        // Historical search latencies seeded before plugin state sync (mirrors startup order).
        tracker.seedLatencies(mapOf("p-enabled" to 420L, "p-disabled" to 2_600L))
        tracker.updatePluginNames(listOf(enabledPlugin, disabledPlugin))
        // Subsequent reloadLatencies() must also ignore disabled plugins.
        tracker.seedLatencies(mapOf("p-disabled" to 3_100L))
        tracker.recordPluginCallSuccess("p-disabled", "search", 1_900L)

        val enabledHealth = tracker.healthOf("p-enabled")
        val disabledHealth = tracker.healthOf("p-disabled")
        assertEquals(PluginHealthStatus.HEALTHY, enabledHealth.status)
        assertEquals(420L, enabledHealth.recentLatencyMs)
        assertEquals(PluginHealthStatus.IDLE, disabledHealth.status)
        assertNull(disabledHealth.recentLatencyMs)

        val summaries = DiagnosticsCollector.summarizePlugins(listOf(enabledPlugin, disabledPlugin), tracker)
        val report = DiagnosticReportBuilder.buildMarkdown(
            environment = EnvironmentDiagnosticsSnapshot(
                appVersionName = "0.14.0",
                appVersionCode = 15,
                androidRelease = "11",
                androidSdkInt = 30,
                manufacturer = "Test",
                model = "TV",
                screenResolutionPx = "1920×1080",
                screenDpi = 320,
                displayProfile = "电视/大屏",
                webViewPackage = "com.google.android.webview",
                webViewVersion = "120.0",
            ),
            plugins = summaries,
            playback = PlaybackDiagnosticsSnapshot(),
            memory = MemoryCacheSnapshot(
                heapUsedMb = 64,
                heapMaxMb = 512,
                imageCacheBytes = 0L,
                mediaSourceCacheBytes = 0L,
                tempAndLogBytes = 0L,
                totalCacheBytes = 0L,
            ),
            events = emptyList(),
            generatedAtMs = 1_735_000_000_000L,
        )

        assertTrue(report.contains("**EnabledSource** (v1.0.0) · 已启用 · 健康状态：正常 · 420ms"))
        assertTrue(report.contains("**DisabledSource** (v1.0.0) · 已停用 · 健康状态：已停用"))
        assertFalse(report.contains("2.6s"))
        assertFalse(report.contains("3.1s"))
    }

    @Test
    fun stallWatchdogEscalatesWhenBufferingCreepsWithoutPlaybackProgress() {
        val watchdog = PlaybackStallWatchdog(
            bufferingStallMs = 15_000L,
            maxContinuousBufferingMs = 25_000L,
        )
        // Simulate a stream whose bufferedPosition inches forward every 4s while playback position stays at 0.
        var now = 1_000L
        var buffered = 0L
        assertEquals(
            StallAction.None,
            watchdog.observe("qishui:1", "m1", 0L, androidx.media3.common.Player.STATE_BUFFERING, true, false, now, buffered),
        )
        repeat(5) {
            now += 4_000L
            buffered += 500L
            assertEquals(
                StallAction.None,
                watchdog.observe("qishui:1", "m1", 0L, androidx.media3.common.Player.STATE_BUFFERING, true, false, now, buffered),
            )
        }
        // At +25s total continuous buffering with zero playback progress, watchdog must trigger Reconnect.
        now += 5_000L
        buffered += 500L
        assertEquals(
            StallAction.Reconnect(0L),
            watchdog.observe("qishui:1", "m1", 0L, androidx.media3.common.Player.STATE_BUFFERING, true, false, now, buffered),
        )
    }
}
