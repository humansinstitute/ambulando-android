package studio.otherstuff.ambulando.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import studio.otherstuff.ambulando.core.appdata.*
import studio.otherstuff.ambulando.core.crypto.IdentityState
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

/** Everything the NStack Schema screen draws; [view] is null while the read is in flight. */
internal data class NStackSchemaUi(
    val view: NStackSchemaView?,
    /** Whether Approve is offered: the workspace owner or a manager. Tower still decides when it is tapped. */
    val canApprove: Boolean,
    val reviewOpen: Boolean = false,
    val busy: Boolean = false,
    val error: String? = null,
    val notice: String? = null,
)

internal interface NStackSchemaActions {
    fun retry() {}
    fun review() {}
    fun approve() {}
    fun dismissReview() {}
}

/** Plain words for every refusal; the code stays visible beside it. */
internal fun nstackSchemaMessage(code: String): String = when (code) {
    "unavailable" -> "Tower does not let you approve this update; only the workspace owner or a manager can. ($code)"
    "base_mismatch" -> "The workspace or schema no longer matches this review. Refresh to check the active version. ($code)"
    "schema_superseded" -> "A newer schema is active. Refresh to see the current version. ($code)"
    "schema_pending" -> "The reviewed version is still pending. Refresh before trying again. ($code)"
    "manifest_conflict", "approval_order_conflict" -> "This workspace's data changed while you were reviewing. Close this and review again. ($code)"
    "approved_readback_mismatch", "staged_manifest_mismatch", "approved_manifest_mismatch" -> "Tower's answer did not match the reviewed update, so it was not treated as applied. ($code)"
    else -> "Tower refused the update ($code)."
}

private fun reason(code: String) = when (code) {
    "identity_locked" -> "Unlock your identity in this workspace first."
    "not_installed" -> "This workspace has no Ambulando app data yet."
    "unsupported_base" -> "This workspace's schema is not one this app version can extend, so nothing is offered."
    "app_outdated" -> "This workspace's schema is newer than this app knows. Update the app."
    else -> "NStack could not be checked right now."
}

@Composable
internal fun NStackSchemaContent(ui: NStackSchemaUi, actions: NStackSchemaActions) {
    Column(Modifier.fillMaxWidth().testTag("nstackSchema.content"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            "Ambulando keeps its data in tables on your workspace's NStack. Updates can add tables, fields or revision history while preserving existing data. Updates are reviewed in the app and applied only when the owner or a manager approves.",
            style = MaterialTheme.typography.bodySmall,
        )
        when (val view = ui.view) {
            null -> Text("Checking this workspace's schema…", modifier = Modifier.testTag("nstackSchema.loading"))
            is NStackSchemaView.Core -> Text(
                "This workspace uses the core schema${view.version?.let { " (version $it)" } ?: ""}, which is managed when the workspace is set up. There are no reviewed updates to apply from here.",
                modifier = Modifier.testTag("nstackSchema.core"),
            )
            is NStackSchemaView.Unavailable -> Problem(view.code, "nstackSchema.unavailable")
            is NStackSchemaView.Typed -> when (val s = view.state) {
                is NStackSchemaState.Unavailable -> Problem(s.code, "nstackSchema.unavailable")
                NStackSchemaState.NotInstalled -> Problem("not_installed", "nstackSchema.notInstalled")
                is NStackSchemaState.Unsupported -> {
                    Text("Not supported by this build (${s.code}).", style = MaterialTheme.typography.titleSmall, modifier = Modifier.testTag("nstackSchema.unsupported"))
                    Text("${reason(s.code)} Installed: version ${s.installedVersion}, checksum ${s.installedSha256}.", style = MaterialTheme.typography.bodySmall)
                }
                is NStackSchemaState.Known -> Known(s, ui, actions)
            }
        }
        ui.notice?.let { Text(it, modifier = Modifier.testTag("nstackSchema.notice")) }
        TextButton(onClick = actions::retry, enabled = !ui.busy, modifier = Modifier.testTag("nstackSchema.retry")) { Text("Retry") }
    }
    (ui.view as? NStackSchemaView.Typed)?.let { (it.state as? NStackSchemaState.Known)?.pending }?.let { if (ui.canApprove && ui.reviewOpen) ReviewDialog(it, ui, actions) }
}

@Composable
private fun Problem(code: String, tag: String) {
    Text("${reason(code)} ($code)", modifier = Modifier.testTag(tag))
}

