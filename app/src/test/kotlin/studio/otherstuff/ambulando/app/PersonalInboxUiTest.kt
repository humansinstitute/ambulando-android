package studio.otherstuff.ambulando.app

import studio.otherstuff.ambulando.core.appdata.summary

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.otherstuff.ambulando.app.ui.inbox.*
import studio.otherstuff.ambulando.app.ui.shell.*
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.context.NavigationLoadState
import studio.otherstuff.ambulando.core.context.WorkContext
import studio.otherstuff.ambulando.core.inbox.*

@RunWith(RobolectricTestRunner::class)
class PersonalInboxUiTest {
    @get:Rule val rule = createComposeRule()

    private fun sampleCard(
        id: String,
        body: String,
        capturedAt: String,
        state: PreparationDisplayState = PreparationDisplayState.READY,
        withProposal: Boolean = true,
        unsupportedOption: Boolean = false,
    ): PersonalInboxCard {
        val cap = PersonalInboxCapture(
            id = id, workspaceId = "w1", channelId = "c1", sourceMessageId = "m-$id",
            sourceThreadId = "t-$id", sourceRowVersion = 1L, capturedAt = capturedAt,
            processingGeneration = 1L, disposition = "active", activeProposalId = if (withProposal) "p-$id" else null,
            activeSelectionId = null, activeHandoffId = null, processedAt = null, rowVersion = 1L,
        )
        val proposal = if (!withProposal) null else PersonalInboxProposal(
            id = "p-$id", workspaceId = "w1", captureItemId = id, processingGeneration = 1L,
            sourceMessageId = "m-$id", sourceRowVersion = 1L, assignmentRevision = 1L,
            createdByActorId = "a-rick", preparingActorNpub = "npub1enxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxqn2pktz",
            contractVersion = 1, skillVersion = "processing-inbox.v1",
            interpretation = "Route partner brief to #strategy.",
            commentaryMessageId = null, topicsEvidenceJson = "[]", coverageGapsJson = "[]",
            contentSha256 = "a".repeat(64),
            options = listOf(
                PersonalInboxOption(
                    id = "o1-$id", proposalId = "p-$id", optionKey = "opt_1", presentationOrder = 1,
                    isRecommendation = true, isChatHandoff = false,
                    label = "Ask Rick to draft partner brief in #strategy",
                    rationale = "Matches Strategy channel",
                    actionKind = if (unsupportedOption) "unknown_action" else "send_channel_message",
                    payloadVersion = if (unsupportedOption) 99 else 1,
                    destinationScopeId = "s1", destinationChannelId = "ch-strategy", destinationThreadId = null,
                    destinationLabel = "Strategy / #strategy",
                    preparedBody = "@[Rick](mention:agent:npub1enxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxqn2pktz) Please draft Q3 partner brief.",
                    preparedMentions = listOf(PersonalInboxMention("agent", "npub1enxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxqn2pktz", "Rick")),
                    actionPayloadJson = "{}", referencedSourcesJson = "[]", preconditionsJson = "{}",
                ),
                PersonalInboxOption(
                    id = "o2-$id", proposalId = "p-$id", optionKey = "chat_cos_dm", presentationOrder = 2,
                    isRecommendation = false, isChatHandoff = true,
                    label = "Talk it through with Rick", rationale = null,
                    actionKind = "send_cos_dm_thread", payloadVersion = 1,
                    destinationScopeId = null, destinationChannelId = null, destinationThreadId = null,
                    destinationLabel = "Chief of Staff DM",
                    preparedBody = "@[Rick](mention:agent:npub1enxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxqn2pktz) Let's discuss.",
                    preparedMentions = listOf(PersonalInboxMention("agent", "npub1enxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxqn2pktz", "Rick")),
                    actionPayloadJson = "{}", referencedSourcesJson = "[]", preconditionsJson = "{}",
                ),
            ),
        )
        return PersonalInboxCard(
            capture = cap, sourceBody = body, attachmentsSummary = emptyList(),
            preparationState = state, preparationError = null, proposal = proposal,
            selection = null, handoff = null, isPendingOffline = false, coverageGaps = emptyList(),
        )
    }

