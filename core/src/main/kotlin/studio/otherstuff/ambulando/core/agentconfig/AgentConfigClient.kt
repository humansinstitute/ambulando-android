package studio.otherstuff.ambulando.core.agentconfig

import kotlinx.coroutines.CancellationException
import studio.otherstuff.ambulando.core.chiefofstaff.CachedChiefOfStaffAssignment
import studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffAssignment
import studio.otherstuff.ambulando.core.chiefofstaff.AssignmentLoadResult
import studio.otherstuff.ambulando.core.chiefofstaff.readChiefOfStaffAssignment
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import studio.otherstuff.ambulando.core.appdata.AppSchemaManifestDigest
import studio.otherstuff.ambulando.core.appdata.RoutinesSchema
import studio.otherstuff.ambulando.core.appdata.TypedInboxInstaller
import studio.otherstuff.ambulando.core.appdata.TypedInboxTables
import studio.otherstuff.ambulando.core.appdata.TypedRowOp
import studio.otherstuff.ambulando.core.appdata.TypedWrite
import studio.otherstuff.ambulando.core.appdata.matchesTypedProfile
import studio.otherstuff.ambulando.core.chat.members
import studio.otherstuff.ambulando.core.routines.RoutineClient
import studio.otherstuff.ambulando.core.transport.TowerAPI
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerJson
import studio.otherstuff.ambulando.core.transport.parseJsonObjectOrNull
import studio.otherstuff.ambulando.core.transport.string

/**
 * The reviewed App Data profile carrying the agent tables. Only a release-reviewed package may supply it; a pin is
 * never derived from a server reply. [bundled] comes from the storage 7 release fixture shipped in this build
 * (`app-schema/ambulando-agents-v7.json`, copied verbatim from sol `tests/fixtures/agents-channel/release-7.json`). It
 * is used only when the manifest's own canonical digest equals the reviewed pin, it installs over the bundled Routines
 * storage 6, and it declares every agent table; otherwise remote agent configuration stays off. Android never stages or
 * approves it: the owner does that on the Mac.
 */
data class AgentConfigProfile(val version: Long, val sha256: String) {
    init { require(version > 6 && Regex("^[0-9a-f]{64}$").matches(sha256)) }

    companion object {
        val TABLES = listOf(AgentGrant.TABLE, AgentMachineOffer.TABLE, AgentEdition.TABLE, AgentStatus.TABLE, "routine_trigger_consents")
        /** Release-reviewed pin for contract draft 5 (sol agents-r3). Changing it is a release review decision. */
        const val REVIEWED_VERSION = 7L
        const val REVIEWED_SHA256 = "2ab2003e2a4ec6eca74598be63bf9f889925e124aa3c52f420fb3e6860a163f9"
        private const val RESOURCE_PATH = "app-schema/ambulando-agents-v7.json"

        val bundled: AgentConfigProfile? by lazy {
            AgentConfigProfile::class.java.classLoader?.getResourceAsStream(RESOURCE_PATH)?.bufferedReader()?.use { it.readText() }
                ?.let { runCatching { reviewed(it, REVIEWED_VERSION, REVIEWED_SHA256) }.getOrNull() }
        }

        /** Verifies a release fixture against the reviewed pin; throws when anything differs. */
        internal fun reviewed(release: String, version: Long, sha: String): AgentConfigProfile {
            val r = TowerJson.parseToJsonElement(release).jsonObject
            val manifest = r.getValue("manifest").jsonObject
            require(r["manifest_version"]?.jsonPrimitive?.content == version.toString() && r["manifest_sha256"]?.jsonPrimitive?.content == sha)
            require(AppSchemaManifestDigest.of(manifest.toString()) == sha && manifest["version"]?.jsonPrimitive?.content == version.toString())
            require(r.getValue("install_from").jsonArray.any {
                it.jsonObject["manifest_version"]?.jsonPrimitive?.content == RoutinesSchema.VERSION.toString() &&
                    it.jsonObject["manifest_sha256"]?.jsonPrimitive?.content == RoutinesSchema.SHA256
            })
            require(manifest.getValue("tables").jsonObject.keys.containsAll(TABLES))
            return AgentConfigProfile(version, sha)
        }
    }
}

sealed interface AgentConfigAvailability {
    val wire: String get() = when (this) {
        Ready -> "ready"; NotBundled -> "not_bundled"; NeedsSchemaUpdate -> "needs_schema_update"
        EncryptedWorkspaceUnsupported -> "encrypted_workspace"; is Unavailable -> code
    }
    data object Ready : AgentConfigAvailability
    data object NotBundled : AgentConfigAvailability
    data object NeedsSchemaUpdate : AgentConfigAvailability
    data object EncryptedWorkspaceUnsupported : AgentConfigAvailability
    data class Unavailable(val code: String) : AgentConfigAvailability
}

