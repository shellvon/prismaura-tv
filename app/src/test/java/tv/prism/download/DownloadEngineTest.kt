package tv.prism.download

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DownloadEngineTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private val engine = DownloadEngine()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun downloadsFullFlacAndStripsControlledHeaders() {
        val payload = "fLaC\u0000\u0000\u0000\u0022audio-bytes".toByteArray(Charsets.ISO_8859_1)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/octet-stream")
                .setBody(Buffer().write(payload)),
        )

        val dir = tempFolder.newFolder("out")
        val part = File(dir, "test.part")
        val outcome = engine.download(
            url = server.url("/song").toString(),
            headers = mapOf(
                "Referer" to "https://music.example",
                "Range" to "bytes=999-",
                "Accept-Encoding" to "gzip",
            ),
            partFile = part,
            destDir = dir,
            baseName = "Demo",
            isStopped = { false },
            onCallCreated = {},
            onProgress = { _, _ -> },
        )

        val req = server.takeRequest()
        assertEquals("https://music.example", req.getHeader("Referer"))
        assertEquals("identity", req.getHeader("Accept-Encoding"))
        assertEquals(null, req.getHeader("Range"))

        assertTrue(outcome is DownloadEngine.Outcome.Completed)
        val done = outcome as DownloadEngine.Outcome.Completed
        assertEquals("flac", done.extension)
        assertEquals(payload.size.toLong(), done.fileSize)
        assertTrue(done.file.exists())
        assertFalse(part.exists())
    }

    @Test
    fun resumesWithHttp206ContentRange() {
        val full = "fLaC1234567890".toByteArray(Charsets.ISO_8859_1)
        val prefix = full.copyOfRange(0, 4)
        val suffix = full.copyOfRange(4, full.size)

        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes 4-${full.size - 1}/${full.size}")
                .setBody(Buffer().write(suffix)),
        )

        val dir = tempFolder.newFolder("resume")
        val part = File(dir, "resume.part").apply { writeBytes(prefix) }
        val outcome = engine.download(
            url = server.url("/resume").toString(),
            headers = emptyMap(),
            partFile = part,
            destDir = dir,
            baseName = "ResumeSong",
            isStopped = { false },
            onCallCreated = {},
            onProgress = { _, _ -> },
        )

        val req = server.takeRequest()
        assertEquals("bytes=4-", req.getHeader("Range"))
        assertTrue(outcome is DownloadEngine.Outcome.Completed)
        val done = outcome as DownloadEngine.Outcome.Completed
        assertEquals(full.size.toLong(), done.fileSize)
        assertEquals(String(full, Charsets.ISO_8859_1), String(done.file.readBytes(), Charsets.ISO_8859_1))
    }

    @Test
    fun failsWhenServerReturnsHtmlErrorPage() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/mpeg")
                .setBody("<html><body>403 Forbidden</body></html>"),
        )

        val dir = tempFolder.newFolder("html")
        val part = File(dir, "bad.part")
        val outcome = engine.download(
            url = server.url("/bad.mp3").toString(),
            headers = emptyMap(),
            partFile = part,
            destDir = dir,
            baseName = "BadSong",
            isStopped = { false },
            onCallCreated = {},
            onProgress = { _, _ -> },
        )

        assertTrue(outcome is DownloadEngine.Outcome.Failed)
        assertEquals(DownloadFailureReason.NOT_AUDIO, (outcome as DownloadEngine.Outcome.Failed).reason)
        assertFalse(part.exists())
    }
}
