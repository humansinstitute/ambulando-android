package studio.otherstuff.ambulando.core.store

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Test
import studio.otherstuff.ambulando.core.store.StoreFixtures.W
import studio.otherstuff.ambulando.core.support.Fixtures
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.chat.threadMenu
import studio.otherstuff.ambulando.core.surfaces.WorkspaceAgentRecord
import studio.otherstuff.ambulando.core.transport.DocRecord
import studio.otherstuff.ambulando.core.transport.MemberRecord
import studio.otherstuff.ambulando.core.transport.TaskRecord
import studio.otherstuff.ambulando.core.transport.ThreadRecord
import studio.otherstuff.ambulando.core.transport.ViewStateRecord
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Query-count benchmark (not a device frame/latency measurement): which screen reads a sync burst wakes while a thread is
 * open. Each probe is one live query a screen holds, with its matcher and its read. The burst scenarios are fixed so the
 * same run can be repeated before and after an invalidation change. Results are printed as `BENCH` lines.
 */
class ScreenInvalidationBenchmark {
    private val at = "2026-10-01T00:00:00.000Z"
    private val thread = "00000000-0000-4000-8000-0000000000f1"
    private val ch1 = Fixtures.CHANNEL_1
    private val ch2 = Fixtures.CHANNEL_2

    class Probe(val name: String, val matches: (ChangeKey) -> Boolean, val load: suspend () -> Any?) {
        val loads = AtomicInteger()
        val nanos = AtomicLong()
        @Volatile var last: Any? = null
    }

    private fun rich(i: Int) = """
        ## Update $i
        Here is **bold**, _italic_, `code` and a [link](https://example.com/$i).
        - first item $i
        - second item with more words to wrap across lines
        > quoted context for reply $i
        ```kotlin
        val x = $i
        ```
    """.trimIndent()

    private suspend fun seed(store: LocalStore): ConnectionRecord {
        val c = StoreFixtures.connect(store)
        store.writer.replaceWorkspaces(c.id, listOf(StoreFixtures.workspace(W, "Studio")))
        store.writer.upsertScopes(W, listOf(StoreFixtures.scope(Fixtures.SCOPE_A, "Scope")), complete = true)
        store.writer.upsertChannels(W, Fixtures.SCOPE_A, listOf(StoreFixtures.channel(ch1, Fixtures.SCOPE_A, "one"), StoreFixtures.channel(ch2, Fixtures.SCOPE_A, "two")), complete = true)
        store.writer.replaceMembers(W, (0 until 40).map { MemberRecord(W, "actor-$it", "npub1member$it", if (it < 6) "agent" else "human", "Member $it") })
        store.writer.replaceWorkspaceAgents(W, (0 until 6).map {
            WorkspaceAgentRecord(W, "00000000-0000-4000-8000-0000000a000$it", "npub1member$it", "Agent $it", null, emptyList(), it, true, false, 1, at, Fixtures.obj(mapOf("id" to "a$it")))
        })
        store.writer.upsertThreads(W, listOf(ThreadRecord(W, thread, ch1, "root", "Topic", updatedAt = at)))
        val threadRows = (0 until 300).map { i ->
            StoreFixtures.message("t-$i", rich(i), "2026-10-01T01:%02d:%02d.000Z".format(i / 60, i % 60), ch1, thread = thread, source = "t-0")
        }
        threadRows.chunked(100).forEach { store.writer.upsertMessages(it) }
        val channelRows = (0 until 1000).map { i -> StoreFixtures.message("c2-$i", "Channel two $i", "2026-10-01T02:%02d:%02d.000Z".format(i / 60 % 60, i % 60), ch2) }
        channelRows.chunked(200).forEach { store.writer.upsertMessages(it) }
        store.writer.upsertTasks(W, (0 until 200).map { task("task-$it", it, 1) })
        store.writer.upsertDocs(W, (0 until 100).map { doc("doc-$it", 1) })
        store.writer.upsertViewStates(W, (0 until 200).map { view(it, 1) })
        return c
    }

