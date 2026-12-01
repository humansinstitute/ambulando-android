package studio.otherstuff.ambulando.core.sync

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.support.*
import studio.otherstuff.ambulando.core.transport.*

/** The viewer's personal Home/Deck inbox state: dismiss, restore and mark unread, shown at once and confirmed by Tower. */
class InboxStateTest {
    private val w = Fixtures.WORKSPACE_ID
    private val task = Fixtures.newId()
    private val type = ViewStateRecord.ResourceType.TASK

    private fun state(activity: Long = 4, viewed: Long = 4, version: Long? = 0, dismissedThrough: Long? = null, dismissed: Boolean = false, unread: Boolean = false) =
        ViewStateRecord(w, type, task, null, null, activity, viewed, null, 1, "2026-12-01T00:00:00Z", version, dismissedThrough, if (unread) activity else null, dismissed)

    private fun withStore(body: suspend (LocalStore) -> Unit) = runBlocking {
        val store = LocalStore(tempDir())
        try { body(store) } finally { store.close() }
    }

    @Test fun dismissingShowsAtOnceAndAReadingNeverMovesTheViewedCursor() = withStore { store ->
        store.writer.upsertViewStates(w, listOf(state(activity = 4, viewed = 2)))
        store.writer.applyInboxLocally(w, type, task, InboxChange.Dismiss(4))
        val local = store.reader.viewState(w, type, task)!!
        assertTrue(local.inboxDismissed); assertEquals(4L, local.inboxDismissedActivityVersion); assertEquals(1L, local.inboxVersion); assertTrue(local.inboxLocal)
        assertEquals("dismissal is not a read", 2L, local.viewedActivityVersion)
        assertTrue(local.unread)
    }

    @Test fun anOlderRefreshDoesNotUndoALocalChangeButTowersReplyConfirmsIt() = withStore { store ->
        store.writer.upsertViewStates(w, listOf(state()))
        store.writer.applyInboxLocally(w, type, task, InboxChange.Dismiss(4))
        store.writer.upsertViewStates(w, listOf(state()), complete = true)
        assertTrue("same-version refresh keeps the optimistic change", store.reader.viewState(w, type, task)!!.inboxDismissed)
        store.writer.upsertViewStates(w, listOf(state(version = 1, dismissedThrough = 4, dismissed = true)), authoritative = true)
        val confirmed = store.reader.viewState(w, type, task)!!
        assertTrue(confirmed.inboxDismissed); assertFalse(confirmed.inboxLocal)
        store.writer.upsertViewStates(w, listOf(state(version = 3)))
        assertFalse("a newer state from another device wins", store.reader.viewState(w, type, task)!!.inboxDismissed)
    }

    @Test fun markUnreadRestoresADismissedCardAndAReadEndsIt() = withStore { store ->
        store.writer.upsertViewStates(w, listOf(state(version = 1, dismissedThrough = 4, dismissed = true)))
        store.writer.applyInboxLocally(w, type, task, InboxChange.MarkUnread)
        val unread = store.reader.viewState(w, type, task)!!
        assertFalse(unread.inboxDismissed); assertNull(unread.inboxDismissedActivityVersion); assertTrue(unread.inboxUnread); assertFalse("raw unread is untouched", unread.unread)
        store.writer.markViewedLocally(w, listOf(ViewedResource(type, task, 4)))
        store.writer.clearInboxUnreadLocally(w, listOf(ViewedResource(type, task, 4)))
        assertFalse(store.reader.viewState(w, type, task)!!.inboxUnread)
    }

    @Test fun anOlderTowerWithoutInboxStateIsNeverChanged() = withStore { store ->
        store.writer.upsertViewStates(w, listOf(state(version = null)))
        store.writer.applyInboxLocally(w, type, task, InboxChange.Dismiss(4))
        val unchanged = store.reader.viewState(w, type, task)!!
        assertFalse(unchanged.supportsInbox); assertFalse(unchanged.inboxDismissed)
    }

    private fun drain(transport: StubTransport, store: LocalStore, c: ConnectionRecord) = runBlocking {
        val engine = SyncEngine()
        try { WriteSender(store, engine, makeIdentity(), transport, tempDir()).drain(c) } finally { engine.close() }
    }

    private fun intent(vararg extra: Pair<String, JsonElement>, expected: Long = 0) = WriteIntent(WriteKind.INBOX_STATE, task, buildJsonObject {
        put("resource_type", "task"); put("resource_id", task); put("expected_inbox_version", expected); extra.forEach { (k, v) -> put(k, v) }
    })

    private fun sent(transport: StubTransport) = transport.recorded.single { it.method == "PUT" }.let { pathOf(it.url) to parseJsonObject(it.body!!, "body") }

    private fun reply(version: Long, dismissed: Boolean) = mapOf("state" to mapOf("workspace_id" to w, "resource_type" to "task", "resource_id" to task, "activity_version" to 4,
        "viewed_activity_version" to 4, "row_version" to 2, "updated_at" to "2026-12-01T00:00:00Z", "inbox_version" to version, "inbox_dismissed" to dismissed,
        "inbox_dismissed_activity_version" to if (dismissed) 4 else null))

