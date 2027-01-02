package studio.otherstuff.ambulando.core.agentcontrol

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.transport.TowerError

/** UI/controller state emitted to Compose without ever blocking navigation or rendering on network/crypto. */
sealed interface AgentControlUiState {
    data object Loading : AgentControlUiState
    data class Uninitialized(val ownerNpub: String) : AgentControlUiState
    data class Ready(
        val view: ControlPlaneView,
        val refreshing: Boolean = false,
        val streamConnected: Boolean = false,
        val lastError: String? = null,
    ) : AgentControlUiState
    data class AccessRevoked(val reason: String) : AgentControlUiState
    data class Unavailable(val message: String, val cached: ControlPlaneView? = null) : AgentControlUiState
}

/**
 * High-level account-scoped orchestrator for `nstack-agent-cp-v1` on Android.
 *
 * Responsibilities:
 * - Instant local-first load from encrypted [cache] (bound to `(origin, ownerNpub, signerNpub)`).
 * - Fail-closed verification on every snapshot: verifies owner's `delegation_policy_sig`, enforces monotonic
 *   `(current_epoch, policy_rev)` anti-rollback floors, unwraps `K(epoch)` via NIP-44 v2, verifies every device's
 *   `meta_sig` and every agent's `desired_sig` / `reported_sig`, and decrypts envelopes with exact AAD.
 * - Keeps `K(epoch)` in memory only (cleared on [close] / lock / workspace-account switch).
 * - Handles one-tap owner approvals (`state = "active"`), agent create/edit/remove,
 *   device pairing/revocation, delegate add/edit/revocation, and automatic atomic `POST /rotate` whenever a
 *   device is revoked or a delegate is removed/narrowed/immediately expired.
 * - Re-uses SSE `/stream` with cursor recovery (`410 cursor_expired` → re-snapshot, `session_expired` → fresh NIP-98
 *   reconnect, `access_revoked` → terminal stop).
 */