    private fun task(id: String, i: Int, v: Long) = TaskRecord(
        workspaceId = W, id = id, scopeId = Fixtures.SCOPE_A, channelId = if (i % 2 == 0) ch1 else ch2, title = "Task $i v$v", description = "About $i",
        state = "new", priority = "sand", assignedToNpub = null, rowVersion = v, createdAt = at, updatedAt = at,
        raw = Fixtures.obj(mapOf("id" to id, "title" to "Task $i v$v", "row_version" to v)),
    )

    private fun doc(id: String, v: Long) = DocRecord(
        workspaceId = W, id = id, scopeId = Fixtures.SCOPE_A, channelId = ch2, storageObjectId = "obj-$id", title = "Doc $id v$v", summary = "Summary",
        rowVersion = v, createdAt = at, updatedAt = at, raw = Fixtures.obj(mapOf("id" to id, "row_version" to v)),
    )

    private fun view(i: Int, v: Long) = ViewStateRecord(W, ViewStateRecord.ResourceType.TASK, "task-$i", Fixtures.SCOPE_A, ch2, activityVersion = v + 1,
        viewedActivityVersion = 0, updatedAt = at)

    /** The live queries an open thread screen holds, with the matchers in the app source at 959ae62 (before this change). */
    private fun threadScreenBefore(store: LocalStore, c: ConnectionRecord, visibleRows: List<String>): List<Probe> {
        val w = W
        val r = store.reader
        val navTables = setOf(StoreTable.SCOPES, StoreTable.CHANNELS, StoreTable.VIEW_STATES, StoreTable.MEMBERS, StoreTable.APP_STATE, StoreTable.ACCESS, StoreTable.WORKSPACES, StoreTable.PROFILES)
        val probes = mutableListOf(
            Probe("app.navigation(scopes+channels)", { true }) { r.scopes(w) to r.channels(w) },
            Probe("app.navSnapshot", { it.table in navTables }) { r.people(c.id, w); r.viewStates(w) },
            Probe("app.unreadChannels", { it.workspaceId == w || it.table == StoreTable.APP_STATE }) { r.viewStates(w).filter { it.unread }.mapNotNull { it.channelId }.toSet() },
            Probe("app.people", { it.workspaceId == w || it.table == StoreTable.PROFILES }) { r.people(c.id, w) },
            Probe("chat.channelLabels.people", { it.workspaceId == w || it.table == StoreTable.PROFILES }) { r.people(c.id, w) },
            Probe("chat.conversation.channelLabels.people", { it.workspaceId == w || it.table == StoreTable.PROFILES }) { r.people(c.id, w) },
            Probe("chat.threadChannel", { it.workspaceId == w }) { r.thread(w, thread)?.channelId },
            Probe("chat.agentProgress", { it.workspaceId == w }) { r.conversationAgentActivities(w, ch1, thread) },
            Probe("chat.threadCount", { it.workspaceId == w }) { r.threadMessageCount(w, thread) },
            Probe("chat.feed", { it.workspaceId == w }) { r.threadMessages(w, thread, 50, 0) },
            Probe("chat.agentDirectory", { it.workspaceId == w }) { r.workspaceAgents(w) },
            Probe("chat.people", { it.workspaceId == w || it.table == StoreTable.PROFILES }) { r.people(c.id, w) },
            Probe("chat.threadRemoved", { it.workspaceId == w }) { r.isAccessRemoved(w, FlaggedTable.THREADS, thread) },
            Probe("header.menu", { it.workspaceId == w }) { r.threadMenu(w, thread) to r.thread(w, thread)?.title },
            Probe("header.record", { it.workspaceId == w }) { r.thread(w, thread) },
            Probe("header.participants", { it.workspaceId == w }) { r.conversationParticipants(w, thread) },
        )
        for (id in visibleRows) {
            probes += Probe("row.reactions", { it.workspaceId == w && it.table in setOf(StoreTable.REACTIONS, StoreTable.ACCESS) }) { r.reactions(w, listOf(id)) }
            probes += Probe("row.controls.writes", { it.table == StoreTable.WRITES }) { r.workspaceWrites(c.id, w, id) }
            probes += Probe("row.editStatus.writes", { it.table == StoreTable.WRITES }) { r.workspaceWrites(c.id, w, id) }
        }
        return probes
    }

