package tv.prism.sources

import android.content.Context
import android.net.Uri
import coil.ImageLoader
import coil.decode.DataSource
import coil.decode.ImageSource
import coil.fetch.Fetcher
import coil.fetch.SourceResult
import coil.intercept.Interceptor
import coil.network.HttpException
import coil.request.CachePolicy
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.ImageResult
import coil.request.Options
import coil.request.SuccessResult
import coil.size.Precision
import coil.size.Scale
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred

/** Let one request populate Coil's disk cache. Each consumer still decodes at its own size. */
internal class ArtworkRequestInterceptor : Interceptor {
    private val pending = ConcurrentHashMap<String, CompletableDeferred<ImageResult?>>()

    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val request = chain.request
        val url = request.data as? String ?: return chain.proceed(request)
        if ((!url.startsWith("https://") && !url.startsWith("http://")) ||
            request.diskCachePolicy != CachePolicy.ENABLED || !request.networkCachePolicy.readEnabled ||
            request.diskCacheKey != null || request.headers.size != 0
        ) return chain.proceed(request)

        val done = CompletableDeferred<ImageResult?>()
        while (true) {
            val active = pending.putIfAbsent(url, done) ?: break
            when (val result = active.await()) {
                is SuccessResult -> if (result.diskCacheKey == url) return chain.proceed(request)
                is ErrorResult -> if (result.throwable is HttpException || result.throwable is IOException) {
                    return ErrorResult(request.error, request, result.throwable)
                }
                null -> Unit // The owner left the screen. A remaining consumer can take over.
            }
        }
        var result: ImageResult? = null
        try {
            return chain.proceed(request).also { result = it }
        } finally {
            pending.remove(url, done)
            done.complete(result)
        }
    }
}

/** Share decoded pixels only when the resolved URL and large display size match. */
internal fun ImageRequest.Builder.playbackCover(url: String, px: Int) =
    data(url)
        .memoryCacheKey("$url#playback_$px")
        .size(px)
        .scale(Scale.FILL) // Match ContentScale.Crop even when prefetching without an ImageView.
        .precision(Precision.INEXACT)

internal fun ImageRequest.Builder.paletteSample(original: String, url: String = original) =
    data(url)
        .memoryCacheKey("$original#palette96")
        .size(96)
        .scale(Scale.FIT)
        .precision(Precision.EXACT)
        .allowHardware(false)

/** The next track should warm exactly the cover used by the current viewport. */
internal data class ArtworkPrefetch(val tvPx: Int? = null, val samplePalette: Boolean = false) {
    fun request(context: Context, loader: ImageLoader, original: String): ImageRequest {
        val url = ArtworkUrls.highResOrNull(original, tvPx ?: ArtworkUrls.Size.PLAYER.px) ?: original
        val cover = ImageRequest.Builder(context).playbackCover(url, tvPx ?: 1080)
        if (samplePalette) {
            // Wait for the cover to reach disk. A failed/evicted prefetch must not start a second download.
            cover.listener(onSuccess = { _, _ ->
                loader.enqueue(
                    ImageRequest.Builder(context)
                        .paletteSample(original, url)
                        .networkCachePolicy(CachePolicy.DISABLED)
                        .build(),
                )
            })
        }
        return cover.build()
    }
}

// Larger originals can take longer to decode than fetching a dedicated thumbnail.
private const val MAX_THUMBNAIL_SOURCE_BYTES = 1024L * 1024

/**
 * On a thumbnail miss, decode an already cached large cover at the requested small size.
 * Returning null lets Coil use its normal HTTP fetcher. Never fetch the larger variant here.
 */
@OptIn(coil.annotation.ExperimentalCoilApi::class)
internal class CachedCover(private val original: String, private val targetPx: Int) : Fetcher.Factory<Uri> {
    override fun create(data: Uri, options: Options, imageLoader: ImageLoader): Fetcher? {
        if (!options.diskCachePolicy.readEnabled) return null
        val disk = imageLoader.diskCache ?: return null
        return Fetcher {
            val small = data.toString()
            val large = ArtworkUrls.highResOrNull(original, targetPx) ?: original
            if (large == small) return@Fetcher null
            disk.openSnapshot(small)?.use { return@Fetcher null }
            val snapshot = disk.openSnapshot(large) ?: return@Fetcher null
            val bytes = disk.fileSystem.metadataOrNull(snapshot.data)?.size
            if (bytes == null || bytes !in 1..MAX_THUMBNAIL_SOURCE_BYTES) {
                snapshot.close()
                return@Fetcher null
            }
            SourceResult(
                source = ImageSource(snapshot.data, disk.fileSystem, large, snapshot),
                mimeType = null,
                dataSource = DataSource.DISK,
            )
        }
    }
}
