package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

/**
 * Policy-aware sync projection for the integration owner. Owner-only rows have no structural container.
 * This does not apply rows/cursors locally: the sync owner must validate the full boundary around its SQLite write.
 * Source activity/attention must still be joined via FreshCoreTaskSurfaceTransport; a private reference grants no read.
 */
class FreshCorePersonalProjection(schemaJson: String, private val boundary: WorkspaceBoundary) {
    private val tables: JsonObject
    init {
        val bundle = parseJsonObject(schemaJson.toByteArray(),"fresh projection schema")
        require(bundle.string("contract") == "org.ambulando.schema.v1" && bundle.string("deployment_mode") == "fresh_app")
        val manifest = bundle.obj("manifest") ?: throw TowerError.Malformed("fresh projection manifest")
        require(AppSchemaManifestDigest.of(manifest.toString()) == bundle.string("manifest_sha256"))
        tables = manifest.obj("tables") ?: throw TowerError.Malformed("fresh projection tables")
    }
    fun supports(table: String): Boolean = tables.obj(table)?.obj("policy")?.string("mode") in setOf("owner_only","owner_or_grant")
    fun project(table: String, row: JsonObject, actorId: String): JsonObject {
        if(!supports(table)) throw TowerError.Http(501,"fresh_private_projection_unsupported",null)
        if(!isUUID(actorId) || actorId != actorId.lowercase() || row.string("workspace_id") != boundary.workspaceId || (tables.obj(table)?.obj("policy")?.string("mode") == "owner_only" && row.string("created_by_actor_id") != actorId)) throw TowerError.Malformed("fresh private sync boundary")
        val spec = tables.obj(table)!!
        val owner = if(spec.obj("policy")?.string("mode") == "owner_or_grant") row.string("owner_actor_id")?.takeIf { isUUID(it) && it == it.lowercase() } ?: throw TowerError.Malformed("fresh recipient owner") else actorId
        val id = row.string("id") ?: throw TowerError.Malformed("fresh private sync id")
        val column = spec.obj("columns")?.obj("id") ?: throw TowerError.Malformed("fresh private sync id declaration")
        when(column.string("type")) {
            "uuid" -> if(!isUUID(id) || id != id.lowercase()) throw TowerError.Malformed("fresh private sync UUID")
            "text" -> if(id.isEmpty() || id.length > (column["max_len"]?.jsonPrimitive?.intOrNull ?: 128) || !AppDataKeys.SAFE_ID.matches(id)) throw TowerError.Malformed("fresh private sync key")
            else -> throw TowerError.Malformed("fresh private sync key type")
        }
        AppDataRow(row) // Never round a generic decimal CAS version.
        val metadata = row.string("metadata_json")?.let { parseJsonObject(it.toByteArray(),"fresh private sync metadata") } ?: JsonObject(emptyMap())
        val pinThread = if(table == "personal_pins") mapOf("thread_id" to if(row.string("resource_type") == "thread") row.getValue("resource_id") else JsonNull) else emptyMap()
        return JsonObject(row + pinThread + mapOf("actor_id" to JsonPrimitive(owner),"metadata" to metadata))
    }
}