    /** The same screen with the matchers and screen-level row reads the app uses after this change. */
    private fun threadScreenAfter(store: LocalStore, c: ConnectionRecord, visibleRows: List<String>): List<Probe> {
        val w = W
        val r = store.reader
        val shown = java.util.concurrent.atomic.AtomicReference(setOf(ch1))
        val conversation = ScreenInvalidation.conversation(w, ch1) { shown.get() }
        return listOf(
            Probe("app.navigation(scopes+channels)", ScreenInvalidation.navigation(w)) { r.scopes(w) to r.channels(w) },
            Probe("app.navSnapshot", ScreenInvalidation.navSnapshot(w)) { r.people(c.id, w); r.viewStates(w) },
            Probe("app.unreadChannels", ScreenInvalidation.unread(w)) { r.viewStates(w).filter { it.unread }.mapNotNull { it.channelId }.toSet() },
            Probe("app.people", ScreenInvalidation.people(w)) { r.people(c.id, w) },
            Probe("chat.channelLabels.people", ScreenInvalidation.people(w)) { r.people(c.id, w) },
            Probe("chat.conversation.channelLabels.people", ScreenInvalidation.people(w)) { r.people(c.id, w) },
            Probe("chat.threadChannel", ScreenInvalidation.thread(w)) { r.thread(w, thread)?.channelId },
            Probe("chat.agentProgress", ScreenInvalidation.agentProgress(w, ch1)) { r.conversationAgentActivities(w, ch1, thread) },
            Probe("chat.threadCount", conversation) { r.threadMessageCount(w, thread) },
            Probe("chat.feed", conversation) { r.threadMessages(w, thread, 50, 0).also { rows -> shown.set(rows.mapTo(hashSetOf(ch1)) { it.channelId }) } },
            Probe("chat.agentDirectory", ScreenInvalidation.agents(w)) { r.workspaceAgents(w) },
            Probe("chat.people", ScreenInvalidation.people(w)) { r.people(c.id, w) },
            Probe("chat.threadRemoved", ScreenInvalidation.thread(w)) { r.isAccessRemoved(w, FlaggedTable.THREADS, thread) },
            Probe("header.menu", ScreenInvalidation.conversation(w, ch1)) { r.threadMenu(w, thread) to r.thread(w, thread)?.title },
            Probe("header.record", ScreenInvalidation.thread(w)) { r.thread(w, thread) },
            Probe("header.participants", ScreenInvalidation.conversation(w, ch1)) { r.conversationParticipants(w, thread) },
            Probe("screen.reactions", ScreenInvalidation.reactions(w)) { r.reactions(w, visibleRows).groupBy { it.targetId } },
            Probe("screen.writes", ScreenInvalidation.writes(w)) { r.workspaceWrites(c.id, w).groupBy { it.targetId } },
        )
    }

    private class Run(val name: String, val probes: List<Probe>, val ms: Double)