    @Test fun doneIsSentAsACompareAndSetAgainstTheInboxVersionAndConfirmed() = withStore { store ->
        val c = store.writer.saveConnection(ConnectionRecord.create(TowerOrigin(Fixtures.ORIGIN), TestKeys.NPUB, null))
        store.writer.upsertViewStates(w, listOf(state()))
        store.writer.applyInboxLocally(w, type, task, InboxChange.Dismiss(4))
        store.writer.enqueueWrite(c, w, TestKeys.NPUB, intent("dismissed_activity_version" to JsonPrimitive(4)))
        val transport = StubTransport { 200 to reply(1, true) }
        drain(transport, store, c)
        val (path, body) = sent(transport)
        assertTrue(path.endsWith("/resource-view-states/task/$task/inbox"))
        assertEquals(0, body["expected_inbox_version"]!!.jsonPrimitive.int); assertEquals(4, body["dismissed_activity_version"]!!.jsonPrimitive.int); assertNull(body["unread"])
        assertNull("the viewed cursor is never sent with a dismissal", body["viewed_activity_version"])
        assertFalse(store.reader.viewState(w, type, task)!!.inboxLocal)
        assertTrue(store.reader.writes(c.id, TestKeys.NPUB).isEmpty())
    }

    @Test fun undoSendsAnExplicitNullAndMarkUnreadSendsUnread() = withStore { store ->
        val c = store.writer.saveConnection(ConnectionRecord.create(TowerOrigin(Fixtures.ORIGIN), TestKeys.NPUB, null))
        store.writer.upsertViewStates(w, listOf(state(version = 1, dismissedThrough = 4, dismissed = true)))
        store.writer.enqueueWrite(c, w, TestKeys.NPUB, intent("dismissed_activity_version" to JsonNull, expected = 1))
        val undo = StubTransport { 200 to reply(2, false) }
        drain(undo, store, c)
        assertEquals(JsonNull, sent(undo).second["dismissed_activity_version"])
        store.writer.enqueueWrite(c, w, TestKeys.NPUB, intent("unread" to JsonPrimitive(true), expected = 2))
        val unread = StubTransport { 200 to reply(3, false) }
        drain(unread, store, c)
        assertEquals(true, sent(unread).second.bool("unread")); assertNull(sent(unread).second["dismissed_activity_version"])
    }

    @Test fun aStaleVersionAdoptsTowersCurrentStateInsteadOfOverwritingIt() = withStore { store ->
        val c = store.writer.saveConnection(ConnectionRecord.create(TowerOrigin(Fixtures.ORIGIN), TestKeys.NPUB, null))
        store.writer.upsertViewStates(w, listOf(state()))
        store.writer.applyInboxLocally(w, type, task, InboxChange.Dismiss(4))
        store.writer.enqueueWrite(c, w, TestKeys.NPUB, intent("dismissed_activity_version" to JsonPrimitive(4)))
        val transport = StubTransport { 409 to (mapOf("code" to "inbox_version_conflict") + reply(5, false)) }
        drain(transport, store, c)
        val current = store.reader.viewState(w, type, task)!!
        assertEquals(5L, current.inboxVersion); assertFalse("the other device's state stands", current.inboxDismissed); assertFalse(current.inboxLocal)
        assertEquals("one request, never blindly retried", 1, transport.recorded.count { it.method == "PUT" })
        assertTrue(store.reader.writes(c.id, TestKeys.NPUB).isEmpty())
    }

    @Test fun aRefusedChangeIsDroppedAndTheOptimisticStateReverted() = withStore { store ->
        val c = store.writer.saveConnection(ConnectionRecord.create(TowerOrigin(Fixtures.ORIGIN), TestKeys.NPUB, null))
        store.writer.upsertViewStates(w, listOf(state()))
        store.writer.applyInboxLocally(w, type, task, InboxChange.Dismiss(4))
        store.writer.enqueueWrite(c, w, TestKeys.NPUB, intent("dismissed_activity_version" to JsonPrimitive(9)))
        val transport = StubTransport { 409 to mapOf("code" to "activity_version_ahead") }
        drain(transport, store, c)
        assertTrue(store.reader.writes(c.id, TestKeys.NPUB).isEmpty())
        assertFalse(store.reader.viewState(w, type, task)!!.inboxLocal)
        store.writer.upsertViewStates(w, listOf(state()))
        assertFalse("the next refresh shows Tower's state", store.reader.viewState(w, type, task)!!.inboxDismissed)
    }

    @Test fun towersInboxFieldsAreReadAndAnOlderTowersAreAbsent() {
        val raw = parseJsonObject(JsonObject(mapOf(
            "workspace_id" to JsonPrimitive(w), "resource_type" to JsonPrimitive("task"), "resource_id" to JsonPrimitive(task),
            "activity_version" to JsonPrimitive(6), "viewed_activity_version" to JsonPrimitive(6), "row_version" to JsonPrimitive(3),
            "inbox_version" to JsonPrimitive(2), "inbox_dismissed_activity_version" to JsonPrimitive(5), "inbox_unread_activity_version" to JsonNull,
            "inbox_dismissed" to JsonPrimitive(true), "inbox_unread" to JsonPrimitive(false),
        )).toString().toByteArray(), "state")
        val parsed = ViewStateRecord.parse(raw)
        assertEquals(2L, parsed.inboxVersion); assertEquals(5L, parsed.inboxDismissedActivityVersion); assertNull(parsed.inboxUnreadActivityVersion)
        assertTrue(parsed.inboxDismissed); assertFalse(parsed.inboxUnread); assertTrue(parsed.supportsInbox)
        val old = ViewStateRecord.parse(JsonObject(raw.filterKeys { !it.startsWith("inbox_") }))
        assertFalse(old.supportsInbox); assertFalse(old.inboxDismissed)
    }
}
