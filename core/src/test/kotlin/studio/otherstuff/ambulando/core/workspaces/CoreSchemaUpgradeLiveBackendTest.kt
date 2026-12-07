package studio.otherstuff.ambulando.core.workspaces

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import studio.otherstuff.ambulando.core.appdata.*
import studio.otherstuff.ambulando.core.chat.*
import studio.otherstuff.ambulando.core.management.ScopeChannelRequests
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.*
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Released 60-table v1 workspace -> current package's exact v2 profile on a real NStack/PostgreSQL backend.
 * Only an explicitly provided, independently owned disposable fixture may run this (CORE_SCHEMA_UPGRADE_FIXTURE_SCRIPT).
 */
class CoreSchemaUpgradeLiveBackendTest {
    private val legacy60 = "3c4629a17273f92b199f5657d9b081dbd5bc59ecfc405093fab2daf2bbd01113"
    private val inboxV1 = "27e264507703e01a5496ea7b0ffa1c81e911d7a7ceda8b93f6d824ea10c46100"
    private val inboxV2 = "fedf80bf8452b7030cd300a6881eddba56baf7cbe73f23955b7a1dc22ff7238a"

    @Test fun releasedSixtyTableWorkspaceUpgradesInPlaceToTheInboxProfile() = runBlocking {
        val script = System.getenv("CORE_SCHEMA_UPGRADE_FIXTURE_SCRIPT")
        assumeTrue("Requires an isolated CORE_SCHEMA_UPGRADE_FIXTURE_SCRIPT", !script.isNullOrBlank())
        require(File(script!!).isAbsolute && File(script).isFile)
        val directory = Files.createTempDirectory("core-schema-upgrade-").toFile()
        val secret = ByteArray(32).also { do { SecureRandom().nextBytes(it) } while (!NostrKeys.isValidSecret(it)) }
        val signer = EventSigner { NostrKeys.sign(it, secret) }
        val npub = NostrKeys.npub(NostrKeys.publicKeyHex(secret))!!
        val origin = TowerOrigin("https://fresh.example")
        val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
        var fixture: Process? = null
        var store: LocalStore? = null
        try {
            val log = File(directory, "fixture.log")
            fixture = ProcessBuilder(System.getenv("CORE_RUNTIME_FIXTURE_BUN") ?: "bun", script, "start")
                .directory(File(script).parentFile).redirectErrorStream(true).redirectOutput(log).also { it.environment()["OWNER_NPUB"] = npub }.start()
            var ready: JsonObject? = null
            withTimeout(90_000) { while (ready == null) {
                check(fixture.isAlive) { "Fixture startup failed: " + log.readText().takeLast(3000) }
                ready = log.readLines().mapNotNull { parseJsonObjectOrNull(it.toByteArray()) }.lastOrNull { it["port"] != null && it.string("signing_origin") == origin.url }
                if (ready == null) delay(100)
            } }
            val target = "http://127.0.0.1:" + ready!!.getValue("port").jsonPrimitive.int
            val marker = http.newCall(Request.Builder().url(target + "/__fresh_core_fixture").build()).execute().use { assertEquals(200, it.code); parseJsonObject(it.body.bytes(), "fixture") }
            assertEquals("fresh-core-fixture-v1", marker.string("contract")); assertEquals(true, marker.bool("core_only"))
            val service = marker.string("service_npub")!!
            val requests = mutableListOf<HttpRequest>()
            var loseApproval = false
            var loseTransaction = false
            val network = object : HttpTransport {
                override suspend fun send(request: HttpRequest): HttpResponse {
                    check(request.url.startsWith(origin.url + "/api/v5/")) { "Typed network request escaped adapter" }
                    requests += request
                    val uri = URI(request.url)
                    val builder = Request.Builder().url(target + uri.rawPath + (uri.rawQuery?.let { "?$it" } ?: ""))
                    request.headers.forEach { (key, value) -> builder.header(key, value) }
                    builder.method(request.method, request.body?.toRequestBody())
                    val response = withContext(Dispatchers.IO) { http.newCall(builder.build()).execute().use { HttpResponse(it.code, it.body.bytes()) } }
                    if (loseApproval && request.method == "POST" && uri.path.endsWith("/installation") && response.status == 200) { loseApproval = false; throw java.io.IOException("Discarded successful installation answer") }
                    if (loseTransaction && request.method == "POST" && uri.path.endsWith("/resources/transaction") && response.status == 200) { loseTransaction = false; throw java.io.IOException("Discarded successful transaction answer") }
                    return response
                }
            }
            store = LocalStore(directory)
            var local = checkNotNull(store)
            val raw = TowerClient(origin, network, signer)
            val backendBoundary = CoreBackendBoundary(origin.url, npub)
            val backend = CoreBackendApi(raw, backendBoundary, service) { backendBoundary }
            val source = javaClass.getResource("/app-schema/ambulando-core-v1.json")!!.readText()
            val current = CoreAppPackage.parse(source)
            // The exact package an already released client shipped: the frozen 60-table manifest, no profiles.
            val frozen = TowerJson.parseToJsonElement(File("../tools/app-schema-baselines/ambulando-core-v1-60-tables.json").readText()).jsonObject
            val released = CoreAppPackage.parse(JsonObject(TowerJson.parseToJsonElement(source).jsonObject - "installation_profiles" +
                mapOf("manifest" to frozen.getValue("manifest"), "manifest_sha256" to frozen.getValue("manifest_sha256"))).toString())
            assertEquals(1L to legacy60, released.version to released.sha256)
            fun flow(app: CoreAppPackage, opened: (CoreBackendWorkspace, CoreAppPackage) -> Unit = { _, _ -> }, installations: AppSchemaInstallationStore = CatalogInstallationStore(local)) =
                CoreConnectionFlow(backend, app, CatalogCoreConnectionDraft(local, origin.url, npub), installations, { b -> AppSchemaInstallationApi(raw, b) { b } }) { w, a -> opened(w, a) }

            // 1. A released client installs the 60-table v1 schema and writes ordinary work.
            var workspace: CoreBackendWorkspace? = null
            val old = flow(released, { w, _ -> workspace = w })
            old.restore(); old.create("Released workspace"); old.preview()
            old.approve(old.state.value.review!!.approvalSha256); old.open()
            assertNull(old.state.value.issue)
            val selected = checkNotNull(workspace)
            val boundary = WorkspaceBoundary(origin.url, npub, current.appNpub, selected.workspaceId)
            val installApi = AppSchemaInstallationApi(raw, boundary) { boundary }
            assertEquals(AppSchemaInstallationStatus(true, 1, legacy60), installApi.status())
            val oldComposition = FreshCoreComposition(raw, boundary, backend, released.schemaJson, { boundary }, FreshCoreSqliteIntentStore(local))
            val oldClient = TowerClient(origin, oldComposition.transport, signer)
            suspend fun typed(client: TowerClient, method: String, path: String, body: JsonObject?): JsonObject {
                val reply = client.exchange(method, path, current.appNpub, body?.toString()?.toByteArray())
                assertEquals(String(reply.body), 200, reply.status); return parseJsonObject(reply.body, path)
            }
            val scopeRequest = ScopeChannelRequests.createScope(selected.workspaceId, "Upgrade scope", null)
            val scope = ScopeRecord.parse(typed(oldClient, scopeRequest.method, scopeRequest.path, scopeRequest.body).obj("scope")!!)
            val channelRequest = ScopeChannelRequests.createChannel(selected.workspaceId, scope.id, "Upgrade channel", null, null)
            val channel = ChannelRecord.parse(typed(oldClient, channelRequest.method, channelRequest.path, channelRequest.body).obj("channel")!!)
            val connection = ConnectionRecord.create(origin, npub, service); local.writer.saveConnection(connection)
            val item = local.writer.enqueueSend(ChatTarget(connection.id, selected.workspaceId, channel.id, null), origin.url, npub, current.appNpub, "Written by the released client", emptyList())
            val sent = oldClient.exchange("POST", TowerAPI.base(selected.workspaceId) + "/channels/${channel.id}/messages", current.appNpub, OutboxRequest.build(item, signer))
            assertEquals(String(sent.body), 200, sent.status)
            val taskId = TaskRecord.parse(typed(oldClient, "POST", TowerAPI.base(selected.workspaceId) + "/channels/${channel.id}/tasks",
                jsonObjectOf("client_request_id" to UUID.randomUUID().toString(), "title" to "Released task", "state" to "new", "priority" to "sand")).obj("task")!!).id
            val oldEngine = FreshCorePersonalEngine(raw, boundary, backend, released.schemaJson, { boundary }, FreshCoreSqliteIntentStore(local))
            val actor = oldEngine.actor()
            val taskBefore = oldEngine.read("tasks", taskId)
            oldEngine.transact("upgrade-task-history", jsonObjectOf("task" to taskId)) { listOf(oldEngine.op("tasks", taskId, jsonObjectOf("assigned_to_actor_id" to actor), taskBefore)) }
            val taskHistory = oldEngine.read("tasks", taskId)
            // A private row whose successful answer is lost: the frozen request survives the upgrade.
            val preferenceId = UUID.randomUUID().toString()
            val preferenceInput = jsonObjectOf("preference" to preferenceId)
            loseTransaction = true
            val lost = runCatching { oldEngine.transact("upgrade-pending-preference", preferenceInput) {
                listOf(oldEngine.op("private_preferences", preferenceId, jsonObjectOf("preference_key" to "upgrade-pending", "value_text" to "frozen before upgrade", "metadata_json" to "{}")))
            } }
            assertTrue("released client's answer was discarded", lost.isFailure)
            val messagesBefore = oldEngine.all("messages").map { it.string("id") }.toSet()
            assertEquals(1, messagesBefore.size)
            // The Inbox tables do not exist for the released profile.
            assertEquals(null, TowerJson.parseToJsonElement(released.manifest).jsonObject.getValue("tables").jsonObject["inbox_bindings"])

            // 2. Regression: the original changed-v1 package cannot install over the released workspace.
            val changedV1 = CoreAppPackage.parse(JsonObject(TowerJson.parseToJsonElement(source).jsonObject - "installation_profiles").toString())
            val blocked = flow(changedV1)
            blocked.restore(); blocked.select(selected.workspaceId)
            assertTrue(blocked.state.value.issue!!, blocked.state.value.issue!!.contains("another Ambulando schema"))
            val reused = runCatching { installApi.approve(AppSchemaInstallationReview(boundary, 1, inboxV1, 1, legacy60, changedV1.manifest, "[]", "{}",
                JsonObject(linkedMapOf("manifest" to TowerJson.parseToJsonElement(changedV1.manifest), "manifest_sha256" to JsonPrimitive(inboxV1), "expected_version" to JsonPrimitive(1), "expected_sha256" to JsonPrimitive(legacy60))).toString())) }
            assertTrue("NStack refuses a reused version with changed content", reused.isFailure)
            assertEquals(AppSchemaInstallationStatus(true, 1, legacy60), installApi.status())

            // 3. A second device previews the same upgrade before the first approves it.
            val otherDevice = MemoryInstallationStore()
            val second = flow(current, installations = otherDevice)
            second.restore(); second.select(selected.workspaceId); second.preview()
            val secondReview = second.state.value.review!!

            // 4. The current package resolves the exact v2 profile; the owner approves it, the answer is lost, the process dies.
            var update = flow(current)
            update.restore(); update.select(selected.workspaceId)
            assertFalse(update.state.value.installed)
            assertEquals(2L to inboxV2, update.state.value.target!!.version to update.state.value.target!!.sha256)
            update.preview()
            val review = update.state.value.review!!
            assertEquals(listOf(1L, 2L), listOf(review.expectedVersion, review.manifestVersion))
            assertEquals(legacy60 to inboxV2, review.expectedSha256 to review.manifestSha256)
            assertEquals(secondReview.approvalBody, review.approvalBody)
            assertTrue(review.changesJson.contains("\"inbox_bindings\"") && review.changesJson.contains("\"created\":true"))
            loseApproval = true
            update.approve(review.approvalSha256)
            assertEquals(AppSchemaInstallationPhase.SUBMITTED, update.state.value.phase)
            assertEquals(AppSchemaInstallationStatus(true, 2, inboxV2), installApi.status())
            local.close(); local = LocalStore(directory); store = local
            var attached: CoreAppPackage? = null
            update = flow(current, { _, a -> attached = a })
            update.restore()
            assertEquals(AppSchemaInstallationPhase.SUBMITTED, update.state.value.phase)
            update.retry(review.approvalSha256)
            assertNull(update.state.value.issue); assertTrue(update.state.value.installed)
            update.open()
            val v2 = checkNotNull(attached)
            assertEquals(2L to inboxV2, v2.version to v2.sha256)
            // The other device's identical approval replays; it adds no installation.
            second.approve(secondReview.approvalSha256)
            assertNull(second.state.value.issue); assertTrue(second.state.value.installed)
            // A stale preview of the already-installed v2 manifest is refused (NStack requires v3 now).
            val stale = AppSchemaInstallationController(installApi, MemoryInstallationStore())
            assertEquals(409, runCatching { stale.prepare(v2.manifest, v2.sha256) }.exceptionOrNull().let { (it as AppSchemaInstallationError).status })

            // 5. Old rows, history and the frozen pending request survive; the new profile reads and writes Inbox tables.
            requests.clear()
            val intents = FreshCoreSqliteIntentStore(local)
            val engine = FreshCorePersonalEngine(raw, boundary, backend, v2.schemaJson, { boundary }, intents)
            assertEquals(messagesBefore, engine.all("messages").map { it.string("id") }.toSet())
            val task = engine.read("tasks", taskId)
            assertEquals("Released task", task.string("title")); assertEquals(actor, task.string("assigned_to_actor_id"))
            assertEquals(taskHistory["row_version"], task["row_version"]); assertNotEquals(taskBefore["row_version"], task["row_version"])
            engine.transact("upgrade-pending-preference", preferenceInput) { error("A frozen request must replay its saved operations") }
            val preferences = engine.all("private_preferences").filter { it.string("preference_key") == "upgrade-pending" }
            assertEquals("no duplicate effect from the replayed request", listOf(preferenceId), preferences.map { it.string("id") })
            assertEquals(scope.id, engine.graph().objects("resources")!!.single { it.string("id") == channel.id }.string("parent_resource_id"))
            val messaging = FreshCoreMessagingClient(raw, boundary, backend, v2.schemaJson, { boundary }, intents)
            val binding = FreshCorePersonalInboxEngine(messaging, local).ensureProvisioned()
            assertEquals(npub, engine.read("inbox_bindings", FreshCoreCanonicalIds.personalInboxBinding(boundary.workspaceId, boundary.appNpub, npub)).string("owner_npub"))
            assertNotNull(binding)
            val generic = requests.filter { it.url.contains("/apps/${current.appNpub}/") && !it.url.contains("/installation") }
            assertTrue(generic.isNotEmpty())
            assertEquals("every generic request selects the exact installed profile", setOf("2"), generic.map { it.headers[AppDataApi.PROFILE_HEADER] }.toSet())

            // 6. Released exact-pin clients now see an update requirement; NStack still serves their read profile.
            val afterUpgrade = flow(released)
            afterUpgrade.restore(); afterUpgrade.select(selected.workspaceId)
            assertTrue(afterUpgrade.state.value.issue!!.contains("another Ambulando schema"))
            assertEquals("Released task", oldEngine.read("tasks", taskId).string("title"))

            // 7. Fresh install uses v1; an already-current workspace attaches idempotently without approval.
            var fresh: CoreBackendWorkspace? = null; var freshApp: CoreAppPackage? = null
            val create = flow(current, { w, a -> fresh = w; freshApp = a })
            create.restore(); create.create("Fresh workspace"); create.preview()
            val freshReview = create.state.value.review!!
            assertEquals(0L to 1L, freshReview.expectedVersion to freshReview.manifestVersion); assertEquals(inboxV1, freshReview.manifestSha256)
            create.approve(freshReview.approvalSha256); create.open()
            assertEquals(1L to inboxV1, freshApp!!.version to freshApp!!.sha256)
            for (id in listOf(fresh!!.workspaceId, selected.workspaceId)) {
                var reopened: CoreAppPackage? = null
                val again = flow(current, { _, a -> reopened = a })
                again.restore(); again.select(id)
                assertTrue(again.state.value.installed); again.open(); again.open()
                assertEquals(if (id == selected.workspaceId) 2L else 1L, reopened!!.version)
            }
            assertEquals(AppSchemaInstallationStatus(true, 2, inboxV2), installApi.status())
            println("CORE_SCHEMA_UPGRADE=released_60v1_to_67v2 in place; rows/history/frozen request preserved; Inbox provisioned with profile header 2; fresh=67v1; current attach idempotent; changed-v1 and stale preview refused")
        } finally {
            store?.close(); secret.fill(0); http.dispatcher.executorService.shutdown(); http.connectionPool.evictAll()
            fixture?.let { process ->
                process.destroy(); check(process.waitFor(30, TimeUnit.SECONDS)) { "Fixture retained at " + directory.absolutePath }
                val cleanup = ProcessBuilder(System.getenv("CORE_RUNTIME_FIXTURE_BUN") ?: "bun", script, "stop").directory(File(script).parentFile)
                    .redirectErrorStream(true).redirectOutput(File(directory, "cleanup.log")).start()
                check(cleanup.waitFor(30, TimeUnit.SECONDS) && cleanup.exitValue() == 0) { "Fixture cleanup evidence retained at " + directory.absolutePath }
            }
            directory.deleteRecursively()
        }
    }

    private class MemoryInstallationStore : AppSchemaInstallationStore {
        val values = mutableMapOf<WorkspaceBoundary, String>()
        override suspend fun load(boundary: WorkspaceBoundary) = values[boundary]
        override suspend fun compareAndSet(boundary: WorkspaceBoundary, expected: String?, replacement: String?): Boolean {
            if (values[boundary] != expected) return false
            if (replacement == null) values.remove(boundary) else values[boundary] = replacement
            return true
        }
    }
}
