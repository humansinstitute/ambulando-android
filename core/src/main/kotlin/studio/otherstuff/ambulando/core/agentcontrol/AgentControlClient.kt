package studio.otherstuff.ambulando.core.agentcontrol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import studio.otherstuff.ambulando.core.nostr.NostrEvent
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.transport.EventStreamTransport
import studio.otherstuff.ambulando.core.transport.SSEParser
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerError
import studio.otherstuff.ambulando.core.transport.parseJsonObject
import studio.otherstuff.ambulando.core.transport.parseJsonObjectOrNull
import studio.otherstuff.ambulando.core.transport.string
import studio.otherstuff.ambulando.core.wsenc.Nip44
import studio.otherstuff.ambulando.core.wsenc.SyncEnvelope
import studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryptionAdmin

/** Key wrap entry sent in `PUT /policy` and `POST /rotate`. */
data class KeyWrapInput(
    val recipientNpub: String,
    val wrappedKey: String,
)

/** Agent re-seal entry sent in `POST /rotate`. */
data class RotateAgentInput(
    val agentId: String,
    val expectedDesiredRev: Long,
    val desiredEnc: SyncEnvelope,
    val desiredSig: NostrEvent,
)

/** Optional device re-seal entry sent in `POST /rotate`. */
data class RotateDeviceInput(
    val deviceNpub: String,
    val expectedMetaRev: Long,
    val metaEnc: SyncEnvelope,
    val metaSig: NostrEvent,
)

/** Request payload for atomic `POST /api/v5/agent-control/rotate`. */
data class RotateControlPlaneRequest(
    val expectedEpoch: Long,
    val revokeDevices: List<String> = emptyList(),
    val delegationPolicy: DelegationPolicy? = null,
    val delegationPolicySig: NostrEvent? = null,
    val expectedPolicyRev: Long? = null,
    val keyWraps: List<KeyWrapInput>,
    val agents: List<RotateAgentInput>,
    val devices: List<RotateDeviceInput>? = null,
)

/** SSE frame received from `GET /api/v5/agent-control/stream`. */
sealed interface AgentControlStreamSignal {
    data class Ready(val cursor: Long) : AgentControlStreamSignal
    data class Wake(val cursor: Long, val eventType: String) : AgentControlStreamSignal
    data class SessionExpired(val cursor: Long) : AgentControlStreamSignal
    data class TerminalError(val code: String) : AgentControlStreamSignal
}

/**
 * Direct-NIP-98 HTTP and SSE client for NStack `/api/v5/agent-control` (`nstack-agent-cp-v1`).
 * Never uses workspace transport keys (`ws_key`), never follows redirects, and signs exact body bytes on every mutation.
 */
