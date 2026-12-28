package studio.otherstuff.ambulando.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import studio.otherstuff.ambulando.app.ui.theme.IconButton
import androidx.compose.material3.AlertDialog
import studio.otherstuff.ambulando.core.appdata.TypedChiefOfStaffApprovalException
import studio.otherstuff.ambulando.core.appdata.TypedChiefOfStaffPackage
import studio.otherstuff.ambulando.core.chiefofstaff.keywords
import studio.otherstuff.ambulando.core.appdata.TypedChiefOfStaffReviewSummary
import studio.otherstuff.ambulando.core.appdata.TypedChiefOfStaffState
import studio.otherstuff.ambulando.core.appdata.summary
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import studio.otherstuff.ambulando.app.ui.theme.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import studio.otherstuff.ambulando.app.ui.nav.LocalAppServices
import studio.otherstuff.ambulando.app.ui.nav.WorkRoute
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.core.chiefofstaff.AssignmentLoadResult
import studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffAssignment
import studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffCorrection
import studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffError
import studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffEvidence
import studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffHierarchy
import studio.otherstuff.ambulando.core.transport.obj
import studio.otherstuff.ambulando.core.transport.lowerUUID
import kotlinx.serialization.json.JsonObject
import studio.otherstuff.ambulando.core.transport.string
import studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffJobStatus
import studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffPipelineClient
import studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffPipelineContract
import studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffReconcileConfig
import studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffReconcileOutcome
import studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffReconcilePlan
import studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffReconcileRequest
import studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffReconcileStore
import studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffStore
import studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffTopic
import studio.otherstuff.ambulando.core.chiefofstaff.CohortLoadResult
import studio.otherstuff.ambulando.core.chiefofstaff.IndexUnavailableReason
import studio.otherstuff.ambulando.core.chiefofstaff.appendChiefOfStaffCorrection
import studio.otherstuff.ambulando.core.chiefofstaff.setChiefOfStaffAssignment
import studio.otherstuff.ambulando.core.management.ConfirmedAutopilotOrigin
import studio.otherstuff.ambulando.core.crypto.IdentityState
import studio.otherstuff.ambulando.core.store.StoreTable
import studio.otherstuff.ambulando.core.store.directoryMembers
import studio.otherstuff.ambulando.core.store.liveQuery
import studio.otherstuff.ambulando.core.transport.ConnectionFailure
import studio.otherstuff.ambulando.core.transport.WorkspaceRecord
import studio.otherstuff.ambulando.core.transport.shortLabel
import java.time.Instant

// --- Manage Workspace: Chief of Staff Assignment ---

