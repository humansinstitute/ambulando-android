package studio.otherstuff.ambulando.app.ui.shell

import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics

internal data class WorkspaceMenuEntry(val id: String, val label: String, val towerLabel: String,
    val active: Boolean, val accessRemoved: Boolean, val open: () -> Unit)

@Composable
internal fun WorkspaceSwitchMenu(state: SidebarState, actions: SidebarActions, expanded: Boolean, dismiss: () -> Unit) {
    val entries = if (state.stacked.isNotEmpty()) state.stacked.map { workspace ->
        WorkspaceMenuEntry(workspace.id, workspace.label, workspace.towerLabel, workspace.active, workspace.accessRemoved) {
            if (!workspace.active) actions.openIn(workspace.id, null, null)
            actions.close()
        }
    } else listOfNotNull(state.boundaryId?.let { WorkspaceMenuEntry(it, state.workspaceLabel, "", true, false, actions::close) })
    val encrypted = studio.otherstuff.ambulando.app.LocalEncryptedWorkspace.current
    val extra = encrypted?.takeIf { it.available }?.let {
        WorkspaceMenuEntry("encrypted", "Encrypted workspace", "", false, false) { actions.close(); it.open() }
    }
    WorkspaceSwitchMenu(entries + listOfNotNull(extra), expanded, dismiss, actions::chooseWorkspaces,
        unlocked = !state.identityUnavailable, manage = state.boundaryId?.let { id -> { actions.manageWorkspace(id) } },
        manageAllowed = state.stacked.none { it.active && it.accessRemoved })
}

@Composable
internal fun WorkspaceSwitchMenu(entries: List<WorkspaceMenuEntry>, expanded: Boolean, dismiss: () -> Unit,
    choose: () -> Unit, unlocked: Boolean = true, manage: (() -> Unit)? = null, manageAllowed: Boolean = true) {
    DropdownMenu(expanded = expanded, onDismissRequest = dismiss, modifier = Modifier.testTag("workspace.switch.menu")) {
        entries.forEach { entry ->
            DropdownMenuItem(text = {
                Column {
                    Text(entry.label)
                    if (entries.count { it.label == entry.label } > 1) Text(entry.towerLabel, style = MaterialTheme.typography.bodySmall)
                    if (entry.accessRemoved) Text("No longer available to you", style = MaterialTheme.typography.bodySmall)
                    else if (entry.active) Text("Current workspace", style = MaterialTheme.typography.bodySmall)
                }
            }, trailingIcon = { if (entry.active) Icon(Icons.Outlined.Check, "Current workspace") },
                enabled = unlocked && !entry.accessRemoved, onClick = { dismiss(); entry.open() },
                modifier = Modifier.testTag("workspace.switch.${entry.id}").semantics { selected = entry.active })
        }
        HorizontalDivider()
        DropdownMenuItem(text = { Text("Choose workspaces…") }, onClick = { dismiss(); choose() },
            modifier = Modifier.testTag("workspace.switch.choose"))
        if (manage != null) DropdownMenuItem(text = { Text("Manage workspace") }, enabled = unlocked && manageAllowed,
            onClick = { dismiss(); manage() }, modifier = Modifier.testTag("workspace.switch.manage"))
    }
}
