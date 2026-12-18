package studio.otherstuff.ambulando.app.ui.workspaces

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import studio.otherstuff.ambulando.app.AppModel
import studio.otherstuff.ambulando.app.WorkspaceEntry
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.OutlinedButton
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import studio.otherstuff.ambulando.core.crypto.IdentityState
import studio.otherstuff.ambulando.core.wsenc.EncryptedWorkspaceGuard

/**
 * Optional workspace encryption. A new workspace can be created encrypted, an invitation code can be redeemed, and for an encrypted workspace the key
 * holder can share the key with members and agents that lack it, rotate it after someone was removed, and make a secret invitation code. Only a fresh
 * workspace can be encrypted; existing workspaces stay as they are. Content is encrypted and decrypted on this device in the background, so every
 * screen keeps reading the same local data.
 */
@Composable
fun SyncEncryptionPanel(model: AppModel) {
    val amb = Amb.colors
    val unlocked = model.identityState is IdentityState.Unlocked
    var joining by remember { mutableStateOf(false) }
    var code by remember { mutableStateOf("") }
    var rotating by remember { mutableStateOf<WorkspaceEntry?>(null) }
    val towers = model.connections.sortedBy { it.origin }
    Column(Modifier.fillMaxWidth().testTag("syncenc.panel"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HorizontalDivider(color = amb.border)
        Text("Encrypted workspaces", style = MaterialTheme.typography.titleMedium)
        Text("Choose encryption when you create a workspace. Titles, text, comments, reactions, documents and files are encrypted on this device before they are sent; NStack only keeps who and where. Existing workspaces cannot be converted.",
            style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
        for (c in towers) OutlinedButton(onClick = { model.createEncryptedWorkspace(c) }, enabled = unlocked, modifier = Modifier.fillMaxWidth().testTag("syncenc.create.${c.origin}")) {
            Text("Create encrypted workspace on ${c.origin.removePrefix("https://")}")
        }
        if (joining) {
            OutlinedTextField(code, { code = it }, label = { Text("Invitation code") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("syncenc.join.code"))
            for (c in towers) OutlinedButton(onClick = { model.joinEncryptedWorkspace(c, code.trim()); code = ""; joining = false }, enabled = unlocked && code.isNotBlank(),
                modifier = Modifier.fillMaxWidth().testTag("syncenc.join.${c.origin}")) { Text("Join on ${c.origin.removePrefix("https://")}") }
        } else OutlinedButton(onClick = { joining = true }, enabled = unlocked && towers.isNotEmpty(), modifier = Modifier.fillMaxWidth().testTag("syncenc.join")) { Text("Join with an invitation code") }
        for (entry in model.entries.filter { EncryptedWorkspaceGuard.isEncrypted(it.connection.origin, it.workspace.id) }) {
            Text("${entry.workspace.label} (encrypted)", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp).testTag("syncenc.entry.${entry.id}"))
            OutlinedButton(onClick = { model.publishSyncKeys(entry) }, enabled = unlocked, modifier = Modifier.fillMaxWidth().testTag("syncenc.publish.${entry.id}")) { Text("Share key with members and agents") }
            OutlinedButton(onClick = { model.createSyncInvite(entry) }, enabled = unlocked, modifier = Modifier.fillMaxWidth().testTag("syncenc.invite.${entry.id}")) { Text("Create secret invitation code") }
            OutlinedButton(onClick = { rotating = entry }, enabled = unlocked, modifier = Modifier.fillMaxWidth().testTag("syncenc.rotate.${entry.id}")) { Text("Rotate key after removing someone") }
        }
    }
    rotating?.let { entry ->
        AlertDialog(onDismissRequest = { rotating = null }, title = { Text("Rotate the workspace key?") },
            text = { Text("A new key is shared with everyone who is a member now. People who were removed keep what they could already read but cannot read anything written afterwards. Writing pauses until the new key is published.") },
            confirmButton = { TextButton(onClick = { rotating = null; model.rotateSyncKeys(entry) }, modifier = Modifier.testTag("syncenc.rotate.confirm")) { Text("Rotate") } },
            dismissButton = { TextButton(onClick = { rotating = null }) { Text("Cancel") } })
    }
    model.syncInviteCode?.let { invite ->
        AlertDialog(onDismissRequest = model::clearSyncInvite, title = { Text("Invitation code") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Send this code privately. Anyone who has it can join once and read this workspace; it is never sent to NStack and is not shown again.")
                SelectionContainer { Text(invite, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("syncenc.invite.code")) }
            } },
            confirmButton = { TextButton(onClick = model::clearSyncInvite) { Text("Done") } })
    }
}
