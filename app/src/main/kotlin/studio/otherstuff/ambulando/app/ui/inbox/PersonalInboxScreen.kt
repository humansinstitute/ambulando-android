package studio.otherstuff.ambulando.app.ui.inbox

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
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
    val cosDisplayName: String? = null,
    val availableAgents: List<PersonalInboxAgentOption> = emptyList(),
    val statusNotice: String? = null,
    val canCapture: Boolean = true,
    /** See [PersonalInboxProtocol.isRuntimeConnected]; false keeps the CoS line at "setup required". */
    val runtimeConnected: Boolean = false,
)

interface PersonalInboxActions {
    /** Saves locally, then reports on the main thread: null once the capture is durably stored, else why it was not. */
    fun capture(text: String, onLocalSave: (error: String?) -> Unit)
    fun selectOption(card: PersonalInboxCard, option: PersonalInboxOption)
    fun handoffToCosChat(card: PersonalInboxCard)
    fun archiveCapture(card: PersonalInboxCard)
    fun retryCard(card: PersonalInboxCard)
    fun openDestination(channelId: String, threadId: String?)
    fun assignChiefOfStaff(agentNpub: String?, displayName: String?, runtimeKind: String) {}
    /** Connects an Autopilot agent to this Inbox channel through the existing agent enrollment, then assigns it. */
    fun connectAutopilot(preferredAgentNpub: String?) {}
    fun refresh()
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
    var assignOpen by rememberSaveable { mutableStateOf(false) }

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
            }

            if (state.binding == null || state.binding.assignedCosNpub == null) {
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
                        "No Chief of Staff assigned yet. Captures stay safely preserved here; assign an approved workspace agent to prepare proposals.",
                        style = MaterialTheme.typography.bodySmall,
                        color = amb.mutedForeground,
                        modifier = Modifier.weight(1f),
                    )
                    run {
                        TextButton(
                            onClick = { assignOpen = true },
                            modifier = Modifier.testTag("inbox.assignCos"),
                        ) { Text("Assign", style = MaterialTheme.typography.labelSmall) }
                    }
                }
            } else {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        "Chief of Staff: ${state.cosDisplayName ?: state.binding.assignedCosDisplayName ?: "Assigned"} · " + when {
                            state.binding.runtimeKind == null -> "runtime setup required"
                            state.runtimeConnected -> "${runtimeLabel(state.binding.runtimeKind)} connected"
                            else -> "${runtimeLabel(state.binding.runtimeKind)} setup required"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = amb.mutedForeground,
                        modifier = Modifier.testTag("inbox.cosSummary"),
                    )
                    run {
                        TextButton(
                            onClick = { assignOpen = true },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.testTag("inbox.changeCos"),
                        ) { Text("Change", style = MaterialTheme.typography.labelSmall) }
                    }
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
                            Text("Your Inbox is clear", style = MaterialTheme.typography.titleSmall, color = amb.foreground, modifier = Modifier.testTag("inbox.empty"))
                            Text(
                                "Tap + to capture a thought without deciding where it belongs.",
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
                                cosName = state.cosDisplayName ?: state.binding?.assignedCosDisplayName ?: "Chief of Staff",
                                canChatHandoff = state.binding?.assignedCosNpub != null,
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
                onDismiss = { captureOpen = false },
                onCapture = { text, done ->
                    actions.capture(text) { error ->
                        if (error == null) captureOpen = false
                        done(error)
                    }
                },
            )
        }

        if (assignOpen) {
            AssignChiefOfStaffDialog(
                agents = state.availableAgents,
                currentCosNpub = state.binding?.assignedCosNpub,
                currentRuntimeKind = state.binding?.runtimeKind,
                onDismiss = { assignOpen = false },
                onConfirm = { npub, name, runtime ->
                    assignOpen = false
                    actions.assignChiefOfStaff(npub, name, runtime)
                },
                onConnectAutopilot = { npub ->
                    assignOpen = false
                    actions.connectAutopilot(npub)
                },
            )
        }
    }
}

