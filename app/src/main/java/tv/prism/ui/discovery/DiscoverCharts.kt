package tv.prism.ui.discovery

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import org.json.JSONObject
import tv.prism.library.Song
import tv.prism.ui.widgets.*

internal fun inlineChartPreviewLines(chart: JSONObject): List<String> {
    val array = chart.optJSONArray("top3")
        ?: chart.optJSONArray("musicList")
        ?: chart.optJSONArray("tracks")
        ?: return emptyList()
    val lines = ArrayList<String>(3)
    for (i in 0 until minOf(array.length(), 3)) {
        val obj = array.optJSONObject(i)
        if (obj != null) {
            val title = obj.optString("title").ifBlank { obj.optString("name") }.trim()
            val artist = obj.optString("artist").ifBlank { obj.optString("singer") }.trim()
            if (title.isNotEmpty()) {
                val suffix = if (artist.isNotEmpty()) " · $artist" else ""
                lines.add("${lines.size + 1}  $title$suffix")
            }
        } else {
            val raw = array.optString(i).trim()
            if (raw.isNotEmpty()) {
                lines.add("${lines.size + 1}  $raw")
            }
        }
    }
    return lines
}

internal fun chartSubtitleOf(chart: JSONObject): String {
    val title = chart.optString("title").trim()
    for (key in listOf("updateFrequency", "period", "updateTip", "description")) {
        val value = chart.optString(key).replace('\n', ' ').replace(Regex("\\s+"), " ").trim()
        if (value.isNotEmpty() && !value.equals(title, ignoreCase = true)) {
            return value
        }
    }
    return ""
}

@Composable
internal fun PrismChartCard(
    title: String,
    artwork: String,
    preview: List<Song>,
    modifier: Modifier = Modifier,
    groupTitle: String = "",
    subtitle: String = "",
    inlinePreview: List<String> = emptyList(),
    compact: Boolean = false,
    onLongPress: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val c = LocalPrismColors.current
    val tier = LocalAuraVisualTier.current
    val eyebrow = remember(groupTitle, title) {
        val clean = groupTitle.trim()
        if (clean.isNotEmpty() && !clean.equals(title.trim(), ignoreCase = true)) clean else "榜单"
    }
    val trackLines = remember(preview, inlinePreview) {
        if (preview.isNotEmpty()) {
            preview.take(3).mapIndexed { index, song ->
                val artist = song.artist.trim()
                if (artist.isNotEmpty()) "${index + 1}  ${song.title} · $artist"
                else "${index + 1}  ${song.title}"
            }
        } else {
            inlinePreview.take(3)
        }
    }

    if (compact) {
        Row(
            modifier
                .height(80.dp)
                .auraFocus(PrismCardShape)
                .prismOpticalSurface(PrismCardShape, c, tier)
                .tvClickable(onClick, onLongPress)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MusicCollageArtwork(
                title = title,
                explicitArtwork = artwork,
                songs = preview,
                modifier = Modifier.size(54.dp).clip(RoundedCornerShape(10.dp)),
                sampleSize = 192,
                tileSampleSize = 128,
            )
            Spacer(Modifier.width(12.dp))
            Column(
                Modifier.weight(1f),
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    eyebrow,
                    color = c.accent,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    title,
                    color = c.foreground,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle.isNotEmpty()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        subtitle,
                        color = c.muted,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Glyph("chevR", Modifier.size(14.dp), c.muted)
        }
        return
    }

    Row(
        modifier
            .height(132.dp)
            .auraFocus(PrismCardShape)
            .prismOpticalSurface(PrismCardShape, c, tier)
            .tvClickable(onClick, onLongPress)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MusicCollageArtwork(
            title = title,
            explicitArtwork = artwork,
            songs = preview,
            modifier = Modifier.size(76.dp).clip(RoundedCornerShape(10.dp)),
            sampleSize = 192,
            tileSampleSize = 128,
        )
        Spacer(Modifier.width(14.dp))
        Column(
            Modifier.weight(1f),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                eyebrow,
                color = c.accent,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                title,
                color = c.foreground,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (trackLines.isNotEmpty()) {
                Spacer(Modifier.height(5.dp))
                trackLines.forEach { line ->
                    Text(
                        line,
                        color = c.muted,
                        fontSize = 10.sp,
                        lineHeight = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else if (subtitle.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    subtitle,
                    color = c.muted,
                    fontSize = 11.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
