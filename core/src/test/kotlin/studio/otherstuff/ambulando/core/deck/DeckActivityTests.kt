package studio.otherstuff.ambulando.core.deck

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.otherstuff.ambulando.core.Ids
import studio.otherstuff.ambulando.core.TestKeys
import studio.otherstuff.ambulando.core.bytes
import studio.otherstuff.ambulando.core.context.WorkContext
import studio.otherstuff.ambulando.core.obj
import studio.otherstuff.ambulando.core.surfaces.AgentActivityRecord

/** Deck's Inbox and Recent cards follow the web's overview projection. */
class DeckActivityTests {
    private val otherChannel = Ids.channel3
    private val NOW = java.time.Instant.parse("2026-10-25T00:00:00Z").toEpochMilli()

    private fun sources() = DeckActivity.Sources(
        channelScopes = mapOf(Ids.channel1 to Ids.scopeA, Ids.channel2 to Ids.scopeA, otherChannel to Ids.scopeB),
        threads = listOf(
            DeckActivity.ThreadActivity("t1", Ids.channel1, true, null, "Plan the launch\nmore", "ok", "2026-10-24T10:00:00.000Z", 3),
            DeckActivity.ThreadActivity("t2", otherChannel, true, "Ops sync", null, "done", "2026-10-24T12:00:00.000Z", 1),
        ),
        tasks = listOf(
            DeckActivity.TaskRow("k-open", Ids.scopeA, Ids.channel2, "Open task", null, "review", "2026-10-20T00:00:00.000Z", "2026-10-24T09:00:00.000Z"),
            DeckActivity.TaskRow("k-done-read", Ids.scopeA, Ids.channel1, "Finished", null, "done", "2026-10-20T00:00:00.000Z", "2026-10-24T11:00:00.000Z"),
            DeckActivity.TaskRow("k-done-unread", Ids.scopeA, Ids.channel1, "Finished unread", null, "done", "2026-10-20T00:00:00.000Z", "2026-10-24T08:00:00.000Z"),
            DeckActivity.TaskRow("k-archived", Ids.scopeA, Ids.channel1, "Archived", null, "archived", "2026-10-20T00:00:00.000Z", "2026-10-24T13:00:00.000Z"),
        ),
        taskComments = mapOf("k-open" to DeckActivity.CommentActivity(2, "2026-10-24T11:30:00.000Z")),
        docs = listOf(DeckActivity.DocRow("d1", null, Ids.channel1, "Spec", "Draft", false, "2026-10-20T00:00:00.000Z", "2026-10-23T00:00:00.000Z")),
        docComments = mapOf("d1" to DeckActivity.CommentActivity(1, "2026-10-22T00:00:00.000Z")),
        files = listOf(DeckActivity.FileRow("f1", Ids.scopeB, otherChannel, "plan.pdf", null, "application/pdf", false,
            "2026-10-21T00:00:00.000Z", "2026-10-21T00:00:00.000Z")),
        viewStates = listOf(DeckActivity.ViewStateRow("task", "k-done-unread", true), DeckActivity.ViewStateRow("thread", "t1", true)),
    )

    @Test fun homeShowsEverythingNewestFirstWithTheWebsTaskRules() {
        val items = DeckActivity.inbox(sources(), WorkContext.HOME, NOW)
        assertEquals("done tasks only while unread, archived never; comments move a task up",
            listOf("chat:t2", "task:k-open", "chat:t1", "task:k-done-unread", "document:d1", "file:f1"), items.map { it.id })
        val task = items.first { it.recordId == "k-open" }
        assertEquals("2 recent comments", task.reason)
        assertEquals("Review", task.subtitle)
        assertEquals("2026-10-24T11:30:00.000Z", task.activityAt)
        assertEquals("a conversation's first line is its title", "Plan the launch", items.first { it.recordId == "t1" }.title)
        assertTrue(items.first { it.recordId == "t1" }.isUnread)
        assertEquals("1 unresolved comment", items.first { it.recordId == "d1" }.reason)
        assertEquals("Uploaded file", items.first { it.recordId == "f1" }.reason)
        assertEquals("1 message", items.first { it.recordId == "t2" }.reason)
    }

