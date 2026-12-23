package studio.otherstuff.ambulando.app

import kotlinx.coroutines.launch
import studio.otherstuff.ambulando.app.ui.nav.LocalAppServices
import studio.otherstuff.ambulando.app.ui.nav.WorkRoute
import studio.otherstuff.ambulando.core.routines.RoutineTestRunResult
import studio.otherstuff.ambulando.core.routines.routineLink
import studio.otherstuff.ambulando.core.store.routinePostCandidates
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import studio.otherstuff.ambulando.app.ui.nav.ScreenScope
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.Button
import studio.otherstuff.ambulando.app.ui.theme.IconButton
import studio.otherstuff.ambulando.app.ui.theme.Notice
import studio.otherstuff.ambulando.app.ui.theme.NoticeTone
import studio.otherstuff.ambulando.app.ui.theme.OutlinedButton
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import studio.otherstuff.ambulando.app.ui.theme.ambCard
import studio.otherstuff.ambulando.core.agentconfig.AgentConfigProfile
import studio.otherstuff.ambulando.core.agentconfig.AgentConfigStore
import studio.otherstuff.ambulando.core.appdata.TypedWrite
import studio.otherstuff.ambulando.core.routines.RoutineAssignment
import studio.otherstuff.ambulando.core.routines.RoutineClient
import studio.otherstuff.ambulando.core.routines.RoutineTriggerConsent
import studio.otherstuff.ambulando.core.routines.RoutineClientException
import studio.otherstuff.ambulando.core.routines.RoutineCodecException
import studio.otherstuff.ambulando.core.routines.RoutineDraft
import studio.otherstuff.ambulando.core.routines.RoutineLibrary
import studio.otherstuff.ambulando.core.routines.RoutinePlanResult
import studio.otherstuff.ambulando.core.routines.RoutineProfileStatus
import studio.otherstuff.ambulando.core.routines.RoutineProposal
import studio.otherstuff.ambulando.core.routines.RoutineRecord
import studio.otherstuff.ambulando.core.routines.RoutineReadiness
import studio.otherstuff.ambulando.core.routines.RoutineReference
import studio.otherstuff.ambulando.core.routines.RoutineRunRecord
import studio.otherstuff.ambulando.core.routines.RoutineSchedule
import studio.otherstuff.ambulando.core.routines.RoutineStepDraft
import studio.otherstuff.ambulando.core.routines.RoutineStepResultRecord
import studio.otherstuff.ambulando.core.routines.RoutineStepKind
import studio.otherstuff.ambulando.core.routines.RoutineStepPreview
import studio.otherstuff.ambulando.core.transport.bool
import studio.otherstuff.ambulando.core.routines.RoutineLink
import studio.otherstuff.ambulando.core.routines.RoutineStore
import studio.otherstuff.ambulando.core.routines.pinContext
import studio.otherstuff.ambulando.core.routines.terminals
import kotlinx.serialization.json.JsonPrimitive
import studio.otherstuff.ambulando.core.routines.RoutineValidator
import studio.otherstuff.ambulando.core.store.ConnectionRecord
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.store.ScreenInvalidation
import studio.otherstuff.ambulando.core.store.directoryMembers
import studio.otherstuff.ambulando.core.store.liveQuery
import studio.otherstuff.ambulando.core.transport.ConnectionFailure
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.transport.WorkspaceRecord
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import java.time.ZoneId
import java.util.UUID

/** The exact boundary a Routines action runs in, captured before any suspension so a workspace switch cannot redirect it. */
private class RoutinesBoundary(
    val connection: ConnectionRecord,
    val workspace: WorkspaceRecord,
    val boundary: WorkspaceBoundary,
    val store: LocalStore,
)

internal data class RoutineAgentOption(val npub: String, val label: String)

private data class RoutinesSnapshot(
    val library: RoutineLibrary? = null,
    val savedDraft: RoutineDraft? = null,
    val agents: List<RoutineAgentOption> = emptyList(),
)

private sealed interface RoutinesMode {
    data object List : RoutinesMode
    data class Detail(val routineId: String) : RoutinesMode
    data object Builder : RoutinesMode
}

private fun RoutinesBoundary.client(model: AppModel): RoutineClient {
    val tower = TowerClient(TowerOrigin(boundary.origin), model.coreSetupTransport(), model.typedSigner(boundary)).guardedBy(model.typedSession(boundary))
    return RoutineClient(tower, boundary.workspaceId, boundary.appNpub, boundary.signerNpub)
}

/**
 * Signs consent for exactly the assignment just made (`routine_trigger_consents`), as the workspace owner or as a current
 * member the owner delegated agent settings to, who did not write that edition. Requester and owner come from verified
 * local state; the assigned Mac checks every rule again. The assignment stands whatever happens here, and the outcome is
 * shown as it is: when consent isn't applied, the Mac still needs its local enable.
 */
private suspend fun RoutinesBoundary.consent(model: AppModel, assignment: RoutineAssignment, editionAuthorActorId: String, viewerActorId: String?): RoutineTriggerConsent.Outcome {
    val profile = AgentConfigProfile.bundled ?: return RoutineTriggerConsent.Outcome.NotApplied("not_bundled")
    val local = AgentConfigStore.load(store, AgentConfigStore.key(boundary))
    // Known not to have the agent settings storage (still v6, or encrypted): the local enable is the path, nothing is signed.
    local.availability?.takeIf { it != "ready" }?.let { return RoutineTriggerConsent.Outcome.NotApplied(it) }
    val owner = workspace.ownerNpub
    val isOwner = owner != null && boundary.signerNpub == owner
    val requester = RoutineTriggerConsent.Requester(
        signerNpub = boundary.signerNpub,
        selfActorId = local.selfActorId ?: viewerActorId,
        ownerNpub = owner,
        // The owner's own verified actor id stands in until agent settings have synced once.
        ownerActorId = local.ownerActorId ?: viewerActorId?.takeIf { isOwner },
        selfIsDelegate = local.selfIsDelegate,
        memberActorIds = local.members.map { it.actorId }.toSet().takeIf { it.isNotEmpty() },
    )
    RoutineTriggerConsent.refusal(requester, editionAuthorActorId)?.let { return RoutineTriggerConsent.Outcome.NotApplied(it) }
    val signer = model.typedSigner(boundary)
    val tower = TowerClient(TowerOrigin(boundary.origin), model.coreSetupTransport(), signer).guardedBy(model.typedSession(boundary))
    return try {
        RoutineTriggerConsent.write(tower, profile, boundary.workspaceId, boundary.appNpub, requester, editionAuthorActorId, signer, assignment,
            UUID.randomUUID().toString(), UUID.randomUUID().toString())
    } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
        RoutineTriggerConsent.Outcome.NotApplied((e as? studio.otherstuff.ambulando.core.appdata.TypedInboxTablesException)?.code ?: "unreachable")
    }
}

/** The notice after an assignment: the assignment itself, then exactly what happened to its signed consent. */
internal fun assignmentNotice(versionNo: Int, scheduled: Boolean, consent: RoutineTriggerConsent.Outcome?): Pair<NoticeTone, String> {
    val assigned = "Version $versionNo assigned."
    if (!scheduled) return NoticeTone.SUCCESS to "Version $versionNo assigned to its Routine device."
    val enableOnMac = "On the Routine Mac open this Routine and choose Run on this Mac › Enable Agent Host schedule."
    return when (consent) {
        RoutineTriggerConsent.Outcome.Signed, RoutineTriggerConsent.Outcome.AlreadySigned ->
            NoticeTone.SUCCESS to "$assigned Your signed consent lets the Routine Mac run its schedule without enabling it there; the Mac still checks each run."
        is RoutineTriggerConsent.Outcome.NotApplied -> when (consent.code) {
            // Storage 6 or no agent settings update: the existing local enable is the expected path, not a failure.
            "not_bundled", "needs_schema_update", "encrypted_workspace" -> NoticeTone.SUCCESS to "$assigned Next, ${enableOnMac.replaceFirstChar { it.lowercase() }}"
            "self_authorisation" -> NoticeTone.WARNING to "$assigned You wrote this version, so your consent can't enable its schedule. $enableOnMac"
            "not_authorised", "not_member" -> NoticeTone.WARNING to "$assigned Only the owner or their authorised delegate can sign consent. $enableOnMac"
            else -> NoticeTone.WARNING to "$assigned Signed consent wasn't saved (${consent.code}), so the schedule isn't enabled yet. $enableOnMac"
        }
        null -> NoticeTone.SUCCESS to "$assigned Next, ${enableOnMac.replaceFirstChar { it.lowercase() }}"
    }
}

private fun routineMessage(e: Exception): String = when (e) {
    is RoutineClientException -> when (e.code) {
        "routine_schema_upgrade_required" -> "This workspace needs the Routines schema update. Review it in NStack Schema."
        "standard_workspace_required" -> "Routines are available in standard (unencrypted) workspaces."
        "channel_unavailable" -> "Channel access changed. Choose a writable channel and try again."
        "routine_conflict", "row_version_conflict", "version_conflict", "routine_archived" ->
            "This Routine changed or was deleted. Refresh and review it before trying again."
        "forbidden", "permission_denied", "http_403" -> "You don’t have permission to change this Routine."
        "assignment_changed" -> "The device assignment changed. Refresh before replacing it."
        "live_lease" -> "The current version is running right now. Try again when the run finishes."
        "write_unconfirmed", "decision_unconfirmed", "assignment_unconfirmed" -> "NStack did not confirm the change. Refresh before trying again."
        else -> "Routine action failed (${e.code})."
    }
    is RoutineCodecException -> e.message ?: "This Routine is not valid (${e.code})."
    else -> ConnectionFailure.userMessage(e) ?: "Routine action failed."
}

