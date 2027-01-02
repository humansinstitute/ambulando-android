package studio.otherstuff.ambulando.app

import studio.otherstuff.ambulando.core.agentcontrol.reviewText
import studio.otherstuff.ambulando.core.agentcontrol.REJECTION_DISABLED
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import studio.otherstuff.ambulando.app.ui.shell.AppSection
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.AmbType
import studio.otherstuff.ambulando.app.ui.work.GroupedHeader
import studio.otherstuff.ambulando.app.ui.work.GroupedRow
import studio.otherstuff.ambulando.core.agentcontrol.AgentMembershipTarget
import studio.otherstuff.ambulando.core.agentcontrol.AgentControlBoundary
import studio.otherstuff.ambulando.core.agentcontrol.AgentControlClient
import studio.otherstuff.ambulando.core.agentcontrol.AgentControlController
import studio.otherstuff.ambulando.core.agentcontrol.AgentControlState
import studio.otherstuff.ambulando.core.agentcontrol.AgentControlUiState
import studio.otherstuff.ambulando.core.agentcontrol.AgentControlValidation
import studio.otherstuff.ambulando.core.agentcontrol.AgentDesiredState
import studio.otherstuff.ambulando.core.agentcontrol.AgentSpendingPolicy
import studio.otherstuff.ambulando.core.agentcontrol.AgentWorkspaceEnrollment
import studio.otherstuff.ambulando.core.agentcontrol.ControlPlaneView
import studio.otherstuff.ambulando.core.agentcontrol.DecryptedAgent
import studio.otherstuff.ambulando.core.agentcontrol.DecryptedDevice
import studio.otherstuff.ambulando.core.agentcontrol.DelegateEntry
import studio.otherstuff.ambulando.core.agentcontrol.DelegateScope
import studio.otherstuff.ambulando.core.agentcontrol.HostFolder
import studio.otherstuff.ambulando.core.crypto.IdentityState
import studio.otherstuff.ambulando.core.management.AdministrationCommand
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.sync.SyncPriority
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.wsenc.unlockedNip44

/** Available workspace entry for the multi-app workspace enrolment bridge. */
internal data class AgentControlWorkspaceChoice(
    val origin: String,
    val workspaceId: String,
    val label: String,
    val admitAgent: (suspend (agentNpub: String) -> String)? = null,
)

/**
 * Account-scoped encrypted Agent Control Plane host (`nstack-agent-cp-v1`).
 * Bound to `(origin, unlocked owner_npub)` — shared across workspaces on the same origin.
 */
internal class AgentControlHost(
    val controller: AgentControlController,
    val workspaceChoices: () -> List<AgentControlWorkspaceChoice>,
    private val engine: studio.otherstuff.ambulando.core.sync.SyncEngine,
) {
    private val refreshJobKey = "agent-control:${controller.boundary.storageKey}"

    suspend fun refresh(visible: Boolean = true) {
        engine.enqueue(refreshJobKey, if (visible) SyncPriority.VISIBLE else SyncPriority.BACKGROUND) {
            withContext(Dispatchers.IO) { controller.refresh() }
        }
    }

    suspend fun stop() {
        engine.cancel(refreshJobKey)
        controller.clearSensitiveMemory()
    }
}

/**
 * Account-level `nstack-agent-cp-v1` controller mounted for the active origin and unlocked direct signer.
 * Loads cached decrypted state instantaneously, refreshes via `SyncEngine`, and streams live SSE wakes while the
 * Agents section is in front.
 */
@Composable
internal fun rememberAgentControlHost(model: AppModel): AgentControlHost? {
    val c = model.connection ?: return null
    val unlocked = model.identityState as? IdentityState.Unlocked ?: return null
    if (model.environment.isSample || BuildConfig.GRANDPARENT_CHAT || BuildConfig.TEST_FORK ||
        c.signerNpub != unlocked.npub) return null

    val host = remember(model, c.origin, unlocked.npub) {
        val ownerHex = NostrKeys.publicKeyHex(unlocked.npub) ?: return@remember null
        val boundary = AgentControlBoundary(c.origin, ownerNpub = unlocked.npub, signerNpub = unlocked.npub)
        val tower = TowerClient(TowerOrigin(c.origin), model.coreSetupTransport(), model.identity)
        val client = AgentControlClient(tower, model.agentControlStreamTransport())
        val controller = AgentControlController(
            boundary = boundary,
            client = client,
            signer = model.identity,
            nip44 = { peerHex, text, decrypt -> model.identity.nip44(ownerHex, peerHex, text, decrypt) },
            cache = model.agentControlCacheStore(),
            membershipTarget = { id ->
                fun runtime() = model.entries.singleOrNull {
                    it.enabled && !it.workspace.accessRemoved && it.workspace.id == id &&
                        it.connection.origin == boundary.origin && it.connection.signerNpub == unlocked.npub
                }?.runtime
                runtime()?.let { rt ->
                    AgentMembershipTarget {
                        runtime() === rt && (model.identityState as? IdentityState.Unlocked)?.npub == unlocked.npub
                    }
                }
            },
        )
        AgentControlHost(
            controller = controller,
            workspaceChoices = {
                model.entries
                    .filter { it.enabled && !it.workspace.accessRemoved && it.connection.signerNpub == unlocked.npub }
                    .distinctBy { "${it.connection.origin}|${it.workspace.id}" }
                    .map { entry ->
                        val runtime = entry.runtime
                        AgentControlWorkspaceChoice(
                            origin = entry.connection.origin,
                            workspaceId = entry.workspace.id,
                            label = entry.workspace.label,
                            admitAgent = runtime?.let { rt ->
                                { agentNpub ->
                                    val admin = rt.administrator { true }
                                    try {
                                        admin.administer(AdministrationCommand.AddMember(agentNpub, "agent"))
                                        "Admitted $agentNpub to ${entry.workspace.label}."
                                    } finally {
                                        admin.close()
                                    }
                                }
                            },
                        )
                    }
            },
            engine = model.sharedEngine,
        )
    }

    if (host == null) return null
    LaunchedEffect(host, model.section, model.foreground) {
        withContext(Dispatchers.IO) { host.controller.loadCached() }
        if (model.foreground && model.section == AppSection.AGENTS) {
            withContext(Dispatchers.IO) { host.controller.watchStream() }
        }
    }
    // The signed desired record survives process death. A cached request can wake
    // sync, but only a newly verified snapshot can authorize membership.
    LaunchedEffect(host, model.foreground) {
        if (!model.foreground) return@LaunchedEffect
        withContext(Dispatchers.IO) { host.controller.loadCached() }
        var first = true
        while (true) {
            val ready = host.controller.state.value as? AgentControlUiState.Ready
            if ((!first || model.section != AppSection.AGENTS) && ready?.view?.agents?.any {
                    it.state == "active" && it.desiredRev == 1L && it.desiredSignerNpub == unlocked.npub &&
                        it.desired.workspaces.isNotEmpty() && (it.reported?.appliedDesiredRev ?: 0L) == 0L
                } == true) host.refresh(false)
            first = false
            kotlinx.coroutines.delay(30_000)
        }
    }
    DisposableEffect(host) {
        onDispose {
            model.act { host.stop() }
        }
    }
    return host
}

