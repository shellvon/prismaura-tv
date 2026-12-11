package tv.prism

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import tv.prism.sources.ArtworkUrls
import tv.prism.ui.widgets.artworkMonogramInitial

class ArtworkUrlsTest {

    @Test
    fun thumbnailOrNullRewritesRawAndOversizedNeteaseQqAndKuwoCovers() {
        // Raw NetEase playlist covers without ?param= upgrade to https + 300y300
        assertEquals(
            "https://p1.music.126.net/bSiDuk_4o0H5XlZKXNqN9w==/109951174237008932.jpg?param=300y300",
            ArtworkUrls.thumbnailOrNull("http://p1.music.126.net/bSiDuk_4o0H5XlZKXNqN9w==/109951174237008932.jpg", 280),
        )
        assertEquals(
            "https://p2.music.126.net/abc/123.jpg?param=300y300",
            ArtworkUrls.thumbnailOrNull("https://p2.music.126.net/abc/123.jpg", 280),
        )
        // Preserves existing query params and #fragment when appending param=300y300
        assertEquals(
            "https://p3.music.126.net/abc/123.jpg?v=1&param=300y300#cover",
            ArtworkUrls.thumbnailOrNull("https://p3.music.126.net/abc/123.jpg?v=1#cover", 280),
        )
        // Downsizes oversized NetEase param=1080y1080 while keeping compact param=200y200 untouched
        assertEquals(
            "https://p1.music.126.net/abc/123.jpg?param=300y300",
            ArtworkUrls.thumbnailOrNull("https://p1.music.126.net/abc/123.jpg?param=1080y1080", 280),
        )
        assertNull(
            ArtworkUrls.thumbnailOrNull("https://p1.music.126.net/abc/123.jpg?param=200y200", 280),
        )

        // QQ 800x800 / 500x500 downsized to 300x300 for grid thumbnails; 300x300 left untouched
        assertEquals(
            "https://y.gtimg.cn/music/photo_new/T002R300x300M000001UU6t44MTqcq.jpg",
            ArtworkUrls.thumbnailOrNull("https://y.gtimg.cn/music/photo_new/T002R800x800M000001UU6t44MTqcq.jpg", 280),
        )
        assertNull(
            ArtworkUrls.thumbnailOrNull("https://y.gtimg.cn/music/photo_new/T002R300x300M000001UU6t44MTqcq.jpg", 280),
        )

        // Kuwo 500 downsized to 300; Kugou and unknown hosts untouched; large sampleSize > 360 returns null
        assertEquals(
            "https://img2.kuwo.cn/star/albumcover/300/s4s55/27/258803629.jpg",
            ArtworkUrls.thumbnailOrNull("https://img2.kuwo.cn/star/albumcover/500/s4s55/27/258803629.jpg", 280),
        )
        assertNull(ArtworkUrls.thumbnailOrNull("https://imge.kugou.com/stdmusic/400/20200101/test.jpg", 280))
        assertNull(ArtworkUrls.thumbnailOrNull("https://p2.music.126.net/abc/123.jpg", 720))
    }

    @Test
    fun artworkMonogramInitialStripsLeadingBracketsAndQuotes() {
        assertEquals("雪", artworkMonogramInitial("《雪花女神龙》"))
        assertEquals("2", artworkMonogramInitial("[2022] 年度歌单"))
        assertEquals("S", artworkMonogramInitial("shellvon喜欢的音乐"))
        assertEquals("♪", artworkMonogramInitial("   "))
    }
}
