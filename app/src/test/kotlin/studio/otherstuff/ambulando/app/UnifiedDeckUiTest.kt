package studio.otherstuff.ambulando.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import kotlinx.serialization.json.JsonObject
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import studio.otherstuff.ambulando.app.ui.deck.*
import studio.otherstuff.ambulando.app.ui.nav.AppServices
import studio.otherstuff.ambulando.app.ui.nav.LocalAppServices
import studio.otherstuff.ambulando.app.ui.nav.ScreenScope
import studio.otherstuff.ambulando.app.ui.nav.WorkRoute
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.app.ui.theme.AppearancePreference
import studio.otherstuff.ambulando.core.briefing.Briefing
import studio.otherstuff.ambulando.core.briefing.BriefingEntry
import studio.otherstuff.ambulando.core.context.NavChannel
import studio.otherstuff.ambulando.core.context.NavScope
import studio.otherstuff.ambulando.core.context.SidebarGroup
import studio.otherstuff.ambulando.core.context.WorkContext
import studio.otherstuff.ambulando.core.goals.Goal
import studio.otherstuff.ambulando.core.goals.GoalCheckpoint
import studio.otherstuff.ambulando.core.goals.GoalDocument
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.surfaces.PinRecord
import studio.otherstuff.ambulando.core.transport.ChannelRecord
import studio.otherstuff.ambulando.core.transport.FileRecord
import studio.otherstuff.ambulando.core.transport.MemberRecord
import studio.otherstuff.ambulando.core.transport.MessageRecord
import studio.otherstuff.ambulando.core.transport.TaskRecord
import studio.otherstuff.ambulando.core.transport.ThreadRecord
import studio.otherstuff.ambulando.core.transport.ViewStateRecord
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
class UnifiedDeckUiTest {
    @get:Rule val compose = createComposeRule()
    private val w = "11111111-1111-4111-8111-111111111111"
    private val s = "22222222-2222-4222-8222-222222222222"
    private val chGeneral = "33333333-3333-4333-8333-333333333333"
    private val chDesign = "33333333-3333-4333-8333-333333333334"
    private val me = "npub1pete"
    private val rick = "npub1rick"
    private val store = LocalStore(Files.createTempDirectory("unified-deck").toFile(), 10)
    @After fun close() = store.close()

    private val openedRoutes = mutableListOf<WorkRoute>()
    private var kanbanOpens = 0
    private val inboxChanges = mutableListOf<InboxChange>()
    private val completedTasks = mutableListOf<String>()

    private var bulkSnapshot: DeckInboxSnapshot? = null
    private val intents = object : DeckIntents {
        override fun setPinned(pinned: Boolean, type: PinRecord.ResourceType, id: String) {}
        override fun retryPinWrite(writeId: String) {}
        override fun discardPinWrite(writeId: String) {}
        override fun refreshInbox(context: WorkContext) {}
        override fun markAllRead(snapshot: DeckInboxSnapshot) { bulkSnapshot = snapshot }
        override fun markRead(resources: List<ViewStateRecord>) {}
        override fun markDone(taskId: String) { completedTasks += taskId }
        override fun changeInbox(state: ViewStateRecord, change: InboxChange) {
            inboxChanges += change
            runBlocking { store.writer.applyInboxLocally(w, state.resourceType, state.resourceId, change) }
        }
        override fun openInChat(channelId: String, threadId: String?) { openedRoutes += WorkRoute.Channel(w, channelId) }
        override fun refreshCanvases(force: Boolean) {}
        override suspend fun createCanvas(title: String): Result<String> = Result.failure(IllegalStateException())
        override fun refreshLaunchers(force: Boolean) {}
        override fun launchApp(url: String) {}
        override fun showToolbox() {}
        override fun openTasksBoard() { kanbanOpens++ }
    }

