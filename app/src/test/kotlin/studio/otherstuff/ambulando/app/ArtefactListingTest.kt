package studio.otherstuff.ambulando.app

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test
import studio.otherstuff.ambulando.core.transport.DocRecord

class ArtefactListingTest {
    private val zone = ZoneId.of("UTC")
    private val now = Instant.parse("2026-12-01T12:00:00Z")
    private val w = "00000000-0000-4000-8000-000000000001"
    private fun id(n: Int) = "00000000-0000-4000-8000-%012d".format(n)

    private fun doc(n: Int, title: String, updated: String, channel: Int = 900) =
        ArtefactEntry.Document(DocRecord(w, id(n), null, id(channel), null, title, null, false, 1, 0, updated, updated))

    private fun chan(channelId: String) = if (channelId == id(901)) "design" else "general"

    @Test fun bucketsAreTodayThisWeekAndEarlierInTheViewersZone() {
        assertEquals("Today", ArtefactListing.bucket("2026-12-01T00:30:00Z", now, zone))
        assertEquals("This week", ArtefactListing.bucket("2026-11-30T23:59:00Z", now, zone))
        assertEquals("This week", ArtefactListing.bucket("2026-11-25T10:00:00Z", now, zone))
        assertEquals("Earlier", ArtefactListing.bucket("2026-11-24T10:00:00Z", now, zone))
        assertEquals("Earlier", ArtefactListing.bucket("garbage", now, zone))
        assertEquals("Today", ArtefactListing.bucket("2026-12-01T12:00:00.123+00:00", now, zone))
    }

    @Test fun sortsByUpdatedNewestFirstOrByTitleIgnoringCase() {
        val entries = listOf(doc(1, "beta", "2026-12-01T01:00:00Z"), doc(2, "Alpha", "2026-11-01T01:00:00Z"), doc(3, "gamma", "2026-12-01T02:00:00Z"))
        assertEquals(listOf(id(3), id(1), id(2)), ArtefactListing.sorted(entries, DocSort.UPDATED).map { it.id })
        assertEquals(listOf(id(2), id(1), id(3)), ArtefactListing.sorted(entries, DocSort.TITLE).map { it.id })
    }

    @Test fun groupsByChannelNameOrRecencyAndNoneIsOneUnlabelledSection() {
        val entries = listOf(doc(1, "a", "2026-12-01T01:00:00Z", 900), doc(2, "b", "2026-11-26T01:00:00Z", 901), doc(3, "c", "2026-10-01T01:00:00Z", 900))
        assertEquals(listOf(null), ArtefactListing.sections(entries, DocSort.UPDATED, DocGroup.NONE, ::chan, now, zone).map { it.header })
        assertEquals(listOf("#design", "#general"), ArtefactListing.sections(entries, DocSort.UPDATED, DocGroup.CHANNEL, ::chan, now, zone).map { it.header })
        assertEquals(listOf("Today", "This week", "Earlier"), ArtefactListing.sections(entries, DocSort.UPDATED, DocGroup.UPDATED, ::chan, now, zone).map { it.header })
        assertEquals(emptyList<ArtefactSection>(), ArtefactListing.sections(emptyList(), DocSort.UPDATED, DocGroup.UPDATED, ::chan, now, zone))
    }

    @Test fun unknownPersistedValuesFallBackToTheDefaults() {
        assertEquals(DocSort.UPDATED, DocSort.from("x"))
        assertEquals(DocGroup.NONE, DocGroup.from(null))
        assertEquals(DocGroup.UPDATED, DocGroup.from("updated"))
    }
}
