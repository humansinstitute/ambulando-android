package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*

/** App-owned reducer for the source-only revision snapshot protocol; production selection is deliberately held. */
object SourceSnapshots {
    data class Selection(
        val alias: String, val profileVersion: String, val profileChecksum: String,
        val providerId: String, val providerVersion: Int, val providerChecksum: String,
    )
    data class Context(val workspaceId: String, val appNpub: String)
    data class Request(val path: String, val body: String, val profile: String)
    data class Response(val status: Int, val body: JsonObject?)
    data class Capture(val head: String, val parentId: String, val rows: List<JsonObject>, val activityVersion: String, val deleted: Boolean)

    /** Draft catalogue identities are not approvals. No current/live manifest may enable this path. */
    val approvedInstallations: List<Selection> = emptyList()
    private val uuid = Regex("^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$")
    private fun fail(code: String): Nothing = throw AppDataFormatError(code)
    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.strictBoolean(key: String): Boolean? = (get(key) as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

    fun verifySelection(capabilities: JsonObject, selection: Selection, approved: List<Selection> = approvedInstallations): Selection {
        val profile = capabilities["read_profile"] as? JsonObject
        if (selection !in approved || capabilities.text("contract") != "app-data-v5" || capabilities.strictBoolean("ready") != true ||
            capabilities.text("manifest_version") != selection.profileVersion || capabilities.text("manifest_sha256") != selection.profileChecksum ||
            capabilities.text("storage_manifest_version") != selection.profileVersion || capabilities.text("storage_manifest_sha256") != selection.profileChecksum ||
            profile?.text("version") != selection.profileVersion || profile.strictBoolean("verified") != true) fail("source_selection_held")
        return selection
    }

    fun request(context: Context, selection: Selection, parentId: String, after: String? = null): Request {
        if (!uuid.matches(context.workspaceId) || !uuid.matches(parentId) || !AppDataKeys.isAppNpub(context.appNpub) ||
            !Regex("^[a-z][a-z0-9_]{0,62}$").matches(selection.alias) || !Regex("^[1-9][0-9]*$").matches(selection.profileVersion) || after?.isEmpty() == true) fail("bad_source_context")
        return Request(
            "/api/v5/workspaces/${context.workspaceId}/apps/${context.appNpub}/sources/${selection.alias}/snapshot",
            buildJsonObject { put("parent_id", parentId); put("limit", 200); after?.let { put("after", it) } }.toString(),
            selection.profileVersion,
        )
    }

    /** Existing network owner supplies transport and a context-generation fence. Never publishes a partial capture. */
    suspend fun capture(
        context: Context, selection: Selection, parentId: String,
        send: suspend (Request) -> Response, current: () -> Boolean = { true }, maxPages: Int = 100, maxRows: Int = 20_000,
    ): Capture {
        if (maxPages < 1 || maxRows < 1) fail("source_capture_limits")
        var head: String? = null
        var after: String? = null
        var parent: JsonObject? = null
        var sum = 0L
        val rows = ArrayList<JsonObject>()
        val keys = HashSet<String>()
        val cursors = HashSet<String>()
        suspend fun guard() { currentCoroutineContext().ensureActive(); if (!current()) fail("source_context_changed") }
        repeat(maxPages) {
            guard()
            val response = send(request(context, selection, parentId, after))
            guard()
            if (response.status != 200) fail(response.body?.text("code") ?: "source_capture_failed")
            val page = response.body ?: fail("bad_source_page")
            val nextHead = page.text("head")?.takeIf { it.isNotEmpty() } ?: fail("bad_source_page")
            val complete = page.strictBoolean("complete") ?: fail("bad_source_page")
            val pageRows = page["rows"] as? JsonArray ?: fail("bad_source_page")
            if (page.text("completeness") != "complete_retained" || page.text("recovery") != "full_recapture" || pageRows.size > 200 ||
                (if (complete) page["after"] != JsonNull else page.text("after").isNullOrEmpty())) fail("bad_source_page")
            if (head != null && head != nextHead) fail("source_head_changed")
            head = nextHead
            for (raw in pageRows) {
                val row = raw as? JsonObject ?: fail("bad_source_row")
                val role = row.text("source_role")
                val id = row.text("source_id")
                if (role !in setOf("parent", "child") || id == null || !uuid.matches(id) || row.text("parent_id") != parentId || row.strictBoolean("deleted") == null) fail("bad_source_row")
                if (role == "parent" && id != parentId) fail("bad_source_parent")
                if (!keys.add("$role:$id")) fail("duplicate_source_row")
                if (keys.size > maxRows) fail("source_capture_limits")
                val revision = row["revision"] as? JsonPrimitive ?: fail("source_revision_bounds")
                if (!revision.isString || !Regex("^[1-9][0-9]{0,18}$").matches(revision.content)) fail("source_revision_bounds")
                val value = revision.content.toLongOrNull() ?: fail("source_revision_bounds")
                sum = try { Math.addExact(sum, value) } catch (_: ArithmeticException) { fail("source_revision_overflow") }
                if (role == "parent") parent = row
                rows.add(row)
            }
            if (complete) {
                val found = parent ?: fail("source_parent_missing")
                guard()
                return Capture(nextHead, parentId, rows.toList(), sum.toString(), found.strictBoolean("deleted")!!)
            }
            after = page.text("after")!!
            if (!cursors.add(after)) fail("source_cursor_stalled")
        }
        fail("source_capture_limits")
    }
}
