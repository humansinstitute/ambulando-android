package studio.otherstuff.ambulando.core.routines

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import studio.otherstuff.ambulando.core.agentconfig.AgentConfigProfile
import studio.otherstuff.ambulando.core.appdata.TypedInboxTables
import studio.otherstuff.ambulando.core.appdata.TypedRowOp
import studio.otherstuff.ambulando.core.appdata.TypedWrite
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.nostr.NostrEvent
import studio.otherstuff.ambulando.core.nostr.NostrEventTemplate
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.isUUID

/** The exact execution assignment one explicit `assign` decision created. */
data class RoutineAssignment(
    val channelId: String,
    val routineId: String,
    val versionId: String,
    val decisionId: String,
    val bindingId: String,
    val payloadSha256: String,
) {
    init {
        require(listOf(channelId, routineId, versionId, decisionId, bindingId).all { isUUID(it) && it == it.lowercase() })
        require(Regex("^[0-9a-f]{64}$").matches(payloadSha256))
    }
}

/**
 * Durable signed consent (`routine_trigger_consents`, App Data release 7) that one exact, already reviewed assignment may
 * run its triggers without a separate local enable on the Routine Mac. The routine edition still needs its existing review. It is distinct from edition review, never widens
 * what was reviewed, and leaves every execution check on the machine unchanged. Tags and order match the manifest's
 * `signed_envelopes` binding, the shared sol vector and the Mac codec.
 */
object RoutineTriggerConsent {
    const val CONSENT = "ambulando.routine-trigger-consent.v1"
    const val KIND = 33358
    const val TABLE = "routine_trigger_consents"

    fun template(workspaceId: String, appNpub: String, recordId: String, ownerId: String, a: RoutineAssignment, createdAt: Long? = null): NostrEventTemplate {
        val tags = listOf(
            listOf("workspace", workspaceId.lowercase()), listOf("app", appNpub), listOf("record", recordId.lowercase()),
            listOf("owner", ownerId.lowercase()), listOf("channel", a.channelId), listOf("routine", a.routineId), listOf("version", a.versionId),
            listOf("decision", a.decisionId), listOf("binding", a.bindingId), listOf("sha", a.payloadSha256),
        )
        return if (createdAt == null) NostrEventTemplate(KIND, tags, CONSENT) else NostrEventTemplate(KIND, tags, CONSENT, createdAt)
    }

    fun rowData(ownerId: String, a: RoutineAssignment, proof: NostrEvent) = JsonObject(linkedMapOf(
        "owner_id" to JsonPrimitive(ownerId.lowercase()),
        "channel_id" to JsonPrimitive(a.channelId),
        "routine_id" to JsonPrimitive(a.routineId),
        "version_id" to JsonPrimitive(a.versionId),
        "decision_id" to JsonPrimitive(a.decisionId),
        "binding_id" to JsonPrimitive(a.bindingId),
        "payload_sha256" to JsonPrimitive(a.payloadSha256),
        "consent" to JsonPrimitive(CONSENT),
        "proof" to JsonPrimitive(proof.toJson()),
    ))

    private val PINS = listOf("channel_id", "routine_id", "version_id", "decision_id", "binding_id", "payload_sha256")

    /**
     * `dedupeConsents`: one consent per owner, author and exact pins, the earliest by (server time, id). Hosts act once per
     * assignment; this client checks for an equal consent ([equal]) before writing another.
     */
    fun dedupe(rows: List<JsonObject>): List<JsonObject> {
        fun s(r: JsonObject, k: String) = (r[k] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
        return rows.sortedWith(compareBy({ s(it, "created_at") }, { s(it, "id") }))
            .distinctBy { r -> (listOf("owner_id", "created_by_actor_id") + PINS).map { s(r, it) } }
    }

    /** Same owner, author and every pin as [a]; tombstones never count. */
    fun equal(row: JsonObject, ownerActorId: String, authorActorId: String, a: RoutineAssignment): Boolean {
        fun s(k: String) = (row[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
        return s("deleted_at") == null && s("consent") == CONSENT && s("owner_id") == ownerActorId.lowercase() &&
            s("created_by_actor_id") == authorActorId.lowercase() && s("channel_id") == a.channelId && s("routine_id") == a.routineId &&
            s("version_id") == a.versionId && s("decision_id") == a.decisionId && s("binding_id") == a.bindingId && s("payload_sha256") == a.payloadSha256
    }

    /**
     * Signs and inserts the consent for [a] as the workspace owner, unless an equal one by the owner already exists. Only an owner-signed save is offered on Android; a
     * signer that isn't the owner gets `owner_only` without signing. Requires the reviewed release-7 profile, pinned on the request.
     */
    suspend fun write(
        client: TowerClient,
        profile: AgentConfigProfile?,
        workspaceId: String,
        appNpub: String,
        signerNpub: String,
        ownerNpub: String?,
        ownerActorId: String,
        signer: EventSigner,
        a: RoutineAssignment,
        recordId: String,
        mutationId: String,
    ): TypedWrite {
        if (profile == null) return TypedWrite.Failed(0, "not_bundled")
        if (ownerNpub == null || signerNpub != ownerNpub) return TypedWrite.Failed(403, "owner_only")
        val tables = TypedInboxTables(client, workspaceId, appNpub, profile.version)
        // One consent per author and exact pins (`dedupeConsents`): reuse an equal one, checked before anything is signed.
        tables.rows(TABLE).firstOrNull { equal(it, ownerActorId, ownerActorId, a) }?.let { return TypedWrite.Committed(listOf(it), true) }
        val proof = signer.sign(template(workspaceId, appNpub, recordId, ownerActorId, a))
        // Private to the owner and their grantees (owner_or_grant); the channel is bound by column, not as a container.
        return tables.write(TypedRowOp(TABLE, recordId.lowercase(), "insert", "0", rowData(ownerActorId, a, proof), null), mutationId)
    }
}