@Composable
private fun AssignChiefOfStaffDialog(
    agents: List<PersonalInboxAgentOption>,
    currentCosNpub: String?,
    currentRuntimeKind: String?,
    onDismiss: () -> Unit,
    onConfirm: (agentNpub: String?, displayName: String?, runtimeKind: String) -> Unit,
    onConnectAutopilot: (preferredAgentNpub: String?) -> Unit,
) {
    val amb = Amb.colors
    var selectedNpub by remember { mutableStateOf(currentCosNpub ?: agents.firstOrNull()?.npub) }
    var runtimeKind by remember { mutableStateOf(currentRuntimeKind?.takeIf { it == "autopilot" || it == "cloud" }) }
    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .background(amb.card, RoundedCornerShape(Amb.radiusControl))
                .border(1.dp, amb.border, RoundedCornerShape(Amb.radiusControl))
                .padding(16.dp)
                .testTag("inbox.assignCos.dialog"),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Personal Inbox Chief of Staff", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = amb.foreground)
            Text("Choose the execution runtime (Autopilot or Cloud). Only one runtime prepares proposals at a time. Autopilot connects your agent to this Inbox through agent setup.", style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
            for (agent in agents) {
                val chosen = selectedNpub == agent.npub
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Amb.radiusControl))
                        .background(if (chosen) amb.selectedFill else amb.muted)
                        .clickable { selectedNpub = agent.npub }
                        .padding(10.dp)
                        .testTag("inbox.assignCos.agent.${agent.actorId}"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        agent.displayName,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (chosen) FontWeight.Bold else FontWeight.Normal,
                        color = if (chosen) amb.selectedForeground else amb.foreground,
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TabPill("Autopilot", runtimeKind == "autopilot", "inbox.assignCos.runtime.autopilot") { runtimeKind = "autopilot" }
                TabPill("Cloud", runtimeKind == "cloud", "inbox.assignCos.runtime.cloud") { runtimeKind = "cloud" }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                if (currentCosNpub != null) {
                    TextButton(onClick = { onConfirm(null, null, "") }) { Text("Unassign") }
                }
                TextButton(onClick = onDismiss) { Text("Cancel") }
                if (runtimeKind == "autopilot") Button(
                    onClick = { onConnectAutopilot(selectedNpub) },
                    modifier = Modifier.testTag("inbox.assignCos.connectAutopilot"),
                ) { Text("Connect via Autopilot") }
                else Button(
                    onClick = {
                        val picked = agents.firstOrNull { it.npub == selectedNpub }
                        val rt = runtimeKind
                        if (picked != null && rt != null) onConfirm(picked.npub, picked.displayName, rt)
                    },
                    enabled = selectedNpub != null && runtimeKind != null,
                    modifier = Modifier.testTag("inbox.assignCos.confirm"),
                ) { Text("Save") }
            }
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
                    card.sourceBody,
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
        Text(card.sourceBody, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = amb.foreground)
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
 * Focused Quick Capture modal: no title, topic, or destination required; keyboard opens immediately.
 */
@Composable
fun QuickCaptureModal(
    onDismiss: () -> Unit,
    onCapture: (text: String, done: (error: String?) -> Unit) -> Unit,
) {
    val amb = Amb.colors
    var text by rememberSaveable { mutableStateOf("") }
    // The modal closes only after the local save commits; until then the text stays and a second submit is refused.
    var saving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    val focusRequester = remember { FocusRequester() }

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
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                placeholder = { Text("Write down a thought, task, or idea…") },
                minLines = 3,
                maxLines = 8,
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester)
                    .testTag("inbox.capture.input"),
            )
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
                        val trimmed = text.trim()
                        if (trimmed.isNotEmpty() && !saving) {
                            saving = true; saveError = null
                            onCapture(trimmed) { error -> saving = false; saveError = error }
                        }
                    },
                    enabled = text.trim().isNotEmpty() && !saving,
                    modifier = Modifier.testTag("inbox.capture.submit"),
                ) { Text(if (saving) "Saving…" else "Capture") }
            }
        }
    }
}

private fun runtimeLabel(kind: String?) = when (kind) { "autopilot" -> "Autopilot"; "cloud" -> "Cloud"; else -> kind ?: "" }
