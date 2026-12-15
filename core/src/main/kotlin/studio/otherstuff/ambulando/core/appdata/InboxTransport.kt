package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.transport.*

/** Used only by the existing workspace read/write owner. No timers or secondary journal. */
class InboxTransport(private val client: TowerClient, val workspace: String, val app: String, private val installation: InboxInstallation = InboxInstallation()) {
    var profile: String = InboxProtocol.PROFILE; private set
    var capabilities: JsonObject? = null; private set
    private val base = "/api/v5/workspaces/${AppDataKeys.requireUuid(workspace, "workspace")}/apps/$app"
    init { require(AppDataKeys.isAppNpub(app)) }
    suspend fun exchange(method: String, path: String, body: String? = null, profile: String = this.profile): Exchange =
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
    suspend fun verify(exactProfile: String? = null) {
        try {
            capabilities = null
            val discovered = run {
                val discovery = InboxProfiles.discover(requireSuccess(client.exchange("GET", "$base/capabilities", null, null)), installation.pairs)
                (discovery as? InboxProfiles.Discovery.Verify)?.pair ?: throw AppDataError.Unresolved
            }
            val proposed = exactProfile ?: discovered.read.version
            val c = requireSuccess(exchange("GET", "$base/capabilities", profile = proposed))
            InboxProtocol.verify(c, installation.pairs)
            val verified = InboxProfiles.verify(c, installation.pairs)
            if (verified.read.version != proposed || verified.storage != discovered.storage || (exactProfile == null && verified != discovered)) throw AppDataError.Unresolved
            profile = proposed
            capabilities = c
        } catch (_: AppDataFormatError) { throw AppDataError.Unresolved }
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
        for (table in InboxProtocol.tables) {
            val partition = query(table, JsonArray(emptyList()))
            if (partition.any { InboxCommands.table(it.string("resource_type") ?: "") != table }) throw AppDataError.Malformed("inbox partition")
            rows.addAll(partition)
        }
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
