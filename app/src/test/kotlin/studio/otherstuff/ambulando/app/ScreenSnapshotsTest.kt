package studio.otherstuff.ambulando.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import studio.otherstuff.ambulando.core.store.AccessTarget
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.store.Tombstone
import studio.otherstuff.ambulando.core.store.applyTombstones
import studio.otherstuff.ambulando.core.store.markAccessRemoved
import studio.otherstuff.ambulando.core.store.upsertMessages
import studio.otherstuff.ambulando.core.transport.MessageRecord
import java.nio.file.Files

/** Kept screen rows are handed back only inside their store and boundary, and never after a deletion or access loss. */
class ScreenSnapshotsTest {
    private val w = "00000000-0000-4000-8000-000000000001"
    private val channel = "00000000-0000-4000-8000-000000000c01"

    private fun store() = LocalStore(Files.createTempDirectory("snapshots").toFile(), 1)

    private fun message(id: String) = MessageRecord(w, id, channel, null, null, "Hello", "npub1sender", createdAt = "2026-10-01T00:00:00Z",
        updatedAt = "2026-10-01T00:00:00Z", rowVersion = 1, raw = kotlinx.serialization.json.buildJsonObject { put("id", kotlinx.serialization.json.JsonPrimitive(id)) })

    @Test fun sameStoreAndBoundaryGetTheRowsBack() = store().use { store ->
        val snapshots = ScreenSnapshots()
        snapshots.put(store, "boundary-a", "feed", listOf("m1"), snapshots.ticket(store))
        assertEquals(listOf("m1"), snapshots.get<List<String>>(store, "boundary-a", "feed"))
        runBlocking { store.writer.upsertMessages(listOf(message("m2"))) }
        assertEquals("ordinary new rows keep the snapshot (the fresh read replaces it)", listOf("m1"), snapshots.get<List<String>>(store, "boundary-a", "feed"))
    }

    @Test fun anotherBoundaryOrStoreNeverSeesTheRows() = store().use { store ->
        store().use { other ->
            val snapshots = ScreenSnapshots()
            snapshots.put(store, "boundary-a", "feed", listOf("m1"), snapshots.ticket(store))
            assertNull(snapshots.get<List<String>>(store, "boundary-b", "feed"))
            snapshots.put(store, "boundary-a", "feed", listOf("m1"), snapshots.ticket(store))
            assertNull(snapshots.get<List<String>>(other, "boundary-a", "feed"))
            assertNull(snapshots.get<List<String>>(store, null, "feed"))
        }
    }

    @Test fun deletionOrAccessLossDropsTheRows() = store().use { store ->
        val snapshots = ScreenSnapshots()
        runBlocking { store.writer.upsertMessages(listOf(message("m1"), message("m2"))) }
        snapshots.put(store, "boundary-a", "feed", listOf("m1", "m2"), snapshots.ticket(store))
        runBlocking { store.writer.applyTombstones(w, setOf(Tombstone.Message("m2"))) }
        assertNull("a Tower deletion invalidates kept rows", snapshots.get<List<String>>(store, "boundary-a", "feed"))
        snapshots.put(store, "boundary-a", "feed", listOf("m1"), snapshots.ticket(store))
        runBlocking { store.writer.markAccessRemoved(w, AccessTarget.Channel(channel)) }
        assertNull("access loss invalidates kept rows", snapshots.get<List<String>>(store, "boundary-a", "feed"))
    }

    @Test fun aRemovalDuringTheReadRejectsItsRows() = store().use { store ->
        val snapshots = ScreenSnapshots()
        runBlocking { store.writer.upsertMessages(listOf(message("m1"))) }
        val ticket = snapshots.ticket(store)
        runBlocking { store.writer.applyTombstones(w, setOf(Tombstone.Message("m1"))) } // lands while the read is in flight
        snapshots.put(store, "boundary-a", "feed", listOf("m1"), ticket)
        assertNull(snapshots.get<List<String>>(store, "boundary-a", "feed"))
        assertEquals(0, snapshots.size)
    }

    @Test fun aClearDuringTheReadRejectsItsRowsEvenBackInTheSameBoundary() = store().use { store ->
        val snapshots = ScreenSnapshots()
        val ticket = snapshots.ticket(store) // read starts
        snapshots.clear()                     // lock, or another workspace comes in front, and back again
        snapshots.put(store, "boundary-a", "feed", listOf("m1"), ticket) // the old read completes late
        assertNull(snapshots.get<List<String>>(store, "boundary-a", "feed"))
        snapshots.put(store, "boundary-a", "feed", listOf("m2"), snapshots.ticket(store))
        assertEquals("a read started after the clear is kept", listOf("m2"), snapshots.get<List<String>>(store, "boundary-a", "feed"))
    }

    @Test fun aReplacementStoreAtTheSamePathDoesNotInheritRows() {
        val dir = Files.createTempDirectory("snapshots-same-path").toFile()
        val snapshots = ScreenSnapshots()
        LocalStore(dir, 1).use { first -> snapshots.put(first, "boundary-a", "feed", listOf("m1"), snapshots.ticket(first)) }
        LocalStore(dir, 1).use { replacement ->
            assertNull("same file, new store instance (revisions start again)", snapshots.get<List<String>>(replacement, "boundary-a", "feed"))
        }
    }

    @Test fun clearAndCapacityBoundWhatIsKept() = store().use { store ->
        val snapshots = ScreenSnapshots(capacity = 2)
        val r = snapshots.ticket(store)
        snapshots.put(store, "b", "one", 1, r); snapshots.put(store, "b", "two", 2, r); snapshots.put(store, "b", "three", 3, r)
        assertNull("the least recently used snapshot is evicted", snapshots.get<Int>(store, "b", "one"))
        assertEquals(3, snapshots.get<Int>(store, "b", "three"))
        snapshots.clear()
        assertEquals(0, snapshots.size)
    }
}
