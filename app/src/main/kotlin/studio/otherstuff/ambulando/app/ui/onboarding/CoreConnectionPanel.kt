package studio.otherstuff.ambulando.app.ui.onboarding

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import studio.otherstuff.ambulando.app.ui.theme.PrimaryButton
import studio.otherstuff.ambulando.app.ui.theme.SecondaryButton
import studio.otherstuff.ambulando.core.appdata.*

/** Choosing a workspace verifies it and then opens it, or (for its owner) shows what Ambulando will set up. Rendering or
 * restoring this panel never approves anything: only the explicit Set up and open tap signs the reviewed installation.
 * It never navigates on success: the app reports each completed opening once ([OpenedNavigation]), and the hosting screen
 * leaves on that signal, so a success cannot dismiss two screens. */
@Composable
fun CoreConnectionPanel(flow: CoreConnectionFlow, close: () -> Unit) {
    val state by flow.state.collectAsState()
    val scope = rememberCoroutineScope()
    BackHandler { if (!state.busy) { if (state.selected != null) scope.launch { flow.leaveWorkspace() } else close() } }
    // Status chips load only while the list is on screen and idle; leaving it or starting any step cancels them.
    LaunchedEffect(state.listing, state.selected == null, state.busy) { if (!state.busy && state.selected == null) flow.loadStatuses() }
    CoreConnectionPanelContent(state, flow.app, close) { action, value ->
        scope.launch {
            when (action) {
                "refresh" -> flow.refresh()
                "choose" -> flow.choose(value)
                "create" -> flow.create(value)
                "retryCreate" -> flow.retryCreate()
                "setupAndOpen" -> flow.setUpAndOpen(value)
                "tryAgain" -> flow.tryAgain()
                "leave" -> flow.leaveWorkspace()
                "open" -> flow.open()
            }
        }
    }
}

/** Leaves the hosting screen exactly once for each workspace opening completed after it appeared. [opens] is the app's count of
 * completed openings, raised once per opening; an opening that happened before this screen appeared, recomposition and
 * Activity recreation never call [done]. */
@Composable
internal fun OpenedNavigation(opens: Int, done: () -> Unit) {
    // Not saveable: the count lives in the app model, which outlives Activity recreation but restarts after process death.
    var seen by remember { mutableIntStateOf(opens) }
    val latestDone by rememberUpdatedState(done)
    LaunchedEffect(opens) { if (opens != seen) { seen = opens; latestDone() } }
}

/** The chip beside a workspace: what choosing it will do. */
internal fun readinessLabel(readiness: CoreWorkspaceReadiness?): String? = when (readiness) {
    CoreWorkspaceReadiness.READY -> "Ready"
    CoreWorkspaceReadiness.NEEDS_SETUP -> "Needs setup"
    CoreWorkspaceReadiness.OWNER_MUST_SET_UP -> "Owner must set up"
    CoreWorkspaceReadiness.UPDATE_NEEDED -> "Update needed"
    null -> null
}

private fun workingText(state: CoreConnectionUiState): String {
    val name = state.selected?.name ?: "your workspace"
    return when (state.working) {
        CoreOperation.OPEN -> "Opening $name…"
        CoreOperation.APPROVE -> "Setting up Ambulando in $name…"
        CoreOperation.PREVIEW -> "Preparing the setup review for $name…"
        CoreOperation.CREATE -> "Creating your workspace…"
        CoreOperation.LIST -> "Finding your workspaces…"
        else -> "Checking $name…"
    }
}

private fun copyText(context: android.content.Context, label: String, text: String) {
    (context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager)
        ?.setPrimaryClip(android.content.ClipData.newPlainText(label, text))
}

