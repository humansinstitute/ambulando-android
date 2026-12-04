package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.nostr.SignatureVerifier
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
import java.io.IOException
import java.net.URI

/** Synthetic exact-signer server; no app UI, backend migration, real identity or live service. */
class CoreBackendApiTest {
    private val boundary = CoreBackendBoundary("https://core.example", TestKeys.NPUB)
    private val service = TestKeys.syntheticNpub(0x22)
    private val app = TestKeys.syntheticNpub(0x33)
    private val secret = TestKeys.SECRET_HEX.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val signer = EventSigner { NostrKeys.sign(it, secret) }
    private fun id(n: Int) = "00000000-0000-4000-8000-%012d".format(n)
    private suspend fun code(expected: String, action: suspend () -> Unit) {
        try { action(); fail("Expected $expected") } catch (error: CoreBackendError) { assertEquals(expected, error.code) }
    }
    private inner class Server : HttpTransport {
        val requests = mutableListOf<HttpRequest>()
        val rows = sortedMapOf<String, JsonObject>()
        var loseCreateReply = false
        var failStatus: Int? = null
        var foreignService = false
        var foreignNamespace = false
        var foreignWorkspace = false
        var duplicatePage = false
        var badCursor = false
        var featureReady = true
        var inconsistentReady = false
        var duplicateFeature = false
        var duplicateInstallation = false
        var foreignLink = false
        var revision = "9007199254740993"
        var authorityCommitBody: String? = null
        var authorityCommits = 0
        var onResponse: (() -> Unit)? = null
        fun row(workspace: String, name: String = "Core workspace", description: String = "", owner: String = boundary.signerNpub): JsonObject = jsonObjectOf(
            "workspace_id" to workspace, "service_npub" to service, "workspace_service_npub" to CoreBackendApi.namespaceIdentity(service, owner, workspace), "workspace_owner_npub" to owner, "name" to name, "description" to description,
        )
        fun seed(n: Int) { rows[id(n)] = row(id(n), "Workspace $n") }
        override suspend fun send(request: HttpRequest): HttpResponse {
            requests += request
            fun reply(status: Int, value: JsonObject): HttpResponse { onResponse?.invoke(); return HttpResponse(status, value.toString().toByteArray()) }
            val event = decodeAuthorization(request)
            assertTrue(SignatureVerifier.verify(event)); assertEquals(TestKeys.PUBKEY_HEX, event.pubkey)
            if (!event.tags.contains(listOf("u", request.url)) || !event.tags.contains(listOf("method", request.method)) || request.body != null && !event.tags.contains(listOf("payload", Sha256Hex.of(request.body)))) return reply(401, jsonObjectOf("code" to "invalid_auth"))
            failStatus?.let { return reply(it, jsonObjectOf("code" to if (it == 503) "app_data_not_configured" else "unavailable")) }
            val uri = URI(request.url); val path = uri.path
            val body = request.body?.let(::parseJsonObjectOrNull)
            fun modified(row: JsonObject): JsonObject = JsonObject(row + listOfNotNull(
                ("service_npub" to JsonPrimitive(TestKeys.syntheticNpub(0x44))).takeIf { foreignService },
                ("workspace_service_npub" to JsonPrimitive(TestKeys.syntheticNpub(0x55))).takeIf { foreignNamespace },
                ("workspace_id" to JsonPrimitive(id(999))).takeIf { foreignWorkspace },
            ))
            if (path == "/api/v5/workspaces" && request.method == "GET") {
                val query = uri.query.split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
                val after = query["after"]; val limit = query.getValue("limit").toInt()
                var selected = rows.entries.filter { after == null || it.key > after }.take(limit).map { modified(it.value) }
                if (duplicatePage && selected.isNotEmpty()) selected = listOf(selected[0], selected[0])
                val more = selected.isNotEmpty() && rows.lastKey() > selected.last().string("workspace_id")!!
                return reply(200, jsonObjectOf("workspaces" to selected, "has_more" to more, "next_after" to if (more) if (badCursor) id(999) else selected.last().string("workspace_id") else null))
            }
            if (path == "/api/v5/workspaces" && request.method == "POST") {
                val workspace = body!!.string("workspace_id")!!; val candidate = row(workspace, body.string("name")!!, body.string("description")!!)
                val prior = rows[workspace]
                if (prior != null && prior != candidate) return reply(409, jsonObjectOf("code" to "workspace_conflict"))
                rows[workspace] = candidate
                if (loseCreateReply) { loseCreateReply = false; throw IOException("fixture lost create reply") }
                return reply(if (prior == null) 201 else 200, jsonObjectOf("workspace" to modified(candidate), "replayed" to (prior != null)))
            }
            val workspace = path.substringAfter("/api/v5/workspaces/").substringBefore('/')
            if (path.endsWith("/capabilities")) {
                val f = mapOf("id" to "app-installation.v1", "version" to 1, "ready" to featureReady)
                return reply(200, jsonObjectOf("contract" to "nstack-core-capabilities-v1", "workspace_id" to if (foreignWorkspace) id(999) else workspace, "ready" to if (inconsistentReady) !featureReady else featureReady, "features" to if (duplicateFeature) listOf(f, f) else listOf(f), "limits" to mapOf("app_tables" to 100, "resource_count" to 1000, "resource_grants" to 256, "atomic_rows" to 100, "object_bytes" to 8388608), "resource_inheritance" to false, "private_content_encryption" to false))
            }
            if (path.endsWith("/installations")) {
                val installed = mapOf("app_npub" to app, "app_slug" to "notes", "manifest_version" to 2, "manifest_sha256" to "a".repeat(64))
                return reply(200, jsonObjectOf("apps" to if (duplicateInstallation) listOf(installed, installed) else listOf(installed)))
            }
            if (path.endsWith("/authority")) return reply(200, jsonObjectOf("workspace_id" to workspace, "revision" to revision,
                "members" to listOf(mapOf("actor_id" to id(1), "npub" to TestKeys.NPUB, "kind" to "human", "role" to "owner")),
                "groups" to listOf(mapOf("id" to id(2), "name" to "Editors", "kind" to "custom")),
                "group_memberships" to listOf(mapOf("group_id" to id(2), "actor_id" to if (foreignLink) id(3) else id(1)))))
            if (path.endsWith("/authority-change")) {
                val raw = request.body!!.toString(Charsets.UTF_8)
                val replay = raw == authorityCommitBody
                if (!replay && body!!.string("expected_revision") != revision) return reply(409, jsonObjectOf("code" to "authority_conflict"))
                if (!replay) { authorityCommitBody = raw; authorityCommits++; revision = (revision.toLong() + 1).toString() }
                return reply(200, jsonObjectOf("workspace_id" to workspace, "revision" to revision, "client_mutation_id" to body!!.string("client_mutation_id"), "applied_operations" to (body["ops"] as JsonArray).size, "replayed" to replay))
            }
            return rows[workspace]?.let { reply(200, jsonObjectOf("workspace" to modified(it))) } ?: reply(404, jsonObjectOf("code" to "workspace_unavailable"))
        }
    }
    private fun api(server: Server, current: suspend () -> CoreBackendBoundary? = { boundary }, eventSigner: EventSigner = signer, transport: HttpTransport = server) = CoreBackendApi(TowerClient(TowerOrigin(boundary.origin), transport, eventSigner), boundary, service, current)