    @Test fun sidebarShowsInboxBetweenHomeAndGoals() {
        var clicked: String? = null
        val state = SidebarState(
            workspaceLabel = "Pete", selectedWorkspaceId = "w1", workspaces = listOf("w1" to "Pete"),
            workspacesLoaded = true, groups = emptyList(), unread = emptySet(), collapsed = emptySet(),
            context = WorkContext(null, null), labels = emptyMap(), canCreateChannelIn = emptySet(),
            loadState = NavigationLoadState.Ready(null), identityUnavailable = false, destination = "inbox",
        )
        rule.setContent {
            AmbulandoTheme {
                SidebarContent(state, object : SidebarActions {
                    override fun destination(workspaceId: String?, name: String) { clicked = name }
                    override fun chooseHome() {}
                    override fun chooseScope(scopeId: String) {}
                    override fun chooseChannel(scopeId: String, channelId: String) {}
                    override fun toggleCollapsed(scopeId: String) {}
                    override fun newChannel(scope: studio.otherstuff.ambulando.core.context.NavScope) {}
                    override fun channelSettings(channel: studio.otherstuff.ambulando.core.context.NavChannel) {}
                    override fun manageScopes() {}
                    override fun selectWorkspace(workspaceId: String) {}
                    override fun retry() {}
                    override fun close() {}
                })
            }
        }
        rule.onNodeWithTag("sidebar.home").assertExists()
        rule.onNodeWithTag("sidebar.inbox").assertExists()
        rule.onNodeWithTag("sidebar.goals").assertExists()
        val homeTop = rule.onNodeWithTag("sidebar.home").fetchSemanticsNode().boundsInRoot.top
        val inboxTop = rule.onNodeWithTag("sidebar.inbox").fetchSemanticsNode().boundsInRoot.top
        val goalsTop = rule.onNodeWithTag("sidebar.goals").fetchSemanticsNode().boundsInRoot.top
        assertTrue("Inbox should be between Home and Goals", inboxTop >= homeTop && goalsTop >= inboxTop)
        rule.onNodeWithTag("sidebar.inbox").performClick()
        assertEquals("inbox", clicked)
    }

