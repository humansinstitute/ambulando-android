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

    @Test fun mergingAGenericWatermarkKeepsTypedInboxFieldsAndFileBadgesNeedASource() = withStore { store ->
        val typed = state(version = 3, dismissedThrough = 4, dismissed = true).copy(viewedActivityVersion = 1)
        val generic = state(version = null).copy(viewedActivityVersion = 4, activityVersion = 0)
        val merged = studio.otherstuff.ambulando.core.appdata.AppDataReads.mergeViewed(listOf(typed), listOf(generic)).single()
        assertEquals(4L, merged.viewedActivityVersion)
        assertEquals(3L, merged.inboxVersion); assertEquals(4L, merged.inboxDismissedActivityVersion); assertTrue(merged.inboxDismissed)
        val file = ViewStateRecord(w, ViewStateRecord.ResourceType.FILE, Fixtures.newId(), null, Fixtures.newId(), 5, 0, 5, 1, "2026-12-01T00:00:00Z", 0)
        store.writer.upsertViewStates(w, listOf(file))
        assertTrue("a private position alone cannot grant file visibility", store.reader.unreadChannelIds(w).isEmpty())
        assertTrue(store.reader.viewState(w, ViewStateRecord.ResourceType.FILE, file.resourceId)!!.supportsInbox)
    }

    private fun listing(vararg rows: Map<String, Any?>) = mapOf("states" to rows.toList(), "next_cursor" to null)

    private fun fileRow(resource: String) = mapOf("workspace_id" to w, "resource_type" to "file", "resource_id" to resource, "activity_version" to 4, "viewed_activity_version" to 2,
        "row_version" to 2, "updated_at" to "2026-12-01T00:00:00Z", "inbox_version" to 1, "inbox_dismissed" to false)

    @Test fun allTypeViewProjectionNeedsNoRedundantFileFilter() = runBlocking {
        val file = Fixtures.newId()
        val taskRow = mapOf("workspace_id" to w, "resource_type" to "task", "resource_id" to task, "activity_version" to 3, "viewed_activity_version" to 3, "row_version" to 1, "updated_at" to "2026-12-01T00:00:00Z", "inbox_version" to 0)
        val transport = StubTransport { r ->
            check(!r.url.contains("resource_type=")) { "All-type projection must not be fetched twice" }
            200 to listing(taskRow, fileRow(file))
        }
        val api = TowerAPI(TowerClient(TowerOrigin(Fixtures.ORIGIN), transport, makeIdentity()))
        assertEquals(setOf("task:$task", "file:$file"), api.viewStates(w, TestKeys.NPUB).map { it.id }.toSet())
        assertEquals(1, transport.recorded.size)
        assertTrue(transport.recorded.none { it.header("x-nstack-app-data-manifest-version") != null })
    }

    @Test fun sidebarIncludesManualUnreadAndFollowsAttentionPreferencesAndFileMoves() = withStore { store ->
        val channel = Fixtures.CHANNEL_1
        val other = Fixtures.CHANNEL_2
        store.writer.upsertViewStates(w, listOf(state().copy(channelId = channel)))
        store.writer.applyInboxLocally(w, type, task, InboxChange.MarkUnread)
        assertEquals(setOf(channel), store.reader.unreadChannelIds(w))
        val muted = studio.otherstuff.ambulando.core.preferences.AttentionTypes().withEnabled("task", false)
        assertTrue(store.reader.unreadChannelIds(w, muted).isEmpty())
        store.writer.upsertViewStates(w, listOf(state(version = 2).copy(channelId = channel)), authoritative = true)
        assertTrue(store.reader.unreadChannelIds(w).isEmpty())
        val file = FileRecord(w, Fixtures.newId(), Fixtures.SCOPE_A, channel, null, null, "Upload",
            contentType = "text/plain", sizeBytes = 1, sha256 = null, createdAt = "", updatedAt = "")
        store.writer.upsertFiles(w, listOf(file))
        assertEquals(setOf(channel), store.reader.unreadChannelIds(w))
        store.writer.upsertFiles(w, listOf(file.copy(channelId = other, rowVersion = 2,
            raw = buildJsonObject { put("channel_id", other) })))
        assertEquals(setOf(other), store.reader.unreadChannelIds(w))
        store.writer.markViewedLocally(w, listOf(ViewedResource(ViewStateRecord.ResourceType.FILE, file.id, 2)))
        assertTrue(store.reader.unreadChannelIds(w).isEmpty())
    }

    @Test fun typedDeckRejectionsRecoverOnlyConfirmedOrSupersededPositions() = withStore { store ->
        val c = store.writer.saveConnection(ConnectionRecord.create(TowerOrigin(Fixtures.ORIGIN), TestKeys.NPUB, null))
        val ids = List(4) { Fixtures.newId() }
        val writes = ids.map { id ->
            store.writer.upsertViewStates(w, listOf(state(viewed = 1).copy(resourceId = id, channelId = Fixtures.CHANNEL_1)))
            store.writer.enqueueWrite(c, w, TestKeys.NPUB, WriteIntent(WriteKind.VIEW_MARK, id, buildJsonObject {
                put("deck_bulk", true)
                put("resources", buildJsonArray { add(buildJsonObject {
                    put("resource_type", "task"); put("resource_id", id); put("viewed_activity_version", "4"); put("expected_inbox_version", 0)
                }) })
            }))
        }
        fun row(index: Int, activity: Int, viewed: Int) = mapOf("workspace_id" to w, "resource_type" to "task",
            "resource_id" to ids[index], "channel_id" to Fixtures.CHANNEL_1, "activity_version" to activity,
            "viewed_activity_version" to viewed, "inbox_version" to 0, "row_version" to 2)
        val transport = StubTransport { r ->
            when {
                r.method == "GET" -> 200 to listing(row(0, 4, 4), row(2, 4, 1))
                pathOf(r.url).endsWith(ids[1]) -> 409 to mapOf("state" to row(1, 5, 4))
                pathOf(r.url).endsWith(ids[3]) -> 404 to emptyMap<String, Any>()
                else -> 409 to emptyMap<String, Any>()
            }
        }
        drain(transport, store, c)
        assertEquals(1, transport.recorded.count { it.method == "GET" && pathOf(it.url).endsWith("/resource-view-states") })
        assertNull(store.reader.writeItem(writes[0].id))
        assertNull(store.reader.writeItem(writes[1].id))
        assertFalse(store.reader.viewState(w, type, ids[0])!!.inboxUnread)
        assertTrue(store.reader.viewState(w, type, ids[1])!!.inboxUnread)
        assertEquals(WriteState.CONFLICT, store.reader.writeItem(writes[2].id)?.state)
        assertEquals(WriteState.FAILED, store.reader.writeItem(writes[3].id)?.state)
        assertTrue(store.reader.viewState(w, type, ids[3])!!.inboxUnread)
    }

    @Test fun aFileReadIsSentToTheUnifiedViewedRoute() = withStore { store ->
        val c = store.writer.saveConnection(ConnectionRecord.create(TowerOrigin(Fixtures.ORIGIN), TestKeys.NPUB, null))
        val file = Fixtures.newId()
        store.writer.enqueueWrite(c, w, TestKeys.NPUB, WriteIntent(WriteKind.VIEW_MARK, null, buildJsonObject {
            put("resources", kotlinx.serialization.json.JsonArray(listOf(buildJsonObject { put("resource_type", "file"); put("resource_id", file); put("viewed_activity_version", 4) })))
        }))
        val transport = StubTransport { 200 to mapOf("state" to fileRow(file)) }
        drain(transport, store, c)
        val put = transport.recorded.single { it.method == "PUT" }
        assertTrue(pathOf(put.url).endsWith("/resource-view-states/file/$file"))
        assertEquals(4, parseJsonObject(put.body!!, "body")["viewed_activity_version"]!!.jsonPrimitive.int)
    }

    @Test fun fileAndFileCommentEventsAsTowerSendThemRefreshTheFilesAndTheInbox() {
        val channel = Fixtures.newId(); val file = Fixtures.newId()
        // Envelope fields as serialized by the server: entity_type is "file" for the file and for its comments (the event type differs).
        val raw = JsonObject(mapOf(
            "row_version" to JsonPrimitive(7), "cursor" to JsonPrimitive("c7"), "workspace_id" to JsonPrimitive(w),
            "event_type" to JsonPrimitive("flightdeck_pg.file_comment.created"), "entity_type" to JsonPrimitive("file"), "entity_id" to JsonPrimitive(file),
            "operation" to JsonPrimitive("updated"), "channel_id" to JsonPrimitive(channel), "entity_row_version" to JsonPrimitive(3),
            "payload" to JsonObject(mapOf("file_id" to JsonPrimitive(file), "comment_id" to JsonPrimitive(Fixtures.newId()))),
        ))
        val plan = EventPlan.make(listOf(TowerEvent.parse(raw)!!), w)
        assertTrue(plan.refreshes.contains(EventPlan.Refresh.ChannelFiles(channel)))
        assertTrue("a file comment brings a dismissed file card back through an inbox read", plan.refreshes.contains(EventPlan.Refresh.Inbox))
        val folder = TowerEvent.parse(JsonObject(raw + mapOf("entity_type" to JsonPrimitive("file_folder"), "event_type" to JsonPrimitive("flightdeck_pg.file_folder.updated"))))!!
        assertTrue(EventPlan.make(listOf(folder), w).refreshes.none { it == EventPlan.Refresh.Inbox })
    }
    @Test fun unknownOrOutOfBoundsTokenCannotOfferOrApplyPersonalControls() = withStore { store ->
        assertFalse(state(version = -1).supportsInbox)
        assertFalse(state(version = Int.MAX_VALUE.toLong() + 1).supportsInbox)
        store.writer.upsertViewStates(w, listOf(state(version = -1, unread = true)))
        store.writer.applyInboxLocally(w, type, task, InboxChange.Dismiss(4))
        store.writer.clearInboxUnreadLocally(w, listOf(ViewedResource(type, task, 4)))
        val cached = store.reader.viewState(w, type, task)!!
        assertEquals(-1L, cached.inboxVersion)
        assertFalse(cached.inboxDismissed)
        assertNotNull(cached.inboxUnreadActivityVersion)
    }


    @Test fun chatDoneRetriesTheSameBoundedReadAndDismissalTogether() = withStore { store ->
        val c = store.writer.saveConnection(ConnectionRecord.create(TowerOrigin(Fixtures.ORIGIN), TestKeys.NPUB, null))
        val thread = ViewStateRecord.ResourceType.THREAD
        store.writer.upsertViewStates(w, listOf(state(activity = 5, viewed = 1, unread = true).copy(resourceType = thread)))
        val item = store.writer.enqueueWrite(c, w, TestKeys.NPUB, intent(
            "resource_type" to JsonPrimitive("thread"), "activity_version" to JsonPrimitive("4"),
            "optimistic_chat_done" to JsonPrimitive(true), "unread" to JsonPrimitive(false),
            "dismissed_activity_version" to JsonPrimitive(4), "viewed_activity_version" to JsonPrimitive(4)))
        val local = store.reader.viewState(w, thread, task)!!
        assertEquals(4L, local.viewedActivityVersion)
        assertEquals(5L, local.inboxUnreadActivityVersion)
        assertTrue(local.unread)
        assertFalse(local.inboxDismissed)
        val unavailable = StubTransport { 503 to emptyMap<String, String>() }
        drain(unavailable, store, c)
        assertNotNull(store.reader.writeItem(item.id))
        store.writer.retryWrite(item.id, force = true)
        val accepted = StubTransport { 200 to mapOf("state" to (reply(1, true).getValue("state") +
            mapOf("resource_type" to "thread", "activity_version" to 5, "inbox_dismissed" to false))) }
        drain(accepted, store, c)
        val (_, body) = sent(accepted)
        assertEquals(sent(unavailable), sent(accepted))
        assertEquals(JsonPrimitive(false), body["unread"])
        assertEquals(JsonPrimitive(4), body["viewed_activity_version"])
        assertEquals(JsonPrimitive(4), body["dismissed_activity_version"])
        assertNull(body["optimistic_chat_done"])
        assertNull(store.reader.writeItem(item.id))
    }
}
