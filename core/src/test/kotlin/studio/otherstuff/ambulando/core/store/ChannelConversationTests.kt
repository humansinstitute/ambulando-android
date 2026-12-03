package studio.otherstuff.ambulando.core.store

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.support.Fixtures
import studio.otherstuff.ambulando.core.transport.ThreadRecord

/** Conversation projection across independently delivered message/thread sync records. */
class ChannelConversationTests {
    private val w = StoreFixtures.W
    private val c = Fixtures.CHANNEL_1
    private val at = "2026-12-01T05:30:45.667Z"
    private fun thread() = ThreadRecord(w, "thread", c, "root", "Conversation", null, false, false, 1, at,
        Fixtures.obj(mapOf("id" to "thread", "source_message_id" to "root", "row_version" to 1)))

    @Test fun canonicalSourceAndRepliesProduceOneActionableActivityRowDuringSync() = runBlocking {
        StoreFixtures.store().use { s ->
            s.writer.upsertMessages(listOf(StoreFixtures.message("root", "First message", at)))
            s.writer.upsertThreads(w, listOf(thread()))
            s.writer.upsertMessages(listOf(StoreFixtures.message("reply", "Reply", "2026-12-01T05:31:00Z", thread = "thread", source = "root")))
            val rows = s.reader.deckThreads(w, listOf(c))
            assertEquals("a canonical source relationship must not leave an extra orphan activity card", 1, rows.size)
            assertEquals("thread", rows.single().threadId)
            assertTrue(rows.single().isThread)
            assertEquals(2, rows.single().messageCount)
            assertEquals("First message", rows.single().rootBody)
            assertEquals("Reply", rows.single().latestBody)
        }
    }

    @Test fun removedMessagesNeverReappearAsUnmanageableActivityCards() = runBlocking {
        StoreFixtures.store().use { s ->
            s.writer.upsertMessages(listOf(StoreFixtures.message("root", "First message", at)))
            s.writer.markAccessRemoved(w, AccessTarget.Message("root"))
            assertTrue(s.reader.deckThreads(w, listOf(c)).isEmpty())
        }
    }
    @Test fun standaloneMessageRetainsItsIdentityAndObservedDeleteRevision() = runBlocking {
        StoreFixtures.store().use { s ->
            s.writer.upsertMessages(listOf(StoreFixtures.message("root", "Keep this content", at, rowVersion = 7)))
            val row = s.reader.deckThreads(w, listOf(c)).single()
            assertFalse(row.isThread)
            assertEquals("root", row.threadId)
            assertEquals(7L, row.sourceRowVersion)
            assertEquals("Keep this content", row.latestBody)
        }
    }

    @Test fun ambiguousSourceRelationsAreNotGuessedAndArchivedCanonicalSourcesStayArchived() = runBlocking {
        StoreFixtures.store().use { s ->
            s.writer.upsertMessages(listOf(StoreFixtures.message("root", "Original", at)))
            s.writer.upsertThreads(w, listOf(thread().copy(archived = true)))
            assertTrue(s.reader.deckThreads(w, listOf(c)).isEmpty())
            s.writer.upsertThreads(w, listOf(thread().copy(id = "other")))
            val row = s.reader.deckThreads(w, listOf(c)).single()
            assertEquals("root", row.threadId)
            assertFalse("Ambiguity retains the original message for explicit resolution", row.isThread)
        }
    }

}