/** Pure editable form for creating or modifying an encrypted control-plane agent. */
internal data class AgentControlForm(
    val agentId: String = UUID.randomUUID().toString(),
    val deviceNpub: String = "",
    val name: String = "",
    val displayName: String = "",
    val about: String = "",
    val instructions: String = "",
    val avatarUrl: String? = null,
    val desiredState: String = "enabled",
    val providerMode: String = "byo_cli_sdk",
    val cliKind: String = "antigravity",
    val modelId: String = "",
    val workingFolder: String = "",
    val hostFolders: List<HostFolder> = emptyList(),
    val internetMode: String = "off",
    val workspaces: List<AgentWorkspaceEnrollment> = emptyList(),
    val spendingMode: String = "none",
) {
    fun removeAuthor(enrollment: AgentWorkspaceEnrollment, author: String) = copy(
        workspaces = workspaces.map {
            if (it == enrollment) it.copy(trustedAuthors = it.trustedAuthors - author) else it
        },
    )

    fun toDesiredState(): AgentDesiredState = AgentControlValidation.validateDesired(
        AgentDesiredState(
            v = 1,
            agentId = agentId,
            name = name,
            displayName = displayName.ifBlank { name },
            about = about,
            instructions = instructions,
            avatarUrl = avatarUrl,
            desiredState = desiredState,
            providerMode = providerMode,
            cliKind = cliKind,
            modelId = modelId,
            workingFolder = workingFolder,
            hostFolders = hostFolders,
            internetMode = internetMode,
            workspaces = workspaces,
            spending = AgentSpendingPolicy(spendingMode),
        ),
    )

    fun validationProblem(): String? {
        if (deviceNpub.isBlank()) return "Choose a paired device."
        return runCatching { toDesiredState(); null }.getOrElse { it.message ?: "Check agent fields." }
    }

    companion object {
        fun forNew(deviceNpub: String, device: DecryptedDevice?): AgentControlForm {
            val caps = device?.metadata?.capabilities
            return AgentControlForm(
                agentId = UUID.randomUUID().toString(),
                deviceNpub = deviceNpub,
                providerMode = caps?.providers?.firstOrNull() ?: "byo_cli_sdk",
                cliKind = caps?.clis?.firstOrNull() ?: "antigravity",
                modelId = caps?.models?.firstOrNull() ?: "",
            )
        }

        fun of(agent: DecryptedAgent): AgentControlForm = AgentControlForm(
            agentId = agent.agentId,
            deviceNpub = agent.deviceNpub,
            name = agent.desired.name,
            displayName = agent.desired.displayName,
            about = agent.desired.about,
            instructions = agent.desired.instructions,
            avatarUrl = agent.desired.avatarUrl,
            desiredState = agent.desired.desiredState,
            providerMode = agent.desired.providerMode,
            cliKind = agent.desired.cliKind,
            modelId = agent.desired.modelId,
            workingFolder = agent.desired.workingFolder,
            hostFolders = agent.desired.hostFolders,
            internetMode = agent.desired.internetMode,
            workspaces = agent.desired.workspaces,
            spendingMode = agent.desired.spending.mode,
        )
    }
}

/**
 * Renders the account-level Encrypted Agent Control Plane section inside the Agents list:
 * - Prominent one-tap Owner Approval cards when any delegate proposal is `pending_owner_approval`.
 * - Devices & Delegates management entry.
 * - Owned agents grouped by hosting device with live status and quick create/edit actions.
 */
