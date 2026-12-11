package tv.prism.ui.widgets

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.size.Precision
import java.util.Locale
import tv.prism.library.Song
import tv.prism.sources.ArtworkUrls

private val LEADING_MONOGRAM_PUNCT_RE = Regex("^[\\s\\[【(（《\"'#「『]+")

internal fun artworkMonogramInitial(title: String): String {
    val cleaned = title.replace(LEADING_MONOGRAM_PUNCT_RE, "").trim()
    val source = cleaned.ifEmpty { title.trim() }
    if (source.isEmpty()) return "♪"
    return String(Character.toChars(source.codePointAt(0))).uppercase(Locale.ROOT)
}

internal data class CoverArtworkSource(
    val url: String,
    val cacheIdentityUrl: String,
    val placeholderCacheKey: String?,
    val fallbackOnError: () -> Boolean,
)

@Composable
internal fun rememberCoverArtworkSource(artwork: String, sampleSize: Int?): CoverArtworkSource {
    val isHighResTarget = sampleSize == null || sampleSize >= 720
    val preferred = remember(artwork, sampleSize) {
        when {
            isHighResTarget -> ArtworkUrls.highResOrNull(artwork)
            sampleSize in 1..360 -> ArtworkUrls.thumbnailOrNull(artwork, sampleSize)
            else -> null
        }
    }
    var fellBack by remember(artwork, sampleSize) { mutableStateOf(false) }
    val usingPreferred = preferred != null && !fellBack
    return CoverArtworkSource(
        url = if (usingPreferred) preferred!! else artwork,
        cacheIdentityUrl = artwork,
        placeholderCacheKey = if (isHighResTarget && usingPreferred) "$artwork#s128" else null,
        fallbackOnError = {
            if (usingPreferred) {
                fellBack = true
                true
            } else {
                false
            }
        },
    )
}

@Composable
internal fun coverRequest(
    url: String,
    sampleSize: Int? = 280,
    crossfadeMs: Int = 180,
    placeholderCacheKey: String? = null,
    cacheKeyBase: String = url,
): ImageRequest {
    val context = LocalContext.current
    val motion = LocalAuraMotion.current
    val tier = LocalAuraVisualTier.current
    val fade = if (motion && tier != AuraVisualTier.Lite) crossfadeMs else 0
    return remember(context, url, cacheKeyBase, sampleSize, fade, placeholderCacheKey) {
        ImageRequest.Builder(context)
            .data(url)
            .memoryCacheKey(if (sampleSize != null) "$cacheKeyBase#s$sampleSize" else "$cacheKeyBase#full")
            .apply {
                if (placeholderCacheKey != null) placeholderMemoryCacheKey(placeholderCacheKey)
                if (sampleSize != null) {
                    size(sampleSize)
                    precision(if (sampleSize <= 320) Precision.INEXACT else Precision.EXACT)
                } else {
                    size(1080)
                    precision(Precision.INEXACT)
                }
                if (fade > 0) crossfade(fade) else crossfade(false)
            }
            .build()
    }
}

@Composable
internal fun CoverArt(song: Song?, modifier: Modifier = Modifier, radius: Dp = 12.dp, sampleSize: Int? = 280) {
    MusicArtwork(
        song?.title.orEmpty(),
        song?.artwork.orEmpty(),
        modifier.clip(RoundedCornerShape(radius)),
        sampleSize = sampleSize,
    )
}

internal fun isValidArtworkUrl(url: String): Boolean {
    val trimmed = url.trim()
    return trimmed.startsWith("http://") || trimmed.startsWith("https://") || trimmed.startsWith("content://")
}

/**
 * Pure UI-derived cover rule for playlists and song collections:
 * - Valid explicit cover wins (renders single cover unchanged).
 * - Otherwise scans [songs] in order for up to 4 distinct valid artwork URLs:
 *   - 0 URLs -> empty list (default placeholder)
 *   - 1..3 URLs -> first URL only (full-bleed single cover, never a half-empty 2x2 grid)
 *   - >= 4 URLs -> first 4 distinct URLs in order (2x2 collage)
 */
internal fun resolveCollectionArtworks(explicitArtwork: String, songs: List<Song>): List<String> {
    val explicit = explicitArtwork.trim()
    if (isValidArtworkUrl(explicit)) return listOf(explicit)
    val distinct = ArrayList<String>(4)
    for (song in songs) {
        val candidate = song.artwork.trim()
        if (isValidArtworkUrl(candidate) && candidate !in distinct) {
            distinct.add(candidate)
            if (distinct.size == 4) break
        }
    }
    return when {
        distinct.isEmpty() -> emptyList()
        distinct.size < 4 -> listOf(distinct.first())
        else -> distinct
    }
}

