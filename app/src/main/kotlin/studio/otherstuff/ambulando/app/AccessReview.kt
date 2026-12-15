package studio.otherstuff.ambulando.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import studio.otherstuff.ambulando.core.management.*
import studio.otherstuff.ambulando.core.transport.ChannelRecord

internal typealias InspectAccess = suspend () -> AccessEvidence
internal data class AccessEvidence(
    val groups: List<AdministrationRow>?,
    val grants: Map<String, List<AdministrationRow>?>,
    val lines: List<String>,
    val membership: WorkspaceMembership,
)

internal fun GrantPath.summary(groups: List<AdministrationRow>): String {
    val role = grant.fields["access_level"] ?: "Unknown permission"
    val source = if (via.isEmpty()) "direct" else "via " + via.joinToString(" → ") { id ->
        groups.firstOrNull { it.id == id }?.title ?: "Group details unavailable"
    }
    return "$role · $source"
}

internal fun AdministrationSession.inspect(
    channels: List<ChannelRecord>, subject: AccessSubject, change: MembershipChange? = null,
    expected: List<AdministrationRow>? = null, removing: String? = null,
): InspectAccess = {
    val me = admin.membership()
    val directory = if (admin.refresh(AdministrationList.GROUPS) == ListRefresh.Fresh) admin.cached(AdministrationList.GROUPS) else null
    val groups = directory.orEmpty()
    if (change != null) {
        val parent = groups.singleOrNull { it.id == change.parent }
        check(me.canAdminister && parent != null && parent.fields["kind"] !in setOf("system", "workspace_member"))
        val present = if (subject.group) subject.id in parent.childGroupIds else parent.children.any {
            it.id == subject.id || (subject.npub != null && subject.npub == it.fields["npub"])
        }
        check(present == change.remove)
        if (subject.group) {
            check(groups.any { it.id == subject.id })
            if (!change.remove) check(GroupDirectory.attachmentState(parent.id, subject.id, groups) == null)
        }
    }
    val rows = linkedMapOf<String, List<AdministrationRow>?>()
    val lines = mutableListOf<String>()
    for (channel in channels) {
        check(isCurrent && !channel.accessRemoved && channel.workspaceId == admin.workspaceId)
        val grants = try { admin.channelGrants(channel.id) } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        rows[channel.id] = grants
        if (expected != null) {
            check(grants == expected && AdministrationAuthority.canManageChannelGrants(me, expected, groups, admin.signerNpub))
        }
        if (grants == null) continue
        val before = visiblePaths(subject, groups, grants)
        val after = visiblePaths(subject, groups, grants.filterNot { it.grantKey == removing }, change)
        if (change?.remove == true && (before - after).any { !it.grant.editableGrant })
            throw IllegalStateException("A protected grant may be affected.")
        for (path in before + after) {
            val status = when {
                path !in before -> "Possible gain · "
                path !in after -> "Path at risk · "
                change != null || removing != null -> "Retained path · "
                else -> ""
            }
            lines.add("#${channel.name} · ${channel.id.takeLast(6)} · $status${path.summary(groups)}")
        }
    }
    if (directory == null || rows.values.any { it == null }) lines.add("Some groups or channel grants could not be inspected.")
    if (lines.isEmpty()) lines.add("No matching path in inspected channels.")
    check(isCurrent)
    AccessEvidence(directory, rows, lines, me)
}

@Composable
internal fun ReviewAccess(title: String, detail: String, tag: String, inspect: InspectAccess,
                          dismiss: () -> Unit, apply: (() -> Unit)? = null) {
    var evidence by remember { mutableStateOf<AccessEvidence?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf("") }
    val latest by rememberUpdatedState(inspect)
    val commit by rememberUpdatedState(apply)
    fun checkAgain(save: Boolean) { busy = true; saving = save; attempt++ }
    LaunchedEffect(attempt) {
        try {
            val next = latest()
            ensureActive()
            if (saving && evidence == next) {
                commit?.invoke()
                return@LaunchedEffect
            }
            message = if (saving) "Access changed. Review again before confirming." else ""
            evidence = next
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            evidence = null
            message = "Unable to verify this change. Check permissions, protected groups and membership. Refresh or reopen to review current grants."
        } finally { busy = false }
    }
    AlertDialog(onDismissRequest = dismiss, title = { Text(title) }, text = {
        Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(detail)
            Text("Visible grants only. Effective rights and the full audience cannot be verified. Future group changes may affect access.")
            if (busy) Text("Checking access…") else {
                if (message.isNotEmpty()) Text(message)
                evidence?.lines?.forEach { Text(it) }
                TextButton(onClick = { checkAgain(false) }) { Text("Refresh") }
            }
        }
    }, confirmButton = {
        if (apply != null && !busy && evidence != null)
            TextButton(onClick = { checkAgain(true) }, modifier = Modifier.testTag("$tag.confirm")) { Text("Confirm change") }
    }, dismissButton = { TextButton(onClick = dismiss, modifier = Modifier.testTag("$tag.cancel")) { Text(if (apply == null) "Close" else "Cancel") } })
}

@Composable
internal fun WhereAccess(session: AdministrationSession, nav: AdminNavigation, subject: AccessSubject, title: String) {
    var open by remember(subject) { mutableStateOf(false) }
    TextButton(onClick = { open = true }) { Text("Where $title has access") }
    if (open) ReviewAccess(title, "Channels you can inspect", "paths", session.inspect(nav.channels, subject), { open = false })
}
