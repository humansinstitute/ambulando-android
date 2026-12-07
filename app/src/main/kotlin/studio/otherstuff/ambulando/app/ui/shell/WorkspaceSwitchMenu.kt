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

/** Focusing an enabled workspace never changes the enabled set or its sync/runtime ownership. */
@Composable
internal fun WorkspaceSwitchMenu(state: SidebarState, actions: SidebarActions, expanded: Boolean, dismiss: () -> Unit) {
    DropdownMenu(expanded = expanded, onDismissRequest = dismiss, modifier = Modifier.testTag("workspace.switch.menu")) {
        if (state.stacked.isNotEmpty()) {
            for (workspace in state.stacked) {
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(workspace.label)
                            if (state.stacked.count { it.label == workspace.label } > 1) {
                                Text(workspace.towerLabel, style = MaterialTheme.typography.bodySmall)
                            }
                            if (workspace.accessRemoved) Text("No longer available to you", style = MaterialTheme.typography.bodySmall)
                            else if (workspace.active) Text("Current workspace", style = MaterialTheme.typography.bodySmall)
                        }
                    },
                    trailingIcon = { if (workspace.active) Icon(Icons.Outlined.Check, "Current workspace") },
                    enabled = !workspace.accessRemoved && !state.identityUnavailable,
                    onClick = {
                        dismiss()
                        if (!workspace.active) actions.openIn(workspace.id, null, null)
                        actions.close()
                    },
                    modifier = Modifier.testTag("workspace.switch.${workspace.id}").semantics { selected = workspace.active },
                )
            }
        } else {
            // With one enabled workspace the existing sidebar projection omits its stacked representation.
            state.boundaryId?.let { id ->
                DropdownMenuItem(text = { Text(state.workspaceLabel) }, onClick = { dismiss(); actions.close() },
                    trailingIcon = { Icon(Icons.Outlined.Check, "Current workspace") },
                    modifier = Modifier.testTag("workspace.switch.$id").semantics { selected = true })
            }
        }
        HorizontalDivider()
        DropdownMenuItem(text = { Text("Choose workspaces…") },
            onClick = { dismiss(); actions.chooseWorkspaces() }, modifier = Modifier.testTag("workspace.switch.choose"))
        state.boundaryId?.let { id ->
            DropdownMenuItem(text = { Text("Manage workspace") },
                enabled = !state.identityUnavailable && state.stacked.none { it.id == id && it.accessRemoved },
                onClick = { dismiss(); actions.manageWorkspace(id) }, modifier = Modifier.testTag("workspace.switch.manage"))
        }
    }
}