@Composable
internal fun CoreConnectionPanelContent(state: CoreConnectionUiState, app: CoreAppPackage, close: () -> Unit, command: (String, String) -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    var creating by rememberSaveable { mutableStateOf(false) }
    val enabled = !state.busy
    var details by rememberSaveable { mutableStateOf(false) }
    var changesOpen by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val host = state.boundary.origin.removePrefix("https://").removePrefix("http://")
    val fips = runCatching { studio.otherstuff.ambulando.core.transport.TowerOrigin(state.boundary.origin).isFips }.getOrDefault(false)
    val account = "…" + state.boundary.signerNpub.takeLast(4)
    // The report stays offered after any FIPS failure until a later step succeeds.
    var fipsFailed by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(state.issue, state.busy) {
        if (state.issue != null) fipsFailed = true else if (!state.busy && state.selected != null) fipsFailed = false
    }
    val selected = state.selected
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).verticalScroll(rememberScrollState()).padding(20.dp).testTag("core.setup"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (selected != null) TextButton(enabled = enabled, onClick = { command("leave", "") }, modifier = Modifier.testTag("core.back")) { Text("Back to workspaces") }
        else TextButton(enabled = enabled, onClick = close, modifier = Modifier.testTag("core.cancel")) { Text("Cancel") }
        Text(selected?.name ?: "Choose a workspace", style = MaterialTheme.typography.headlineSmall)
        Text("$host · signed in as $account", style = MaterialTheme.typography.bodySmall)
        if (!app.runtimeEnabled) Text("An Ambulando update is needed before you can use this workspace.")
        if (state.busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(workingText(state), modifier = Modifier.testTag("core.progress"))
        }
        state.issue?.let { issue ->
            Column(Modifier.testTag("core.issue.card"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(issue, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("core.issue"))
                if (fips && state.issueKind != CoreIssueKind.INTERRUPTED) Text("Ambulando didn't switch to another route.", style = MaterialTheme.typography.bodySmall)
                when (state.issueKind) {
                    CoreIssueKind.INTERRUPTED, CoreIssueKind.SAVED_STATE -> PrimaryButton("Start again", onClick = close, modifier = Modifier.testTag("core.startAgain"))
                    CoreIssueKind.NOT_OWNER, CoreIssueKind.NOT_AVAILABLE, CoreIssueKind.CREATE_REFUSED ->
                        if (selected != null && state.issueKind != CoreIssueKind.CREATE_REFUSED) SecondaryButton("Choose another workspace", enabled = enabled, onClick = { command("leave", "") }, modifier = Modifier.testTag("core.chooseAnother"))
                        else SecondaryButton("Try again", enabled = enabled, onClick = { command("tryAgain", "") }, modifier = Modifier.testTag("core.retry"))
                    else -> PrimaryButton("Try again", enabled = enabled, onClick = { command("tryAgain", "") }, modifier = Modifier.testTag("core.retry"))
                }
            }
        }
        if (fips && (state.issue != null || fipsFailed)) studio.otherstuff.ambulando.app.fips.FipsDiagnosticsExport(state.boundary.origin)
        // The installed build is part of every failure report; the FIPS report above already shows it.
        else if (state.issue != null) Text(studio.otherstuff.ambulando.app.fips.installedBuildLabel(), style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("core.build"))
        if (selected == null) {
            if (state.pendingCreate) {
                Text("A workspace creation has an unresolved answer. Retry the saved request; no second workspace will be created.")
                PrimaryButton("Retry workspace creation", enabled = enabled, onClick = { command("retryCreate", "") })
            } else {
                state.workspaces.forEach { workspace ->
                    val chip = readinessLabel(state.readiness[workspace.workspaceId])
                    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(enabled = enabled && state.phase != AppSchemaInstallationPhase.SUBMITTED) { command("choose", workspace.workspaceId) }.testTag("core.workspace.${workspace.workspaceId}"),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(workspace.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        chip?.let { Surface(shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.surfaceVariant) { Text(it, Modifier.padding(horizontal = 8.dp, vertical = 4.dp).testTag("core.status.${workspace.workspaceId}"), style = MaterialTheme.typography.labelMedium) } }
                    }
                }
                if (state.listed && state.workspaces.isEmpty() && state.issue == null) Column(Modifier.testTag("core.empty"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("You're connected to $host, but your account ($account) isn't in any workspace yet. Ask the NStack admin to add you.")
                    SecondaryButton("Copy my account ID", onClick = { copyText(context, "Account", state.boundary.signerNpub) }, modifier = Modifier.testTag("core.copyAccount"))
                    PrimaryButton("Check again", enabled = enabled, onClick = { command("refresh", "") }, modifier = Modifier.testTag("core.refresh"))
                }
                TextButton(enabled = enabled, onClick = { creating = !creating }, modifier = Modifier.testTag("core.createToggle")) { Text(if (creating) "Hide new workspace" else "Create a new workspace") }
                if (creating) {
                    OutlinedTextField(name, { name = it }, enabled = enabled, label = { Text("New workspace name") }, modifier = Modifier.testTag("core.workspace.name"))
                    PrimaryButton("Create workspace", enabled = enabled && name.isNotBlank() && state.phase != AppSchemaInstallationPhase.SUBMITTED, onClick = { command("create", name) }, modifier = Modifier.testTag("core.create"))
                }
            }
        } else {
            val owner = selected.ownerNpub == state.boundary.signerNpub
            val review = state.review
            val chip = readinessLabel(state.readiness[selected.workspaceId])
            chip?.let { Text(it, style = MaterialTheme.typography.labelLarge, modifier = Modifier.testTag("core.status")) }
            if (state.installed) {
                Text("Ambulando is set up in this workspace.", modifier = Modifier.testTag("core.installed"))
                // The workspace opens by itself after a choice. This is the recovery, and the entry after resuming a draft.
                if (!state.busy) PrimaryButton(if (state.issue != null) "Try opening again" else "Open ${selected.name}", enabled = enabled && app.runtimeEnabled, onClick = { command("open", "") }, modifier = Modifier.testTag("core.open"))
            } else if (review != null) {
                Text("Set up Ambulando in ${selected.name}", style = MaterialTheme.typography.titleMedium)
                Text(friendlyInstallationChanges(review.changesJson), modifier = Modifier.testTag("core.changes"))
                Text(if (review.expectedVersion == 0L) "Your existing workspace data stays in place." else "Updates Ambulando's workspace data from version ${review.expectedVersion} to ${review.manifestVersion}. Your existing data stays in place.")
                Text("Ambulando will be able to: ${friendlyInstallationPermissions(review.addedVerbsJson)}")
                TextButton(onClick = { changesOpen = !changesOpen }, modifier = Modifier.testTag("core.changes.toggle")) { Text(if (changesOpen) "Hide what will change" else "What will change") }
                if (changesOpen) Text("Changes: ${review.changesJson}\nAdded operations: ${review.addedVerbsJson}", style = MaterialTheme.typography.bodySmall)
                when (state.phase) {
                    AppSchemaInstallationPhase.REVIEW, AppSchemaInstallationPhase.SUBMITTED -> {
                        if (state.phase == AppSchemaInstallationPhase.SUBMITTED && state.issue == null) Text("The approval was sent but its outcome is not confirmed yet. Try again checks what happened first.")
                        if (owner) PrimaryButton(if (state.phase == AppSchemaInstallationPhase.SUBMITTED) "Try again" else if (review.expectedVersion == 0L) "Set up and open" else "Update and open", enabled = enabled && app.runtimeEnabled,
                            onClick = { command("setupAndOpen", review.approvalSha256) }, modifier = Modifier.testTag("core.approve"))
                        if (state.phase == AppSchemaInstallationPhase.REVIEW) SecondaryButton("Not now", enabled = enabled, onClick = { command("leave", "") }, modifier = Modifier.testTag("core.notNow"))
                    }
                    AppSchemaInstallationPhase.HELD -> {
                        Text("This setup is on hold because the workspace changed. Check again to review its current state.")
                        PrimaryButton("Check again", enabled = enabled, onClick = { command("tryAgain", "") })
                    }
                    else -> Unit
                }
            } else if (state.readiness[selected.workspaceId] == CoreWorkspaceReadiness.UPDATE_NEEDED) {
                Text("${selected.name} needs a newer version of Ambulando. Update Ambulando, then choose it again.", modifier = Modifier.testTag("core.updateNeeded"))
            } else if (!owner) {
                Column(Modifier.testTag("core.ownerNeeded"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Ambulando isn't set up in ${selected.name} yet. Only its owner can do that.")
                    SecondaryButton("Copy request for owner", onClick = { copyText(context, "Setup request", "Please set up Ambulando in the workspace \"${selected.name}\" on $host. My account: ${state.boundary.signerNpub}") }, modifier = Modifier.testTag("core.copyRequest"))
                    SecondaryButton("Choose another workspace", enabled = enabled, onClick = { command("leave", "") }, modifier = Modifier.testTag("core.chooseAnother"))
                }
            } else if (!state.busy && state.issue == null) {
                PrimaryButton("Check again", enabled = enabled, onClick = { command("tryAgain", "") })
            }
        }
        TextButton(onClick = { details = !details }, modifier = Modifier.testTag("core.details")) { Text(if (details) "Hide technical details" else "Technical details") }
        if (details) {
            Text("Signed-in identity: ${state.boundary.signerNpub}\nServer identity: ${state.serviceNpub}\nApplication identity: ${app.appNpub}\nApp data version: ${(state.target ?: app).version}\nDigest: ${(state.target ?: app).sha256}")
            selected?.let { Text("Workspace identity: ${it.workspaceId}\nWorkspace owner: ${it.ownerNpub}") }
            state.review?.let { Text("Installed now: version ${it.expectedVersion}, digest ${it.expectedSha256 ?: "none"}\nApproval digest: ${it.approvalSha256}") }
            state.issueCode?.let { Text("Last error code: $it") }
        }
    }
}

/** Bounded prose summary; the complete signed change set remains available in disclosure. */
internal fun friendlyInstallationChanges(json: String): String {
    val value = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(json) }.getOrNull()
    return when(value) {
        is kotlinx.serialization.json.JsonArray -> {
            val labels = mapOf("messages" to "Chat messages", "threads" to "Conversations", "scopes" to "Projects and areas", "channels" to "Channels",
                "tasks" to "Tasks", "docs" to "Documents", "files" to "Files", "canvases" to "Canvases", "personal_pins" to "Your pins",
                "private_preferences" to "Your preferences", "resource_view_states" to "Your reading progress")
            val named = value.mapNotNull { row ->
                val table = ((row as? kotlinx.serialization.json.JsonObject)?.get("table") as? kotlinx.serialization.json.JsonPrimitive)?.content
                labels[table]
            }.distinct()
            if(value.isEmpty()) "No additional changes requested."
            else if(named.isEmpty()) "${value.size} workspace data changes requested."
            else "Workspace data: ${named.joinToString(", ")}. ${value.size} changes in total."
        }
        is kotlinx.serialization.json.JsonObject -> if(value.isEmpty()) "No additional permissions requested." else "${value.size} groups of changes requested. See technical details for the full review."
        else -> "Review the full requested changes in technical details."
    }
}

internal fun friendlyInstallationPermissions(json: String): String {
    val value=runCatching { kotlinx.serialization.json.Json.parseToJsonElement(json) as? kotlinx.serialization.json.JsonObject }.getOrNull()
        ?: return "Review the requested permissions in technical details."
    if(value.isEmpty()) return "No additional permissions requested."
    val labels=mapOf("ambulando.read" to "Read workspace content you can access", "ambulando.write" to "Create and change content where you have permission")
    val known=value.keys.mapNotNull {labels[it]}
    return if(known.isEmpty()) "Additional app permissions are requested; see technical details."
        else known.joinToString(". ")+if(value.keys.any {it !in labels}) ". Additional permissions are listed in technical details." else "."
}
