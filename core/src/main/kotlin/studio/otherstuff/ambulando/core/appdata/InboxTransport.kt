package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.transport.*

/** Used only by the existing workspace read/write owner. No timers or secondary journal. */
class InboxTransport(private val client: TowerClient, val workspace: String, val app: String) {
    private val base = "/api/v5/workspaces/${AppDataKeys.requireUuid(workspace, "workspace")}/apps/$app"
    init { require(AppDataKeys.isAppNpub(app)) }
    suspend fun exchange(method: String, path: String, body: String? = null, profile: String = InboxProtocol.PROFILE): Exchange =
        client.exchange(method, path, null, body?.toByteArray(Charsets.UTF_8), extraHeaders = mapOf(AppDataApi.PROFILE_HEADER to profile))
    private fun parse(r: Exchange): JsonObject = parseJsonObjectOrNull(r.body) ?: throw AppDataError.Malformed("inbox")
    private fun requireSuccess(r: Exchange): JsonObject {
        if (r.status !in 200..299) throw AppDataError.Unresolved
        return parse(r)
    }
    /** A definite legacy storage declaration keeps the existing watermark-only feature. Errors never choose legacy. */
    suspend fun legacyProfile(): Boolean {
        val r = client.exchange("GET", "$base/capabilities", null, null)
        val c = requireSuccess(r)
        if (c.string("contract") != "app-data-v5" || c.bool("ready") != true) throw AppDataError.Unresolved
        return c.string("manifest_version") == "1" && c.string("storage_manifest_version").let { it == null || it == "1" }
    }
    suspend fun verify() {
        try { InboxProtocol.verify(requireSuccess(exchange("GET", "$base/capabilities"))) }
        catch (_: AppDataFormatError) { throw AppDataError.Unresolved }
    }
    suspend fun natural(type: String, resource: String): JsonObject? {
        val rows = query(InboxCommands.table(type), buildJsonArray {
            add(buildJsonObject { put("column", "resource_type"); put("op", "eq"); put("value", type) })
            add(buildJsonObject { put("column", "resource_id"); put("op", "eq"); put("value", resource) })
        }, limit = 2, orderColumn = "resource_id", maxPages = 1)
        if (rows.size > 1) throw AppDataError.Malformed("inbox natural key")
        return rows.singleOrNull()?.also {
            if (it.string("resource_type") != type || it.string("resource_id") != resource) throw AppDataError.Malformed("inbox natural key")
        }
    }
    suspend fun snapshot(): List<JsonObject> {
        val rows = ArrayList<JsonObject>()
        for (table in InboxProtocol.tables) rows.addAll(query(table, JsonArray(emptyList())))
        return rows // Caller commits only the complete two-partition snapshot atomically.
    }
    private suspend fun query(table: String, where: JsonArray, limit: Int = 200, orderColumn: String = "id", maxPages: Int = 1000): List<JsonObject> {
        val rows = ArrayList<JsonObject>()
        val seen = HashSet<String>()
        var after: String? = null
        repeat(maxPages) {
            val body = buildJsonObject {
                put("where", where); put("order", buildJsonArray { add(buildJsonObject { put("column", orderColumn); put("direction", "asc") }) }); put("limit", limit)
                after?.let { put("after", it) }
            }
            val page = requireSuccess(exchange("POST", "$base/tables/$table/query", body.toString()))
            if (page.bool("reset_required") == true || page["access_changed"].let { it != null && it != JsonNull && it != JsonPrimitive(false) }) throw AppDataError.Unresolved
            rows.addAll(page.objects("rows") ?: throw AppDataError.Malformed("inbox rows"))
            if (page.bool("has_more") != true) return rows
            after = page.string("after") ?: throw AppDataError.Malformed("inbox cursor")
            if (!seen.add(after)) throw AppDataError.Malformed("inbox cursor")
        }
        throw AppDataError.TooManyPages
    }
}