    @Test fun captureModalInspectDetailsImmediateTapAndChatHandoffWorkWithoutSecondConfirmation() {
        val captured = mutableListOf<String>()
        val selected = mutableListOf<Pair<String, String>>()
        val chatted = mutableListOf<String>()
        val openedDest = mutableListOf<Pair<String, String?>>()

        val binding = PersonalInboxBinding(
            "b1", "w1", "c1", "a1", "npub1hwamhwamhwamhwamhwamhwamhwamhwamhwamhwamhwamhwamhwasxw04hu",
            "s1", "a-rick", "npub1enxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxqn2pktz",
            "Rick", 1L, "autopilot", "processing-inbox.v1", 1, "active", 1L,
        )
        val processedCard = sampleCard("cap-done", "Finished capture", "2026-11-20T09:00:00Z").let {
            it.copy(
                capture = it.capture.copy(disposition = "processed", processedAt = "2026-11-20T09:05:00Z"),
                selection = PersonalInboxSelection(
                    "sel-1", "w1", "cap-done", 1L, "p-cap-done", "a".repeat(64), "o1-cap-done", "opt_1",
                    "proposal_option", "op-1", "ch-strategy", "thr-1", "msg-1",
                    "Please draft Q3 partner brief.", "[]", null, null, null, "2026-11-20T09:05:00Z",
                ),
                handoff = PersonalInboxHandoff(
                    "ho-1", "w1", "cap-done", "sel-1", "op-1", "send_channel_message", "confirmed",
                    "s1", "ch-strategy", "thr-1", "msg-1", "message", "msg-1", "Strategy / #strategy",
                    null, null, null, "2026-11-20T09:05:00Z", 1L,
                ),
            )
        }
        val state = PersonalInboxUiState(
            activeCards = listOf(
                sampleCard("cap-1", "Draft Q3 partner comparison", "2026-12-01T09:00:00Z"),
                sampleCard("cap-unsupported", "Future payload test", "2026-12-02T09:00:00Z", unsupportedOption = true),
            ),
            processedCards = listOf(processedCard),
            binding = binding,
            cos = PersonalInboxChiefOfStaff(binding.assignedCosNpub, "Rick", "autopilot", reconcile = true, fromWorkspaceAssignment = true),
        )
        val actions = object : PersonalInboxActions {
            override fun capture(text: String, onLocalSave: (String?) -> Unit) { captured += text; onLocalSave(null) }
            override fun selectOption(card: PersonalInboxCard, option: PersonalInboxOption) { selected += card.capture.id to option.optionKey }
            override fun handoffToCosChat(card: PersonalInboxCard) { chatted += card.capture.id }
            override fun archiveCapture(card: PersonalInboxCard) {}
            override fun retryCard(card: PersonalInboxCard) {}
            override fun openDestination(channelId: String, threadId: String?) { openedDest += channelId to threadId }
            override fun refresh() {}
        }

        rule.setContent { AmbulandoTheme { PersonalInboxScreen(state, actions) } }

        // Open capture modal via + button and capture thought with no classification required
        rule.onNodeWithTag("inbox.fab.capture").performClick()
        rule.onNodeWithTag("inbox.capture.modal").assertIsDisplayed()
        rule.onNodeWithTag("inbox.capture.input").performTextInput("Follow up with Perth hardware supplier")
        rule.onNodeWithTag("inbox.capture.submit").performClick()
        assertEquals(listOf("Follow up with Perth hardware supplier"), captured)

        // Inspect details expands prepared outgoing instruction & routing mentions
        rule.onNodeWithTag("inbox.active.list").performScrollToNode(hasTestTag("inbox.inspect.cap-1"))
        rule.onNodeWithTag("inbox.inspect.cap-1").performClick()
        rule.onNodeWithTag("inbox.active.list").performScrollToNode(hasTestTag("inbox.inspect.body.cap-1"))
        rule.onNodeWithTag("inbox.inspect.body.cap-1").assertIsDisplayed()

        // Tap Option 1 executes IMMEDIATELY without a second confirmation dialog
        rule.onNodeWithTag("inbox.active.list").performScrollToNode(hasTestTag("inbox.option.cap-1.opt_1"))
        rule.onNodeWithTag("inbox.option.cap-1.opt_1").performClick()
        assertEquals(listOf("cap-1" to "opt_1"), selected)

        // Chat icon triggers CoS DM handoff
        rule.onNodeWithTag("inbox.active.list").performScrollToNode(hasTestTag("inbox.chat.cap-1"))
        rule.onNodeWithTag("inbox.chat.cap-1").performClick()
        assertEquals(listOf("cap-1"), chatted)

        // Unsupported payload option is disabled and does not execute
        rule.onNodeWithTag("inbox.active.list").performScrollToNode(hasTestTag("inbox.card.cap-unsupported"))
        rule.onNodeWithTag("inbox.option.cap-unsupported.opt_1").assertIsNotEnabled()

        // Switch to Processed tab, search, and open destination link
        rule.onNodeWithTag("inbox.tab.processed").performClick()
        rule.onNodeWithTag("inbox.processed.search").performTextInput("Strategy")
        rule.onNodeWithTag("inbox.processed.open.cap-done").performClick()
        assertEquals(listOf("ch-strategy" to "thr-1"), openedDest)
    }