/**
 * Native Routines: library, detail with run history and per-step results, and the visual builder. Cached state draws
 * on the first frame from the workspace partition; the network refresh only replaces it. Saves write the canonical v6
 * batch; execution stays with the enrolled Routine device.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RoutinesScreen(model: AppModel, screen: ScreenScope, routineId: String?, link: RoutineLink? = null, action: String? = null) {
    val services = LocalAppServices.current
    val activeEntry = model.activeEntry
    val activeRuntime = model.active
    val activeBoundaryId = model.activeBoundaryId
    val captured = remember(screen.workspaceId, activeEntry, activeRuntime, activeBoundaryId) {
        val entry = activeEntry ?: return@remember null
        val runtime = activeRuntime ?: return@remember null
        if (entry.workspace.id != screen.workspaceId) return@remember null
        val boundary = WorkspaceBoundary.of(entry.connection, entry.workspace)
        if (activeBoundaryId != boundary.id || runtime.boundary != boundary) return@remember null
        RoutinesBoundary(entry.connection, entry.workspace, boundary, runtime.store)
    }
    val contextForRuns = LocalContext.current.applicationContext
    val key = captured?.boundary?.id
    var target by remember(key, link, action) { mutableStateOf(link) }
    var mode by remember(key, routineId, link, action) { mutableStateOf<RoutinesMode>(routineId?.let { RoutinesMode.Detail(it) } ?: RoutinesMode.List) }
    var status by remember(key) { mutableStateOf<RoutineProfileStatus?>(null) }
    var verifiedRefresh by remember(key, link, action) { mutableStateOf(false) }
    var refreshing by remember(key) { mutableStateOf(false) }
    var working by remember(key) { mutableStateOf(false) }
    var notice by remember(key) { mutableStateOf<Pair<NoticeTone, String>?>(null) }
    var refreshGeneration by remember(key) { mutableStateOf(0) }
    var draft by remember(key) { mutableStateOf<RoutineDraft?>(null) }

    val snapshot by remember(key) {
        val b = captured
        val store = b?.store ?: model.store
        store.liveQuery(ScreenInvalidation.routines(screen.workspaceId)) {
            if (b == null) return@liveQuery RoutinesSnapshot()
            val agents = store.reader.directoryMembers(b.boundary.workspaceId).filter { it.isAgent }
                .map { RoutineAgentOption(it.npub, it.label) }.sortedBy { it.label.lowercase() }
            RoutinesSnapshot(
                library = RoutineStore.loadLibrary(store, b.connection.id, b.boundary.workspaceId, b.boundary.appNpub),
                savedDraft = RoutineStore.loadBuilderDraft(store, b.connection.id, b.boundary.workspaceId, b.boundary.appNpub),
                agents = agents,
            )
        }
    }.collectAsState(RoutinesSnapshot())
    val scopes = model.scopes.filter { it.workspaceId == screen.workspaceId && !it.accessRemoved }
    val allowedScopes = scopes.mapTo(hashSetOf()) { it.id }
    val channels = model.channels.filter {
        it.workspaceId == screen.workspaceId && !it.accessRemoved && it.scopeId in allowedScopes
    }
    val writable = channels.filter { it.raw.bool("can_write") != false || it.raw.bool("can_manage") == true }
    val readable = channels.mapTo(hashSetOf()) { it.id }
    val library = remember(snapshot.library, readable, key) {
        snapshot.library?.takeIf { it.workspaceId == screen.workspaceId && captured?.workspace?.accessRemoved == false }?.let { all ->
            all.copy(
                routines = all.routines.filter { it.channelId in readable },
                runs = all.runs.filter { it.channelId in readable },
                ledgerHistory = all.ledgerHistory.filterKeys { it in readable },
            )
        }
    }

    // Only revisit the visible channel while an admitted occurrence awaits the Mac.
    val watching = (mode as? RoutinesMode.Detail)?.let { detail ->
        library?.ledgerHistory?.values?.firstOrNull { page ->
            page.items.any { it.routineId == detail.routineId && it.completionId == null && it.error == null }
        }
    }
    LaunchedEffect(key, watching, working, refreshing) {
        val b = captured ?: return@LaunchedEffect
        if (watching != null && library != null && !working && !refreshing && !b.workspace.accessRemoved) {
            while (true) {
                delay(15000)
                try {
                    val page = b.client(model).fetchHistory(watching.channelId)
                    if (model.activeBoundaryId != key) break
                    RoutineStore.replaceHistory(b.store, b.connection.id, screen.workspaceId, b.boundary.appNpub, page)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    notice = NoticeTone.WARNING to "Run update unavailable. Check access and refresh."
                    break
                }
            }
        }
    }
    LaunchedEffect(key, refreshGeneration, link) {
        val b = captured ?: return@LaunchedEffect
        if (b.workspace.accessRemoved) return@LaunchedEffect
        verifiedRefresh = false
        refreshing = true
        try {
            if (!model.isTypedWorkspace(b.workspace, b.boundary)) {
                status = RoutineProfileStatus.Unavailable("typed_workspace_required")
            } else {
                val client = b.client(model)
                val profile = client.verifyProfile()
                status = profile
                if (profile == RoutineProfileStatus.Ready) {
                    val fresh = client.fetchLibrary(includeHistory = true, target = target)
                    if (model.activeBoundaryId == b.boundary.id) {
                        RoutineStore.saveLibrary(b.store, b.connection.id, b.boundary.workspaceId, b.boundary.appNpub, fresh)
                        verifiedRefresh = true
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (model.activeBoundaryId == b.boundary.id) notice = NoticeTone.WARNING to "Could not refresh Routines; showing saved copy. ${routineMessage(e)}"
        } finally {
            if (model.activeBoundaryId == b.boundary.id) refreshing = false
        }
    }

    // The builder draft is kept on this device so an interrupted edit survives a restart or going offline.
    LaunchedEffect(key, draft) {
        val b = captured ?: return@LaunchedEffect
        val current = draft ?: return@LaunchedEffect
        delay(400)
        RoutineStore.saveBuilderDraft(b.store, b.connection.id, b.boundary.workspaceId, b.boundary.appNpub, current)
    }

    fun run(action: suspend (RoutinesBoundary, RoutineClient) -> Unit) {
        val b = captured ?: return
        if (working) return
        working = true
        notice = null
        model.act {
            try {
                action(b, b.client(model))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (model.activeBoundaryId == b.boundary.id) notice = NoticeTone.ERROR to routineMessage(e)
            } finally {
                working = false
            }
        }
    }

    suspend fun reload(b: RoutinesBoundary, client: RoutineClient) {
        val fresh = client.fetchLibrary(includeHistory = true, target = target)
        if (model.activeBoundaryId == b.boundary.id) RoutineStore.saveLibrary(b.store, b.connection.id, b.boundary.workspaceId, b.boundary.appNpub, fresh)
    }

    val writableIds = writable.mapTo(hashSetOf()) { it.id }
    fun canDelete(row: RoutineRecord) = verifiedRefresh && !refreshing && !working &&
        row.channelId in writableIds && row.state in setOf("active", "paused")

    fun deleteRoutine(row: RoutineRecord) {
        if (!canDelete(row) || model.activeBoundaryId != key || library?.routines?.contains(row) != true) return
        run { b, client ->
            client.deleteRoutine(row)
            RoutineStore.recordArchive(b.store, b.connection.id, b.boundary.workspaceId, b.boundary.appNpub, row)
            if (model.activeBoundaryId != key) return@run
            mode = RoutinesMode.List
            target = null
            notice = NoticeTone.SUCCESS to "Routine deleted."
            refreshGeneration++
        }
    }

    fun clearDraft() {
        val b = captured ?: return
        draft = null
        model.act { RoutineStore.saveBuilderDraft(b.store, b.connection.id, b.boundary.workspaceId, b.boundary.appNpub, null) }
    }

    fun openBuilder(start: RoutineDraft) {
        draft = start
        mode = RoutinesMode.Builder
    }

    fun pinned(d: RoutineDraft): RoutineDraft {
        val channel = writable.singleOrNull { it.id == d.channelId } ?: throw RoutineClientException("channel_unavailable")
        val scope = channel.scopeId
        if (model.activeBoundaryId != key || model.channels.none { it == channel && !it.accessRemoved } ||
            model.scopes.none { it.id == scope && it.workspaceId == screen.workspaceId && !it.accessRemoved }
        ) throw RoutineClientException("channel_unavailable")
        return d.pinContext(scope)
    }

    fun newDraft(): RoutineDraft {
        val devices = library?.devices.orEmpty().filter { !it.revoked }
        val agent = snapshot.agents.firstOrNull()?.npub.orEmpty()
        val empty = RoutineDraft(
            channelId = "",
            deviceId = devices.singleOrNull()?.id.orEmpty(),
            schedule = RoutineSchedule(hour = 6, minute = 0, timezone = RoutineSchedule.defaultTimezone()),
        )
        return RoutineValidator.addAgentStep(empty, agent)
    }

    Column(Modifier.fillMaxSize().testTag("loops.page")) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (mode != RoutinesMode.List) TextButton(onClick = { target = null; mode = RoutinesMode.List }, modifier = Modifier.testTag("routines.back")) { Text("Routines") }
            else Text("Routines", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
            Box(Modifier.weight(1f))
            if (refreshing || working) CircularProgressIndicator(Modifier.padding(end = 8.dp).widthIn(max = 20.dp), strokeWidth = 2.dp)
            if (mode != RoutinesMode.Builder) TextButton(enabled = !refreshing && !working, onClick = { refreshGeneration++ }, modifier = Modifier.testTag("routines.refresh")) { Text("Refresh status") }
        }
        notice?.let { (tone, text) -> Notice(tone, text, Modifier.padding(horizontal = 16.dp).testTag("routines.notice")) }
        when (val s = status) {
            RoutineProfileStatus.NeedsSchemaUpgrade -> Column(Modifier.padding(horizontal = 16.dp)) {
                Notice(NoticeTone.INFO, "Routines need the reviewed Routines schema (version 6) in this workspace.")
                TextButton(onClick = { model.requestNStackSchema() }, modifier = Modifier.testTag("routines.reviewSchema")) { Text("Review in NStack Schema") }
            }
            RoutineProfileStatus.EncryptedWorkspaceUnsupported -> Notice(NoticeTone.INFO, "Routines are available in standard (unencrypted) workspaces.", Modifier.padding(horizontal = 16.dp))
            is RoutineProfileStatus.Unavailable -> if (library == null) Notice(
                NoticeTone.WARNING,
                if (s.code == "typed_workspace_required") "Routines are not available for this workspace." else "Routines are unavailable right now (${s.code}).",
                Modifier.padding(horizontal = 16.dp),
            )
            else -> Unit
        }
        val ready = status == RoutineProfileStatus.Ready || (status == null && library != null)
        val loadStepData: suspend (RoutineRunRecord, RoutineStepResultRecord) -> String = { runRecord, stepRecord ->
            val b = captured ?: throw RoutineClientException("routine_scope_mismatch")
            val occ = runRecord.occurrenceId ?: throw RoutineClientException("step_data_unavailable")
            if (model.activeBoundaryId != key) throw RoutineClientException("routine_scope_mismatch")
            withContext(Dispatchers.IO) {
                b.client(model).fetchStepData(
                    channelId = runRecord.channelId,
                    routineId = runRecord.routineId,
                    occurrenceId = occ,
                    stepKey = stepRecord.stepKey,
                    attemptId = stepRecord.stepData?.attemptId,
                    revision = stepRecord.stepData?.revision,
                    expectedSha256 = stepRecord.stepData?.dataSha256,
                ).dataJson.also {
                    if (model.activeBoundaryId != key) throw RoutineClientException("routine_scope_mismatch")
                }
            }
        }
        when (val m = mode) {
            RoutinesMode.List -> RoutineList(
                library = library,
                agents = snapshot.agents,
                savedDraft = snapshot.savedDraft,
                canCreate = ready && captured != null,
                onOpen = { mode = RoutinesMode.Detail(it) },
                onNew = { openBuilder(newDraft()) },
                onResume = { openBuilder(it) },
                partition = key.orEmpty(),
                canDelete = ::canDelete,
                onDelete = ::deleteRoutine,
                onDiscard = ::clearDraft,
                onLoadStepData = loadStepData,
            )
            is RoutinesMode.Detail -> {
                val routine = library?.routines?.firstOrNull { it.id == m.routineId }
                val ref = target
                val permitted = ref == null || (model.channels.any {
                    it.workspaceId == screen.workspaceId && it.id == ref.channel && it.scopeId == ref.scope && !it.accessRemoved
                } && model.scopes.any { it.workspaceId == screen.workspaceId && it.id == ref.scope && !it.accessRemoved })
                if (ref != null && permitted && action == "run") {
                    val record = library?.combinedRunsForRoutine(ref.routine, ref.channel)?.singleOrNull(ref::matches)
                    if (record == null) Text(if (refreshing) "Finding run…" else "Run unavailable. Check channel access and refresh.")
                    else Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
                        Text("Run ${ref.run}")
                        RunCard(record, library.proposals[ref.version]?.draft ?: library.draftsByVersion[ref.version], snapshot.agents, true, onLoadStepData = loadStepData)
                    }
                } else if (routine == null || !permitted || (ref != null && routine.channelId != ref.channel)) {
                    Text(
                        if (refreshing || (library == null && notice == null)) "Loading Routine…" else "This Routine is not available to you.",
                        Modifier.padding(16.dp).testTag("routines.detailMissing"),
                    )
                } else if (ref != null && action == "edit") {
                    val editable = library.editableDraft(routine.id)?.takeIf { writable.any { channel -> channel.id == routine.channelId } }
                    if (editable == null || !verifiedRefresh || status != RoutineProfileStatus.Ready || refreshing) {
                        Text(if (refreshing) "Checking access…" else "Editing unavailable. Check access and refresh.")
                    } else LaunchedEffect(ref) {
                        target = null
                        openBuilder(editable)
                    }
                } else {
                    val scopeId = model.channels.firstOrNull { it.id == routine.channelId && it.workspaceId == screen.workspaceId && !it.accessRemoved }?.scopeId
                    val posts by remember(key, routine.channelId, scopeId) {
                        val store = captured?.store ?: model.store
                        store.liveQuery(ScreenInvalidation.conversation(screen.workspaceId, routine.channelId) { setOf(routine.channelId) }) {
                            store.reader.routinePostCandidates(screen.workspaceId, routine.channelId)
                                .mapNotNull { post -> post.routineLink(scopeId)?.let { it to post } }
                        }
                    }.collectAsState(emptyList())
                    RoutineDetail(
                        partition = key.orEmpty(),
                        chat = { record ->
                            posts.lastOrNull { it.first.matches(record) }?.second?.let { message ->
                                {
                                    if (model.activeBoundaryId == key) {
                                        val thread = message.threadId
                                        if (thread != null) services.open(WorkRoute.Thread(screen.workspaceId, routine.channelId, thread))
                                        else model.act { model.openChannelConversation(message.id, services) }
                                    }
                                }
                            }
                        },
                        onLoadStepData = loadStepData,
                        onTest = { values ->
                            run { _, client ->
                                val result = client.requestTestRun(library, routine, library.assignable(routine.id),
                                    inputs = kotlinx.serialization.json.JsonObject(values.mapValues { JsonPrimitive(it.value) }),
                                    manualSources = studio.otherstuff.ambulando.core.routines.ManualRunSources(contextForRuns.noBackupFilesDir))
                                if (model.activeBoundaryId != key) return@run
                                when (result) {
                                    is RoutineTestRunResult.Admitted -> {
                                        notice = NoticeTone.SUCCESS to "New run requested · ${result.occurrenceId}"
                                        refreshGeneration++
                                    }
                                    is RoutineTestRunResult.Blocked -> notice = NoticeTone.WARNING to result.reason
                                    is RoutineTestRunResult.RequiresEnrolledDevice -> notice = NoticeTone.WARNING to result.reason
                                }
                            }
                        },
                        library = library,
                        routine = routine,
                        agents = snapshot.agents,
                        enabled = ready && !working && !refreshing,
                        offerReplace = library.assignmentHeads[routine.id]?.isCancelled == false,
                        onEdit = { d -> openBuilder(d) },
                        onToggle = { on -> run { b, c -> c.setRoutineEnabled(routine, on); reload(b, c); notice = NoticeTone.SUCCESS to toggleNotice(on) } },
                        onDelete = { deleteRoutine(routine) },
                        canDelete = canDelete(routine),
                        onPropose = { d ->
                            run { b, c ->
                                c.saveRoutine(pinned(d), proposed = true)
                                reload(b, c)
                                notice = NoticeTone.SUCCESS to "Version saved. Assign it to an enrolled device to use it."
                            }
                        },
                        onAssign = { p, replace ->
                            run { b, c ->
                                val head = library.assignmentHeads[p.routineId]
                                val assignment = c.assignProposal(p, head?.takeIf { replace || it.isCancelled }?.eventId)
                                val scheduled = p.draft.schedule != null
                                val consent = if (scheduled) b.consent(model, assignment, p.authorActorId, library.viewerActorId) else null
                                reload(b, c)
                                notice = assignmentNotice(p.versionNo, scheduled, consent)
                            }
                        },
                    )
                }
            }
            RoutinesMode.Builder -> {
                val current = draft?.takeIf { it.hasVisibleParent(library) }
                if (current == null) LaunchedEffect(Unit) { mode = RoutinesMode.List }
                else RoutineBuilder(
                    draft = current,
                    agents = snapshot.agents,
                    library = library,
                    requireScope = true,
                    onUnassign = { parent, head ->
                        run { b, c ->
                            c.cancelAssignment(parent, head)
                            reload(b, c)
                            notice = NoticeTone.INFO to "Assignment cancelled. Save a version to move this Routine."
                        }
                    },
                    scopes = scopes.map { it.id to it.name },
                    channelScopes = writable.associate { it.id to it.scopeId },
                    channels = writable.map { it.id to it.name },
                    enabled = ready && !working,
                    onChange = { draft = it },
                    onCancel = { clearDraft(); mode = current.base?.let { RoutinesMode.Detail(it.routineId) } ?: RoutinesMode.List },
                    onSave = { proposed ->
                        val toSave = current.copy(summary = current.summary.ifBlank { defaultSummary(current) })
                        run { b, c ->
                            val batch = c.saveRoutine(pinned(toSave), proposed)
                            reload(b, c)
                            clearDraft()
                            mode = RoutinesMode.Detail(batch.routineId)
                            notice = NoticeTone.SUCCESS to if (toSave.base?.originalChannel?.let { it != toSave.channelId } == true) "Moved and paused. Assign this version before enabling." else if (proposed) "Saved version ${batch.versionNo}. Device assignment is unchanged." else "Saved draft version ${batch.versionNo}."
                        }
                    },
                )
            }
        }
    }
}

internal fun defaultSummary(draft: RoutineDraft): String {
    val steps = draft.steps.size
    val schedule = draft.schedule?.summaryLabel() ?: "Run on demand"
    return "$steps agent step${if (steps == 1) "" else "s"} · $schedule"
}

private fun agentLabel(agents: List<RoutineAgentOption>, npub: String): String =
    agents.firstOrNull { it.npub == npub }?.label ?: npub.takeIf { it.isNotBlank() }?.let { it.take(12) + "…" } ?: "Choose an agent"

private fun RoutineDraft.hasVisibleParent(library: RoutineLibrary?): Boolean {
    val parent = base ?: return true
    return library?.routines?.any { it.id == parent.routineId && it.channelId == (parent.originalChannel ?: channelId) } == true
}

@Composable
internal fun RoutineList(
    library: RoutineLibrary?,
    agents: List<RoutineAgentOption>,
    savedDraft: RoutineDraft?,
    canCreate: Boolean,
    onOpen: (String) -> Unit,
    onNew: () -> Unit,
    onResume: (RoutineDraft) -> Unit,
    partition: String = "",
    canDelete: (RoutineRecord) -> Boolean = { false },
    onDelete: (RoutineRecord) -> Unit = {},
    onDiscard: () -> Unit = {},
    onLoadStepData: (suspend (RoutineRunRecord, RoutineStepResultRecord) -> String)? = null,
) {
    val amb = Amb.colors
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Regular work you delegate to your agents. Each step runs an agent session on your Routine device; later steps can use earlier final replies.", style = MaterialTheme.typography.bodyMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onNew, enabled = canCreate, modifier = Modifier.testTag("routines.new")) { Text("New Routine") }
            if (savedDraft != null && savedDraft.hasVisibleParent(library)) OutlinedButton(onClick = { onResume(savedDraft) }, modifier = Modifier.testTag("routines.resumeDraft")) {
                Text("Continue editing${savedDraft.name.takeIf { it.isNotBlank() }?.let { " “$it”" } ?: ""}")
            }
        }
        if (savedDraft != null && savedDraft.hasVisibleParent(library)) {
            var discard by remember(partition, savedDraft) { mutableStateOf(false) }
            TextButton(onClick = { discard = true }, modifier = Modifier.testTag("routines.discard")) {
                Text("Discard draft", color = amb.destructive)
            }
            if (discard) AlertDialog(
                onDismissRequest = { discard = false },
                title = { Text("Discard draft “${savedDraft.name.ifBlank { "Untitled" }}”?") },
                text = { Text("Only unsaved edits on this device will be removed. Shared Routines and schedules won’t change.") },
                confirmButton = { TextButton(onClick = { discard = false; onDiscard() }) { Text("Discard", color = amb.destructive) } },
                dismissButton = { TextButton(onClick = { discard = false }) { Text("Cancel") } },
            )
        }
        val routines = library?.routines.orEmpty()
        if (library == null) Text("No saved Routines available.", color = amb.mutedForeground)
        else if (routines.isEmpty()) Text("No Routines yet. Create one to run agent sessions on a schedule.", color = amb.mutedForeground, modifier = Modifier.testTag("routines.empty"))
        routines.forEach { routine ->
            val draft = library?.editableDraft(routine.id)
            val latest = library?.latestVersion(routine.id)
            Column(
                Modifier.fillMaxWidth().ambCard(amb).clickable { onOpen(routine.id) }.testTag("routines.row.${routine.id}"),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(routine.name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val readiness = library?.let { RoutineReadiness.of(it, routine) }
                    StateBadge(readiness?.let { readinessBadge(it) } ?: routine.state.replaceFirstChar { it.uppercase() }, readiness?.let { it.active && it.isArmed } == true)
                }
                draft?.schedule?.let { Text(it.summaryLabel(), style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground) }
                draft?.steps?.let { steps ->
                    Text(steps.joinToString(" → ") { agentLabel(agents, it.agentNpub) }, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                library?.combinedRunsForRoutine(routine.id, routine.channelId)?.firstOrNull()?.let {
                    Text("Latest run · ${executionLabel(it)} · ${it.queuedAt}", style = MaterialTheme.typography.bodySmall)
                }
                latest?.let { Text("Version ${it.versionNo} · ${versionStateLabel(library, it.id, it.state)}", style = MaterialTheme.typography.labelSmall, color = amb.mutedForeground) }
                DeleteRoutineAction(partition, routine, canDelete(routine), "routines.delete.${routine.id}") { onDelete(routine) }
            }
        }
        val recent = library?.allCombinedRuns().orEmpty()
        if (recent.isNotEmpty()) {
            HorizontalDivider()
            Text("Recent runs", style = MaterialTheme.typography.titleMedium)
            recent.take(20).forEach { run ->
                val parent = routines.firstOrNull { it.id == run.routineId && it.channelId == run.channelId }
                Text(parent?.name ?: "Previous Routine · ${run.routineId}", style = MaterialTheme.typography.labelLarge)
                RunCard(run, library?.proposals?.get(run.versionId)?.draft, agents, initiallyExpanded = run.state == "failed", onLoadStepData = onLoadStepData)
            }
        }
    }
}

private fun versionStateLabel(library: RoutineLibrary?, versionId: String, state: String): String {
    val proposal = library?.proposals?.get(versionId)
    return when {
        proposal != null && state == "proposed" -> "Saved"
        state == "proposed" -> "Unverified"
        state == "draft" -> "Draft"
        else -> state.replaceFirstChar { it.uppercase() }
    }
}

@Composable
private fun StateBadge(text: String, positive: Boolean) {
    val amb = Amb.colors
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = if (positive) amb.success else amb.mutedForeground,
        modifier = Modifier.background(if (positive) amb.successBackground else amb.muted, RoundedCornerShape(Amb.radiusControl)).padding(horizontal = 8.dp, vertical = 2.dp),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RoutineDetail(
    library: RoutineLibrary,
    routine: RoutineRecord,
    agents: List<RoutineAgentOption>,
    enabled: Boolean,
    offerReplace: Boolean,
    onEdit: (RoutineDraft) -> Unit,
    onToggle: (Boolean) -> Unit,
    onDelete: () -> Unit,
    onPropose: (RoutineDraft) -> Unit,
    onAssign: (RoutineProposal, Boolean) -> Unit,
    partition: String = "",
    chat: (RoutineRunRecord) -> (() -> Unit)? = { null },
    onAgain: () -> Unit = {},
    onTest: (Map<String, String>) -> Unit = { onAgain() },
    canDelete: Boolean = enabled,
    onLoadStepData: (suspend (RoutineRunRecord, RoutineStepResultRecord) -> String)? = null,
) {
    val amb = Amb.colors
    val clipboard = LocalClipboardManager.current
    val draft = library.editableDraft(routine.id)
    val versions = library.versionsByRoutine[routine.id].orEmpty()
    val latest = versions.firstOrNull()
    val edition = library.assignable(routine.id)
    var testing by remember(partition, routine.id, edition?.digest, library.assignmentHeads[routine.id]?.decisionId) {
        mutableStateOf(false)
    }
    if (testing && edition != null) {
        val names = edition.draft.inputs
        var values by remember { mutableStateOf(emptyMap<String, String>()) }
        AlertDialog(
            onDismissRequest = { testing = false },
            title = { Text("Test run") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("This runs the saved steps on the assigned host. Results won’t be posted to chat.")
                    names.forEach { name ->
                        OutlinedTextField(value = values[name].orEmpty(),
                            onValueChange = { values = values + (name to it) },
                            label = { Text(name) }, modifier = Modifier.fillMaxWidth())
                    }
                }
            },
            confirmButton = {
                Button(onClick = { testing = false; onTest(values) },
                    enabled = enabled && names.all { !values[it].isNullOrBlank() }) { Text("Start test") }
            },
            dismissButton = { TextButton(onClick = { testing = false }) { Text("Cancel") } },
        )
    }
    var confirmReplace by remember(routine.id, library.assignmentHeads[routine.id]?.eventId) { mutableStateOf<RoutineProposal?>(null) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(routine.name, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
                if (routine.description.isNotBlank()) Text(routine.description, style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
            }
            Text(if (routine.isEnabled) "Active" else "Paused", style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(end = 8.dp))
            Switch(checked = routine.isEnabled, onCheckedChange = onToggle, enabled = enabled && routine.state != "archived", modifier = Modifier.testTag("routines.enabled"))
        }
        var history by remember(partition, routine.id) { mutableStateOf(false) }
        Row {
            TextButton(onClick = { history = false }, enabled = history) { Text("Overview") }
            TextButton(onClick = { draft?.let(onEdit) }, enabled = enabled && draft != null, modifier = Modifier.testTag("routines.edit")) { Text("Edit") }
            TextButton(onClick = { history = true }, enabled = !history, modifier = Modifier.testTag("routines.runs")) { Text("Runs") }
        }
        if (history) {
            androidx.compose.runtime.key(partition, routine.channelId, routine.id) {
                RunHistory(library, routine, agents, partition, chat, enabled, { testing = true }, onLoadStepData)
            }
            return@Column
        }
        val readiness = RoutineReadiness.of(library, routine)
        Text(readinessHeadline(readiness), style = MaterialTheme.typography.labelMedium, color = amb.mutedForeground, modifier = Modifier.testTag("routines.readiness"))
        ReadinessChecklist(readiness)
        draft?.schedule?.let { Text("Schedule: ${it.summaryLabel()}", style = MaterialTheme.typography.bodyMedium) }
        val deviceName = readiness.deviceName
        Button(onClick = { testing = true }, enabled = enabled && readiness.assigned && routine.isEnabled,
            modifier = Modifier.testTag("routines.testRun")) { Text("Test run") }
        Text(if (!routine.isEnabled) "Enable this Routine before testing."
            else if (readiness.assigned) "Test runs use ${deviceName ?: "the assigned Mac"} and do not post to chat. Check Runs for results."
            else "Assign a saved version to an enrolled Mac before testing.", modifier = Modifier.testTag("routines.testGuide"))
        Text("Routine device: ${deviceName ?: "Not available"}", style = MaterialTheme.typography.bodyMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (draft != null && latest?.state == "draft") Button(onClick = { onPropose(draft) }, enabled = enabled, modifier = Modifier.testTag("routines.propose")) { Text("Save version") }
            if (edition != null && !readiness.assigned && !offerReplace) OutlinedButton(onClick = { onAssign(edition, false) }, enabled = enabled, modifier = Modifier.testTag("routines.assign")) { Text("Assign version ${edition.versionNo} to device") }
            TextButton(onClick = { clipboard.setText(AnnotatedString(RoutineReference.token(routine.name, routine.id))) }, modifier = Modifier.testTag("routines.copyReference")) { Text("Copy reference") }
        }
        DeleteRoutineAction(partition, routine, enabled && canDelete, "routines.delete", onDelete)
        if (edition != null && offerReplace && !readiness.assigned) {
            OutlinedButton(onClick = { confirmReplace = edition }, enabled = enabled, modifier = Modifier.testTag("routines.replaceAssignment")) { Text("Replace current device assignment") }
        }
        if (draft != null) {
            HorizontalDivider()
            Text("Flow", style = MaterialTheme.typography.titleMedium)
            RoutineFlowPreview(RoutineValidator.buildPreview(draft, agents.associate { it.npub to it.label }))
        }
        HorizontalDivider()
        Text("Versions", style = MaterialTheme.typography.titleMedium)
        versions.forEach { v ->
            Text("Version ${v.versionNo} · ${versionStateLabel(library, v.id, v.state)} · ${v.createdAt.take(16).replace('T', ' ')}", style = MaterialTheme.typography.bodySmall)
        }
    }
    confirmReplace?.let { p ->
        AlertDialog(
            onDismissRequest = { confirmReplace = null },
            title = { Text("Replace device assignment?") },
            text = { Text("Version ${p.versionNo} replaces the version currently assigned to the Routine device. A run in progress is never interrupted.") },
            confirmButton = { TextButton(onClick = { confirmReplace = null; onAssign(p, true) }) { Text("Replace") } },
            dismissButton = { TextButton(onClick = { confirmReplace = null }) { Text("Cancel") } },
        )
    }
}

/** One row of a run's step list: a recorded result, or a defined step the run never reached. */
internal data class RunStepRow(val key: String, val title: String, val agentNpub: String?, val record: RoutineStepResultRecord?)

