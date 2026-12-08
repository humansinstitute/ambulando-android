package studio.otherstuff.ambulando.app.ui.inbox

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.core.inbox.*

@Immutable
data class PersonalInboxAgentOption(
    val actorId: String,
    val npub: String,
    val displayName: String,
)

@Immutable
data class PersonalInboxUiState(
    val activeCards: List<PersonalInboxCard> = emptyList(),
    val processedCards: List<PersonalInboxCard> = emptyList(),
    val binding: PersonalInboxBinding? = null,
    /** The workspace's single Chief of Staff as derived from Settings (see [PersonalInboxChiefOfStaff.derive]). */
    val cos: PersonalInboxChiefOfStaff = PersonalInboxChiefOfStaff(null, null, null, reconcile = false, fromWorkspaceAssignment = false),
    val statusNotice: String? = null,
    /** Empty cached rows are not proof of a current empty server Inbox. */
    val refreshing: Boolean = false,
    val canCapture: Boolean = true,
    /** The workspace boundary this Inbox captured; a changed id restarts `@` suggestions so none cross workspaces. */
    val captureBoundaryId: String? = null,
    /** See [PersonalInboxProtocol.isRuntimeConnected]; false means the assigned agent is not connected to this Inbox. */
    val runtimeConnected: Boolean = false,
    /** False when the workspace cannot hold the Inbox at all (see PersonalInboxAvailability): connecting an agent cannot help. */
    val syncAvailable: Boolean = true,
    /** False for a typed workspace, which has no per-Inbox agent enrollment dialog. */
    val canConnectRuntime: Boolean = true,
    /** The workspace owner may open the exact review of the one-time Inbox update (typed workspaces whose manifest is not yet approved). */
    val canReviewInboxUpdate: Boolean = false,
    /** The open review dialog, or null. */
    val inboxUpdateReview: InboxUpdateReviewUi? = null,
)

/** Everything the manager reads before approving; all of it comes from the bundled, digest-checked manifest. */
data class InboxUpdateReviewUi(
    val summary: studio.otherstuff.ambulando.core.appdata.TypedInboxReviewSummary,
    val busy: Boolean = false,
    val error: String? = null,
)

interface PersonalInboxActions {
    /** Saves locally, then reports on the main thread: null once the capture is durably stored, else why it was not. */
    fun capture(text: String, onLocalSave: (error: String?) -> Unit)
    /** The chat's `@` picker over this Inbox's own workspace only; empty once the selected workspace is no longer this Inbox's. */
    suspend fun localMentionCandidates(query: String): List<studio.otherstuff.ambulando.core.store.MentionCandidate> = emptyList()
    suspend fun mentionCandidates(query: String): List<studio.otherstuff.ambulando.core.store.MentionCandidate> = emptyList()
    fun selectOption(card: PersonalInboxCard, option: PersonalInboxOption)
    fun handoffToCosChat(card: PersonalInboxCard)
    fun archiveCapture(card: PersonalInboxCard)
    fun retryCard(card: PersonalInboxCard)
    fun openDestination(channelId: String, threadId: String?)
    /** The Chief of Staff is assigned once per workspace in Settings; the Inbox only links there. */
    fun openChiefOfStaffSettings() {}
    /** Connects the assigned agent to this Inbox channel through the existing agent enrollment; it never assigns. */
    fun connectAutopilot(preferredAgentNpub: String?) {}
    fun refresh()
    /** Opens the exact review of the one-time Inbox update; changes nothing on the server. */
    fun reviewInboxUpdate() {}
    /** The manager's explicit approval of exactly the reviewed manifest version. */
    fun approveInboxUpdate() {}
    fun dismissInboxUpdate() {}
}

/**
 * Local-first Personal Inbox screen. Renders persisted SQLite captures/proposals immediately:
 * - Active stack strictly oldest-capture-first (FIFO), new captures join bottom, no age cutoff.
 * - Original capture and numbered next-step options dominate; agent commentary is secondary.
 * - Option 1 is the recommendation; prepared details are inspectable; tapping an option
 *   human-signs and submits immediately without a second confirmation dialog.
 * - Chat icon hands off to a new contextual thread in the viewer's canonical CoS DM.
 */
