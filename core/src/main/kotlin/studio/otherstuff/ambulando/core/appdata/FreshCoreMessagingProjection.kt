package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

/** One authorized journal snapshot, metadata only. No per-message queries or bytes during catch-up. */
class FreshCoreMessagingProjection(
    val boundary: WorkspaceBoundary,
    private val authority: CoreAuthoritySnapshot,
    private val graph: JsonObject,
) {
    init {
        require(authority.workspaceId == boundary.workspaceId && graph.string("workspace_id") == boundary.workspaceId && graph.string("app_npub") == boundary.appNpub)
    }
    fun supports(table: String) = table in setOf("messages","threads","channels","reactions")
    fun project(table: String,row: JsonObject): JsonObject {
        require(supports(table))
        if(row.string("workspace_id") != boundary.workspaceId) throw TowerError.Malformed("fresh messaging journal boundary")
        FreshCoreMessagingProtocol.uuid(row.string("id") ?: throw TowerError.Malformed("fresh messaging journal id"))
        val container = FreshCoreMessagingProtocol.uuid(row.string("container_id") ?: throw TowerError.Malformed("fresh messaging journal container"))
        val resource = graph.objects("resources")?.singleOrNull { it.string("id") == container } ?: throw TowerError.Malformed("fresh messaging journal resource")
        val metadata = row.string("metadata_json")?.let { parseJsonObject(it.toByteArray(),"fresh messaging journal metadata") } ?: JsonObject(emptyMap())
        val author = authority.members.singleOrNull { it.actorId == row.string("created_by_actor_id") }?.npub
        val data = mutableMapOf<String,JsonElement>("channel_id" to JsonPrimitive(container),"scope_id" to (resource["parent_resource_id"]?.takeIf { it != JsonNull } ?: if(table == "channels" && row.string("kind") == "dm") JsonPrimitive(FreshCoreCanonicalIds.directMessageScope(boundary.workspaceId,boundary.appNpub,boundary.signerNpub)) else JsonNull),
            "sender_npub" to (author?.let(::JsonPrimitive) ?: JsonNull),"created_by_actor_npub" to (author?.let(::JsonPrimitive) ?: JsonNull),"metadata" to metadata,"can_write" to (resource.obj("effective_permissions")?.get("write") ?: JsonPrimitive(false)),"can_manage" to (resource.obj("effective_permissions")?.get("manage") ?: JsonPrimitive(false)),
            "record_state" to JsonPrimitive(if(row.string("deleted_at") != null) "deleted" else if(row.string("archived_at") != null) "archived" else "active"))
        if(table == "messages") data["mentions"] = metadata["mentions"] ?: JsonArray(emptyList())
        if(table == "threads") metadata["branch_point_message_id"]?.let { data["branch_point_message_id"] = it }
        if(table == "channels" && row.string("kind") == "dm") metadata["participant_npubs"]?.let { data["participant_npubs"] = it }
        if(table == "reactions") {data["emoji"] = row["reaction"] ?: JsonNull;data["reactor_npub"] = author?.let(::JsonPrimitive) ?: JsonNull}
        return JsonObject(row + data)
    }
}
