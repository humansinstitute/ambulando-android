package studio.otherstuff.ambulando.app

import androidx.compose.runtime.*
import kotlinx.coroutines.CancellationException
import studio.otherstuff.ambulando.app.ui.inbox.*
import studio.otherstuff.ambulando.app.ui.nav.LocalAppServices
import studio.otherstuff.ambulando.app.ui.nav.ScreenScope
import studio.otherstuff.ambulando.app.ui.nav.WorkRoute
import studio.otherstuff.ambulando.core.appdata.FreshCoreCanonicalIds
import studio.otherstuff.ambulando.core.appdata.TypedInboxApprovalException
import studio.otherstuff.ambulando.core.appdata.TypedInboxState
import studio.otherstuff.ambulando.core.inbox.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.sync.SyncScheduler
import studio.otherstuff.ambulando.core.transport.WorkspaceRecord
import studio.otherstuff.ambulando.core.transport.jsonObjectOf
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import java.time.Instant
import java.util.UUID

private data class CapturedInboxBoundary(
    val connection: ConnectionRecord,
    val workspace: WorkspaceRecord,
    val boundary: WorkspaceBoundary,
    val store: LocalStore,
    val scheduler: SyncScheduler,
)

/**
 * Local-first connected host for [PersonalInboxScreen].
 *
 * Reads persisted SQLite state immediately through `liveQuery(ScreenInvalidation.personalInbox(workspaceId))`.
 * Every UI action captures the full `(connection, workspace, boundary, store, scheduler)` synchronously BEFORE
 * entering `model.act` so a rapid workspace switch can never enqueue old workspace IDs into a newly active store.
 * Automatic reconnect/poll outbox draining is kicked by the workspace runtime's write-gated scheduler
 * ([studio.otherstuff.ambulando.core.workspaces.WorkspaceApplicationRuntime.drainPendingWrites]); no second loop, works offscreen.
 */
