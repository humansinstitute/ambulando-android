package studio.otherstuff.ambulando.core.agentconfig

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.store.StoreTable
import studio.otherstuff.ambulando.core.store.state
import studio.otherstuff.ambulando.core.transport.TowerJson

/** The server rows last read for one boundary plus this device's unsent saves. Rows are re-verified by the same parsers on load. */
data class AgentConfigSnapshot(
    val editions: List<JsonObject> = emptyList(),
    val statuses: List<JsonObject> = emptyList(),
    /** Visible only to the grantor, so empty on a delegate's device. */
    val grants: List<JsonObject> = emptyList(),
    val offers: List<JsonObject> = emptyList(),
    /** The owner's device directory; delegates never read it (no directory widening). */
    val machines: List<AgentMachine> = emptyList(),
    val members: List<AgentMember> = emptyList(),
    val ownerActorId: String? = null,
    val ownerNpub: String? = null,
    /** The signer's actor id, and whether the owner's rows were readable to them as a non-owner (an explicit grant). */
    val selfActorId: String? = null,
    val selfIsDelegate: Boolean = false,
    val pending: List<PendingAgentEdition> = emptyList(),
    val refreshedAt: String? = null,
    /** The last availability check: `ready`, `not_bundled`, `needs_schema_update`, `encrypted_workspace` or an error code. */
    val availability: String? = null,
    val chiefActorId: String? = null,
    val events: List<JsonObject> = emptyList(),
    val decisions: List<JsonObject> = emptyList(),
) {
    val authority get() = AgentAuthority(ownerActorId, setOfNotNull(chiefActorId),
        members.filter { it.isAgent }.map { it.actorId }.toSet())
    val selfIsChief get() = chiefActorId != null && selfActorId == chiefActorId && members.any { it.isAgent && it.actorId == chiefActorId }
    val parsedEditions get() = editions.mapNotNull { runCatching { AgentEdition.parse(it) }.getOrNull() }
    val parsedStatuses get() = statuses.mapNotNull { runCatching { AgentStatus.parse(it) }.getOrNull() }
    val offered get() = AgentConfigProjection.offeredBindings(offers.mapNotNull { runCatching { AgentMachineOffer.parse(it) }.getOrNull() }, authority)
    fun agents(): List<RemoteAgent> = AgentConfigProjection.project(parsedEditions, parsedStatuses, authority, pending)
    // Use completed provisioning or an applied edition. Drafts never rename a member.
    internal fun appliedNames(workspaceId: String): Map<String, String> =
        reviews().filter { it.action == "provisioned" && studio.otherstuff.ambulando.core.nostr.NostrKeys.isValidNpub(it.reason) }
            .mapNotNull { review -> review.spec.text("name")?.let { review.reason to it } }.toMap() +
        agents().mapNotNull { agent ->
            val applied = agent.applied()?.takeIf { it.homeWorkspaceId == workspaceId } ?: return@mapNotNull null
            agent.agentNpub?.let { it to applied.settings.name }
        }.toMap()

    val isOwner get() = selfActorId != null && selfActorId == ownerActorId
    /** Machines this signer may choose: the owner's directory, or (for a delegate) the owner's offers only. */
    val choosableMachines: List<AgentMachine> get() = if (isOwner) machines
        else offered.values.map { AgentMachine(it.bindingId, it.label, "", false, it.modelIds, it.modelsReportedAt, true) }

    fun encode(): String = JsonObject(linkedMapOf(
        "v" to JsonPrimitive(VERSION),
        "events" to JsonArray(events),
        "decisions" to JsonArray(decisions),
        "editions" to JsonArray(editions),
        "statuses" to JsonArray(statuses),
        "grants" to JsonArray(grants),
        "offers" to JsonArray(offers),
        "machines" to JsonArray(machines.map { it.encode() }),
        "members" to JsonArray(members.map { JsonObject(linkedMapOf("actor_id" to JsonPrimitive(it.actorId), "npub" to JsonPrimitive(it.npub),
            "agent" to JsonPrimitive(it.isAgent), "name" to JsonPrimitive(it.name))) }),
        "owner_actor_id" to (ownerActorId?.let { JsonPrimitive(it) } ?: JsonNull),
        "owner_npub" to (ownerNpub?.let { JsonPrimitive(it) } ?: JsonNull),
        "self_actor_id" to (selfActorId?.let { JsonPrimitive(it) } ?: JsonNull),
        "chief_actor_id" to (chiefActorId?.let { JsonPrimitive(it) } ?: JsonNull),
        "self_is_delegate" to JsonPrimitive(selfIsDelegate),
        "pending" to JsonArray(pending.map { it.encode() }),
        "refreshed_at" to (refreshedAt?.let { JsonPrimitive(it) } ?: JsonNull),
        "availability" to (availability?.let { JsonPrimitive(it) } ?: JsonNull),
    )).toString()

    companion object {
        const val VERSION = 3

        fun decode(raw: String?): AgentConfigSnapshot {
            val o = raw?.let { runCatching { TowerJson.parseToJsonElement(it) as? JsonObject }.getOrNull() } ?: return AgentConfigSnapshot()
            if ((o["v"] as? JsonPrimitive)?.content != VERSION.toString()) return AgentConfigSnapshot()
            fun rows(key: String) = ((o[key] as? JsonArray) ?: JsonArray(emptyList())).mapNotNull { it as? JsonObject }
            return AgentConfigSnapshot(
                rows("editions"), rows("statuses"), rows("grants"), rows("offers"),
                rows("machines").mapNotNull { decodeMachine(it) },
                rows("members").mapNotNull { m -> runCatching { AgentMember(m.uuid("actor_id"), m.text("npub")!!, (m["agent"] as JsonPrimitive).booleanOrNull!!, m.text("name")!!) }.getOrNull() },
                o.text("owner_actor_id"), o.text("owner_npub"), o.text("self_actor_id"),
                (o["self_is_delegate"] as? JsonPrimitive)?.booleanOrNull == true,
                rows("pending").mapNotNull { decodePending(it) },
                o.text("refreshed_at"), o.text("availability"), o.text("chief_actor_id"), rows("events"), rows("decisions"),
            )
        }

        private fun AgentMachine.encode() = JsonObject(linkedMapOf(
            "binding_id" to JsonPrimitive(bindingId), "name" to JsonPrimitive(name), "npub" to JsonPrimitive(npub),
            "revoked" to JsonPrimitive(revoked),
            "model_ids" to (modelIds?.let { ids -> JsonArray(ids.map { JsonPrimitive(it) }) } ?: JsonNull),
            "models_reported_at" to (modelsReportedAt?.let { JsonPrimitive(it) } ?: JsonNull),
        ))

        private fun decodeMachine(o: JsonObject): AgentMachine? = runCatching {
            AgentMachine(o.uuid("binding_id"), o.text("name")!!, o.text("npub")!!, (o["revoked"] as JsonPrimitive).booleanOrNull!!,
                AgentModelIds.parse(o["model_ids"]), o.text("models_reported_at"))
        }.getOrNull()

        private fun PendingAgentEdition.encode() = JsonObject(linkedMapOf(
            "id" to JsonPrimitive(edition.id),
            "owner_id" to JsonPrimitive(edition.ownerId),
            "payload" to edition.payload(),
            "mutation_id" to JsonPrimitive(mutationId),
            "state" to JsonPrimitive(state.name.lowercase()),
            "code" to (code?.let { JsonPrimitive(it) } ?: JsonNull),
            "replaces" to JsonArray(replaces.map { JsonPrimitive(it) }),
        ))

        private fun decodePending(o: JsonObject): PendingAgentEdition? = runCatching {
            val edition = AgentEdition.parsePayload(o["payload"] as JsonObject, o.uuid("id"), o.uuid("owner_id"), null, null)
            PendingAgentEdition(edition, o.text("mutation_id")!!, PendingAgentEdition.PendingState.valueOf(o.text("state")!!.uppercase()), o.text("code"),
                (o["replaces"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty())
        }.getOrNull()
    }
}

/**
 * Local-first persistence for agent configuration in the active workspace partition (`app_state`). A save writes the
 * edition into the pending queue in one SQLite transaction, so the edit survives restart before any network work.
 * Writes emit [StoreTable.AGENTS] for the workspace only.
 */
object AgentConfigStore {
    /** One snapshot per full boundary: normalised origin, account signer, application namespace and workspace. */
    fun key(boundary: studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary) = "agent-config:${boundary.id}"

    suspend fun load(store: LocalStore, key: String): AgentConfigSnapshot = AgentConfigSnapshot.decode(store.reader.state(key))

    /** Read-modify-write of the snapshot inside one IMMEDIATE transaction. */
    suspend fun update(store: LocalStore, workspaceId: String, key: String, change: (AgentConfigSnapshot) -> AgentConfigSnapshot): AgentConfigSnapshot {
        var result = AgentConfigSnapshot()
        store.writer.write {
            val current = AgentConfigSnapshot.decode(db.textValue("SELECT value FROM app_state WHERE key = ?", key))
            result = change(current)
            db.run("INSERT INTO app_state(key, value) VALUES(?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value", key, result.encode())
            val names = JsonObject(result.appliedNames(workspaceId).mapValues { JsonPrimitive(it.value) })
            db.run("INSERT INTO app_state(key, value) VALUES(?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                "$key:applied-names", names.toString())
            emit(StoreTable.AGENTS, workspaceId)
        }
        return result
    }

    /**
     * Queues [edition] durably. A newer save for the same agent replaces the unsent one. If the earlier one did reach
     * NStack, it is now the head and the replacement no longer names it as base: it is rejected as a conflict, never renumbered.
     */
    suspend fun enqueue(store: LocalStore, workspaceId: String, key: String, edition: AgentEdition, mutationId: String, replaces: List<String> = emptyList()) =
        update(store, workspaceId, key) { s ->
            s.copy(pending = s.pending.filterNot { it.edition.agentId == edition.agentId } +
                PendingAgentEdition(edition, mutationId, PendingAgentEdition.PendingState.QUEUED, replaces = replaces))
        }

    suspend fun discard(store: LocalStore, workspaceId: String, key: String, agentId: String) =
        update(store, workspaceId, key) { s -> s.copy(pending = s.pending.filterNot { it.edition.agentId == agentId }) }
}