/** Steps in execution order of the run's definition; recorded steps the current definition no longer has follow by key. */
internal fun runStepRows(run: RoutineRunRecord, draft: RoutineDraft?): List<RunStepRow> {
    val recorded = run.steps.associateBy { it.stepKey }
    val ordered = draft?.let { d -> (RoutineValidator.validate(d.copy(summary = d.summary.ifBlank { "x" })) as? RoutinePlanResult.Valid)?.plan?.topologicalOrder ?: d.steps }.orEmpty()
    val finished = run.state in setOf("completed", "succeeded", "failed", "cancelled", "abandoned")
    val rows = ordered.mapNotNull { step ->
        val record = recorded[step.key]
        if (record == null && !finished) null else RunStepRow(step.key, step.title, record?.agentNpub ?: step.agentNpub, record)
    }
    val extra = run.steps.filter { r -> ordered.none { it.key == r.stepKey } }.map { RunStepRow(it.stepKey, it.stepKey, it.agentNpub, it) }
    return rows + extra
}

internal fun runStateLabel(state: String): String = when (state) {
    "succeeded", "completed" -> "Succeeded"
    "failed" -> "Failed"
    "claimed" -> "Running"
    "admitted", "queued" -> "Starting"
    else -> state.replaceFirstChar { it.uppercase() }
}

