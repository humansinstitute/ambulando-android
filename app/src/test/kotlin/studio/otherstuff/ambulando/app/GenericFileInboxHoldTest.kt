package studio.otherstuff.ambulando.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.otherstuff.ambulando.app.ui.deck.DeckInbox
import studio.otherstuff.ambulando.core.context.WorkContext
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.FileRecord
import studio.otherstuff.ambulando.core.transport.ViewStateRecord
import java.nio.file.Files
import java.time.Instant

/** Cached 121 state must not hide files or expose controls while generic recovery is held/offline. */
@RunWith(RobolectricTestRunner::class)
class GenericFileInboxHoldTest {
    @Test fun genericAndHeldCacheKeepsFileVisibleWithoutPersonalControls() = checkRoute("GENERIC", held = true)
    @Test fun suspendedGenericCacheAlsoHoldsFileControls() = checkRoute("HELD", held = true)
    @Test fun supportedTypedCacheRetainsFileControls() = checkRoute("TYPED", held = false)
    @Test fun missingRouteHoldsCachedFileControls() = checkRoute(null, held = true)
    @Test fun malformedRouteHoldsCachedFileControls() = checkRoute("malformed", held = true)
    private fun checkRoute(route: String?, held: Boolean) = runBlocking {
        val dir = Files.createTempDirectory("generic-file-hold").toFile()
        val store = LocalStore(dir)
        val w = "11111111-1111-4111-8111-111111111111"
        val id = "22222222-2222-4222-8222-222222222222"
        val channel = "33333333-3333-4333-8333-333333333333"
        val scope = "44444444-4444-4444-8444-444444444444"
        val at = Instant.now().minusSeconds(60).toString()
        try {
            store.writer.upsertFiles(w, listOf(FileRecord(w, id, scope, channel, null, null, "File stays visible", contentType = "text/plain", sizeBytes = 10, sha256 = null, createdAt = at, updatedAt = at)))
            store.writer.upsertViewStates(w, listOf(ViewStateRecord(w, ViewStateRecord.ResourceType.FILE, id, scope, channel, 5, 0, 5, 1, at, 3, 5, 5, true)))
            store.writer.setState(StoreStateKeys.appDataRoutes(w), if (route == null) null else if (route == "malformed") "not JSON" else "{\"resource_view_state\":\"$route\"}")
            val taskId = "55555555-5555-4555-8555-555555555555"
            store.writer.upsertViewStates(w, listOf(ViewStateRecord(w, ViewStateRecord.ResourceType.TASK, taskId, scope, channel, 5, 0,
                updatedAt = at, inboxVersion = 0)))
            val snapshot = DeckInbox.load(store, w, null, WorkContext(scope), null)
            assertTrue("A file hold preserves task controls", snapshot.viewStates["task:$taskId"]?.supportsInbox == true)
            val card = snapshot.items.single()
            assertEquals("File stays visible", card.title)
            assertEquals(!held, card.isDismissed)
            assertEquals(!held, snapshot.viewState(card)?.supportsInbox == true)
            assertNotNull("Canonical cache is preserved; the UI hold is not deletion", store.reader.viewState(w, ViewStateRecord.ResourceType.FILE, id))
        } finally { store.close(); dir.deleteRecursively() }
    }
}