data class AgentConfigServerRows(
    val editions: List<JsonObject>,
    val statuses: List<JsonObject>,
    val grants: List<JsonObject>,
    val offers: List<JsonObject>,
    val machines: List<AgentMachine>,
    val members: List<AgentMember>,
    val ownerActorId: String?,
    val ownerNpub: String?,
    val selfActorId: String?,
    val selfIsDelegate: Boolean,
    val chiefActorId: String? = null,
    val events: List<JsonObject> = emptyList(),
)

sealed interface AgentSendResult {
    data class Committed(val row: JsonObject?) : AgentSendResult
    /** The revision number was taken or the row changed: re-read and let the person decide. Never renumbered silently. */
    data class Conflict(val code: String?) : AgentSendResult
    /** Refused for good (permission, validation). Kept for the person to edit or discard. */
    data class Refused(val status: Int, val code: String?) : AgentSendResult
    /** Network or server trouble: retried with the same mutation id and bytes. */
    data class Retry(val status: Int, val code: String?) : AgentSendResult
}

/** What the background job needs from NStack; [AgentConfigClient] is the real implementation. */
interface AgentConfigRemote {
    suspend fun availability(): AgentConfigAvailability
    suspend fun send(pending: PendingAgentEdition): AgentSendResult
    suspend fun decide(entry: JsonObject): AgentSendResult = AgentSendResult.Refused(404, "unsupported")
    suspend fun fetch(): AgentConfigServerRows
}

internal fun ChiefOfStaffAssignment.agentEditor(
    workspace: String, owner: String, app: String, members: List<AgentMember>, previous: ChiefOfStaffAssignment?,
): String? {
    if (workspaceId != workspace || workspaceOwnerNpub != owner || appNpub != app || !isAssigned || assignmentRevision < 1) return null
    if (previous != null && (assignmentRevision < previous.assignmentRevision ||
            (assignmentRevision == previous.assignmentRevision && this != previous))) return null
    return members.singleOrNull { it.isAgent && it.actorId == assignedActorId && it.npub == assignedNpub }?.actorId
}