@Composable
private fun Known(s: NStackSchemaState.Known, ui: NStackSchemaUi, actions: NStackSchemaActions) {
    Text("Applied to this workspace", style = MaterialTheme.typography.titleSmall)
    Text("Installed: version ${s.installedVersion}, checksum ${s.installedSha256}", style = MaterialTheme.typography.labelSmall, modifier = Modifier.testTag("nstackSchema.installed"))
    for (e in s.entries.filter { it.status == NStackSchemaStatus.APPLIED_CURRENT || it.status == NStackSchemaStatus.APPLIED_EARLIER }.sortedByDescending { it.version }) {
        Column(Modifier.testTag("nstackSchema.applied.${e.version}")) {
            Text("Version ${e.version}: ${e.kind?.title ?: "Deck data (base)"}", style = MaterialTheme.typography.bodyMedium)
            Text(
                if (e.status == NStackSchemaStatus.APPLIED_CURRENT) "Approved. Checksum ${e.sha256}, read from NStack."
                else "Approved. Applied before version ${s.installedVersion}; checksum ${e.sha256} is this build's record (NStack keeps no version history to read).",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
    val waiting = s.entries.filter { it.status == NStackSchemaStatus.PENDING || it.status == NStackSchemaStatus.WAITING_FOR_EARLIER }
    Text("Waiting for approval", style = MaterialTheme.typography.titleSmall)
    if (waiting.isEmpty()) Text("This build has no further updates to offer. Other versions may still be pending.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("nstackSchema.none"))
    for (e in waiting) {
        Column(Modifier.testTag("nstackSchema.pending.${e.version}"), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("Version ${e.version}: ${e.kind?.title}", style = MaterialTheme.typography.bodyMedium)
            Text(if (e.addedTables.isEmpty()) "Adds ${e.addedColumns.size} fields to existing tables: ${e.addedColumns.joinToString(", ")}." else "Adds ${e.addedTables.size} tables: ${e.addedTables.joinToString(", ")}.", style = MaterialTheme.typography.bodySmall)
            if (e.status == NStackSchemaStatus.WAITING_FOR_EARLIER) Text("Approve the earlier update first.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("nstackSchema.blocked.${e.version}"))
            else if (ui.canApprove) TextButton(onClick = actions::review, modifier = Modifier.testTag("nstackSchema.review")) { Text("Review and approve version ${e.version}") }
            else Text(if (e.kind == NStackSchemaKind.QUICK_DATA || e.kind == NStackSchemaKind.APPROVALS) "Only the workspace owner can approve this update." else "The workspace owner or a manager must review and approve this update. Everything you use keeps working until then.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("nstackSchema.ownerMustReview"))
        }
    }
}

@Composable
private fun ReviewDialog(p: NStackSchemaReview, ui: NStackSchemaUi, actions: NStackSchemaActions) {
    val what = if (p.kind == NStackSchemaKind.QUICK_DATA) "Quick Data" else if (p.kind == NStackSchemaKind.APPROVALS) "agent proposal review" else if (p.kind == NStackSchemaKind.STEP_DATA) "optional Routine step data" else if (p.kind == NStackSchemaKind.ROUTINES) "Routines" else if (p.kind == NStackSchemaKind.INBOX) "private Inbox" else "private Chief of Staff topic index"
    AlertDialog(
        onDismissRequest = { if (!ui.busy) actions.dismissReview() },
        modifier = Modifier.testTag("nstackSchema.reviewDialog"),
        title = { Text("Approve version ${p.version}?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (p.kind == NStackSchemaKind.QUICK_DATA && p.version == 12L)
                    "Version 12 enables revision history without adding tables or fields. This change cannot be undone."
                else if (p.adds.isEmpty()) "Adds: ${p.addedColumns.size} fields for your $what to this workspace's Ambulando data (version ${p.baseVersion} to ${p.version}): ${p.addedColumns.joinToString(", ")}. No table is added. It cannot be removed afterwards." else "Adds: ${p.adds.size} tables for your $what to this workspace's Ambulando data (version ${p.baseVersion} to ${p.version}): ${p.adds.joinToString(", ")}. It cannot be removed afterwards.", style = MaterialTheme.typography.bodySmall)
                Text("Keeps: existing data is unchanged (${p.keeps.joinToString(", ")}).", style = MaterialTheme.typography.bodySmall)
                if (p.kind == NStackSchemaKind.QUICK_DATA || p.kind == NStackSchemaKind.APPROVALS) Text(p.channelPermissions.orEmpty())
                else if (p.kind == NStackSchemaKind.ROUTINES || p.kind == NStackSchemaKind.STEP_DATA) {
                    Text("Channel permissions for Routines — ${p.channelPermissions}. Approval covers only version ${p.version} with the reviewed checksum. Later stages need separate approval. Schema approval does not authorise execution.",
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("nstackSchema.routines"))
                } else Text("Permits, on your private channel only: you (${p.ownerPermissions.sorted().joinToString(", ")}); your assigned Chief of Staff (${p.chiefOfStaffPermissions.sorted().joinToString(", ")}); nobody else, including workspace admins and groups. Content is stored as plaintext readable by the NStack operator.", style = MaterialTheme.typography.bodySmall)
                Text("Exact content: version ${p.version}, checksum ${p.sha256}, over version ${p.baseVersion} (${p.baseSha256}).", style = MaterialTheme.typography.labelSmall, modifier = Modifier.testTag("nstackSchema.checksum"))
                ui.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("nstackSchema.error")) }
            }
        },
        confirmButton = { TextButton(onClick = actions::approve, enabled = !ui.busy, modifier = Modifier.testTag("nstackSchema.approve")) { Text(if (ui.busy) "Approving…" else "Approve version ${p.version}") } },
        dismissButton = { TextButton(onClick = actions::dismissReview, enabled = !ui.busy, modifier = Modifier.testTag("nstackSchema.cancel")) { Text("Not now") } },
    )
}

/** Manage Workspace > NStack Schema, bound to the workspace in front. */
@Composable
internal fun NStackSchemaPage(model: AppModel, session: AdministrationSession, workspace: studio.otherstuff.ambulando.core.transport.WorkspaceRecord, back: () -> Unit) {
    val boundaryId = model.activeBoundaryId
    val c = model.connection
    AdminPage("NStack Schema", session, back, "admin.nstackSchemaPage") {
        if (boundaryId == null || c == null) { Text("Open a workspace first."); return@AdminPage }
        val boundary = WorkspaceBoundary.of(c, workspace)
        val scope = rememberCoroutineScope()
        var attempt by remember(boundaryId) { mutableIntStateOf(0) }
        var view by remember(boundaryId, attempt) { mutableStateOf<NStackSchemaView?>(null) }
        var reviewOpen by remember(boundaryId) { mutableStateOf(false) }
        var busy by remember(boundaryId) { mutableStateOf(false) }
        var error by remember(boundaryId) { mutableStateOf<String?>(null) }
        var notice by remember(boundaryId) { mutableStateOf<String?>(null) }
        fun current() = session.isCurrent && model.activeBoundaryId == boundaryId && model.workspace?.id == workspace.id
        LaunchedEffect(boundaryId, attempt) {
            val r = try { model.nstackSchemaView(c, workspace, boundary) } catch (e: CancellationException) { throw e } catch (e: Exception) { NStackSchemaView.Unavailable(e::class.simpleName ?: "error") }
            if (current()) view = r
        }
        val pending = ((view as? NStackSchemaView.Typed)?.state as? NStackSchemaState.Known)?.pending
        val owner = workspace.ownerNpub != null && workspace.ownerNpub == (model.identityState as? IdentityState.Unlocked)?.npub
        val actions = object : NStackSchemaActions {
            override fun retry() { notice = null; error = null; attempt++ }
            override fun review() { error = null; reviewOpen = true }
            override fun dismissReview() { if (!busy) reviewOpen = false }
            override fun approve() {
                val p = pending ?: return
                if (busy || !current()) return
                busy = true; error = null
                scope.launch {
                    val failure = try { model.approveNStackSchema(c, workspace, boundary, p); null }
                    catch (e: CancellationException) { throw e }
                    catch (e: NStackSchemaException) { nstackSchemaMessage(e.code) }
                    catch (e: Exception) { studio.otherstuff.ambulando.core.transport.ConnectionFailure.userMessage(e) ?: "Could not approve the update." }
                    if (!current()) return@launch
                    busy = false
                    if (failure == null) { reviewOpen = false; notice = "NStack confirmed version ${p.version} as active."; attempt++ } else error = failure
                }
            }
        }
        NStackSchemaContent(NStackSchemaUi(view, canApprove = owner || (session.canAdminister && (pending?.kind != NStackSchemaKind.APPROVALS && pending?.kind != NStackSchemaKind.QUICK_DATA)), reviewOpen = reviewOpen, busy = busy, error = error, notice = notice), actions)
    }
}
