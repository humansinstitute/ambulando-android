package studio.otherstuff.ambulando.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import studio.otherstuff.ambulando.core.appdata.NStackSchemaKind
import studio.otherstuff.ambulando.core.appdata.NStackSchemaPrompt
import studio.otherstuff.ambulando.core.appdata.NStackSchemaReview
import studio.otherstuff.ambulando.core.appdata.NStackSchemaState
import studio.otherstuff.ambulando.core.crypto.IdentityState
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

/**
 * The load pop-up: when the workspace in front has a reviewed schema update waiting and the person who can approve it is the one
 * looking, say so once, with what it adds, keeps and permits. The check runs in the background a few seconds after the workspace
 * is in front, so opening the app never waits for it; a failed or unknown check shows nothing (the screen itself names the reason).
 * "Remind me tomorrow" and "Review" both snooze this exact pending checksum, so it never nags and a newer update prompts again.
 */
@Composable
internal fun NStackSchemaPromptHost(model: AppModel, suppressed: Boolean, openScreen: () -> Unit) {
    val boundaryId = model.activeBoundaryId ?: return
    val c = model.connection ?: return
    val w = model.workspace ?: return
    val signer = (model.identityState as? IdentityState.Unlocked)?.npub
    val scope = rememberCoroutineScope()
    var shown by remember(boundaryId, signer) { mutableStateOf<NStackSchemaReview?>(null) }
    LaunchedEffect(boundaryId, signer, w.id) {
        // Only the owner is interrogated unprompted: Tower's manager decision is not known locally, and nobody else can act on it.
        if (signer == null || w.ownerNpub != signer) return@LaunchedEffect
        delay(4_000)
        val boundary = WorkspaceBoundary.of(c, w)
        val pending = try {
            ((model.nstackSchemaView(c, w, boundary) as? NStackSchemaView.Typed)?.state as? NStackSchemaState.Known)?.pending
        } catch (e: CancellationException) { throw e } catch (e: Exception) { null } ?: return@LaunchedEffect
        if ((pending.kind == NStackSchemaKind.APPROVALS || pending.kind == NStackSchemaKind.QUICK_DATA)) return@LaunchedEffect // Settings only
        if (model.activeBoundaryId == boundaryId && model.schemaPromptDue(boundary, pending.sha256)) shown = pending
    }
    val p = shown ?: return
    if (suppressed) return
    fun snooze(ms: Long, andOpen: Boolean) {
        shown = null
        scope.launch { model.snoozeSchemaPrompt(WorkspaceBoundary.of(c, w), p.sha256, ms) }
        if (andOpen) openScreen()
    }
    AlertDialog(
        onDismissRequest = { snooze(NStackSchemaPrompt.REMIND_LATER_MS, false) },
        modifier = Modifier.testTag("nstackSchema.prompt"),
        title = { Text("A new schema is available") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val what = if (p.kind == NStackSchemaKind.STEP_DATA) "optional Routine step data" else if (p.kind == NStackSchemaKind.ROUTINES) "Routines" else if (p.kind == NStackSchemaKind.INBOX) "your private Inbox" else "your private Chief of Staff topic index"
                Text("This version of Ambulando can add ${if (p.adds.isEmpty()) "${p.addedColumns.size} fields" else "${p.adds.size} tables"} for $what to ${model.workspace?.label ?: "this workspace"}'s NStack (version ${p.baseVersion} to ${p.version}). It does nothing until you approve it.", style = MaterialTheme.typography.bodySmall)
                Text("Adds: ${(if (p.adds.isEmpty()) p.addedColumns else p.adds).joinToString(", ")}.", style = MaterialTheme.typography.bodySmall)
                Text("Keeps: existing data is unchanged.", style = MaterialTheme.typography.bodySmall)
                if (p.kind == NStackSchemaKind.ROUTINES || p.kind == NStackSchemaKind.STEP_DATA) {
                    Text("Channel permissions for Routines — ${p.channelPermissions}. Approval covers only version ${p.version} with the reviewed checksum. Later stages need separate approval. Schema approval does not authorise execution.",
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("nstackSchema.routines"))
                } else Text("Permits: you and your assigned Chief of Staff, on your private channel only; nobody else.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = { snooze(NStackSchemaPrompt.REVIEWED_MS, true) }, modifier = Modifier.testTag("nstackSchema.prompt.review")) { Text("Review in Manage Workspace") } },
        dismissButton = { TextButton(onClick = { snooze(NStackSchemaPrompt.REMIND_LATER_MS, false) }, modifier = Modifier.testTag("nstackSchema.prompt.later")) { Text("Remind me tomorrow") } },
    )
}