@Composable
fun PersonalInboxScreen(
    state: PersonalInboxUiState,
    actions: PersonalInboxActions,
    openCaptureInitial: Boolean = false,
    onCaptureModalConsumed: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val amb = Amb.colors
    var tab by rememberSaveable { mutableStateOf("active") }
    var search by rememberSaveable { mutableStateOf("") }
    var captureOpen by rememberSaveable { mutableStateOf(openCaptureInitial) }

    LaunchedEffect(openCaptureInitial) {
        if (openCaptureInitial) {
            captureOpen = true
            onCaptureModalConsumed()
        }
    }

    Box(modifier.fillMaxSize().background(amb.background).testTag("inbox.screen")) {
        Column(Modifier.fillMaxSize()) {
            // Header & segmented Active / Processed tabs
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "Inbox",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = amb.foreground,
                    modifier = Modifier.weight(1f),
                )
                TabPill(
                    label = "Active (${state.activeCards.size})",
                    selected = tab == "active",
                    tag = "inbox.tab.active",
                    onClick = { tab = "active" },
                )
                TabPill(
                    label = "Processed (${state.processedCards.size})",
                    selected = tab == "processed",
                    tag = "inbox.tab.processed",
                    onClick = { tab = "processed" },
                )
                IconButton(
                    onClick = actions::refresh,
                    modifier = Modifier.size(36.dp).testTag("inbox.refresh"),
                ) {
                    Icon(Icons.Outlined.Refresh, contentDescription = "Refresh Inbox", tint = amb.mutedForeground)
                }
            }

            state.statusNotice?.let { notice ->
                Text(
                    notice,
                    style = MaterialTheme.typography.bodySmall,
                    color = amb.warning,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .background(amb.warningBackground, RoundedCornerShape(Amb.radiusControl))
                        .padding(10.dp)
                        .testTag("inbox.notice"),
                )
                if (state.canReviewInboxUpdate) TextButton(
                    onClick = actions::reviewInboxUpdate,
                    modifier = Modifier.padding(horizontal = 8.dp).testTag("inbox.reviewUpdate"),
                ) { Text("Review the Inbox update", style = MaterialTheme.typography.labelMedium) }
            }
            state.inboxUpdateReview?.let { InboxUpdateReviewDialog(it, actions) }

            if (!state.cos.isAssigned) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .background(amb.muted, RoundedCornerShape(Amb.radiusControl))
                        .padding(10.dp)
                        .testTag("inbox.unassignedBanner"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "No Chief of Staff is assigned in this workspace. Captures stay safely preserved here; the assignment is made once in Settings.",
                        style = MaterialTheme.typography.bodySmall,
                        color = amb.mutedForeground,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = { actions.openChiefOfStaffSettings() },
                        modifier = Modifier.testTag("inbox.openCosSettings"),
                    ) { Text("Settings", style = MaterialTheme.typography.labelSmall) }
                }
            } else {
                // Assigned is settled by Settings. What can still be missing is the connection, never another assignment.
                val connectable = state.syncAvailable && state.canConnectRuntime && !state.runtimeConnected && state.cos.runtimeKind != "cloud"
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        "Chief of Staff: ${state.cos.displayName ?: "Assigned"} · " + when {
                            state.runtimeConnected -> "${runtimeLabel(state.cos.runtimeKind ?: "autopilot")} connected"
                            state.cos.runtimeKind == "cloud" -> "Cloud activation is operator-managed"
                            !state.syncAvailable -> "Inbox sync unavailable on this workspace"
                            else -> "not connected to this Inbox"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = amb.mutedForeground,
                        modifier = Modifier.weight(1f).testTag("inbox.cosSummary"),
                    )
                    if (connectable) TextButton(
                        onClick = { actions.connectAutopilot(state.cos.npub) },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        modifier = Modifier.testTag("inbox.connectRuntime"),
                    ) { Text("Connect", style = MaterialTheme.typography.labelSmall) }
                }
            }

            if (tab == "processed") {
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    placeholder = { Text("Search processed captures, decisions, destinations…") },
                    singleLine = true,
                    leadingIcon = { Icon(Icons.Outlined.Search, null, Modifier.size(18.dp)) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                        .testTag("inbox.processed.search"),
                )
            }

            HorizontalDivider(color = amb.border)

            if (tab == "active") {
                if (state.activeCards.isEmpty()) {
                    Box(Modifier.weight(1f).fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Outlined.Inbox, null, Modifier.size(36.dp), tint = amb.mutedForeground)
                            val emptyTitle = when {
                                state.refreshing -> "Checking your Inbox…"
                                !state.syncAvailable || state.statusNotice != null -> "Inbox could not be checked"
                                else -> "Your Inbox is clear"
                            }
                            Text(emptyTitle, style = MaterialTheme.typography.titleSmall, color = amb.foreground, modifier = Modifier.testTag("inbox.empty"))
                            Text(
                                if (!state.syncAvailable || state.statusNotice != null) "Saved captures remain on this phone. Refresh to try again."
                                else "Tap + to capture a thought without deciding where it belongs.",
                                style = MaterialTheme.typography.bodySmall,
                                color = amb.mutedForeground,
                            )
                        }
                    }
                } else {
                    LazyColumn(
                        Modifier.weight(1f).fillMaxWidth().testTag("inbox.active.list"),
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 88.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        items(state.activeCards, key = { it.capture.id }) { card ->
                            ActiveCaptureCard(
                                card = card,
                                cosName = state.cos.displayName ?: "Chief of Staff",
                                canChatHandoff = state.cos.isAssigned,
                                actions = actions,
                            )
                        }
                    }
                }
            } else {
                val query = search.trim().lowercase()
                val filtered = if (query.isEmpty()) state.processedCards else state.processedCards.filter { c ->
                    c.sourceBody.lowercase().contains(query) ||
                        (c.proposal?.interpretation?.lowercase()?.contains(query) == true) ||
                        (c.selection?.selectedOutgoingBody?.lowercase()?.contains(query) == true) ||
                        (c.handoff?.destinationLabel?.lowercase()?.contains(query) == true)
                }
                if (filtered.isEmpty()) {
                    Box(Modifier.weight(1f).fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                        Text(
                            if (query.isEmpty()) "No processed captures yet." else "No processed captures match \"$search\".",
                            style = MaterialTheme.typography.bodyMedium,
                            color = amb.mutedForeground,
                            modifier = Modifier.testTag("inbox.processed.empty"),
                        )
                    }
                } else {
                    LazyColumn(
                        Modifier.weight(1f).fillMaxWidth().testTag("inbox.processed.list"),
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 88.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(filtered, key = { it.capture.id }) { card ->
                            ProcessedCaptureCard(card = card, onOpenDestination = actions::openDestination)
                        }
                    }
                }
            }
        }

        if (state.canCapture) {
            Box(
                Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 16.dp, bottom = 16.dp)
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(amb.primaryButton, CircleShape)
                    .clickable(role = Role.Button) { captureOpen = true }
                    .semantics { contentDescription = "Capture to Inbox" }
                    .testTag("inbox.fab.capture"),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Filled.Add, contentDescription = null, tint = amb.primaryForeground, modifier = Modifier.size(28.dp))
            }
        }

        if (captureOpen) {
            QuickCaptureModal(
                enabled = state.canCapture,
                boundary = state.captureBoundaryId,
                cos = state.cos,
                localLookup = actions::localMentionCandidates,
                lookup = actions::mentionCandidates,
                onDismiss = { captureOpen = false },
                onCapture = { text, done ->
                    actions.capture(text) { error ->
                        if (error == null) captureOpen = false
                        done(error)
                    }
                },
            )
        }

    }
}

