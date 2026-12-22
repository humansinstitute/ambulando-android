package studio.otherstuff.ambulando.app

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import studio.otherstuff.ambulando.core.crypto.*
import java.text.DateFormat
import java.util.Date

internal fun SpendingTerm.label() = when (this) {
    SpendingTerm.DAY -> "24 hours"
    SpendingTerm.WEEK -> "7 days"
    SpendingTerm.THREE_WEEKS -> "21 days"
    SpendingTerm.FOREVER -> "Forever"
}

@Composable
internal fun AgentSpendingControls(account: AccountAgents, agent: OwnedAgent) {
    if (agent.signedManagement) {
        Text("Manage spending on the host while signed controls are being verified.")
        return
    }
    val row = agent.current
    val permission = row?.spending
    val now = rememberNow()
    val state = permission?.status(now)
    val scope = rememberCoroutineScope()
    var menu by remember(permission) { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val enabled = !saving && !account.unavailable && row?.canChangeSpending(now) == true
    fun submit(action: SpendingAction, term: SpendingTerm? = null) {
        if (!enabled || row == null) return
        menu = false
        saving = true
        failed = false
        scope.launch {
            try {
                withContext(Dispatchers.IO) { account.agents.profiles.changeSpending(row, action, term) }
                account.reload()
                account.refresh()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
            finally { saving = false }
        }
    }
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        val status = when (state) {
            SpendingState.ACTIVE -> "Allowed"
            SpendingState.OFF -> "Off"
            SpendingState.EXPIRED -> "Expired"
            SpendingState.REVOKED -> "Revoked"
            SpendingState.INSUFFICIENT_CREDIT -> "Insufficient credit"
            null -> "Unavailable"
        }
        Text("Agent spending · $status", Modifier.testTag("agent.spending.status"))
        if (permission == null || row == null) {
            Text("A single updated host must report this agent’s permission.")
            return@Column
        }
        if (state == SpendingState.ACTIVE || state == SpendingState.INSUFFICIENT_CREDIT) {
            permission.expiresAt?.let { Text("Until " + DateFormat.getDateTimeInstance().format(Date(it * 1000))) }
                ?: permission.term?.let { Text(it.label()) }
        }
        if (failed) Text("Could not confirm the change. Check the latest host status.")
        if (row.spendingChange && row.state == ProfileState.FAILED) Text("Change unconfirmed. Check the host before retrying.")
        if (!enabled) {
            Text(if (row.state == ProfileState.PENDING) "Waiting for host confirmation." else "Changes require a fresh host report and no conflicting edits.")
            return@Column
        }
        Box {
            TextButton(onClick = { menu = true }) { Text("Allow spending…") }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                SpendingTerm.entries.forEach { term ->
                    DropdownMenuItem(text = { Text(term.label()) }, onClick = { submit(SpendingAction.APPROVE, term) })
                }
            }
        }
        if (state != SpendingState.OFF) {
            permission.term?.let { term ->
                TextButton(onClick = { submit(SpendingAction.RENEW) }) { Text("Renew · " + term.label()) }
            }
        }
        if (state == SpendingState.ACTIVE || state == SpendingState.INSUFFICIENT_CREDIT) {
            TextButton(onClick = { submit(SpendingAction.REVOKE) }) { Text("Revoke spending") }
        }
    }
}
