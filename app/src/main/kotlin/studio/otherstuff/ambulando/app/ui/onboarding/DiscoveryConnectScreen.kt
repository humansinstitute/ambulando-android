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

/** Tower choice is separate from the existing explicit multi-workspace chooser. Manual origin entry stays available. */
@Composable
fun DiscoveryConnectScreen(model: AppModel, done: () -> Unit = {}) {
    var manual by remember { mutableStateOf(false) }
    var connecting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var invitation by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    model.coreConnectionFlow?.let { flow ->
        CoreConnectionPanel(flow, model::closeCoreConnection, done)
        return
    }
    if (invitation) { InvitedOnboardingFlow(model, null, onConnected = { invitation = false; done() }, onClose = { invitation = false }); return }
    DiscoveryOnboardingFrame(manual = manual && !model.environment.isSample, onBack = { manual = false }) {
        if (manual || model.environment.isSample) {
            ConnectScreen(model.identityState?.npub, model.notice, { origin -> runCatching {
                val d = model.descriptor(origin)
                DescriptorSummaryModel(d.tower?.availability?.status ?: "Available", d.tower?.protocols ?: emptyList(), d.services.map { it.kind }, d.advertisesFIPS)
            } }, connectInstanceQr = { envelope, mode -> model.connectInstanceQr(envelope, mode) }, connectWorkspaceQr = { envelope, mode -> model.connectWorkspaceQr(envelope, mode); done() }) { origin -> model.connect(origin); if (model.coreConnectionFlow == null) done() }
        } else {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("Choose a NStack", style = MaterialTheme.typography.headlineMedium)
                Text(model.towerDiscoveryMessage, modifier = Modifier.testTag("discovery.status"))
                if (model.towerDiscoveryBusy || connecting) CircularProgressIndicator()
                model.discoveredTowers.forEach { tower ->
                    OutlinedButton(enabled = !connecting && !model.towerDiscoveryBusy,
                        modifier = Modifier.fillMaxWidth().testTag("discovery.tower.${tower.origin}"), onClick = {
                            connecting = true; error = null
                            scope.launch {
                                try { model.connectDiscoveredTower(tower); if (model.coreConnectionFlow == null) done() }
                                catch (e: CancellationException) { throw e }
                                catch (_: Exception) { error = "This NStack could not be connected. Discover again or enter its address." }
                                finally { connecting = false }
                            }
                        }) { Column { Text(tower.label); Text(tower.origin, style = MaterialTheme.typography.bodySmall) } }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                TextButton(enabled = !connecting && !model.towerDiscoveryBusy, onClick = model::discoverTowers, modifier = Modifier.testTag("discovery.retry")) { Text("Discover NStacks again") }
                TextButton(enabled = !connecting, onClick = { manual = true }, modifier = Modifier.testTag("discovery.manual")) { Text("Enter a NStack address") }
                if (!studio.otherstuff.ambulando.app.BuildConfig.GRANDPARENT_CHAT) TextButton(enabled = !connecting, onClick = { invitation = true }, modifier = Modifier.testTag("discovery.invitation")) { Text("I have an invitation to a hosted workspace") }
                Text("Discovery never enables a workspace automatically. Choose which workspaces to enable after selecting a NStack.", style = MaterialTheme.typography.bodySmall)
            }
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