    @Test fun onlyTheLatestFiveDaysAreShownAndTheBoundaryIsExact() {
        val edge = "2026-10-20T00:00:00.000Z"
        val s = DeckActivity.Sources(
            threads = listOf(
                DeckActivity.ThreadActivity("in", Ids.channel1, true, "Inside", null, "x", edge, 1),
                DeckActivity.ThreadActivity("out", Ids.channel1, true, "Outside", null, "x", "2026-10-19T23:59:59.999Z", 1),
                DeckActivity.ThreadActivity("bad", Ids.channel1, true, "Unreadable", null, "x", "not a time", 1),
            ),
            channelScopes = mapOf(Ids.channel1 to Ids.scopeA),
        )
        assertEquals(setOf("in"), DeckActivity.inbox(s, WorkContext.HOME, NOW).map { it.recordId }.toSet())
        assertFalse(DeckActivity.withinWindow("2026-10-25T00:00:00.001Z", NOW))
        assertEquals("a record updated again moves back inside the window", true, DeckActivity.withinWindow("2026-10-24T00:00:00.000Z", NOW))
        assertEquals("equal activity times keep a stable id order", listOf("chat:a", "chat:b"), DeckActivity.inbox(DeckActivity.Sources(
            threads = listOf("b", "a").map { DeckActivity.ThreadActivity(it, Ids.channel1, true, it, null, "x", edge, 1) },
            channelScopes = mapOf(Ids.channel1 to Ids.scopeA)), WorkContext.HOME, NOW).map { it.id })
    }

    @Test fun fullHistoryKeepsWhatDeckHidesAndSourceLabelsNameTheChannel() {
        val old = DeckActivity.ThreadActivity("old", Ids.channel1, true, "Old talk", null, "bye", "2026-01-01T00:00:00.000Z", 4)
        val s = sources().copy(threads = sources().threads + old)
        assertTrue(DeckActivity.inbox(s, WorkContext.HOME, NOW).none { it.recordId == "old" })
        val all = DeckActivity.inbox(s, WorkContext.HOME, NOW, windowed = false)
        assertEquals("old", all.last().recordId)
        val labels = mapOf(Ids.channel1 to "launch")
        assertEquals("Thread · #launch", DeckActivity.sourceLabel(all.first { it.recordId == "t1" }, labels))
        assertEquals("Task · Review · Unavailable channel", DeckActivity.sourceLabel(all.first { it.recordId == "k-open" }, labels))
        assertEquals("Document · #launch", DeckActivity.sourceLabel(all.first { it.recordId == "d1" }, labels))
        assertEquals("ok", DeckActivity.updateLine(all.first { it.recordId == "t1" }))
        assertEquals("2 recent comments", DeckActivity.updateLine(all.first { it.recordId == "k-open" }))
        assertEquals("1 unresolved comment · Draft", DeckActivity.updateLine(all.first { it.recordId == "d1" }))
    }

    @Test fun dismissedCardsStayInTheFeedMarkedSoTheViewerCanRestoreThem() {
        val s = sources().copy(viewStates = sources().viewStates + listOf(DeckActivity.ViewStateRow("thread", "t1", false, dismissed = true), DeckActivity.ViewStateRow("task", "k-open", true)))
        val items = DeckActivity.inbox(s, WorkContext(Ids.scopeA), NOW)
        assertEquals(listOf("t1"), items.filter { it.isDismissed }.map { it.recordId })
        assertTrue("a dismissal changes nothing about the record or the other cards", items.first { it.recordId == "k-open" }.isUnread && !items.first { it.recordId == "k-open" }.isDismissed)
        assertEquals("order is the same with or without a dismissal", DeckActivity.inbox(sources(), WorkContext(Ids.scopeA), NOW).map { it.id }, items.map { it.id })
    }

    @Test fun aFileCardTakesUnreadAndDismissedFromItsOwnViewStateOnly() {
        val s = sources().copy(viewStates = sources().viewStates + listOf(DeckActivity.ViewStateRow("file", "f1", true, dismissed = true)))
        val file = DeckActivity.inbox(s, WorkContext.HOME, NOW).first { it.recordId == "f1" }
        assertTrue(file.isUnread); assertTrue(file.isDismissed)
        val without = DeckActivity.inbox(sources(), WorkContext.HOME, NOW).first { it.recordId == "f1" }
        assertTrue("with no served view state a file card is plain: no unread, no dismissal", !without.isUnread && !without.isDismissed)
        assertEquals("a file's state never leaks to a task or document with the same id", false, DeckActivity.inbox(s, WorkContext.HOME, NOW).first { it.recordId == "d1" }.isDismissed)
    }