@Composable
private fun TabPill(label: String, selected: Boolean, tag: String, onClick: () -> Unit) {
    val amb = Amb.colors
    Box(
        Modifier
            .clip(RoundedCornerShape(Amb.radiusControl))
            .background(if (selected) amb.selectedFill else amb.muted)
            .clickable(role = Role.Tab, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp)
            .testTag(tag),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) amb.selectedForeground else amb.mutedForeground,
        )
    }
}

@Composable
private fun ActiveCaptureCard(
    card: PersonalInboxCard,
    cosName: String,
    canChatHandoff: Boolean,
    actions: PersonalInboxActions,
) {
    val amb = Amb.colors
    var inspectOpen by rememberSaveable(card.capture.id) { mutableStateOf(false) }
    val submitting = card.preparationState == PreparationDisplayState.SUBMITTING

    Column(
        Modifier
            .fillMaxWidth()
            .background(amb.card, RoundedCornerShape(Amb.radiusControl))
            .border(1.dp, amb.border, RoundedCornerShape(Amb.radiusControl))
            .padding(14.dp)
            .testTag("inbox.card.${card.capture.id}"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Primary: original human capture dominates + quick Chat handoff icon
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    PersonalInboxProtocol.friendlyCaptureBody(card.sourceBody),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    color = amb.foreground,
                    modifier = Modifier.testTag("inbox.card.body.${card.capture.id}"),
                )
                if (card.attachmentsSummary.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        card.attachmentsSummary.forEach { name ->
                            Text(
                                "Attachment: $name",
                                style = MaterialTheme.typography.labelSmall,
                                color = amb.secondaryForeground,
                                modifier = Modifier
                                    .background(amb.muted, RoundedCornerShape(6.dp))
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        card.capture.capturedAt.take(16).replace('T', ' '),
                        style = MaterialTheme.typography.labelSmall,
                        color = amb.mutedForeground,
                    )
                    if (card.isPendingOffline) {
                        Text(
                            "Queued offline",
                            style = MaterialTheme.typography.labelSmall,
                            color = amb.warning,
                            modifier = Modifier.testTag("inbox.card.offline.${card.capture.id}"),
                        )
                    }
                    StatusChip(card.preparationState, card.capture.id)
                }
            }
            if (canChatHandoff) {
                IconButton(
                    onClick = { if (!submitting) actions.handoffToCosChat(card) },
                    enabled = !submitting,
                    modifier = Modifier
                        .size(40.dp)
                        .semantics { contentDescription = "Discuss in $cosName DM" }
                        .testTag("inbox.chat.${card.capture.id}"),
                ) {
                    Icon(Icons.AutoMirrored.Outlined.Chat, contentDescription = null, tint = amb.primary)
                }
            }
        }

        // Primary action area: numbered next-step options when proposal is ready
        val proposal = card.proposal
        if (proposal != null) {
            val actionOptions = proposal.options.sortedBy { it.presentationOrder }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (option in actionOptions) {
                    val enabled = !submitting && option.isSupportedPayload
                    val bg = if (option.isRecommendation && enabled) amb.primaryButton else amb.muted
                    val fg = if (option.isRecommendation && enabled) amb.primaryForeground else amb.foreground
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(Amb.radiusControl))
                            .background(bg)
                            .clickable(enabled = enabled, role = Role.Button) {
                                actions.selectOption(card, option)
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                            .testTag("inbox.option.${card.capture.id}.${option.optionKey}"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            "${option.presentationOrder}.",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = fg,
                        )
                        Column(Modifier.weight(1f)) {
                            Text(
                                option.label,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (option.isRecommendation) FontWeight.SemiBold else FontWeight.Medium,
                                color = fg,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                if (!option.isSupportedPayload) {
                                    "Unsupported payload (${option.actionKind} v${option.payloadVersion})"
                                } else if (option.isRecommendation) {
                                    "Recommended · ${option.destinationLabel}"
                                } else {
                                    option.destinationLabel
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (option.isRecommendation && enabled) fg.copy(alpha = 0.85f) else amb.mutedForeground,
                            )
                        }
                    }
                }
            }

            // Secondary: concise CoS interpretation & inspectable prepared details (left-aligned to avoid bottom-end FAB overlap)
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    proposal.interpretation,
                    style = MaterialTheme.typography.bodySmall,
                    color = amb.mutedForeground,
                )
                TextButton(
                    onClick = { inspectOpen = !inspectOpen },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                    modifier = Modifier.testTag("inbox.inspect.${card.capture.id}"),
                ) {
                    Text(if (inspectOpen) "Hide details" else "Inspect details", style = MaterialTheme.typography.labelSmall)
                }
            }

            if (inspectOpen) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(amb.muted, RoundedCornerShape(Amb.radiusControl))
                        .padding(10.dp)
                        .testTag("inbox.inspect.body.${card.capture.id}"),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Prepared outgoing instructions (signed as you on tap):", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = amb.foreground)
                    for (option in actionOptions) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                "${option.presentationOrder}. ${option.destinationLabel} (${option.actionKind})",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = amb.foreground,
                            )
                            Text(option.preparedBody, style = MaterialTheme.typography.bodySmall, color = amb.secondaryForeground)
                            if (option.preparedMentions.isNotEmpty()) {
                                Text(
                                    "Routing: " + option.preparedMentions.joinToString(", ") { "${it.label} (${it.type})" },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = amb.mutedForeground,
                                )
                            }
                        }
                    }
                    if (card.coverageGaps.isNotEmpty()) {
                        Text(
                            "Context gaps: " + card.coverageGaps.joinToString("; "),
                            style = MaterialTheme.typography.labelSmall,
                            color = amb.warning,
                        )
                    }
                }
            }
        }

        // Error / recovery controls without ever losing the capture
        if (card.preparationError != null || card.preparationState in setOf(PreparationDisplayState.FAILED, PreparationDisplayState.EXPIRED)) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(amb.warningBackground, RoundedCornerShape(Amb.radiusControl))
                    .padding(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    card.preparationError ?: "Preparation stalled or failed. Your capture is safely preserved.",
                    style = MaterialTheme.typography.bodySmall,
                    color = amb.warning,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = { actions.retryCard(card) },
                    modifier = Modifier.testTag("inbox.retry.${card.capture.id}"),
                ) { Text("Retry") }
            }
        }
    }
}