    private fun seedWorkspace(includeOldOnlyInDesign: Boolean = false) = runBlocking {
        val now = Instant.now()
        store.writer.replaceMembers(w, listOf(
            MemberRecord(w, me, "a1", "human", "Pete"),
            MemberRecord(w, rick, "a2", "agent", "Rick"),
        ))
        store.writer.upsertChannels(w, s, listOf(
            ChannelRecord(w, chGeneral, s, "general", updatedAt = now.toString()),
            ChannelRecord(w, chDesign, s, "design", updatedAt = now.toString()),
        ), complete = true)

        val tasks = (1..7).map { i ->
            val updated = if (i <= 5) now.minusSeconds(i * 600L) else now.minusSeconds(10L * 24 * 3600)
            TaskRecord(
                workspaceId = w,
                id = "task-$i",
                scopeId = s,
                channelId = if (i <= 6) chGeneral else chDesign,
                threadId = null,
                title = "Build item $i",
                description = "Work $i",
                state = if (i == 1) "review" else "in_progress",
                priority = "rock",
                assignedToNpub = if (i == 1 || i == 2) me else rick,
                createdByNpub = rick,
                rowVersion = 1,
                activityVersion = 2,
                createdAt = updated.toString(),
                updatedAt = updated.toString(),
            )
        }
        store.writer.upsertTasks(w, tasks)
        store.writer.upsertViewStates(w, listOf(
            ViewStateRecord(w, ViewStateRecord.ResourceType.TASK, "task-1", s, chGeneral, 2, 1, null, 1, now.toString(), 0L),
            ViewStateRecord(w, ViewStateRecord.ResourceType.TASK, "task-2", s, chGeneral, 2, 2, null, 1, now.toString(), 0L),
        ))
        if (includeOldOnlyInDesign) {
            val stale = now.minusSeconds(10L * 24 * 3600).toString()
            store.writer.upsertThreads(w, listOf(ThreadRecord(w, "t-old", chDesign, "m-old", "Legacy design thread", updatedAt = stale)))
            store.writer.upsertMessages(listOf(MessageRecord(w, "m-old", chDesign, threadId = "t-old", threadSourceId = "m-old", body = "Archived note", senderNpub = rick, createdAt = stale, updatedAt = stale)))
        } else {
            val recent = now.minusSeconds(120).toString()
            store.writer.upsertThreads(w, listOf(ThreadRecord(w, "t-1", chGeneral, "m-1", "Inbox improvements", updatedAt = recent)))
            store.writer.upsertMessages(listOf(MessageRecord(w, "m-1", chGeneral, threadId = "t-1", threadSourceId = "m-1", body = "Ship it", senderNpub = rick, createdAt = recent, updatedAt = recent)))
        }
    }

    private fun nav(context: WorkContext) = WorkNavigation(
        groups = listOf(SidebarGroup(NavScope(s, "Ambulando"), listOf(NavChannel(chGeneral, s, "general"), NavChannel(chDesign, s, "design")), false)),
        labels = mapOf(chGeneral to "general", chDesign to "design"),
        context = context,
    )

    private fun samplePins() = PinsSnapshot(
        items = listOf(
            PinnedItem(PinRecord(w, "p1", PinRecord.ResourceType.CHANNEL, chDesign, chDesign, s, true, 1, null, 1L, "", JsonObject(emptyMap())), "design", chDesign, s),
            PinnedItem(PinRecord(w, "p2", PinRecord.ResourceType.TASK, "task-1", chGeneral, s, true, 2, null, 1L, "", JsonObject(emptyMap())), "Build item 1", chGeneral, s),
        ),
        loaded = true,
    )

    private fun sampleGoals() = DeckGoalsModel(
        focus = listOf(
            GoalDocument(
                FileRecord(w, "g1", s, chGeneral, null, null, "native.goal.json", contentType = Goal.MIME, sizeBytes = null, sha256 = null, createdAt = "", updatedAt = ""),
                "v1",
                Goal.create("Native apps on every device", "Ship Android first", "2026-11-01", "2026-12-18")
                    .copy(checkpoints = listOf(GoalCheckpoint("c1", "A", reached = true), GoalCheckpoint("c2", "B", reached = true), GoalCheckpoint("c3", "C"))),
            ),
        ),
        loaded = true,
        ready = true,
        canCreate = true,
    )

    private fun sampleBriefing(): @Composable () -> Unit = {
        val today = LocalDate.now()
        val entry = BriefingEntry(Instant.now(), listOf("Two things need your attention today."), emptyList(), null)
        PersonalDailyBriefing(
            content = Briefing(w, me, "Rick", mapOf(today to entry)),
            loaded = true,
            failure = null,
            day = today,
            today = today,
            pending = false,
            onDay = {},
            onRefresh = {},
        )
    }

    private fun waitForText(text: String, present: Boolean = true) = compose.waitUntil(5_000) {
        compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty() == present
    }