    @Test fun scopeAndChannelNarrowTheFeed() {
        val scoped = DeckActivity.inbox(sources(), WorkContext(Ids.scopeA), NOW)
        assertEquals("a record without a scope id uses its channel's scope", setOf("k-open", "t1", "k-done-unread", "d1"), scoped.map { it.recordId }.toSet())
        assertEquals(listOf("k-open"), DeckActivity.inbox(sources(), WorkContext(Ids.scopeA, Ids.channel2), NOW).map { it.recordId })
    }

    @Test fun typeTogglesAndSearchCombine() {
        val items = DeckActivity.inbox(sources(), WorkContext.HOME, NOW)
        assertEquals(listOf("k-open", "k-done-unread"), DeckActivity.filter(items, setOf(DeckActivity.Kind.TASK), "").map { it.recordId })
        assertEquals(listOf("t2"), DeckActivity.filter(items, DeckActivity.Kind.entries.toSet(), "  OPS   sync ").map { it.recordId })
        assertTrue("all types hidden shows nothing", DeckActivity.filter(items, emptySet(), "").isEmpty())
    }

    @Test fun recentChannelsKeepEachChannelsNewestConversationInScope() {
        val s = sources()
        val extra = DeckActivity.ThreadActivity("t3", Ids.channel1, true, "Older", null, "", "2026-10-23T00:00:00.000Z", 1)
        assertEquals(listOf("t2", "t1"), DeckActivity.recentChannels(s.threads + extra, null, s.channelScopes).map { it.threadId })
        assertEquals(listOf("t1"), DeckActivity.recentChannels(s.threads + extra, Ids.scopeA, s.channelScopes).map { it.threadId })
    }

    @Test fun workingAgentsAndMentionsAreShownAsTheWebDoes() {
        val activity = AgentActivityRecord.parse(obj("id" to Ids.uuid(1, "0008"), "workspace_id" to Ids.workspace, "channel_id" to Ids.channel1,
            "thread_id" to Ids.uuid(2, "0008"), "activity_id" to "a", "visibility" to "user_visible", "sequence" to 1, "state" to "working", "lease_expires_at" to "2026-10-25T00:03:00Z"))
        val s = sources().copy(threads = listOf(DeckActivity.ThreadActivity(Ids.uuid(2, "0008"), Ids.channel1, true, null,
            "## Ask @[Ann Lee](mention:person:npub1x) about @[Plan](mention:document:d1)", "ok", "2026-10-25T00:00:00.000Z", 2)),
            activities = listOf(activity))
        val chat = DeckActivity.inbox(s, WorkContext.HOME, java.time.Instant.parse("2026-10-25T00:00:00Z").toEpochMilli()).first { it.kind == DeckActivity.Kind.CHAT }
        assertTrue(chat.isWorking)
        assertEquals("Ask @Ann Lee about Plan", chat.title)
        assertEquals("Conversation", DeckActivity.threadTitle(DeckActivity.ThreadActivity("x", Ids.channel1, false, " ", null, "", "", 1)))
        assertEquals("x".repeat(90) + "…", DeckActivity.threadTitle(DeckActivity.ThreadActivity("x", Ids.channel1, true, "x".repeat(100), null, "", "", 1)))
        assertEquals("In progress", DeckActivity.taskStateLabel("in_progress"))
        assertEquals("Cancelled", DeckActivity.taskStateLabel("cancelled"))
    }