    private suspend fun measure(store: LocalStore, probes: List<Probe>, burst: suspend () -> Unit): Run {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            for (p in probes) scope.launch {
                store.liveQuery(p.matches) {
                    val t = System.nanoTime()
                    try { p.load() } finally { p.nanos.addAndGet(System.nanoTime() - t); p.loads.incrementAndGet() }
                }.collect { p.last = it }
            }
            waitFor(10_000) { probes.all { it.loads.get() >= 1 } }
            delay(300)
            for (p in probes) { p.loads.set(0); p.nanos.set(0) }
            burst()
            // Quiescence: one coalescer interval plus slack, then until no probe is still reading.
            var previous = -1
            while (true) {
                delay(400)
                val now = probes.sumOf { it.loads.get() }
                if (now == previous) break
                previous = now
            }
            return Run("", probes, probes.sumOf { it.nanos.get() } / 1e6)
        } finally {
            scope.cancel()
        }
    }

    private suspend fun chatBurstOtherChannel(store: LocalStore) {
        repeat(20) { round ->
            store.writer.upsertMessages((0 until 25).map { i -> StoreFixtures.message("burst-$round-$i", "Burst $round $i", "2026-10-02T00:%02d:%02d.000Z".format(round, i), ch2) })
            delay(30)
        }
    }

    private suspend fun workBurst(store: LocalStore) {
        repeat(10) { round ->
            val v = round + 2L
            store.writer.upsertTasks(W, (0 until 5).map { task("task-${round * 5 + it}", round * 5 + it, v) })
            store.writer.upsertDocs(W, (0 until 3).map { doc("doc-${round * 3 + it}", v) })
            store.writer.upsertViewStates(W, (0 until 5).map { view(round * 5 + it, v) })
            delay(30)
        }
    }

    private suspend fun ownThreadArrivals(store: LocalStore) {
        repeat(5) { i ->
            store.writer.upsertMessages(listOf(StoreFixtures.message("arrive-$i", "New reply $i", "2026-10-03T00:00:%02d.000Z".format(i), ch1, thread = thread, source = "t-0", sender = TestKeys.NPUB)))
            delay(150)
        }
    }

    /** Reactions on other channel posts, plus the person's own queued writes on posts that are not on screen. */
    private suspend fun reactionAndWriteBurst(store: LocalStore, c: ConnectionRecord) {
        repeat(10) { i ->
            store.writer.upsertReaction(studio.otherstuff.ambulando.core.transport.ReactionRecord(W, "00000000-0000-4000-8000-0000000e%04d".format(i), "message", "c2-$i", "thumbs_up", "npub1member7", updatedAt = at))
            store.writer.enqueueWrite(c, W, "npub1app", WriteIntent(WriteKind.REACTION_ADD, "c2-$i",
                kotlinx.serialization.json.buildJsonObject { put("target_type", kotlinx.serialization.json.JsonPrimitive("message")); put("emoji", kotlinx.serialization.json.JsonPrimitive("thumbs_up")) }))
            delay(120)
        }
    }

    private fun report(variant: String, scenario: String, run: Run) {
        val grouped = run.probes.groupBy { it.name }.map { (name, ps) -> "$name=${ps.sumOf { it.loads.get() }}" }
        println("BENCH variant=$variant scenario=$scenario totalLoads=${run.probes.sumOf { it.loads.get() }} readMs=${"%.1f".format(run.ms)} ${grouped.joinToString(" ")}")
    }

    private fun scenario(variant: String, probes: (LocalStore, ConnectionRecord, List<String>) -> List<Probe>) = runBlocking {
        val bursts: List<Pair<String, suspend (LocalStore, ConnectionRecord) -> Unit>> = listOf(
            "chatBurstOtherChannel" to { s, _ -> chatBurstOtherChannel(s) }, "workBurst" to { s, _ -> workBurst(s) },
            "ownThreadArrivals" to { s, _ -> ownThreadArrivals(s) }, "reactionAndWriteBurst" to ::reactionAndWriteBurst,
        )
        for ((name, burst) in bursts) {
            StoreFixtures.store(intervalMillis = 100).use { store ->
                val c = seed(store)
                val visible = (288 until 300).map { "t-$it" }
                // Warm-up pass (JIT) on the same data, not reported.
                measure(store, probes(store, c, visible)) { }
                val run = measure(store, probes(store, c, visible)) { burst(store, c) }
                report(variant, name, run)
            }
        }
    }

    @Test fun threadScreenBeforeChange() = scenario("before", ::threadScreenBefore)

    @Test fun threadScreenAfterChange() = scenario("after", ::threadScreenAfter)
}
