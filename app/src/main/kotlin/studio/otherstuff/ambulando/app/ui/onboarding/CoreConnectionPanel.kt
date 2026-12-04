package studio.otherstuff.ambulando.app.ui.onboarding

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import studio.otherstuff.ambulando.core.appdata.*

/** Installation is an explicit online operation. Merely rendering or restoring this panel never approves it. */
@Composable
fun CoreConnectionPanel(flow: CoreConnectionFlow, close: () -> Unit, onOpened: () -> Unit = {}) {
    val state by flow.state.collectAsState()
    val scope = rememberCoroutineScope()
    BackHandler { if (!state.busy) close() }
    CoreConnectionPanelContent(state, flow.app, close) { action, value ->
        scope.launch {
            when (action) {
                "refresh" -> flow.refresh()
                "select" -> flow.select(value)
                "create" -> flow.create(value)
                "retryCreate" -> flow.retryCreate()
                "preview" -> flow.preview()
                "approve" -> flow.approve(value)
                "retry" -> flow.retry(value)
                "reconcile" -> flow.reconcile()
                "cancel" -> flow.cancelReview()
                "open" -> { flow.open(); if (flow.state.value.issue == null) onOpened() }
            }
        }
    }
}

@Composable
internal fun CoreConnectionPanelContent(state: CoreConnectionUiState, app: CoreAppPackage, close: () -> Unit, command: (String, String) -> Unit) {
    var name by remember { mutableStateOf("") }
    val enabled = !state.busy
    var details by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).verticalScroll(rememberScrollState()).padding(20.dp).testTag("core.setup"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Connect Ambulando", style = MaterialTheme.typography.headlineSmall)
        Text("Backend: ${state.boundary.origin}")
        Text("Signed in with your identity (…${state.boundary.signerNpub.takeLast(6)})")
        if (!app.runtimeEnabled) Text("An Ambulando update is needed before you can use this workspace. Installation review is available here, but installing does not enable this build to open it.")
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        state.issue?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("core.issue")) }
        if (state.pendingCreate) {
            Text("A workspace creation has an unresolved answer. Retry the saved request; no second workspace will be created.")
            Button(enabled = enabled, onClick = { command("retryCreate", "") }) { Text("Retry workspace creation") }
        } else {
            Button(enabled = enabled, onClick = { command("refresh", "") }) { Text("Refresh workspaces") }
            state.workspaces.forEach { workspace ->
                OutlinedButton(enabled = enabled && state.phase != AppSchemaInstallationPhase.SUBMITTED, onClick = { command("select", workspace.workspaceId) }, modifier = Modifier.testTag("core.workspace.${workspace.workspaceId}")) {
                    Text((if (state.selected?.workspaceId == workspace.workspaceId) "Selected: " else "") + workspace.name)
                }
            }
            OutlinedTextField(name, { name = it }, enabled = enabled, label = { Text("New workspace name") }, modifier = Modifier.testTag("core.workspace.name"))
            Button(enabled = enabled && name.isNotBlank() && state.phase != AppSchemaInstallationPhase.SUBMITTED, onClick = { command("create", name) }) { Text("Create workspace") }
        }
        state.selected?.let { workspace ->
            val owner = workspace.ownerNpub == state.boundary.signerNpub
            Text("Workspace: ${workspace.name}")
            Text("Application: Ambulando")
            if (state.installed) {
                Text("Ambulando is installed for this workspace.", modifier = Modifier.testTag("core.installed"))
                Button(enabled = enabled && app.runtimeEnabled, onClick = { command("open", "") }, modifier = Modifier.testTag("core.open")) { Text("Open workspace") }
            }
            val review = state.review
            if (review != null) {
                Text("Review Ambulando installation", style = MaterialTheme.typography.titleMedium)
                Text(if (review.expectedVersion == 0L) "Set up Ambulando’s workspace data and permissions." else "Update Ambulando’s workspace data from version ${review.expectedVersion} to ${review.manifestVersion}.")
                Text("Your existing workspace data stays in place. Review the requested changes before approving.")
                Text(friendlyInstallationChanges(review.changesJson), modifier = Modifier.testTag("core.changes"))
                Text("Permissions: ${friendlyInstallationPermissions(review.addedVerbsJson)}")
                when (state.phase) {
                    AppSchemaInstallationPhase.REVIEW -> {
                        Text("Only the workspace owner can approve this installation or update. Your signature authorizes the changes shown for this workspace.")
                        Button(enabled = enabled && owner, onClick = { command("approve", review.approvalSha256) }, modifier = Modifier.testTag("core.approve")) { Text("Approve installation") }
                    }
                    AppSchemaInstallationPhase.SUBMITTED -> {
                        Text("The approval was submitted; its outcome may be unknown. Check the installed state or retry the identical saved approval.")
                        Button(enabled = enabled, onClick = { command("retry", review.approvalSha256) }) { Text("Retry approval") }
                    }
                    AppSchemaInstallationPhase.HELD -> Text("The approval is held. Check the installed state, then cancel and preview a new review if the schema changed.")
                    else -> Unit
                }
                Button(enabled = enabled, onClick = { command("reconcile", "") }) { Text("Check installation status") }
                if (state.phase != AppSchemaInstallationPhase.SUBMITTED) OutlinedButton(enabled = enabled, onClick = { command("cancel", "") }) { Text("Cancel review") }
            } else if (!state.installed) {
                if(owner) Button(enabled = enabled, onClick = { command("preview", "") }, modifier = Modifier.testTag("core.preview")) { Text("Review app installation") }
                else Text("The workspace owner needs to install or update Ambulando before you can open this workspace.")
            }
        }
        TextButton(onClick = { details = !details }) { Text(if(details) "Hide technical details" else "Technical details") }
        if(details) {
            Text("Signed-in identity: ${state.boundary.signerNpub}\nBackend identity: ${state.serviceNpub}\nApplication identity: ${app.appNpub}\nApp data version: ${app.version}\nDigest: ${app.sha256}")
            state.selected?.let { Text("Workspace identity: ${it.workspaceId}\nWorkspace owner: ${it.ownerNpub}") }
            state.review?.let { Text("Approval digest: ${it.approvalSha256}\nChanges: ${it.changesJson}\nAdded operations: ${it.addedVerbsJson}") }
        }
        OutlinedButton(enabled = enabled, onClick = close) { Text("Close setup") }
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
