package studio.otherstuff.ambulando.core.store

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.otherstuff.ambulando.core.store.StoreFixtures.W
import studio.otherstuff.ambulando.core.store.StoreFixtures.W2
import studio.otherstuff.ambulando.core.store.StoreFixtures.message
import studio.otherstuff.ambulando.core.support.Fixtures
import studio.otherstuff.ambulando.core.transport.ThreadRecord
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Selective invalidation: relevant changes still reach a screen; unrelated ones do not re-run its read. */
class ScreenInvalidationTests {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ch1 = Fixtures.CHANNEL_1
    private val ch2 = Fixtures.CHANNEL_2
    private val thread = "00000000-0000-4000-8000-0000000000f1"
    private val at = "2026-10-01T00:00:00.000Z"

    @After fun tearDown() = scope.cancel()

    private suspend fun <T> kotlinx.coroutines.channels.ReceiveChannel<T>.next(): T = withTimeout(3_000) { receive() }

    @Test fun messageAndThreadWritesNameTheirChannel() = runBlocking {
        StoreFixtures.store().use { store ->
            val stream = store.changes.subscribe()
            store.writer.upsertMessages(listOf(message("m1", "Hello", at, ch1)))
            assertEquals(setOf(ChangeKey(StoreTable.MESSAGES, W, ch1)), stream.next())
            store.writer.upsertThreads(W, listOf(ThreadRecord(W, thread, ch2, null, "Topic", updatedAt = at)))
            assertEquals(setOf(ChangeKey(StoreTable.THREADS, W, ch2)), stream.next())
            stream.cancel()
        }
    }

    @Test fun aMessageOrThreadMovingChannelNotifiesBothChannels() = runBlocking {
        StoreFixtures.store().use { store ->
            val stream = store.changes.subscribe()
            store.writer.upsertMessages(listOf(message("m1", "Hello", at, ch1)))
            assertEquals(setOf(ChangeKey(StoreTable.MESSAGES,W,ch1)),stream.next())
            store.writer.upsertThreads(W, listOf(ThreadRecord(W, thread, ch1, null, "Topic", updatedAt = at)))
            assertEquals(setOf(ChangeKey(StoreTable.THREADS,W,ch1)),stream.next())
            store.writer.upsertMessages(listOf(message("m1", "Hello", at, ch2, rowVersion = 2)))
            assertEquals(setOf(ChangeKey(StoreTable.MESSAGES, W, ch2), ChangeKey(StoreTable.MESSAGES, W, ch1)), stream.next())
            store.writer.upsertThreads(W, listOf(ThreadRecord(W, thread, ch2, null, "Topic", rowVersion = 2, updatedAt = at, raw = Fixtures.obj(mapOf("id" to thread, "row_version" to 2)))))
            assertEquals(setOf(ChangeKey(StoreTable.THREADS, W, ch2), ChangeKey(StoreTable.THREADS, W, ch1)), stream.next())
            stream.cancel()
        }
    }

    /** A thread screen as the conversation screen holds it: feed, count and reactions, with the production matchers. */
    private class Screen(store: LocalStore, scope: CoroutineScope, thread: String, channel: String, limit: Int = 50) {
        val loads = AtomicInteger()
        val rows = AtomicReference<List<Pair<String, String>>>(emptyList())
        val count = AtomicInteger(-1)
        val reactions = AtomicReference<Map<String, List<String>>>(emptyMap())
        private val shown = AtomicReference(setOf(channel))
        private val changes = ScreenInvalidation.conversation(W, channel) { shown.get() }
        val ids: List<String> get() = rows.get().map { it.first }
        fun body(id: String) = rows.get().firstOrNull { it.first == id }?.second
        val jobs = listOf(
            scope.launch {
                store.liveQuery(changes) {
                    loads.incrementAndGet()
                    store.reader.threadMessages(W, thread, limit).also { page -> shown.set(ScreenInvalidation.conversationChannels(store.reader, W, channel, thread, page)) }
                }.collect { page -> rows.set(page.map { it.id to it.body }) }
            },
            scope.launch { store.liveQuery(changes) { store.reader.threadMessageCount(W, thread) }.collect { count.set(it) } },
            scope.launch {
                store.liveQuery(ScreenInvalidation.reactions(W)) {
                    store.reader.reactions(W, store.reader.threadMessages(W, thread, limit).map { it.id }).groupBy({ it.targetId }, { it.emoji })
                }.collect { reactions.set(it) }
            },
        )
        fun cancel() = jobs.forEach { it.cancel() }
    }