    @Test fun unavailableWorkspaceNamesTheRealProblemInsteadOfOfferingToConnectAnAgent() {
        val actions = object : PersonalInboxActions {
            override fun capture(text: String, onLocalSave: (String?) -> Unit) { onLocalSave(null) }
            override fun selectOption(card: PersonalInboxCard, option: PersonalInboxOption) {}
            override fun handoffToCosChat(card: PersonalInboxCard) {}
            override fun archiveCapture(card: PersonalInboxCard) {}
            override fun retryCard(card: PersonalInboxCard) {}
            override fun openDestination(channelId: String, threadId: String?) {}
            override fun refresh() {}
        }
        val cos = PersonalInboxChiefOfStaff("npub1enxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxqn2pktz", "Rick", "autopilot", reconcile = true, fromWorkspaceAssignment = true)
        val state = PersonalInboxUiState(
            cos = cos, syncAvailable = false,
            statusNotice = studio.otherstuff.ambulando.core.inbox.PersonalInboxAvailability.TypedWorkspace.notice,
        )
        rule.setContent { AmbulandoTheme { PersonalInboxScreen(state, actions) } }
        rule.onNodeWithTag("inbox.cosSummary").assertTextContains("Inbox sync unavailable on this workspace", substring = true)
        rule.onAllNodesWithTag("inbox.connectRuntime").assertCountEquals(0)
        rule.onNodeWithText("Your Inbox is clear").assertDoesNotExist()
    }

    @Test fun managerSeesTheExactReviewAndApprovalIsOneExplicitTapOnTheReviewedVersion() {
        val pkg = studio.otherstuff.ambulando.core.appdata.TypedInboxPackage.bundled()
        val summary = pkg.summary(pkg.profiles.single())
        val calls = mutableListOf<String>()
        val actions = object : PersonalInboxActions {
            override fun capture(text: String, onLocalSave: (String?) -> Unit) { onLocalSave(null) }
            override fun selectOption(card: PersonalInboxCard, option: PersonalInboxOption) {}
            override fun handoffToCosChat(card: PersonalInboxCard) {}
            override fun archiveCapture(card: PersonalInboxCard) {}
            override fun retryCard(card: PersonalInboxCard) {}
            override fun openDestination(channelId: String, threadId: String?) {}
            override fun refresh() {}
            override fun reviewInboxUpdate() { calls += "review" }
            override fun approveInboxUpdate() { calls += "approve" }
            override fun dismissInboxUpdate() { calls += "dismiss" }
        }
        val cos = PersonalInboxChiefOfStaff("npub1enxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxqn2pktz", "Rick", "autopilot", reconcile = true, fromWorkspaceAssignment = true)
        val holder = androidx.compose.runtime.mutableStateOf(PersonalInboxUiState(cos = cos, syncAvailable = false, statusNotice = "needs approval", canReviewInboxUpdate = true))
        rule.setContent { AmbulandoTheme { PersonalInboxScreen(holder.value, actions) } }
        rule.onNodeWithTag("inbox.reviewUpdate").performClick(); assertEquals(listOf("review"), calls)
        holder.value = holder.value.copy(inboxUpdateReview = InboxUpdateReviewUi(summary)); rule.waitForIdle()
        rule.onNodeWithTag("inbox.updateReview").assertIsDisplayed()
        rule.onNodeWithTag("inbox.updateChecksum").assertTextContains(summary.sha256, substring = true)
        rule.onNodeWithTag("inbox.approveUpdate").assertIsEnabled().performClick(); assertEquals(listOf("review", "approve"), calls)
        holder.value = holder.value.copy(inboxUpdateReview = InboxUpdateReviewUi(summary, busy = true)); rule.waitForIdle()
        rule.onNodeWithTag("inbox.approveUpdate").assertIsNotEnabled(); rule.onNodeWithTag("inbox.cancelUpdate").assertIsNotEnabled()
        holder.value = holder.value.copy(inboxUpdateReview = InboxUpdateReviewUi(summary, error = "Only the workspace manager can approve this update.")); rule.waitForIdle()
        rule.onNodeWithTag("inbox.updateError").assertTextContains("workspace manager", substring = true)
        rule.onNodeWithTag("inbox.cancelUpdate").performClick(); assertEquals(listOf("review", "approve", "dismiss"), calls)
    }

