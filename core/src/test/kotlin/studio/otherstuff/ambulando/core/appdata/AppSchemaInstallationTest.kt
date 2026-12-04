package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.nostr.SignatureVerifier
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.support.decodeAuthorization
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.HttpResponse
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerError
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.transport.jsonObjectOf
import studio.otherstuff.ambulando.core.transport.parseJsonObjectOrNull
import studio.otherstuff.ambulando.core.transport.string
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import java.io.IOException

/** Synthetic transport + durable-store seams; no real identity, backend, app migration or UI is exercised. */
class AppSchemaInstallationTest {
    private val boundary = WorkspaceBoundary("https://nstack.example", TestKeys.NPUB, TestKeys.syntheticNpub(0x22), "00000000-0000-4000-8000-0000000000a1")
    private val secret = TestKeys.SECRET_HEX.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val signer = EventSigner { NostrKeys.sign(it, secret) }
    private fun manifest(version: Int) = """{"version":$version,"app_slug":"notes","verbs":{},"tables":{"records":{"profile":"MR","columns":{"id":{"type":"text","max_len":128}},"indexes":[],"policy":{"mode":"owner_only"}}}}"""
    private suspend fun code(expected: String, action: suspend () -> Unit) {
        try { action(); fail("expected $expected") } catch (error: AppSchemaInstallationError) { assertEquals(expected, error.code) }
    }
    private class MemoryStore : AppSchemaInstallationStore {
        val records = mutableMapOf<WorkspaceBoundary, String>()
        var failWrites = false
        var writes = 0
        override suspend fun load(boundary: WorkspaceBoundary) = records[boundary]
        override suspend fun compareAndSet(boundary: WorkspaceBoundary, expected: String?, replacement: String?): Boolean {
            if (failWrites) throw IOException("fixture disk failure")
            if (records[boundary] != expected) return false
            writes++
            if (replacement == null) records.remove(boundary) else records[boundary] = replacement
            return true
        }
    }
    private inner class Server : HttpTransport {
        val requests = mutableListOf<HttpRequest>()
        var installedVersion = 0L
        var installedHash: String? = null
        var receiptBody: String? = null
        var commits = 0
        var loseReply = false
        var wrongPreviewBoundary = false
        var wrongPreviewManifest = false
        var malformedAcknowledgement = false
        var refuse: Int? = null
        var onRequest: (() -> Unit)? = null
        override suspend fun send(request: HttpRequest): HttpResponse {
            requests += request
            val event = decodeAuthorization(request)
            assertTrue(SignatureVerifier.verify(event)); assertEquals(TestKeys.PUBKEY_HEX, event.pubkey)
            assertTrue(event.tags.contains(listOf("u", request.url))); assertTrue(event.tags.contains(listOf("method", request.method)))
            if (request.body != null) assertTrue(event.tags.contains(listOf("payload", Sha256Hex.of(request.body))))
            assertTrue(request.url.startsWith(boundary.origin + "/api/v5/workspaces/${boundary.workspaceId}/apps/${boundary.appNpub}/installation"))
            onRequest?.invoke()
            fun reply(status: Int, value: JsonObject) = HttpResponse(status, value.toString().toByteArray())
            refuse?.let { return reply(it, jsonObjectOf("code" to if (it == 503) "app_data_not_configured" else "unavailable")) }
            if (request.method == "GET") return reply(200, jsonObjectOf("workspace_id" to boundary.workspaceId, "app_npub" to boundary.appNpub, "installed" to (installedVersion > 0), "manifest_version" to installedVersion, "manifest_sha256" to installedHash))
            val raw = request.body!!.toString(Charsets.UTF_8)
            val body = parseJsonObjectOrNull(request.body)!!
            val m = body["manifest"] as JsonObject
            val version = (m["version"] as JsonPrimitive).content.toLong()
            val hash = AppSchemaManifestDigest.of(m.toString())
            if (request.url.endsWith("/preview")) return reply(200, jsonObjectOf(
                "workspace_id" to boundary.workspaceId, "app_npub" to if (wrongPreviewBoundary) TestKeys.NPUB else boundary.appNpub,
                "manifest" to if (wrongPreviewManifest) jsonObjectOf("version" to 999) else m, "manifest_sha256" to hash,
                "expected_version" to installedVersion, "expected_sha256" to installedHash,
                "changes" to listOf(mapOf("table" to "records", "created" to (installedVersion == 0L))), "added_verbs" to emptyMap<String, String>(),
            ))
            assertEquals(hash, body.string("manifest_sha256"))
            if (version == installedVersion && hash == installedHash && raw == receiptBody) return reply(200, jsonObjectOf("approved" to true, "manifest_version" to version, "checksum" to hash, "replayed" to true))
            if ((body["expected_version"] as JsonPrimitive).content.toLong() != installedVersion || body.string("expected_sha256") != installedHash || version != installedVersion + 1) return reply(409, jsonObjectOf("code" to "installation_conflict"))
            commits++; installedVersion = version; installedHash = hash; receiptBody = raw
            if (loseReply) { loseReply = false; throw IOException("fixture lost reply after commit") }
            return reply(200, if (malformedAcknowledgement) jsonObjectOf("approved" to true) else jsonObjectOf("approved" to true, "manifest_version" to version, "checksum" to hash, "replayed" to false))
        }
    }
    private fun api(server: Server, current: suspend () -> WorkspaceBoundary? = { boundary }, selectedSigner: EventSigner = signer) =
        AppSchemaInstallationApi(TowerClient(TowerOrigin(boundary.origin), server, selectedSigner), boundary, current)

