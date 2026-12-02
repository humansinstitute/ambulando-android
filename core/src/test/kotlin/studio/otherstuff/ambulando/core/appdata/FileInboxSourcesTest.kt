package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.support.*
import studio.otherstuff.ambulando.core.transport.*

class FileInboxSourcesTest {
    private val w = Fixtures.WORKSPACE_ID
    private val app = Fixtures.APP_NPUB
    private fun u(n: Int) = "00000000-0000-4000-8000-%012d".format(n)
    private val selection = SourceSnapshots.Selection("file_revisions", "3", "835d0fa72e64f168213251594d6dfe12c0a6b0e94b7f4a9290cda34617adadbc",
        "ambulando-file-revisions", 1, "04e5accc75afd9e7fcf88a8277ef3a3f97e0a2f5f0fc482d8f4e857c2d663b19")
    private fun file() = FileRecord(w, u(1), u(2), u(3), null, null, "Preview", contentType = "text/plain", sizeBytes = 1,
        sha256 = null, rowVersion = 4, createdAt = "2026-12-02T00:00:00Z", updatedAt = "2026-12-02T00:00:00Z")
    private fun state() = ViewStateRecord(w, ViewStateRecord.ResourceType.FILE, u(1), u(2), u(3), 10, 10,
        updatedAt = "2026-12-02T00:00:00Z", inboxVersion = 7, inboxUnreadActivityVersion = 10)
    private fun capture(parent: String = "4", activity: String = "10") = SourceSnapshots.Capture("head", u(1), listOf(buildJsonObject {
        put("source_role", "parent"); put("source_id", u(1)); put("parent_id", u(1)); put("revision", parent); put("deleted", false)
    }, buildJsonObject {
        put("source_role", "child"); put("source_id", u(1)); put("parent_id", u(1)); put("revision", "6"); put("deleted", true)
    }), activity, false)
    private fun storeTest(body: suspend (LocalStore) -> Unit) = runBlocking {
        val store = LocalStore(tempDir()); try { body(store) } finally { store.close() }
    }
    @Test fun coldStartHasNoLeaseEvenWithDurablePrivateState() = storeTest { store ->
        store.writer.upsertViewStates(w, listOf(state()))
        assertNull(FileInboxSources.fresh(store, w, file()))
        assertEquals(7L, store.reader.viewState(w, ViewStateRecord.ResourceType.FILE, u(1))!!.inboxVersion)
    }
    @Test fun completeCapturePublishesThenHintHoldsWithoutDeletingFlags() = storeTest { store ->
        val f = file()
        assertTrue(FileInboxSources.commit(store, w, app, f, capture(), selection, FileInboxSources.fence(store, w), state()))
        val observation = FileInboxSources.fresh(store, w, f)!!
        assertEquals(JsonPrimitive("10"), observation["activity"])
        assertNotNull(store.reader.state("inbox.file-source:$w:${f.id}"))
        FileInboxSources.invalidate(store, w)
        assertNull(FileInboxSources.fresh(store, w, f))
        val canonical = store.reader.viewState(w, ViewStateRecord.ResourceType.FILE, f.id)!!
        assertEquals(7L, canonical.inboxVersion); assertEquals(10L, canonical.inboxUnreadActivityVersion)
        assertFalse(FileInboxSources.observedStillFresh(store, w, f, observation))
    }
    @Test fun hintDuringCaptureCannotPublishPartialOrStaleEvidence() = storeTest { store ->
        val start = FileInboxSources.fence(store, w)
        FileInboxSources.invalidate(store, w)
        assertFalse(FileInboxSources.commit(store, w, app, file(), capture(), selection, start, state()))
        assertNull(store.reader.state("inbox.file-source:$w:${u(1)}"))
        assertNull(store.reader.viewState(w, ViewStateRecord.ResourceType.FILE, u(1)))
    }
    @Test fun expiryOrChangedParentCannotAuthorizeNewAction() = storeTest { store ->
        val f = file()
        val at = System.currentTimeMillis()
        assertTrue(FileInboxSources.commit(store, w, app, f, capture(), selection, FileInboxSources.fence(store, w), state(), at))
        assertNull(FileInboxSources.fresh(store, w, f, at + 60_000))
        assertNull(FileInboxSources.fresh(store, w, f.copy(rowVersion = 5)))
        assertFalse(FileInboxSources.commit(store, w, app, f, capture(parent = "5"), selection, FileInboxSources.fence(store, w), state()))
    }
    @Test fun durableObservationNeedsExactApprovedSelectionAndOriginalActivity() = storeTest { store ->
        val f = file()
        FileInboxSources.commit(store, w, app, f, capture(), selection, FileInboxSources.fence(store, w), state())
        val o = FileInboxSources.fresh(store, w, f)!!
        assertFalse(FileInboxSources.permitsQueued(o, w, app, f.id, "10", InboxInstallation()))
        val policy = InboxInstallation(sources = listOf(selection))
        assertTrue(FileInboxSources.permitsQueued(o, w, app, f.id, "10", policy))
        assertFalse(FileInboxSources.permitsQueued(o, w, app, f.id, "11", policy))
        assertFalse(FileInboxSources.permitsQueued(o, w, app, u(9), "10", policy))
    }
    @Test fun invalidationWhileAwaitingWriterDoesNotActivateLease() = storeTest { store ->
        coroutineScope {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val blocker = async(Dispatchers.Default) { store.writer.write { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) } }
            check(entered.await(5, TimeUnit.SECONDS))
            val started = FileInboxSources.fence(store, w)
            val pending = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                FileInboxSources.commit(store, w, app, file(), capture(), selection, started, state())
            }
            FileInboxSources.invalidate(store, w)
            release.countDown(); blocker.await()
            assertFalse(pending.await())
            assertNull(FileInboxSources.fresh(store, w, file()))
            assertNull(store.reader.state("inbox.file-source:$w:${u(1)}"))
        }
    }

    @Test fun onlyCurrentWorkspaceFilePlacementOrAccessHintsInvalidateFileSources() {
        fun event(type: String, workspace: String = w) = TowerEvent(1, "hint", workspace, type, u(1), "updated")
        for (type in listOf("task", "task_comment", "message", "reaction", "notification_item", "resource_view_state"))
            assertFalse(type, FileInboxSources.requiresRecapture(listOf(event(type)), w))
        for (type in listOf("file", "file_comment", "file_folder", "scope", "channel", "workspace_member", "channel_grant", "scope_access", "permission_grant"))
            assertTrue(type, FileInboxSources.requiresRecapture(listOf(event(type)), w))
        assertFalse(FileInboxSources.requiresRecapture(listOf(event("file", u(99))), w))
    }

}
