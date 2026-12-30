package tv.prism.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ContainerSnifferTest {
    @Test
    fun detectsFlacMagic() {
        val header = "fLaC\u0000\u0000\u0000\u0022".toByteArray(Charsets.ISO_8859_1)
        val result = ContainerSniffer.sniff(header, header.size, "application/octet-stream", "https://cdn.example/a")
        assertEquals(ContainerSniffer.SniffResult.Audio("flac"), result)
    }

    @Test
    fun detectsM4aFtypMagic() {
        val header = byteArrayOf(0, 0, 0, 0x20, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'M'.code.toByte(), '4'.code.toByte(), 'A'.code.toByte(), ' '.code.toByte())
        val result = ContainerSniffer.sniff(header, header.size, null, null)
        assertEquals(ContainerSniffer.SniffResult.Audio("m4a"), result)
    }

    @Test
    fun detectsId3v2AsMp3() {
        val header = "ID3\u0003\u0000\u0000\u0000\u0000\u0000\u0000".toByteArray(Charsets.ISO_8859_1)
        val result = ContainerSniffer.sniff(header, header.size, null, null)
        assertEquals(ContainerSniffer.SniffResult.Audio("mp3"), result)
    }

    @Test
    fun rejectsJsonAndHtmlErrorPages() {
        val json = """{"code":403,"msg":"forbidden"}""".toByteArray()
        assertTrue(ContainerSniffer.sniff(json, json.size, "audio/mpeg", "https://a/b.mp3") is ContainerSniffer.SniffResult.NotAudio)

        val html = "  <!DOCTYPE html><html>error</html>".toByteArray()
        assertTrue(ContainerSniffer.sniff(html, html.size, "text/html", "https://a/b.mp3") is ContainerSniffer.SniffResult.NotAudio)
    }

    @Test
    fun fallsBackToContentTypeAndUrl() {
        val unknown = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        assertEquals(
            ContainerSniffer.SniffResult.Unknown("flac"),
            ContainerSniffer.sniff(unknown, unknown.size, "audio/flac; charset=utf-8", "https://a/song"),
        )
        assertEquals(
            ContainerSniffer.SniffResult.Unknown("m4a"),
            ContainerSniffer.sniff(unknown, unknown.size, "application/octet-stream", "https://a/song.m4a?token=123"),
        )
    }
}