internal fun LazyListScope.agentControlSection(
    state: AgentControlUiState,
    onInit: () -> Unit,
    onRefresh: () -> Unit,
    onManageDevicesDelegates: () -> Unit,
    onCreateAgent: (DecryptedDevice) -> Unit,
    onEditAgent: (DecryptedAgent) -> Unit,
    onApproveAgent: (DecryptedAgent) -> Unit,
    onRejectAgent: (DecryptedAgent) -> Unit,
) {
    when (state) {
        AgentControlUiState.Loading -> {
            item(key = "acp:header") { GroupedHeader("Account agents (encrypted)") }
            item(key = "acp:loading") {
                Text(
                    "Loading encrypted agent control plane…",
                    fontSize = AmbType.footnote,
                    color = Amb.colors.mutedForeground,
                    modifier = Modifier.padding(horizontal = 32.dp, vertical = 8.dp).testTag("acp.loading"),
                )
            }
        }
        is AgentControlUiState.Uninitialized -> {
            item(key = "acp:header") { GroupedHeader("Account agents (encrypted)") }
            item(key = "acp:uninit") {
                GroupedRow(first = true, last = true, tag = "acp.uninitialized") {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Encrypted Agent Control Plane", fontWeight = FontWeight.SemiBold)
                        Text(
                            "Manage your devices, agents, approvals and delegates end-to-end encrypted across workspaces.",
                            fontSize = AmbType.footnote,
                            color = Amb.colors.mutedForeground,
                        )
                        Button(onClick = onInit, modifier = Modifier.testTag("acp.init")) {
                            Text("Enable encrypted agent control")
                        }
                    }
                }
            }
        }
        is AgentControlUiState.AccessRevoked -> {
            item(key = "acp:header") { GroupedHeader("Account agents (encrypted)") }
            item(key = "acp:revoked") {
                GroupedRow(first = true, last = true, tag = "acp.revoked") {
                    Text(state.reason, color = Amb.colors.warning, fontSize = AmbType.footnote)
                }
            }
        }
        is AgentControlUiState.Unavailable -> {
            val cached = state.cached
            if (cached != null && cached.initialized) {
                renderReadyControlPlane(
                    view = cached,
                    refreshing = false,
                    streamConnected = false,
                    error = state.message,
                    onRefresh = onRefresh,
                    onManageDevicesDelegates = onManageDevicesDelegates,
                    onCreateAgent = onCreateAgent,
                    onEditAgent = onEditAgent,
                    onApproveAgent = onApproveAgent,
                    onRejectAgent = onRejectAgent,
                )
            } else {
                item(key = "acp:header") { GroupedHeader("Account agents (encrypted)") }
                item(key = "acp:unavailable") {
                    GroupedRow(first = true, last = true, tag = "acp.unavailable") {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(state.message, fontSize = AmbType.footnote, color = Amb.colors.mutedForeground)
                            TextButton(onClick = onRefresh) { Text("Retry") }
                        }
                    }
                }
            }
        }
        is AgentControlUiState.Ready -> {
            renderReadyControlPlane(
                view = state.view,
                refreshing = state.refreshing,
                streamConnected = state.streamConnected,
                error = state.lastError,
                onRefresh = onRefresh,
                onManageDevicesDelegates = onManageDevicesDelegates,
                onCreateAgent = onCreateAgent,
                onEditAgent = onEditAgent,
                onApproveAgent = onApproveAgent,
                onRejectAgent = onRejectAgent,
            )
        }
    }
}