class AgentControlClient(
    private val client: TowerClient,
    private val streamTransport: EventStreamTransport? = null,
) {
    /** The pending signed pair is the durable retry intent. The server serializes it
     * with removal and checks canonical ownership and both current signatures.
     * Never retry via the administrative members upsert, even on an older server. */
    internal suspend fun admitPendingAgent(
        owner: String, workspace: String, agent: String,
        record: AgentWire, target: AgentMembershipTarget, nip44: Nip44,
    ): String {
        val guarded = client.guardedBy(target.current)
        if (!AgentControlCrypto.isLowerUuid(workspace) || !AgentControlCrypto.isLowerUuid(record.agentId))
            return "Invalid membership target"
        val body = buildJsonObject {
            put("workspace_id", workspace)
            put("agent_npub", agent)
            put("desired_sig_id", record.desiredSig.id)
            put("reported_sig_id", requireNotNull(record.reportedSig).id)
        }
        return try {
            val response = guarded.exchange("POST",
                "$BASE/agents/${record.agentId}/workspace-memberships",
                null, body.toString().toByteArray())
            when (response.status) {
                401, 403 -> "Membership denied · check owner access"
                404, 405 -> "Membership unavailable on this server"
                409, 410 -> "Membership blocked · check removal or changed request"
                200 -> {
                    check(Json.parseToJsonElement(response.body.decodeToString()).jsonObject["ok"] == JsonPrimitive(true))
                    WorkspaceEncryptionAdmin.ensureAgentKey(guarded, workspace, owner, agent, nip44)
                    "Added · awaiting host"
                }
                else -> "Membership pending · retrying"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            "Membership or keys pending · retrying"
        }
    }

    private fun ownerQuery(ownerNpub: String?): List<Pair<String, String>> =
        if (ownerNpub != null) listOf("owner" to ownerNpub) else emptyList()

    /** `POST /api/v5/agent-control/init` — initializes the owner's control plane at epoch 1, policy_rev 1. */
    suspend fun init(
        delegationPolicy: DelegationPolicy,
        delegationPolicySig: NostrEvent,
        wrappedKey: String,
    ): JsonObject {
        val norm = delegationPolicy.normalized()
        val body = JsonObject(
            linkedMapOf(
                "delegation_policy" to norm.toJsonObject(),
                "delegation_policy_sig" to delegationPolicySig.toJsonObject(),
                "wrapped_key" to JsonPrimitive(AgentControlCrypto.assertNip44V2Payload(wrappedKey)),
            ),
        ).toString().toByteArray(Charsets.UTF_8)
        val raw = client.request(method = "POST", path = "$BASE/init", jsonBody = body)
        return parseJsonObject(raw, "agent-control init")
    }

    /**
     * `GET /api/v5/agent-control[?owner=<owner_npub>]`.
     * Returns null when the owner receives `404 account_not_initialized`.
     */
    suspend fun snapshotOrNull(ownerNpub: String? = null): ControlPlaneSnapshotWire? {
        val raw = try {
            client.request(method = "GET", path = BASE, query = ownerQuery(ownerNpub))
        } catch (e: TowerError.Http) {
            if (e.status == 404 && e.code == "account_not_initialized") return null
            throw e
        }
        return parseSnapshot(parseJsonObject(raw, "agent-control snapshot"))
    }

    /** `PUT /api/v5/agent-control/devices/:deviceNpub` — pairs a new device (`expectedRev = 0`) or updates metadata. */
    suspend fun putDevice(
        deviceNpub: String,
        expectedRev: Long,
        metaEnc: SyncEnvelope,
        metaSig: NostrEvent,
        wrappedKey: String? = null,
        ownerNpub: String? = null,
    ): JsonObject {
        require(NostrKeys.isValidNpub(deviceNpub)) { "deviceNpub must be a canonical lowercase npub" }
        val fields = linkedMapOf<String, kotlinx.serialization.json.JsonElement>(
            "expected_rev" to JsonPrimitive(expectedRev),
            "meta_enc" to AgentControlCrypto.envelopeToJsonObject(metaEnc),
            "meta_sig" to metaSig.toJsonObject(),
        )
        if (wrappedKey != null) {
            fields["wrapped_key"] = JsonPrimitive(AgentControlCrypto.assertNip44V2Payload(wrappedKey))
        }
        val raw = client.request(
            method = "PUT",
            path = "$BASE/devices/$deviceNpub",
            query = ownerQuery(ownerNpub),
            jsonBody = JsonObject(fields).toString().toByteArray(Charsets.UTF_8),
        )
        return parseJsonObject(raw, "agent-control putDevice")
    }

    /** `PUT /api/v5/agent-control/policy` — updates policy (additive/non-revoking) with key wraps for newly added delegates. */
    suspend fun putPolicy(
        expectedPolicyRev: Long,
        delegationPolicy: DelegationPolicy,
        delegationPolicySig: NostrEvent,
        keyWraps: List<KeyWrapInput> = emptyList(),
    ): JsonObject {
        val norm = delegationPolicy.normalized()
        val fields = linkedMapOf<String, kotlinx.serialization.json.JsonElement>(
            "expected_policy_rev" to JsonPrimitive(expectedPolicyRev),
            "delegation_policy" to norm.toJsonObject(),
            "delegation_policy_sig" to delegationPolicySig.toJsonObject(),
        )
        if (keyWraps.isNotEmpty()) {
            fields["key_wraps"] = JsonArray(keyWraps.map { wrap ->
                JsonObject(
                    linkedMapOf(
                        "recipient_npub" to JsonPrimitive(wrap.recipientNpub),
                        "wrapped_key" to JsonPrimitive(AgentControlCrypto.assertNip44V2Payload(wrap.wrappedKey)),
                    ),
                )
            })
        }
        val raw = client.request(
            method = "PUT",
            path = "$BASE/policy",
            jsonBody = JsonObject(fields).toString().toByteArray(Charsets.UTF_8),
        )
        return parseJsonObject(raw, "agent-control putPolicy")
    }

    /** `POST /api/v5/agent-control/rotate` — atomic revocation & epoch rotation. */
    suspend fun rotate(request: RotateControlPlaneRequest): JsonObject {
        val fields = linkedMapOf<String, kotlinx.serialization.json.JsonElement>(
            "expected_epoch" to JsonPrimitive(request.expectedEpoch),
        )
        if (request.revokeDevices.isNotEmpty()) {
            fields["revoke_devices"] = JsonArray(request.revokeDevices.map { JsonPrimitive(it) })
        }
        if (request.delegationPolicy != null) {
            fields["delegation_policy"] = request.delegationPolicy.normalized().toJsonObject()
            val sig = requireNotNull(request.delegationPolicySig) { "delegationPolicySig required when delegationPolicy is supplied" }
            fields["delegation_policy_sig"] = sig.toJsonObject()
            val expRev = requireNotNull(request.expectedPolicyRev) { "expectedPolicyRev required when delegationPolicy is supplied" }
            fields["expected_policy_rev"] = JsonPrimitive(expRev)
        }
        fields["key_wraps"] = JsonArray(request.keyWraps.map { wrap ->
            JsonObject(
                linkedMapOf(
                    "recipient_npub" to JsonPrimitive(wrap.recipientNpub),
                    "wrapped_key" to JsonPrimitive(AgentControlCrypto.assertNip44V2Payload(wrap.wrappedKey)),
                ),
            )
        })
        fields["agents"] = JsonArray(request.agents.map { agent ->
            JsonObject(
                linkedMapOf(
                    "agent_id" to JsonPrimitive(agent.agentId.lowercase()),
                    "expected_desired_rev" to JsonPrimitive(agent.expectedDesiredRev),
                    "desired_enc" to AgentControlCrypto.envelopeToJsonObject(agent.desiredEnc),
                    "desired_sig" to agent.desiredSig.toJsonObject(),
                ),
            )
        })
        if (request.devices != null) {
            fields["devices"] = JsonArray(request.devices.map { dev ->
                JsonObject(
                    linkedMapOf(
                        "device_npub" to JsonPrimitive(dev.deviceNpub),
                        "expected_meta_rev" to JsonPrimitive(dev.expectedMetaRev),
                        "meta_enc" to AgentControlCrypto.envelopeToJsonObject(dev.metaEnc),
                        "meta_sig" to dev.metaSig.toJsonObject(),
                    ),
                )
            })
        }
        val raw = client.request(
            method = "POST",
            path = "$BASE/rotate",
            jsonBody = JsonObject(fields).toString().toByteArray(Charsets.UTF_8),
        )
        return parseJsonObject(raw, "agent-control rotate")
    }

    /** `POST /api/v5/agent-control/agents` — creates a new agent on an active paired device. */
    suspend fun createAgent(
        agentId: String,
        deviceNpub: String,
        desiredEnc: SyncEnvelope,
        desiredSig: NostrEvent,
        state: AgentControlState? = null,
        agentNpub: String? = null,
        ownerNpub: String? = null,
    ): JsonObject {
        val normId = agentId.lowercase()
        require(AgentControlCrypto.isLowerUuid(normId)) { "agentId must be a lowercase UUID" }
        require(NostrKeys.isValidNpub(deviceNpub)) { "deviceNpub must be a canonical lowercase npub" }
        val fields = linkedMapOf<String, kotlinx.serialization.json.JsonElement>(
            "agent_id" to JsonPrimitive(normId),
            "device_npub" to JsonPrimitive(deviceNpub),
            "desired_enc" to AgentControlCrypto.envelopeToJsonObject(desiredEnc),
            "desired_sig" to desiredSig.toJsonObject(),
        )
        if (agentNpub != null) fields["agent_npub"] = JsonPrimitive(agentNpub)
        if (state != null) fields["state"] = JsonPrimitive(state.wire)
        val raw = client.request(
            method = "POST",
            path = "$BASE/agents",
            query = ownerQuery(ownerNpub),
            jsonBody = JsonObject(fields).toString().toByteArray(Charsets.UTF_8),
        )
        return parseJsonObject(raw, "agent-control createAgent")
    }

    /**
     * `PUT /api/v5/agent-control/agents/:agentId/desired`.
     * Omit [state] (`null`) to preserve current state; owner sends `AgentControlState.ACTIVE` explicitly to approve a pending proposal.
     */
    suspend fun putDesired(
        agentId: String,
        expectedDesiredRev: Long,
        desiredEnc: SyncEnvelope,
        desiredSig: NostrEvent,
        state: AgentControlState? = null,
        ownerNpub: String? = null,
    ): JsonObject {
        val normId = agentId.lowercase()
        require(AgentControlCrypto.isLowerUuid(normId)) { "agentId must be a lowercase UUID" }
        val fields = linkedMapOf<String, kotlinx.serialization.json.JsonElement>(
            "expected_desired_rev" to JsonPrimitive(expectedDesiredRev),
            "desired_enc" to AgentControlCrypto.envelopeToJsonObject(desiredEnc),
            "desired_sig" to desiredSig.toJsonObject(),
        )
        if (state != null) fields["state"] = JsonPrimitive(state.wire)
        val raw = client.request(
            method = "PUT",
            path = "$BASE/agents/$normId/desired",
            query = ownerQuery(ownerNpub),
            jsonBody = JsonObject(fields).toString().toByteArray(Charsets.UTF_8),
        )
        return parseJsonObject(raw, "agent-control putDesired")
    }

    /** `PUT /api/v5/agent-control/agents/:agentId/reported` — device status write (also used in interop tests). */
    suspend fun putReported(
        agentId: String,
        expectedReportedRev: Long,
        reportedEnc: SyncEnvelope,
        reportedSig: NostrEvent,
        agentNpub: String? = null,
        state: AgentControlState? = null,
        ownerNpub: String? = null,
    ): JsonObject {
        val normId = agentId.lowercase()
        require(AgentControlCrypto.isLowerUuid(normId)) { "agentId must be a lowercase UUID" }
        val fields = linkedMapOf<String, kotlinx.serialization.json.JsonElement>(
            "expected_reported_rev" to JsonPrimitive(expectedReportedRev),
            "reported_enc" to AgentControlCrypto.envelopeToJsonObject(reportedEnc),
            "reported_sig" to reportedSig.toJsonObject(),
        )
        if (agentNpub != null) fields["agent_npub"] = JsonPrimitive(agentNpub)
        if (state != null) fields["state"] = JsonPrimitive(state.wire)
        val raw = client.request(
            method = "PUT",
            path = "$BASE/agents/$normId/reported",
            query = ownerQuery(ownerNpub),
            jsonBody = JsonObject(fields).toString().toByteArray(Charsets.UTF_8),
        )
        return parseJsonObject(raw, "agent-control putReported")
    }

    /**
     * Opens one SSE stream session (`GET /api/v5/agent-control/stream?cursor=<cursor>[&owner=...]`)
     * and dispatches named frames (`ready`, `event`, `session_expired`, `error`) to [onSignal].
     * Throws [TowerError.Http] if the HTTP handshake returns non-200 (e.g. `410 cursor_expired`, `403 forbidden`).
     */
    suspend fun streamOnce(
        cursor: Long,
        ownerNpub: String? = null,
        onSignal: suspend (AgentControlStreamSignal) -> Unit,
    ) {
        val transport = streamTransport ?: throw IllegalStateException("EventStreamTransport not configured")
        val query = buildList {
            add("cursor" to cursor.coerceAtLeast(0L).toString())
            if (ownerNpub != null) add("owner" to ownerNpub)
        }
        val req = client.signed("GET", "$BASE/stream", query, appNpub = null, jsonBody = null)
            .withHeader("Accept", "text/event-stream")
        val (head, chunks) = transport.open(req)
        try {
            if (head.status !in 200..299) {
                val errBuf = java.io.ByteArrayOutputStream()
                while (errBuf.size() < 16384) {
                    val b = chunks.next() ?: break
                    errBuf.write(b, 0, minOf(b.size, 16384 - errBuf.size()))
                }
                val parsed = parseJsonObjectOrNull(errBuf.toByteArray())
                throw TowerError.Http(head.status, parsed?.string("code") ?: parsed?.string("error"), "agent-control stream")
            }
            val parser = SSEParser()
            while (true) {
                currentCoroutineContext().ensureActive()
                val chunk = chunks.next() ?: break
                for (frame in parser.feed(chunk)) {
                    val obj = parseJsonObjectOrNull(frame.data.toByteArray(Charsets.UTF_8)) ?: continue
                    val signal = when (frame.event) {
                        "ready" -> AgentControlStreamSignal.Ready(
                            cursor = (obj["cursor"] as? JsonPrimitive)?.longOrNull ?: cursor,
                        )
                        "event" -> AgentControlStreamSignal.Wake(
                            cursor = (obj["cursor"] as? JsonPrimitive)?.longOrNull
                                ?: frame.id?.toLongOrNull()
                                ?: cursor,
                            eventType = obj.string("event_type") ?: "unknown",
                        )
                        "session_expired" -> AgentControlStreamSignal.SessionExpired(
                            cursor = (obj["cursor"] as? JsonPrimitive)?.longOrNull ?: cursor,
                        )
                        "error" -> AgentControlStreamSignal.TerminalError(
                            code = obj.string("code") ?: obj.string("error") ?: "stream_error",
                        )
                        else -> null
                    }
                    if (signal != null) {
                        onSignal(signal)
                        if (signal is AgentControlStreamSignal.SessionExpired || signal is AgentControlStreamSignal.TerminalError) {
                            return
                        }
                    }
                }
            }
        } finally {
            chunks.cancel()
        }
    }

    companion object {
        const val BASE = "/api/v5/agent-control"

        fun parseSnapshot(root: JsonObject): ControlPlaneSnapshotWire {
            val ownerNpub = root.string("owner_npub")?.takeIf { NostrKeys.isValidNpub(it) }
                ?: throw TowerError.Malformed("agent-control owner_npub")
            val currentEpoch = (root["current_epoch"] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 1 }
                ?: throw TowerError.Malformed("agent-control current_epoch")
            val policyRev = (root["policy_rev"] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 1 }
                ?: throw TowerError.Malformed("agent-control policy_rev")
            val policyObj = root["delegation_policy"] as? JsonObject
                ?: throw TowerError.Malformed("agent-control delegation_policy")
            val policy = DelegationPolicy.parse(policyObj, expectedOwnerNpub = ownerNpub)
            val policySigObj = root["delegation_policy_sig"] as? JsonObject
            val policySig = policySigObj?.let { AgentControlCrypto.parseNostrEvent(it) }
            val myWrap = (root["my_key_wrap"] as? JsonObject)?.let { w ->
                KeyWrapWire(
                    recipientNpub = w.string("recipient_npub"),
                    epoch = (w["epoch"] as? JsonPrimitive)?.longOrNull ?: throw TowerError.Malformed("my_key_wrap.epoch"),
                    wrapperNpub = w.string("wrapper_npub") ?: throw TowerError.Malformed("my_key_wrap.wrapper_npub"),
                    wrappedKey = w.string("wrapped_key") ?: throw TowerError.Malformed("my_key_wrap.wrapped_key"),
                )
            }
            val devicesArr = root["devices"] as? JsonArray ?: JsonArray(emptyList())
            val devices = devicesArr.map { el ->
                val d = el as? JsonObject ?: throw TowerError.Malformed("agent-control device row")
                val metaEncObj = d["meta_enc"]?.takeUnless { it is JsonNull } as? JsonObject
                val metaSigObj = d["meta_sig"]?.takeUnless { it is JsonNull } as? JsonObject
                DeviceWire(
                    deviceNpub = d.string("device_npub")?.takeIf { NostrKeys.isValidNpub(it) }
                        ?: throw TowerError.Malformed("device_npub"),
                    metaEnc = metaEncObj?.let { AgentControlCrypto.parseEnvelope(it, "meta_enc") },
                    metaSig = metaSigObj?.let { AgentControlCrypto.parseNostrEvent(it) },
                    metaRev = (d["meta_rev"] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 1 }
                        ?: throw TowerError.Malformed("meta_rev"),
                    revokedAt = d.string("revoked_at"),
                    createdAt = d.string("created_at"),
                    updatedAt = d.string("updated_at"),
                )
            }
            val agentsArr = root["agents"] as? JsonArray ?: JsonArray(emptyList())
            val agents = agentsArr.map { el ->
                val a = el as? JsonObject ?: throw TowerError.Malformed("agent-control agent row")
                val stateStr = a.string("state") ?: throw TowerError.Malformed("agent.state")
                val state = AgentControlState.fromWire(stateStr)
                    ?: throw TowerError.Malformed("unknown agent.state: $stateStr")
                val desiredEncObj = a["desired_enc"] as? JsonObject ?: throw TowerError.Malformed("desired_enc")
                val desiredSigObj = a["desired_sig"] as? JsonObject ?: throw TowerError.Malformed("desired_sig")
                val reportedEncObj = a["reported_enc"]?.takeUnless { it is JsonNull } as? JsonObject
                val reportedSigObj = a["reported_sig"]?.takeUnless { it is JsonNull } as? JsonObject
                val originSigObj = a["desired_origin_sig"]?.takeUnless { it is JsonNull } as? JsonObject
                AgentWire(
                    agentId = a.string("agent_id")?.lowercase()?.takeIf { AgentControlCrypto.isLowerUuid(it) }
                        ?: throw TowerError.Malformed("agent_id"),
                    deviceNpub = a.string("device_npub")?.takeIf { NostrKeys.isValidNpub(it) }
                        ?: throw TowerError.Malformed("agent.device_npub"),
                    agentNpub = a.string("agent_npub"),
                    state = state,
                    desiredEnc = AgentControlCrypto.parseEnvelope(desiredEncObj, "desired_enc"),
                    desiredSig = AgentControlCrypto.parseNostrEvent(desiredSigObj),
                    desiredSignerNpub = a.string("desired_signer_npub")?.takeIf { NostrKeys.isValidNpub(it) }
                        ?: throw TowerError.Malformed("desired_signer_npub"),
                    desiredResealedByNpub = a.string("desired_resealed_by_npub"),
                    desiredOriginSig = originSigObj?.let { AgentControlCrypto.parseNostrEvent(it) },
                    desiredRev = (a["desired_rev"] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 1 }
                        ?: throw TowerError.Malformed("desired_rev"),
                    reportedEnc = reportedEncObj?.let { AgentControlCrypto.parseEnvelope(it, "reported_enc") },
                    reportedSig = reportedSigObj?.let { AgentControlCrypto.parseNostrEvent(it) },
                    reportedRev = (a["reported_rev"] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 } ?: 0L,
                    createdAt = a.string("created_at"),
                    updatedAt = a.string("updated_at"),
                )
            }
            val cursor = (root["cursor"] as? JsonPrimitive)?.longOrNull ?: 0L
            return ControlPlaneSnapshotWire(
                ownerNpub = ownerNpub,
                currentEpoch = currentEpoch,
                policyRev = policyRev,
                delegationPolicy = policy,
                delegationPolicySig = policySig,
                myKeyWrap = myWrap,
                devices = devices,
                agents = agents,
                cursor = cursor,
            )
        }
    }
}
