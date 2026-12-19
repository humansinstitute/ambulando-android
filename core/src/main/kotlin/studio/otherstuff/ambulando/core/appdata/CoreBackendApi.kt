package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerJson
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.transport.isUUID
import studio.otherstuff.ambulando.core.transport.jsonBody
import java.util.UUID

/** Backend connection identity before a workspace or application is selected. No signing key is held here. */
data class CoreBackendBoundary(val origin: String, val signerNpub: String)
class CoreBackendError(val code: String, val status: Int? = null) : Exception(code, null, false, false)
private fun coreFailure(code: String): Nothing = throw CoreBackendError(code)
private val coreHash = Regex("^[a-f0-9]{64}$")
private val coreFeature = Regex("^[a-z][a-z0-9_.-]{0,127}$")
private const val CORE_SAFE_INTEGER = 9_007_199_254_740_991L
private fun coreUuid(id: String): String {
    if (!isUUID(id) || id != id.lowercase()) coreFailure("invalid_core_uuid")
    return id
}
private fun coreNpub(value: String): String {
    val hex = NostrKeys.publicKeyHex(value) ?: coreFailure("invalid_core_identity")
    if (NostrKeys.npub(hex) != value) coreFailure("invalid_core_identity")
    return value
}
private fun coreString(value: String, min: Int, max: Int): String {
    if (value.length !in min..max || value.contains('\u0000')) coreFailure("invalid_core_text")
    var i = 0
    while (i < value.length) {
        val c = value[i++]
        if (c.isHighSurrogate()) { if (i >= value.length || !value[i++].isLowSurrogate()) coreFailure("invalid_core_text") }
        else if (c.isLowSurrogate()) coreFailure("invalid_core_text")
    }
    return value
}
private fun JsonObject.coreText(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.coreNumber(key: String): Long? = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toLongOrNull()?.takeIf { it in 0..CORE_SAFE_INTEGER }
private fun JsonObject.coreFlag(key: String): Boolean? = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.content?.let { when (it) { "true" -> true; "false" -> false; else -> null } }
private fun JsonObject.coreObjects(key: String, limit: Int): List<JsonObject> {
    val values = this[key] as? JsonArray ?: coreFailure("malformed_core_response")
    if (values.size > limit) coreFailure("core_response_limit")
    return values.map { it as? JsonObject ?: coreFailure("malformed_core_response") }
}
private fun coreRevision(value: String): String {
    if (!Regex("^(0|[1-9][0-9]{0,18})$").matches(value) || value.toLongOrNull()?.let { it <= Long.MAX_VALUE - 1 } != true) coreFailure("invalid_authority_revision")
    return value
}
private fun coreObject(bytes: ByteArray): JsonObject {
    if (bytes.size > 2_000_000) coreFailure("core_response_limit")
    val text = bytes.toString(Charsets.UTF_8)
    var depth = 0; var quoted = false; var escaped = false
    for (c in text) if (quoted) {
        if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') quoted = false
    } else when (c) {
        '"' -> quoted = true
        '{', '[' -> if (++depth > 32) coreFailure("core_response_limit")
        '}', ']' -> if (--depth < 0) coreFailure("malformed_core_response")
    }
    return try { TowerJson.parseToJsonElement(text) as? JsonObject ?: coreFailure("malformed_core_response") }
    catch (error: CoreBackendError) { throw error } catch (_: Exception) { coreFailure("malformed_core_response") }
}

data class CoreBackendWorkspace(val workspaceId: String, val serviceNpub: String, val namespaceNpub: String, val ownerNpub: String, val name: String, val description: String)
data class CoreWorkspacePage(val workspaces: List<CoreBackendWorkspace>, val nextAfter: String?)
@ConsistentCopyVisibility
data class CoreWorkspaceCreateIntent internal constructor(val boundary: CoreBackendBoundary, val serviceNpub: String, val workspaceId: String, val name: String, val description: String, val body: String)
data class CoreWorkspaceCreated(val workspace: CoreBackendWorkspace, val replayed: Boolean)
data class CoreBackendFeature(val id: String, val version: Long, val ready: Boolean, val partBytes:Long?=null, val maxBytes:Long?=null)
data class CoreBackendCapabilities(val workspaceId: String, val ready: Boolean, val features: Map<String, CoreBackendFeature>, val limits: Map<String, Long>, val resourceInheritance: Boolean, val privateContentEncryption: Boolean) {
    /** Only advertised, currently ready versions satisfy a requirement. An HTTP 503 never reaches this value. */
    fun requireSupported(required: Map<String, Long>, requireInheritance: Boolean = false, requirePrivateEncryption: Boolean = false) {
        if (required.any { !coreFeature.matches(it.key) || it.value < 1 }) coreFailure("invalid_capability_requirement")
        if (!ready || required.any { (id, version) -> features[id]?.let { it.ready && it.version >= version } != true } || requireInheritance && !resourceInheritance || requirePrivateEncryption && !privateContentEncryption) coreFailure("required_core_capability_unavailable")
    }
}
data class CoreBackendInstallation(val appNpub: String, val appSlug: String, val version: Long, val sha256: String)
data class CoreAuthorityMember(val actorId: String, val npub: String, val kind: String, val role: String)
data class CoreAuthorityGroup(val groupId: String, val name: String, val kind: String, val membershipManaged: Boolean = false)
data class CoreAuthorityGroupMember(val groupId: String, val actorId: String)
data class CoreAuthoritySnapshot(val workspaceId: String, val revision: String, val members: List<CoreAuthorityMember>, val groups: List<CoreAuthorityGroup>, val groupMembers: List<CoreAuthorityGroupMember>)
sealed interface CoreAuthorityOperation {
    data class AddMember(val npub: String, val agent: Boolean = false) : CoreAuthorityOperation
    data class RemoveMember(val npub: String) : CoreAuthorityOperation
    data class CreateGroup(val groupId: String, val name: String) : CoreAuthorityOperation
    data class GroupMember(val groupId: String, val npub: String, val add: Boolean) : CoreAuthorityOperation
}
@ConsistentCopyVisibility
data class CoreAuthorityChangeIntent internal constructor(val boundary: CoreBackendBoundary, val serviceNpub: String, val workspaceId: String, val expectedRevision: String, val mutationId: String, val operationCount: Int, val body: String, val bodySha256: String)
data class CoreAuthorityChanged(val workspaceId: String, val revision: String, val mutationId: String, val appliedOperations: Int, val replayed: Boolean)

/**
 * Signed app-neutral connection/discovery primitives only. It never selects an app, installs a schema, reroutes legacy
 * records, starts a sync engine or grants authority automatically. The service identity comes from the descriptor the
 * caller already approved; workspace service identities are namespace hashes, not signing authorities.
 */
class CoreBackendApi(client: TowerClient, val boundary: CoreBackendBoundary, val serviceNpub: String, private val currentBoundary: suspend () -> CoreBackendBoundary?) {
    private val client: TowerClient
    init {
        require(TowerOrigin(boundary.origin).url == boundary.origin && client.origin.url == boundary.origin)
        coreNpub(boundary.signerNpub); coreNpub(serviceNpub)
        val signer = client.signer ?: coreFailure("identity_locked")
        this.client = TowerClient(client.origin, client.transport, EventSigner { template ->
            requireBoundary(); val event = signer.sign(template); requireBoundary()
            if (NostrKeys.npub(event.pubkey) != boundary.signerNpub) coreFailure("identity_changed")
            event
        })
    }
    private suspend fun requireBoundary() { if (currentBoundary() != boundary) coreFailure("backend_boundary_changed") }
    private suspend fun send(method: String, path: String, body: String? = null, query: List<Pair<String, String>> = emptyList()): JsonObject {
        requireBoundary()
        val response = client.exchange(method, path, null, body?.toByteArray(Charsets.UTF_8), query)
        requireBoundary()
        val value = try { coreObject(response.body) } catch (error: CoreBackendError) { if (response.status in 200..299) throw error else null }
        if (response.status !in 200..299) throw CoreBackendError(value?.coreText("code")?.takeIf { Regex("^[a-z][a-z0-9_]{0,100}$").matches(it) } ?: "core_backend_unavailable", response.status)
        return value ?: coreFailure("malformed_core_response")
    }
    private fun workspace(value: JsonObject, expected: String? = null): CoreBackendWorkspace {
        val id = coreUuid(value.coreText("workspace_id") ?: coreFailure("malformed_workspace"))
        if (expected != null && id != expected) coreFailure("workspace_binding_mismatch")
        val owner = coreNpub(value.coreText("workspace_owner_npub") ?: coreFailure("malformed_workspace"))
        if (value.coreText("service_npub") != serviceNpub) coreFailure("backend_service_mismatch")
        val namespace = coreNpub(value.coreText("workspace_service_npub") ?: coreFailure("malformed_workspace"))
        if (namespace != namespaceIdentity(serviceNpub, owner, id)) coreFailure("workspace_namespace_mismatch")
        return CoreBackendWorkspace(id, serviceNpub, namespace, owner, coreString(value.coreText("name") ?: coreFailure("malformed_workspace"), 1, 200), coreString(value.coreText("description") ?: coreFailure("malformed_workspace"), 0, 4096))
    }
    /**
     * @param skipForeign on a backend that also hosts typed workspaces the list contains rows whose namespace identity is not a
     * core namespace; those are skipped (and never treated as core) instead of failing the whole page.
     */
    suspend fun listPage(limit: Int = 100, after: String? = null, skipForeign: Boolean = false): CoreWorkspacePage {
        if (limit !in 1..200) coreFailure("invalid_workspace_limit")
        after?.let(::coreUuid)
        val result = send("GET", "/api/v5/workspaces", query = listOf("limit" to limit.toString()) + (after?.let { listOf("after" to it) } ?: emptyList()))
        val objects = result.coreObjects("workspaces", limit)
        val ids = objects.map { coreUuid(it.coreText("workspace_id") ?: coreFailure("malformed_workspace")) }
        val rows = objects.mapNotNull { row ->
            try { workspace(row) } catch (error: CoreBackendError) {
                if (skipForeign && error.code in setOf("workspace_namespace_mismatch", "backend_service_mismatch")) null else throw error
            }
        }
        var previous = after
        for (id in ids) { if (previous != null && id <= previous) coreFailure("workspace_page_order"); previous = id }
        val more = result.coreFlag("has_more") ?: coreFailure("malformed_workspace_page")
        val next = result.coreText("next_after")
        if (more && (ids.isEmpty() || next != ids.last()) || !more && result["next_after"] != JsonNull) coreFailure("malformed_workspace_page")
        return CoreWorkspacePage(rows, next)
    }
    suspend fun listAll(pageLimit: Int = 100, maxPages: Int = 10, skipForeign: Boolean = false): List<CoreBackendWorkspace> {
        if (maxPages !in 1..100) coreFailure("invalid_workspace_limit")
        val rows = mutableListOf<CoreBackendWorkspace>(); var after: String? = null
        repeat(maxPages) { val page = listPage(pageLimit, after, skipForeign); rows += page.workspaces; after = page.nextAfter; if (after == null) return rows }
        coreFailure("workspace_list_limit")
    }
    suspend fun read(workspaceId: String): CoreBackendWorkspace {
        coreUuid(workspaceId)
        return workspace(send("GET", "/api/v5/workspaces/$workspaceId")["workspace"] as? JsonObject ?: coreFailure("malformed_workspace"), workspaceId)
    }
    fun createIntent(name: String, description: String = "", workspaceId: String = UUID.randomUUID().toString()): CoreWorkspaceCreateIntent {
        coreUuid(workspaceId); val trimmed = coreString(name.trim(), 1, 200); coreString(description, 0, 4096)
        return CoreWorkspaceCreateIntent(boundary, serviceNpub, workspaceId, trimmed, description, createBody(workspaceId, trimmed, description))
    }
    suspend fun create(intent: CoreWorkspaceCreateIntent): CoreWorkspaceCreated {
        if (intent.boundary != boundary || intent.serviceNpub != serviceNpub || intent.body != createBody(intent.workspaceId, coreString(intent.name, 1, 200), coreString(intent.description, 0, 4096))) coreFailure("create_intent_mismatch")
        coreUuid(intent.workspaceId)
        val result = send("POST", "/api/v5/workspaces", intent.body)
        val created = workspace(result["workspace"] as? JsonObject ?: coreFailure("malformed_workspace"), intent.workspaceId)
        if (created.ownerNpub != boundary.signerNpub || created.name != intent.name || created.description != intent.description) coreFailure("create_intent_mismatch")
        return CoreWorkspaceCreated(created, result.coreFlag("replayed") ?: coreFailure("malformed_workspace_receipt"))
    }
    suspend fun capabilities(workspaceId: String): CoreBackendCapabilities {
        coreUuid(workspaceId)
        val result = send("GET", "/api/v5/workspaces/$workspaceId/capabilities")
        if (result.coreText("contract") != "nstack-core-capabilities-v1" || result.coreText("workspace_id") != workspaceId) coreFailure("core_capability_contract_mismatch")
        val features = result.coreObjects("features", 128).map { feature ->
            val id = feature.coreText("id")?.takeIf { coreFeature.matches(it) } ?: coreFailure("malformed_core_capabilities")
            CoreBackendFeature(id, feature.coreNumber("version")?.takeIf { it > 0 } ?: coreFailure("malformed_core_capabilities"), feature.coreFlag("ready") ?: coreFailure("malformed_core_capabilities"),feature.coreNumber("part_bytes"),feature.coreNumber("max_bytes"))
        }
        if (features.map { it.id }.toSet().size != features.size) coreFailure("duplicate_core_feature")
        val ready = result.coreFlag("ready") ?: coreFailure("malformed_core_capabilities")
        if (ready != features.filterNot { it.id=="app-resource-multipart.v1" }.all { it.ready }) coreFailure("inconsistent_core_readiness")
        val limitObject = result["limits"] as? JsonObject ?: coreFailure("malformed_core_capabilities")
        val limits = limitObject.keys.associateWith { limitObject.coreNumber(it)?.takeIf { n -> n > 0 } ?: coreFailure("malformed_core_limits") }
        if (!limits.keys.containsAll(listOf("app_tables", "resource_count", "resource_grants", "atomic_rows", "object_bytes"))) coreFailure("malformed_core_limits")
        return CoreBackendCapabilities(workspaceId, ready, features.associateBy { it.id }, limits, result.coreFlag("resource_inheritance") ?: coreFailure("malformed_core_capabilities"), result.coreFlag("private_content_encryption") ?: coreFailure("malformed_core_capabilities"))
    }
    suspend fun installations(workspaceId: String): List<CoreBackendInstallation> {
        coreUuid(workspaceId)
        val apps = send("GET", "/api/v5/workspaces/$workspaceId/installations").coreObjects("apps", 200).map { app ->
            CoreBackendInstallation(coreNpub(app.coreText("app_npub") ?: coreFailure("malformed_app_installation")), app.coreText("app_slug")?.takeIf { Regex("^[a-z][a-z0-9_]{0,31}$").matches(it) } ?: coreFailure("malformed_app_installation"), app.coreNumber("manifest_version")?.takeIf { it > 0 } ?: coreFailure("malformed_app_installation"), app.coreText("manifest_sha256")?.takeIf { coreHash.matches(it) } ?: coreFailure("malformed_app_installation"))
        }
        if (apps.map { it.appNpub }.toSet().size != apps.size) coreFailure("duplicate_app_installation")
        return apps
    }
    suspend fun authority(workspaceId: String): CoreAuthoritySnapshot {
        coreUuid(workspaceId)
        val result = send("GET", "/api/v5/workspaces/$workspaceId/authority")
        if (result.coreText("workspace_id") != workspaceId) coreFailure("authority_binding_mismatch")
        val members = result.coreObjects("members", 1000).map { CoreAuthorityMember(coreUuid(it.coreText("actor_id") ?: coreFailure("malformed_authority")), coreNpub(it.coreText("npub") ?: coreFailure("malformed_authority")), it.coreText("kind")?.takeIf { k -> k in setOf("human", "agent", "app", "service") } ?: coreFailure("malformed_authority"), it.coreText("role")?.takeIf { r -> r in setOf("owner", "admin", "member", "guest", "agent", "app") } ?: coreFailure("malformed_authority")) }
        val groups = result.coreObjects("groups", 1000).map { CoreAuthorityGroup(coreUuid(it.coreText("id") ?: coreFailure("malformed_authority")), coreString(it.coreText("name") ?: coreFailure("malformed_authority"), 1, 128), it.coreText("kind")?.takeIf { k -> k in setOf("system", "workspace", "scope", "channel", "dm", "agent", "app", "custom") } ?: coreFailure("malformed_authority"), it["membership_managed"] == JsonPrimitive(true)) }
        if (members.map { it.actorId }.toSet().size != members.size || members.map { it.npub }.toSet().size != members.size || groups.map { it.groupId }.toSet().size != groups.size) coreFailure("duplicate_authority_identity")
        val links = result.coreObjects("group_memberships", 1000).map { CoreAuthorityGroupMember(coreUuid(it.coreText("group_id") ?: coreFailure("malformed_authority")), coreUuid(it.coreText("actor_id") ?: coreFailure("malformed_authority"))) }
        if (links.toSet().size != links.size || links.any { link -> members.none { it.actorId == link.actorId } || groups.none { it.groupId == link.groupId } }) coreFailure("foreign_authority_link")
        return CoreAuthoritySnapshot(workspaceId, coreRevision(result.coreText("revision") ?: coreFailure("malformed_authority")), members, groups, links)
    }
    fun authorityIntent(workspaceId: String, expectedRevision: String, operations: List<CoreAuthorityOperation>, mutationId: String = UUID.randomUUID().toString()): CoreAuthorityChangeIntent {
        coreUuid(workspaceId); coreRevision(expectedRevision); coreUuid(mutationId)
        if (operations.size !in 1..100) coreFailure("authority_operation_limit")
        val ops = operations.map { op -> when (op) {
            is CoreAuthorityOperation.AddMember -> JsonObject(mapOf("kind" to JsonPrimitive("add_member"), "npub" to JsonPrimitive(coreNpub(op.npub)), "actor_kind" to JsonPrimitive(if (op.agent) "agent" else "human")))
            is CoreAuthorityOperation.RemoveMember -> JsonObject(mapOf("kind" to JsonPrimitive("remove_member"), "npub" to JsonPrimitive(coreNpub(op.npub))))
            is CoreAuthorityOperation.CreateGroup -> JsonObject(mapOf("kind" to JsonPrimitive("create_group"), "group_id" to JsonPrimitive(coreUuid(op.groupId)), "name" to JsonPrimitive(coreString(op.name.trim(), 1, 128))))
            is CoreAuthorityOperation.GroupMember -> JsonObject(mapOf("kind" to JsonPrimitive(if (op.add) "add_group_member" else "remove_group_member"), "group_id" to JsonPrimitive(coreUuid(op.groupId)), "npub" to JsonPrimitive(coreNpub(op.npub))))
        } }
        val body = jsonBody(JsonObject(mapOf("expected_revision" to JsonPrimitive(expectedRevision), "client_mutation_id" to JsonPrimitive(mutationId), "ops" to JsonArray(ops)))).toString(Charsets.UTF_8)
        if (body.toByteArray(Charsets.UTF_8).size > 65_536) coreFailure("authority_operation_limit")
        return CoreAuthorityChangeIntent(boundary, serviceNpub, workspaceId, expectedRevision, mutationId, ops.size, body, Sha256Hex.of(body))
    }
    suspend fun changeAuthority(intent: CoreAuthorityChangeIntent): CoreAuthorityChanged {
        if (intent.boundary != boundary || intent.serviceNpub != serviceNpub) coreFailure("authority_intent_mismatch")
        coreUuid(intent.workspaceId); coreRevision(intent.expectedRevision); coreUuid(intent.mutationId)
        if (Sha256Hex.of(intent.body) != intent.bodySha256) coreFailure("authority_intent_mismatch")
        val parsed = coreObject(intent.body.toByteArray(Charsets.UTF_8))
        if (parsed.coreText("expected_revision") != intent.expectedRevision || parsed.coreText("client_mutation_id") != intent.mutationId || parsed.coreObjects("ops", 100).size != intent.operationCount || intent.operationCount !in 1..100) coreFailure("authority_intent_mismatch")
        val result = send("POST", "/api/v5/workspaces/${intent.workspaceId}/authority-change", intent.body)
        if (result.coreText("workspace_id") != intent.workspaceId || result.coreText("client_mutation_id") != intent.mutationId || result.coreNumber("applied_operations") != intent.operationCount.toLong()) coreFailure("authority_receipt_mismatch")
        val revision = coreRevision(result.coreText("revision") ?: coreFailure("malformed_authority"))
        if (revision.toLong() < intent.expectedRevision.toLong()) coreFailure("authority_receipt_mismatch")
        return CoreAuthorityChanged(intent.workspaceId, revision, intent.mutationId, intent.operationCount, result.coreFlag("replayed") ?: coreFailure("malformed_authority"))
    }
    companion object {
        fun namespaceIdentity(serviceNpub: String, ownerNpub: String, workspaceId: String): String {
            coreNpub(serviceNpub); coreNpub(ownerNpub); coreUuid(workspaceId)
            val bytes = JsonArray(listOf("nstack-workspace-v1", serviceNpub, ownerNpub, workspaceId).map(::JsonPrimitive)).toString()
            return NostrKeys.npub(Sha256Hex.of(bytes)) ?: coreFailure("invalid_core_identity")
        }
        private fun createBody(id: String, name: String, description: String) = jsonBody(JsonObject(mapOf("workspace_id" to JsonPrimitive(id), "name" to JsonPrimitive(name), "description" to JsonPrimitive(description)))).toString(Charsets.UTF_8)
    }
}
