package tv.prism.playback

import android.content.ComponentName
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.util.concurrent.ListenableFuture
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tv.prism.library.Song
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class CencPlaybackAndroidTest {

    @Test
    fun playsNonFragmentedPsshlessCencAudioAndSeeksThroughService() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val fragmentedTone = instrumentation.context.assets.open("cenc-tone.mp4").use { it.readBytes() }
        val nonFragmentedTone = repackageAsNonFragmentedPsshlessMp4(fragmentedTone)

        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val rangeHeader = request.getHeader("Range")
                    if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                        val parts = rangeHeader.removePrefix("bytes=").split("-")
                        val start = parts[0].toLongOrNull() ?: 0L
                        val endInclusive = parts.getOrNull(1)?.toLongOrNull() ?: (nonFragmentedTone.size - 1L)
                        val clampedEnd = minOf(endInclusive, nonFragmentedTone.size - 1L)
                        val slice = nonFragmentedTone.copyOfRange(start.toInt(), clampedEnd.toInt() + 1)
                        return MockResponse()
                            .setResponseCode(206)
                            .setHeader("Content-Type", "audio/mp4")
                            .setHeader("Accept-Ranges", "bytes")
                            .setHeader("Content-Range", "bytes $start-$clampedEnd/${nonFragmentedTone.size}")
                            .setBody(Buffer().write(slice))
                    }
                    return MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "audio/mp4")
                        .setHeader("Accept-Ranges", "bytes")
                        .setBody(Buffer().write(nonFragmentedTone))
                }
            }
            start()
        }

        lateinit var future: ListenableFuture<MediaController>
        instrumentation.runOnMainSync {
            future = MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync()
        }
        try {
            val player = future.get(15, TimeUnit.SECONDS)
            val ended = CountDownLatch(1)
            var error: PlaybackException? = null
            var seekPerformed = false
            val source = JSONObject()
                .put("url", server.url("/qishui-like.m4a").toString())
                .put("cek", "ffeeddccbbaa99887766554433221100")

            instrumentation.runOnMainSync {
                player.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) {
                        if (state == Player.STATE_READY && !seekPerformed) {
                            seekPerformed = true
                            player.seekTo(1_000L)
                        }
                        if (state == Player.STATE_ENDED) ended.countDown()
                    }

                    override fun onPlayerError(e: PlaybackException) {
                        error = e
                        ended.countDown()
                    }
                })
                player.setMediaItem(audioMediaItem(Song("qishui", JSONObject().put("title", "Non-fragmented CENC")), source))
                player.prepare()
                player.play()
            }

            assertTrue("Non-fragmented PSSH-less CENC MP4 did not finish playback", ended.await(15, TimeUnit.SECONDS))
            assertNull("Playback threw unexpected error: ${error?.errorCodeName} ${error?.message}", error)
            assertTrue("Expected seek test to execute once READY", seekPerformed)
        } finally {
            instrumentation.runOnMainSync { MediaController.releaseFuture(future) }
            server.shutdown()
        }
    }

    /**
     * Extracts the 88 encrypted AAC frames + `enca` sample entry + `senc` IVs from `cenc-tone.mp4`
     * and builds a standard non-fragmented MP4 (`ftyp` + `moov/stbl` + `mdat`, no `mvex` or `pssh`),
     * matching Qishui's `haitang-qs` stream packaging.
     */
    private fun repackageAsNonFragmentedPsshlessMp4(src: ByteArray): ByteArray {
        val mvhd = findBox(src, "mvhd", 0, src.size)!!.copyOf()
        val tkhd = findBox(src, "tkhd", 0, src.size)!!.copyOf()
        val mdhd = findBox(src, "mdhd", 0, src.size)!!.copyOf()
        val hdlr = findBox(src, "hdlr", 0, src.size)!!.copyOf()
        val smhd = findBox(src, "smhd", 0, src.size)!!.copyOf()
        val dinf = findBox(src, "dinf", 0, src.size)!!.copyOf()
        val stsd = findBox(src, "stsd", 0, src.size)!!.copyOf()
        val trun = findBox(src, "trun", 0, src.size)!!
        val senc = findBox(src, "senc", 0, src.size)!!.copyOf()
        val mdat = findBox(src, "mdat", 0, src.size)!!
        val mdatPayload = mdat.copyOfRange(8, mdat.size)

        // Populate total duration in mvhd (timescale 1000 -> 2043ms) and mdhd (timescale 44100 -> 88*1024).
        val trunBb = ByteBuffer.wrap(trun)
        val sampleCount = trunBb.getInt(12)
        val sampleDurations = IntArray(sampleCount)
        val sampleSizes = IntArray(sampleCount)
        var totalTicks = 0
        for (i in 0 until sampleCount) {
            sampleDurations[i] = trunBb.getInt(20 + i * 8)
            sampleSizes[i] = trunBb.getInt(24 + i * 8)
            totalTicks += sampleDurations[i]
        }
        ByteBuffer.wrap(mvhd).putInt(24, (totalTicks * 1000L / 44100L).toInt())
        ByteBuffer.wrap(mdhd).putInt(24, totalTicks)

        val stts = fullBox("stts", ByteBuffer.allocate(12).putInt(1).putInt(sampleCount).putInt(sampleDurations[0]).array())
        val stsc = fullBox("stsc", ByteBuffer.allocate(16).putInt(1).putInt(1).putInt(sampleCount).putInt(1).array())
        val stsz = fullBox("stsz", ByteBuffer.allocate(8 + sampleCount * 4).apply {
            putInt(0); putInt(sampleCount); sampleSizes.forEach(::putInt)
        }.array())

        fun buildMoov(chunkOffset: Int): ByteArray {
            val stco = fullBox("stco", ByteBuffer.allocate(8).putInt(1).putInt(chunkOffset).array())
            val stbl = box("stbl", concat(stsd, stts, stsc, stsz, stco, senc))
            val minf = box("minf", concat(smhd, dinf, stbl))
            val mdia = box("mdia", concat(mdhd, hdlr, minf))
            val trak = box("trak", concat(tkhd, mdia))
            return box("moov", concat(mvhd, trak))
        }

        val ftyp = box("ftyp", concat("M4A ".toByteArray(Charsets.US_ASCII), byteArrayOf(0, 0, 2, 0), "M4A isom".toByteArray(Charsets.US_ASCII)))
        val probeMoov = buildMoov(0)
        val mdatPayloadOffset = ftyp.size + probeMoov.size + 8
        val moov = buildMoov(mdatPayloadOffset)
        return concat(ftyp, moov, box("mdat", mdatPayload))
    }

    private fun box(type: String, payload: ByteArray): ByteArray = ByteBuffer.allocate(8 + payload.size).apply {
        putInt(8 + payload.size)
        put(type.toByteArray(Charsets.US_ASCII))
        put(payload)
    }.array()

    private fun fullBox(type: String, body: ByteArray): ByteArray =
        box(type, ByteBuffer.allocate(4 + body.size).putInt(0).put(body).array())

    private fun concat(vararg parts: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        parts.forEach(::write)
    }.toByteArray()

    private fun findBox(buf: ByteArray, target: String, start: Int, end: Int): ByteArray? {
        var p = start
        val bb = ByteBuffer.wrap(buf)
        while (p + 8 <= end) {
            val sz = bb.getInt(p)
            val typ = String(buf, p + 4, 4, Charsets.US_ASCII)
            if (sz < 8 || p + sz > end) break
            if (typ == target) return buf.copyOfRange(p, p + sz)
            if (typ in setOf("moov", "trak", "mdia", "minf", "stbl", "moof", "traf")) {
                findBox(buf, target, p + 8, p + sz)?.let { return it }
            }
            p += sz
        }
        return null
    }
}
