package tv.prism.sources

import java.util.Locale

/**
 * Best-effort artwork URL adaptation for both large display surfaces (player sleeve,
 * immersion companion, ambient gallery, detail hero) and compact thumbnail grids.
 *
 * Why this lives in the `sources` compatibility layer instead of UI widgets:
 * - The MusicFree plugin protocol defines a single `artwork` field per item and does not
 *   expose host form-factor info to plugins.
 * - Some community plugins return tiny thumbnails (e.g. Kuwo search returns 120×120, QQ returns
 *   300×300) that look blurry on a 4K TV sleeve, while other endpoints (e.g. NetEase
 *   `getUserPlaylists` raw `coverImgUrl`) return unresized multi-megabyte original uploads
 *   (1–5 MB+ per playlist) without `?param=`, stalling 20-card playlist grids for tens of seconds.
 *
 * Strict boundaries:
 * - Only rewrite CDNs verified to support size parameters cleanly (Kuwo, QQ, NetEase).
 *   CDNs that return HTTP 200 default placeholders (e.g. Kugou) are intentionally excluded.
 * - Callers MUST fall back to the untouched original URL automatically via `onError` if any
 *   rewritten asset fails to load.
 */
internal object ArtworkUrls {
    private val KUWO_SMALL = Regex("(/star/(?:albumcover|starheads)/)(?:70|120|240|300)(/)", RegexOption.IGNORE_CASE)
    private val KUWO_LARGE = Regex("(/star/(?:albumcover|starheads)/)(?:500|800|1000)(/)", RegexOption.IGNORE_CASE)
    private val QQ_SIZE = Regex("(T00[12]R)(90|150|180|300|500|800)x\\2(M000)", RegexOption.IGNORE_CASE)
    private val NETEASE_PARAM = Regex("([?&]param=)(\\d+)y(\\d+)", RegexOption.IGNORE_CASE)

    /** Returns an upgraded high-res URL for known thumbnail patterns, or `null` when unchanged. */
    fun highResOrNull(url: String): String? {
        val trimmed = url.trim()
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) return null
        val host = extractHost(trimmed)
        val upgraded = when {
            host.endsWith(".kuwo.cn") || host == "kuwo.cn" ->
                KUWO_SMALL.find(trimmed)?.let { m ->
                    trimmed.replaceRange(m.range, "${m.groupValues[1]}500${m.groupValues[2]}")
                } ?: trimmed
            host == "y.gtimg.cn" || host == "y.qq.com" || host.endsWith(".gtimg.cn") ->
                QQ_SIZE.find(trimmed)?.let { m ->
                    val size = m.groupValues[2].toIntOrNull() ?: 800
                    if (size < 800) trimmed.replaceRange(m.range, "${m.groupValues[1]}800x800${m.groupValues[3]}")
                    else trimmed
                } ?: trimmed
            host.endsWith(".music.126.net") ->
                NETEASE_PARAM.find(trimmed)?.let { m ->
                    val w = m.groupValues[2].toIntOrNull()
                    val h = m.groupValues[3].toIntOrNull()
                    if (w != null && h != null && maxOf(w, h) < 800) {
                        trimmed.replaceRange(m.range, "${m.groupValues[1]}800y800")
                    } else trimmed
                } ?: trimmed
            else -> trimmed
        }
        return upgraded.takeIf { it != trimmed }
    }

    /**
     * Returns a compact server-resized thumbnail URL (and upgrades NetEase `http://` to HTTP/2
     * `https://`) for grid/list thumbnails (`maxDimensionPx <= 360`), or `null` when unchanged.
     */
    fun thumbnailOrNull(url: String, maxDimensionPx: Int = 300): String? {
        if (maxDimensionPx !in 1..360) return null
        val trimmed = url.trim()
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) return null
        val host = extractHost(trimmed)
        val downsized = when {
            host.endsWith(".music.126.net") -> {
                val httpsUrl = if (trimmed.startsWith("http://", ignoreCase = true)) {
                    "https://" + trimmed.substring(7)
                } else {
                    trimmed
                }
                val match = NETEASE_PARAM.find(httpsUrl)
                if (match != null) {
                    val w = match.groupValues[2].toIntOrNull()
                    val h = match.groupValues[3].toIntOrNull()
                    if (w != null && h != null && maxOf(w, h) > 360) {
                        httpsUrl.replaceRange(match.range, "${match.groupValues[1]}300y300")
                    } else {
                        httpsUrl
                    }
                } else {
                    val hashIdx = httpsUrl.indexOf('#')
                    val base = if (hashIdx >= 0) httpsUrl.substring(0, hashIdx) else httpsUrl
                    val frag = if (hashIdx >= 0) httpsUrl.substring(hashIdx) else ""
                    val sep = if ('?' in base) "&" else "?"
                    "${base}${sep}param=300y300$frag"
                }
            }
            host == "y.gtimg.cn" || host == "y.qq.com" || host.endsWith(".gtimg.cn") ->
                QQ_SIZE.find(trimmed)?.let { m ->
                    val size = m.groupValues[2].toIntOrNull() ?: 300
                    if (size > 300) trimmed.replaceRange(m.range, "${m.groupValues[1]}300x300${m.groupValues[3]}")
                    else trimmed
                } ?: trimmed
            host.endsWith(".kuwo.cn") || host == "kuwo.cn" ->
                KUWO_LARGE.find(trimmed)?.let { m ->
                    trimmed.replaceRange(m.range, "${m.groupValues[1]}300${m.groupValues[2]}")
                } ?: trimmed
            else -> trimmed
        }
        return downsized.takeIf { it != trimmed }
    }

    private fun extractHost(url: String): String =
        url.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
}