    @Test @Config(qualifiers = "w412dp-h915dp")
    fun workspaceDeckShowsGreetingCollapsibleBriefingSupportingPillsAndCappedInProgressWithKanbanRoute() {
        seedWorkspace()
        val services = AppServices(null, {}, { openedRoutes += it }, {}, { _, _ -> }, unlocked = true, sample = false)
        val screen = ScreenScope("conn", w, "npub1app", me, null, null)
        compose.setContent {
            AmbulandoTheme(AppearancePreference.DARK) {
                CompositionLocalProvider(LocalAppServices provides services) {
                    DeckScreen(
                        store = store,
                        screen = screen,
                        navigation = nav(WorkContext.HOME),
                        pins = samplePins(),
                        intents = intents,
                        active = true,
                        briefing = sampleBriefing(),
                        goals = sampleGoals().copy(onAllGoals = { openedRoutes += WorkRoute.Goals(w) }),
                    )
                }
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("deck.pill.active").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("deck.workspace").assertIsDisplayed()
        compose.onNodeWithTag("deck.greeting").assertIsDisplayed()
        compose.onNodeWithTag("home.briefing").assertIsDisplayed()
        compose.onNodeWithTag("home.briefing.private").assertIsDisplayed()
        compose.onNodeWithText("Two things need your attention today.").assertIsDisplayed()

        // Collapsing briefing keeps 1-line preview and brings Latest updates into view on a compact phone.
        compose.onNodeWithTag("home.briefing.collapse").performClick()
        compose.onNodeWithTag("home.briefing.preview").assertIsDisplayed()
        compose.onAllNodesWithTag("home.briefing.paragraph").assertCountEquals(0)
        waitForText("Inbox improvements")
        compose.onNodeWithTag("deck.inbox.readMenu").performClick()
        compose.onNodeWithText("Mark all as read").performClick()
        assertEquals(listOf("task-1"), bulkSnapshot!!.unreadFor(w, null, null).map { it.resourceId })

        compose.onNodeWithTag("deck.pill.goals").assertContentDescriptionEquals("Goals, 1").performClick()
        compose.onNodeWithTag("home.goals.all").performClick()
        assertEquals(WorkRoute.Goals(w), openedRoutes.last())
        compose.onNodeWithTag("deck.pill.pinned").assertContentDescriptionEquals("Pinned, 2").performClick()
        compose.onNodeWithTag("pin.drag.task-1").performClick()
        assertEquals(WorkRoute.Task(w, "task-1"), openedRoutes.last())
        compose.onNodeWithTag("deck.pill.active").assertContentDescriptionEquals("In progress, 6").performClick()

        // Active sheet shows total count 6, capped at max 5 visible tasks, and View all opens Kanban!
        compose.onNodeWithTag("deck.sheet.active").assertIsDisplayed()
        compose.onNodeWithTag("deck.inProgress.count").assertTextEquals("6")
        val inProgressRows = compose.onAllNodes(hasTestTag("deck.inProgress.row.task-2") or hasTestTag("deck.inProgress.row.task-3") or hasTestTag("deck.inProgress.row.task-4") or hasTestTag("deck.inProgress.row.task-5") or hasTestTag("deck.inProgress.row.task-6") or hasTestTag("deck.inProgress.row.task-7"))
        inProgressRows.assertCountEquals(5)
        compose.onNodeWithTag("deck.inProgress.viewAll").performClick()
        assertEquals(1, kanbanOpens)
    }

    @Test fun movedUploadBelongsOnlyToTheDestinationEvenOutsideTheDeckWindow() = runBlocking {
        seedWorkspace()
        val old = "2023-01-01T00:00:00Z"
        val file = FileRecord(w, "upload", s, chGeneral, null, null, "notes.txt", contentType = "text/plain",
            sizeBytes = 1, sha256 = null, createdAt = old, updatedAt = old)
        store.writer.upsertFiles(w, listOf(file))
        suspend fun targets(channel: String): Set<String> {
            val snapshot = DeckInbox.load(store, w, me, WorkContext(s, channel), listOf(channel))
            assertTrue(snapshot.items.none { it.recordId == file.id })
            return snapshot.unreadFor(w, s, channel).map { it.resourceId }.toSet()
        }
        assertTrue(file.id in targets(chGeneral))
        store.writer.upsertFiles(w, listOf(file.copy(channelId = chDesign, rowVersion = 2,
            raw = JsonObject(mapOf("channel_id" to kotlinx.serialization.json.JsonPrimitive(chDesign))))))
        assertTrue(file.id !in targets(chGeneral))
        assertTrue(file.id in targets(chDesign))
    }

    @Test fun channelDeckHidesBriefingAndGoalsFiltersPinsLocallyAndOffersQuietState() {
        seedWorkspace(includeOldOnlyInDesign = true)
        runBlocking {
            store.writer.upsertViewStates(w, listOf(ViewStateRecord(w, ViewStateRecord.ResourceType.TASK,
                "task-7", s, chDesign, 2, 0, updatedAt = "2024-01-01T00:00:00Z")))
        }
        val services = AppServices(null, {}, { openedRoutes += it }, {}, { _, _ -> }, unlocked = true, sample = false)
        val screen = ScreenScope("conn", w, "npub1app", me, s, chDesign)
        compose.setContent {
            AmbulandoTheme(AppearancePreference.LIGHT) {
                CompositionLocalProvider(LocalAppServices provides services) {
                    DeckScreen(
                        store = store,
                        screen = screen,
                        navigation = nav(WorkContext(s, chDesign)),
                        pins = samplePins(),
                        intents = intents,
                        active = true,
                        briefing = null,
                        goals = null,
                    )
                }
            }
        }
        waitForText("Quiet in #design")
        compose.onNodeWithTag("deck.inbox.readMenu").performClick()
        compose.onNodeWithText("Mark all as read").performClick()
        assertEquals(listOf("task-7"), bulkSnapshot!!.unreadFor(w, s, chDesign).map { it.resourceId })
        compose.onNodeWithTag("deck.channel").assertIsDisplayed()
        compose.onNodeWithTag("deck.greeting").assertDoesNotExist()
        compose.onNodeWithTag("home.briefing").assertDoesNotExist()
        compose.onNodeWithTag("deck.pill.goals").assertDoesNotExist()
        compose.onNodeWithTag("deck.inbox.search").assertIsDisplayed()

        compose.onNodeWithTag("deck.pill.pinned").assertContentDescriptionEquals("Pinned, 1").performClick()
        compose.onNodeWithTag("pin.drag.$chDesign").performClick()
        assertEquals(WorkRoute.Channel(w, chDesign), openedRoutes.last())

        // Quiet state offers Show all activity -> switches out of 5-day window and reveals older thread & task!
        compose.onNodeWithTag("deck.quiet.allActivity").performClick()
        waitForText("Legacy design thread")
        compose.onNodeWithText("Build item 7").assertIsDisplayed()
    }

    @Test fun filterShortcutsAndExpandableActionsDistinguishDoneWithUpdateFromCompleteTask() {
        seedWorkspace()
        val services = AppServices(null, {}, { openedRoutes += it }, {}, { _, _ -> }, unlocked = true, sample = false)
        val screen = ScreenScope("conn", w, "npub1app", me, null, null)
        compose.setContent {
            AmbulandoTheme(AppearancePreference.DARK) {
                CompositionLocalProvider(LocalAppServices provides services) {
                    DeckScreen(
                        store = store,
                        screen = screen,
                        navigation = nav(WorkContext.HOME),
                        pins = samplePins(),
                        intents = intents,
                        active = true,
                    )
                }
            }
        }
        waitForText("Build item 1")

        // Unread filter narrows to task-1 only.
        compose.onNodeWithTag("deck.scope.unread").performClick()
        waitForText("Inbox improvements", present = false)
        compose.onNodeWithText("Build item 1").assertIsDisplayed()

        // Expanding row actions reveals distinct Done (inbox dismissal) and Complete task (shared work).
        compose.onAllNodesWithTag("deck.inbox.more").onFirst().performClick()
        compose.onNodeWithTag("deck.inbox.done.update").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("deck.inbox.done").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(listOf("task-1"), completedTasks)

        // Done with this update dismisses personally and shows Undo without completing again.
        compose.onNodeWithTag("deck.inbox.done.update").performScrollTo().performClick()
        assertTrue(inboxChanges.last() is InboxChange.Dismiss)
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("deck.inbox.undoBar").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test @Config(qualifiers = "w1000dp-h800dp")
    fun wideWindowRendersTwoColumnWorkspaceDeckWithGoalsPinsAndInProgress() {
        seedWorkspace()
        val services = AppServices(null, {}, { openedRoutes += it }, {}, { _, _ -> }, unlocked = true, sample = false)
        val screen = ScreenScope("conn", w, "npub1app", me, null, null)
        compose.setContent {
            AmbulandoTheme(AppearancePreference.LIGHT) {
                CompositionLocalProvider(LocalAppServices provides services) {
                    DeckScreen(
                        store = store,
                        screen = screen,
                        navigation = nav(WorkContext.HOME),
                        pins = samplePins(),
                        intents = intents,
                        active = true,
                        briefing = sampleBriefing(),
                        goals = sampleGoals(),
                    )
                }
            }
        }
        waitForText("Inbox improvements")
        compose.onNodeWithTag("deck.activity.list").assertIsDisplayed()
        compose.onNodeWithTag("deck.supporting.column").assertIsDisplayed()
        compose.onNodeWithTag("deck.goals.section").assertIsDisplayed()
        compose.onNodeWithTag("deck.pinned.section").assertIsDisplayed()
        compose.onNodeWithTag("deck.inProgress.section").assertIsDisplayed()
        compose.onNodeWithText("Native apps on every device").assertIsDisplayed()
        compose.onNodeWithText("2 of 3 checkpoints", substring = true).assertIsDisplayed()
    }
}