    @Test fun captureModalClosesOnlyAfterLocalSaveAndKeepsTextWhenSavingFails() {
        val calls = mutableListOf<String>()
        var pending: ((String?) -> Unit)? = null
        val actions = object : PersonalInboxActions {
            override fun capture(text: String, onLocalSave: (String?) -> Unit) { calls += text; pending = onLocalSave }
            override fun selectOption(card: PersonalInboxCard, option: PersonalInboxOption) {}
            override fun handoffToCosChat(card: PersonalInboxCard) {}
            override fun archiveCapture(card: PersonalInboxCard) {}
            override fun retryCard(card: PersonalInboxCard) {}
            override fun openDestination(channelId: String, threadId: String?) {}
            override fun refresh() {}
        }
        rule.setContent { AmbulandoTheme { PersonalInboxScreen(PersonalInboxUiState(), actions) } }
        rule.onNodeWithTag("inbox.fab.capture").performClick()
        rule.onNodeWithTag("inbox.capture.input").performTextInput("Call the venue")
        rule.onNodeWithTag("inbox.capture.submit").performClick()

        // Saving: still open, text kept, a second submit is refused.
        rule.onNodeWithTag("inbox.capture.modal").assertIsDisplayed()
        rule.onNodeWithTag("inbox.capture.submit").assertIsNotEnabled()
        rule.onNodeWithTag("inbox.capture.submit").performClick()
        assertEquals(listOf("Call the venue"), calls)

        // Local write failed: the thought is still there with the reason, and can be retried.
        rule.runOnIdle { pending!!("Storage is full") }
        rule.onNodeWithTag("inbox.capture.modal").assertIsDisplayed()
        rule.onNodeWithTag("inbox.capture.input").assertTextContains("Call the venue")
        rule.onNodeWithTag("inbox.capture.error").assertTextEquals("Storage is full")
        rule.onNodeWithTag("inbox.capture.submit").assertIsEnabled().performClick()
        assertEquals(listOf("Call the venue", "Call the venue"), calls)

        // Committed: only now does the modal close.
        rule.runOnIdle { pending!!(null) }
        rule.onAllNodesWithTag("inbox.capture.modal").assertCountEquals(0)
    }

    private fun cosActions(connects: MutableList<String?>, settings: MutableList<Unit> = mutableListOf()) = object : PersonalInboxActions {
        override fun capture(text: String, onLocalSave: (String?) -> Unit) = onLocalSave(null)
        override fun selectOption(card: PersonalInboxCard, option: PersonalInboxOption) {}
        override fun handoffToCosChat(card: PersonalInboxCard) {}
        override fun archiveCapture(card: PersonalInboxCard) {}
        override fun retryCard(card: PersonalInboxCard) {}
        override fun openDestination(channelId: String, threadId: String?) {}
        override fun refresh() {}
        override fun openChiefOfStaffSettings() { settings += Unit }
        override fun connectAutopilot(preferredAgentNpub: String?) { connects += preferredAgentNpub }
    }

    private val rickNpub = "npub1enxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxvenxqn2pktz"

    @Test fun assignedChiefOfStaffNeverAsksAgainAndMissingConnectionOffersConnectNotAssign() {
        val connects = mutableListOf<String?>()
        val actions = cosActions(connects)
        // Assigned in Settings, no Inbox binding yet and no runtime: a connection state, never an assignment request.
        val cos = PersonalInboxChiefOfStaff(rickNpub, "Rick", "autopilot", reconcile = true, fromWorkspaceAssignment = true)
        val state = androidx.compose.runtime.mutableStateOf(PersonalInboxUiState(binding = null, cos = cos))
        rule.setContent { AmbulandoTheme { PersonalInboxScreen(state.value, actions) } }
        rule.onAllNodesWithTag("inbox.unassignedBanner").assertCountEquals(0)
        rule.onAllNodesWithTag("inbox.assignCos").assertCountEquals(0)
        rule.onAllNodesWithTag("inbox.changeCos").assertCountEquals(0)
        rule.onNodeWithTag("inbox.cosSummary").assertTextEquals("Chief of Staff: Rick · not connected to this Inbox")
        rule.onNodeWithTag("inbox.connectRuntime").performClick()
        assertEquals(listOf<String?>(rickNpub), connects)

        rule.runOnIdle { state.value = state.value.copy(runtimeConnected = true) }
        rule.onNodeWithTag("inbox.cosSummary").assertTextEquals("Chief of Staff: Rick · Autopilot connected")
        rule.onAllNodesWithTag("inbox.connectRuntime").assertCountEquals(0)
    }

