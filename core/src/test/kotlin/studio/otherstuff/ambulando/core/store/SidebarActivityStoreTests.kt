package studio.otherstuff.ambulando.core.store

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.store.StoreFixtures.store
import studio.otherstuff.ambulando.core.store.StoreFixtures.connect
import studio.otherstuff.ambulando.core.store.StoreFixtures.scope
import studio.otherstuff.ambulando.core.store.StoreFixtures.channel
import studio.otherstuff.ambulando.core.store.StoreFixtures.message
import studio.otherstuff.ambulando.core.store.StoreFixtures.workspace
import studio.otherstuff.ambulando.core.store.StoreFixtures.W
import studio.otherstuff.ambulando.core.store.StoreFixtures.W2
import studio.otherstuff.ambulando.core.support.Fixtures
import studio.otherstuff.ambulando.core.transport.ThreadRecord
import studio.otherstuff.ambulando.core.workspaces.NavSnapshot
import java.time.Instant
import kotlinx.serialization.json.*

class SidebarActivityStoreTests {
    @Test fun activityUsesConversationTimeAndSurvivesReadMetadataButRespectsRevocationDeletionAndWorkspace() = runBlocking {
        store().use { s ->
            val c = connect(s)
            val scope = Fixtures.SCOPE_A; val ch = Fixtures.CHANNEL_1
            s.writer.upsertScopes(W, listOf(scope(scope, "Scope")), true)
            s.writer.upsertChannels(W, scope, listOf(channel(ch, scope, "Channel")), true)
            s.writer.upsertScopes(W2, listOf(scope(scope, "Other", workspace = W2)), true)
            s.writer.upsertChannels(W2, scope, listOf(channel(ch, scope, "Other", workspace = W2)), true)
            val at = "2026-12-01T00:00:00.123Z"
            val newer = "2026-12-01T09:00:00.124+08:00"
            s.writer.upsertThreads(W, listOf(ThreadRecord(W, "thread", ch, null, "Renamed", updatedAt = "2026-12-03T00:00:00Z")))
            val root = message("root", "hello", at, thread = "thread")
            val reply = message("reply", "reply", newer, thread = "thread")
            s.writer.upsertMessages(listOf(root, reply, message("other", "other workspace", "2026-12-03T00:00:00Z", workspace = W2)))
            val expected = Instant.parse(newer).toEpochMilli()
            assertEquals(mapOf(ch to expected), s.reader.channelConversationActivity(W))
            assertEquals(1, s.writer.upsertMessages(listOf(reply.copy(updatedAt = "2026-12-03T00:00:00Z", rowVersion = 2,
                raw = JsonObject(reply.raw + mapOf("row_version" to JsonPrimitive(2), "updated_at" to JsonPrimitive("2026-12-03T00:00:00Z")))))))
            assertEquals(mapOf(ch to expected), s.reader.channelConversationActivity(W))
            val w = workspace(W, "One")
            assertEquals(setOf(scope), NavSnapshot.load(s, c, w).collapsed)
            s.writer.setState("sidebar.open-scope.v2:${c.id}:$W", scope)
            assertTrue(NavSnapshot.load(s, c, w).collapsed.isEmpty())
            assertEquals(setOf(scope), NavSnapshot.load(s, c, workspace(W2, "Two")).collapsed)
            assertEquals(1, s.writer.upsertMessages(listOf(reply.copy(deleted = true, rowVersion = 3, updatedAt = "2026-12-03T00:00:01Z",
                raw = JsonObject(reply.raw + mapOf("row_version" to JsonPrimitive(3), "record_state" to JsonPrimitive("deleted")))))))
            assertEquals(mapOf(ch to Instant.parse(at).toEpochMilli()), s.reader.channelConversationActivity(W))
            s.writer.markAccessRemoved(W, AccessTarget.Channel(ch))
            assertTrue(s.reader.channelConversationActivity(W).isEmpty())
            assertTrue(s.reader.channelConversationActivity(W2).isNotEmpty())
        }
    }
}
