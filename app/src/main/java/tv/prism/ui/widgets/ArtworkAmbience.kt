package tv.prism.ui.widgets

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.palette.graphics.Palette
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import tv.prism.library.Song
import tv.prism.playback.playbackArtworkCandidates
import tv.prism.sources.paletteSample

/** The palette and the masked player backdrop use the same software sample (at most 96×96). */
internal data class AmbienceSample(val url: String, val bitmap: Bitmap, val colors: List<Int>)

private object AmbienceCache {
    private val cache = object : LinkedHashMap<String, AmbienceSample>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AmbienceSample>?) = size > 24
    }
    private val pending = HashMap<String, Deferred<AmbienceSample?>>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Synchronized fun clear() {
        cache.clear()
        pending.clear()
    }

    @Synchronized fun lookup(url: String): AmbienceSample? = cache[url]

    suspend fun resolve(context: Context, url: String): AmbienceSample? {
        val job = synchronized(this) {
            cache[url]?.let { return it }
            pending.getOrPut(url) {
                scope.async(start = CoroutineStart.LAZY) {
                    val sample = load(context, url)
                    synchronized(this@AmbienceCache) {
                        if (pending[url] === coroutineContext.job && sample != null) cache[url] = sample
                    }
                    sample
                }.also { task ->
                    task.invokeOnCompletion {
                        synchronized(this@AmbienceCache) { if (pending[url] === task) pending.remove(url) }
                    }
                }
            }
        }
        return job.await()
    }

    private suspend fun load(context: Context, url: String): AmbienceSample? {
        return try {
            val request = ImageRequest.Builder(context).paletteSample(url).build()
            val result = context.imageLoader.execute(request) as? SuccessResult ?: return null
            val bitmap = (result.drawable as? BitmapDrawable)?.bitmap ?: return null
            val palette = Palette.from(bitmap).generate()
            val colors = listOfNotNull(
                palette.mutedSwatch?.rgb, palette.vibrantSwatch?.rgb, palette.darkMutedSwatch?.rgb,
            ).distinct().ifEmpty { listOfNotNull(palette.dominantSwatch?.rgb) }
            AmbienceSample(url, bitmap, colors)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }
}

internal fun clearAmbienceCache() = AmbienceCache.clear()

@Composable
internal fun rememberAmbience(song: Song?): List<Int> = rememberAmbienceSample(song)?.colors.orEmpty()

@Composable
internal fun rememberAmbienceSample(song: Song?): AmbienceSample? {
    if (LocalAuraVisualTier.current == AuraVisualTier.Lite) return null
    val c = LocalPrismColors.current
    if (c.isMonoPalette()) return null
    val context = LocalContext.current.applicationContext
    val candidates = playbackArtworkCandidates(song).filter(::isValidArtworkUrl)
    if (candidates.isEmpty()) return null
    val initial = remember(candidates) { candidates.firstNotNullOfOrNull(AmbienceCache::lookup) }
    val raw = produceState(initialValue = initial, candidates) {
        // produceState retains the previous value across key changes. Only bridge a short loading gap.
        if (initial != null) value = initial
        val expirePrevious = if (value != null && value?.url !in candidates) launch {
            delay(600L)
            value = null
        } else null
        try {
            value = candidates.firstNotNullOfOrNull { AmbienceCache.resolve(context, it) }
        } finally {
            expirePrevious?.cancel()
        }
    }.value ?: return null
    return remember(raw, c.isLight) {
        raw.copy(colors = raw.colors.map { calibrateAmbienceColor(Color(it), c.isLight).toArgb() })
    }
}
