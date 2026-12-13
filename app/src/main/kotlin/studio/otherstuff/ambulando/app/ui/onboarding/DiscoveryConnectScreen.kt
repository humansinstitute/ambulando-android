package studio.otherstuff.ambulando.app.ui.onboarding

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import studio.otherstuff.ambulando.app.ui.theme.OutlinedButton
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import studio.otherstuff.ambulando.app.AppModel
import studio.otherstuff.ambulando.app.joinEncryptedInvite

/**
 * Add a workspace. One screen: a field for a connection code or address with scan and image import beside it, any NStacks
 * found for the account in a compact list, and the rarer routes (invitation, look again) under "Other ways to connect".
 * Discovery never enables a workspace; choosing one happens after the NStack is verified.
 */
@Composable
fun DiscoveryConnectScreen(model: AppModel, done: () -> Unit = {}, onCancel: (() -> Unit)? = null) {
    var connecting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var invitation by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var otherWays by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    // The single success signal of a finished setup: leave this screen once, even though the setup panel has already gone.
    OpenedNavigation(model.coreConnectionOpenCount, done)
    model.coreConnectionFlow?.let { flow ->
        CoreConnectionPanel(flow, model::closeCoreConnection)
        return
    }
    if (invitation) { InvitedOnboardingFlow(model, null, onConnected = { invitation = false; done() }, onClose = { invitation = false }); return }
    // Unfinished setups of this account, read locally. Re-read when a setup closes or the identity changes.
    val drafts by produceState(emptyList<studio.otherstuff.ambulando.core.store.CoreConnectionDraftSummary>(), model.coreConnectionFlow, model.identityState) { value = model.coreConnectionDrafts() }
    DiscoveryOnboardingFrame(manual = false, onBack = {}) {
        ConnectScreen(
            model.identityState?.npub, model.notice,
            { origin -> runCatching {
                val d = model.descriptor(origin)
                DescriptorSummaryModel(d.tower?.availability?.status ?: "Available", d.tower?.protocols ?: emptyList(), d.services.map { it.kind }, d.advertisesFIPS)
            } },
            connectInstanceQr = { envelope, mode -> model.connectInstanceQr(envelope, mode) },
            connectWorkspaceQr = { envelope, mode -> model.connectWorkspaceQr(envelope, mode); done() },
            joinEncrypted = if (studio.otherstuff.ambulando.app.BuildConfig.TEST_FORK) { invitation, origin ->
                model.joinEncryptedInvite(invitation, origin)
                done()
            } else null,
            knownOriginForWorkspace = { wsId -> model.entries.firstOrNull { it.workspace.id == wsId }?.connection?.origin },
            onCancel = onCancel, resumeDrafts = drafts,
            foundForAccount = {
                if (model.discoveredTowers.isNotEmpty()) {
                    Text("Found for your account", style = MaterialTheme.typography.labelLarge, modifier = Modifier.testTag("discovery.found"))
                    model.discoveredTowers.forEach { tower ->
                        OutlinedButton(enabled = !connecting && !model.towerDiscoveryBusy,
                            modifier = Modifier.fillMaxWidth().testTag("discovery.tower.${tower.origin}"), onClick = {
                                connecting = true; error = null
                                scope.launch {
                                    try { model.connectDiscoveredTower(tower); if (model.coreConnectionFlow == null) done() }
                                    catch (e: CancellationException) { throw e }
                                    catch (_: Exception) { error = "This NStack could not be connected. Paste its connection code or try again." }
                                    finally { connecting = false }
                                }
                            }) { Column { Text(tower.label); Text(tower.origin, style = MaterialTheme.typography.bodySmall) } }
                    }
                }
                if (model.towerDiscoveryBusy || connecting) CircularProgressIndicator()
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            },
            otherWays = {
                TextButton(onClick = { otherWays = !otherWays }, modifier = Modifier.testTag("discovery.otherWays")) { Text(if (otherWays) "Hide other ways to connect" else "Other ways to connect") }
                if (otherWays) {
                    if (!studio.otherstuff.ambulando.app.BuildConfig.GRANDPARENT_CHAT) TextButton(enabled = !connecting, onClick = { invitation = true }, modifier = Modifier.testTag("discovery.invitation")) { Text("Start a new hosted workspace with an invitation") }
                    TextButton(enabled = !connecting && !model.towerDiscoveryBusy, onClick = model::discoverTowers, modifier = Modifier.testTag("discovery.retry")) { Text("Look for NStacks again") }
                    Text(model.towerDiscoveryMessage, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("discovery.status"))
                }
            },
        ) { origin ->
            // An unfinished setup for this address resumes pinned to its saved server identity.
            val draft = drafts.firstOrNull { it.origin == origin }
            if (draft != null) model.resumeCoreConnection(draft) else model.connect(origin)
            if (model.coreConnectionFlow == null) done()
        }
    }
}

/** Insets are consumed once for both routes; manual Back is navigation inside onboarding, never Activity exit. */
@Composable
internal fun DiscoveryOnboardingFrame(
    manual: Boolean,
    onBack: () -> Unit,
    insets: WindowInsets = WindowInsets.safeDrawing,
    content: @Composable BoxScope.() -> Unit,
) {
    BackHandler(enabled = manual, onBack = onBack)
    Column(Modifier.fillMaxSize().windowInsetsPadding(insets)) {
        if (manual) TextButton(onClick = onBack, modifier = Modifier.testTag("discovery.manual.back")) { Text("Back to discovered NStacks") }
        Box(Modifier.weight(1f).fillMaxWidth(), content = content)
    }
}