private fun LazyListScope.renderReadyControlPlane(
    view: ControlPlaneView,
    refreshing: Boolean,
    streamConnected: Boolean,
    error: String?,
    onRefresh: () -> Unit,
    onManageDevicesDelegates: () -> Unit,
    onCreateAgent: (DecryptedDevice) -> Unit,
    onEditAgent: (DecryptedAgent) -> Unit,
    onApproveAgent: (DecryptedAgent) -> Unit,
    onRejectAgent: (DecryptedAgent) -> Unit,
) {
    val deviceMap = view.devices.associateBy { it.deviceNpub }
    val pending = view.pendingApprovals

    // 1. Prominent Pending Owner Approvals banner/cards
    if (pending.isNotEmpty()) {
        item(key = "acp:h:pending") { GroupedHeader("Pending owner approvals (${pending.size})") }
        pending.forEachIndexed { idx, agent ->
            item(key = "acp:pending:${agent.agentId}") {
                val deviceName = deviceMap[agent.deviceNpub]?.metadata?.name ?: agent.deviceNpub.take(14)
                GroupedRow(first = idx == 0, last = idx == pending.lastIndex, tag = "acp.pending.card") {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "${agent.desired.name} · $deviceName",
                            fontWeight = FontWeight.SemiBold,
                            color = Amb.colors.foreground,
                        )
                        Text(
                            "Proposed by ${agent.desiredSignerNpub} · rev ${agent.desiredRev}" +
                                (agent.reported?.pendingReason?.let { " · $it" } ?: ""),
                            fontSize = AmbType.footnote,
                            color = Amb.colors.warning,
                        )
                        Text("Device ${agent.deviceNpub}\nAgent ${agent.resolvedAgentNpub ?: "Unassigned"}\nProposal ${agent.desiredSigId}")
                        agent.originSigId?.let { Text("Original proposal $it\nResealed by ${agent.resealedByNpub}") }
                        Text(agent.desired.reviewText(), fontSize = AmbType.footnote)
                        Text(REJECTION_DISABLED, color = Amb.colors.warning)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { onApproveAgent(agent) },
                                modifier = Modifier.testTag("acp.approve.${agent.agentId}"),
                            ) { Text("Approve") }
                            OutlinedButton(
                                enabled = agent.canReject,
                                onClick = { onRejectAgent(agent) },
                                modifier = Modifier.testTag("acp.reject.${agent.agentId}"),
                            ) { Text("Reject") }
                            TextButton(onClick = { onEditAgent(agent) }) { Text("Inspect") }
                        }
                    }
                }
            }
        }
    }

    // 2. Account-level header + Devices & Delegates action
    item(key = "acp:header") {
        val statusSuffix = buildString {
            append("epoch ${view.currentEpoch}")
            if (streamConnected) append(" · live")
            if (refreshing) append(" · syncing")
        }
        GroupedHeader("My devices & agents ($statusSuffix)")
    }
    if (error != null) {
        item(key = "acp:error") {
            Text(
                error,
                fontSize = AmbType.footnote,
                color = Amb.colors.warning,
                modifier = Modifier.padding(horizontal = 32.dp, vertical = 4.dp).testTag("acp.error"),
            )
        }
    }
    item(key = "acp:manage") {
        GroupedRow(first = true, last = true, onClick = onManageDevicesDelegates, chevron = true, tag = "acp.manage") {
            Column(Modifier.weight(1f)) {
                Text("Devices & delegates", fontWeight = FontWeight.Medium)
                Text(
                    "${view.activeDevices.size} paired device(s) · ${view.delegates.size} delegate(s) · policy rev ${view.policyRev}",
                    fontSize = AmbType.footnote,
                    color = Amb.colors.mutedForeground,
                )
            }
        }
    }

    // 3. Agents grouped by hosting device
    val activeDevices = view.activeDevices
    if (activeDevices.isEmpty()) {
        item(key = "acp:no-devices") {
            Text(
                "No paired hosting devices yet. Pair a Mac or Linux host in Devices & delegates.",
                fontSize = AmbType.footnote,
                color = Amb.colors.mutedForeground,
                modifier = Modifier.padding(horizontal = 32.dp, vertical = 8.dp).testTag("acp.empty.devices"),
            )
        }
    } else {
        activeDevices.forEach { device ->
            val deviceAgents = view.agents.filter {
                it.deviceNpub == device.deviceNpub && it.controlState != AgentControlState.REMOVED
            }
            item(key = "acp:dev:${device.deviceNpub}") {
                val title = device.metadata?.name ?: "Device ${device.deviceNpub.take(12)}…"
                val onlineLabel = when {
                    device.metaStale -> "Awaiting host refresh"
                    device.metadata?.online == true -> "Online"
                    else -> "Offline"
                }
                Row(
                    Modifier.fillMaxWidth().padding(start = 32.dp, end = 16.dp, top = 12.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(title, fontSize = AmbType.subheadline, fontWeight = FontWeight.SemiBold, color = Amb.colors.foreground)
                        Text(
                            "${device.metadata?.platform ?: "host"} · $onlineLabel",
                            fontSize = AmbType.caption,
                            color = Amb.colors.mutedForeground,
                        )
                    }
                    TextButton(
                        onClick = { onCreateAgent(device) },
                        modifier = Modifier.testTag("acp.create.${device.deviceNpub}"),
                    ) { Text("+ Create agent") }
                }
            }
            if (deviceAgents.isEmpty()) {
                item(key = "acp:dev-empty:${device.deviceNpub}") {
                    Text(
                        "No agents on this device yet.",
                        fontSize = AmbType.footnote,
                        color = Amb.colors.mutedForeground,
                        modifier = Modifier.padding(horizontal = 32.dp, vertical = 4.dp),
                    )
                }
            } else {
                deviceAgents.forEachIndexed { idx, agent ->
                    item(key = "acp:agent:${agent.agentId}") {
                        GroupedRow(
                            first = idx == 0,
                            last = idx == deviceAgents.lastIndex,
                            onClick = { onEditAgent(agent) },
                            chevron = true,
                            tag = "acp.agent.row",
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(agent.desired.name, fontWeight = FontWeight.Medium)
                                val rep = agent.reported
                                val statusText = buildString {
                                    when {
                                        agent.isPendingApproval -> append("Pending owner approval")
                                        agent.reportedStale -> append("Awaiting host status")
                                        agent.membershipStatus != null -> append(agent.membershipStatus)
                                        rep?.pendingReason == "workspace_membership_required" -> append("Membership pending")
                                        rep != null -> append(rep.connectionState.replaceFirstChar { it.uppercase() })
                                        else -> append("Provisioning")
                                    }
                                    val modelLabel = rep?.activeModelId?.takeIf { it.isNotBlank() }
                                        ?: agent.desired.modelId.takeIf { it.isNotBlank() }
                                    if (modelLabel != null) append(" · $modelLabel")
                                    if (rep != null && rep.appliedDesiredRev < agent.desiredRev) {
                                        append(" · syncing rev ${agent.desiredRev}")
                                    }
                                }
                                Text(
                                    statusText,
                                    fontSize = AmbType.caption,
                                    color = if (agent.isPendingApproval) Amb.colors.warning else Amb.colors.primaryText,
                                )
                                val wsCount = agent.desired.workspaces.size
                                val sub = buildString {
                                    append("${agent.desired.cliKind} · internet ${agent.desired.internetMode} · $wsCount workspace(s)")
                                    agent.reported?.lastError?.takeIf { it.isNotBlank() }?.let { append(" · Error: $it") }
                                }
                                Text(sub, fontSize = AmbType.footnote, color = Amb.colors.mutedForeground)
                            }
                        }
                    }
                }
            }
        }
    }
    item(key = "acp:refresh") {
        Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onRefresh) { Text("Refresh encrypted state") }
        }
    }
}

