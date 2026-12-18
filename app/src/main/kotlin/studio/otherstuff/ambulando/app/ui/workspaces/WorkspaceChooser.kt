package studio.otherstuff.ambulando.app.ui.workspaces

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import studio.otherstuff.ambulando.app.ui.theme.OutlinedButton
import androidx.compose.material3.Text
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import studio.otherstuff.ambulando.app.AppModel
import studio.otherstuff.ambulando.app.WorkspaceEntry
import studio.otherstuff.ambulando.app.ui.onboarding.ConnectScreen
import studio.otherstuff.ambulando.app.ui.onboarding.DescriptorSummaryModel
import studio.otherstuff.ambulando.app.ui.shell.WorkspaceTint
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.core.crypto.IdentityState
import studio.otherstuff.ambulando.core.workspaces.WorkspaceColour

/**
 * Choose which workspaces appear together and keep syncing. Checked workspaces stay in sync; unchecked ones are paused (no
 * network activity) while their saved content, drafts and unsent work stay on this device. Grouped by Tower, with each
 * workspace's colour and an entry for adding another Tower with the same unlocked identity.
 */
@Composable
fun WorkspaceChooser(model: AppModel, openOrdinary: ((WorkspaceEntry) -> Unit)? = null, done: () -> Unit) {
    val amb = Amb.colors
    var adding by remember { mutableStateOf(false) }
    if (adding) { AddTower(model) { adding = false }; return }
    val towers = (model.connections.map { it.origin } + model.entries.map { it.connection.origin }).distinct().sorted()
    // This screen replaces the shell, so it must own the window insets. Keep dismissal outside the scrolling list.
    Column(Modifier.fillMaxSize().background(amb.background).windowInsetsPadding(WindowInsets.safeDrawing).testTag("workspace.selection")) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Choose workspaces", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            TextButton(onClick = done, modifier = Modifier.testTag("workspace.selection.done")) { Text("Done") }
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp).testTag("workspace.selection.list"),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                "Checked workspaces keep syncing. Open one to view its navigation. Uncheck a workspace to pause its network activity; its saved content and drafts stay on this device.",
                style = MaterialTheme.typography.bodyMedium, color = amb.mutedForeground,
            )
            if (towers.isEmpty() && studio.otherstuff.ambulando.app.LocalEncryptedWorkspace.current?.available != true) Text("No workspaces have been listed yet.", color = amb.mutedForeground)
            studio.otherstuff.ambulando.app.LocalEncryptedWorkspace.current?.takeIf { it.available }?.let { encrypted ->
                OutlinedButton(onClick = encrypted::open, modifier = Modifier.testTag("workspace.open.encrypted")) { Text("Open encrypted workspace") }
            }
            for (tower in towers) {
                Text(tower.removePrefix("https://"), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = amb.mutedForeground,
                    modifier = Modifier.padding(top = 8.dp).testTag("workspace.tower.$tower"))
                val listed = model.entries.filter { it.connection.origin == tower }
                if (listed.isEmpty()) Text("No workspaces listed yet. Refresh the workspace lists to retry.", style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
                for (entry in listed) EntryRow(model, entry, openOrdinary, done)
            }
            OutlinedButton(onClick = { model.retryConnection() }, enabled = model.identityState is IdentityState.Unlocked && model.connections.isNotEmpty(), modifier = Modifier.fillMaxWidth().testTag("workspace.retryLists")) { Text("Refresh workspace lists") }
            HorizontalDivider(color = amb.border)
            OutlinedButton(onClick = { adding = true }, enabled = model.identityState is IdentityState.Unlocked, modifier = Modifier.fillMaxWidth().testTag("workspace.addTower")) {
                Text("Add NStack connection")
            }
            Text("A second NStack uses the same identity. Its workspaces start paused; check the ones you want.", style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
            SyncEncryptionPanel(model)
        }
    }
}