/** Network side for one workspace boundary. Called only from background sync jobs, never from Compose. */
class AgentConfigClient(
    private val client: TowerClient,
    private val workspaceId: String,
    private val appNpub: String,
    private val ownerNpub: String?,
    private val profile: AgentConfigProfile?,
    private val routines: RoutineClient,
    private val signerNpub: String,
    private val cachedAssignment: suspend () -> CachedChiefOfStaffAssignment? = { null },
) : AgentConfigRemote {
    private val base = "/api/v5/workspaces/${workspaceId.lowercase()}/apps/$appNpub"
    private val tables = profile?.let { TypedInboxTables(client, workspaceId, appNpub, it.version) }

    private var eventTables: TypedInboxTables? = null

    override suspend fun availability(): AgentConfigAvailability {
        eventTables = null
        val p = profile ?: return AgentConfigAvailability.NotBundled
        // Fail closed: a workspace known to be sync-encrypted never receives these plaintext rows, and one whose state
        // this process has not read yet is not treated as plaintext by default.
        val guard = studio.otherstuff.ambulando.core.wsenc.EncryptedWorkspaceGuard
        if (guard.isEncrypted(client.origin.url, workspaceId)) return AgentConfigAvailability.EncryptedWorkspaceUnsupported
        if (guard.discoveryRequired() && !guard.isResolved(client.origin.url, workspaceId)) return AgentConfigAvailability.Unavailable("encryption_state_unknown")
        val enc = client.exchange("GET", "/api/v4/flightdeck-pg/workspaces/${workspaceId.lowercase()}/encryption/state", appNpub, null)
        if (enc.status !in 200..299) return AgentConfigAvailability.Unavailable(parseJsonObjectOrNull(enc.body)?.string("code") ?: "http_${enc.status}")
        val state = parseJsonObjectOrNull(enc.body)
        if (state?.string("workspace_id") != workspaceId || state.string("mode") != "standard") return AgentConfigAvailability.EncryptedWorkspaceUnsupported
        val discovery = client.exchange("GET", "$base/capabilities", null, null)
        val d = parseJsonObjectOrNull(discovery.body)
        val stored = d?.string("storage_manifest_version")?.toLongOrNull()
        if (discovery.status == 404 && d?.string("code") == "not_installed") return AgentConfigAvailability.NeedsSchemaUpdate
        if (discovery.status !in 200..299 || d == null) return AgentConfigAvailability.Unavailable(d?.string("code") ?: "http_${discovery.status}")
        if (stored == null || stored < p.version) return AgentConfigAvailability.NeedsSchemaUpdate
        val reviewed = if (stored in 9L..12L) approvalProfile else null
        if (reviewed != null) {
            val storageDigest = when (stored) {
                10L -> RoutinesSchema.LOCAL_SHA
                11L -> RoutinesSchema.QUICK_SHA
                12L -> RoutinesSchema.HISTORY_SHA
                else -> reviewed.sha256
            }
            val response = client.exchange("GET", "$base/capabilities", null, null,
                extraHeaders = mapOf(TypedInboxInstaller.PROFILE_HEADER to reviewed.version.toString()))
            val profileCaps = parseJsonObjectOrNull(response.body)
            if (response.status !in 200..299 || profileCaps?.matchesTypedProfile(reviewed.version, reviewed.sha256,
                    stored, storageDigest, AgentConfigProfile.TABLES + EVENTS) != true)
                return AgentConfigAvailability.Unavailable("agent_profile_unavailable")
            eventTables = TypedInboxTables(client, workspaceId, appNpub, reviewed.version)
            return AgentConfigAvailability.Ready
        }
        val pinned = client.exchange("GET", "$base/capabilities", null, null, extraHeaders = mapOf(TypedInboxInstaller.PROFILE_HEADER to p.version.toString()))
        val caps = parseJsonObjectOrNull(pinned.body) ?: return AgentConfigAvailability.Unavailable("http_${pinned.status}")
        val next = RoutinesSchema.stepData?.review
        val ok = pinned.status in 200..299 && (caps.matchesTypedProfile(p.version, p.sha256, p.version, p.sha256, AgentConfigProfile.TABLES) ||
            (next != null && p.version == next.baseVersion && p.sha256 == next.baseSha256 &&
                caps.matchesTypedProfile(p.version, p.sha256, next.version, next.sha256, AgentConfigProfile.TABLES)))
        return if (ok) AgentConfigAvailability.Ready else AgentConfigAvailability.Unavailable("agent_profile_unavailable")
    }

    /**
     * Fresh authority inputs and rows: workspace members (owner actor from the workspace owner npub, and the signer's
     * actor), the storage 7 tables NStack lets this signer read, and, for the owner only, the machine directory. A
     * delegate's choice of machines comes from the owner's offers alone, so the directory is never widened.
     */
    override suspend fun fetch(): AgentConfigServerRows {
        val t = eventTables ?: checkNotNull(tables) { "profile" }
        val ws = workspaceId.lowercase()
        val members = TowerAPI(client).members(workspaceId, appNpub).filter { it.workspaceId == ws }
            .map { AgentMember(it.actorId.lowercase(), it.npub, it.isAgent, it.label) }
        val owner = ownerNpub?.let { npub -> members.singleOrNull { it.npub == npub && !it.isAgent }?.actorId }
        val self = members.singleOrNull { it.npub == signerNpub }?.actorId
        val editions = t.rows(AgentEdition.TABLE)
        val offers = t.rows(AgentMachineOffer.TABLE)
        val isOwner = owner != null && self == owner && signerNpub == ownerNpub
        val machines = if (!isOwner) emptyList() else routines.fetchDevicesVerified().map {
            AgentMachine(it.id, it.name, it.npub, it.revoked, it.modelIds, it.modelsReportedAt)
        }
        // Preserve the separate Routine consent check. Row visibility never authorises an agent edit.
        val routineDelegate = !isOwner && owner != null && members.any { it.actorId == self && !it.isAgent } && (editions + offers).any { it.string("owner_id") == owner }
        val chief = if (owner == null || ownerNpub == null) null else try {
            val cached = cachedAssignment()
            val result = TowerAPI(client).readChiefOfStaffAssignment(ws, ownerNpub, appNpub, verifyAcl = true,
                expectedCanonicalChannelId = cached?.canonicalChannelId, expectedCanonicalFileId = cached?.canonicalFileId)
            if (cached != cachedAssignment()) null else (result as? AssignmentLoadResult.Ready)?.assignment
                ?.agentEditor(ws, ownerNpub, appNpub, members, cached?.assignment)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null // Assignment unavailable. Preserve owner access and reject delegated writes.
        }
        val visible = isOwner || (chief != null && chief == self)
        return AgentConfigServerRows(if (visible) editions else emptyList(), if (visible) t.rows(AgentStatus.TABLE) else emptyList(),
            emptyList(), if (visible) offers else emptyList(), machines, members, owner, ownerNpub, self, routineDelegate, chief,
            if (isOwner) eventTables?.rows(EVENTS).orEmpty() else emptyList())
    }

    override suspend fun decide(entry: JsonObject): AgentSendResult {
        val t = eventTables ?: return AgentSendResult.Refused(404, "unsupported")
        return result(t.write(entry.operation(), entry.uuid("mutation")))
    }

    /** One insert per edition with the edition id as row key and a stable mutation id, so a lost reply replays from the receipt. */
    override suspend fun send(pending: PendingAgentEdition): AgentSendResult {
        val t = eventTables ?: checkNotNull(tables) { "profile" }
        val e = pending.edition
        val op = TypedRowOp(AgentEdition.TABLE, e.id, "insert", "0", e.rowData(), null)
        return result(t.write(op, pending.mutationId))
    }

    private fun result(r: TypedWrite): AgentSendResult {
        return when (r) {
            is TypedWrite.Committed -> AgentSendResult.Committed(r.rows.firstOrNull())
            is TypedWrite.Conflict -> AgentSendResult.Conflict(r.code)
            is TypedWrite.Failed -> if (r.status in 500..599 || r.status == 429 || r.status == 0) AgentSendResult.Retry(r.status, r.code) else AgentSendResult.Refused(r.status, r.code)
        }
    }
}