    @Test fun mineFilterMatchesAssignedAuthoredParticipatedAndMentionedItems() {
        val me = "npub1viewer"
        val other = "npub1other"
        val s = DeckActivity.Sources(
            channelScopes = mapOf(Ids.channel1 to Ids.scopeA),
            viewerNpub = me,
            memberNames = mapOf(me to "Pete", other to "Rick"),
            threads = listOf(
                DeckActivity.ThreadActivity("t-mine", Ids.channel1, true, "My thread", null, "hi", "2026-10-24T12:00:00Z", 2, latestSenderNpub = other, participantNpubs = setOf(me, other)),
                DeckActivity.ThreadActivity("t-mention", Ids.channel1, true, "Ping", null, "hey @[Pete](mention:person:$me)", "2026-10-24T11:00:00Z", 1, latestSenderNpub = other, participantNpubs = setOf(other)),
                DeckActivity.ThreadActivity("t-other", Ids.channel1, true, "Other", null, "unrelated", "2026-10-24T10:00:00Z", 1, latestSenderNpub = other, participantNpubs = setOf(other)),
            ),
            tasks = listOf(
                DeckActivity.TaskRow("k-assigned", Ids.scopeA, Ids.channel1, "Assigned to me", null, "in_progress", "2026-10-24T09:00:00Z", "2026-10-24T09:00:00Z", assignedToNpub = me),
                DeckActivity.TaskRow("k-other", Ids.scopeA, Ids.channel1, "Assigned elsewhere", null, "ready", "2026-10-24T08:00:00Z", "2026-10-24T08:00:00Z", assignedToNpub = other),
            ),
            docs = listOf(
                DeckActivity.DocRow("d-mine", Ids.scopeA, Ids.channel1, "My doc", "Notes", false, "2026-10-24T07:00:00Z", "2026-10-24T07:00:00Z", createdByNpub = me),
            ),
            files = listOf(
                DeckActivity.FileRow("f-other", Ids.scopeA, Ids.channel1, "a.png", null, "image/png", false, "2026-10-24T06:00:00Z", "2026-10-24T06:00:00Z", createdByNpub = other, sizeBytes = 245_760L),
            ),
        )
        val all = DeckActivity.inbox(s, WorkContext.HOME, NOW)
        val mine = DeckActivity.filter(all, DeckActivity.Kind.entries.toSet(), "", DeckActivity.FilterScope.MINE)
        assertEquals(setOf("t-mine", "t-mention", "k-assigned", "d-mine"), mine.map { it.recordId }.toSet())
        assertEquals("Rick", all.first { it.recordId == "t-mine" }.latestSenderName)
        assertEquals(1, all.first { it.recordId == "t-mine" }.replyCount)
        assertEquals("240 KB", DeckActivity.formatFileSize(245_760L))
    }

    @Test fun inProgressTasksIncludesOnlyInProgressStateWithActiveAgentMetadataAndCapsAtFive() {
        val agent = "npub1rick"
        val threadInProgress = Ids.uuid(9, "0008")
        val threadBacklog = Ids.uuid(9, "0010")
        val threadReview = Ids.uuid(9, "0011")
        val threadReady = Ids.uuid(9, "0012")
        val oldTasks = (1..7).map { i ->
            DeckActivity.TaskRow(
                id = "k-$i",
                scopeId = Ids.scopeA,
                channelId = if (i <= 6) Ids.channel1 else Ids.channel2,
                title = "Task $i",
                description = null,
                state = "in_progress",
                createdAt = "2026-10-01T00:00:00Z",
                updatedAt = "2026-10-0${i}T00:00:00Z", // older than the 5-day feed window
                assignedToNpub = agent,
                threadId = if (i == 1) threadInProgress else null,
            )
        }
        val nonInProgressWithWorkingAgents = listOf(
            DeckActivity.TaskRow("k-backlog", Ids.scopeA, Ids.channel1, "Backlog task", null, "backlog", "2026-10-24T00:00:00Z", "2026-10-24T23:50:00Z", threadId = threadBacklog),
            DeckActivity.TaskRow("k-review", Ids.scopeA, Ids.channel1, "Review task", null, "review", "2026-10-24T00:00:00Z", "2026-10-24T23:51:00Z", threadId = threadReview),
            DeckActivity.TaskRow("k-ready", Ids.scopeA, Ids.channel1, "Ready task", null, "ready", "2026-10-24T00:00:00Z", "2026-10-24T23:52:00Z", threadId = threadReady),
            DeckActivity.TaskRow("k-done", Ids.scopeA, Ids.channel1, "Done", null, "done", "2026-10-24T00:00:00Z", "2026-10-24T23:00:00Z"),
        )
        fun workingLease(idSuffix: String, threadId: String, updatedAt: String) = AgentActivityRecord.parse(obj(
            "id" to Ids.uuid(1, idSuffix), "workspace_id" to Ids.workspace, "channel_id" to Ids.channel1,
            "thread_id" to threadId, "activity_id" to "act-$idSuffix", "agent_npub" to agent,
            "visibility" to "user_visible", "sequence" to 1, "state" to "working",
            "updated_at" to updatedAt, "lease_expires_at" to "2026-10-25T00:05:00Z",
        ))
        val s = DeckActivity.Sources(
            channelScopes = mapOf(Ids.channel1 to Ids.scopeA, Ids.channel2 to Ids.scopeA),
            tasks = oldTasks + nonInProgressWithWorkingAgents,
            activities = listOf(
                workingLease("0009", threadInProgress, "2026-10-24T23:55:00Z"),
                workingLease("0013", threadBacklog, "2026-10-24T23:59:00Z"),
                workingLease("0014", threadReview, "2026-10-24T23:59:30Z"),
                workingLease("0015", threadReady, "2026-10-24T23:59:45Z"),
            ),
            memberNames = mapOf(agent to "Rick"),
        )
        // Workspace level: only the 7 actual in_progress tasks count (never backlog/review/ready despite working agents).
        val workspaceSummary = DeckActivity.inProgressTasks(s, WorkContext.HOME, NOW)
        assertEquals(7, workspaceSummary.totalCount)
        assertEquals(5, workspaceSummary.items.size)
        assertTrue(workspaceSummary.items.all { it.state == "in_progress" })
        assertTrue(workspaceSummary.items.none { it.taskId in setOf("k-backlog", "k-review", "k-ready", "k-done") })
        // k-1 has the newest meaningful activity via its active agent metadata.
        assertEquals("k-1", workspaceSummary.items.first().taskId)
        assertTrue(workspaceSummary.items.first().isAgentWorking)
        assertEquals("Rick", workspaceSummary.items.first().actorName)
        assertFalse(workspaceSummary.items[1].isAgentWorking)
        assertEquals("k-7", workspaceSummary.items[1].taskId)

        // Channel level with explicit scope: scoped strictly to channel2 (1 task)
        val channelSummary = DeckActivity.inProgressTasks(s, WorkContext(Ids.scopeA, Ids.channel2), NOW)
        assertEquals(1, channelSummary.totalCount)
        assertEquals(listOf("k-7"), channelSummary.items.map { it.taskId })
    }