    @Test fun previewIsReadOnlyAndCancellationNeverApproves() = runBlocking {
        val server = Server(); val store = MemoryStore(); val controller = AppSchemaInstallationController(api(server), store)
        assertNull(controller.restore()); assertEquals(0, server.requests.size)
        val m = manifest(1); val review = controller.prepare(m, AppSchemaManifestDigest.of(m))
        assertEquals(boundary, review.boundary); assertEquals(0L, review.expectedVersion); assertEquals(0, server.commits)
        assertEquals(AppSchemaInstallationPhase.REVIEW, AppSchemaInstallationController(api(server), store).restore()!!.phase)
        assertEquals(1, server.requests.size)
        controller.cancel(); assertNull(controller.restore()); assertTrue(store.records.isEmpty()); assertEquals(0, server.commits)
    }
    @Test fun exactApprovalSurvivesLostReplyAndRestartWithoutAutoSigning() = runBlocking {
        val server = Server(); val store = MemoryStore(); val controller = AppSchemaInstallationController(api(server), store)
        val m = manifest(1); val review = controller.prepare(m, AppSchemaManifestDigest.of(m))
        server.loseReply = true
        try { controller.approve(review.approvalSha256); fail() } catch (_: IOException) { }
        assertEquals(1, server.commits); assertEquals(AppSchemaInstallationPhase.SUBMITTED, controller.restore()!!.phase)
        code("approval_pending") { controller.cancel() }
        val restored = AppSchemaInstallationController(api(server), store); val before = server.requests.size
        assertEquals(review.approvalBody, restored.restore()!!.review.approvalBody); assertEquals(before, server.requests.size)
        assertTrue(restored.retry(review.approvalSha256).replayed); assertEquals(1, server.commits)
        val bodies = server.requests.filter { it.method == "POST" && !it.url.endsWith("/preview") }.map { it.body!!.toString(Charsets.UTF_8) }
        assertEquals(listOf(review.approvalBody, review.approvalBody), bodies)
        assertEquals(AppSchemaInstallationPhase.INSTALLED, restored.restore()!!.phase)
    }
    @Test fun changedReviewTokenCannotApproveDifferentVisibleChange() = runBlocking {
        val server = Server(); val store = MemoryStore(); val controller = AppSchemaInstallationController(api(server), store)
        val m = manifest(1); val first = controller.prepare(m, AppSchemaManifestDigest.of(m))
        val changed = m.replace("128", "256"); controller.prepare(changed, AppSchemaManifestDigest.of(changed))
        code("review_changed") { controller.approve(first.approvalSha256) }; assertEquals(0, server.commits)
    }
    @Test fun staleApprovalIsHeldAndOnlyNewExplicitReviewCanReplaceIt() = runBlocking {
        val server = Server(); val store = MemoryStore(); val controller = AppSchemaInstallationController(api(server), store)
        val m = manifest(1); val review = controller.prepare(m, AppSchemaManifestDigest.of(m))
        server.installedVersion = 1; server.installedHash = "a".repeat(64)
        code("installation_conflict") { controller.approve(review.approvalSha256) }
        assertEquals(AppSchemaInstallationPhase.HELD, controller.restore()!!.phase)
        code("no_pending_approval") { controller.retry(review.approvalSha256) }
        code("approval_requires_new_review") { controller.prepare(manifest(2), AppSchemaManifestDigest.of(manifest(2))) }
        controller.cancel(); val update = controller.prepare(manifest(2), AppSchemaManifestDigest.of(manifest(2)))
        assertEquals("a".repeat(64), update.expectedSha256); assertEquals(0, server.commits)
        assertFalse(controller.approve(update.approvalSha256).replayed); assertEquals(2L, controller.reconcile().version)
    }
    @Test fun identityAndBoundarySwapsAreRefusedBeforeDispatchOrAdoption() = runBlocking {
        val server = Server(); val store = MemoryStore(); var current = boundary
        val client = api(server, { current }); val controller = AppSchemaInstallationController(client, store)
        val m = manifest(1); val review = controller.prepare(m, AppSchemaManifestDigest.of(m))
        current = boundary.copy(workspaceId = "00000000-0000-4000-8000-0000000000a2")
        code("boundary_changed") { controller.approve(review.approvalSha256) }; assertEquals(1, server.requests.size)
        current = boundary
        val swappingSigner = EventSigner { template -> signer.sign(template).also { current = boundary.copy(signerNpub = TestKeys.syntheticNpub(0x33)) } }
        val swapped = AppSchemaInstallationController(api(server, { current }, swappingSigner), store)
        code("boundary_changed") { swapped.approve(review.approvalSha256) }; assertEquals(1, server.requests.size)
        current = boundary
        server.onRequest = { current = boundary.copy(origin = "https://other.example") }
        code("boundary_changed") { client.status() }
    }
    @Test fun signerReturningAnotherIdentityNeverReachesTransport() = runBlocking {
        val server = Server()
        val wrongSigner = EventSigner { NostrKeys.sign(it, ByteArray(32) { 0x33 }) }
        code("identity_changed") { api(server, selectedSigner = wrongSigner).status() }; assertTrue(server.requests.isEmpty())
    }
    @Test fun diskFailureBeforeSubmitSignsNothingAndAfterCommitReplaysSafely() = runBlocking {
        val server = Server(); val store = MemoryStore(); val controller = AppSchemaInstallationController(api(server), store)
        val m = manifest(1); val review = controller.prepare(m, AppSchemaManifestDigest.of(m)); store.failWrites = true
        try { controller.approve(review.approvalSha256); fail() } catch (_: IOException) { }
        assertEquals(1, server.requests.size); assertEquals(0, server.commits)
        store.failWrites = false
        server.onRequest = { store.failWrites = true }
        try { controller.approve(review.approvalSha256); fail() } catch (_: IOException) { }
        assertEquals(1, server.commits); store.failWrites = false; server.onRequest = null
        val restarted = AppSchemaInstallationController(api(server), store)
        assertEquals(AppSchemaInstallationPhase.SUBMITTED, restarted.restore()!!.phase)
        assertTrue(restarted.retry(review.approvalSha256).replayed); assertEquals(1, server.commits)
    }
    @Test fun corruptForeignAndConcurrentStateCannotBeOverwritten() = runBlocking {
        val server = Server(); val store = MemoryStore(); store.records[boundary] = "damaged"
        code("invalid_installation_state") { AppSchemaInstallationController(api(server), store).restore() }; assertEquals("damaged", store.records[boundary])
        store.records.clear()
        val first = AppSchemaInstallationController(api(server), store); val other = AppSchemaInstallationController(api(server), store)
        other.restore(); val m = manifest(1); first.prepare(m, AppSchemaManifestDigest.of(m))
        code("installation_state_conflict") { other.prepare(m, AppSchemaManifestDigest.of(m)) }; assertEquals(0, server.commits)
        assertEquals(first.restore(), other.reload())
        val saved = store.records.getValue(boundary)
        store.records[boundary] = saved.replace(boundary.origin, "https://foreign.example")
        code("stored_boundary_mismatch") { AppSchemaInstallationController(api(server), store).restore() }
        assertEquals(0, server.commits)
    }
    @Test fun wrongPreviewUnconfirmedSuccessAndUnavailableBackendNeverBecomeSilentApproval() = runBlocking {
        val server = Server(); val store = MemoryStore(); val client = api(server); val controller = AppSchemaInstallationController(client, store)
        val m = manifest(1)
        server.wrongPreviewBoundary = true; code("response_boundary_mismatch") { controller.prepare(m, AppSchemaManifestDigest.of(m)) }; assertTrue(store.records.isEmpty())
        server.wrongPreviewBoundary = false; server.wrongPreviewManifest = true; code("preview_mismatch") { controller.prepare(m, AppSchemaManifestDigest.of(m)) }
        server.wrongPreviewManifest = false; server.refuse = 503; code("app_data_not_configured") { client.status() }
        server.refuse = null; val review = controller.prepare(m, AppSchemaManifestDigest.of(m)); server.malformedAcknowledgement = true
        code("approval_not_confirmed") { controller.approve(review.approvalSha256) }
        assertEquals(AppSchemaInstallationPhase.SUBMITTED, controller.restore()!!.phase)
        assertEquals(1L, controller.reconcile().version); assertEquals(AppSchemaInstallationPhase.INSTALLED, controller.restore()!!.phase)
    }
    @Test fun exactInstallationPathsAreAllowedButRawSchemaSqlAndTraversalStayRefused() {
        val origin = TowerOrigin(boundary.origin); val base = "/api/v5/workspaces/${boundary.workspaceId}/apps/${boundary.appNpub}/"
        assertEquals(boundary.origin + base + "installation", origin.url(base + "installation")); assertEquals(boundary.origin + base + "installation/preview", origin.url(base + "installation/preview"))
        for (path in listOf("manifest", "manifest/approve", "registration", "installation/sql", "installation/../manifest")) {
            try { origin.url(base + path); fail(path) } catch (error: TowerError) { assertEquals(TowerError.UnsafePath, error) }
        }
    }
    @Test fun canonicalDigestNormalisesSafeIntegersAndRejectsUnsupportedNumbers() = runBlocking {
        assertEquals("{\"2\":1,\"10\":2,\"a\":{\"n\":100},\"z\":0}", AppSchemaManifestDigest.canonical("""{"z":-0,"a":{"n":1e2},"10":2.0,"2":1}"""))
        assertEquals("da4884b4f7dcd09b1b4a1cd243ab44d7a219cf711e3da88c86e1094d64df5424", AppSchemaManifestDigest.of("""{"z":-0,"a":{"n":1e2},"10":2.0,"2":1}"""))
        code("invalid_manifest_json") { AppSchemaManifestDigest.of("{\"deep\":" + "[".repeat(100) + "0" + "]".repeat(100) + "}") }
        code("unsupported_manifest_number") { AppSchemaManifestDigest.of("""{"huge":1e2147483647}""") }
        assertEquals("{\"fraction\":0.125}", AppSchemaManifestDigest.canonical("""{"fraction":0.125}"""))
        code("unsupported_manifest_number") { AppSchemaManifestDigest.of("""{"unsafe":9007199254740993}""") }
        code("manifest_digest_mismatch") { api(Server()).preview(manifest(1), "0".repeat(64)) }
    }
    @Test fun boundedDecimalCanonicalisationMatchesEcmaScriptVectors() = runBlocking {
        val value = """{"viewport":0.2,"lower":0.000001,"small":0.0000012,"negative":-0.25,"trailing":0.2000,"exponent":2e-1,"negative_zero":-0.000}"""
        assertEquals("{\"exponent\":0.2,\"lower\":0.000001,\"negative\":-0.25,\"negative_zero\":0,\"small\":0.0000012,\"trailing\":0.2,\"viewport\":0.2}", AppSchemaManifestDigest.canonical(value))
        assertEquals("d2d044974e0c54d5bcbd7c5e2ad255b1c342db90c822e12c9fd3e8ab5ed3dd39", AppSchemaManifestDigest.of(value))
        for (number in listOf("999999.5", "1e-7", "0.1234567890123456", "1.000001", "-0.0000001")) {
            code("unsupported_manifest_number") { AppSchemaManifestDigest.of("{\"number\":" + number + "}") }
        }
        assertEquals("{\"number\":0.5}", AppSchemaManifestDigest.canonical("{\"number\":5e-1}"))
    }

}