@Composable
private fun EntryRow(model: AppModel, entry: WorkspaceEntry, openOrdinary: ((WorkspaceEntry) -> Unit)?, done: () -> Unit) {
    val amb = Amb.colors
    val dark = isSystemInDarkTheme()
    val label = entry.workspace.label
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 40.dp).clickable { model.setWorkspaceEnabled(entry, !entry.enabled) }
                .semantics { contentDescription = label; stateDescription = if (entry.enabled) "Enabled" else "Paused"; selected = entry.enabled }
                .testTag("workspace.enabled.$label"),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Checkbox(entry.enabled, onCheckedChange = null)
            Box(Modifier.size(10.dp).background(WorkspaceTint.navigation(entry.colour, dark), CircleShape))
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, color = amb.foreground)
                if (entry.workspace.accessRemoved) Text("No longer available to you", style = MaterialTheme.typography.labelSmall, color = amb.destructive)
                else if (!entry.enabled) Text("Paused", style = MaterialTheme.typography.labelSmall, color = amb.mutedForeground)
            }
        }
        TextButton(
            enabled = entry.enabled && !entry.workspace.accessRemoved && model.identityState is IdentityState.Unlocked,
            onClick = { if (openOrdinary != null) openOrdinary(entry) else { model.openWorkspace(entry); done() } },
            modifier = Modifier.testTag("workspace.open.$label").semantics { contentDescription = "Open $label workspace" },
        ) { Text(if (entry.id == model.activeBoundaryId) "Open current workspace" else "Open workspace") }
        model.privateIndexMessages[entry.id]?.let { Text(it,style = MaterialTheme.typography.bodySmall,color = amb.mutedForeground) }
        if (entry.id in model.pendingIndexPublications) {
            TextButton(enabled = entry.enabled && model.identityState is IdentityState.Unlocked, onClick = { model.retryPrivateWorkspaceIndex(entry) }, modifier = Modifier.testTag("workspace.index.retry.${entry.id}")) { Text("Retry private workspace announcement") }
        }
        Row(Modifier.padding(start = 34.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            for (colour in WorkspaceColour.entries) {
                val chosen = entry.colour == colour
                Box(
                    Modifier.size(28.dp).background(WorkspaceTint.swatch(colour).copy(alpha = if (chosen) 1f else 0.35f), CircleShape)
                        .clickable { model.setWorkspaceColour(entry, colour) }
                        .semantics { contentDescription = "${colour.name.lowercase().replaceFirstChar { it.uppercase() }} colour for $label"; selected = chosen }
                        .testTag("workspace.colour.$label.${colour.name.lowercase()}"),
                )
            }
        }
    }
}

@Composable
private fun AddTower(model: AppModel, done: () -> Unit) {
    // One Cancel, owned by the Add workspace screen; it leaves to the workspace list.
    Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        studio.otherstuff.ambulando.app.ui.onboarding.DiscoveryConnectScreen(model, done, onCancel = done)
    }
}

/** Shown when no workspace is enabled (or the saved one is still opening). Empty selection is intentional, never an automatic default. */
@Composable
fun WorkspaceSelectionEmptyState(model: AppModel) {
    val amb = Amb.colors
    val listingStatus by model.sharedEngine.status.collectAsState()
    val failed = model.connections.any {
        val key = studio.otherstuff.ambulando.core.sync.WorkspaceSync.discoverKey(it.id)
        key in listingStatus.errors || key in listingStatus.connectionFailures
    }
    var choosing by remember { mutableStateOf(false) }
    if (choosing) { WorkspaceChooser(model) { choosing = false }; return }
    Column(Modifier.fillMaxSize().background(amb.background).padding(24.dp).testTag("workspace.empty"), verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally) {
        if (model.entries.isEmpty()) {
            Text(if (failed) "Could not list your workspaces" else "Finding your workspaces…", style = MaterialTheme.typography.titleMedium)
            Text(if (failed) "Your Tower connection is kept. Retry the workspace list or choose another Tower." else "Your Tower is being asked which workspaces this identity can use.", color = amb.mutedForeground, style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = { model.retryConnection() }, modifier = Modifier.testTag("workspace.empty.retry")) { Text("Retry") }
        } else {
            Text("Choose a workspace", style = MaterialTheme.typography.titleMedium)
            Text("All workspaces are paused. Enable one to return to its saved content and catch up.", color = amb.mutedForeground, style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = { choosing = true }, modifier = Modifier.testTag("workspace.empty.choose")) { Text("Choose workspaces") }
        }
        TextButton(onClick = { choosing = true }, modifier = Modifier.testTag("workspace.empty.towers")) { Text("Towers and workspaces") }
        var disconnecting by remember { mutableStateOf<studio.otherstuff.ambulando.core.store.ConnectionRecord?>(null) }
        for (c in model.connections) TextButton(onClick = { disconnecting = c }, modifier = Modifier.testTag("workspace.empty.disconnect.${c.origin}")) { Text("Disconnect ${c.origin.removePrefix("https://")}") }
        TextButton(onClick = { model.lock() }, modifier = Modifier.testTag("workspace.empty.lock")) { Text("Lock now") }
        disconnecting?.let { c ->
            androidx.compose.material3.AlertDialog(onDismissRequest = { disconnecting = null }, title = { Text("Disconnect this Tower?") },
                text = { Text("Its workspaces, drafts and unsent work are removed from the app. A recovery copy stays on this device, out of reach of the app, until you remove the identity.") },
                confirmButton = { TextButton(onClick = { disconnecting = null; model.act { model.disconnect(c) } }) { Text("Disconnect") } },
                dismissButton = { TextButton(onClick = { disconnecting = null }) { Text("Cancel") } })
        }
    }
}

/** Directly above an input: while several workspaces are enabled, similarly named channels always keep their destination. */
@Composable
fun WorkspaceComposerContext(model: AppModel, entry: WorkspaceEntry? = model.activeEntry) {
    if (model.enabledEntries.size < 2 || entry == null) return
    val amb = Amb.colors
    val dark = isSystemInDarkTheme()
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp).testTag("composer.workspace"), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(7.dp).background(WorkspaceTint.navigation(entry.colour, dark), CircleShape))
        Text("Workspace: ${entry.workspace.label}", style = MaterialTheme.typography.labelSmall, color = amb.mutedForeground, maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
    }
}
