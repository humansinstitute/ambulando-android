package studio.otherstuff.ambulando.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.otherstuff.ambulando.core.transport.FileRecord

class FileListingTest {
    private val w = "00000000-0000-4000-8000-000000000001"
    private fun id(n: Int) = "00000000-0000-4000-8000-%012d".format(n)

    private fun file(n: Int, name: String, type: String?, size: Long?, updated: String = "2026-12-01T0$n:00:00Z", channel: Int = 900) =
        FileRecord(w, id(n), null, id(channel), null, null, name, null, type, size, null, false, 1, updated, updated)

    private fun chan(channelId: String) = if (channelId == id(901)) "design" else "general"

    @Test fun kindIsAPlainWordFromTheContentTypeOrExtension() {
        assertEquals("Image", FileListing.kind(file(1, "a.png", "image/png", 1)))
        assertEquals("PDF", FileListing.kind(file(1, "a.pdf", "application/octet-stream", 1)))
        assertEquals("Spreadsheet", FileListing.kind(file(1, "a.csv", "text/csv", 1)))
        assertEquals("Text", FileListing.kind(file(1, "a.md", "text/markdown; charset=utf-8", 1)))
        assertEquals("Archive", FileListing.kind(file(1, "a.zip", "application/zip", 1)))
        assertEquals("NSite package", FileListing.kind(file(1, "tracker.nsite", "application/octet-stream", 1)))
        assertEquals("NSite package", FileListing.kind(file(1, "tracker", "application/vnd.ambulando.nsite+zip", 1)))
        assertEquals("File", FileListing.kind(file(1, "blob", null, null)))
    }

    @Test fun searchMatchesNameKindAndChannelWords() {
        val f = file(1, "Roadmap.pdf", "application/pdf", 10)
        assertTrue(FileListing.matches(f, "", null))
        assertTrue(FileListing.matches(f, "road pdf", "general"))
        assertTrue(FileListing.matches(f, "general", "general"))
        assertFalse(FileListing.matches(f, "budget", "general"))
    }

    @Test fun sortsByUpdatedNameSizeAndKind() {
        val files = listOf(file(1, "b.png", "image/png", 300), file(2, "A.pdf", "application/pdf", 100), file(3, "c.txt", "text/plain", null))
        assertEquals(listOf(id(3), id(2), id(1)), FileListing.sorted(files, FileSort.UPDATED).map { it.id })
        assertEquals(listOf(id(2), id(1), id(3)), FileListing.sorted(files, FileSort.NAME).map { it.id })
        assertEquals(listOf(id(1), id(2), id(3)), FileListing.sorted(files, FileSort.SIZE).map { it.id })
        assertEquals(listOf(id(1), id(2), id(3)), FileListing.sorted(files, FileSort.KIND).map { it.id })
    }

    @Test fun groupsByChannelOrKindOrNone() {
        val files = listOf(file(1, "a.png", "image/png", 1, channel = 901), file(2, "b.pdf", "application/pdf", 1), file(3, "c.png", "image/png", 1))
        assertEquals(listOf("#design", "#general"), FileListing.sections(files, FileSort.NAME, FileGroup.CHANNEL, ::chan).map { it.header })
        assertEquals(listOf("Image", "PDF"), FileListing.sections(files, FileSort.NAME, FileGroup.KIND, ::chan).map { it.header })
        assertEquals(listOf(null), FileListing.sections(files, FileSort.NAME, FileGroup.NONE, ::chan).map { it.header })
        assertTrue(FileListing.sections(emptyList(), FileSort.NAME, FileGroup.NONE, ::chan).isEmpty())
    }
}