    @Test fun inProgressTasksUsesActiveStatusForMetadataOnlyAndChecksChannelBeforeNullableScope() {
        val agent = "npub1rick"
        val owner = "npub1ana"
        val linkedThread = Ids.uuid(9, "0020")
        val s = DeckActivity.Sources(
            channelScopes = mapOf(Ids.channel1 to Ids.scopeA, Ids.channel2 to Ids.scopeA),
            tasks = listOf(
                // Older active agent lease on k-agent, newer direct task update on k-newer (both in_progress).
                DeckActivity.TaskRow("k-agent", Ids.scopeA, Ids.channel1, "Agent task", null, "in_progress", "2026-10-24T10:00:00Z", "2026-10-24T10:00:00Z", assignedToNpub = owner, threadId = linkedThread),
                DeckActivity.TaskRow("k-newer", Ids.scopeA, Ids.channel2, "Newer task", null, "in_progress", "2026-10-24T10:00:00Z", "2026-10-24T23:58:00Z", assignedToNpub = owner),
                // Review task with a live working agent on its thread must never enter inProgressTasks.
                DeckActivity.TaskRow("k-review-live", Ids.scopeA, Ids.channel2, "Review live", null, "review", "2026-10-24T10:00:00Z", "2026-10-24T23:59:00Z", assignedToNpub = owner, threadId = linkedThread),
            ),
            activities = listOf(
                AgentActivityRecord.parse(obj(
                    "id" to Ids.uuid(1, "0021"), "workspace_id" to Ids.workspace, "channel_id" to Ids.channel1,
                    "thread_id" to linkedThread, "activity_id" to "act-21", "agent_npub" to agent,
                    "visibility" to "user_visible", "sequence" to 1, "state" to "working",
                    "updated_at" to "2026-10-24T23:50:00Z", "lease_expires_at" to "2026-10-25T00:05:00Z",
                )),
            ),
            memberNames = mapOf(agent to "Rick", owner to "Ana"),
        )
        val workspaceSummary = DeckActivity.inProgressTasks(s, WorkContext.HOME, NOW)
        assertEquals(2, workspaceSummary.totalCount)
        // Ordered strictly by most recent activityAt; active agent status is metadata only.
        assertEquals(listOf("k-newer", "k-agent"), workspaceSummary.items.map { it.taskId })
        assertTrue(workspaceSummary.items[1].isAgentWorking)
        assertEquals("Rick", workspaceSummary.items[1].actorName)

        // Channel match runs before nullable task scopeId / channelScopes lookup.
        val nullableScopeSources = DeckActivity.Sources(
            channelScopes = emptyMap(),
            tasks = listOf(
                DeckActivity.TaskRow("k-null-scope-ch2", null, Ids.channel2, "Null scope ch2", null, "in_progress", "2026-10-24T10:00:00Z", "2026-10-24T23:58:00Z", assignedToNpub = owner),
                DeckActivity.TaskRow("k-scopeA-ch1", Ids.scopeA, Ids.channel1, "Scope A ch1", null, "in_progress", "2026-10-24T10:00:00Z", "2026-10-24T23:59:00Z", assignedToNpub = owner),
                DeckActivity.TaskRow("k-review-null-scope-ch2", null, Ids.channel2, "Review ch2", null, "review", "2026-10-24T10:00:00Z", "2026-10-24T23:59:30Z", assignedToNpub = owner, threadId = linkedThread),
            ),
            activities = s.activities,
            memberNames = s.memberNames,
        )
        val channelContext = WorkContext(scopeId = Ids.scopeA, channelId = Ids.channel2)
        val channelInProgress = DeckActivity.inProgressTasks(nullableScopeSources, channelContext, NOW)
        assertEquals(1, channelInProgress.totalCount)
        assertEquals(listOf("k-null-scope-ch2"), channelInProgress.items.map { it.taskId })

        val channelInbox = DeckActivity.inbox(nullableScopeSources, channelContext, NOW)
        assertEquals(setOf("k-null-scope-ch2", "k-review-null-scope-ch2"), channelInbox.map { it.recordId }.toSet())
    }