@Composable
private fun RunCard(
    run: RoutineRunRecord,
    draft: RoutineDraft?,
    agents: List<RoutineAgentOption>,
    initiallyExpanded: Boolean = false,
    openChat: (() -> Unit)? = null,
    onLoadStepData: (suspend (RoutineRunRecord, RoutineStepResultRecord) -> String)? = null,
) {
    val amb = Amb.colors
    var expanded by remember(run.id) { mutableStateOf(initiallyExpanded) }
    val failed = run.state == "failed" || !run.error.isNullOrBlank()
    val rows = remember(run, draft) { runStepRows(run, draft) }
    Column(Modifier.fillMaxWidth().ambCard(amb), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            Modifier.fillMaxWidth().clickable { expanded = !expanded }.testTag("routines.run.${run.id}"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("${run.triggerKind.replaceFirstChar { it.uppercase() }} · ${run.queuedAt.take(16).replace('T', ' ')}", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            StateBadge(executionLabel(run), !failed && run.state in setOf("succeeded", "completed"))
        }
        run.error?.takeIf { it.isNotBlank() }?.let { error ->
            val where = run.failedStep?.let { key -> rows.firstOrNull { it.key == key }?.title ?: key }
            Text(listOfNotNull(where, error).joinToString(": ") + (run.errorCode?.let { " ($it)" } ?: ""), color = amb.destructive, style = MaterialTheme.typography.bodySmall)
        }
        if (expanded) {
            RunEvidence(run, openChat)
            if (draft == null) Text("Edition definition unavailable. Showing recorded steps only.")
            if (rows.isEmpty()) Text("No step results recorded.", style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
            rows.forEach { row ->
                val step = row.record
                Column(Modifier.fillMaxWidth().padding(top = 6.dp).testTag("routines.stepResult.${row.key}"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val state = step?.state?.let(::runStateLabel) ?: "No recorded result"
                    Text("${row.title} · ${agentLabel(agents, row.agentNpub.orEmpty())} — $state", style = MaterialTheme.typography.labelLarge)
                    step?.error?.takeIf { it.isNotBlank() }?.let { Text(it + (step.errorCode?.let { c -> " ($c)" } ?: ""), color = amb.destructive, style = MaterialTheme.typography.bodySmall) }
                    step?.let {
                        Text("Started ${it.startedAt.ifBlank { "unavailable" }} · Finished ${it.finishedAt ?: "unavailable"}", style = MaterialTheme.typography.labelSmall)
                        Text("Inputs  ${it.inputsJson ?: "Not recorded"}", style = MaterialTheme.typography.bodySmall)
                        RunStepSavedDataSection(
                            stepKey = row.key,
                            step = it,
                            draft = draft,
                            agents = agents,
                            onLoadStepData = onLoadStepData?.let { loader -> { loader(run, it) } },
                        )
                    }
                    if (step != null && step.files.isNotEmpty()) Text("${step.files.size} file${if (step.files.size == 1) "" else "s"}", style = MaterialTheme.typography.labelSmall, color = amb.mutedForeground)
                }
            }
        } else if (run.steps.isNotEmpty()) {
            Text("${run.steps.size} step result${if (run.steps.size == 1) "" else "s"} · tap for details", style = MaterialTheme.typography.labelSmall, color = amb.mutedForeground)
        }
    }
}

/** Waves in execution order: parallel branches side by side, joins marked. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RoutineFlowPreview(previews: List<RoutineStepPreview>) {
    val amb = Amb.colors
    val waves = previews.groupBy { it.waveIndex }.toSortedMap()
    Column(Modifier.fillMaxWidth().testTag("routines.flow"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        waves.entries.forEachIndexed { i, (_, steps) ->
            if (i > 0) Text("↓", color = amb.mutedForeground, modifier = Modifier.padding(start = 12.dp))
            val label = when {
                steps.size > 1 -> "Runs in parallel"
                steps.single().isJoin -> "Waits for ${steps.single().step.dependencies.size} replies"
                else -> null
            }
            label?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = amb.mutedForeground) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                steps.forEach { p ->
                    Column(
                        Modifier.border(1.dp, amb.border, RoundedCornerShape(Amb.radiusControl)).padding(8.dp).widthIn(max = 220.dp)
                            .testTag("routines.flowStep.${p.step.key}"),
                    ) {
                        Text("${p.displayNumber}. ${p.agentLabel}", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                        Text(p.step.title, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        p.resolvedInputs.forEach { input ->
                            Text("uses ${input.friendlyLabel.substringBefore(" (")}", style = MaterialTheme.typography.labelSmall, color = amb.mutedForeground)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RoutineBuilder(
    draft: RoutineDraft,
    agents: List<RoutineAgentOption>,
    library: RoutineLibrary?,
    channels: List<Pair<String, String>>,
    enabled: Boolean,
    onChange: (RoutineDraft) -> Unit,
    onCancel: () -> Unit,
    onSave: (proposed: Boolean) -> Unit,
    scopes: List<Pair<String, String>> = emptyList(),
    channelScopes: Map<String, String?> = emptyMap(),
    requireScope: Boolean = false,
    onUnassign: ((RoutineRecord, String) -> Unit)? = null,
) {
    val amb = Amb.colors
    val context = LocalContext.current
    var chooser by remember { mutableStateOf(false) }
    val labels = agents.associate { it.npub to it.label }
    // The summary is optional in the builder: a blank one is derived from the steps and schedule when saving.
    val validation = RoutineValidator.validate(draft.copy(summary = draft.summary.ifBlank { defaultSummary(draft) }))
    val previews = RoutineValidator.buildPreview(draft, labels)
    val previewByKey = previews.associateBy { it.step.key }
    val devices = library?.devices.orEmpty().filter { !it.revoked }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp).testTag("routines.builder"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(draft.base?.let { "Edit Routine · version ${it.versionNo + 1}" } ?: "New Routine", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
        OutlinedTextField(draft.name, { onChange(draft.copy(name = it.take(200))) }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("routines.name"))
        var selectedScope by remember(draft.base) { mutableStateOf<String?>(null) }
        val scope = selectedScope ?: (draft.manualTriggerConfig["scope_id"] as? JsonPrimitive)?.content ?: channelScopes[draft.channelId]
        val visibleChannels = if (!requireScope) channels else channels.filter {
            scope != null && scopes.any { entry -> entry.first == scope } && channelScopes[it.first] == scope
        }
        if (requireScope) Picker(
            label = "Scope",
            value = scopes.firstOrNull { it.first == scope }?.second ?: "Choose a scope",
            options = scopes,
            enabled = enabled,
            tag = "routines.scope",
        ) {
            if (it != scope) {
                selectedScope = it
                onChange(draft.copy(channelId = "", manualTriggerConfig = draft.manualTriggerConfig + ("scope_id" to JsonPrimitive(it)) - "channel_id"))
            }
        }
        Picker(
            label = "Channel",
            value = visibleChannels.firstOrNull { it.first == draft.channelId }?.second ?: "Choose a channel",
            options = visibleChannels,
            enabled = enabled,
            tag = "routines.channel",
        ) { onChange(draft.copy(channelId = it, manualTriggerConfig = draft.manualTriggerConfig + ("channel_id" to JsonPrimitive(it)))) }
        if (devices.isEmpty()) Notice(NoticeTone.INFO, "No Routine device is enrolled in this workspace. Enrol one from Ambulando on your Mac (Routines › Devices).")
        Picker(
            label = "Routine device",
            value = devices.firstOrNull { it.id == draft.deviceId }?.name ?: "Choose a device",
            options = devices.map { it.id to it.name },
            enabled = true,
            tag = "routines.device",
        ) { onChange(draft.copy(deviceId = it)) }

        val leaves = draft.terminals()
        val output = leaves.singleOrNull()?.key ?: leaves.firstOrNull {
            JsonPrimitive(it.key) == draft.manualTriggerConfig["output_step_id"]
        }?.key
        if (leaves.size > 1) Picker(
            label = "Final output", value = output ?: "Choose a final step",
            options = leaves.map { it.key to it.title }, enabled = enabled, tag = "routines.output",
        ) { onChange(draft.copy(manualTriggerConfig = draft.manualTriggerConfig + ("output_step_id" to JsonPrimitive(it)))) }
        if (draft.schedule != null) Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Post scheduled results to chat", Modifier.weight(1f))
            Switch(draft.manualTriggerConfig["post_to_chat"] != JsonPrimitive(false), {
                onChange(draft.copy(manualTriggerConfig = draft.manualTriggerConfig + ("post_to_chat" to JsonPrimitive(it))))
            }, enabled = enabled)
        }
        // Schedule
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Run on a schedule", modifier = Modifier.weight(1f))
            Switch(
                checked = draft.schedule != null,
                onCheckedChange = { on -> onChange(draft.copy(schedule = if (on) RoutineSchedule(runs = draft.maxConcurrentRuns, missed = draft.missedSchedule) else null)) },
                modifier = Modifier.testTag("routines.scheduleEnabled"),
            )
        }
        draft.schedule?.let { schedule ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = {
                    android.app.TimePickerDialog(context, { _, h, m -> onChange(draft.copy(schedule = schedule.copy(hour = h, minute = m))) }, schedule.hour, schedule.minute, false).show()
                }, modifier = Modifier.testTag("routines.time")) { Text("Daily at ${schedule.formattedTime()}") }
                Text(schedule.timezone, style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
            }
            OutlinedTextField(
                schedule.timezone, { onChange(draft.copy(schedule = schedule.copy(timezone = it.trim()))) },
                label = { Text("Time zone") }, singleLine = true,
                supportingText = { Text(if (runCatching { ZoneId.of(schedule.timezone) }.isSuccess) "Defaults to this device's time zone" else "Enter a time zone such as Australia/Perth") },
                modifier = Modifier.fillMaxWidth().testTag("routines.timezone"),
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun").forEachIndexed { i, day ->
                    val d = i + 1
                    val on = d in schedule.weekdays
                    FilterChip(
                        selected = on,
                        onClick = { onChange(draft.copy(schedule = schedule.copy(weekdays = (if (on) schedule.weekdays - d else schedule.weekdays + d).sorted()))) },
                        label = { Text(day) },
                        modifier = Modifier.testTag("routines.day.$d"),
                    )
                }
            }
        }

        HorizontalDivider()
        Text("Steps", style = MaterialTheme.typography.titleMedium)
        draft.steps.forEachIndexed { index, step ->
            StepCard(
                draft = draft,
                step = step,
                index = index,
                preview = previewByKey[step.key],
                agents = agents,
                issues = (validation as? RoutinePlanResult.Invalid)?.issues.orEmpty().filter { it.stepKey == step.key }.map { it.message },
                onChange = onChange,
            )
        }
        OutlinedButton(onClick = { chooser = true }, modifier = Modifier.fillMaxWidth().testTag("routines.addStep")) { Text("＋ Add step") }

        HorizontalDivider()
        Text("Flow preview", style = MaterialTheme.typography.titleMedium)
        RoutineFlowPreview(previews)

        if (draft.preservedAdvancedFieldCount > 0) {
            Notice(NoticeTone.INFO, "${draft.preservedAdvancedFieldCount} advanced setting(s) from another editor are kept unchanged when you save.")
        }
        val issues = (validation as? RoutinePlanResult.Invalid)?.issues.orEmpty().filter { it.stepKey == null }
        issues.forEach { Notice(NoticeTone.WARNING, it.message, Modifier.testTag("routines.issue.${it.code}")) }
        val moving = draft.channelId.isNotEmpty() && draft.base?.originalChannel?.let { it != draft.channelId } == true
        val parent = library?.routines?.singleOrNull { it.id == draft.base?.routineId && it.channelId == draft.base?.originalChannel }
        val head = library?.assignmentHeads?.get(parent?.id)
        val inspected = parent != null && library.assignmentHeads.containsKey(parent.id)
        var confirmCancel by remember(parent?.id, head?.eventId, draft.channelId) { mutableStateOf(false) }
        if (moving) {
            Notice(NoticeTone.WARNING, "Moving shares this definition with the destination channel. It stays paused until reassigned and enabled. Previous runs stay in the original channel.")
            if (!inspected) Text("Return to Routines and refresh to check the device assignment.")
            if (head != null && !head.isCancelled && parent != null && onUnassign != null) {
                OutlinedButton(onClick = { confirmCancel = true }, enabled = enabled && draft.channelId.isNotBlank(),
                    modifier = Modifier.testTag("routines.cancelAssignment")) { Text("Cancel device assignment") }
                if (confirmCancel) AlertDialog(
                    onDismissRequest = { confirmCancel = false },
                    title = { Text("Cancel device assignment?") },
                    text = { Text("This stops future runs on the assigned Mac even if you abandon the move or the server rejects it. Save the new version separately.") },
                    confirmButton = { TextButton(onClick = {
                        confirmCancel = false
                        onUnassign(parent, head.eventId)
                    }) { Text("Cancel assignment") } },
                    dismissButton = { TextButton(onClick = { confirmCancel = false }) { Text("Keep assignment") } },
                )
            }
        }
        val canMove = !moving || (inspected && (head == null || head.isCancelled))
        val valid = canMove && validation is RoutinePlanResult.Valid && (!requireScope || output != null) && visibleChannels.any { it.first == draft.channelId }
        when {
            requireScope && visibleChannels.none { it.first == draft.channelId } ->
                Notice(NoticeTone.INFO, "Select a scope and a writable channel.")
            requireScope && leaves.size > 1 && output == null ->
                Notice(NoticeTone.INFO, "Choose the final step whose output should appear in chat.")
            validation is RoutinePlanResult.Invalid && issues.isEmpty() ->
                Notice(NoticeTone.WARNING, "Fix the highlighted steps before saving.")
        }
        Text("New scheduled Routines start paused. Saving leaves existing assignments and schedules unchanged.", style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { onSave(false) }, enabled = enabled && valid && !moving, modifier = Modifier.testTag("routines.saveDraft")) { Text("Save draft") }
            Button(onClick = { onSave(true) }, enabled = enabled && valid, modifier = Modifier.testTag("routines.saveAndPropose")) { Text("Save version") }
            TextButton(onClick = onCancel, modifier = Modifier.testTag("routines.cancel")) { Text("Discard changes") }
        }
    }
    if (chooser) {
        AlertDialog(
            onDismissRequest = { chooser = false },
            title = { Text("Add step") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(
                        Modifier.fillMaxWidth().ambCard(amb).clickable {
                            chooser = false
                            val last = draft.steps.lastOrNull()
                            val agent = last?.agentNpub?.takeIf { it.isNotBlank() } ?: agents.firstOrNull()?.npub.orEmpty()
                            onChange(RoutineValidator.addAgentStep(draft, agent, upstreamStepKey = last?.key))
                        }.testTag("routines.chooser.agent"),
                    ) {
                        Text("Agent", style = MaterialTheme.typography.titleSmall)
                        Text("Start an agent session with instructions. It can use earlier final replies.", style = MaterialTheme.typography.bodySmall)
                    }
                    Column(Modifier.fillMaxWidth().ambCard(amb).testTag("routines.chooser.function")) {
                        Text("Function", style = MaterialTheme.typography.titleSmall, color = amb.mutedForeground)
                        Text("Coming soon", style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { chooser = false }) { Text("Cancel") } },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StepCard(
    draft: RoutineDraft,
    step: RoutineStepDraft,
    index: Int,
    preview: RoutineStepPreview?,
    agents: List<RoutineAgentOption>,
    issues: List<String>,
    onChange: (RoutineDraft) -> Unit,
) {
    val amb = Amb.colors
    var showPreview by remember(step.key) { mutableStateOf(false) }
    fun update(transform: (RoutineStepDraft) -> RoutineStepDraft) = onChange(draft.copy(steps = draft.steps.map { if (it.key == step.key) transform(it) else it }))
    Column(Modifier.fillMaxWidth().ambCard(amb).testTag("routines.step.${step.key}"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Step ${preview?.displayNumber ?: (index + 1)}", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            if (preview?.isParallel == true) StateBadge("Parallel", false)
            if (preview?.isJoin == true) StateBadge("Join", false)
            IconButton(onClick = { onChange(RoutineValidator.reorderStep(draft, step.key, -1)) }, enabled = index > 0, modifier = Modifier.testTag("routines.step.${step.key}.up")) { Icon(Icons.Outlined.ArrowUpward, "Move up") }
            IconButton(onClick = { onChange(RoutineValidator.reorderStep(draft, step.key, 1)) }, enabled = index < draft.steps.lastIndex, modifier = Modifier.testTag("routines.step.${step.key}.down")) { Icon(Icons.Outlined.ArrowDownward, "Move down") }
            IconButton(onClick = { onChange(RoutineValidator.removeStep(draft, step.key)) }, enabled = draft.steps.size > 1, modifier = Modifier.testTag("routines.step.${step.key}.remove")) { Icon(Icons.Outlined.Delete, "Remove step") }
        }
        if (step.kind != RoutineStepKind.AGENT) {
            Text("${step.title} (${step.kind.replace('_', ' ')})", style = MaterialTheme.typography.bodyMedium)
            Text("This step type is edited on Mac or with the agent CLI. It is kept unchanged when you save.", style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
        } else {
            Picker(
                label = "Agent",
                value = agentLabel(agents, step.agentNpub),
                options = agents.map { it.npub to it.label },
                enabled = true,
                tag = "routines.step.${step.key}.agent",
            ) { npub -> update { it.copy(agentNpub = npub) } }
            OutlinedTextField(step.title, { v -> update { it.copy(title = v.take(200)) } }, label = { Text("Step name") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("routines.step.${step.key}.title"))
            val first = step.dependencies.isEmpty() && index == 0
            OutlinedTextField(
                step.prompt, { v -> update { it.copy(prompt = v) } },
                label = { Text(if (first) "Initial prompt" else "Instructions") },
                minLines = 3,
                modifier = Modifier.fillMaxWidth().testTag("routines.step.${step.key}.prompt"),
            )
            StepExpectedDataEditor(
                step = step,
                onUpdate = { nextExpected -> update { it.copy(expectedData = nextExpected) } },
            )
            val upstream = RoutineValidator.availableUpstreamSteps(draft, step.key)
            val lists = upstream.flatMap { RoutineValidator.listSources(it) }
            val iteration = RoutineValidator.iterationSource(step)
            Picker(
                label = "Run once per list item",
                value = iteration.ifEmpty { "Off" },
                options = listOf("" to "Off") + lists.map { it to it },
                enabled = lists.isNotEmpty() || "for_each" in step.unknownConfigFields,
                tag = "routines.step.${step.key}.iteration",
            ) { source -> update { RoutineValidator.withIteration(it, source) } }
            if (iteration.isNotEmpty()) {
                Text("Use {{item}} in instructions. Sessions run in parallel and return replies in list order.",
                    style = MaterialTheme.typography.bodySmall)
            } else if (lists.isEmpty()) {
                Text("Add a list field to an earlier step’s expected data to run once per option.",
                    style = MaterialTheme.typography.bodySmall)
            }
            Text("Uses", style = MaterialTheme.typography.labelLarge)
            if (step.inputs.isEmpty() && step.dependencies.isEmpty()) Text("Nothing from earlier steps. Runs as soon as the Routine starts.", style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                preview?.resolvedInputs.orEmpty().forEach { input ->
                    Row(
                        Modifier.border(1.dp, amb.border, RoundedCornerShape(Amb.radiusControl)).padding(start = 8.dp).testTag("routines.step.${step.key}.input.${input.varName}"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(input.friendlyLabel.substringBefore(" ("), style = MaterialTheme.typography.labelMedium)
                        IconButton(onClick = { onChange(RoutineValidator.unbindInput(draft, step.key, input.varName)) }) { Icon(Icons.Outlined.Close, "Stop using ${input.friendlyLabel}") }
                    }
                }
            }
            val upstreamOptions = buildList {
                upstream.forEach { up ->
                    val name = up.title.ifBlank { up.key }
                    val who = agentLabel(agents, up.agentNpub)
                    if (step.inputs.values.none { it == "${up.key}.result" }) {
                        add(up.key to "$who · Final reply ($name)")
                    }
                    if (step.inputs.values.none { it == "${up.key}.data" }) {
                        add("${up.key}.data" to "$who · Saved data ($name)")
                    }
                }
            }
            if (upstreamOptions.isNotEmpty()) Picker(
                label = "Add",
                value = "Use an earlier reply or saved data…",
                options = upstreamOptions,
                enabled = true,
                tag = "routines.step.${step.key}.use",
            ) { choice ->
                if (choice.endsWith(".data")) {
                    onChange(RoutineValidator.bindSavedData(draft, step.key, choice.removeSuffix(".data")))
                } else {
                    onChange(RoutineValidator.bindFinalReply(draft, step.key, choice))
                }
            }
            if (preview != null && (preview.resolvedInputs.isNotEmpty() || step.expectedData != null || step.prompt.isNotBlank())) {
                TextButton(onClick = { showPreview = !showPreview }, modifier = Modifier.testTag("routines.step.${step.key}.previewToggle")) {
                    Text(if (showPreview) "Hide agent prompt preview" else "Preview agent prompt")
                }
                if (showPreview) {
                    StepPromptConventionPreviewCard(stepKey = step.key, preview = preview)
                }
            }
        }
        issues.forEach { Text(it, color = amb.destructive, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
private fun Picker(label: String, value: String, options: List<Pair<String, String>>, enabled: Boolean, tag: String, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium, color = Amb.colors.mutedForeground)
        Box {
            OutlinedButton(onClick = { open = true }, enabled = enabled && options.isNotEmpty(), modifier = Modifier.fillMaxWidth().testTag(tag)) {
                Text(value, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                options.forEach { (id, text) ->
                    DropdownMenuItem(text = { Text(text) }, onClick = { open = false; onPick(id) }, modifier = Modifier.testTag("$tag.option.$id"))
                }
            }
        }
    }
}

internal fun toggleNotice(active: Boolean): String =
    if (active) "Routine active. Scheduled runs resume from the next due time where the schedule is turned on on the Routine Mac."
    else "Routine paused. The Routine Mac skips scheduled runs while paused and does not catch them up."

private fun macName(r: RoutineReadiness) = r.deviceName ?: "the Routine Mac"

internal fun readinessBadge(r: RoutineReadiness): String = when {
    !r.active -> "Paused"
    r.stage == RoutineReadiness.Stage.ARMED -> "Armed"
    r.stage == RoutineReadiness.Stage.ON_DEMAND -> "On demand"
    else -> "Not armed"
}

/** One line that never lets "active" read as "will run": active/paused is this Routine's switch, armed is the Mac. */
internal fun readinessHeadline(r: RoutineReadiness): String {
    val armed = when (r.stage) {
        RoutineReadiness.Stage.NO_EDITION -> "not armed: save a version first"
        RoutineReadiness.Stage.AWAITING_ASSIGNMENT, RoutineReadiness.Stage.OLDER_VERSION_ASSIGNED -> "not armed: version not assigned to ${macName(r)}"
        RoutineReadiness.Stage.ASSIGNMENT_UNKNOWN -> "not confirmed armed: assignment not checked yet"
        RoutineReadiness.Stage.AWAITING_MAC_SCHEDULE -> "not confirmed armed: no scheduled run recorded yet"
        RoutineReadiness.Stage.ARMED -> "armed on ${macName(r)}"
        RoutineReadiness.Stage.ON_DEMAND -> "assigned to ${macName(r)}, runs on demand"
    }
    return when {
        r.active -> "Active · $armed"
        r.stage == RoutineReadiness.Stage.ARMED -> "Paused · armed on ${macName(r)}, scheduled runs are skipped"
        else -> "Paused · $armed"
    }
}

internal data class ReadinessStep(val title: String, val done: Boolean?, val detail: String)

/** The order of hands a scheduled Routine passes through before it runs. `done == null` means Android cannot tell yet. */
internal fun readinessSteps(r: RoutineReadiness): List<ReadinessStep> {
    val stage = r.stage
    val editionNo = r.edition?.versionNo
    val assigned = r.assigned
    val steps = mutableListOf(
        ReadinessStep(
            "1. Version saved",
            editionNo != null,
            if (editionNo != null) "Version $editionNo saved." else "Save a version to make it available for assignment.",
        ),
        ReadinessStep(
            "2. Assigned to ${macName(r)} by a channel custodian",
            if (stage == RoutineReadiness.Stage.ASSIGNMENT_UNKNOWN) null else assigned,
            when (stage) {
                RoutineReadiness.Stage.NO_EDITION -> "Save a version before assigning a device."
                RoutineReadiness.Stage.ASSIGNMENT_UNKNOWN -> "Could not check the assignment. Refresh when online."
                RoutineReadiness.Stage.OLDER_VERSION_ASSIGNED -> "${macName(r)} holds ${r.assignedVersionNo?.let { "version $it" } ?: "an earlier version"}. Assign version $editionNo to replace it."
                RoutineReadiness.Stage.AWAITING_ASSIGNMENT -> "A channel custodian assigns version $editionNo to the Routine Mac (Assign to device here, or on the Mac)."
                else -> "Version $editionNo is assigned."
            },
        ),
    )
    if (r.scheduled) steps += ReadinessStep(
        "3. Schedule turned on on ${macName(r)}",
        stage == RoutineReadiness.Stage.ARMED,
        if (stage == RoutineReadiness.Stage.ARMED) "Armed. Last scheduled run recorded ${r.lastScheduledRunAt.orEmpty().take(16).replace('T', ' ')}."
        else "On ${macName(r)}, open this Routine, then Run on this Mac › Enable Agent Host schedule. The Mac keeps this setting itself, so Android shows the schedule as armed only after its first scheduled run of this version. Check schedule activation after changing the assignment.",
    )
    steps += ReadinessStep(
        "${if (r.scheduled) 4 else 3}. Active or paused here",
        null,
        "Use the switch above to pause or resume. Paused: the Mac skips scheduled runs and does not catch them up. Active does not arm the schedule by itself.",
    )
    return steps
}

@Composable
private fun ReadinessChecklist(r: RoutineReadiness) {
    val amb = Amb.colors
    Column(Modifier.fillMaxWidth().ambCard(amb).testTag("routines.readinessSteps"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(if (r.scheduled) "Before daily runs start" else "Before it can run", style = MaterialTheme.typography.titleSmall)
        readinessSteps(r).forEach { step ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    when (step.done) { true -> "✓"; false -> "○"; null -> "·" },
                    color = if (step.done == true) amb.success else amb.mutedForeground,
                    fontWeight = FontWeight.SemiBold,
                )
                Column {
                    Text(step.title, style = MaterialTheme.typography.bodyMedium)
                    Text(step.detail, style = MaterialTheme.typography.bodySmall, color = amb.mutedForeground)
                }
            }
        }
    }
}

@Composable
internal fun RoutinePills(open: (String) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(onClick = { open("detail") }) { Text("Routine") }
        OutlinedButton(onClick = { open("run") }) { Text("Run") }
        Box {
            TextButton(onClick = { menu = true }) { Text("Actions") }
            androidx.compose.material3.DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                androidx.compose.material3.DropdownMenuItem(text = { Text("See Run") }, onClick = { menu = false; open("run") })
                androidx.compose.material3.DropdownMenuItem(text = { Text("Edit Routine") }, onClick = { menu = false; open("edit") })
            }
        }
    }
}