@Composable
internal fun ChiefOfStaffAdminPage(
    model: AppModel,
    session: AdministrationSession,
    workspace: WorkspaceRecord,
    openTopics: () -> Unit,
    back: () -> Unit,
) {
    val boundaryId = model.activeBoundaryId ?: return
    val c = model.connection ?: return
    val ownerNpub = workspace.ownerNpub
    val scope = rememberCoroutineScope()

    var loading by remember(boundaryId, workspace.id) { mutableStateOf(true) }
    var working by remember(boundaryId, workspace.id) { mutableStateOf(false) }
    var assignment by remember(boundaryId, workspace.id) { mutableStateOf(model.chiefOfStaffAssignment?.takeIf { it.workspaceId == workspace.id }) }
    var needsSetup by remember(boundaryId, workspace.id) { mutableStateOf(false) }
    var cohortState by remember(boundaryId, workspace.id) { mutableStateOf<CohortLoadResult?>(null) }
    var selectedNpub by remember(boundaryId, workspace.id) { mutableStateOf<String?>(assignment?.assignedNpub) }
    var error by remember(boundaryId, workspace.id) { mutableStateOf<String?>(null) }
    var statusMessage by remember(boundaryId, workspace.id) { mutableStateOf<String?>(null) }
    var reconcileStatus by remember(boundaryId, workspace.id) { mutableStateOf<String?>(null) }
    var reconcileError by remember(boundaryId, workspace.id) { mutableStateOf<String?>(null) }
    var autopilotOriginInput by remember(boundaryId, workspace.id) { mutableStateOf("") }
    var pipelineIdInput by remember(boundaryId, workspace.id) { mutableStateOf(ChiefOfStaffPipelineContract.DEFAULT_RECONCILE_PIPELINE_ID) }
    var subscriptionIdInput by remember(boundaryId, workspace.id) { mutableStateOf("") }
    var confirmedOrigin by remember(boundaryId, workspace.id) { mutableStateOf<ConfirmedAutopilotOrigin?>(null) }
    var pendingConfirm by remember(boundaryId, workspace.id) { mutableStateOf<Pair<String?, String>?>(null) }

    val members by remember(model.store, workspace.id) {
        model.store.liveQuery({ it.workspaceId == workspace.id || it.table == StoreTable.PROFILES }) {
            model.store.reader.directoryMembers(workspace.id)
        }
    }.collectAsState(emptyList())
    val agentMembers = remember(members) { members.filter { it.isAgent }.sortedBy { it.label.lowercase() } }

    fun isCurrent(): Boolean =
        session.isCurrent && model.activeBoundaryId == boundaryId && model.workspace?.id == workspace.id && !workspace.accessRemoved

    LaunchedEffect(boundaryId, workspace.id, assignment?.runtimeBinding) {
        val binding = assignment?.runtimeBinding
        if (binding != null && isCurrent()) {
            autopilotOriginInput = binding.autopilotOrigin
            pipelineIdInput = binding.reconcilePipelineId
            subscriptionIdInput = binding.subscriptionId.orEmpty()
            confirmedOrigin = runCatching { ConfirmedAutopilotOrigin.of(binding.autopilotOrigin) }.getOrNull()
        } else {
            val savedCfg = ChiefOfStaffReconcileStore.load(model.store, c.id, workspace.id, workspace.appNpub)
            if (savedCfg != null && isCurrent()) {
                autopilotOriginInput = savedCfg.autopilotOrigin
                pipelineIdInput = savedCfg.pipelineDefinitionId
                subscriptionIdInput = savedCfg.subscriptionId.orEmpty()
                confirmedOrigin = runCatching { ConfirmedAutopilotOrigin.of(savedCfg.autopilotOrigin) }.getOrNull()
            }
        }
    }

    suspend fun reload() {
        val runtime = model.active
        if (!isCurrent() || ownerNpub == null || runtime == null) {
            loading = false
            return
        }
        loading = true
        error = null
        try {
            val loaded = model.refreshChiefOfStaffAssignment(
                runtime = runtime,
                workspace = workspace,
                priority = studio.otherstuff.ambulando.core.sync.SyncPriority.USER,
                verifyAcl = session.canAdminister,
            )
            if (!isCurrent()) return
            when (loaded) {
                null, AssignmentLoadResult.NeedsSetup, is AssignmentLoadResult.NeedsFile -> {
                    assignment = null
                    needsSetup = true
                    cohortState = null
                }
                is AssignmentLoadResult.Ready -> {
                    assignment = loaded.assignment
                    needsSetup = false
                    selectedNpub = loaded.assignment.assignedNpub
                    cohortState = if (loaded.assignment.isAssigned) {
                        model.loadChiefOfStaffCohort(
                            runtime = runtime,
                            workspace = workspace,
                            assignment = loaded.assignment,
                            priority = studio.otherstuff.ambulando.core.sync.SyncPriority.VISIBLE,
                        )
                    } else {
                        null
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isCurrent()) {
                error = (e as? ChiefOfStaffError)?.message ?: ConnectionFailure.userMessage(e) ?: "Could not load Chief of Staff assignment."
            }
        } finally {
            if (isCurrent()) loading = false
        }
    }

    LaunchedEffect(boundaryId, workspace.id, session.canAdminister) { reload() }

    suspend fun invokeReconcile(
        targetAssignment: ChiefOfStaffAssignment,
        previousBinding: studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffRuntimeBinding? = null,
    ) {
        val plan = ChiefOfStaffReconcilePlan.of(targetAssignment, previousBinding)
        if (plan == null) {
            reconcileError = null
            reconcileStatus = "Assignment saved. Schedule setup pending: no Autopilot runtime binding is saved for this agent."
            return
        }
        val origin = runCatching { ConfirmedAutopilotOrigin.of(plan.binding.autopilotOrigin) }.getOrNull()
        if (origin == null) {
            reconcileStatus = null
            reconcileError = "Schedule setup error: the saved Autopilot origin is not a clean HTTPS origin."
            return
        }
        val defId = plan.binding.reconcilePipelineId
        val subId = plan.subscriptionId
        reconcileError = null
        reconcileStatus = if (plan.isCleanup) {
            "Invoking Autopilot stale-schedule cleanup ($defId)…"
        } else {
            "Invoking Autopilot reconciliation ($defId)…"
        }
        val client = ChiefOfStaffPipelineClient(model.identity, model.workspaceTransport)
        val outcome = withContext(Dispatchers.IO) {
            client.reconcile(
                origin = origin,
                signerNpub = c.signerNpub,
                definitionId = defId,
                request = ChiefOfStaffReconcileRequest(
                    workspaceId = workspace.id,
                    ownerNpub = ownerNpub ?: return@withContext ChiefOfStaffReconcileOutcome.Failed(null, "missing_owner", "Workspace owner npub is unavailable."),
                    appNpub = workspace.appNpub,
                    assignedAgentNpub = targetAssignment.assignedNpub,
                    assignmentRevision = targetAssignment.assignmentRevision,
                    assignmentEpoch = targetAssignment.assignmentEpoch,
                    towerUrl = c.origin,
                    subscriptionId = subId,
                ),
            )
        }
        if (!isCurrent()) return
        when (outcome) {
            is ChiefOfStaffReconcileOutcome.Completed -> {
                reconcileError = null
                val run = outcome.runId?.let { " · run ${it.take(8)}" } ?: ""
                reconcileStatus = when (outcome.scheduleState) {
                    "pending" -> "Schedule setup pending${outcome.lastError?.let { ": $it" } ?: "."}$run"
                    null -> "Autopilot reconciliation completed (${outcome.status}$run)."
                    else -> "Autopilot reconciliation completed: schedule ${outcome.scheduleState}$run."
                }
            }
            is ChiefOfStaffReconcileOutcome.Accepted -> {
                reconcileError = null
                reconcileStatus = "Autopilot reconciliation accepted (${outcome.status}${outcome.runId?.let { " · run ${it.take(8)}" } ?: ""})."
            }
            is ChiefOfStaffReconcileOutcome.DefinitionNotFound -> {
                reconcileStatus = null
                reconcileError = "Schedule setup pending/error: ${outcome.message}"
            }
            is ChiefOfStaffReconcileOutcome.Failed -> {
                reconcileStatus = null
                reconcileError = "Schedule setup error: ${outcome.message}"
            }
        }
    }

    fun applyAssignmentChange(targetNpub: String?) {
        if (!isCurrent() || ownerNpub == null || working) return
        working = true
        error = null
        statusMessage = null
        reconcileStatus = null
        reconcileError = null
        scope.launch {
            try {
                val setupScopeId = model.scopes.firstOrNull { !it.accessRemoved && it.kind?.lowercase() != "dm" }?.id
                val expectedRev = assignment?.assignmentRevision
                val previousBinding = assignment?.runtimeBinding
                val sameAgent = targetNpub != null && targetNpub == assignment?.assignedNpub
                val typedSubUuid = studio.otherstuff.ambulando.core.transport.lowerUUID(subscriptionIdInput.trim())
                // Never carry a previous agent's subscription_id onto a newly assigned agent or removal!
                val explicitBinding = if (targetNpub != null && confirmedOrigin != null && typedSubUuid != null &&
                    (sameAgent || typedSubUuid != previousBinding?.subscriptionId)
                ) {
                    val defId = pipelineIdInput.trim().ifEmpty { ChiefOfStaffPipelineContract.DEFAULT_RECONCILE_PIPELINE_ID }
                    if (ChiefOfStaffPipelineContract.isValidDefinitionId(defId)) {
                        // Same agent: keep the saved optional/unknown fields (ontology pipeline, cadence, future options).
                        previousBinding?.takeIf { sameAgent }?.copy(
                            autopilotOrigin = confirmedOrigin!!.url,
                            reconcilePipelineId = defId,
                            subscriptionId = typedSubUuid,
                        ) ?: studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffRuntimeBinding(
                            autopilotOrigin = confirmedOrigin!!.url,
                            reconcilePipelineId = defId,
                            ownerNpub = ownerNpub,
                            workspaceId = workspace.id.lowercase(),
                            subscriptionId = typedSubUuid,
                            agentNpub = targetNpub,
                        )
                    } else null
                } else null
                val saved = withContext(Dispatchers.IO) {
                    model.towerAPI(c).setChiefOfStaffAssignment(
                        workspaceId = workspace.id,
                        ownerNpub = ownerNpub,
                        appNpub = workspace.appNpub,
                        agentNpub = targetNpub,
                        expectedRevision = expectedRev,
                        scopeIdForSetup = setupScopeId,
                        runtimeBinding = explicitBinding,
                    )
                }
                if (!isCurrent()) return@launch
                assignment = saved.assignment
                selectedNpub = saved.assignment.assignedNpub
                needsSetup = false
                // Clear old cohort state immediately when assignment changes so prior agent topics never survive a switch.
                cohortState = null
                model.chiefOfStaffAssignment = saved.assignment
                ChiefOfStaffStore.saveAssignment(model.store, c.id, workspace.id, workspace.appNpub, saved.assignment, saved.channel.id, saved.file.id)
                statusMessage = if (saved.assignment.isAssigned) {
                    "Chief of Staff updated (revision ${saved.assignment.assignmentRevision})."
                } else {
                    "Chief of Staff removed (revision ${saved.assignment.assignmentRevision})."
                }
                invokeReconcile(saved.assignment, previousBinding = previousBinding)
                reload()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isCurrent()) {
                    error = (e as? ChiefOfStaffError)?.message ?: ConnectionFailure.userMessage(e) ?: "Could not update Chief of Staff."
                }
            } finally {
                if (isCurrent()) working = false
            }
        }
    }

    AdminPage("Workspace topic agent", session, back, "admin.chiefOfStaffPage") {
        Text(
            "This role manages workspace topics and delegated administration. Choose your personal Chief of Staff separately in Settings.",
            style = MaterialTheme.typography.bodySmall,
            color = Amb.colors.mutedForeground,
        )
        if (loading) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.padding(4.dp))
                Text("Checking workspace assignment…", modifier = Modifier.testTag("admin.chiefOfStaff.loading"))
            }
        }
        error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("admin.chiefOfStaff.error"))
        }
        statusMessage?.let {
            Text(it, color = Amb.colors.primaryText, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("admin.chiefOfStaff.status"))
        }

        // Current assignment summary card
        val cur = assignment
        Column(
            Modifier.fillMaxWidth()
                .background(Amb.colors.card, RoundedCornerShape(Amb.radiusPanel))
                .border(1.dp, Amb.colors.border, RoundedCornerShape(Amb.radiusPanel))
                .padding(12.dp)
                .testTag("admin.chiefOfStaff.current"),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text("Current assignment", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            if (cur != null && cur.isAssigned) {
                val label = cur.assignedDisplayName?.takeIf { it.isNotBlank() } ?: shortLabel(cur.assignedNpub!!)
                Text("Assigned: $label (${shortLabel(cur.assignedNpub!!)})", fontWeight = FontWeight.Medium)
                Text("Revision ${cur.assignmentRevision} · Updated ${cur.updatedAt}", style = MaterialTheme.typography.labelSmall, color = Amb.colors.mutedForeground)
            } else if (needsSetup) {
                Text("Not initialized yet", color = Amb.colors.mutedForeground)
            } else {
                Text("No Chief of Staff assigned", color = Amb.colors.mutedForeground)
            }
            Spacer(Modifier.height(4.dp))
            JobStatusSummaryLine(cur, cohortState)
        }

        if (cur != null && cur.isAssigned) {
            OutlinedButton(
                onClick = openTopics,
                modifier = Modifier.testTag("admin.chiefOfStaff.openTopics"),
            ) {
                Text("Open Chief of Staff topics & status")
            }
        }

        HorizontalDivider()
        Text("Workspace agents", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        if (!session.canAdminister) {
            Text(
                "Only workspace owners and admins can assign, change, or remove the Chief of Staff.",
                style = MaterialTheme.typography.bodySmall,
                color = Amb.colors.mutedForeground,
                modifier = Modifier.testTag("admin.chiefOfStaff.readOnly"),
            )
        }
        if (agentMembers.isEmpty()) {
            Text(
                "No agent members found in this workspace. Add an agent member first.",
                style = MaterialTheme.typography.bodySmall,
                color = Amb.colors.mutedForeground,
                modifier = Modifier.testTag("admin.chiefOfStaff.noAgents"),
            )
        } else {
            var searching by remember { mutableStateOf(false) }
            TextButton(enabled = session.canAdminister && !working, onClick = { searching = true }) { Text("Find an agent") }
            if (searching) IdentitySearch("Chief of Staff", agentMembers.map { it.option() }, { searching = false }) {
                selectedNpub = it
                searching = false
            }
            for (agent in agentMembers) {
                Row(
                    Modifier.fillMaxWidth()
                        .clickable(enabled = session.canAdminister && !working) { selectedNpub = agent.npub }
                        .padding(vertical = 4.dp)
                        .testTag("admin.chiefOfStaff.agent.${agent.npub}"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = selectedNpub == agent.npub,
                        onClick = if (session.canAdminister && !working) ({ selectedNpub = agent.npub }) else null,
                        enabled = session.canAdminister && !working,
                    )
                    Column(Modifier.weight(1f).padding(start = 6.dp)) {
                        Text(agent.label, fontWeight = FontWeight.Medium)
                        Text(shortLabel(agent.npub), style = MaterialTheme.typography.labelSmall, color = Amb.colors.mutedForeground)
                    }
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val canSave = session.canAdminister && !working && selectedNpub != null && selectedNpub != assignment?.assignedNpub
            TextButton(
                onClick = {
                    val chosen = agentMembers.firstOrNull { it.npub == selectedNpub }
                    pendingConfirm = selectedNpub to "Assign ${chosen?.label ?: shortLabel(selectedNpub!!)} as Chief of Staff for ${workspace.label}? This grants no new source permissions and starts a new isolated topic epoch."
                },
                enabled = canSave,
                modifier = Modifier.testTag("admin.chiefOfStaff.save"),
            ) {
                Text(if (assignment?.isAssigned == true) "Change Chief of Staff" else "Assign Chief of Staff")
            }
            if (assignment?.isAssigned == true) {
                TextButton(
                    onClick = {
                        pendingConfirm = null to "Remove the current Chief of Staff assignment for ${workspace.label}? Historical records are preserved."
                    },
                    enabled = session.canAdminister && !working,
                    modifier = Modifier.testTag("admin.chiefOfStaff.remove"),
                ) {
                    Text("Remove", color = MaterialTheme.colorScheme.error)
                }
            }
            TextButton(
                onClick = { scope.launch { reload() } },
                enabled = !loading && !working,
                modifier = Modifier.testTag("admin.chiefOfStaff.refresh"),
            ) {
                Text("Refresh")
            }
        }

        HorizontalDivider()
        Text("Autopilot schedule reconciliation", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Text(
            "Confirm your Autopilot HTTPS host to invoke the pinned reconciliation pipeline in the workspace owner's Autopilot space when saving or removing an assignment. Redirects are refused.",
            style = MaterialTheme.typography.bodySmall,
            color = Amb.colors.mutedForeground,
        )
        OutlinedTextField(
            value = autopilotOriginInput,
            onValueChange = { autopilotOriginInput = it },
            label = { Text("Autopilot HTTPS origin (e.g. https://autopilot.example)") },
            singleLine = true,
            enabled = session.canAdminister && !working,
            modifier = Modifier.fillMaxWidth().testTag("admin.chiefOfStaff.autopilotOrigin"),
        )
        OutlinedTextField(
            value = pipelineIdInput,
            onValueChange = { pipelineIdInput = it },
            label = { Text("Reconciliation pipeline definition ID") },
            singleLine = true,
            enabled = session.canAdminister && !working,
            modifier = Modifier.fillMaxWidth().testTag("admin.chiefOfStaff.pipelineId"),
        )
        OutlinedTextField(
            value = subscriptionIdInput,
            onValueChange = { subscriptionIdInput = it },
            label = { Text("Autopilot subscription ID (optional)") },
            singleLine = true,
            enabled = session.canAdminister && !working,
            modifier = Modifier.fillMaxWidth().testTag("admin.chiefOfStaff.subscriptionId"),
        )
        reconcileStatus?.let {
            Text(it, color = Amb.colors.primaryText, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("admin.chiefOfStaff.reconcileStatus"))
        }
        reconcileError?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("admin.chiefOfStaff.reconcileError"))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(
                onClick = {
                    scope.launch {
                        try {
                            val confirmed = ConfirmedAutopilotOrigin.of(autopilotOriginInput)
                            val defId = pipelineIdInput.trim().ifEmpty { ChiefOfStaffPipelineContract.DEFAULT_RECONCILE_PIPELINE_ID }
                            require(ChiefOfStaffPipelineContract.isValidDefinitionId(defId)) { "Invalid pipeline definition ID." }
                            val cfg = ChiefOfStaffReconcileConfig(confirmed.url, defId, subscriptionIdInput.trim().ifEmpty { null })
                            ChiefOfStaffReconcileStore.save(model.store, c.id, workspace.id, workspace.appNpub, cfg)
                            confirmedOrigin = confirmed
                            reconcileError = null
                            reconcileStatus = "Confirmed Autopilot host ${confirmed.url} ($defId)."
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            reconcileError = e.message ?: "Use a valid HTTPS origin and pipeline definition ID."
                        }
                    }
                },
                enabled = session.canAdminister && !working && autopilotOriginInput.isNotBlank(),
                modifier = Modifier.testTag("admin.chiefOfStaff.confirmAutopilot"),
            ) { Text("Confirm host") }
            val currentAssignmentForReconcile = assignment
            if (currentAssignmentForReconcile != null) {
                TextButton(
                    onClick = {
                        if (!working) {
                            working = true
                            scope.launch {
                                try {
                                    invokeReconcile(currentAssignmentForReconcile)
                                    reload()
                                } finally {
                                    if (isCurrent()) working = false
                                }
                            }
                        }
                    },
                    enabled = session.canAdminister && !working && confirmedOrigin != null,
                    modifier = Modifier.testTag("admin.chiefOfStaff.reconcile"),
                ) { Text("Reconcile schedule") }
            }
        }
    }

    pendingConfirm?.let { (targetNpub, message) ->
        AlertDialog(
            onDismissRequest = { pendingConfirm = null },
            title = { Text(if (targetNpub == null) "Remove Chief of Staff?" else "Confirm Chief of Staff") },
            text = { Text(message) },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingConfirm = null
                        applyAssignmentChange(targetNpub)
                    },
                    modifier = Modifier.testTag("admin.chiefOfStaff.confirm"),
                ) { Text("Confirm") }
            },
            dismissButton = {
                TextButton(onClick = { pendingConfirm = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun JobStatusSummaryLine(assignment: ChiefOfStaffAssignment?, cohort: CohortLoadResult?) {
    val label = when {
        assignment == null || !assignment.isAssigned -> "Index status: Unassigned"
        cohort is CohortLoadResult.Restricted -> "Index status: Private to workspace owner & assigned agent"
        cohort is CohortLoadResult.PendingSetup -> "Index status: Assigned · Job setup pending (epoch ${cohort.assignmentEpoch})"
        cohort is CohortLoadResult.IndexUnavailable -> "Index status: Unavailable · ${indexUnavailableTitle(cohort.reason)}"
        cohort is CohortLoadResult.Ready -> {
            val s = cohort.jobStatus
            val base = "Index status: ${scheduleStateLabel(s.scheduleState)} · ${s.topicCount} topics, ${s.evidenceCount} evidence links"
            if (s.lastError != null) "$base · Error: ${s.lastError}" else base
        }
        else -> "Index status: Checking…"
    }
    Text(label, style = MaterialTheme.typography.bodySmall, color = Amb.colors.mutedForeground, modifier = Modifier.testTag("chiefOfStaff.jobStatusSummary"))
}

internal fun scheduleStateLabel(state: String): String = when (state) {
    "unconfigured" -> "Unconfigured"
    "pending" -> "Pending setup"
    "scheduled" -> "Scheduled"
    "running" -> "Running"
    "healthy" -> "Healthy"
    "error" -> "Error"
    "disabled_stale" -> "Disabled (stale assignment)"
    else -> state
}

// --- Native Searchable Topic Reference, Details, Evidence Drillthrough & Corrections ---

@Composable
internal fun ConnectedChiefOfStaffScreen(model: AppModel) {
    val w = model.workspace ?: return
    val c = model.connection ?: return
    val boundaryId = model.activeBoundaryId ?: return
    val services = LocalAppServices.current
    val unlocked = services.unlocked && !w.accessRemoved
    val scope = rememberCoroutineScope()

    var loading by remember(boundaryId, c.id, c.signerNpub, w.id, unlocked) { mutableStateOf(true) }
    var assignment by remember(boundaryId, c.id, c.signerNpub, w.id, unlocked) { mutableStateOf<ChiefOfStaffAssignment?>(null) }
    var cohort by remember(boundaryId, c.id, c.signerNpub, w.id, unlocked) { mutableStateOf<CohortLoadResult?>(null) }
    // False until the assignment is cached or the server has answered: "No Chief of Staff assigned" needs it to be known absent.
    var assignmentKnown by remember(boundaryId, c.id, c.signerNpub, w.id, unlocked) { mutableStateOf(false) }
    var error by remember(boundaryId, c.id, c.signerNpub, w.id, unlocked) { mutableStateOf<String?>(null) }
    var selectedTopicId by remember(boundaryId, c.id, c.signerNpub, w.id, unlocked) { mutableStateOf<String?>(null) }
    var searchQuery by remember(boundaryId, c.id, c.signerNpub, w.id, unlocked) { mutableStateOf("") }
    var showArchived by remember(boundaryId, c.id, c.signerNpub, w.id, unlocked) { mutableStateOf(false) }
    var savingCorrection by remember(boundaryId, c.id, c.signerNpub, w.id, unlocked) { mutableStateOf(false) }
    var correctionNotice by remember(boundaryId, c.id, c.signerNpub, w.id, unlocked) { mutableStateOf<String?>(null) }
    // The reviewed table update the installation is waiting on (read-only check), with its open/busy/error review state.
    var tablesProfile by remember(boundaryId, c.id, c.signerNpub, w.id, unlocked) { mutableStateOf<TypedChiefOfStaffPackage.Profile?>(null) }
    val canApproveTables = w.ownerNpub == c.signerNpub

    fun current(): Boolean =
        model.activeBoundaryId == boundaryId &&
            model.connection?.id == c.id &&
            model.workspace?.id == w.id &&
            model.workspace?.accessRemoved == false &&
            (model.identityState as? IdentityState.Unlocked)?.npub == c.signerNpub

    // Local-first: what was last seen renders at once as the latest state; the refresh below only ever improves it.
    suspend fun showCached(runtime: studio.otherstuff.ambulando.core.workspaces.WorkspaceRuntime, ownerNpub: String) {
        if (assignment != null || cohort != null) return
        val cachedAssignment = ChiefOfStaffStore.loadAssignment(runtime.store, c.id, w.id, ownerNpub, w.appNpub) ?: return
        if (!current() || assignment != null || cohort != null) return
        assignment = cachedAssignment
        assignmentKnown = true
        if (cachedAssignment.isAssigned) {
            val cachedCohort = model.cachedChiefOfStaffCohort(runtime, w, cachedAssignment)
            if (current() && cohort == null) cohort = cachedCohort
        }
        loading = false
    }

    suspend fun refresh() {
        val ownerNpub = w.ownerNpub
        val runtime = model.active
        if (!current() || !unlocked || ownerNpub == null || runtime == null) {
            assignment = null
            cohort = null
            selectedTopicId = null
            assignmentKnown = false
            loading = false
            return
        }
        showCached(runtime, ownerNpub)
        loading = assignment == null && cohort == null && !assignmentKnown
        error = null
        try {
            // Cheap read-only check; a failure never blocks the index the person already has.
            val offered = try { model.typedChiefOfStaffTablesOffer(c, w, WorkspaceBoundary.of(c, w)) } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
            if (current()) tablesProfile = offered
            val loadedAssignment = model.refreshChiefOfStaffAssignment(
                runtime = runtime,
                workspace = w,
                priority = studio.otherstuff.ambulando.core.sync.SyncPriority.VISIBLE,
                verifyAcl = false,
            )
            if (!current()) return
            // No answer (not unlocked yet, gate closed) says nothing about the assignment: keep what is shown.
            if (loadedAssignment == null) return
            val activeAssignment = (loadedAssignment as? AssignmentLoadResult.Ready)?.assignment
            // If the assigned agent or epoch changed, clear prior selected topic immediately.
            if (activeAssignment?.assignedNpub != assignment?.assignedNpub ||
                activeAssignment?.assignmentEpoch != assignment?.assignmentEpoch
            ) {
                selectedTopicId = null
            }
            assignment = activeAssignment
            assignmentKnown = true

            if (activeAssignment != null && activeAssignment.isAssigned) {
                val fresh = model.loadChiefOfStaffCohort(
                    runtime = runtime,
                    workspace = w,
                    assignment = activeAssignment,
                    priority = studio.otherstuff.ambulando.core.sync.SyncPriority.VISIBLE,
                )
                if (!current()) return
                // An unreachable server concludes nothing: the cached index stays (any other answer is a real change of state).
                val unreachable = fresh is CohortLoadResult.IndexUnavailable && fresh.reason == IndexUnavailableReason.UNAVAILABLE
                if (!(unreachable && cohort is CohortLoadResult.Ready)) cohort = fresh
            } else {
                cohort = null
            }
        } catch (e: studio.otherstuff.ambulando.core.sync.WorkspacePaused) {
            // The workspace gate is closed right now; the readiness collector below refreshes once it opens.
            if (current() && assignment == null && cohort == null) error = "Still connecting to this workspace. It will load as soon as it is ready."
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A failed refresh never replaces content already shown; with nothing cached the error is inline with Retry.
            if (current() && assignment == null && cohort == null) {
                error = (e as? ChiefOfStaffError)?.message ?: ConnectionFailure.userMessage(e) ?: "Could not load Chief of Staff topics."
            }
        } finally {
            if (current()) loading = false
        }
    }

    LaunchedEffect(boundaryId, c.id, c.signerNpub, w.id, unlocked, model.chiefOfStaffAssignment?.assignmentRevision) { refresh() }
    // A workspace that was still connecting when this opened refreshes by itself once its read gate is open.
    LaunchedEffect(boundaryId, c.id, c.signerNpub, w.id, unlocked) {
        val runtime = model.active ?: return@LaunchedEffect
        if (!unlocked) return@LaunchedEffect
        runtime.activity.state.map { it.open }.distinctUntilChanged().drop(1).collect { open -> if (open && current()) refresh() }
    }
    LaunchedEffect(boundaryId, c.id, c.signerNpub, w.id, unlocked) {
        if (!unlocked) return@LaunchedEffect
        model.store.changes.stream().collect { changes ->
            val relevant = changes.filter { it.workspaceId == null || it.workspaceId == w.id }
            if (relevant.any { it.table in setOf(StoreTable.ACCESS, StoreTable.WORKSPACES, StoreTable.FILES, StoreTable.CHANNELS) }) {
                // Revoke visible private state immediately; re-read through the existing ACL-checked SyncEngine path.
                if (relevant.any { it.table == StoreTable.ACCESS }) {
                    cohort = null
                    selectedTopicId = null
                }
                kotlinx.coroutines.delay(300)
                if (current()) refresh()
            }
        }
    }


    var pending by remember(boundaryId, unlocked) { mutableStateOf(emptyList<ChiefOfStaffCorrection>()) }
    LaunchedEffect(boundaryId, cohort, savingCorrection, unlocked) {
        val ready = cohort as? CohortLoadResult.Ready
        if (ready == null || !current()) pending = emptyList()
        else if (!savingCorrection) {
            val saved = ChiefOfStaffStore.pendingCorrections(model.store, c.signerNpub, ready)
            if (current()) pending = saved
        }
    }

    fun submitCorrection(correction: ChiefOfStaffCorrection) {
        val ready = cohort as? CohortLoadResult.Ready ?: return
        val curAssignment = assignment ?: return
        val ownerNpub = w.ownerNpub ?: return
        val agentNpub = curAssignment.assignedNpub ?: return
        if (savingCorrection || !current()) return
        val runtime = model.active ?: return
        val session = model.typedSession(runtime.boundary)
        savingCorrection = true
        correctionNotice = null
        scope.launch {
            try {
                val updated = withContext(Dispatchers.IO) {
                    model.towerAPI(c).forTypedSession(model.typedSigner(runtime.boundary), session).appendChiefOfStaffCorrection(
                        workspaceId = w.id,
                        ownerNpub = ownerNpub,
                        appNpub = w.appNpub,
                        viewerNpub = c.signerNpub,
                        agentNpub = agentNpub,
                        assignmentEpoch = ready.assignmentEpoch,
                        correction = correction,
                        store = runtime.store,
                        original = ready,
                        current = {
                            session() && current() && assignment == curAssignment &&
                                (cohort as? CohortLoadResult.Ready)?.channel?.id == ready.channel.id
                        },
                        tablesPackage = chiefOfStaffTablesPackage,
                    )
                }
                if (!current()) return@launch
                cohort = ready.copy(corrections = updated)
                correctionNotice = "Correction saved and will persist across future rebuilds."
                if (correction.kind == "merge_topics" && selectedTopicId == correction.sourceTopicId) {
                    selectedTopicId = correction.targetTopicId
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (current()) {
                    correctionNotice = (e as? ChiefOfStaffError)?.message ?: ConnectionFailure.userMessage(e) ?: "Could not save correction."
                }
            } finally {
                if (current()) savingCorrection = false
            }
        }
    }

    fun openEvidence(ev: ChiefOfStaffEvidence) {
        when (ev.sourceType) {
            "task" -> services.open(WorkRoute.Task(w.id, ev.recordId))
            "doc" -> services.open(WorkRoute.Doc(w.id, ev.recordId))
            "file" -> services.open(WorkRoute.File(w.id, ev.recordId))
            "thread" -> services.open(WorkRoute.Thread(w.id, ev.channelId, ev.recordId))
            "message", "audio_note" -> {
                val tid = ev.threadId
                if (tid != null) services.open(WorkRoute.Thread(w.id, ev.channelId, tid, ev.recordId))
                else services.openMention("message", ev.recordId)
            }
        }
    }

    val chosen = rememberPersonalChief(model)
    val matching = assignment?.takeIf { chosen != null && it.assignedNpub == chosen.npub }
    ChiefOfStaffTopicsContent(
        workspaceLabel = w.label,
        unlocked = unlocked,
        loading = loading,
        assignment = matching,
        cohort = cohort.takeIf { matching != null },
        error = error,
        searchQuery = searchQuery,
        showArchived = showArchived,
        selectedTopicId = selectedTopicId,
        savingCorrection = savingCorrection,
        correctionNotice = correctionNotice,
        viewerNpub = c.signerNpub,
        onSearchChange = { searchQuery = it },
        onShowArchivedChange = { showArchived = it },
        onSelectTopic = { selectedTopicId = it },
        onRefresh = { scope.launch { refresh() } },
        assignmentKnown = assignmentKnown,
        onOpenDm = {
            model.activeEntry?.let { entry ->
                model.act {
                    val dm = model.openChiefOfStaffDirectMessage(entry)
                    services.open(WorkRoute.Channel(w.id, dm.id))
                }
            }
        },
        onOpenEvidence = ::openEvidence,
        onSubmitCorrection = ::submitCorrection,
        pendingCorrections = pending,
        tablesUpdate = tablesProfile?.let { p ->
            ChiefOfStaffTablesUpdate(version = p.version, canApprove = canApproveTables, onReview = model::requestNStackSchema)
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChiefOfStaffTopicsContent(
    workspaceLabel: String,
    unlocked: Boolean,
    loading: Boolean,
    assignment: ChiefOfStaffAssignment?,
    cohort: CohortLoadResult?,
    error: String?,
    searchQuery: String,
    showArchived: Boolean,
    selectedTopicId: String?,
    savingCorrection: Boolean,
    correctionNotice: String?,
    viewerNpub: String,
    onSearchChange: (String) -> Unit,
    onShowArchivedChange: (Boolean) -> Unit,
    onSelectTopic: (String?) -> Unit,
    onRefresh: () -> Unit,
    onOpenDm: () -> Unit,
    onOpenEvidence: (ChiefOfStaffEvidence) -> Unit,
    onSubmitCorrection: (ChiefOfStaffCorrection) -> Unit,
    tablesUpdate: ChiefOfStaffTablesUpdate? = null,
    /** False while the assignment is neither cached nor answered: "No Chief of Staff assigned" is only for a known absence. */
    assignmentKnown: Boolean = true,
    pendingCorrections: List<ChiefOfStaffCorrection> = emptyList(),
) {
    val amb = Amb.colors
    val browsingKey = (cohort as? CohortLoadResult.Ready)?.ontology?.let { "${it.workspaceId}:${it.cohortId}" }
    var browseView by remember(browsingKey) { mutableStateOf(if ((cohort as? CohortLoadResult.Ready)?.ontology?.topics?.none { it.role == "product" } == true) "review" else "tree") }
    var kindFilter by remember(browsingKey) { mutableStateOf<String?>(null) }
    var platformFilter by remember(browsingKey) { mutableStateOf<String?>(null) }
    var recentFirst by remember(browsingKey) { mutableStateOf(false) }
    var expanded by remember(browsingKey) { mutableStateOf(setOf<String>()) }
    if (!unlocked) {
        Box(Modifier.fillMaxSize().padding(16.dp).testTag("chiefOfStaff.locked")) {
            Text("Unlock this workspace to view Chief of Staff topics.", color = amb.mutedForeground)
        }
        return
    }

    if (cohort is CohortLoadResult.Ready && selectedTopicId != null) {
        val applied = remember(cohort.ontology, cohort.corrections) { cohort.applied }
        val topic = applied.topics.firstOrNull { it.id == selectedTopicId }
        if (topic != null) {
            ChiefOfStaffTopicDetail(
                topic = topic,
                allTopics = applied.topics,
                evidence = applied.evidence.filter { it.topicId == topic.id },
                provenanceEvidence = applied.evidence,
                viewerNpub = viewerNpub,
                saving = savingCorrection,
                notice = correctionNotice,
                onBack = { onSelectTopic(null) },
                onSelectTopic = { onSelectTopic(it) },
                onOpenEvidence = onOpenEvidence,
                onSubmitCorrection = onSubmitCorrection,
            )
            return
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp).testTag("chiefOfStaff.screen"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item("header") {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "Chief of Staff",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(workspaceLabel, style = MaterialTheme.typography.labelMedium, color = amb.mutedForeground)
                }
                if (assignment?.isAssigned == true) {
                    TextButton(onClick = onOpenDm, modifier = Modifier.testTag("chiefOfStaff.openDm")) {
                        Text("Message")
                    }
                }
                TextButton(onClick = onRefresh, enabled = !loading, modifier = Modifier.testTag("chiefOfStaff.refresh")) {
                    Text("Refresh")
                }
            }
        }

        if (loading) {
            item("loading") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.padding(4.dp))
                    Text("Loading Chief of Staff state…", modifier = Modifier.testTag("chiefOfStaff.loading"))
                }
            }
        }

        error?.let { err ->
            item("error") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f).testTag("chiefOfStaff.error"))
                    TextButton(onClick = onRefresh, modifier = Modifier.testTag("chiefOfStaff.retry")) { Text("Retry") }
                }
            }
        }

        items(pendingCorrections, key = { "pending-${it.id}" }) { correction ->
            TextButton(enabled = !savingCorrection, onClick = { onSubmitCorrection(correction) }) {
                Text("Retry ${correction.kind.replace('_', ' ')} from ${correction.createdAt}")
            }
        }
        correctionNotice?.let { msg ->
            item("notice") {
                Text(msg, color = amb.primaryText, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("chiefOfStaff.notice"))
            }
        }

        // Not yet known (nothing cached, the server has not answered): say nothing rather than "No Chief of Staff assigned".
        if (!loading && !assignmentKnown && assignment == null) return@LazyColumn

        if (!loading && (assignment == null || !assignment.isAssigned)) {
            item("unassigned") {
                Column(
                    Modifier.fillMaxWidth()
                        .background(amb.card, RoundedCornerShape(Amb.radiusPanel))
                        .border(1.dp, amb.border, RoundedCornerShape(Amb.radiusPanel))
                        .padding(14.dp)
                        .testTag("chiefOfStaff.unassigned"),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("No Chief of Staff assigned", fontWeight = FontWeight.SemiBold)
                    Text(
                        "A workspace manager can assign an existing workspace agent in Manage Workspace → Chief of Staff.",
                        style = MaterialTheme.typography.bodySmall,
                        color = amb.mutedForeground,
                    )
                }
            }
            return@LazyColumn
        }

        if (assignment != null && assignment.isAssigned) {
            item("status") {
                ChiefOfStaffStatusCard(assignment, cohort)
            }
        }

        when (cohort) {
            is CohortLoadResult.Restricted -> {
                item("restricted") {
                    Column(
                        Modifier.fillMaxWidth()
                            .background(amb.card, RoundedCornerShape(Amb.radiusPanel))
                            .border(1.dp, amb.border, RoundedCornerShape(Amb.radiusPanel))
                            .padding(14.dp)
                            .testTag("chiefOfStaff.restricted"),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("Private topic index", fontWeight = FontWeight.SemiBold)
                        Text(
                            "The workspace topic ontology is private to the workspace owner and the assigned Chief of Staff so private sources are never exposed workspace-wide. You can still message the Chief of Staff directly.",
                            style = MaterialTheme.typography.bodySmall,
                            color = amb.mutedForeground,
                        )
                    }
                }
            }
            is CohortLoadResult.IndexUnavailable -> {
                item("indexUnavailable") {
                    if (cohort.reason == IndexUnavailableReason.NEEDS_APPROVAL && tablesUpdate != null) {
                        ChiefOfStaffTablesUpdateCard(tablesUpdate)
                    } else {
                        ChiefOfStaffIndexUnavailableCard(cohort, onRetry = onRefresh, retrying = loading)
                    }
                }
            }
            is CohortLoadResult.PendingSetup -> {
                item("pending") {
                    Column(
                        Modifier.fillMaxWidth()
                            .background(amb.card, RoundedCornerShape(Amb.radiusPanel))
                            .border(1.dp, amb.border, RoundedCornerShape(Amb.radiusPanel))
                            .padding(14.dp)
                            .testTag("chiefOfStaff.pendingSetup"),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("Assigned · Index setup pending", fontWeight = FontWeight.SemiBold)
                        Text(
                            "This workspace has an assigned Chief of Staff (epoch ${cohort.assignmentEpoch}), but the scheduled background index has not been provisioned or run on the agent host yet.",
                            style = MaterialTheme.typography.bodySmall,
                            color = amb.mutedForeground,
                        )
                    }
                }
            }
            is CohortLoadResult.Ready -> {
                val applied = cohort.applied
                val hierarchy = ChiefOfStaffHierarchy(applied.topics)
                val filtered = hierarchy.matches(applied.evidence, searchQuery, kindFilter, platformFilter, showArchived)
                val flat = searchQuery.isNotBlank() || kindFilter != null || platformFilter != null
                val rows = hierarchy.rows(filtered, browseView, expanded, flat, recentFirst)
                val evidenceCounts = applied.evidence.groupingBy { it.topicId }.eachCount()

                item("search") {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = onSearchChange,
                            label = { Text("Search topics, aliases, or evidence") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().testTag("chiefOfStaff.search"),
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("tree" to "Products", "aims" to "Lasting aims", "review" to "Unplaced / review").forEach { (value, label) ->
                                OutlinedButton(onClick = { browseView = value }, modifier = Modifier.testTag("chiefOfStaff.view.$value").semantics { selected = browseView == value }) {
                                    Text(if (browseView == value) "✓ $label" else label)
                                }
                            }
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            TopicFilter("Kind", kindFilter, applied.topics.map { ChiefOfStaffHierarchy.normalizedRole(it) }.distinct().sortedBy { ChiefOfStaffHierarchy.roleLabel(it) }, { kindFilter = it }, valueLabel = { ChiefOfStaffHierarchy.roleLabel(it) })
                            TopicFilter("Platform", platformFilter, listOf("") + applied.topics.flatMap { ChiefOfStaffHierarchy.platforms(it) }.distinct().sorted(), { platformFilter = it })
                            TextButton(onClick = { recentFirst = !recentFirst }, modifier = Modifier.testTag("chiefOfStaff.sort")) {
                                Text(if (recentFirst) "Sort: meaningful activity" else "Sort: name")
                            }
                        }
                        if (!cohort.ontology.hasCorrectionReplay) {
                            Text("Restoring removed evidence may need an index refresh.", style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
                        }
                        if (applied.topics.any { it.role == "review" || it.role !in ChiefOfStaffHierarchy.ROLES }) {
                            Text("Unclassified topics remain in Unplaced / review until a classified snapshot arrives. Search includes their evidence.", style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
                        }
                        if (flat) Text("${filtered.size} matches · all paths", style = MaterialTheme.typography.labelSmall)
                        else Text(if (browseView == "aims") "Continuing aims and their contribution links. These are not Goal records." else if (browseView == "review") "Uncertain classifications and unavailable parent paths." else "Expand a product or capability. Activities stay folded beneath their subject.", style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = showArchived,
                                onCheckedChange = onShowArchivedChange,
                                modifier = Modifier.testTag("chiefOfStaff.showArchived"),
                            )
                            Text("Show archived topics", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }

                if (rows.isEmpty()) {
                    item("emptyTopics") {
                        Text(
                            if (searchQuery.isBlank()) "No subjects in this view. Try Unplaced / review or clear the filters." else "No topics match “$searchQuery”.",
                            style = MaterialTheme.typography.bodySmall,
                            color = amb.mutedForeground,
                            modifier = Modifier.testTag("chiefOfStaff.emptyTopics"),
                        )
                    }
                } else {
                    items(rows, key = { it.key }) { row ->
                        val topic = row.topic
                        Column(
                            Modifier.fillMaxWidth().padding(start = (minOf(row.depth, 4) * 12).dp)
                                .background(amb.card, RoundedCornerShape(Amb.radiusPanel))
                                .border(1.dp, amb.border, RoundedCornerShape(Amb.radiusPanel))
                                .padding(10.dp)
                                .testTag("chiefOfStaff.topic.${row.key}"),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                if (row.expandable) {
                                    IconButton(
                                        onClick = { expanded = if (row.key in expanded) expanded - row.key else expanded + row.key },
                                        modifier = Modifier.testTag("chiefOfStaff.expand.${row.key}").semantics {
                                            stateDescription = if (row.key in expanded) "Expanded" else "Collapsed"
                                        },
                                    ) {
                                        Icon(
                                            if (row.key in expanded) Icons.Default.KeyboardArrowDown else Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                            contentDescription = "${if (row.key in expanded) "Collapse" else "Expand"} ${row.label}",
                                        )
                                    }
                                }
                                if (topic != null) {
                                    Column(
                                        Modifier.weight(1f).clickable(role = Role.Button) { onSelectTopic(topic.id) }.padding(vertical = 6.dp),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Text(topic.name, fontWeight = FontWeight.SemiBold)
                                        Text("${ChiefOfStaffHierarchy.roleLabel(topic)} · ${ChiefOfStaffHierarchy.authority(topic.classification)}", style = MaterialTheme.typography.labelSmall, color = amb.primaryText)
                                    }
                                } else Text("Activities", style = MaterialTheme.typography.labelMedium)
                            }
                            if (topic != null) {
                                if (row.depth > 0 || flat) Text(hierarchy.path(topic), style = MaterialTheme.typography.labelSmall, color = amb.mutedForeground)
                                hierarchy.problem(topic)?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = amb.mutedForeground) }
                                if (topic.description.isNotBlank()) Text(topic.description, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                val count = evidenceCounts[topic.id] ?: 0
                                if (count > 0) Text("$count evidence link${if (count == 1) "" else "s"}", style = MaterialTheme.typography.labelSmall, color = amb.mutedForeground)
                                if (recentFirst) Text(topic.meaningfulActivityAt?.let { "Meaningful activity: $it" } ?: "Meaningful activity unknown", style = MaterialTheme.typography.labelSmall)
                                if (topic.archived) Text("Archived", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
            null -> {}
        }
    }
}

internal fun indexUnavailableTitle(reason: IndexUnavailableReason): String = when (reason) {
    IndexUnavailableReason.NEEDS_APPROVAL -> "needs a one-time update"
    IndexUnavailableReason.NOT_INSTALLED -> "not installed on this workspace"
    IndexUnavailableReason.UNSUPPORTED -> "this app version cannot read this workspace's data model"
    IndexUnavailableReason.NOT_MIGRATED -> "migration to tables not finished"
    IndexUnavailableReason.UNAVAILABLE -> "could not be reached"
}

internal fun indexUnavailableDetail(reason: IndexUnavailableReason): String = when (reason) {
    IndexUnavailableReason.NEEDS_APPROVAL -> "The workspace owner must approve the Chief of Staff tables in Manage Workspace > NStack Schema."
    IndexUnavailableReason.NOT_INSTALLED -> "The workspace has not installed the Ambulando data model the topic index lives in. A workspace manager can set it up."
    IndexUnavailableReason.UNSUPPORTED -> "Update Ambulando to read this workspace's topic index."
    IndexUnavailableReason.NOT_MIGRATED -> "The Chief of Staff's old index was not fully moved into the tables. Ask the workspace operator to finish the one-time migration."
    IndexUnavailableReason.UNAVAILABLE -> "The topic index is stored only in private NStack tables, and they could not be read right now. Nothing older is shown instead."
}

/** The topic index lives only in the NStack tables, so when they cannot be read this says why and offers Retry; it never shows an older snapshot. */
@Composable
internal fun ChiefOfStaffIndexUnavailableCard(state: CohortLoadResult.IndexUnavailable, onRetry: () -> Unit, retrying: Boolean) {
    val amb = Amb.colors
    Column(
        Modifier.fillMaxWidth()
            .background(amb.card, RoundedCornerShape(Amb.radiusPanel))
            .border(1.dp, amb.border, RoundedCornerShape(Amb.radiusPanel))
            .padding(14.dp)
            .testTag("chiefOfStaff.indexUnavailable"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("Topic index unavailable", fontWeight = FontWeight.SemiBold)
        Text(indexUnavailableDetail(state.reason), style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground, modifier = Modifier.testTag("chiefOfStaff.indexUnavailableReason"))
        state.code?.let { Text("Reason code: $it", style = MaterialTheme.typography.labelSmall, color = amb.mutedForeground) }
        TextButton(onClick = onRetry, enabled = !retrying, modifier = Modifier.testTag("chiefOfStaff.retryIndex")) { Text("Retry") }
    }
}

/** The one-time update that moves the topic index into private tables. It is reviewed and approved on Manage Workspace > NStack Schema. */
internal data class ChiefOfStaffTablesUpdate(
    val version: Long,
    val canApprove: Boolean,
    val onReview: () -> Unit = {},
)

@Composable
internal fun ChiefOfStaffTablesUpdateCard(update: ChiefOfStaffTablesUpdate) {
    val amb = Amb.colors
    Column(
        Modifier.fillMaxWidth()
            .background(amb.warningBackground, RoundedCornerShape(Amb.radiusPanel))
            .padding(12.dp)
            .testTag("chiefOfStaff.tablesUpdate"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text("The topic index needs a one-time update", fontWeight = FontWeight.SemiBold, color = amb.warning)
        if (update.canApprove) {
            Text("The Chief of Staff topic index lives in private tables, which this workspace has not installed yet. Until the owner approves, the topic index is unavailable.", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = update.onReview, modifier = Modifier.testTag("chiefOfStaff.reviewTablesUpdate")) { Text("Review in NStack Schema") }
        } else {
            Text("The workspace owner must review and approve this update. Until then the topic index is unavailable.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("chiefOfStaff.ownerMustReview"))
        }
    }
}

@Composable
private fun ChiefOfStaffStatusCard(assignment: ChiefOfStaffAssignment, cohort: CohortLoadResult?) {
    val amb = Amb.colors
    val label = assignment.assignedDisplayName?.takeIf { it.isNotBlank() } ?: shortLabel(assignment.assignedNpub!!)
    Column(
        Modifier.fillMaxWidth()
            .background(amb.card, RoundedCornerShape(Amb.radiusPanel))
            .border(1.dp, amb.border, RoundedCornerShape(Amb.radiusPanel))
            .padding(12.dp)
            .testTag("chiefOfStaff.statusCard"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text("Assigned: $label", fontWeight = FontWeight.SemiBold)
        Text("Revision ${assignment.assignmentRevision} · Epoch ${assignment.assignmentEpoch}", style = MaterialTheme.typography.labelSmall, color = amb.mutedForeground)
        if (cohort is CohortLoadResult.Ready) {
            val s: ChiefOfStaffJobStatus = cohort.jobStatus
            Text(
                "Job status: ${scheduleStateLabel(s.scheduleState)}" + (s.cronExpression?.let { " ($it)" } ?: ""),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("chiefOfStaff.jobState"),
            )
            s.lastSuccessAt?.let {
                Text("Last indexed: $it", style = MaterialTheme.typography.labelSmall, color = amb.mutedForeground)
            }
            s.lastError?.let {
                Text("Last error: $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("chiefOfStaff.jobError"))
            }
            if (s.coverage.unsupportedInputs.isNotEmpty()) {
                Text(
                    "Unsupported inputs skipped: ${s.coverage.unsupportedInputs.size}",
                    style = MaterialTheme.typography.labelSmall,
                    color = amb.mutedForeground,
                )
            }
        }
        // Only a viewer who can read the index (the owner or the assigned Chief of Staff) is told it is private to them.
        if (cohort is CohortLoadResult.Ready) {
            Text(
                CHIEF_OF_STAFF_PRIVATE_LABEL,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.testTag("chiefOfStaff.privateLabel"),
            )
        }
        Text(
            chiefOfStaffStorageLabel(),
            style = MaterialTheme.typography.labelSmall,
            color = amb.mutedForeground,
            modifier = Modifier.testTag("chiefOfStaff.storageLabel"),
        )
    }
}

/** Access control, stated plainly: only the owner and the assigned Chief of Staff can read the index, whatever channels it drew from. */
internal const val CHIEF_OF_STAFF_PRIVATE_LABEL = "Private: you and your Chief of Staff"

/** Where the index lives, never claiming more than is true: access is limited, the content is not end-to-end encrypted. */
internal fun chiefOfStaffStorageLabel(): String =
    "Storage: private NStack tables for this workspace (plaintext, readable by the NStack operator; encryption deferred)."

@Composable
private fun ChiefOfStaffTopicDetail(
    topic: ChiefOfStaffTopic,
    allTopics: List<ChiefOfStaffTopic>,
    evidence: List<ChiefOfStaffEvidence>,
    provenanceEvidence: List<ChiefOfStaffEvidence>,
    viewerNpub: String,
    saving: Boolean,
    notice: String?,
    onBack: () -> Unit,
    onSelectTopic: (String) -> Unit,
    onOpenEvidence: (ChiefOfStaffEvidence) -> Unit,
    onSubmitCorrection: (ChiefOfStaffCorrection) -> Unit,
) {
    val amb = Amb.colors
    var showRename by remember(topic.id) { mutableStateOf(false) }
    var renameText by remember(topic.id, topic.name) { mutableStateOf(topic.name) }
    var showMerge by remember(topic.id) { mutableStateOf(false) }
    var mergeTargetId by remember(topic.id) { mutableStateOf<String?>(null) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp).testTag("chiefOfStaff.topicDetail"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        TextButton(onClick = onBack, modifier = Modifier.testTag("chiefOfStaff.detail.back")) { Text("Back to topics") }
        Text(topic.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
        Text(
            "${ChiefOfStaffHierarchy.roleLabel(topic)} · ${ChiefOfStaffHierarchy.authority(topic.classification)}" +
                (if (topic.sourceOrigin == "corrected") " · Edited" else "") + (if (topic.archived) " · Archived" else ""),
            style = MaterialTheme.typography.labelMedium,
            color = amb.mutedForeground,
        )
        if (topic.description.isNotBlank()) {
            Text(topic.description, style = MaterialTheme.typography.bodyMedium)
        }
        if (topic.aliases.isNotEmpty()) {
            Text("Aliases: ${topic.aliases.joinToString(", ")}", style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
        }
        if (topic.keywords.isNotEmpty()) {
            // Words someone would use to ask about this topic; the owner's own words are marked so it is clear they are never replaced.
            Text(
                "Keywords: " + topic.keywords.joinToString(", ") { if (it.ownerCorrected) "${it.keyword} (yours)" else it.keyword },
                style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground, modifier = Modifier.testTag("chiefOfStaff.topic.keywords"),
            )
        }
        val hierarchy = ChiefOfStaffHierarchy(allTopics)
        Text(hierarchy.path(topic), style = MaterialTheme.typography.bodySmall)
        hierarchy.problem(topic)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        topic.classification.string("rationale")?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        Text("Platform: ${ChiefOfStaffHierarchy.platforms(topic).joinToString().ifBlank { "Unspecified" }}", style = MaterialTheme.typography.bodySmall)
        Text("Lifecycle: ${topic.facets.string("lifecycle")?.takeIf { it in setOf("unknown", "active", "paused", "completed", "archived") } ?: "unknown"} · Priority: ${topic.facets.string("priority")?.takeIf { it in setOf("unknown", "low", "normal", "high", "urgent") } ?: "unknown"}", style = MaterialTheme.typography.bodySmall)
        Text(topic.meaningfulActivityAt?.let { "Meaningful activity: $it" } ?: "Meaningful activity unknown", style = MaterialTheme.typography.bodySmall)
        TopicProvenance(topic.classification, provenanceEvidence, onOpenEvidence)
        topic.raw.obj("broader_provenance")?.takeIf { topic.broaderTopicId != null }?.let {
            Text("Home · ${ChiefOfStaffHierarchy.authority(it)}", style = MaterialTheme.typography.labelMedium)
            TopicProvenance(it, provenanceEvidence, onOpenEvidence)
        }
        listOf("Purpose" to topic.purpose, "Outcome" to topic.outcome, "Scope" to topic.boundaries).forEach { (label, value) ->
            if (value.isNotBlank()) Text("$label: $value", style = MaterialTheme.typography.bodySmall)
        }
        topic.raw.obj("facet_provenance")?.let { facets ->
            listOf("platforms", "lifecycle", "priority").forEach { key ->
                val assessed = if (key == "platforms") ChiefOfStaffHierarchy.platforms(topic).isNotEmpty()
                    else topic.facets.string(key)?.let { it != "unknown" } == true
                facets.obj(key)?.takeIf { assessed }?.let { provenance ->
                    Text("${key.replaceFirstChar { it.uppercase() }} · ${ChiefOfStaffHierarchy.authority(provenance)}", style = MaterialTheme.typography.labelSmall)
                    TopicProvenance(provenance, provenanceEvidence, onOpenEvidence)
                }
            }
        }
        val outgoing = topic.relationships.map { topic to it }
        val incoming = allTopics.filter { it.id != topic.id }.flatMap { source -> source.relationships.filter { it.string("target_topic_id") == topic.id }.map { source to it } }
        (outgoing + incoming).forEach { (source, relationship) ->
            val target = allTopics.firstOrNull { it.id == relationship.string("target_topic_id") }
            val other = if (source.id == topic.id) target else source
            val type = relationship.string("type")
            Text("${if (type == "contributes_to") { if (source.id == topic.id) "Contributes to" else "Contribution from" } else if (type == "related") "Related" else "Relationship needs review"} · ${ChiefOfStaffHierarchy.authority(relationship)}", style = MaterialTheme.typography.labelMedium)
            if (other != null) TextButton(onClick = { onSelectTopic(other.id) }) { Text(other.name) }
            else Text("Linked topic unavailable", style = MaterialTheme.typography.bodySmall)
            TopicProvenance(relationship, provenanceEvidence, onOpenEvidence)
        }
        notice?.let { Text(it, color = amb.primaryText, style = MaterialTheme.typography.bodySmall) }

        // Durable correction actions
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { renameText = topic.name; showRename = true },
                enabled = !saving,
                modifier = Modifier.testTag("chiefOfStaff.action.rename"),
            ) { Text("Rename") }
            val mergeCandidates = allTopics.filter { it.id != topic.id && !it.archived }
            OutlinedButton(
                onClick = { mergeTargetId = mergeCandidates.firstOrNull()?.id; showMerge = true },
                enabled = !saving && mergeCandidates.isNotEmpty(),
                modifier = Modifier.testTag("chiefOfStaff.action.merge"),
            ) { Text("Merge") }
            OutlinedButton(
                onClick = {
                    onSubmitCorrection(
                        ChiefOfStaffCorrection(
                            kind = "archive_topic",
                            createdByNpub = viewerNpub,
                            createdAt = Instant.now().toString(),
                            topicId = topic.id,
                            archived = !topic.archived,
                        ),
                    )
                },
                enabled = !saving,
                modifier = Modifier.testTag("chiefOfStaff.action.archive"),
            ) { Text(if (topic.archived) "Unarchive" else "Archive") }
        }

        HorizontalDivider()
        Text("Supporting evidence (${evidence.size})", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        if (evidence.isEmpty()) {
            Text("No active evidence links for this topic.", style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
        }
        for (ev in evidence) {
            Column(
                Modifier.fillMaxWidth()
                    .background(amb.card, RoundedCornerShape(Amb.radiusPanel))
                    .border(1.dp, amb.border, RoundedCornerShape(Amb.radiusPanel))
                    .padding(12.dp)
                    .testTag("chiefOfStaff.evidence.${ev.recordId}"),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(ev.sourceType.uppercase(), style = MaterialTheme.typography.labelSmall, color = amb.primaryText, fontWeight = FontWeight.SemiBold)
                    if (ev.pinned) Text("Pinned", style = MaterialTheme.typography.labelSmall, color = amb.primaryText)
                    if (ev.status != "active") Text(ev.status, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                }
                Text(
                    ev.sourceTitle.ifBlank { "${ev.sourceType} ${ev.recordId.take(8)}" },
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.clickable { onOpenEvidence(ev) }.testTag("chiefOfStaff.evidence.open.${ev.recordId}"),
                )
                if (ev.explanation.isNotBlank()) {
                    Text(ev.explanation, style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = { onOpenEvidence(ev) },
                        modifier = Modifier.testTag("chiefOfStaff.evidence.drill.${ev.recordId}"),
                    ) { Text("Open source") }
                    if (!ev.pinned) {
                        TextButton(
                            onClick = {
                                onSubmitCorrection(
                                    ChiefOfStaffCorrection(
                                        kind = "pin_evidence",
                                        createdByNpub = viewerNpub,
                                        createdAt = Instant.now().toString(),
                                        topicId = topic.id,
                                        sourceType = ev.sourceType,
                                        recordId = ev.recordId,
                                    ),
                                )
                            },
                            enabled = !saving,
                            modifier = Modifier.testTag("chiefOfStaff.evidence.pin.${ev.recordId}"),
                        ) { Text("Pin") }
                    }
                    TextButton(
                        onClick = {
                            onSubmitCorrection(
                                ChiefOfStaffCorrection(
                                    kind = "reject_evidence",
                                    createdByNpub = viewerNpub,
                                    createdAt = Instant.now().toString(),
                                    topicId = topic.id,
                                    sourceType = ev.sourceType,
                                    recordId = ev.recordId,
                                ),
                            )
                        },
                        enabled = !saving,
                        modifier = Modifier.testTag("chiefOfStaff.evidence.reject.${ev.recordId}"),
                    ) { Text("Wrong evidence", color = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }

    if (showRename) {
        AlertDialog(
            onDismissRequest = { showRename = false },
            title = { Text("Rename topic") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    label = { Text("Topic name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("chiefOfStaff.rename.input"),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val trimmed = renameText.trim()
                        showRename = false
                        if (trimmed.isNotEmpty() && trimmed != topic.name) {
                            onSubmitCorrection(
                                ChiefOfStaffCorrection(
                                    kind = "rename",
                                    createdByNpub = viewerNpub,
                                    createdAt = Instant.now().toString(),
                                    topicId = topic.id,
                                    name = trimmed,
                                ),
                            )
                        }
                    },
                    enabled = renameText.isNotBlank(),
                    modifier = Modifier.testTag("chiefOfStaff.rename.confirm"),
                ) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showRename = false }) { Text("Cancel") } },
        )
    }

    if (showMerge) {
        val candidates = allTopics.filter { it.id != topic.id && !it.archived }
        AlertDialog(
            onDismissRequest = { showMerge = false },
            title = { Text("Merge “${topic.name}” into…") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (cand in candidates) {
                        Row(
                            Modifier.fillMaxWidth().clickable { mergeTargetId = cand.id }.padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = mergeTargetId == cand.id, onClick = { mergeTargetId = cand.id })
                            Text(cand.name, modifier = Modifier.padding(start = 6.dp))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val target = mergeTargetId
                        showMerge = false
                        if (target != null && target != topic.id) {
                            onSubmitCorrection(
                                ChiefOfStaffCorrection(
                                    kind = "merge_topics",
                                    createdByNpub = viewerNpub,
                                    createdAt = Instant.now().toString(),
                                    sourceTopicId = topic.id,
                                    targetTopicId = target,
                                ),
                            )
                        }
                    },
                    enabled = mergeTargetId != null,
                    modifier = Modifier.testTag("chiefOfStaff.merge.confirm"),
                ) { Text("Merge") }
            },
            dismissButton = { TextButton(onClick = { showMerge = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun TopicFilter(label: String, selected: String?, values: List<String>, onSelect: (String?) -> Unit, valueLabel: (String) -> String = { it.ifBlank { "Unspecified" } }) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.testTag("chiefOfStaff.filter.$label")) { Text("$label: ${selected?.let(valueLabel) ?: "All"}") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text("All") }, onClick = { onSelect(null); open = false })
            values.forEach { value -> DropdownMenuItem(text = { Text(valueLabel(value)) }, onClick = { onSelect(value); open = false }) }
        }
    }
}

@Composable
private fun TopicProvenance(provenance: JsonObject, evidence: List<ChiefOfStaffEvidence>, onOpen: (ChiefOfStaffEvidence) -> Unit) {
    val refs = provenance["source_refs"] as? kotlinx.serialization.json.JsonArray
    if (refs.isNullOrEmpty()) {
        Text("Supporting source not supplied", style = MaterialTheme.typography.labelSmall)
    } else {
        refs.forEach { ref ->
            val source = ref as? JsonObject
            val type = source?.string("source_type")
            val id = lowerUUID(source?.string("record_id"))
            val existing = evidence.firstOrNull { it.sourceType == type && it.recordId == id }
            if (type in studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffContract.SOURCE_TYPES && id != null) {
                val ev = existing ?: ChiefOfStaffEvidence("provenance:$id", "", type!!, id,
                    channelId = lowerUUID(source?.string("channel_id")), threadId = lowerUUID(source?.string("thread_id")),
                    sourceRevision = source?.string("source_revision"))
                TextButton(onClick = { onOpen(ev) }) { Text(existing?.sourceTitle?.ifBlank { null } ?: "Open supporting ${type?.replace('_', ' ')}") }
                source?.string("source_revision")?.let { Text("Source revision $it", style = MaterialTheme.typography.labelSmall) }
            } else Text("Supporting source unavailable in this client", style = MaterialTheme.typography.labelSmall)
        }
    }
}
