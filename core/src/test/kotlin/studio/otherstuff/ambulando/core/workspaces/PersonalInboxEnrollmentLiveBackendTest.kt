package studio.otherstuff.ambulando.core.workspaces

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import studio.otherstuff.ambulando.core.appdata.*
import studio.otherstuff.ambulando.core.inbox.PersonalInboxKeys
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.*
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.security.SecureRandom

/**
 * A workspace member who is NOT the workspace owner connects an agent to their own private Inbox through the real
 * native enrollment (the personal choice and Autopilot host routes are simulated), then assigns it as Chief of Staff and
 * captures. Asserts the server rows Autopilot's runtime authority checks. Requires an explicitly provided, independently
 * owned disposable fixture (PERSONAL_INBOX_LIVE_FIXTURE_SCRIPT); nothing here is evidence of a production backend.
 */
class PersonalInboxEnrollmentLiveBackendTest {
    private fun key() = ByteArray(32).also { do { SecureRandom().nextBytes(it) } while (!NostrKeys.isValidSecret(it)) }

    @Test fun memberConnectsAnAgentToTheirOwnInboxAndAssignsIt() = runBlocking {
        val script = System.getenv("PERSONAL_INBOX_LIVE_FIXTURE_SCRIPT")
        assumeTrue("Requires an isolated PERSONAL_INBOX_LIVE_FIXTURE_SCRIPT", !script.isNullOrBlank())
        require(File(script!!).isAbsolute && File(script).isFile)
        val directory = Files.createTempDirectory("personal-inbox-live-").toFile()
        val ownerKey = key(); val memberKey = key(); val botKey = key()
        val ownerNpub = NostrKeys.npub(NostrKeys.publicKeyHex(ownerKey))!!
        val memberNpub = NostrKeys.npub(NostrKeys.publicKeyHex(memberKey))!!
        val bot = NostrKeys.npub(NostrKeys.publicKeyHex(botKey))!!
        val origin = TowerOrigin("https://fresh.example")
        val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
        var fixture: Process? = null
        try {
            val log = File(directory, "fixture.log")
            fixture = ProcessBuilder(System.getenv("CORE_RUNTIME_FIXTURE_BUN") ?: "bun", script, "start")
                .directory(File(script).parentFile).redirectErrorStream(true).redirectOutput(log)
                .also { it.environment()["OWNER_NPUB"] = ownerNpub; it.environment()["FRESH_CORE_FIXTURE_OBJECTS"] = "1" }.start()
            var ready: JsonObject? = null
            withTimeout(90_000) { while (ready == null) {
                check(fixture.isAlive) { "Fixture startup failed: " + log.readText().takeLast(3000) }
                ready = log.readLines().mapNotNull { parseJsonObjectOrNull(it.toByteArray()) }.lastOrNull { it["port"] != null && it.string("signing_origin") == origin.url }
                if (ready == null) delay(100)
            } }
            val target = "http://127.0.0.1:" + ready!!.getValue("port").jsonPrimitive.int
            val service = http.newCall(Request.Builder().url("$target/__fresh_core_fixture").build()).execute().use {
                assertEquals(200, it.code); parseJsonObject(it.body.bytes(), "fixture") }.string("service_npub")!!
            val network = object : HttpTransport {
                override suspend fun send(request: HttpRequest): HttpResponse {
                    check(request.url.startsWith(origin.url + "/api/v5/")) { "Request escaped the generic API" }
                    val uri = URI(request.url)
                    val builder = Request.Builder().url(target + uri.rawPath + (uri.rawQuery?.let { "?$it" } ?: ""))
                    request.headers.forEach { (k, v) -> builder.header(k, v) }
                    builder.method(request.method, request.body?.toRequestBody())
                    return withContext(Dispatchers.IO) { http.newCall(builder.build()).execute().use { HttpResponse(it.code, it.body.bytes()) } }
                }
            }
            val schema = javaClass.getResource("/app-schema/ambulando-core-v1.json")!!.readText()
            val app = CoreAppPackage.parse(schema)
            fun signer(secret: ByteArray) = EventSigner { NostrKeys.sign(it, secret) }
            fun backendFor(raw: TowerClient, npub: String) = CoreBackendBoundary(origin.url, npub).let { b -> CoreBackendApi(raw, b, service) { b } }

            // Owner: create the workspace, install the schema, add the member and the agent, provision the shared Inbox scope.
            val ownerRaw = TowerClient(origin, network, signer(ownerKey)); val ownerBackend = backendFor(ownerRaw, ownerNpub)
            val ownerStore = LocalStore(File(directory, "owner"))
            var opened: CoreBackendWorkspace? = null
            val flow = CoreConnectionFlow(ownerBackend, app, CatalogCoreConnectionDraft(ownerStore, origin.url, ownerNpub), CatalogInstallationStore(ownerStore),
                { b -> AppSchemaInstallationApi(ownerRaw, b) { b } }) { w, _ -> opened = w }
            flow.restore(); flow.create("Inbox enrollment"); flow.preview()
            flow.approve(flow.state.value.review?.approvalSha256 ?: error(flow.state.value.issue ?: "no review")); flow.open()
            val workspace = opened ?: error(flow.state.value.issue ?: "not opened")
            for (npub in listOf(memberNpub, bot)) ownerBackend.changeAuthority(ownerBackend.authorityIntent(workspace.workspaceId,
                ownerBackend.authority(workspace.workspaceId).revision, listOf(CoreAuthorityOperation.AddMember(npub, npub == bot))))
            val ownerBoundary = WorkspaceBoundary(origin.url, ownerNpub, app.appNpub, workspace.workspaceId)
            FreshCorePersonalInboxEngine(FreshCoreMessagingClient(ownerRaw, ownerBoundary, ownerBackend, schema, { ownerBoundary }, FreshCoreSqliteIntentStore(ownerStore)), ownerStore)
                .provisionSharedInboxScope()

            // Member (not the workspace owner): own Inbox, then the existing enrollment fixed to it with contribution.
            val memberRaw = TowerClient(origin, network, signer(memberKey)); val memberBackend = backendFor(memberRaw, memberNpub)
            val memberStore = LocalStore(File(directory, "member"))
            val boundary = WorkspaceBoundary(origin.url, memberNpub, app.appNpub, workspace.workspaceId)
            val messaging = FreshCoreMessagingClient(memberRaw, boundary, memberBackend, schema, { boundary }, FreshCoreSqliteIntentStore(memberStore))
            val inbox = FreshCorePersonalInboxEngine(messaging, memberStore)
            val keys = PersonalInboxKeys.of(workspace.workspaceId, app.appNpub, memberNpub)
            inbox.ensureProvisioned()
            val review = checkNativeEnrollment(memberRaw, boundary, memberBackend, schema, keys.channelId, bot, service, File(directory, "enroll"),
                sourceWrite = true, workspaceOwnerNpub = ownerNpub)
            val authority = memberBackend.authority(workspace.workspaceId)
            val member = authority.members.single { it.npub == memberNpub }.actorId
            val agent = authority.members.single { it.npub == bot }.actorId
            val engine = FreshCorePersonalEngine(memberRaw, boundary, memberBackend, schema, { boundary }, FreshCoreSqliteIntentStore(memberStore))
            val connection = engine.read("autopilot_connections", review.value.string("connection_id")!!)
            val roster = engine.read("workspace_agents", review.value.string("roster_id")!!)
            for (row in listOf(connection, roster)) {
                assertEquals(keys.channelId, row.string("container_id"))
                assertEquals(member, row.string("created_by_actor_id")); assertEquals(member, row.string("updated_by_actor_id"))
            }
            assertEquals(true, connection.bool("enabled"))
            assertTrue((roster["binding_revision"]?.jsonPrimitive?.content?.toLong() ?: 0) > 0)
            assertEquals(review.value.string("installation_id"), roster.string("runtime_installation_id"))
            assertEquals(review.value.string("runtime_service_npub"), roster.string("runtime_service_npub"))
            assertEquals(review.hostOrigin, roster.string("runtime_endpoint_url"))
            assertEquals(bot, roster.string("runtime_actor_npub"))
            val producerId = review.value.string("producer_id")!!
            assertEquals(producerId, roster.string("producer_resource_id"))
            val producer = engine.graph().objects("resources")!!.single { it.string("id") == producerId }
            assertEquals(keys.channelId, producer.string("parent_resource_id")); assertEquals(member, producer.string("owner_actor_id"))
            assertEquals(JsonArray(listOf(JsonPrimitive("read"))), producer["inherit_permissions"])
            assertEquals(true, producer.obj("effective_permissions")?.bool("manage"))
            val producerGrants = engine.generic("GET", "/resources/$producerId/grants").objects("grants")!!
            assertTrue(producerGrants.filter { it.bool("write") == true || it.bool("manage") == true }.all { it.string("principal_id") == agent })

            // Assign the enrolled agent: the Inbox grants are exactly the CoS contributor; the binding is the member's own.
            inbox.reassignChiefOfStaff(bot, review.profileLabel, "autopilot")
            val inboxGrants = engine.generic("GET", "/resources/${keys.channelId}/grants").objects("grants")!!
            assertEquals(listOf(Triple(agent, true, false)), inboxGrants.map { Triple(it.string("principal_id"), it.bool("write"), it.bool("manage")) })
            val binding = engine.read("inbox_bindings", keys.bindingId)
            assertEquals(member, binding.string("owner_actor_id"))
            assertEquals(member, binding.string("created_by_actor_id")); assertEquals(member, binding.string("updated_by_actor_id"))
            assertEquals("autopilot", binding.string("runtime_kind")); assertEquals(bot, binding.string("assigned_cos_npub"))

            // A capture now passes the ownership/grant proof and reaches the server under the member's own Inbox.
            val op = java.util.UUID.randomUUID().toString()
            fun stable(kind: String) = java.util.UUID.nameUUIDFromBytes("${boundary.id}|personal-inbox|$kind|$op".toByteArray()).toString()
            memberStore.writer.enqueuePersonalInboxCapture(workspace.workspaceId, keys.channelId, stable("capture-item"), stable("capture-message"),
                stable("capture-thread"), op, "Live member thought", "[]",
                jsonObjectOf("personal_recipient" to bot, "raw_text" to "Live member thought", "operation_id" to op, "captured_at" to java.time.Instant.now().toString()).toString(), java.time.Instant.now().toString())
            val drain = inbox.drainOutbox(bot, review.profileLabel, "autopilot")
            assertEquals(drain.lastError, 1, drain.flushedCount)
            val capture = engine.read("capture_items", stable("capture-item"))
            assertEquals(keys.channelId, capture.string("container_id")); assertEquals(member, capture.string("created_by_actor_id"))
            println("PERSONAL_INBOX_LIVE=member-owned Inbox enrolled via native enrollment (host routes simulated); roster/connection/producer/grants as runtime authority requires; assign -> Inbox grants {CoS rw}; capture accepted")
            ownerStore.close(); memberStore.close()
        } finally {
            fixture?.destroy()
            ProcessBuilder(System.getenv("CORE_RUNTIME_FIXTURE_BUN") ?: "bun", script, "stop").directory(File(script).parentFile).redirectErrorStream(true)
                .redirectOutput(File(directory, "fixture-stop.log")).start().waitFor()
            directory.deleteRecursively()
        }
    }
}
