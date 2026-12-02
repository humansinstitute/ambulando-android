package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.support.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.*

class SourceSnapshotApiTest {
    private val parent = "00000000-0000-4000-8000-000000000001"
    private val identity = InboxProfiles.Identity("3", "835d0fa72e64f168213251594d6dfe12c0a6b0e94b7f4a9290cda34617adadbc")
    private val selection = SourceSnapshots.Selection("file_revisions", "3", identity.checksum, "ambulando-file-revisions", 1, "04e5accc75afd9e7fcf88a8277ef3a3f97e0a2f5f0fc482d8f4e857c2d663b19")
    private fun caps() = buildJsonObject {
        put("contract", "app-data-v5"); put("app_slug", "ambulando"); put("ready", true)
        put("manifest_version", "3"); put("manifest_sha256", identity.checksum)
        put("storage_manifest_version", "3"); put("storage_manifest_sha256", identity.checksum)
        put("read_profile", buildJsonObject { put("version", "3"); put("verified", true) })
    }
    @Test fun draftIsHeldBeforeAnyNetworkRequestByDefault() = runBlocking {
        val transport = StubTransport { error("No request may be sent") }
        val api = SourceSnapshotApi(TowerClient(TowerOrigin(Fixtures.ORIGIN), transport, makeIdentity()), SourceSnapshots.Context(Fixtures.WORKSPACE_ID, Fixtures.APP_NPUB))
        try { api.capture(caps(), selection, parent, current = { true }); fail("draft is not approval") }
        catch (e: AppDataFormatError) { assertEquals("source_selection_held", e.code) }
        assertTrue(transport.recorded.isEmpty())
    }
    @Test fun injectedFixtureUsesExistingSignedTransportAndExactProfile() = runBlocking {
        val transport = StubTransport { request ->
            assertEquals("POST", request.method)
            assertEquals("3", request.header(AppDataApi.PROFILE_HEADER))
            assertNotNull(request.header("Authorization"))
            200 to mapOf("head" to "nonce", "rows" to listOf(mapOf("source_role" to "parent", "source_id" to parent, "parent_id" to parent, "revision" to "9007199254740993", "deleted" to false)),
                "after" to null, "complete" to true, "completeness" to "complete_retained", "recovery" to "full_recapture")
        }
        val boundary = WorkspaceBoundary(Fixtures.ORIGIN, TestKeys.NPUB, Fixtures.APP_NPUB, Fixtures.WORKSPACE_ID)
        val api = SourceSnapshotApi(TowerClient(TowerOrigin(Fixtures.ORIGIN), BoundaryGuardTransport(transport, boundary), makeIdentity()), SourceSnapshots.Context(Fixtures.WORKSPACE_ID, Fixtures.APP_NPUB))
        val result = api.capture(caps(), selection, parent, current = { true }, approved = listOf(selection), supportedPairs = listOf(InboxProfiles.Pair(identity, identity)))
        assertEquals("9007199254740993", result.activityVersion)
        assertEquals(1, transport.recorded.size)
        assertTrue(transport.recorded.single().url.endsWith("/sources/file_revisions/snapshot"))
    }
    @Test fun sourceRouteStaysInsideWorkspaceBoundary() = runBlocking {
        val transport = StubTransport { error("Foreign workspace cannot reach transport") }
        val boundary = WorkspaceBoundary(Fixtures.ORIGIN, TestKeys.NPUB, Fixtures.APP_NPUB, Fixtures.WORKSPACE_ID)
        val other = "00000000-0000-4000-8000-000000000099"
        val api = SourceSnapshotApi(TowerClient(TowerOrigin(Fixtures.ORIGIN), BoundaryGuardTransport(transport, boundary), makeIdentity()), SourceSnapshots.Context(other, Fixtures.APP_NPUB))
        try { api.capture(caps(), selection, parent, current = { true }, approved = listOf(selection), supportedPairs = listOf(InboxProfiles.Pair(identity, identity))); fail("foreign workspace") }
        catch (_: BoundaryViolation) { }
        assertTrue(transport.recorded.isEmpty())
    }
}