internal fun executionLabel(run: RoutineRunRecord) = when (run.state) {
    "claimed" -> "Claimed · outcome unconfirmed"
    "admitted", "queued" -> "Waiting"
    else -> runStateLabel(run.state)
}

internal fun RoutineRunRecord.dismissalToken(posted: Boolean): String? {
    if (completion.isNullOrBlank() || occurrenceId.isNullOrBlank() ||
        state !in setOf("completed", "succeeded", "failed", "cancelled")) return null
    val evidence = listOf(channelId, routineId, versionId, deviceId, occurrenceId, completion, state,
        error, errorCode, failedStep, outputs, steps, posted)
    return java.security.MessageDigest.getInstance("SHA-256").digest(evidence.toString().toByteArray())
        .joinToString("") { "%02x".format(it) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RunHistory(
    library: RoutineLibrary, routine: RoutineRecord, agents: List<RoutineAgentOption>,
    partition: String, chat: (RoutineRunRecord) -> (() -> Unit)?, enabled: Boolean, onAgain: () -> Unit,
    onLoadStepData: (suspend (RoutineRunRecord, RoutineStepResultRecord) -> String)? = null,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember { context.getSharedPreferences("routine-runs-$partition-${routine.id}", 0) }
    var hidden by remember { mutableStateOf(prefs.getStringSet("hidden", emptySet()).orEmpty().toSet()) }
    var undo by remember { mutableStateOf(emptySet<String>()) }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var dismissed by remember { mutableStateOf(false) }
    fun persist(next: Set<String>) {
        hidden = next
        prefs.edit().putStringSet("hidden", next).apply()
        selected = emptySet()
    }
    val runs = remember(library, routine.id) { library.combinedRunsForRoutine(routine.id, routine.channelId) }
    val editions = library.versionsByRoutine[routine.id].orEmpty().associateBy { it.id }
    fun device(r: RoutineRunRecord) = r.deviceId ?: editions[r.versionId]?.assignedDeviceId ?: "Unknown"
    val filters = listOf<Pair<String, (RoutineRunRecord) -> String>>(
        "Status" to { executionLabel(it) }, "Device" to { device(it) }, "Edition" to { it.versionId },
    )
    var choices by remember { mutableStateOf(emptyMap<String, String>()) }
    filters.forEach { (label, field) ->
        fun display(id: String): String = when (label) {
            "Edition" -> editions[id]?.let { "v${it.versionNo} · $id" } ?: id
            "Device" -> library.devices.find { it.id == id }?.let { "${it.name} · $id" } ?: id
            else -> id
        }
        Picker(label, choices[label]?.let(::display) ?: "All",
            listOf("" to "All") + runs.map(field).distinct().map { it to display(it) },
            true, "runs.$label") { id ->
            choices = if (id.isEmpty()) choices - label else choices + (label to id)
            selected = emptySet()
        }
    }
    val matched = runs.filter { r -> filters.all { (label, field) -> choices[label]?.let { it == field(r) } ?: true } }
    val rows = matched.map { r ->
        val open = chat(r)
        Triple(r, remember(r, open != null) { r.dismissalToken(open != null) }, open)
    }.filter { (_, token, _) -> (token != null && token in hidden) == dismissed }
    val eligible = rows.mapNotNull { it.second }.toSet()
    val picked = selected.intersect(eligible)
    FlowRow {
        TextButton(onClick = { dismissed = !dismissed; selected = emptySet() }) {
            Text(if (dismissed) "Show history" else "Show dismissed")
        }
        if (eligible.isNotEmpty()) TextButton(onClick = { selected = if (picked == eligible) emptySet() else eligible }) {
            Text(if (picked == eligible) "Clear selection" else "Select all")
        }
        if (picked.isNotEmpty()) TextButton(onClick = {
            undo = if (dismissed) emptySet() else picked
            persist(if (dismissed) hidden - picked else hidden + picked)
        }) { Text(if (dismissed) "Restore (${picked.size})" else "Dismiss here (${picked.size})") }
        if (undo.isNotEmpty()) TextButton(onClick = { persist(hidden - undo); undo = emptySet() }) { Text("Undo") }
    }
    val current = library.assignable(routine.id)
    if (current != null) OutlinedButton(onClick = onAgain, enabled = enabled && routine.isEnabled) {
        Text("Run again · new run on v${current.versionNo}")
    }
    Text("Only confirmed outcomes can be dismissed here. Manage saved answers and delivery retries on the execution device.", style = MaterialTheme.typography.bodySmall)
    if (routine.channelId !in library.ledgerHistory) Text("Shared history unavailable. Check access and refresh.")
    if (rows.isEmpty()) Text(if (runs.isEmpty()) "No runs yet." else "No matching runs.", modifier = Modifier.testTag("routines.noRuns"))
    rows.groupBy { (r, _, _) ->
        if (r.state == "running" && r.finishedAt == null) "Running"
        else runCatching { java.time.Instant.parse(r.queuedAt).atZone(ZoneId.systemDefault()).toLocalDate().toString() }.getOrDefault("Date unavailable")
    }.entries.sortedBy { it.key != "Running" }.forEach { (day, group) ->
        Text(day, style = MaterialTheme.typography.titleMedium)
        group.forEach { (r, token, open) ->
            val edition = editions[r.versionId]
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (token != null) androidx.compose.material3.Checkbox(token in picked, {
                    selected = if (it) selected + token else selected - token
                })
                Text("Edition ${edition?.versionNo ?: r.versionId} · ${if (r.deviceId == null) "Assigned" else "Device"} ${device(r)}")
            }
            RunCard(r, library.proposals[r.versionId]?.draft ?: library.draftsByVersion[r.versionId], agents, openChat = open, onLoadStepData = onLoadStepData)
        }
    }
}

internal fun runReport(r: RoutineRunRecord): String = buildString {
    appendLine("Routine ${r.routineId} · Channel ${r.channelId}")
    r.approvalId?.let { appendLine("Approval $it") }
    r.sourceId?.let { appendLine("Source $it") }
    appendLine("Record ${r.id} · Occurrence ${r.occurrenceId ?: "unconfirmed"}")
    appendLine("Edition ${r.versionId} · Device ${r.deviceId ?: "not recorded"}")
    appendLine("${r.triggerKind} · ${executionLabel(r)} · Queued ${r.queuedAt}")
    val duration = runCatching {
        java.time.Duration.between(java.time.Instant.parse(r.startedAt), java.time.Instant.parse(r.finishedAt))
            .takeUnless { it.isNegative }?.toString()
    }.getOrNull()
    appendLine("Start ${r.startedAt ?: "unknown"} · End ${r.finishedAt ?: "unknown"} · Duration ${duration ?: "needs both timestamps"}")
    r.completion?.let { appendLine("Completion $it") }
    r.error?.let { appendLine("${r.errorCode.orEmpty()} $it") }
    appendLine("Final output · ${r.outputs ?: "No separate output recorded. See step answers."}")
    if (!r.fromLedger && r.summary.isNotBlank()) appendLine(r.summary)
    r.steps.forEach {
        appendLine("Step ${it.stepKey} · ${it.id} · ${it.agentNpub ?: "Agent unknown"} · ${it.state} · Attempt ${it.attempt}")
        appendLine("Inputs ${it.inputsJson ?: "not recorded"}")
        if (it.result.isNotBlank()) appendLine("Result ${it.result}")
        it.dataJson?.takeIf { d -> d.isNotBlank() }?.let { d -> appendLine("Saved data $d") }
        if (it.dataOmitted && it.dataJson == null) appendLine("Saved data omitted from summary (stored in NStack)")
        if (it.repairAttempted) appendLine("Repair attempted: true")
        it.validationErrors.forEach { ve -> appendLine("Validation error ${ve.displayText()}") }
        it.error?.let { error -> appendLine(error) }
    }
}

@Composable
private fun RunEvidence(r: RoutineRunRecord, openChat: (() -> Unit)?) {
    val clipboard = LocalClipboardManager.current
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val report = remember(r) { runReport(r) }
    var result by remember { mutableStateOf("") }
    val export = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) scope.launch {
            result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    checkNotNull(context.contentResolver.openOutputStream(uri)).bufferedWriter().use { it.write(report) }
                    "Exported"
                } catch (_: Exception) { "Export failed. Check the destination." }
            }
        }
    }
    Text(if (r.completion != null) "Sync · confirmed" else "Sync · no completion receipt")
    Text(if (openChat != null) "Delivery · post found" else "Delivery · no linked post verified here")
    Text(runReport(r.copy(steps = emptyList(), error = null)), style = MaterialTheme.typography.bodySmall)
    Row {
        TextButton(onClick = { clipboard.setText(AnnotatedString(report)) }) { Text("Copy") }
        TextButton(onClick = { export.launch("run-${r.id}.txt") }) { Text("Export") }
        if (openChat != null) TextButton(onClick = openChat) { Text("Open chat") }
    }
    if (result.isNotEmpty()) Text(result)
}

@Composable
private fun DeleteRoutineAction(partition: String, routine: RoutineRecord, enabled: Boolean, tag: String, onDelete: () -> Unit) {
    var confirming by remember(partition, routine.id, routine.channelId, routine.rowVersion) { mutableStateOf(false) }
    val color = if (enabled) Amb.colors.destructive else Amb.colors.mutedForeground
    TextButton(onClick = { confirming = true }, enabled = enabled, modifier = Modifier.testTag(tag)) {
        Text("Delete Routine", color = color)
    }
    if (confirming) AlertDialog(
        onDismissRequest = { confirming = false },
        title = { Text("Delete “${routine.name}”?") },
        text = { Text("This removes the Routine across devices and stops future schedules, triggers and manual runs. Work already underway can finish. Past runs and chat messages are kept.") },
        confirmButton = { TextButton(onClick = { confirming = false; onDelete() }, enabled = enabled) { Text("Delete", color = color) } },
        dismissButton = { TextButton(onClick = { confirming = false }) { Text("Cancel") } },
    )
}