    @Test fun cachedCaptureStaysVisibleDuringRefreshAndOfflineFailure() {
        val state = androidx.compose.runtime.mutableStateOf(PersonalInboxUiState(
            activeCards = listOf(sampleCard("cached", "My saved thought", "2026-12-01T09:00:00Z")), refreshing = true,
        ))
        rule.setContent { AmbulandoTheme { PersonalInboxScreen(state.value, cosActions(mutableListOf())) } }
        rule.onNodeWithTag("inbox.card.body.cached").assertTextEquals("My saved thought")
        rule.runOnIdle { state.value = state.value.copy(refreshing = false, statusNotice = "Offline; showing saved captures.", syncAvailable = false) }
        rule.onNodeWithTag("inbox.card.body.cached").assertTextEquals("My saved thought")
        rule.onNodeWithText("Your Inbox is clear").assertDoesNotExist()
    }

    @Test fun noWorkspaceAssignmentPointsToSettingsWithoutAnAgentPicker() {
        val settings = mutableListOf<Unit>()
        val actions = cosActions(mutableListOf(), settings)
        rule.setContent { AmbulandoTheme { PersonalInboxScreen(PersonalInboxUiState(), actions) } }
        rule.onNodeWithTag("inbox.unassignedBanner").assertIsDisplayed()
        rule.onAllNodesWithTag("inbox.assignCos.dialog").assertCountEquals(0)
        rule.onNodeWithTag("inbox.openCosSettings").performClick()
        assertEquals(1, settings.size)
        rule.onAllNodesWithTag("inbox.assignCos.dialog").assertCountEquals(0)
    }

    @Test fun taggedAgentIsContextOnlyAndSavedAsCanonicalTokenNeverAsRouting() {
        val cosNpub = "npub1llwrq3rtah3rg3r2dyfyht55ek7aa0ey7z47ujju407pzfp38shqa7zcvr"
        val scout = studio.otherstuff.ambulando.core.chat.Mention(studio.otherstuff.ambulando.core.chat.MentionType.AGENT, "npub1hd37reqgfcnz3pvzj4grknd2nkzc94p9ercmunrxx22razr2rfxsw6dns5", "Scout")
        val captured = mutableListOf<String>()
        var open by androidx.compose.runtime.mutableStateOf(true)
        var enabled by androidx.compose.runtime.mutableStateOf(true)
        rule.setContent {
            AmbulandoTheme {
                if (open) QuickCaptureModal(
                    onDismiss = { open = false }, onCapture = { text, done -> captured += text; done(null) },
                    enabled = enabled, boundary = "b1", cos = PersonalInboxChiefOfStaff(cosNpub, "Rick", null, false, true),
                    lookup = { listOf(studio.otherstuff.ambulando.core.store.MentionCandidate(scout, "Agent")) },
                )
            }
        }
        rule.onNodeWithTag("inbox.capture.input").performTextInput("Ask @")
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("chat.mention.agent.${scout.id}").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("chat.mention.agent.${scout.id}").performClick()
        rule.onNodeWithTag("inbox.capture.contextOnly").assertTextEquals("Scout is tagged as context only. Rick receives this capture; no other agent is run.")
        // Another workspace came to the front: no more suggestions and no Capture.
        rule.runOnIdle { enabled = false }
        rule.onNodeWithTag("inbox.capture.submit").assertIsNotEnabled()
        rule.runOnIdle { enabled = true }
        rule.onNodeWithTag("inbox.capture.submit").performClick()
        assertEquals(listOf("Ask ${scout.token}"), captured)
        // The saved body carries the token only; routing is built later from the Chief of Staff, not from picks.
        assertEquals(listOf(cosNpub), PersonalInboxProtocol.buildCaptureMessagePayload(captured.single(), cosNpub, "Rick").second.map { it.npub })
    }