class AgentControlController(
    val boundary: AgentControlBoundary,
    private val client: AgentControlClient,
    private val signer: EventSigner,
    private val nip44: suspend (peerHex: String, text: String, decrypt: Boolean) -> String,
    private val cache: AgentControlCacheStore = MemoryAgentControlCache(),
    private val membershipTarget: ((String) -> AgentMembershipTarget?)? = null,
    private val clock: () -> Instant = Instant::now,
) {
    private val mutex = Mutex()
    private val _state = MutableStateFlow<AgentControlUiState>(AgentControlUiState.Loading)
    val state: StateFlow<AgentControlUiState> = _state.asStateFlow()

    private var cachedEpoch: Long = 0L
    private var cachedKey: ByteArray? = null
    private var currentView: ControlPlaneView? = null
    private var currentWire: ControlPlaneSnapshotWire? = null
    /** Exact decrypted plaintext bytes per agent_id from the latest verified snapshot so rotation re-seals unchanged bytes. */
    private val verifiedDesiredPlaintextBytes = HashMap<String, ByteArray>()
    private var floor: AgentControlFloor = AgentControlFloor()

    val isOwner: Boolean get() = boundary.signerNpub == boundary.ownerNpub
    private val ownerQueryParam: String? get() = if (isOwner) null else boundary.ownerNpub

    /** Synchronous/fast local cache load so Compose opens the Agents screen instantaneously. */
    suspend fun loadCached(): ControlPlaneView? = mutex.withLock {
        if (currentView != null) return@withLock currentView
        val record = cache.read(boundary)
        if (record != null) {
            floor = record.floor
            currentView = record.view
            if (record.view != null) {
                _state.value = if (record.view.initialized) {
                    AgentControlUiState.Ready(record.view, refreshing = true)
                } else {
                    AgentControlUiState.Uninitialized(boundary.ownerNpub)
                }
            }
        }
        currentView
    }

    /** Clears sensitive in-memory key material (call on lock, sign-out, or account change). */
    suspend fun clearSensitiveMemory() = mutex.withLock {
        cachedKey?.fill(0)
        cachedKey = null
        cachedEpoch = 0L
    }

    /** Fetches authoritative snapshot from NStack, verifies signatures/AAD/floors, decrypts, and persists cache. */
    suspend fun refresh(): ControlPlaneView? = mutex.withLock {
        refreshLocked()
    }

    private suspend fun refreshLocked(): ControlPlaneView? {
        val existing = currentView
        if (existing != null && existing.initialized) {
            val prev = _state.value as? AgentControlUiState.Ready
            _state.value = AgentControlUiState.Ready(
                view = existing,
                refreshing = true,
                streamConnected = prev?.streamConnected == true,
                lastError = null,
            )
        }
        val wire = try {
            client.snapshotOrNull(ownerQueryParam)
        } catch (e: CancellationException) {
            throw e
        } catch (e: TowerError.Http) {
            if (e.status == 403 && e.code in setOf("forbidden", "delegate_expired", "device_revoked")) {
                clearKeyLocked()
                _state.value = AgentControlUiState.AccessRevoked("Access revoked (${e.code}).")
                return null
            }
            val msg = if (e.status == 404) {
                "Encrypted agent control plane is not enabled on this NStack server yet."
            } else {
                e.message ?: "Could not refresh agent control plane."
            }
            _state.value = if (existing != null && existing.initialized) {
                AgentControlUiState.Ready(existing, refreshing = false, lastError = msg)
            } else {
                AgentControlUiState.Unavailable(msg, cached = existing)
            }
            return existing
        } catch (e: Exception) {
            val msg = e.message ?: "Could not reach NStack."
            _state.value = if (existing != null && existing.initialized) {
                AgentControlUiState.Ready(existing, refreshing = false, lastError = msg)
            } else {
                AgentControlUiState.Unavailable(msg, cached = existing)
            }
            return existing
        }

        if (wire == null) {
            // Owner received 404 account_not_initialized.
            if (floor.epochFloor > 0L) {
                val msg = "Rollback detected: control plane was previously initialized at epoch ${floor.epochFloor}."
                _state.value = AgentControlUiState.Unavailable(msg, cached = existing)
                return existing
            }
            currentWire = null
            val uninitView = ControlPlaneView(
                origin = boundary.origin,
                ownerNpub = boundary.ownerNpub,
                signerNpub = boundary.signerNpub,
                initialized = false,
                currentEpoch = 0L,
                policyRev = 0L,
                delegates = emptyList(),
                devices = emptyList(),
                agents = emptyList(),
                cursor = 0L,
                updatedAtEpochMs = clock().toEpochMilli(),
            )
            currentView = uninitView
            _state.value = AgentControlUiState.Uninitialized(boundary.ownerNpub)
            return uninitView
        }

        return try {
            val verified = verifyAndDecryptSnapshotLocked(wire)
            val view = verified.copy(agents = verified.agents.map { agent ->
                if (agent.reported?.pendingReason != "workspace_membership_required") return@map agent
                val identity = verified.pendingIdentity(agent)
                val record = wire.agents.singleOrNull { it.agentId == agent.agentId }
                if (!isOwner || wire.ownerNpub != boundary.ownerNpub || identity == null ||
                    record?.agentNpub != identity || record.reportedSig == null ||
                    record.desiredEnc.epoch != wire.currentEpoch || record.reportedEnc?.epoch != wire.currentEpoch ||
                    record.desiredSig.tags.any { it.firstOrNull() in setOf("purpose", "proposal_id") }) {
                    return@map agent.copy(membershipStatus = "Waiting for verified owner request and host identity")
                }
                val results = agent.desired.workspaces.distinctBy { it.origin to it.workspaceId }.map { ws ->
                    val target = if (ws.origin == boundary.origin) membershipTarget?.invoke(ws.workspaceId) else null
                    val status = if (target == null) "Workspace unavailable" else
                        client.admitPendingAgent(boundary.ownerNpub, ws.workspaceId, identity, record, target, nip44)
                    ws.workspaceId.take(8) + " · " + status
                }
                agent.copy(membershipStatus = results.joinToString(" / "))
            })
            currentWire = wire
            currentView = view
            floor = AgentControlFloor(
                epochFloor = maxOf(floor.epochFloor, wire.currentEpoch),
                policyRevFloor = maxOf(floor.policyRevFloor, wire.policyRev),
            )
            cache.write(boundary, AgentControlCachedRecord(view = view, floor = floor))
            val prevStream = (_state.value as? AgentControlUiState.Ready)?.streamConnected == true
            _state.value = AgentControlUiState.Ready(view, refreshing = false, streamConnected = prevStream, lastError = null)
            view
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = "Control plane verification failed: ${e.message ?: "invalid data"}"
            _state.value = if (existing != null && existing.initialized) {
                AgentControlUiState.Ready(existing, refreshing = false, lastError = msg)
            } else {
                AgentControlUiState.Unavailable(msg, cached = existing)
            }
            existing
        }
    }

    private suspend fun verifyAndDecryptSnapshotLocked(wire: ControlPlaneSnapshotWire): ControlPlaneView {
        // 1. Anti-rollback floor check (fail-closed).
        if (wire.currentEpoch < floor.epochFloor) {
            throw AgentControlCryptoException.InvalidEnvelope(
                "epoch rollback detected (${wire.currentEpoch} < floor ${floor.epochFloor})",
            )
        }
        if (wire.policyRev < floor.policyRevFloor) {
            throw AgentControlCryptoException.InvalidPolicy(
                "policy_rev rollback detected (${wire.policyRev} < floor ${floor.policyRevFloor})",
            )
        }
        if (wire.delegationPolicy.policyRev != wire.policyRev) {
            throw AgentControlCryptoException.InvalidPolicy("snapshot policy_rev does not match delegation_policy.policy_rev")
        }
        // 2. Independently verify owner's signature on delegation_policy.
        val policySig = wire.delegationPolicySig
            ?: throw AgentControlCryptoException.InvalidSignature("missing owner delegation_policy_sig")
        AgentControlCrypto.verifyPolicySignature(policySig, wire.delegationPolicy)

        // 3. Unwrap K(current_epoch) for this caller (fail-closed if wrap missing or wrong epoch/owner).
        val key = unwrapOrReuseKeyLocked(wire)

        val priorDevices = currentView?.devices.orEmpty().associateBy { it.deviceNpub }
        val priorAgents = currentView?.agents.orEmpty().associateBy { it.agentId }

        // 4. Verify & decrypt devices.
        val decryptedDevices = wire.devices.map { dev ->
            if (dev.metaEnc == null || dev.metaSig == null) {
                // Slot invalidated during epoch rotation until surviving host republishes.
                val cached = priorDevices[dev.deviceNpub]
                DecryptedDevice(
                    deviceNpub = dev.deviceNpub,
                    metaRev = dev.metaRev,
                    revokedAt = dev.revokedAt,
                    metadata = cached?.metadata,
                    metaStale = true,
                )
            } else {
                val aad = AgentControlAad(
                    ownerNpub = wire.ownerNpub,
                    epoch = dev.metaEnc.epoch,
                    slot = AgentControlSlot.DEVICE,
                    subjectId = dev.deviceNpub,
                    rev = dev.metaRev,
                )
                // Device metadata can be signed either by the device itself or by the owner (on initial pairing/rotate).
                val metaSignerNpub = NostrKeys.npub(dev.metaSig.pubkey)
                    ?: throw AgentControlCryptoException.InvalidSignature("invalid device meta_sig pubkey")
                if (metaSignerNpub != dev.deviceNpub && metaSignerNpub != wire.ownerNpub) {
                    throw AgentControlCryptoException.InvalidSignature("device meta_sig signed by unauthorized party")
                }
                AgentControlCrypto.verifySlotSignature(
                    event = dev.metaSig,
                    expectedSignerNpub = metaSignerNpub,
                    aad = aad,
                    envelope = dev.metaEnc,
                )
                if (dev.metaEnc.epoch != wire.currentEpoch) {
                    DecryptedDevice(
                        deviceNpub = dev.deviceNpub,
                        metaRev = dev.metaRev,
                        revokedAt = dev.revokedAt,
                        metadata = priorDevices[dev.deviceNpub]?.metadata,
                        metaStale = true,
                    )
                } else {
                    val plain = AgentControlCrypto.open(key, aad, dev.metaEnc)
                    val meta = AgentControlPayloadJson.decodeFromString(DeviceMetadata.serializer(), plain.decodeToString())
                    DecryptedDevice(
                        deviceNpub = dev.deviceNpub,
                        metaRev = dev.metaRev,
                        revokedAt = dev.revokedAt,
                        metadata = meta,
                        metaStale = false,
                    )
                }
            }
        }

        // 5. Verify & decrypt agents (fail-closed on tampered desired_sig / AAD mismatch / Strengthened A provenance mismatch).
        val freshPlaintextBytes = HashMap<String, ByteArray>()
        val decryptedAgents = wire.agents.mapNotNull { ag ->
            if (ag.desiredEnc.epoch != wire.currentEpoch) {
                // Frozen revoked-device agent from an older epoch; keep out of current-epoch active view unless cached.
                val prev = priorAgents[ag.agentId]
                if (prev != null) {
                    return@mapNotNull prev.copy(state = ag.state.wire, desiredRev = ag.desiredRev)
                }
                return@mapNotNull null
            }
            val desiredAad = AgentControlAad(
                ownerNpub = wire.ownerNpub,
                epoch = ag.desiredEnc.epoch,
                slot = AgentControlSlot.DESIRED,
                subjectId = ag.agentId,
                rev = ag.desiredRev,
            )
            // Determine and enforce exact Strengthened A desired proof mode.
            val purposeTag = ag.desiredSig.tags.firstOrNull { it.size == 2 && it[0] == "purpose" }?.get(1)
            val isReseal = ag.desiredResealedByNpub != null || purposeTag == "reseal"
            val effectiveDesiredMode: DesiredProofMode
            val expectedDesiredSigSigner: String
            var verifiedOriginId: String? = null
            if (isReseal) {
                val resealer = ag.desiredResealedByNpub
                    ?: throw AgentControlCryptoException.InvalidSignature("reseal desired_sig missing desired_resealed_by_npub")
                if (resealer != wire.ownerNpub) {
                    throw AgentControlCryptoException.InvalidSignature("only owner_npub may reseal rotated desired state")
                }
                val originSig = ag.desiredOriginSig
                    ?: throw AgentControlCryptoException.InvalidSignature("rotated desired missing preserved desired_origin_sig")
                AgentControlCrypto.verifyOriginDesiredEvent(
                    event = originSig,
                    expectedSignerNpub = ag.desiredSignerNpub,
                    ownerNpub = wire.ownerNpub,
                    agentId = ag.agentId,
                    deviceNpub = ag.deviceNpub,
                )
                verifiedOriginId = originSig.id
                // Signed state tag inside desired_sig MUST match ag.state (rejects server stripping pending -> active!).
                effectiveDesiredMode = DesiredProofMode.Reseal(
                    state = ag.state,
                    originSignerNpub = ag.desiredSignerNpub,
                    originEventId = originSig.id,
                )
                expectedDesiredSigSigner = wire.ownerNpub
            } else if (purposeTag == "approve") {
                if (ag.state != AgentControlState.ACTIVE || ag.desiredSignerNpub != wire.ownerNpub) {
                    throw AgentControlCryptoException.InvalidSignature("approve signature requires owner_npub and active state")
                }
                val proposalId = ag.desiredSig.tags.firstOrNull { it.size == 2 && it[0] == "proposal_id" }?.get(1)
                    ?: throw AgentControlCryptoException.InvalidSignature("approve signature missing proposal_id tag")
                effectiveDesiredMode = DesiredProofMode.Approve(proposalId)
                expectedDesiredSigSigner = wire.ownerNpub
            } else if (ag.state == AgentControlState.REMOVED) {
                effectiveDesiredMode = DesiredProofMode.Remove
                expectedDesiredSigSigner = ag.desiredSignerNpub
            } else {
                effectiveDesiredMode = DesiredProofMode.Standard
                expectedDesiredSigSigner = ag.desiredSignerNpub
            }

            AgentControlCrypto.verifySlotSignature(
                event = ag.desiredSig,
                expectedSignerNpub = expectedDesiredSigSigner,
                aad = desiredAad,
                envelope = ag.desiredEnc,
                deviceNpub = ag.deviceNpub,
                desiredMode = effectiveDesiredMode,
            )
            val desiredPlain = AgentControlCrypto.open(key, desiredAad, ag.desiredEnc)
            require(freshPlaintextBytes.put(ag.agentId, desiredPlain.copyOf()) == null)
            val desired = if (ag.state == AgentControlState.PENDING_OWNER_APPROVAL) {
                verifiedProposal(desiredPlain, ag.agentId)
            } else AgentControlPayloadJson.decodeFromString(AgentDesiredState.serializer(), desiredPlain.decodeToString())

            var reported: AgentReportedState? = null
            var reportedStale = false
            if (ag.reportedEnc != null && ag.reportedSig != null && ag.reportedRev >= 1) {
                val repAad = AgentControlAad(
                    ownerNpub = wire.ownerNpub,
                    epoch = ag.reportedEnc.epoch,
                    slot = AgentControlSlot.REPORTED,
                    subjectId = ag.agentId,
                    rev = ag.reportedRev,
                )
                AgentControlCrypto.verifySlotSignature(
                    event = ag.reportedSig,
                    expectedSignerNpub = ag.deviceNpub,
                    aad = repAad,
                    envelope = ag.reportedEnc,
                    deviceNpub = ag.deviceNpub,
                )
                if (ag.reportedEnc.epoch == wire.currentEpoch) {
                    val repPlain = AgentControlCrypto.open(key, repAad, ag.reportedEnc)
                    reported = AgentControlPayloadJson.decodeFromString(AgentReportedState.serializer(), repPlain.decodeToString())
                } else {
                    reported = priorAgents[ag.agentId]?.reported
                    reportedStale = true
                }
            } else if (ag.reportedRev > 0) {
                reported = priorAgents[ag.agentId]?.reported
                reportedStale = true
            }

            val prev = priorAgents[ag.agentId]
            val lastApproved = when {
                ag.state == AgentControlState.ACTIVE && !isReseal && ag.desiredSignerNpub == wire.ownerNpub -> desired
                ag.state == AgentControlState.ACTIVE -> null
                ag.state == AgentControlState.PENDING_OWNER_APPROVAL && prev?.deviceNpub == ag.deviceNpub &&
                    (prev.desiredSigId == ag.desiredSig.id || prev.desiredRev + 1 == ag.desiredRev) ->
                    prev.lastApprovedDesired
                else -> null
            }
            DecryptedAgent(
                agentId = ag.agentId,
                deviceNpub = ag.deviceNpub,
                agentNpub = ag.agentNpub ?: reported?.agentNpub,
                state = ag.state.wire,
                desiredRev = ag.desiredRev,
                desiredSignerNpub = ag.desiredSignerNpub,
                desiredSigId = ag.desiredSig.id,
                originSigId = verifiedOriginId,
                resealedByNpub = ag.desiredResealedByNpub,
                desired = desired,
                reportedRev = ag.reportedRev,
                reported = reported,
                reportedStale = reportedStale,
                lastApprovedDesired = lastApproved,
            )
        }
        verifiedDesiredPlaintextBytes.clear()
        verifiedDesiredPlaintextBytes.putAll(freshPlaintextBytes)

        return ControlPlaneView(
            origin = boundary.origin,
            ownerNpub = wire.ownerNpub,
            signerNpub = boundary.signerNpub,
            initialized = true,
            currentEpoch = wire.currentEpoch,
            policyRev = wire.policyRev,
            delegates = wire.delegationPolicy.delegates.map { CachedDelegate.from(it) },
            devices = decryptedDevices,
            agents = decryptedAgents,
            cursor = wire.cursor,
            updatedAtEpochMs = clock().toEpochMilli(),
        )
    }

    private suspend fun unwrapOrReuseKeyLocked(wire: ControlPlaneSnapshotWire): ByteArray {
        val held = cachedKey
        if (held != null && cachedEpoch == wire.currentEpoch) return held
        val wrap = wire.myKeyWrap
            ?: throw AgentControlCryptoException.InvalidWrappedKey("missing key wrap for caller at epoch ${wire.currentEpoch}")
        if (wrap.epoch != wire.currentEpoch) {
            throw AgentControlCryptoException.InvalidWrappedKey(
                "key wrap epoch ${wrap.epoch} does not match current_epoch ${wire.currentEpoch}",
            )
        }
        if (wrap.recipientNpub != null && wrap.recipientNpub != boundary.signerNpub) {
            throw AgentControlCryptoException.InvalidWrappedKey("key wrap recipient does not match caller")
        }
        val unwrapped = AgentControlCrypto.unwrapKey(
            nip44 = nip44,
            wrapperNpub = wrap.wrapperNpub,
            expectedOwnerNpub = wire.ownerNpub,
            expectedEpoch = wire.currentEpoch,
            wrappedKey = wrap.wrappedKey,
        )
        cachedKey?.fill(0)
        cachedKey = unwrapped
        cachedEpoch = wire.currentEpoch
        return unwrapped
    }

    private fun clearKeyLocked() {
        cachedKey?.fill(0)
        cachedKey = null
        cachedEpoch = 0L
    }

    // -------------------------------------------------------------------------
    // Live SSE Stream Loop
    // -------------------------------------------------------------------------

    /**
     * Subscribes to `/api/v5/agent-control/stream` and keeps local state live.
     * Reconnects with fresh NIP-98 on `session_expired` or transient errors, re-snapshots on `event` wakes or
     * `410 cursor_expired`, and stops immediately on `access_revoked`.
     */
    suspend fun watchStream() {
        var backoffMs = 1_000L
        while (true) {
            currentCoroutineContext().ensureActive()
            val snapshot = refresh()
            if (_state.value is AgentControlUiState.AccessRevoked) return
            if (snapshot?.initialized != true || _state.value !is AgentControlUiState.Ready ||
                (_state.value as? AgentControlUiState.Ready)?.lastError != null) {
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
                continue
            }
            val cursor = snapshot.cursor
            var renew = false
            var stopStream = false
            try {
                client.streamOnce(cursor = cursor, ownerNpub = ownerQueryParam) { signal ->
                    when (signal) {
                        is AgentControlStreamSignal.Ready -> {
                            setStreamConnected(true)
                        }
                        is AgentControlStreamSignal.Wake -> {
                            backoffMs = 1_000L
                            // Authoritative re-snapshot on every wake (epoch_rotated, agent_desired, agent_reported, etc.).
                            refresh()
                        }
                        is AgentControlStreamSignal.SessionExpired -> {
                            renew = true
                            setStreamConnected(false)
                        }
                        is AgentControlStreamSignal.TerminalError -> {
                            setStreamConnected(false)
                            when (signal.code) {
                                "access_revoked", "delegate_expired", "device_revoked", "forbidden" -> {
                                    mutex.withLock {
                                        clearKeyLocked()
                                        _state.value = AgentControlUiState.AccessRevoked("Stream closed: ${signal.code}.")
                                    }
                                    stopStream = true
                                }
                                "cursor_expired" -> Unit // Re-snapshot after backoff.
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                setStreamConnected(false)
                throw e
            } catch (e: TowerError.Http) {
                setStreamConnected(false)
                if (e.status == 403) {
                    mutex.withLock {
                        clearKeyLocked()
                        _state.value = AgentControlUiState.AccessRevoked("Access denied.")
                    }
                    return
                }
                // Includes HTTP 410. Every retry takes a fresh snapshot before subscribing.
            } catch (_: Exception) {
                // Transient transport failure follows the same retry path as EOF.
            } finally {
                setStreamConnected(false)
            }
            if (!renew && !stopStream) {
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
            }
            if (stopStream) return
        }
    }

    private suspend fun setStreamConnected(connected: Boolean) = mutex.withLock {
        val current = _state.value
        if (current is AgentControlUiState.Ready) {
            _state.value = current.copy(streamConnected = connected)
        }
    }

    // -------------------------------------------------------------------------
    // Owner & Delegate Mutations (always re-snapshot after write as authoritative)
    // -------------------------------------------------------------------------

    /** Initializes the owner's encrypted control plane at epoch 1, policy_rev 1 if not already initialized. */
    suspend fun ensureInitialized(): ControlPlaneView = mutex.withLock {
        require(isOwner) { "Only the account owner can initialize the agent control plane." }
        val existing = currentView
        if (existing != null && existing.initialized) return@withLock existing

        val key = AgentControlCrypto.newKey()
        try {
            val policy = DelegationPolicy.empty(boundary.ownerNpub, policyRev = 1L)
            val policySig = AgentControlCrypto.signPolicy(signer, policy)
            val selfWrap = AgentControlCrypto.wrapKey(nip44, boundary.ownerNpub, boundary.ownerNpub, 1L, key)
            try {
                client.init(policy, policySig, selfWrap)
            } catch (e: TowerError.Http) {
                if (e.status != 409 || e.code != "already_initialized") throw e
            }
        } finally {
            key.fill(0)
        }
        return@withLock refreshLocked() ?: throw IllegalStateException("Failed to load control plane after init")
    }

    /** Pairs a new hosting device (`expected_rev = 0`, wraps current `K(epoch)` to `deviceNpub`, seals initial metadata). */
    suspend fun pairDevice(
        deviceNpub: String,
        name: String,
        platform: String = "macos",
    ): ControlPlaneView = mutex.withLock {
        require(isOwner) { "Only the account owner can pair a device." }
        require(NostrKeys.isValidNpub(deviceNpub)) { "Enter a valid canonical lowercase device npub." }
        val view = requireReadyViewLocked()
        val key = requireKeyLocked(view.currentEpoch)
        val trimmedName = name.trim().ifEmpty { "Device ${deviceNpub.take(12)}" }
        val nowIso = formatUtcSecond(clock())
        val meta = DeviceMetadata(
            v = 1,
            name = trimmedName,
            platform = platform,
            hostVersion = "",
            capabilities = DeviceCapabilities(),
            online = false,
            seenAt = nowIso,
        )
        val aad = AgentControlAad(boundary.ownerNpub, view.currentEpoch, AgentControlSlot.DEVICE, deviceNpub, rev = 1L)
        val plain = AgentControlPayloadJson.encodeToString(DeviceMetadata.serializer(), meta).toByteArray(Charsets.UTF_8)
        val enc = AgentControlCrypto.seal(key, aad, plain)
        val sig = AgentControlCrypto.signSlot(signer, aad, enc)
        val wrap = AgentControlCrypto.wrapKey(nip44, deviceNpub, boundary.ownerNpub, view.currentEpoch, key)
        client.putDevice(deviceNpub = deviceNpub, expectedRev = 0L, metaEnc = enc, metaSig = sig, wrappedKey = wrap)
        return@withLock refreshLocked() ?: view
    }

    /** Creates a new agent on a paired active device (`desired_rev = 1`). */
    suspend fun createAgent(
        deviceNpub: String,
        desired: AgentDesiredState,
        state: AgentControlState? = null,
    ): ControlPlaneView = mutex.withLock {
        val view = requireReadyViewLocked()
        val key = requireKeyLocked(view.currentEpoch)
        val device = view.activeDevices.firstOrNull { it.deviceNpub == deviceNpub }
            ?: throw IllegalArgumentException("Choose an active paired device.")
        val agentId = desired.agentId.ifBlank { UUID.randomUUID().toString() }.lowercase()
        val normalized = AgentControlValidation.validateDesired(desired.copy(agentId = agentId))
        val effectiveState = state ?: if (isOwner) AgentControlState.ACTIVE else AgentControlState.PENDING_OWNER_APPROVAL
        val aad = AgentControlAad(boundary.ownerNpub, view.currentEpoch, AgentControlSlot.DESIRED, agentId, rev = 1L)
        val plain = AgentControlPayloadJson.encodeToString(AgentDesiredState.serializer(), normalized).toByteArray(Charsets.UTF_8)
        val enc = AgentControlCrypto.seal(key, aad, plain)
        val sig = AgentControlCrypto.signSlot(signer, aad, enc, deviceNpub = device.deviceNpub, desiredMode = DesiredProofMode.Standard)
        client.createAgent(
            agentId = agentId,
            deviceNpub = device.deviceNpub,
            desiredEnc = enc,
            desiredSig = sig,
            state = effectiveState,
            ownerNpub = ownerQueryParam,
        )
        return@withLock refreshLocked() ?: view
    }

    /** Updates an existing agent's desired configuration (`desired_rev + 1`). Omitting [state] preserves current state. */
    suspend fun updateDesired(
        agentId: String,
        nextDesired: AgentDesiredState,
        state: AgentControlState? = null,
    ): ControlPlaneView = mutex.withLock {
        val view = requireReadyViewLocked()
        val key = requireKeyLocked(view.currentEpoch)
        val existing = view.agents.firstOrNull { it.agentId == agentId.lowercase() }
            ?: throw IllegalArgumentException("Agent not found.")
        val effectiveTargetState = state ?: existing.controlState
        if (existing.controlState == AgentControlState.PENDING_OWNER_APPROVAL && effectiveTargetState != AgentControlState.PENDING_OWNER_APPROVAL) {
            throw IllegalStateException("Clearing pending_owner_approval requires explicit approvePendingAgent(agentId).")
        }
        val normalized = AgentControlValidation.validateDesired(nextDesired.copy(agentId = existing.agentId))
        val nextRev = existing.desiredRev + 1L
        val aad = AgentControlAad(boundary.ownerNpub, view.currentEpoch, AgentControlSlot.DESIRED, existing.agentId, nextRev)
        val plain = AgentControlPayloadJson.encodeToString(AgentDesiredState.serializer(), normalized).toByteArray(Charsets.UTF_8)
        val enc = AgentControlCrypto.seal(key, aad, plain)
        val proofMode = if (effectiveTargetState == AgentControlState.REMOVED) DesiredProofMode.Remove else DesiredProofMode.Standard
        val sig = AgentControlCrypto.signSlot(
            signer = signer,
            aad = aad,
            envelope = enc,
            deviceNpub = existing.deviceNpub,
            desiredMode = proofMode,
        )
        client.putDesired(
            agentId = existing.agentId,
            expectedDesiredRev = existing.desiredRev,
            desiredEnc = enc,
            desiredSig = sig,
            state = state,
            ownerNpub = ownerQueryParam,
        )
        return@withLock refreshLocked() ?: view
    }

    /**
     * One-tap owner approval of a `pending_owner_approval` agent (Strengthened A):
     * Owner verifies the exact current pending proposal event ID (`proposal_id`), signs `desired_rev + 1` with
     * `["purpose","approve"], ["proposal_id", expectedProposalId]`, and sends `state = "active"`.
     * Rejects stale/substituted proposals if [expectedProposalId] does not match the current pending `desired_sig.id`.
     */
    suspend fun approvePendingAgent(
        agentId: String,
        expectedProposalId: String,
    ): ControlPlaneView = mutex.withLock {
        require(isOwner) { "Only the account owner can approve pending proposals." }
        val view = requireReadyViewLocked()
        val existing = view.agents.firstOrNull { it.agentId == agentId }
            ?: throw IllegalArgumentException("Agent not found.")
        require(existing.controlState == AgentControlState.PENDING_OWNER_APPROVAL) {
            "Agent is not waiting for owner approval."
        }
        check((_state.value as? AgentControlUiState.Ready)?.let { !it.refreshing && it.lastError == null } == true) {
            "Refresh and review the verified proposal again."
        }
        val wireAgent = currentWire?.agents?.firstOrNull { it.agentId == existing.agentId }
            ?: throw IllegalStateException("Refresh control plane before approving pending proposal.")
        val proposalId = wireAgent.desiredSig.id
        require(AgentControlCrypto.isLowerHex64(proposalId)) { "Current pending desired event ID is missing." }
        if (expectedProposalId != proposalId) {
            throw IllegalStateException("Pending proposal changed (expected $expectedProposalId, found $proposalId). Review again.")
        }
        val key = requireKeyLocked(view.currentEpoch)
        require(existing.desiredSigId == proposalId && existing.deviceNpub == wireAgent.deviceNpub &&
            existing.desiredRev == wireAgent.desiredRev && wireAgent.state == AgentControlState.PENDING_OWNER_APPROVAL)
        val plain = checkNotNull(verifiedDesiredPlaintextBytes[agentId])
        require(verifiedProposal(plain, agentId) == existing.desired)
        val nextRev = Math.addExact(existing.desiredRev, 1L)
        val aad = AgentControlAad(boundary.ownerNpub, view.currentEpoch, AgentControlSlot.DESIRED, existing.agentId, nextRev)
        val enc = AgentControlCrypto.seal(key, aad, plain)
        val sig = AgentControlCrypto.signSlot(
            signer = signer,
            aad = aad,
            envelope = enc,
            deviceNpub = existing.deviceNpub,
            desiredMode = DesiredProofMode.Approve(proposalId),
        )
        client.putDesired(
            agentId = existing.agentId,
            expectedDesiredRev = existing.desiredRev,
            desiredEnc = enc,
            desiredSig = sig,
            state = AgentControlState.ACTIVE,
        )
        return@withLock refreshLocked() ?: view
    }

    suspend fun rejectPendingAgent(agentId: String, expectedProposalId: String): ControlPlaneView =
        throw IllegalArgumentException(REJECTION_DISABLED)

    /** Removes an agent (owner writes `desired_rev + 1` with `state = "removed"` and exact `["state", "removed"]` tag). */
    suspend fun removeAgent(agentId: String): ControlPlaneView = mutex.withLock {
        require(isOwner) { "Only the account owner can remove an agent." }
        val view = requireReadyViewLocked()
        val existing = view.agents.firstOrNull { it.agentId == agentId.lowercase() }
            ?: throw IllegalArgumentException("Agent not found.")
        require(!existing.isPendingApproval) { REJECTION_DISABLED }
        val key = requireKeyLocked(view.currentEpoch)
        val nextRev = existing.desiredRev + 1L
        val aad = AgentControlAad(boundary.ownerNpub, view.currentEpoch, AgentControlSlot.DESIRED, existing.agentId, nextRev)
        val plain = AgentControlPayloadJson.encodeToString(AgentDesiredState.serializer(), existing.desired).toByteArray(Charsets.UTF_8)
        val enc = AgentControlCrypto.seal(key, aad, plain)
        val sig = AgentControlCrypto.signSlot(
            signer = signer,
            aad = aad,
            envelope = enc,
            deviceNpub = existing.deviceNpub,
            desiredMode = DesiredProofMode.Remove,
        )
        client.putDesired(
            agentId = existing.agentId,
            expectedDesiredRev = existing.desiredRev,
            desiredEnc = enc,
            desiredSig = sig,
            state = AgentControlState.REMOVED,
        )
        return@withLock refreshLocked() ?: view
    }

    /**
     * Adds or updates a delegate entry.
     * - Purely additive / non-narrowing updates use `PUT /policy` with a key wrap for any newly added active delegate.
     * - Device narrowing or immediate expiry automatically routes through atomic `POST /rotate`!
     */
    suspend fun upsertDelegate(entry: DelegateEntry): ControlPlaneView = mutex.withLock {
        require(isOwner) { "Only the account owner can manage delegates." }
        val view = requireReadyViewLocked()
        val now = clock()
        val normalizedEntry = entry.normalized()
        val currentPolicy = view.toDelegationPolicy()
        val updatedDelegates = currentPolicy.delegates.filterNot { it.npub == normalizedEntry.npub } + normalizedEntry
        val nextPolicy = DelegationPolicy(
            v = 1,
            ownerNpub = boundary.ownerNpub,
            policyRev = currentPolicy.policyRev + 1L,
            delegates = updatedDelegates,
        ).normalized()

        if (AgentControlCrypto.policyChangeRequiresRotation(currentPolicy, nextPolicy, now)) {
            return@withLock rotateLocked(view, revokeDevices = emptyList(), nextPolicy = nextPolicy)
        }

        val key = requireKeyLocked(view.currentEpoch)
        val policySig = AgentControlCrypto.signPolicy(signer, nextPolicy)
        val existingActiveNpubs = currentPolicy.activeDelegates(now).map { it.npub }.toSet()
        val newActiveDelegates = nextPolicy.activeDelegates(now).filter { it.npub !in existingActiveNpubs }
        val wraps = newActiveDelegates.map { del ->
            KeyWrapInput(
                recipientNpub = del.npub,
                wrappedKey = AgentControlCrypto.wrapKey(nip44, del.npub, boundary.ownerNpub, view.currentEpoch, key),
            )
        }
        client.putPolicy(
            expectedPolicyRev = currentPolicy.policyRev,
            delegationPolicy = nextPolicy,
            delegationPolicySig = policySig,
            keyWraps = wraps,
        )
        return@withLock refreshLocked() ?: view
    }

    /** Revokes a delegate via atomic `POST /rotate` (rotates `K` to `epoch + 1`, drops old wraps, re-seals surviving agents). */
    suspend fun revokeDelegate(delegateNpub: String): ControlPlaneView = mutex.withLock {
        require(isOwner) { "Only the account owner can revoke delegates." }
        val view = requireReadyViewLocked()
        val currentPolicy = view.toDelegationPolicy()
        require(currentPolicy.delegates.any { it.npub == delegateNpub }) { "Delegate not found in policy." }
        val nextPolicy = DelegationPolicy(
            v = 1,
            ownerNpub = boundary.ownerNpub,
            policyRev = currentPolicy.policyRev + 1L,
            delegates = currentPolicy.delegates.filterNot { it.npub == delegateNpub },
        ).normalized()
        return@withLock rotateLocked(view, revokeDevices = emptyList(), nextPolicy = nextPolicy)
    }

    /** Permanently revokes a paired hosting device via atomic `POST /rotate`. */
    suspend fun revokeDevice(deviceNpub: String): ControlPlaneView = mutex.withLock {
        require(isOwner) { "Only the account owner can revoke a device." }
        val view = requireReadyViewLocked()
        require(view.activeDevices.any { it.deviceNpub == deviceNpub }) { "Active device not found." }
        return@withLock rotateLocked(view, revokeDevices = listOf(deviceNpub), nextPolicy = null)
    }

    /**
     * Atomic `POST /api/v5/agent-control/rotate`:
     * - Generates fresh 32-byte `K(epoch + 1)`.
     * - Wraps `K(epoch + 1)` for `owner_npub`, every surviving active device, and every surviving non-expired delegate
     *   (never revoked devices or expired/revoked delegates).
     * - Re-seals exact coverage of all non-removed agents on surviving devices (including `pending_owner_approval`,
     *   preserving pending state and original authorization provenance — never treating rotation as owner approval).
     * - Excludes revoked-device agents and removed agents.
     * - Omits optional `devices` array so surviving hosts republish fresh metadata and reports under `epoch + 1`.
     */
    private suspend fun rotateLocked(
        view: ControlPlaneView,
        revokeDevices: List<String>,
        nextPolicy: DelegationPolicy?,
    ): ControlPlaneView {
        val now = clock()
        val nextEpoch = view.currentEpoch + 1L
        val revokedSet = revokeDevices.toSet()
        val survivingDevices = view.activeDevices.filter { it.deviceNpub !in revokedSet }
        val survivingDeviceSet = survivingDevices.map { it.deviceNpub }.toSet()
        val effectivePolicy = nextPolicy ?: view.toDelegationPolicy()
        val survivingDelegates = effectivePolicy.activeDelegates(now)

        val recipients = linkedSetOf(boundary.ownerNpub)
        survivingDevices.forEach { recipients += it.deviceNpub }
        survivingDelegates.forEach { recipients += it.npub }

        val newKey = AgentControlCrypto.newKey()
        try {
            val wraps = recipients.map { recipient ->
                KeyWrapInput(
                    recipientNpub = recipient,
                    wrappedKey = AgentControlCrypto.wrapKey(nip44, recipient, boundary.ownerNpub, nextEpoch, newKey),
                )
            }
            val policySig = nextPolicy?.let { AgentControlCrypto.signPolicy(signer, it) }

            // Exact coverage of all non-removed agents on surviving devices (including pending_owner_approval).
            // Strengthened A: validate prior provenance, re-encrypt unchanged plaintext bytes, and sign exact reseal tags.
            val wireAgentsById = currentWire?.agents.orEmpty().associateBy { it.agentId }
            val resealedAgents = view.agents
                .filter { it.controlState != AgentControlState.REMOVED && it.deviceNpub in survivingDeviceSet }
                .map { agent ->
                    val wireAgent = wireAgentsById[agent.agentId]
                        ?: throw IllegalStateException("Missing verified wire provenance for agent ${agent.agentId}; refresh before rotating.")
                    val originId = wireAgent.desiredOriginSig?.id ?: wireAgent.desiredSig.id
                    val originSigner = wireAgent.desiredSignerNpub
                    val unchangedPlain = verifiedDesiredPlaintextBytes[agent.agentId]
                        ?: AgentControlPayloadJson.encodeToString(AgentDesiredState.serializer(), agent.desired)
                            .toByteArray(Charsets.UTF_8)
                    val nextDesiredRev = agent.desiredRev + 1L
                    val aad = AgentControlAad(
                        ownerNpub = boundary.ownerNpub,
                        epoch = nextEpoch,
                        slot = AgentControlSlot.DESIRED,
                        subjectId = agent.agentId,
                        rev = nextDesiredRev,
                    )
                    val enc = AgentControlCrypto.seal(newKey, aad, unchangedPlain)
                    val sig = AgentControlCrypto.signSlot(
                        signer = signer,
                        aad = aad,
                        envelope = enc,
                        deviceNpub = agent.deviceNpub,
                        desiredMode = DesiredProofMode.Reseal(
                            state = wireAgent.state,
                            originSignerNpub = originSigner,
                            originEventId = originId,
                        ),
                    )
                    RotateAgentInput(
                        agentId = agent.agentId,
                        expectedDesiredRev = agent.desiredRev,
                        desiredEnc = enc,
                        desiredSig = sig,
                    )
                }

            client.rotate(
                RotateControlPlaneRequest(
                    expectedEpoch = view.currentEpoch,
                    revokeDevices = revokeDevices,
                    delegationPolicy = nextPolicy,
                    delegationPolicySig = policySig,
                    expectedPolicyRev = nextPolicy?.let { view.policyRev },
                    keyWraps = wraps,
                    agents = resealedAgents,
                    devices = null,
                ),
            )
            // Drop old key so refreshLocked unwraps/verifies the server's epoch + 1 state cleanly.
            clearKeyLocked()
        } finally {
            newKey.fill(0)
        }
        return refreshLocked() ?: view
    }

    private fun requireReadyViewLocked(): ControlPlaneView {
        val v = currentView
        if (v == null || !v.initialized) {
            throw IllegalStateException("Agent control plane is not initialized yet.")
        }
        return v
    }

    private fun requireKeyLocked(expectedEpoch: Long): ByteArray {
        val key = cachedKey
        if (key == null || cachedEpoch != expectedEpoch) {
            throw IllegalStateException("Control-plane key for epoch $expectedEpoch is not loaded. Refresh first.")
        }
        return key
    }

    companion object {
        private val UTC_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC)
        fun formatUtcSecond(instant: Instant): String = UTC_FMT.format(instant)
    }
}
