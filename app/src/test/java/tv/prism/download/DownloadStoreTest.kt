package tv.prism.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DownloadStoreTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun sanitizesFileNameAndHandlesCollision() {
        val base = DownloadStore.sanitizeBaseName("夜曲 / Demo: *?", "周杰伦")
        assertEquals("夜曲 _ Demo_ _ - 周杰伦", base)

        val dir = tempFolder.newFolder("dl")
        val first = DownloadStore.resolveUniqueFile(dir, base, "mp3")
        first.writeText("one")
        val second = DownloadStore.resolveUniqueFile(dir, base, "mp3")
        assertEquals("$base (1).mp3", second.name)
    }

    @Test
    fun cleansOnlyUnreferencedSha256PartFiles() {
        val dlDir = tempFolder.newFolder("downloads")
        val store = DownloadStore(tempFolder.newFolder("meta"), dlDir)

        val activeHash = "a".repeat(64)
        val orphanHash = "b".repeat(64)
        val activePart = File(dlDir, "$activeHash.part").apply { writeText("1") }
        val orphanPart = File(dlDir, "$orphanHash.part").apply { writeText("2") }
        val userFile = File(dlDir, "notes.part").apply { writeText("keep") }

        store.cleanupOrphanParts(setOf(activeHash))

        assertTrue(activePart.exists())
        assertFalse(orphanPart.exists())
        assertTrue(userFile.exists())
    }

    @Test
    fun qualityComparisonWorksForUpgradeOnly() {
        assertTrue(isQualityBelow("standard", "flac"))
        assertFalse(isQualityBelow("flac", "high"))
        assertFalse(isQualityBelow("high", "high"))
    }

    @Test
    fun qualityAttemptsFollowAscAndDescOrder() {
        val options = listOf("low", "standard", "high", "flac")
        assertEquals(
            listOf("standard", "low", "high", "flac"),
            downloadQualityAttempts(options, "standard", DownloadQualityOrder.DESC),
        )
        assertEquals(
            listOf("standard", "high", "flac", "low"),
            downloadQualityAttempts(options, "standard", DownloadQualityOrder.ASC),
        )
    }
}
