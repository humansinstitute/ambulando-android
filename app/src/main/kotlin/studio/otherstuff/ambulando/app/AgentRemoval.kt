package studio.otherstuff.ambulando.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import studio.otherstuff.ambulando.core.appdata.*
import studio.otherstuff.ambulando.core.chat.refreshDirectory
import studio.otherstuff.ambulando.core.surfaces.refreshAgents
import studio.otherstuff.ambulando.core.sync.SyncPriority
import studio.otherstuff.ambulando.core.transport.*

internal fun removableAgents(snapshot: CoreAuthoritySnapshot, signer: String): List<String> {
    require(snapshot.members.single { it.npub == signer }.role in setOf("owner", "admin"))
    return snapshot.members.filter { it.kind == "agent" && it.role !in setOf("owner", "admin") && it.npub != signer }
        .map { it.npub }
}

// Membership is an explicit online authority edit. Never infer eligibility from a launcher or cached name.
@Composable internal fun AgentRemoval(
    model: AppModel, target: String?, channels: List<String>, name: (String) -> String, close: () -> Unit
) {
    val runtime = model.active ?: return
    val boundary = runtime.boundary
    val workspace = runtime.workspace
    var snapshot by remember { mutableStateOf<CoreAuthoritySnapshot?>(null) }
    var choices by remember { mutableStateOf(emptyList<String>()) }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var confirming by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(true) }
    var result by remember { mutableStateOf<String?>(null) }
    fun perform(remove: Boolean) {
        val requested = selected
        val reviewed = snapshot
        busy = true
        model.act {
            try {
                runtime.engine.perform("agent-removal:${workspace.id}", SyncPriority.USER) {
                    withContext(Dispatchers.IO) {
                        val scope = CoreBackendBoundary(boundary.origin, boundary.signerNpub)
                        val client = TowerClient(TowerOrigin(boundary.origin), model.coreSetupTransport(), model.identity)
                        val api = CoreBackendApi(client, scope, checkNotNull(runtime.connection.towerNpub)) {
                            scope.takeIf { model.active === runtime && runtime.canSend }
                        }
                        val current = api.authority(workspace.id)
                        val eligible = removableAgents(current, boundary.signerNpub).filter { target == null || it == target }
                        if (!remove) {
                            snapshot = current
                            choices = eligible
                            if (target != null && target in eligible) selected = setOf(target)
                        } else {
                            check(current.revision == reviewed?.revision && requested.size in 1..100 && eligible.containsAll(requested))
                            api.changeAuthority(api.authorityIntent(workspace.id, current.revision,
                                requested.map { CoreAuthorityOperation.RemoveMember(it) }))
                            check(api.authority(workspace.id).members.none { it.npub in requested })
                            result = "Removed ${requested.size} from ${workspace.label}. Directory changes may take a moment."
                            runtime.sync.refreshDirectory(runtime.connection, workspace, force = true)
                            runtime.sync.refreshAgents(runtime.connection, workspace, channels, force = true)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (result == null) result = if (remove) "Removal unconfirmed. Reopen to check membership before retrying."
                    else "Could not verify workspace access. Connect as a workspace owner or administrator."
            } finally { busy = false }
        }
    }
    LaunchedEffect(Unit) { perform(false) }
    AlertDialog(onDismissRequest = { if (!busy) close() },
        title = { Text("Remove from ${workspace.label}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                when {
                    busy -> Text("Checking membership…")
                    result != null -> Text(result.orEmpty())
                    choices.isEmpty() -> Text("No removable agent membership found.")
                    else -> {
                        Text(if (confirming) "Revoke workspace access for these agents? History and device installations remain."
                            else "Select up to 100 agents.")
                        choices.filter { !confirming || it in selected }.forEach { key ->
                            Row {
                                if (!confirming) Checkbox(key in selected, { checked ->
                                    selected = if (checked) selected + key else selected - key
                                }, enabled = key in selected || selected.size < 100)
                                Text("${name(key)}\n$key")
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (!busy && result == null && selected.isNotEmpty()) TextButton(onClick = {
                if (confirming) perform(true) else confirming = true
            }) { Text(if (confirming) "Remove ${selected.size}" else "Review") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = close) { Text(if (result == null) "Cancel" else "Close") } })
}