    @Test fun dayBucketGroupsTodayYesterdayWeekdaysAndOlderDates() {
        val zone = java.time.ZoneOffset.UTC
        val now = java.time.Instant.parse("2026-12-14T15:00:00Z").toEpochMilli() // Monday 14 Dec 2026
        assertEquals("Today", DeckActivity.dayBucket("2026-12-14T09:00:00Z", now, zone))
        assertEquals("Yesterday", DeckActivity.dayBucket("2026-12-13T18:00:00Z", now, zone))
        assertEquals("Friday", DeckActivity.dayBucket("2026-12-11T12:00:00Z", now, zone))
        assertEquals("1 Dec", DeckActivity.dayBucket("2026-12-01T12:00:00Z", now, zone))
    }
}

class PersonalAgentLauncherTests {
    @Test fun actorSettingsOrderDeduplicationAndLaunchPolicy() {
        val data = bytes("settings" to mapOf("autopilot_agents" to listOf(
            mapOf("agent_npub" to TestKeys.npub, "url" to "https://browser.sample.invalid/agent"),
            mapOf("agent_npub" to TestKeys.npub, "url" to "https://duplicate.invalid"),
            mapOf("agent_npub" to "invalid", "url" to "https://invalid.invalid"),
        )))
        val rows = PersonalAgentLauncher.decode(data)
        assertEquals(1, rows.size)
        assertEquals("browser.sample.invalid", rows.first().safeURL?.host)
        val unsafe = bytes("settings" to mapOf("autopilot_agents" to listOf(mapOf("agent_npub" to TestKeys.npub, "url" to "http://insecure.invalid"))))
        assertNull(PersonalAgentLauncher.decode(unsafe).first().safeURL)
        assertTrue(runCatching { PersonalAgentLauncher.decode("{}".toByteArray()) }.isFailure)
        assertTrue(PersonalAgentLauncher.stateKey("first", "workspace") != PersonalAgentLauncher.stateKey("second", "workspace"))
        assertEquals(rows, PersonalAgentLauncher.decodeList(PersonalAgentLauncher.encodeList(rows)))
        assertEquals("/api/v4/flightdeck-pg/workspaces/${Ids.workspace}/me/autopilot-agents", PersonalAgentLauncher.path(Ids.workspace.uppercase()))
        assertNull(PersonalAgentLauncher.path("../x"))
    }
}