    @Test fun workspacePagesAreSignedBoundedOrderedAndNamespacePinned() = runBlocking {
        val server = Server(); (1..5).forEach(server::seed); val api = api(server)
        assertEquals((1..5).map(::id), api.listAll(pageLimit = 2).map { it.workspaceId }); assertEquals(3, server.requests.size)
        assertTrue(server.requests[1].url.contains("after=" + id(2)))
        assertEquals(id(4), api.read(id(4)).workspaceId)
        code("workspace_list_limit") { api.listAll(pageLimit = 2, maxPages = 1) }
        server.duplicatePage = true; code("workspace_page_order") { api.listPage(2) }
        server.duplicatePage = false; server.badCursor = true; code("malformed_workspace_page") { api.listPage(2) }
        val count = server.requests.size; code("invalid_workspace_limit") { api.listPage(201) }; assertEquals(count, server.requests.size)
    }
    @Test fun foreignWorkspaceServiceAndNamespaceMetadataAreRejected() = runBlocking {
        val server = Server(); server.seed(1); val api = api(server)
        server.foreignService = true; code("backend_service_mismatch") { api.read(id(1)) }
        server.foreignService = false; server.foreignNamespace = true; code("workspace_namespace_mismatch") { api.read(id(1)) }
        server.foreignNamespace = false; server.foreignWorkspace = true; code("workspace_binding_mismatch") { api.read(id(1)) }
    }
    @Test fun immutableCreateRetriesUseOneUuidAndExactSignedBytes() = runBlocking {
        val server = Server(); val api = api(server); val intent = api.createIntent("  Studio  ", "Description", id(1))
        assertEquals("Studio", intent.name); server.loseCreateReply = true
        try { api.create(intent); fail() } catch (_: IOException) { }
        assertTrue(api.create(intent).replayed); assertEquals(1, server.rows.size)
        assertArrayEquals(server.requests[0].body, server.requests[1].body)
        code("create_intent_mismatch") { api.create(intent.copy(body = intent.body.replace("Studio", "Other"))) }
        code("workspace_conflict") { api.create(api.createIntent("Changed", workspaceId = id(1))) }
        code("invalid_core_text") { api.createIntent("\uD800", workspaceId = id(2)) }
    }
    @Test fun signedPayloadTamperIsRejectedByTheServer() = runBlocking {
        val server = Server(); val tamper = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse = server.send(HttpRequest(request.method, request.url, request.headers, request.body!!.toString(Charsets.UTF_8).replace("Studio", "Tampered").toByteArray()))
        }
        val api = api(server, transport = tamper)
        code("invalid_auth") { api.create(api.createIntent("Studio", workspaceId = id(1))) }; assertTrue(server.rows.isEmpty())
    }
    @Test fun boundaryChangesDuringSigningAndReplyCannotCrossBackends() = runBlocking {
        val server = Server(); server.seed(1); var current = boundary
        val api = api(server, { current }); current = boundary.copy(origin = "https://other.example")
        code("backend_boundary_changed") { api.listPage() }; assertTrue(server.requests.isEmpty())
        current = boundary
        val swapping = EventSigner { signer.sign(it).also { current = boundary.copy(signerNpub = app) } }
        code("backend_boundary_changed") { api(server, { current }, swapping).read(id(1)) }; assertTrue(server.requests.isEmpty())
        current = boundary; server.onResponse = { current = boundary.copy(origin = "https://other.example") }
        code("backend_boundary_changed") { api.read(id(1)) }
    }
    @Test fun wrongSignerNeverReachesTransport() = runBlocking {
        val server = Server(); val wrong = EventSigner { NostrKeys.sign(it, ByteArray(32) { 0x33 }) }
        code("identity_changed") { api(server, eventSigner = wrong).listPage() }; assertTrue(server.requests.isEmpty())
    }
    @Test fun capabilitiesExposeActualReadinessAndNeverInferPrivateEncryption() = runBlocking {
        val server = Server(); val api = api(server); val ready = api.capabilities(id(1))
        ready.requireSupported(mapOf("app-installation.v1" to 1)); assertEquals(8_388_608L, ready.limits["object_bytes"])
        assertFalse(ready.privateContentEncryption); assertFalse(ready.resourceInheritance)
        code("required_core_capability_unavailable") { ready.requireSupported(mapOf("app-installation.v1" to 2)) }
        code("required_core_capability_unavailable") { ready.requireSupported(mapOf("missing.v1" to 1)) }
        code("required_core_capability_unavailable") { ready.requireSupported(emptyMap(), requirePrivateEncryption = true) }
        server.featureReady = false; val unavailable = api.capabilities(id(1)); assertFalse(unavailable.ready); assertFalse(unavailable.features.getValue("app-installation.v1").ready)
        code("required_core_capability_unavailable") { unavailable.requireSupported(mapOf("app-installation.v1" to 1)) }
        server.inconsistentReady = true; code("inconsistent_core_readiness") { api.capabilities(id(1)) }
        server.inconsistentReady = false; server.duplicateFeature = true; code("duplicate_core_feature") { api.capabilities(id(1)) }
        server.duplicateFeature = false; server.foreignWorkspace = true; code("core_capability_contract_mismatch") { api.capabilities(id(1)) }
    }
    @Test fun installationCatalogueAndConfigurationErrorsAreExplicit() = runBlocking {
        val server = Server(); val api = api(server)
        assertEquals(CoreBackendInstallation(app, "notes", 2, "a".repeat(64)), api.installations(id(1)).single())
        server.duplicateInstallation = true; code("duplicate_app_installation") { api.installations(id(1)) }
        server.failStatus = 503
        try { api.capabilities(id(1)); fail() } catch (error: CoreBackendError) { assertEquals(503, error.status); assertEquals("app_data_not_configured", error.code) }
    }
    @Test fun authorityCasUsesDecimalStringsAndFrozenOperations() = runBlocking {
        val server = Server(); val api = api(server)
        val snapshot = api.authority(id(1)); assertEquals("9007199254740993", snapshot.revision)
        assertEquals(listOf(CoreAuthorityGroupMember(id(2), id(1))), snapshot.groupMembers)
        val ops = mutableListOf<CoreAuthorityOperation>(CoreAuthorityOperation.AddMember(app, true), CoreAuthorityOperation.CreateGroup(id(8), "Team"), CoreAuthorityOperation.GroupMember(id(8), app, true))
        val intent = api.authorityIntent(id(1), snapshot.revision, ops, id(9)); ops.clear()
        val changed = api.changeAuthority(intent); assertEquals("9007199254740994", changed.revision); assertEquals(3, changed.appliedOperations)
        assertTrue(api.changeAuthority(intent).replayed); assertEquals(1, server.authorityCommits)
        code("authority_intent_mismatch") { api.changeAuthority(intent.copy(body = intent.body.replace("Team", "Other"))) }
        code("authority_conflict") { api.changeAuthority(api.authorityIntent(id(1), snapshot.revision, listOf(CoreAuthorityOperation.RemoveMember(app)), id(10))) }
        server.foreignLink = true; code("foreign_authority_link") { api.authority(id(1)) }
        code("invalid_authority_revision") { api.authorityIntent(id(1), "9223372036854775807", listOf(CoreAuthorityOperation.RemoveMember(app))) }
    }
    @Test fun workspaceAllowlistIsExactAndKeepsRawAppAdministrationClosed() {
        val origin = TowerOrigin(boundary.origin); val root = "/api/v5/workspaces"
        for (path in listOf(root, root + "/" + id(1)) + listOf("capabilities", "installations", "authority", "authority-change").map { root + "/" + id(1) + "/" + it }) assertEquals(boundary.origin + path, origin.url(path))
        for (path in listOf("/api/v5/workspaces/other", root + "/" + id(1) + "/sql", root + "/" + id(1) + "/authority/sql", root + "/" + id(1) + "/../capabilities", root + "/" + id(1) + "/apps/$app/manifest")) {
            try { origin.url(path); fail(path) } catch (error: TowerError) { assertEquals(TowerError.UnsafePath, error) }
        }
    }
}
