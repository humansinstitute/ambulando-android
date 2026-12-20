package studio.otherstuff.ambulando.app

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.app.ui.deck.*
import studio.otherstuff.ambulando.core.store.WriteKind
import studio.otherstuff.ambulando.core.transport.ViewStateRecord
import studio.otherstuff.ambulando.core.transport.ViewStateRecord.ResourceType

class DeckMarkAllTest {
    private val old = ViewStateRecord("w", ResourceType.TASK, "old", "s", "a", 7, 3,
        updatedAt = "2024-01-01T00:00:00Z", inboxVersion = 4)

    @Test fun enqueueFailureLeavesLaterTargetsEligibleButCancellationStopsImmediately() = kotlinx.coroutines.runBlocking {
        val rows = listOf(old, old.copy(resourceId = "middle"), old.copy(resourceId = "last"))
        val queued = mutableListOf<String>()
        val failures = enqueueDeckReads(rows) {
            if (it.resourceId == "middle") throw java.io.IOException("synthetic write failure")
            queued += it.resourceId
        }
        assertEquals(1, failures)
        assertEquals(listOf("old", "last"), queued)
        queued.clear()
        try {
            enqueueDeckReads(rows) {
                if (it.resourceId == "middle") throw kotlinx.coroutines.CancellationException("cancelled")
                queued += it.resourceId
            }
            fail("Cancellation must propagate")
        } catch (_: kotlinx.coroutines.CancellationException) {
            assertEquals(listOf("old"), queued)
        }
    }

    @Test fun workspaceAndChannelUsePersonalPositionsWithoutRenderedContent() {
        val rows = (1..501).map { old.copy(resourceId = it.toString()) } + listOf(
            old.copy(resourceType = ResourceType.FILE),
            old.copy(resourceType = ResourceType.THREAD, viewedActivityVersion = 7, inboxUnreadActivityVersion = 7),
            old.copy(resourceType = ResourceType.DOCUMENT, channelId = "b", scopeId = "second"),
            old.copy(resourceId = "foreign", workspaceId = "other"),
            old.copy(resourceId = "read", viewedActivityVersion = 7),
            old.copy(resourceId = "removed"),
            old.copy(resourceId = "unconfirmed", inboxVersion = -1),
            old.copy(resourceId = "private", channelId = "private"),
        )
        val snapshot = DeckInboxSnapshot(viewStates = rows.associateBy { it.id },
            removed = setOf("task:removed"), excludedReadChannels = setOf("private"))
        val channel = snapshot.unreadFor("w", "s", "a")
        assertEquals(503, channel.size)
        assertTrue(channel.all { it.channelId == "a" && it.workspaceId == "w" })
        assertEquals(channel, snapshot.unreadFor("w", "s", null))
        val workspace = snapshot.unreadFor("w", null, null)
        assertEquals(504, workspace.size)
        assertEquals(ResourceType.entries.toSet(), workspace.map { it.resourceType }.toSet())
    }

    @Test fun versionedWritesDoNotAcknowledgeLaterActivityOrFailures() {
        val intent = DeckAction.READ.personalWrite(old, bulk = true)
        assertNotEquals(intent.groupKey, DeckAction.READ.personalWrite(old.copy(resourceId = "other"), bulk = true).groupKey)
        assertEquals("a", intent.payload.getValue("channel_id").jsonPrimitive.content)
        assertEquals(WriteKind.VIEW_MARK, intent.kind)
        val resource = intent.payload.getValue("resources").jsonArray.single().jsonObject
        assertEquals("7", resource.getValue("viewed_activity_version").jsonPrimitive.content)
        assertEquals(4L, resource.getValue("expected_inbox_version").jsonPrimitive.long)
        assertFalse(DeckAction.READ.confirmed(old, old))
        val newer = old.copy(activityVersion = 8, viewedActivityVersion = 7)
        assertTrue(DeckAction.READ.confirmed(old, newer))
        assertTrue(newer.inboxUnread)
    }
}