/** Create or Edit dialog for an encrypted control-plane agent (includes multi-app workspace enrolment bridge). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AgentControlEditorDialog(
    controller: AgentControlController,
    device: DecryptedDevice?,
    existing: DecryptedAgent?,
    workspaceChoices: List<AgentControlWorkspaceChoice>,
    onClose: () -> Unit,
) {
    var form by remember(existing?.agentId, device?.deviceNpub) {
        mutableStateOf(
            if (existing != null) AgentControlForm.of(existing)
            else AgentControlForm.forNew(device?.deviceNpub.orEmpty(), device),
        )
    }
    var newFolder by remember { mutableStateOf("") }


    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var bridgeNotice by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val problem = form.validationProblem()

    val reportedClis = (device?.metadata?.capabilities?.clis.orEmpty() + listOf("antigravity", "claude", "codex", "pi")).distinct()
    val reportedProviders = (device?.metadata?.capabilities?.providers.orEmpty() + listOf("byo_cli_sdk", "byo_openrouter", "byo_numes")).distinct()
    val reportedModels = device?.metadata?.capabilities?.models.orEmpty()

    AlertDialog(
        onDismissRequest = { if (!saving) onClose() },
        title = { Text(if (existing == null) "Create encrypted agent" else "Edit ${existing.desired.name}") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()).testTag("acp.editor"),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (existing != null) {
                    Text(
                        "Agent ID: ${existing.agentId.take(8)}… · desired rev ${existing.desiredRev}" +
                            (existing.resolvedAgentNpub?.let { "\nKey: ${it.take(20)}…" } ?: "\nKey: pending host provisioning"),
                        fontSize = AmbType.footnote,
                        color = Amb.colors.mutedForeground,
                    )
                }
                OutlinedTextField(
                    value = form.name,
                    onValueChange = { form = form.copy(name = it) },
                    label = { Text("Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("acp.editor.name"),
                )
                OutlinedTextField(
                    value = form.displayName,
                    onValueChange = { form = form.copy(displayName = it) },
                    label = { Text("Display name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = form.about,
                    onValueChange = { form = form.copy(about = it) },
                    label = { Text("About") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = form.instructions,
                    onValueChange = { form = form.copy(instructions = it) },
                    label = { Text("Instructions") },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth().testTag("acp.editor.instructions"),
                )

                Text("Desired state", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AgentControlValidation.desiredStates.forEach { st ->
                        FilterChip(
                            selected = form.desiredState == st,
                            onClick = { form = form.copy(desiredState = st) },
                            label = { Text(st) },
                        )
                    }
                }

                Text("Provider mode", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    reportedProviders.forEach { p ->
                        FilterChip(
                            selected = form.providerMode == p,
                            onClick = { form = form.copy(providerMode = p) },
                            label = { Text(p) },
                        )
                    }
                }

                Text("CLI harness", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    reportedClis.forEach { c ->
                        FilterChip(
                            selected = form.cliKind == c,
                            onClick = { form = form.copy(cliKind = c) },
                            label = { Text(c) },
                        )
                    }
                }

                if (reportedModels.isNotEmpty()) {
                    Text("Reported models", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        reportedModels.forEach { m ->
                            FilterChip(
                                selected = form.modelId == m,
                                onClick = { form = form.copy(modelId = m) },
                                label = { Text(m) },
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = form.modelId,
                    onValueChange = { form = form.copy(modelId = it) },
                    label = { Text("Model ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("acp.editor.model"),
                )

                OutlinedTextField(
                    value = form.workingFolder,
                    onValueChange = { form = form.copy(workingFolder = it) },
                    label = { Text("Working folder (absolute path)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                Text("Host folders", style = MaterialTheme.typography.labelLarge)
                form.hostFolders.forEachIndexed { idx, folder ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(folder.path, Modifier.weight(1f), fontSize = AmbType.footnote)
                        TextButton(onClick = {
                            val toggled = if (folder.mode == "read_only") "read_write" else "read_only"
                            form = form.copy(hostFolders = form.hostFolders.toMutableList().also { it[idx] = folder.copy(mode = toggled) })
                        }) { Text(folder.mode) }
                        TextButton(onClick = {
                            form = form.copy(hostFolders = form.hostFolders.filterIndexed { j, _ -> j != idx })
                        }) { Text("Remove") }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = newFolder,
                        onValueChange = { newFolder = it },
                        label = { Text("Add folder path") },
                        singleLine = true,
                        modifier = Modifier.weight(1f).testTag("acp.editor.folder"),
                    )
                    TextButton(enabled = newFolder.isNotBlank(), onClick = {
                        runCatching { HostFolder(newFolder, "read_only").normalized() }
                            .onSuccess { added ->
                                if (form.hostFolders.none { it.path == added.path }) {
                                    form = form.copy(hostFolders = form.hostFolders + added)
                                    newFolder = ""
                                    error = null
                                } else {
                                    error = "Folder already listed."
                                }
                            }
                            .onFailure { error = it.message }
                    }) { Text("Add") }
                }

                Text("Internet mode", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AgentControlValidation.internetModes.forEach { mode ->
                        FilterChip(
                            selected = form.internetMode == mode,
                            onClick = { form = form.copy(internetMode = mode) },
                            label = { Text(mode) },
                        )
                    }
                }

                HorizontalDivider()
                Text("Enrolled workspaces (multi-app)", style = MaterialTheme.typography.labelLarge)
                Text(
                    "Agents work across Ambulando, Alexandria and all allowed v5 apps without binding to one app_npub.",
                    fontSize = AmbType.footnote,
                    color = Amb.colors.mutedForeground,
                )
                workspaceChoices.forEach { choice ->
                    var newTrustedAuthor by remember(choice.origin, choice.workspaceId) { mutableStateOf("") }
                    var customAppsText by remember(choice.origin, choice.workspaceId) { mutableStateOf("") }
                    val enrolled = form.workspaces.firstOrNull {
                        it.origin.removeSuffix("/") == choice.origin.removeSuffix("/") &&
                            it.workspaceId.equals(choice.workspaceId, ignoreCase = true)
                    }
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = enrolled != null,
                                onCheckedChange = { checked ->
                                    form = if (checked && enrolled == null) {
                                        form.copy(
                                            workspaces = form.workspaces + AgentWorkspaceEnrollment(
                                                origin = choice.origin,
                                                workspaceId = choice.workspaceId.lowercase(),
                                                trustedAuthors = listOf(controller.boundary.ownerNpub),
                                                allowUnmentionedDm = true,
                                                allowedApps = listOf("*"),
                                            ),
                                        )
                                    } else {
                                        form.copy(
                                            workspaces = form.workspaces.filterNot {
                                                it.origin.removeSuffix("/") == choice.origin.removeSuffix("/") &&
                                                    it.workspaceId.equals(choice.workspaceId, ignoreCase = true)
                                            },
                                        )
                                    }
                                },
                            )
                            Text(choice.label, Modifier.weight(1f))
                            val provisionedNpub = existing?.takeIf { it.reported?.appliedDesiredRev?.let { rev -> rev > 0 } == true }?.resolvedAgentNpub
                            if (enrolled != null) Text("Removing enrolment leaves workspace membership in place. Ask a workspace admin to remove the agent from Members separately.")
                            if (enrolled != null && provisionedNpub != null && choice.admitAgent != null) {
                                TextButton(
                                    enabled = !saving,
                                    onClick = {
                                        saving = true
                                        bridgeNotice = null
                                        scope.launch {
                                            try {
                                                val msg = withContext(Dispatchers.IO) { choice.admitAgent.invoke(provisionedNpub) }
                                                bridgeNotice = msg
                                            } catch (e: CancellationException) {
                                                throw e
                                            } catch (e: Exception) {
                                                bridgeNotice = "Workspace admission failed: ${e.message}"
                                            } finally {
                                                saving = false
                                            }
                                        }
                                    },
                                    modifier = Modifier.testTag("acp.admit.${choice.workspaceId}"),
                                ) { Text("Admit member") }
                            }
                        }
                        if (enrolled != null) {
                            Row(
                                Modifier.padding(start = 32.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                FilterChip(
                                    selected = enrolled.allowUnmentionedDm,
                                    onClick = {
                                        form = form.copy(
                                            workspaces = form.workspaces.map {
                                                if (it == enrolled) it.copy(allowUnmentionedDm = !it.allowUnmentionedDm) else it
                                            },
                                        )
                                    },
                                    label = { Text("Unmentioned DM") },
                                )
                                Text(
                                    "Apps: ${enrolled.allowedApps.joinToString(", ")}",
                                    fontSize = AmbType.caption,
                                    color = Amb.colors.mutedForeground,
                                )
                            }
                            Row(
                                Modifier.padding(start = 32.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                OutlinedTextField(
                                    value = customAppsText,
                                    onValueChange = { customAppsText = it },
                                    label = { Text("Allowed apps (* or npubs)") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(enabled = customAppsText.isNotBlank(), onClick = {
                                    val parsed = customAppsText.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                                    form = form.copy(
                                        workspaces = form.workspaces.map {
                                            if (it == enrolled) it.copy(allowedApps = if ("*" in parsed) listOf("*") else parsed) else it
                                        },
                                    )
                                    customAppsText = ""
                                }) { Text("Set") }
                            }
                            enrolled.trustedAuthors.forEach { author ->
                                TextButton(onClick = {
                                    form = form.removeAuthor(enrolled, author)
                                }) { Text("Remove trusted author $author") }
                            }
                            Row(
                                Modifier.padding(start = 32.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                OutlinedTextField(
                                    value = newTrustedAuthor,
                                    onValueChange = { newTrustedAuthor = it },
                                    label = { Text("Add trusted author npub") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(enabled = NostrKeys.isValidNpub(newTrustedAuthor.trim()), onClick = {
                                    val npub = newTrustedAuthor.trim()
                                    form = form.copy(
                                        workspaces = form.workspaces.map {
                                            if (it == enrolled) it.copy(trustedAuthors = (it.trustedAuthors + npub).distinct()) else it
                                        },
                                    )
                                    newTrustedAuthor = ""
                                }) { Text("Add") }
                            }
                        }
                    }
                }

                bridgeNotice?.let { Text(it, fontSize = AmbType.footnote, color = Amb.colors.primaryText) }
                (error ?: problem)?.let {
                    Text(it, fontSize = AmbType.footnote, color = Amb.colors.warning, modifier = Modifier.testTag("acp.editor.problem"))
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (existing != null && !existing.isPendingApproval) {
                    TextButton(
                        enabled = !saving,
                        onClick = {
                            saving = true
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO) { controller.removeAgent(existing.agentId) }
                                    onClose()
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    error = e.message ?: "Could not remove agent."
                                    saving = false
                                }
                            }
                        },
                        modifier = Modifier.testTag("acp.editor.remove"),
                    ) { Text("Remove", color = Amb.colors.warning) }
                }
                TextButton(
                    enabled = !saving && problem == null,
                    onClick = {
                        saving = true
                        scope.launch {
                            try {
                                val desired = form.toDesiredState()
                                withContext(Dispatchers.IO) {
                                    if (existing == null) controller.createAgent(form.deviceNpub, desired)
                                    else controller.updateDesired(existing.agentId, desired)
                                }
                                onClose()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                error = e.message ?: "Could not save encrypted agent config."
                                saving = false
                            }
                        }
                    },
                    modifier = Modifier.testTag("acp.editor.save"),
                ) { Text(if (saving) "Saving…" else if (existing == null) "Create" else "Save") }
            }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = onClose) { Text("Close") } },
    )
}

/** Devices & Delegates management dialog with automatic atomic `POST /rotate` on revocation or narrowing. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DevicesAndDelegatesDialog(
    controller: AgentControlController,
    view: ControlPlaneView,
    onClose: () -> Unit,
) {
    var newDeviceNpub by remember { mutableStateOf("") }
    var newDeviceName by remember { mutableStateOf("") }
    var newDelegateNpub by remember { mutableStateOf("") }
    var delegateScopes by remember { mutableStateOf(setOf(DelegateScope.READ, DelegateScope.CONFIGURE)) }
    var delegateAllDevices by remember { mutableStateOf(true) }
    var delegateSelectedDevices by remember { mutableStateOf(setOf<String>()) }
    var delegateAllowEscalation by remember { mutableStateOf(false) }
    var delegateExpiresAt by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmRevokeDevice by remember { mutableStateOf<DecryptedDevice?>(null) }
    var confirmRevokeDelegate by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun runAction(block: suspend () -> Unit) {
        busy = true
        error = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "Action failed."
            } finally {
                busy = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text("Devices & delegates") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()).testTag("acp.manage.dialog"),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "Epoch ${view.currentEpoch} · Policy rev ${view.policyRev}. Revoking a device or delegate rotates the encryption key atomically.",
                    fontSize = AmbType.footnote,
                    color = Amb.colors.mutedForeground,
                )

                Text("Paired devices", style = MaterialTheme.typography.titleSmall)
                view.devices.forEach { dev ->
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(dev.metadata?.name ?: dev.deviceNpub.take(16), fontWeight = FontWeight.Medium)
                            Text(
                                "${dev.deviceNpub.take(18)}… · " +
                                    if (dev.revokedAt != null) "Revoked" else if (dev.metadata?.online == true) "Online" else "Offline",
                                fontSize = AmbType.caption,
                                color = if (dev.revokedAt != null) Amb.colors.warning else Amb.colors.mutedForeground,
                            )
                        }
                        if (dev.revokedAt == null) {
                            TextButton(
                                enabled = !busy,
                                onClick = { confirmRevokeDevice = dev },
                                modifier = Modifier.testTag("acp.device.revoke.${dev.deviceNpub}"),
                            ) { Text("Revoke", color = Amb.colors.warning) }
                        }
                    }
                }
                OutlinedTextField(
                    value = newDeviceNpub,
                    onValueChange = { newDeviceNpub = it },
                    label = { Text("Pair device npub") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("acp.device.npub"),
                )
                OutlinedTextField(
                    value = newDeviceName,
                    onValueChange = { newDeviceName = it },
                    label = { Text("Device nickname") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("acp.device.name"),
                )
                Button(
                    enabled = !busy && NostrKeys.isValidNpub(newDeviceNpub.trim()),
                    onClick = {
                        val npub = newDeviceNpub.trim()
                        val name = newDeviceName.trim()
                        runAction {
                            controller.pairDevice(npub, name)
                            newDeviceNpub = ""
                            newDeviceName = ""
                        }
                    },
                    modifier = Modifier.testTag("acp.device.pair"),
                ) { Text("Pair device") }

                HorizontalDivider()
                Text("Delegates (e.g. Chief of Staff)", style = MaterialTheme.typography.titleSmall)
                if (view.delegates.isEmpty()) {
                    Text("No delegates authorized.", fontSize = AmbType.footnote, color = Amb.colors.mutedForeground)
                } else {
                    view.delegates.forEach { del ->
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(del.npub.take(20) + "…", fontWeight = FontWeight.Medium)
                                Text(
                                    "Scopes: ${del.scopes.joinToString(", ")} · devices: ${del.allowedDevices.joinToString(", ")}" +
                                        (if (del.allowHostEscalation) " · escalation allowed" else " · owner approval on escalation") +
                                        (del.expiresAt?.let { " · expires $it" } ?: ""),
                                    fontSize = AmbType.caption,
                                    color = Amb.colors.mutedForeground,
                                )
                            }
                            TextButton(enabled = !busy, onClick = {
                                newDelegateNpub = del.npub
                                delegateScopes = del.scopes.mapNotNull { DelegateScope.fromWire(it) }.toSet()
                                delegateAllDevices = "*" in del.allowedDevices
                                delegateSelectedDevices = del.allowedDevices.toSet() - "*"
                                delegateAllowEscalation = del.allowHostEscalation
                                delegateExpiresAt = del.expiresAt.orEmpty()
                            }) { Text("Edit") }
                            TextButton(
                                enabled = !busy,
                                onClick = { confirmRevokeDelegate = del.npub },
                                modifier = Modifier.testTag("acp.delegate.revoke.${del.npub}"),
                            ) { Text("Revoke", color = Amb.colors.warning) }
                        }
                    }
                }

                OutlinedTextField(
                    value = newDelegateNpub,
                    onValueChange = { newDelegateNpub = it },
                    label = { Text("Delegate npub") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("acp.delegate.npub"),
                )
                Text("Scopes", style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DelegateScope.entries.forEach { s ->
                        FilterChip(
                            selected = s in delegateScopes,
                            onClick = {
                                delegateScopes = if (s in delegateScopes) delegateScopes - s else delegateScopes + s
                            },
                            label = { Text(s.wire) },
                            modifier = Modifier.testTag("acp.delegate.scope.${s.wire}"),
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = delegateAllDevices, onCheckedChange = { delegateAllDevices = it })
                    Text("Allow all paired devices (*)")
                }
                if (!delegateAllDevices && view.activeDevices.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        view.activeDevices.forEach { dev ->
                            FilterChip(
                                selected = dev.deviceNpub in delegateSelectedDevices,
                                onClick = {
                                    delegateSelectedDevices = if (dev.deviceNpub in delegateSelectedDevices) {
                                        delegateSelectedDevices - dev.deviceNpub
                                    } else {
                                        delegateSelectedDevices + dev.deviceNpub
                                    }
                                },
                                label = { Text(dev.metadata?.name ?: dev.deviceNpub.take(12)) },
                            )
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = delegateAllowEscalation, onCheckedChange = { delegateAllowEscalation = it })
                    Text("Allow host escalation without owner approval")
                }
                OutlinedTextField(
                    value = delegateExpiresAt,
                    onValueChange = { delegateExpiresAt = it },
                    label = { Text("Optional UTC expiry (YYYY-MM-DDTHH:mm:ssZ)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                val allowedDevs = if (delegateAllDevices) listOf("*") else delegateSelectedDevices.sorted()
                Button(
                    enabled = !busy && NostrKeys.isValidNpub(newDelegateNpub.trim()) && delegateScopes.isNotEmpty() && allowedDevs.isNotEmpty(),
                    onClick = {
                        val entry = DelegateEntry(
                            npub = newDelegateNpub.trim(),
                            scopes = DelegateScope.entries.filter { it in delegateScopes },
                            allowedDevices = allowedDevs,
                            allowHostEscalation = delegateAllowEscalation,
                            expiresAt = delegateExpiresAt.trim().takeIf { it.isNotEmpty() },
                        )
                        runAction {
                            controller.upsertDelegate(entry)
                            newDelegateNpub = ""
                            delegateExpiresAt = ""
                        }
                    },
                    modifier = Modifier.testTag("acp.delegate.save"),
                ) { Text("Save delegate") }

                error?.let { Text(it, fontSize = AmbType.footnote, color = Amb.colors.warning, modifier = Modifier.testTag("acp.manage.error")) }
            }
        },
        confirmButton = { TextButton(enabled = !busy, onClick = onClose) { Text("Done") } },
    )

    confirmRevokeDevice?.let { target ->
        AlertDialog(
            onDismissRequest = { confirmRevokeDevice = null },
            title = { Text("Revoke device and rotate key?") },
            text = {
                Text(
                    "Revoking ${target.metadata?.name ?: target.deviceNpub.take(16)} is permanent. " +
                        "This rotates the encrypted control-plane key to epoch ${view.currentEpoch + 1}, drops old key wraps, " +
                        "and re-seals all surviving agents.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val npub = target.deviceNpub
                        confirmRevokeDevice = null
                        runAction { controller.revokeDevice(npub) }
                    },
                    modifier = Modifier.testTag("acp.device.revoke.confirm"),
                ) { Text("Revoke & rotate", color = Amb.colors.warning) }
            },
            dismissButton = { TextButton(onClick = { confirmRevokeDevice = null }) { Text("Cancel") } },
        )
    }

    confirmRevokeDelegate?.let { targetNpub ->
        AlertDialog(
            onDismissRequest = { confirmRevokeDelegate = null },
            title = { Text("Revoke delegate and rotate key?") },
            text = {
                Text(
                    "Revoking ${targetNpub.take(20)}… rotates the control-plane key to epoch ${view.currentEpoch + 1}, " +
                        "drops all previous wraps immediately, and cuts off live stream access.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmRevokeDelegate = null
                        runAction { controller.revokeDelegate(targetNpub) }
                    },
                    modifier = Modifier.testTag("acp.delegate.revoke.confirm"),
                ) { Text("Revoke & rotate", color = Amb.colors.warning) }
            },
            dismissButton = { TextButton(onClick = { confirmRevokeDelegate = null }) { Text("Cancel") } },
        )
    }
}

internal fun AgentControlUiState.filteredBy(query: String): AgentControlUiState {
    if (query.isBlank()) return this
    fun ControlPlaneView.matching() = copy(agents = agents.filter {
        it.desired.name.contains(query.trim(), ignoreCase = true) ||
            it.desired.displayName.contains(query.trim(), ignoreCase = true) ||
            it.resolvedAgentNpub?.contains(query.trim(), ignoreCase = true) == true
    })
    return when (this) {
        is AgentControlUiState.Ready -> copy(view = view.matching())
        is AgentControlUiState.Unavailable -> copy(cached = cached?.matching())
        else -> this
    }
}