    @Test fun aThreadScreenReloadsForItsChannelButNotForAnotherChannelsBurst() = runBlocking {
        StoreFixtures.store().use { store ->
            store.writer.upsertMessages(listOf(message("root", "Root", at, ch1, thread = thread, source = "root")))
            val screen = Screen(store, scope, thread, ch1)
            waitFor { screen.ids == listOf("root") }
            delay(150) // the seed write's own batch may still be delivered once
            val settled = screen.loads.get()
            repeat(10) { round -> store.writer.upsertMessages((0 until 20).map { message("other-$round-$it", "Other", at, ch2) }) }
            store.writer.upsertTasks(W, emptyList())
            delay(200)
            assertEquals("another channel's burst does not re-run the thread read", settled, screen.loads.get())
            store.writer.upsertMessages(listOf(message("reply", "Reply", "2026-10-01T00:00:01.000Z", ch1, thread = thread, source = "root")))
            waitFor { screen.ids == listOf("root", "reply") && screen.count.get() == 2 }
            screen.cancel()
        }
    }

    @Test fun editsReactionsDeletionsAndAccessLossReachAChannelScopedScreen() = runBlocking {
        StoreFixtures.store().use { store ->
            store.writer.upsertMessages(listOf(
                message("root", "Root", at, ch1, thread = thread, source = "root"),
                message("reply", "Reply", "2026-10-01T00:00:01.000Z", ch1, thread = thread, source = "root"),
            ))
            val screen = Screen(store, scope, thread, ch1)
            waitFor { screen.ids == listOf("root", "reply") }
            delay(150)
            val beforeEdit = screen.loads.get()
            store.writer.upsertMessages(listOf(message("reply", "Edited", "2026-10-01T00:00:01.000Z", ch1, thread = thread, source = "root", rowVersion = 2)))
            waitFor { screen.body("reply") == "Edited" }
            assertTrue("the edit re-ran the screen's read", screen.loads.get() > beforeEdit)
            store.writer.upsertReaction(studio.otherstuff.ambulando.core.transport.ReactionRecord(W, "00000000-0000-4000-8000-0000000e0001", "message", "reply", "heart", "npub1other", updatedAt = at))
            waitFor { screen.reactions.get()["reply"] == listOf("heart") }
            store.writer.applyTombstones(W, setOf(Tombstone.Reaction("00000000-0000-4000-8000-0000000e0001")))
            waitFor { screen.reactions.get()["reply"] == null }
            store.writer.applyTombstones(W, setOf(Tombstone.Message("reply")))
            waitFor { screen.ids == listOf("root") && screen.count.get() == 1 }
            val beforeAccess = screen.loads.get()
            store.writer.markAccessRemoved(W, AccessTarget.Channel(ch1))
            waitFor { screen.loads.get() > beforeAccess }
            assertTrue(store.reader.threadMessages(W, thread, 50).all { it.accessRemoved })
            screen.cancel()
        }
    }

    @Test fun inheritedRowsStoredUnderAnotherChannelKeepTheThreadCurrentOnAndOffThePage() = runBlocking {
        StoreFixtures.store().use { store ->
            // Two inherited rows, then 60 replies, so with a 50-row page one inherited row is off the page.
            store.writer.upsertEffectiveThreadPage(W, ch1, thread, listOf(
                message("old-inherited", "Off page", "2026-09-29T00:00:00.000Z", ch1, thread = "parent").copy(effectiveThreadId = thread),
                message("inherited", "Earlier", "2026-09-30T00:00:00.000Z", ch1, thread = "parent").copy(effectiveThreadId = thread),
            ))
            store.writer.upsertMessages((0 until 60).map { message("r$it", "Reply $it", "2026-10-01T00:%02d:00.000Z".format(it), ch1, thread = thread, source = "r0") })
            // The parent's canonical rows live in channel 2 (as a parent channel's sync stores them).
            store.writer.upsertMessages(listOf(
                message("old-inherited", "Off page", "2026-09-29T00:00:00.000Z", ch2, thread = "parent", rowVersion = 2),
                message("inherited", "Earlier", "2026-09-30T00:00:00.000Z", ch2, thread = "parent", rowVersion = 2),
            ))
            val screen = Screen(store, scope, thread, ch1, limit = 61)
            waitFor { screen.ids.firstOrNull() == "inherited" && screen.count.get() == 62 }
            // An edit of a shown inherited row arrives under channel 2.
            store.writer.upsertMessages(listOf(message("inherited", "Earlier, edited", "2026-09-30T00:00:00.000Z", ch2, thread = "parent", rowVersion = 3)))
            waitFor { screen.body("inherited") == "Earlier, edited" }
            // A reaction on it.
            store.writer.upsertReaction(studio.otherstuff.ambulando.core.transport.ReactionRecord(W, "00000000-0000-4000-8000-0000000e0002", "message", "inherited", "thumbs_up", "npub1other", updatedAt = at))
            waitFor { screen.reactions.get()["inherited"] == listOf("thumbs_up") }
            // Deleting the off-page inherited row in channel 2 changes the count although the row is not shown.
            store.writer.upsertMessages(listOf(message("old-inherited", "Off page", "2026-09-29T00:00:00.000Z", ch2, thread = "parent", rowVersion = 3).copy(deleted = true)))
            waitFor { screen.count.get() == 61 }
            // Deleting the shown inherited row removes it.
            store.writer.upsertMessages(listOf(message("inherited", "Earlier, edited", "2026-09-30T00:00:00.000Z", ch2, thread = "parent", rowVersion = 4).copy(deleted = true)))
            waitFor { "inherited" !in screen.ids && screen.count.get() == 60 }
            screen.cancel()
        }
    }

