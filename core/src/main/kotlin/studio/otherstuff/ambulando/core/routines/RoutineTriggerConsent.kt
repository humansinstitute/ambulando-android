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

    /** Who is asking, from verified local state (the last agent settings sync), never inferred from a name. */
    data class Requester(
        val signerNpub: String,
        val selfActorId: String?,
        val ownerNpub: String?,
        val ownerActorId: String?,
        /** NStack returned owner-scoped agent rows to this signer, which only a live owner grant allows. */
        val selfIsDelegate: Boolean,
        /** Current workspace members; null (not read yet) admits no delegate. */
        val memberActorIds: Set<String>?,
    )

    /**
     * `consentEnables`, requester side: the workspace owner, or a current member holding the owner's live read-and-write
     * delegation who did not write the edition being enabled (no self-authorisation). Null when allowed, else the reason.
     * The assigned Mac checks the same rules again with the full grant list before acting on any consent.
     */
    fun refusal(r: Requester, editionAuthorActorId: String): String? {
        val self = r.selfActorId ?: return "not_member"
        if (r.ownerActorId == null || r.ownerNpub == null) return "not_member"
        if (r.signerNpub == r.ownerNpub && self == r.ownerActorId) return null
        if (!r.selfIsDelegate || r.memberActorIds == null || self !in r.memberActorIds || self == r.ownerActorId) return "not_authorised"
        if (self == editionAuthorActorId) return "self_authorisation"
        return null
    }

    /** What happened to the consent for one assignment, so the assignment is never reported as more than it is. */
    sealed interface Outcome {
        /** A new consent was signed by the requester and NStack committed it. */
        data object Signed : Outcome
        /** An equal consent by the same requester already existed; nothing was signed or written. */
        data object AlreadySigned : Outcome
        /** Consent wasn't written; [code] says why. The assignment itself stands and the Mac still needs its local enable. */
        data class NotApplied(val code: String) : Outcome
    }

    /**
     * Signs and inserts the consent for [a] as [requester] (the owner or an authorised delegate, see [refusal]), unless an
     * equal one by the same requester already exists, which is checked before anything is signed. The consent row is in the
     * owner's scope; NStack records the requester as its author. Requires the reviewed release-7 profile, pinned on the request.
     */
    suspend fun write(
        client: TowerClient,
        profile: AgentConfigProfile?,
        workspaceId: String,
        appNpub: String,
        requester: Requester,
        editionAuthorActorId: String,
        signer: EventSigner,
        a: RoutineAssignment,
        recordId: String,
        mutationId: String,
    ): Outcome {
        if (profile == null) return Outcome.NotApplied("not_bundled")
        refusal(requester, editionAuthorActorId)?.let { return Outcome.NotApplied(it) }
        val owner = requester.ownerActorId!!
        val author = requester.selfActorId!!
        val tables = TypedInboxTables(client, workspaceId, appNpub, profile.version)
        // One consent per author and exact pins (`dedupeConsents`): reuse an equal one, checked before anything is signed.
        if (tables.rows(TABLE).any { equal(it, owner, author, a) }) return Outcome.AlreadySigned
        val proof = signer.sign(template(workspaceId, appNpub, recordId, owner, a))
        // Private to the owner and their grantees (owner_or_grant); the channel is bound by column, not as a container.
        return when (val w = tables.write(TypedRowOp(TABLE, recordId.lowercase(), "insert", "0", rowData(owner, a, proof), null), mutationId)) {
            is TypedWrite.Committed -> Outcome.Signed
            is TypedWrite.Failed -> Outcome.NotApplied(w.code ?: "http_${w.status}")
            is TypedWrite.Conflict -> Outcome.NotApplied(w.code ?: "conflict")
        }
    }
}
