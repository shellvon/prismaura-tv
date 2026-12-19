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
 * - Only rewrite verified size patterns (Kuwo, QQ, NetEase and YouTube Music).
 *   CDNs that return HTTP 200 default placeholders (e.g. Kugou) are intentionally excluded.
 * - Callers MUST fall back to the untouched original URL automatically via `onError` if any
 *   rewritten asset fails to load.
 */
internal object ArtworkUrls {
    enum class Size(val px: Int) { THUMBNAIL(300), PLAYLIST(500), PLAYER(800) }

    private val KUWO_SIZE = Regex("(/star/(?:albumcover|starheads)/)(70|120|240|300|500|800|1000)(/)", RegexOption.IGNORE_CASE)
    private val QQ_SIZE = Regex("(T00[12]R)(90|150|180|300|500|800)x\\2(M000)", RegexOption.IGNORE_CASE)
    private val NETEASE_PARAM = Regex("([?&]param=)(\\d+)y(\\d+)", RegexOption.IGNORE_CASE)

    /** Returns an upgraded high-res URL for known thumbnail patterns, or `null` when unchanged. */
    fun highResOrNull(url: String, targetPx: Int = Size.PLAYER.px): String? =
        resizeOrNull(url, Size.PLAYER, upgradeOnly = true, targetPx = maxOf(targetPx, Size.PLAYER.px))

    fun thumbnailOrNull(url: String, maxDimensionPx: Int = 300): String? =
        if (maxDimensionPx in 1..360) resizeOrNull(url, Size.THUMBNAIL) else null

    /** Phone surfaces request bounded sizes. Native high-res callers keep larger originals. */
    fun resizeOrNull(url: String, size: Size): String? = resizeOrNull(url, size, upgradeOnly = false)

    private fun resizeOrNull(url: String, size: Size, upgradeOnly: Boolean, targetPx: Int = size.px): String? {
        val trimmed = url.trim()
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) return null
        val host = extractHost(trimmed)
        val compact = size == Size.THUMBNAIL
        val px = size.px
        val resized = when {
            host.endsWith(".kuwo.cn") || host == "kuwo.cn" -> {
                val match = KUWO_SIZE.find(trimmed) ?: return null
                val current = match.groupValues[2].toInt()
                // Only the 800px album covers were verified at 1000px. Keep the small-cover fallback.
                val target = if (upgradeOnly && targetPx >= 1000 && current == 800 &&
                    match.groupValues[1] == "/star/albumcover/"
                ) 1000 else minOf(px, 500)
                if ((compact && current <= target) || (size == Size.PLAYER && current >= target)) return null
                trimmed.replaceRange(match.groups[2]!!.range, target.toString())
            }
            host == "y.gtimg.cn" || host == "y.qq.com" || host.endsWith(".gtimg.cn") -> {
                val match = QQ_SIZE.find(trimmed) ?: return null
                val current = match.groupValues[2].toInt()
                if (current == px || (compact && current < px)) return null
                trimmed.replaceRange(match.range, "${match.groupValues[1]}${px}x$px${match.groupValues[3]}")
            }
            host == "yt3.googleusercontent.com" && upgradeOnly && targetPx > px -> {
                // Match only the two square suffixes from the plugin. Leave signed video URLs intact.
                when {
                    trimmed.endsWith("=w600-h600-l90-rj") ->
                        trimmed.substringBeforeLast('=') + "=w${targetPx}-h${targetPx}-l90-rj"
                    trimmed.endsWith("=s600-c-k-c0x00ffffff-no-rj") ->
                        trimmed.substringBeforeLast('=') + "=s${targetPx}-c-k-c0x00ffffff-no-rj"
                    else -> return null
                }
            }
            host.endsWith(".music.126.net") -> {
                val base = if (!upgradeOnly && trimmed.startsWith("http://")) "https://" + trimmed.substring(7) else trimmed
                val match = NETEASE_PARAM.find(base)
                if (match != null) {
                    val w = match.groupValues[2].toIntOrNull()
                    val h = match.groupValues[3].toIntOrNull()
                    if (w == null || h == null || (compact && maxOf(w, h) <= 360) ||
                        (upgradeOnly && maxOf(w, h) >= targetPx)
                    ) base else base.replaceRange(match.range, "${match.groupValues[1]}${targetPx}y$targetPx")
                } else {
                    if (upgradeOnly) return null
                    val path = base.substringBefore('#')
                    val sep = if ('?' in path) "&" else "?"
                    "$path${sep}param=${px}y$px" + base.substring(path.length)
                }
            }
            else -> return null
        }
        return resized.takeIf { it != trimmed }
    }

    private fun extractHost(url: String): String =
        url.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
}