@Composable
fun ConnectedPersonalInboxScreen(
    model: AppModel,
    screen: ScreenScope,
    openCaptureInitial: Boolean = false,
) {
    val services = LocalAppServices.current
    val activeEntry = model.activeEntry
    val activeRuntime = model.active
    val activeStore = model.store
    val activeBoundaryId = model.activeBoundaryId

    // Only the exact runtime of this boundary supplies the partition and scoped scheduler: while a switch is in flight
    // model.store/model.engine can still be the unattached store or the shared engine.
    val captured = remember(screen.workspaceId, activeEntry, activeRuntime, activeBoundaryId) {
        val entry = activeEntry ?: return@remember null
        val runtime = activeRuntime ?: return@remember null
        if (entry.workspace.id != screen.workspaceId) return@remember null
        val boundary = WorkspaceBoundary.of(entry.connection, entry.workspace)
        if (activeBoundaryId != boundary.id || runtime.boundary != boundary) return@remember null
        CapturedInboxBoundary(
            connection = entry.connection,
            workspace = entry.workspace,
            boundary = boundary,
            store = runtime.store,
            scheduler = runtime.engine,
        )
    }

    var statusNotice by remember(screen, captured?.boundary?.id) { mutableStateOf<String?>(null) }
    var refreshing by remember(screen, captured?.boundary?.id) { mutableStateOf(true) }
    // Autopilot setup for this Inbox: the preferred agent (may be null) while the enrollment dialog is open.
    var enrollment by remember(screen, captured?.boundary?.id) { mutableStateOf<Pair<String, String?>?>(null) }
    // Cleared when this Inbox leaves composition, so a late confirmation never navigates from elsewhere.
    val inFront = remember(screen) { java.util.concurrent.atomic.AtomicBoolean(true) }
    DisposableEffect(screen) { inFront.set(true); onDispose { inFront.set(false) } }
    var openCapture by remember(screen, openCaptureInitial) { mutableStateOf(openCaptureInitial) }
    // The exact one-time Inbox update a typed workspace's manager may approve; the profile is held with its review, never inferred later.
    var inboxUpdate by remember(screen, captured?.boundary?.id) { mutableStateOf<Pair<studio.otherstuff.ambulando.core.appdata.TypedInboxPackage.Profile, InboxUpdateReviewUi>?>(null) }

    val snapshot by remember(screen, captured?.store, captured?.boundary?.id) {
        val queryStore = captured?.store ?: activeStore
        queryStore.liveQuery(ScreenInvalidation.personalInbox(screen.workspaceId)) {
            val directory = queryStore.reader.directoryMembers(screen.workspaceId)
            val members = directory.associate { it.actorId to it.npub }
            val agents = directory.filter { it.kind == "agent" }.map {
                PersonalInboxAgentOption(
                    actorId = it.actorId,
                    npub = it.npub,
                    displayName = it.displayName?.takeIf { n -> n.isNotBlank() } ?: it.npub.take(16),
                )
            }
            // Only the viewer's canonical binding/channel in this exact boundary; nothing else enters the Inbox.
            val keys = captured?.boundary?.let { PersonalInboxKeys.of(it.workspaceId, it.appNpub, it.signerNpub) }
                ?: return@liveQuery InboxViewSnapshot(agents = agents)
            val binding = queryStore.reader.personalInboxBinding(keys)
            val active = queryStore.reader.personalInboxActiveCards(keys, members)
            val processed = queryStore.reader.personalInboxProcessedCards(keys, members)
            val agentRoster = queryStore.reader.workspaceAgents(screen.workspaceId)
            val connected = if (captured?.workspace?.raw?.get("ambulando_core") == null) PersonalInboxProtocol.isTypedRuntimeConnected(binding, agentRoster)
                else PersonalInboxProtocol.isRuntimeConnected(binding, agentRoster)
            InboxViewSnapshot(binding, active, processed, agents, connected)
        }
    }.collectAsState(InboxViewSnapshot())

    // collectAsState keeps the previous flow's value until the re-keyed query emits; never act on another workspace's rows.
    val binding = snapshot.binding?.takeIf { it.workspaceId == screen.workspaceId }
    // The one Chief of Staff is assigned in Settings (cached locally, so it is present offline and after relaunch). The binding
    // only mirrors it; a stale value from another workspace or a conflicting legacy binding never wins over it.
    val workspaceAssignment = model.chiefOfStaffAssignment
    val derivedCos = PersonalInboxChiefOfStaff.derive(screen.workspaceId, workspaceAssignment, binding)
    val cos = derivedCos.copy(displayName = derivedCos.displayName ?: snapshot.agents.firstOrNull { it.npub == derivedCos.npub }?.displayName)
    val cosName = cos.displayName

    // Targeted Inbox sync + outbox drain on screen open. Preserves CancellationException and surfaces sync errors.
    LaunchedEffect(captured?.boundary?.id, cos.npub, cos.reconcile, model.inboxRecoveryGeneration) {
        val ctx = captured ?: return@LaunchedEffect
        if (ctx.workspace.accessRemoved) return@LaunchedEffect
        refreshing = true
        val err = try {
            model.syncAndDrainPersonalInboxFor(
                connection = ctx.connection,
                workspace = ctx.workspace,
                boundary = ctx.boundary,
                targetStore = ctx.store,
                scheduler = ctx.scheduler,
                background = false,
                includeFailed = false,
                // An assigned Chief of Staff with no Inbox binding yet is provisioned from that assignment, not asked for again.
                provisionIfMissing = cos.reconcile && cos.isAssigned,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.message ?: "Could not refresh Inbox; cached captures preserved."
        }
        if (model.activeBoundaryId == ctx.boundary.id) { statusNotice = err; refreshing = false }
    }

    // Local evidence only, so it is known offline; null until read. Decides whether "Connect" can help at all.
    val availability by remember(captured?.boundary?.id) {
        model.catalog.liveQuery({ it.table == StoreTable.APP_STATE || it.table == StoreTable.CONNECTIONS }) {
            captured?.let { model.personalInboxAvailability(it.connection, it.workspace, it.boundary) }
        }
    }.collectAsState(null)

    val actions = remember(screen, captured, binding, cos) {
        object : PersonalInboxActions {
            // Suggestions are this Inbox's own workspace only: nothing is offered once another workspace/boundary is selected.
            override suspend fun localMentionCandidates(query: String) =
                if (captured != null && model.activeBoundaryId == captured.boundary.id) model.localMentionCandidates(query) else emptyList()
            override suspend fun mentionCandidates(query: String) =
                if (captured != null && model.activeBoundaryId == captured.boundary.id) model.mentionCandidates(query) else emptyList()

            override fun capture(text: String, onLocalSave: (error: String?) -> Unit) {
                val trimmed = text.trim()
                val ctx = captured ?: return onLocalSave("This workspace is not ready for captures yet.")
                if (trimmed.isEmpty()) return onLocalSave("Write something to capture.")
                if (ctx.workspace.accessRemoved) return onLocalSave("You no longer have access to this workspace.")
                statusNotice = null
                val operationId = UUID.randomUUID().toString().lowercase()
                val channelId = FreshCoreCanonicalIds.personalInboxChannel(ctx.workspace.id, ctx.workspace.appNpub, ctx.connection.signerNpub)
                val captureId = UUID.nameUUIDFromBytes("${ctx.boundary.id}|personal-inbox|capture-item|$operationId".toByteArray()).toString()
                val messageId = UUID.nameUUIDFromBytes("${ctx.boundary.id}|personal-inbox|capture-message|$operationId".toByteArray()).toString()
                val threadId = UUID.nameUUIDFromBytes("${ctx.boundary.id}|personal-inbox|capture-thread|$operationId".toByteArray()).toString()
                val capturedAt = Instant.now().toString()
                val payload = PersonalInboxProtocol.captureOutboxPayload(trimmed, operationId, capturedAt)
                model.act {
                    // Write strictly to the captured boundary's partitioned store (never re-reading model.store).
                    // The modal closes only after this local commit; sending continues in the background.
                    try { ctx.store.writer.enqueuePersonalInboxCapture(
                        workspaceId = ctx.workspace.id,
                        channelId = channelId,
                        captureId = captureId,
                        messageId = messageId,
                        threadId = threadId,
                        operationId = operationId,
                        body = trimmed,
                        attachmentsJson = "[]",
                        payloadJson = payload,
                        capturedAt = capturedAt,
                    ) } catch (e: CancellationException) {
                        onLocalSave("Capture was not saved; try again.")
                        throw e
                    } catch (e: Exception) {
                        onLocalSave(e.message ?: "Capture was not saved; try again.")
                        return@act
                    }
                    onLocalSave(null)
                    val err = try {
                        model.syncAndDrainPersonalInboxFor(
                            connection = ctx.connection,
                            workspace = ctx.workspace,
                            boundary = ctx.boundary,
                            targetStore = ctx.store,
                            scheduler = ctx.scheduler,
                            background = false,
                            includeFailed = false,
                            onlyCaptureItemId = captureId,
                            provisionIfMissing = true,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        e.message ?: "Saved offline; will sync automatically when connected."
                    }
                    if (err != null && model.activeBoundaryId == ctx.boundary.id) statusNotice = err
                }
            }

            override fun selectOption(card: PersonalInboxCard, option: PersonalInboxOption) {
                val ctx = captured ?: return
                if (ctx.workspace.accessRemoved) return
                if (card.capture.workspaceId != ctx.workspace.id) return
                if (!option.isSupportedPayload) {
                    statusNotice = "Unsupported action payload (${option.actionKind} v${option.payloadVersion}). Update Ambulando to execute this option."
                    return
                }
                statusNotice = null
                val operationId = UUID.randomUUID().toString().lowercase()
                val payload = PersonalInboxProtocol.encodeSelectionOutboxPayload(card.capture, card.proposal, option)
                model.act {
                    val fenced = ctx.store.writer.enqueuePersonalInboxSelection(
                        workspaceId = ctx.workspace.id,
                        captureItemId = card.capture.id,
                        processingGeneration = card.capture.processingGeneration,
                        operationId = operationId,
                        payloadJson = payload,
                    )
                    if (!fenced) {
                        // Reconcile the existing persisted operationId rather than creating a second one!
                        val err = try {
                            model.syncAndDrainPersonalInboxFor(
                                connection = ctx.connection,
                                workspace = ctx.workspace,
                                boundary = ctx.boundary,
                                targetStore = ctx.store,
                                scheduler = ctx.scheduler,
                                background = false,
                                includeFailed = true,
                                onlyCaptureItemId = card.capture.id,
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            e.message
                        }
                        if (model.activeBoundaryId == ctx.boundary.id) {
                            statusNotice = err ?: "Reconciling your in-progress selection."
                        }
                        return@act
                    }
                    val err = try {
                        model.syncAndDrainPersonalInboxFor(
                            connection = ctx.connection,
                            workspace = ctx.workspace,
                            boundary = ctx.boundary,
                            targetStore = ctx.store,
                            scheduler = ctx.scheduler,
                            background = false,
                            includeFailed = false,
                            onlyCaptureItemId = card.capture.id,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        e.message ?: "Could not submit selection; your capture is still active."
                    }
                    if (err != null && model.activeBoundaryId == ctx.boundary.id) statusNotice = err
                    if (option.isChatHandoff) openConfirmedChatHandoff(
                        ctx.store, PersonalInboxKeys.of(ctx.boundary.workspaceId, ctx.boundary.appNpub, ctx.boundary.signerNpub), card.capture.id,
                        stillCurrent = { inFront.get() && model.activeBoundaryId == ctx.boundary.id },
                    ) { channelId, threadId -> openDestination(channelId, threadId) }
                }
            }

            override fun handoffToCosChat(card: PersonalInboxCard) {
                val cosNpub = cos.npub ?: return
                val existingChatOption = card.proposal?.options?.firstOrNull { it.isChatHandoff && it.actionKind == "send_cos_dm_thread" }
                val chatOption = existingChatOption ?: run {
                    val (body, mentions) = PersonalInboxProtocol.buildChatHandoffPayload(card.sourceBody, cosNpub, cosName)
                    PersonalInboxOption(
                        id = "chat_cos_dm",
                        proposalId = card.proposal?.id ?: "",
                        optionKey = "chat_cos_dm",
                        presentationOrder = (card.proposal?.options?.size ?: 0) + 1,
                        isRecommendation = false,
                        isChatHandoff = true,
                        label = "Talk it through with ${cosName ?: "Chief of Staff"}",
                        rationale = "Start a contextual thread in your Chief of Staff DM",
                        actionKind = "send_cos_dm_thread",
                        payloadVersion = 1,
                        destinationScopeId = null,
                        destinationChannelId = null,
                        destinationThreadId = null,
                        destinationLabel = "Chief of Staff DM",
                        preparedBody = body,
                        preparedMentions = mentions,
                        actionPayloadJson = "{\"handoff_mode\":\"canonical_cos_dm\"}",
                        referencedSourcesJson = "[]",
                        preconditionsJson = "{\"requires_cos_binding\":true}",
                    )
                }
                selectOption(card, chatOption)
            }

            override fun archiveCapture(card: PersonalInboxCard) {
                val archiveOption = PersonalInboxOption(
                    id = "archive_capture",
                    proposalId = card.proposal?.id ?: "",
                    optionKey = "archive_capture",
                    presentationOrder = 99,
                    isRecommendation = false,
                    isChatHandoff = false,
                    label = "Archive",
                    rationale = null,
                    actionKind = "archive_capture",
                    payloadVersion = 1,
                    destinationScopeId = null,
                    destinationChannelId = null,
                    destinationThreadId = null,
                    destinationLabel = "Archived",
                    preparedBody = "Archive capture",
                    preparedMentions = emptyList(),
                    actionPayloadJson = "{}",
                    referencedSourcesJson = "[]",
                    preconditionsJson = "{}",
                )
                selectOption(card, archiveOption)
            }

            override fun retryCard(card: PersonalInboxCard) {
                val ctx = captured ?: return
                if (card.capture.workspaceId != ctx.workspace.id) return
                statusNotice = null
                model.act {
                    // A failed or expired preparation (nothing local pending) is prepared again under the next generation;
                    // any local capture/selection keeps its exact operation and is only reconciled. The store refuses a
                    // re-preparation whenever such an operation exists.
                    val prepare = card.preparationState in setOf(PreparationDisplayState.FAILED, PreparationDisplayState.EXPIRED) &&
                        card.selection == null && card.handoff == null && !card.isPendingOffline
                    if (prepare) {
                        val retryOp = UUID.randomUUID().toString().lowercase()
                        ctx.store.writer.enqueuePersonalInboxRetry(
                            workspaceId = ctx.workspace.id,
                            captureItemId = card.capture.id,
                            processingGeneration = card.capture.processingGeneration,
                            operationId = retryOp,
                            payloadJson = jsonObjectOf("capture_item_id" to card.capture.id,
                                "processing_generation" to card.capture.processingGeneration.toString()).toString(),
                        )
                    }
                    // Reconciles the exact persisted operationId & payload for this capture (never a new ID or broad model.refresh()).
                    val err = try {
                        model.syncAndDrainPersonalInboxFor(
                            connection = ctx.connection,
                            workspace = ctx.workspace,
                            boundary = ctx.boundary,
                            targetStore = ctx.store,
                            scheduler = ctx.scheduler,
                            background = false,
                            includeFailed = true,
                            onlyCaptureItemId = card.capture.id,
                            provisionIfMissing = true,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        e.message ?: "Retry failed; your capture remains safely preserved."
                    }
                    if (err != null && model.activeBoundaryId == ctx.boundary.id) statusNotice = err
                }
            }

            override fun openDestination(channelId: String, threadId: String?) {
                val ctx = captured ?: return
                if (threadId != null) services.open(WorkRoute.Thread(ctx.workspace.id, channelId, threadId))
                else services.open(WorkRoute.Channel(ctx.workspace.id, channelId))
            }

            override fun openChiefOfStaffSettings() {
                val ctx = captured ?: return
                services.open(WorkRoute.ChiefOfStaff(ctx.workspace.id))
            }

            override fun connectAutopilot(preferredAgentNpub: String?) {
                val ctx = captured ?: return
                statusNotice = null
                if (ctx.workspace.raw["ambulando_core"] == null) {
                    // A typed workspace has no per-Inbox enrolment: the assigned agent already holds its exact grant, so connecting is only
                    // pinning the Inbox runtime to Autopilot for the agent Settings assigned. It never assigns or picks an agent.
                    val agent = cos.npub ?: return
                    model.act {
                        try {
                            model.assignPersonalInboxChiefOfStaffFor(ctx.connection, ctx.workspace, ctx.boundary, ctx.store, ctx.scheduler, agentNpub = agent, displayName = cos.displayName, runtimeKind = "autopilot")
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { if (model.activeBoundaryId == ctx.boundary.id) statusNotice = e.message ?: "Could not set the Inbox runtime." }
                    }
                    return
                }
                model.act {
                    // Enrollment attaches to the viewer's own Inbox channel, so it must exist first (unassigned is fine).
                    val ready = try {
                        if (binding == null) model.assignPersonalInboxChiefOfStaffFor(
                            ctx.connection, ctx.workspace, ctx.boundary, ctx.store, ctx.scheduler,
                            agentNpub = null, displayName = null, runtimeKind = null,
                        )
                        true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (model.activeBoundaryId == ctx.boundary.id) statusNotice = e.message ?: "Could not prepare your Inbox for agent setup."
                        false
                    }
                    if (ready && inFront.get() && model.activeBoundaryId == ctx.boundary.id) {
                        enrollment = PersonalInboxKeys.of(ctx.boundary.workspaceId, ctx.boundary.appNpub, ctx.boundary.signerNpub).channelId to preferredAgentNpub
                    }
                }
            }

            override fun reviewInboxUpdate() {
                val ctx = captured ?: return
                model.act {
                    val offer = try { model.typedInboxUpdateOffer(ctx.connection, ctx.workspace, ctx.boundary) } catch (e: CancellationException) { throw e } catch (e: Exception) { TypedInboxUpdateOffer.Nothing(e.message ?: "Could not check this workspace.") }
                    if (model.activeBoundaryId != ctx.boundary.id) return@act
                    when (offer) {
                        is TypedInboxUpdateOffer.Offer -> inboxUpdate = offer.profile to InboxUpdateReviewUi(offer.summary)
                        is TypedInboxUpdateOffer.Nothing -> statusNotice = offer.message
                    }
                }
            }

            override fun approveInboxUpdate() {
                val ctx = captured ?: return
                val (profile, review) = inboxUpdate ?: return
                if (review.busy) return
                inboxUpdate = profile to review.copy(busy = true, error = null)
                model.act {
                    val failure = try {
                        when (val state = model.approveTypedInboxUpdate(ctx.connection, ctx.workspace, ctx.boundary, profile)) {
                            is TypedInboxState.Ready -> null
                            else -> "The update was approved but the Inbox tables are not ready yet (${state::class.simpleName}). Refresh in a moment."
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (e: TypedInboxApprovalException) {
                        // Whether you may approve is Tower's decision (workspace.manage), never this screen's label of your role.
                        when (e.code) {
                            "unavailable" -> "Tower does not let you approve this update; only a workspace manager can."
                            "manifest_conflict", "approval_order_conflict" -> "This workspace's data changed while you were reviewing. Close this and review again."
                            "approved_readback_mismatch", "staged_manifest_mismatch", "approved_manifest_mismatch" -> "Tower's answer did not match the reviewed update, so nothing was approved or written to your Inbox. Your captures are safe on this phone."
                            else -> "Tower refused the update (${e.code}). Your captures are safe on this phone."
                        }
                    }
                    catch (e: Exception) { e.message ?: "Could not approve the update." }
                    if (model.activeBoundaryId != ctx.boundary.id) return@act
                    if (failure == null) {
                        inboxUpdate = null; statusNotice = null
                        try { model.syncAndDrainPersonalInboxFor(ctx.connection, ctx.workspace, ctx.boundary, ctx.store, ctx.scheduler, background = false, provisionIfMissing = cos.reconcile && cos.isAssigned) }
                        catch (e: CancellationException) { throw e } catch (e: Exception) { statusNotice = e.message }
                    } else inboxUpdate = profile to review.copy(busy = false, error = failure)
                }
            }

            override fun dismissInboxUpdate() { inboxUpdate = null }

            override fun refresh() {
                val ctx = captured ?: return
                refreshing = true
                model.act {
                    val err = try {
                        model.syncAndDrainPersonalInboxFor(
                            connection = ctx.connection,
                            workspace = ctx.workspace,
                            boundary = ctx.boundary,
                            targetStore = ctx.store,
                            scheduler = ctx.scheduler,
                            background = false,
                            includeFailed = false,
                            provisionIfMissing = false,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        e.message ?: "Could not refresh Inbox; cached captures preserved."
                    }
                    if (model.activeBoundaryId == ctx.boundary.id) { statusNotice = err; refreshing = false }
                }
            }
        }
    }

    enrollment?.let { (inboxChannelId, preferred) ->
        val ctx = captured
        if (ctx == null) { enrollment = null; return@let }
        InboxAgentEnrollment(model, inboxChannelId, preferred, onConnected = { review, _ ->
            // Enrollment is the connection, not an assignment: only the workspace's own Chief of Staff may be bound, pinned to Autopilot.
            if (review.botNpub == cos.npub) {
                model.act {
                    try {
                        model.assignPersonalInboxChiefOfStaffFor(
                            ctx.connection, ctx.workspace, ctx.boundary, ctx.store, ctx.scheduler,
                            agentNpub = cos.npub, displayName = cos.displayName ?: review.profileLabel, runtimeKind = "autopilot",
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (model.activeBoundaryId == ctx.boundary.id) statusNotice = e.message ?: "Could not finish connecting your Chief of Staff to this Inbox."
                    }
                }
            } else if (model.activeBoundaryId == ctx.boundary.id) {
                statusNotice = "That agent is not your workspace Chief of Staff. Connect ${cosName ?: "your Chief of Staff"}, or change the assignment once in Settings."
            }
        }) { enrollment = null }
    }

    PersonalInboxScreen(
        state = PersonalInboxUiState(
            activeCards = snapshot.active.filter { it.capture.workspaceId == screen.workspaceId },
            processedCards = snapshot.processed.filter { it.capture.workspaceId == screen.workspaceId },
            binding = binding,
            cos = cos,
            statusNotice = statusNotice,
            refreshing = refreshing,
            canCapture = captured != null && !captured.workspace.accessRemoved && activeBoundaryId == captured.boundary.id,
            captureBoundaryId = captured?.boundary?.id,
            runtimeConnected = binding != null && snapshot.runtimeConnected,
            syncAvailable = availability == null || availability == PersonalInboxAvailability.Available,
            // Core connects an agent to the Inbox channel; a typed workspace's agent is connected through its assignment, not a screen.
            canConnectRuntime = captured?.workspace?.raw?.get("ambulando_core") != null || (cos.isAssigned && cos.runtimeKind == null),
            canReviewInboxUpdate = captured != null && captured.workspace.raw["ambulando_core"] == null && captured.workspace.ownerNpub == captured.boundary.signerNpub &&
                availability == PersonalInboxAvailability.TypedWorkspace,
            inboxUpdateReview = inboxUpdate?.second,
        ),
        actions = actions,
        openCaptureInitial = openCapture,
        onCaptureModalConsumed = { openCapture = false },
    )
}

private data class InboxViewSnapshot(
    val binding: PersonalInboxBinding? = null,
    val active: List<PersonalInboxCard> = emptyList(),
    val processed: List<PersonalInboxCard> = emptyList(),
    val agents: List<PersonalInboxAgentOption> = emptyList(),
    val runtimeConnected: Boolean = false,
)

/**
 * After a chat handoff is sent, opens its confirmed CoS conversation only while the originating Inbox is still the
 * screen in front of the same boundary. A failed or uncertain handoff leaves the card recoverable; one confirmed later
 * (offline, after a switch) stays in Processed history and never pulls another workspace's screen away.
 */
internal suspend fun openConfirmedChatHandoff(
    store: LocalStore,
    keys: PersonalInboxKeys,
    captureId: String,
    stillCurrent: () -> Boolean,
    open: (channelId: String, threadId: String?) -> Unit,
): Boolean {
    val handoff = store.reader.personalInboxProcessedCards(keys, emptyMap())
        .firstOrNull { it.capture.id == captureId }?.handoff
        ?.takeIf { it.status == "confirmed" && it.actionKind == "send_cos_dm_thread" } ?: return false
    val channelId = handoff.destinationChannelId ?: return false
    if (!stillCurrent()) return false
    open(channelId, handoff.destinationThreadId)
    return true
}