    @Test fun conversationMatcherFollowsChannelsOfShownRowsAndStaysInItsWorkspace() {
        val shown = setOf(ch1, "inherited-channel")
        val m = ScreenInvalidation.conversation(W, ch1) { shown }
        assertTrue(m(ChangeKey(StoreTable.MESSAGES, W, ch1)))
        assertTrue("a channel-less key may affect any channel", m(ChangeKey(StoreTable.MESSAGES, W)))
        assertTrue("an edit of an inherited row stored under another channel", m(ChangeKey(StoreTable.MESSAGES, W, "inherited-channel")))
        assertTrue(m(ChangeKey(StoreTable.ACCESS, W)))
        assertTrue(m(ChangeKey(StoreTable.CHANNELS, W)))
        assertTrue("a connection-wide reset", m(ChangeKey(StoreTable.MESSAGES)))
        assertFalse(m(ChangeKey(StoreTable.MESSAGES, W, ch2)))
        assertFalse(m(ChangeKey(StoreTable.THREADS, W, ch2)))
        assertFalse(m(ChangeKey(StoreTable.TASKS, W)))
        assertFalse(m(ChangeKey(StoreTable.VIEW_STATES, W)))
        assertFalse("another workspace never wakes this screen", m(ChangeKey(StoreTable.MESSAGES, W2, ch1)))
        assertFalse(m(ChangeKey(StoreTable.ACCESS, W2)))
    }

    @Test fun listAndDirectoryMatchersWakeOnlyForTheirTablesAndAccess() {
        val cases = listOf(
            Triple(ScreenInvalidation.people(W), setOf(StoreTable.MEMBERS, StoreTable.AGENTS, StoreTable.WORKSPACES, StoreTable.ACCESS), StoreTable.MESSAGES),
            Triple(ScreenInvalidation.docs(W), setOf(StoreTable.DOCS, StoreTable.CHANNELS, StoreTable.SCOPES, StoreTable.ACCESS), StoreTable.TASKS),
            Triple(ScreenInvalidation.docBody(W), setOf(StoreTable.DOCS, StoreTable.DOC_BODIES, StoreTable.ACCESS), StoreTable.MESSAGES),
            Triple(ScreenInvalidation.files(W), setOf(StoreTable.FILES, StoreTable.FOLDERS, StoreTable.ACCESS), StoreTable.DOCS),
            Triple(ScreenInvalidation.tasks(W), setOf(StoreTable.TASKS, StoreTable.TASK_RELATIONSHIPS, StoreTable.ACCESS), StoreTable.MESSAGES),
            Triple(ScreenInvalidation.navigation(W), setOf(StoreTable.SCOPES, StoreTable.CHANNELS, StoreTable.APP_STATE, StoreTable.ACCESS), StoreTable.MESSAGES),
            Triple(ScreenInvalidation.navSnapshot(W), setOf(StoreTable.FILES, StoreTable.VIEW_STATES, StoreTable.MEMBERS, StoreTable.AGENTS, StoreTable.MESSAGES, StoreTable.THREADS, StoreTable.ACCESS), StoreTable.TASKS),
            Triple(ScreenInvalidation.unread(W), setOf(StoreTable.FILES, StoreTable.VIEW_STATES, StoreTable.APP_STATE, StoreTable.ACCESS), StoreTable.TASKS),
            Triple(ScreenInvalidation.reactions(W), setOf(StoreTable.REACTIONS, StoreTable.ACCESS), StoreTable.MESSAGES),
        )
        for ((m, relevant, unrelated) in cases) {
            for (t in relevant) assertTrue("$t", m(ChangeKey(t, W)))
            assertFalse("$unrelated", m(ChangeKey(unrelated, W)))
            for (t in relevant) assertFalse("$t of another workspace", m(ChangeKey(t, W2)))
        }
        assertTrue("profiles have no workspace", ScreenInvalidation.people(W)(ChangeKey(StoreTable.PROFILES)))
        assertTrue(ScreenInvalidation.writes(W)(ChangeKey(StoreTable.WRITES)))
        assertFalse(ScreenInvalidation.writes(W)(ChangeKey(StoreTable.WRITES, W2)))
    }
}