    @Test fun failedSaveKeepsTheTextAndThePickedTagAndRetriesTheSameToken() {
        val scout = studio.otherstuff.ambulando.core.chat.Mention(studio.otherstuff.ambulando.core.chat.MentionType.AGENT, "npub1hd37reqgfcnz3pvzj4grknd2nkzc94p9ercmunrxx22razr2rfxsw6dns5", "Scout")
        val captured = mutableListOf<String>()
        var pending: ((String?) -> Unit)? = null
        rule.setContent {
            AmbulandoTheme {
                QuickCaptureModal(
                    onDismiss = {}, onCapture = { text, done -> captured += text; pending = done },
                    lookup = { listOf(studio.otherstuff.ambulando.core.store.MentionCandidate(scout, "Agent")) },
                )
            }
        }
        rule.onNodeWithTag("inbox.capture.input").performTextInput("Ask @")
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("chat.mention.agent.${scout.id}").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("chat.mention.agent.${scout.id}").performClick()
        rule.onNodeWithTag("inbox.capture.submit").performClick()
        rule.runOnIdle { pending!!("Storage is full") }
        rule.onNodeWithTag("inbox.capture.error").assertTextEquals("Storage is full")
        rule.onNodeWithTag("inbox.capture.contextOnly").assertExists()
        rule.onNodeWithTag("inbox.capture.submit").assertIsEnabled().performClick()
        assertEquals(listOf("Ask ${scout.token}", "Ask ${scout.token}"), captured)
    }

    @Test fun noSuggestionsAreOfferedOnceTheBoundaryIsNoLongerThisInboxs() {
        var enabled by androidx.compose.runtime.mutableStateOf(false)
        rule.setContent {
            AmbulandoTheme {
                QuickCaptureModal(onDismiss = {}, onCapture = { _, _ -> }, enabled = enabled, lookup = { emptyList() })
            }
        }
        rule.onNodeWithTag("inbox.capture.input").assertIsNotEnabled()
        rule.onNodeWithTag("inbox.capture.submit").assertIsNotEnabled()
        rule.onAllNodesWithTag("chat.mentions").assertCountEquals(0)
    }

    @Test fun cardsShowFriendlyNamesForTaggedReferencesNotRawTokens() {
        val body = "Read @[Plan](mention:doc:doc-1) with @[Scout](mention:agent:npub1hd37reqgfcnz3pvzj4grknd2nkzc94p9ercmunrxx22razr2rfxsw6dns5)"
        val actions = object : PersonalInboxActions {
            override fun capture(text: String, onLocalSave: (String?) -> Unit) {}
            override fun selectOption(card: PersonalInboxCard, option: PersonalInboxOption) {}
            override fun handoffToCosChat(card: PersonalInboxCard) {}
            override fun archiveCapture(card: PersonalInboxCard) {}
            override fun retryCard(card: PersonalInboxCard) {}
            override fun openDestination(channelId: String, threadId: String?) {}
            override fun refresh() {}
        }
        rule.setContent { AmbulandoTheme { PersonalInboxScreen(PersonalInboxUiState(activeCards = listOf(sampleCard("cap-tag", body, "2026-11-20T08:00:00Z"))), actions) } }
        rule.onNodeWithTag("inbox.card.body.cap-tag").assertTextEquals("Read @Plan with @Scout")
    }
}