@Composable
internal fun MusicCollageArtwork(
    title: String,
    artworkUrls: List<String>,
    modifier: Modifier = Modifier,
    sampleSize: Int? = 280,
    tileSampleSize: Int = 160,
) {
    if (artworkUrls.size < 4) {
        MusicArtwork(
            title = title,
            artwork = artworkUrls.firstOrNull().orEmpty(),
            modifier = modifier,
            sampleSize = sampleSize,
        )
        return
    }
    val c = LocalPrismColors.current
    val gap = 1.dp
    Column(
        modifier = modifier
            .background(c.background.copy(alpha = 0.5f))
            .semantics { contentDescription = "${title}封面" },
        verticalArrangement = Arrangement.spacedBy(gap),
    ) {
        Row(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(gap),
        ) {
            MusicArtwork(
                title = title,
                artwork = artworkUrls[0],
                modifier = Modifier.weight(1f).fillMaxHeight(),
                sampleSize = tileSampleSize,
                contentDescription = null,
            )
            MusicArtwork(
                title = title,
                artwork = artworkUrls[1],
                modifier = Modifier.weight(1f).fillMaxHeight(),
                sampleSize = tileSampleSize,
                contentDescription = null,
            )
        }
        Row(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(gap),
        ) {
            MusicArtwork(
                title = title,
                artwork = artworkUrls[2],
                modifier = Modifier.weight(1f).fillMaxHeight(),
                sampleSize = tileSampleSize,
                contentDescription = null,
            )
            MusicArtwork(
                title = title,
                artwork = artworkUrls[3],
                modifier = Modifier.weight(1f).fillMaxHeight(),
                sampleSize = tileSampleSize,
                contentDescription = null,
            )
        }
    }
}

@Composable
internal fun MusicCollageArtwork(
    title: String,
    explicitArtwork: String,
    songs: List<Song>,
    modifier: Modifier = Modifier,
    sampleSize: Int? = 280,
    tileSampleSize: Int = 160,
) {
    val resolved = remember(explicitArtwork, songs) {
        resolveCollectionArtworks(explicitArtwork, songs)
    }
    MusicCollageArtwork(
        title = title,
        artworkUrls = resolved,
        modifier = modifier,
        sampleSize = sampleSize,
        tileSampleSize = tileSampleSize,
    )
}

@Composable
internal fun MusicArtwork(
    title: String,
    artwork: String,
    modifier: Modifier = Modifier,
    sampleSize: Int? = 280,
    contentDescription: String? = "${title}封面",
) {
    val c = LocalPrismColors.current
    val trimmedArtwork = artwork.trim()
    val hasArtwork = isValidArtworkUrl(trimmedArtwork)
    val source = rememberCoverArtworkSource(trimmedArtwork, sampleSize)
    var loaded by remember(trimmedArtwork) { mutableStateOf(false) }
    var loadFailed by remember(trimmedArtwork) { mutableStateOf(false) }
    val showTintedMonogram = !hasArtwork || loadFailed
    val marqueeSuspended = LocalMarqueeSuspended.current
    val rapidNavigation = if (loaded || !hasArtwork) false else marqueeSuspended()
    val skeletonAlpha = rememberSkeletonPulse(active = hasArtwork && !loaded && !showTintedMonogram)

    val initial = remember(title) { artworkMonogramInitial(title) }
    val tintedGradient = remember(c, title, showTintedMonogram) {
        if (showTintedMonogram) {
            val tint = Color.hsv(((title.hashCode() % 360 + 360) % 360).toFloat(), .32f, .58f)
            Brush.linearGradient(listOf(lerp(c.panel, tint, .30f), c.panel))
        } else {
            null
        }
    }
    val measure = rememberTextMeasurer(cacheSize = 1)
    val backdropModifier = if (!loaded) {
        Modifier.drawWithCache {
            val label = if (tintedGradient != null) {
                measure.measure(
                    initial,
                    TextStyle(fontSize = (size.minDimension * .35f).toSp(), fontWeight = FontWeight.Medium),
                    maxLines = 1,
                )
            } else {
                null
            }
            val labelOffset = if (label != null) {
                Offset(
                    (size.width - label.size.width) / 2f,
                    (size.height - label.size.height) / 2f,
                )
            } else {
                Offset.Zero
            }
            val rimStroke = 1.dp.toPx()
            onDrawBehind {
                if (tintedGradient != null && label != null) {
                    drawRect(tintedGradient)
                    drawText(label, color = c.foreground.copy(alpha = .74f), topLeft = labelOffset)
                } else {
                    // Valid artwork URL is still loading: keep a quiet skeleton shimmer without
                    // flashing a monogram letter before the real cover image arrives.
                    drawRect(c.panel)
                    drawRect(c.foreground.copy(alpha = skeletonAlpha.value * .55f))
                }
                if (size.minDimension > rimStroke * 4f) {
                    drawRect(
                        color = c.line.copy(alpha = .42f),
                        topLeft = Offset(rimStroke / 2f, rimStroke / 2f),
                        size = Size(size.width - rimStroke, size.height - rimStroke),
                        style = Stroke(rimStroke),
                    )
                }
            }
        }
    } else {
        Modifier
    }

    Box(modifier.then(backdropModifier)) {
        if (hasArtwork && (!rapidNavigation || loaded)) {
            AsyncImage(
                model = coverRequest(
                    url = source.url,
                    sampleSize = sampleSize,
                    placeholderCacheKey = source.placeholderCacheKey,
                    cacheKeyBase = source.cacheIdentityUrl,
                ),
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
                onSuccess = {
                    loaded = true
                    loadFailed = false
                },
                onError = {
                    if (!source.fallbackOnError()) {
                        loaded = false
                        loadFailed = true
                    }
                },
            )
        }
    }
}