@Composable
private fun StatusChip(state: PreparationDisplayState, id: String) {
    val amb = Amb.colors
    val (label, color) = when (state) {
        PreparationDisplayState.UNASSIGNED -> "Unassigned" to amb.mutedForeground
        PreparationDisplayState.AWAITING -> "Awaiting CoS" to amb.mutedForeground
        PreparationDisplayState.PREPARING -> "Preparing…" to amb.primary
        PreparationDisplayState.READY -> "Ready" to amb.primary
        PreparationDisplayState.SUBMITTING -> "Sending…" to amb.primary
        PreparationDisplayState.FAILED -> "Attention needed" to amb.destructive
        PreparationDisplayState.EXPIRED -> "Expired" to amb.warning
    }
    Text(
        label,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Medium,
        color = color,
        modifier = Modifier.testTag("inbox.status.$id"),
    )
}

@Composable
private fun ProcessedCaptureCard(
    card: PersonalInboxCard,
    onOpenDestination: (channelId: String, threadId: String?) -> Unit,
) {
    val amb = Amb.colors
    Column(
        Modifier
            .fillMaxWidth()
            .background(amb.card, RoundedCornerShape(Amb.radiusControl))
            .border(1.dp, amb.border, RoundedCornerShape(Amb.radiusControl))
            .padding(14.dp)
            .testTag("inbox.processed.${card.capture.id}"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(PersonalInboxProtocol.friendlyCaptureBody(card.sourceBody), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = amb.foreground)
        card.selection?.selectedOutgoingBody?.let { outgoing ->
            Text(
                "Sent: $outgoing",
                style = MaterialTheme.typography.bodySmall,
                color = amb.secondaryForeground,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
        val handoff = card.handoff
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                "Processed · ${handoff?.destinationLabel ?: card.selection?.selectionKind ?: "Done"}",
                style = MaterialTheme.typography.labelSmall,
                color = amb.mutedForeground,
            )
            val destChannel = handoff?.destinationChannelId
            if (destChannel != null) {
                TextButton(
                    onClick = { onOpenDestination(destChannel, handoff.destinationThreadId) },
                    modifier = Modifier.testTag("inbox.processed.open.${card.capture.id}"),
                ) {
                    Text("Open destination", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

/**
 * Focused Quick Capture modal: no title, topic, or destination required; keyboard opens immediately. `@` opens the chat's
 * picker over this workspace; picked records are saved as canonical tokens in the capture body. Picked people and agents are
 * context only: the capture is routed to the Chief of Staff alone (see [PersonalInboxProtocol.buildCaptureMessagePayload]).
 * [enabled] is false once the selected workspace is no longer this Inbox's, which also stops suggestions and Capture.
 */
@Composable
fun QuickCaptureModal(
    onDismiss: () -> Unit,
    onCapture: (text: String, done: (error: String?) -> Unit) -> Unit,
    enabled: Boolean = true,
    boundary: Any? = null,
    cos: PersonalInboxChiefOfStaff? = null,
    localLookup: (suspend (String) -> List<studio.otherstuff.ambulando.core.store.MentionCandidate>)? = null,
    lookup: suspend (String) -> List<studio.otherstuff.ambulando.core.store.MentionCandidate> = { emptyList() },
) {
    val amb = Amb.colors
    val draft = studio.otherstuff.ambulando.app.ui.work.rememberCommentDraft()
    // The modal closes only after the local save commits; until then the text stays and a second submit is refused.
    var saving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    val focusRequester = remember { FocusRequester() }
    val encoded = draft.encoded()
    val contextAgents = PersonalInboxProtocol.contextAgents(encoded.body, cos?.npub)

    Dialog(
        onDismissRequest = { if (!saving) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        LaunchedEffect(Unit) {
            runCatching { focusRequester.requestFocus() }
        }
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .background(amb.card, RoundedCornerShape(Amb.radiusControl))
                .border(1.dp, amb.border, RoundedCornerShape(Amb.radiusControl))
                .padding(16.dp)
                .testTag("inbox.capture.modal"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "Capture to Inbox",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = amb.foreground,
            )
            studio.otherstuff.ambulando.app.ui.work.MentionTextEntry(
                text = draft.text, onValue = { draft.text = it }, mentions = draft.mentions, onMentions = { draft.mentions = it },
                lookup = lookup, localLookup = localLookup, lookupBoundary = boundary,
                placeholder = "Write down a thought, task, or idea… Type @ to tag", enabled = enabled && !saving,
                minLines = 3, maxLines = 8,
                fieldModifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, amb.border, RoundedCornerShape(Amb.radiusControl))
                    .padding(12.dp)
                    .focusRequester(focusRequester)
                    .testTag("inbox.capture.input"),
            )
            contextAgents.firstOrNull()?.let { agent ->
                val names = contextAgents.joinToString(", ") { it.label }
                Text(
                    "${if (contextAgents.size == 1) agent.label else names} ${if (contextAgents.size == 1) "is" else "are"} tagged as context only. " +
                        "${cos?.displayName ?: "Your Chief of Staff"} receives this capture; no other agent is run.",
                    style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground,
                    modifier = Modifier.testTag("inbox.capture.contextOnly"),
                )
            }
            saveError?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("inbox.capture.error"))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                TextButton(
                    onClick = onDismiss,
                    enabled = !saving,
                    modifier = Modifier.testTag("inbox.capture.cancel"),
                ) { Text("Cancel") }
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = {
                        val body = draft.encoded().body.trim()
                        if (body.isNotEmpty() && enabled && !saving) {
                            saving = true; saveError = null
                            onCapture(body) { error -> saving = false; saveError = error }
                        }
                    },
                    enabled = enabled && !draft.isBlank && !saving,
                    modifier = Modifier.testTag("inbox.capture.submit"),
                ) { Text(if (saving) "Saving…" else "Capture") }
            }
        }
    }
}

private fun runtimeLabel(kind: String?) = when (kind) { "autopilot" -> "Autopilot"; "cloud" -> "Cloud"; else -> kind ?: "" }

@Composable
private fun InboxUpdateReviewDialog(review: InboxUpdateReviewUi, actions: PersonalInboxActions) {
    val summary = review.summary
    AlertDialog(
        onDismissRequest = { if (!review.busy) actions.dismissInboxUpdate() },
        modifier = Modifier.testTag("inbox.updateReview"),
        title = { Text("Approve the Inbox update?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("This adds ${summary.addedTables.size} tables for your private Inbox to this workspace's Ambulando data (version ${summary.baseVersion} to ${summary.version}). It cannot be removed afterwards. Existing data, ${summary.preservedTables.joinToString(", ")}, is unchanged.", style = MaterialTheme.typography.bodySmall)
                Text("New tables: ${summary.addedTables.joinToString(", ")}.", style = MaterialTheme.typography.bodySmall)
                Text("Who can do what, on your Inbox channel only: you read, write and manage it (${summary.ownerPermissions.sorted().joinToString(", ")}); your Chief of Staff may read it, create proposals and read who has access (${summary.chiefOfStaffPermissions.sorted().joinToString(", ")}); nobody else, including workspace admins and groups, has any access. Only you can write captures, selections and handoffs; only your Chief of Staff can write proposals.", style = MaterialTheme.typography.bodySmall)
                Text("Exact content: version ${summary.version}, checksum ${summary.sha256}", style = MaterialTheme.typography.labelSmall, modifier = Modifier.testTag("inbox.updateChecksum"))
                review.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("inbox.updateError")) }
            }
        },
        confirmButton = { TextButton(onClick = actions::approveInboxUpdate, enabled = !review.busy, modifier = Modifier.testTag("inbox.approveUpdate")) { Text(if (review.busy) "Approving…" else "Approve version ${summary.version}") } },
        dismissButton = { TextButton(onClick = actions::dismissInboxUpdate, enabled = !review.busy, modifier = Modifier.testTag("inbox.cancelUpdate")) { Text("Not now") } },
    )
}
