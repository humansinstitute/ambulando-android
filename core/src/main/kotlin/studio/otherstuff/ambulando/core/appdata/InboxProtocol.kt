package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.*

/** Pure protocol envelope. Persist [Attempt] in the existing actor queue before sending. */
object InboxProtocol {
    const val PROFILE = "2"
    const val DIGEST = "a1372dc90a9ed00d504ca2f10c523891851beab08f3e412bf9bdfad08464c2bf"
    val tables = listOf("resource_view_states", "file_resource_view_states")
    data class Request(val method: String, val path: String, val body: String?, val profile: String = PROFILE)
    data class Attempt(val command: JsonObject, val plan: JsonObject, val request: Request?)
    private fun fail(code: String): Nothing = throw AppDataFormatError(code)
    fun verify(capabilities: JsonObject) {
        fun JsonObject.text(k: String) = (get(k) as? JsonPrimitive)?.content
        val c = capabilities
        if (c.text("contract") != "app-data-v5" || c.text("app_slug") != "ambulando" || c["ready"] != JsonPrimitive(true) ||
            c.text("manifest_version") != PROFILE || c.text("manifest_sha256") != DIGEST ||
            c.text("storage_manifest_version") != PROFILE || c.text("storage_manifest_sha256") != DIGEST ||
            (c["read_profile"] as? JsonObject)?.text("version") != PROFILE || (c["read_profile"] as? JsonObject)?.get("verified") != JsonPrimitive(true)) fail("inbox_profile_mismatch")
        for (table in tables) {
            val t = (c["tables"] as? JsonArray)?.mapNotNull { it as? JsonObject }?.find { it.text("name") == table }
            val binding = t?.get("binding") as? JsonObject
            if (t?.text("key_scope") != "actor" || t.text("policy_mode") != "owner_only" || binding?.text("state") != "active" || binding["verified"] != JsonPrimitive(true)) fail("inbox_binding_unavailable")
        }
    }
    fun prepare(workspace: String, appNpub: String, command: JsonObject, existing: JsonObject?): Attempt {
        AppDataKeys.requireUuid(workspace, "workspace")
        if (!AppDataKeys.isAppNpub(appNpub)) fail("bad_context")
        val plan = InboxCommands.plan(JsonObject(command + ("existing" to (existing ?: JsonNull))))
        val op = plan["op"]!!.jsonPrimitive.content
        if (op in setOf("noop", "conflict")) return Attempt(command, plan, null)
        val id = plan["mutationId"]?.jsonPrimitive?.content ?: fail("bad_mutation_id")
        if (!AppDataKeys.SAFE_ID.matches(id)) fail("bad_mutation_id")
        val body = buildJsonObject {
            put("client_mutation_id", id); put("expected_row_version", plan["expectedRowVersion"]!!); put("data", plan["data"]!!)
        }.toString()
        val path = "/api/v5/workspaces/$workspace/apps/$appNpub/tables/${plan["table"]!!.jsonPrimitive.content}/rows/${plan["key"]!!.jsonPrimitive.content}"
        return Attempt(command, plan, Request(if (op == "insert") "POST" else "PATCH", path, body))
    }
    fun rebase(workspace: String, appNpub: String, previous: Attempt, canonical: JsonObject?, newId: String): Attempt {
        if (newId.isEmpty() || newId == previous.command["mutationId"]?.jsonPrimitive?.content) fail("rebase_requires_new_mutation_id")
        return prepare(workspace, appNpub, JsonObject(previous.command + ("mutationId" to JsonPrimitive(newId))), canonical)
    }
}
