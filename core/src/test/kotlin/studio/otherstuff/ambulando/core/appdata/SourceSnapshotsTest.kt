package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Protocol fixtures only. No provider selection/manifest is approved by these tests. */
class SourceSnapshotsTest {
    private val id = "00000000-0000-4000-8000-000000000001"
    private val ctx = SourceSnapshots.Context("00000000-0000-4000-8000-000000000002", "npub1" + "q".repeat(58))
    private val selection = SourceSnapshots.Selection("fixture_revisions", "3", "a".repeat(64), "fixture-provider", 1, "b".repeat(64))
    private fun row(role: String, revision: String, deleted: Boolean = false, source: String = id) = buildJsonObject {
        put("source_role", role); put("source_id", source); put("parent_id", id); put("revision", revision); put("deleted", deleted)
    }
    private fun page(rows: List<JsonObject>, head: String = "immutable-head", after: String? = null) = buildJsonObject {
        put("head", head); put("rows", JsonArray(rows)); put("after", after?.let(::JsonPrimitive) ?: JsonNull)
        put("complete", after == null); put("completeness", "complete_retained"); put("recovery", "full_recapture")
    }
    private fun failure(code: String, action: suspend () -> Unit) = runBlocking {
        try { action(); fail("expected $code") } catch (e: AppDataFormatError) { assertEquals(code, e.code) }
    }
    @Test fun tombstonesAndRoleCollisionsSumExactlyAcrossAllPages() = runBlocking {
        var calls = 0
        val result = SourceSnapshots.capture(ctx, selection, id, send = { request ->
            assertEquals("3", request.profile)
            assertTrue(request.path.endsWith("/sources/fixture_revisions/snapshot"))
            calls++
            SourceSnapshots.Response(200, if (calls == 1) page(listOf(row("parent", "9007199254740993")), after = "opaque-next") else page(listOf(row("child", "4", deleted = true))))
        })
        assertEquals(2, calls); assertEquals("9007199254740997", result.activityVersion)
        assertEquals(2, result.rows.size); assertFalse(result.deleted)
    }
    @Test fun emptyProductionAllowlistHoldsEvenMatchingDraftCapabilities() {
        val caps = buildJsonObject {
            put("contract", "app-data-v5"); put("ready", true); put("manifest_version", "3"); put("manifest_sha256", selection.profileChecksum)
            put("storage_manifest_version", "3"); put("storage_manifest_sha256", selection.profileChecksum)
            put("read_profile", buildJsonObject { put("version", "3"); put("verified", true) })
        }
        failure("source_selection_held") { SourceSnapshots.verifySelection(caps, selection) }
        assertEquals(selection, SourceSnapshots.verifySelection(caps, selection, listOf(selection)))
    }
    @Test fun changedHeadNeverReturnsAPartialCapture() = failure("source_head_changed") {
        var calls = 0
        SourceSnapshots.capture(ctx, selection, id, send = {
            SourceSnapshots.Response(200, if (++calls == 1) page(listOf(row("parent", "2")), after = "next") else page(listOf(row("child", "3")), head = "other"))
        })
    }
    @Test fun duplicateCompoundIdentityIsRejected() = failure("duplicate_source_row") {
        SourceSnapshots.capture(ctx, selection, id, send = { SourceSnapshots.Response(200, page(listOf(row("parent", "2"), row("parent", "2")))) })
    }
    @Test fun exactSumOverflowIsRejected() = failure("source_revision_overflow") {
        SourceSnapshots.capture(ctx, selection, id, send = { SourceSnapshots.Response(200, page(listOf(row("parent", Long.MAX_VALUE.toString()), row("child", "1")))) })
    }
    @Test fun lostContextAfterNetworkResponseCannotPublish() = failure("source_context_changed") {
        var current = true
        SourceSnapshots.capture(ctx, selection, id, current = { current }, send = { current = false; SourceSnapshots.Response(200, page(listOf(row("parent", "2")))) })
    }
    @Test fun retentionGapIsHeldWithoutAResult() = failure("retention_incomplete") {
        SourceSnapshots.capture(ctx, selection, id, send = { SourceSnapshots.Response(409, buildJsonObject { put("code", "retention_incomplete") }) })
    }
    @Test fun missingParentIsRejected() = failure("source_parent_missing") {
        SourceSnapshots.capture(ctx, selection, id, send = { SourceSnapshots.Response(200, page(listOf(row("child", "2")))) })
    }
    @Test fun repeatedCursorIsRejected() = failure("source_cursor_stalled") {
        var calls = 0
        SourceSnapshots.capture(ctx, selection, id, send = {
            SourceSnapshots.Response(200, if (++calls == 1) page(listOf(row("parent", "2")), after = "repeat") else page(emptyList(), after = "repeat"))
        })
    }
    @Test fun numericRevisionCannotBeRoundedIntoTheToken() = failure("source_revision_bounds") {
        val invalid = JsonObject(row("parent", "2") + ("revision" to JsonPrimitive(9007199254740993L)))
        SourceSnapshots.capture(ctx, selection, id, send = { SourceSnapshots.Response(200, page(listOf(invalid))) })
    }
    @Test fun rowBudgetIsEnforcedBeforeReturning() = failure("source_capture_limits") {
        SourceSnapshots.capture(ctx, selection, id, maxRows = 1, send = { SourceSnapshots.Response(200, page(listOf(row("parent", "2"), row("child", "3")))) })
    }
    @Test fun mismatchedParentCannotJoinTheCapture() = failure("bad_source_row") {
        val invalid = JsonObject(row("parent", "2") + ("parent_id" to JsonPrimitive(ctx.workspaceId)))
        SourceSnapshots.capture(ctx, selection, id, send = { SourceSnapshots.Response(200, page(listOf(invalid))) })
    }

}
