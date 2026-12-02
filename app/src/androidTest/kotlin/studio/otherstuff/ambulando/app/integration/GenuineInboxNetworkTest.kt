package studio.otherstuff.ambulando.app.integration

import android.content.ContextWrapper
import android.content.Intent
import android.os.Bundle
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.*
import studio.otherstuff.ambulando.app.security.*
import studio.otherstuff.ambulando.app.ui.shell.AppSection
import studio.otherstuff.ambulando.core.appdata.*
import studio.otherstuff.ambulando.core.crypto.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.*
import java.io.File
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.io.IOException

/** Opt-in, manager-coordinated HTTPS acceptance. No sample backend, imported key or fabricated response. */
@RunWith(AndroidJUnit4::class)
class GenuineInboxNetworkTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val args get() = InstrumentationRegistry.getArguments()
    private fun argument(name: String) = requireNotNull(args.getString(name)) { "Missing $name" }
    private fun uuid(name: String) = argument(name).also { require(isUUID(it)) { "Invalid $name" } }
    private fun root(): File {
        check(instrumentation.targetContext.packageName.endsWith(".artefacttest")) { "Requires isolated ArtefactTest package" }
        val run = argument("inboxRun").also { require(it.matches(Regex("[a-z0-9-]{1,64}"))) }
        return File(instrumentation.targetContext.noBackupFilesDir, "inbox-network-test/$run").apply { mkdirs() }
    }
    private fun identity(root: File): IdentityService {
        val dir = File(root, "native-identity").apply { mkdirs() }
        val suffix = ".inbox-network-test.${root.name}"
        return IdentityService(File(dir, "vault"), KeystoreVaultSecretStore(dir, suffix),
            sessionStore = KeystoreSessionKeyStore(dir, suffix))
    }
    private fun report(phase: String, npub: String) {
        instrumentation.sendStatus(0, Bundle().apply { putString("inboxPhase", phase); putString("testActorNpub", npub) })
    }

    /** Run first, then grant this exact public actor through the manager's supported administrative APIs. */
    @Test fun enrollNativeTestActor() = runBlocking {
        assumeTrue(args.getString("inboxPhase") == "enroll")
        val identity = identity(root())
        try {
            val state = identity.state()
            if (state is IdentityState.None) {
                // Random local PIN is never printed, accepted as an argument, or used to load a key.
                val pin = java.security.SecureRandom().nextInt(1_000_000).toString().padStart(6, '0')
                identity.createIdentity(pin)
            } else check(identity.resumeSession()) { "Test vault session unavailable; use a new run, never replace a vault" }
            report("enrolled", requireNotNull(identity.state().npub))
        } finally { /* Keep native trusted session for subsequent phases; no exported secret. */ }
    }

    @Test fun genuineNetworkInbox() {
        assumeTrue(args.getString("inboxPhase") in setOf("observe", "controls", "queued", "dismiss", "unread", "relaunch", "resurface"))
        val origin = TowerOrigin(argument("inboxOrigin")).also { require(!it.isFips) }
        val workspace = uuid("inboxWorkspace"); val scope = uuid("inboxScope"); val channel = uuid("inboxChannel")
        val task = uuid("inboxTask")
        val file = args.getString("inboxFile")?.also { require(isUUID(it)) } ?: ""
        val target = argument("inboxTarget").also { require(it in setOf("task", "file")) }
        val record = if (target == "task") task else file.also { require(it.isNotEmpty()) }
        val profile = args.getString("inboxProfile") ?: "2"
        check(profile in setOf("2", "3") && (target != "file" || profile == "3"))
        val installation = if (profile == "2") InboxInstallation() else GenericInboxFixture.draftInstallation
        val title = argument("inboxTitle")
        val expectedActor = argument("inboxActor")
        val appNpub = argument("inboxApp")
        val root = root()
        val identity = identity(root)
        runBlocking { check(identity.resumeSession()); identity.requireSigner(expectedActor) }
        val binding = listOf(origin.url, workspace, appNpub, expectedActor, scope, channel, task).joinToString("\n")
        val bindingFile = File(root, "lab-binding")
        if (bindingFile.exists()) check(bindingFile.readText() == binding) { "Run already bound to another lab" }
        else bindingFile.writeText(binding)
        if (file.isNotEmpty()) {
            val fileBinding = File(root, "file-binding")
            if (fileBinding.exists()) check(fileBinding.readText() == file) else fileBinding.writeText(file)
        }
        val mutationPhase = args.getString("inboxPhase") in setOf("controls", "queued", "dismiss", "unread")
        if (mutationPhase) check(argument("inboxWriteGrant") == "$workspace:$scope:$channel:$target:$record") { "Exact manager write grant required" }
        val objects = (args.getString("inboxStorageObjects") ?: "").split(',').filter { it.isNotEmpty() }.toSet()
        check(objects.all { isUUID(it) })
        val network = GuardedNetwork(origin, workspace, appNpub, scope, channel, task, file, objects, target, profile)
        // Production semantics and clock, with all files rooted in this test's no-backup directory.
        val app = instrumentation.targetContext.applicationContext as AmbulandoApplication
        val context = object : ContextWrapper(app) { override fun getNoBackupFilesDir() = File(root, "app").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() } }
        val environment = AppEnvironment.Production(context)
        lateinit var model: AppModel
        @Suppress("UNCHECKED_CAST")
        val models = AmbulandoApplication::class.java.getDeclaredField("models").apply { isAccessible = true }.get(app) as MutableMap<Boolean, AppModel>
        check(models[false] == null) { "Use an isolated test package/process; an existing production model must not be replaced" }
        val streams = OkHttpEventStreamTransport()
        val guardedStreams = object : EventStreamTransport {
            override suspend fun open(request: HttpRequest): Pair<HttpResponseHead, EventChunks> {
                network.checkRead(request)
                return streams.open(request)
            }
        }
        instrumentation.runOnMainSync {
            model = AppModel(environment, context, AppSessionDependencies(identity, network, guardedStreams,
                inboxInstallation = installation), restoreInteractiveIdentity = false)
            models[false] = model
        }
        try {
            runBlocking {
                // Real app-specific /me before connecting or enabling any runtime.
                val client = TowerClient(origin, network, identity)
                val me = Json.parseToJsonElement(client.request(path = TowerAPI.base(workspace) + "/me", appNpub = appNpub).decodeToString()).jsonObject
                check(me["actor"]?.jsonObject?.get("npub")?.jsonPrimitive?.content == expectedActor) { "Backend /me actor differs from native vault" }
                check(me["identity"]?.jsonObject?.get("app_npub")?.jsonPrimitive?.content == appNpub) { "Backend /me application mismatch" }
                withContext(Dispatchers.Main) { model.connect(origin.url) }
            }
            ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)).use { scenario ->
                waitFor { model.entries.any { it.workspace.id == workspace && it.workspace.appNpub == appNpub } }
                compose.runOnIdle {
                    val entry = model.entries.single { it.workspace.id == workspace && it.workspace.appNpub == appNpub }
                    model.setWorkspaceEnabled(entry, true); model.openWorkspace(entry, scope, channel)
                }
                waitFor { model.active?.canSend == true && model.active?.appData?.decision(AppDataFamily.RESOURCE_VIEW_STATE)?.route == AppDataRoute.GENERIC }
                assertEquals(expectedActor, model.active!!.boundary.signerNpub)
                assertEquals(appNpub, model.active!!.boundary.appNpub)
                compose.runOnIdle { model.section = AppSection.DECK; model.refresh(force = true) }
                waitFor { count("deck.inbox.search") == 1 }
                compose.onNodeWithTag("deck.inbox.search").performTextReplacement(title)
                waitFor { count("deck.inbox.item") == 1 }
                fun state() = runBlocking { model.active!!.store.reader.viewState(workspace, ViewStateRecord.ResourceType.from(target)!!, record) }!!
                fun awaitCommitted() = waitFor {
                    !state().inboxLocal && runBlocking {
                        model.active!!.store.reader.workspaceWrites(model.active!!.connection.id, workspace, record).isEmpty()
                    }
                }
                fun checkpoint() = buildJsonObject {
                    val row = state()
                    put("viewed", row.viewedActivityVersion.toString())
                    put("inbox", row.inboxVersion?.toString())
                    put("dismissed", row.inboxDismissedActivityVersion?.toString())
                    put("unread", row.inboxUnreadActivityVersion?.toString())
                }.toString()
                val checkpointFile = File(root, "$target-private-flags.json")
                val before = state()
                val sourceTaskState = runBlocking { model.active!!.store.reader.task(workspace, task)?.state }
                report("observed-$target", expectedActor)
                if (args.getString("inboxPhase") in setOf("controls", "queued", "dismiss", "unread")) {
                    network.allowPrivateWrites = true
                    network.loseOneReply = args.getString("inboxPhase") == "queued"
                    fun action(tag: String) {
                        compose.onNodeWithTag("deck.inbox.more").performClick()
                        compose.onNodeWithTag("deck.inbox.$tag").performClick()
                    }
                    action("done.update")
                    waitFor { state().inboxVersion != before.inboxVersion && count("deck.inbox.item") == 0 }
                    awaitCommitted()
                    val done = state()
                    if (args.getString("inboxPhase") == "dismiss") {
                        checkpointFile.writeText(checkpoint())
                        report("dismissed-$target-${done.inboxDismissedActivityVersion}", expectedActor)
                        return@use
                    }
                    if (args.getString("inboxPhase") == "queued") {
                        waitFor { network.exactReplayObserved }
                        assertTrue("Uncertain retry must preserve exact method/path/profile/body and mutation id", network.exactReplayObserved)
                    }
                    compose.onNodeWithTag("deck.inbox.undo").performClick()
                    waitFor { state().inboxVersion != done.inboxVersion && count("deck.inbox.item") == 1 }
                    awaitCommitted()
                    // Establish the cursor through normal UI before testing the same-cursor override.
                    if (target == "file") compose.onNodeWithTag("deck.inbox.read").performClick()
                    else {
                        compose.onNode(hasTestTag("deck.inbox.item") and hasText(title)).performClick()
                        waitFor { !state().inboxUnread }
                        compose.runOnIdle { model.section = AppSection.DECK }
                        waitFor { count("deck.inbox.item") == 1 }
                    }
                    waitFor { !state().inboxUnread }
                    awaitCommitted()
                    val read = state()
                    action("markUnread")
                    waitFor { state().inboxVersion != read.inboxVersion && state().inboxUnreadActivityVersion != null }
                    awaitCommitted()
                    checkpointFile.writeText(checkpoint())
                    if (args.getString("inboxPhase") == "unread") {
                        report("unread-$target", expectedActor)
                        return@use
                    }
                    scenario.recreate()
                    waitFor { count("deck.inbox.item") == 1 }
                    assertNotNull(state().inboxUnreadActivityVersion)
                    // Actual source navigation/rendering owns the read hook; the harness never clears flags.
                    compose.onNode(hasTestTag("deck.inbox.item") and hasText(title)).performClick()
                    if (target == "file") waitFor { compose.onAllNodesWithText(argument("inboxPreviewText"), substring = true).fetchSemanticsNodes().isNotEmpty() }
                    waitFor { state().inboxUnreadActivityVersion == null }
                    awaitCommitted()
                    assertEquals(read.viewedActivityVersion, state().viewedActivityVersion)
                    assertTrue(network.mutations.isNotEmpty())
                    assertEquals(sourceTaskState, runBlocking { model.active!!.store.reader.task(workspace, task)?.state })
                    report("controls-$target", expectedActor)
                } else if (args.getString("inboxPhase") == "relaunch") {
                    check(checkpointFile.exists()) { "No earlier native private-flag checkpoint" }
                    awaitCommitted()
                    assertEquals(checkpointFile.readText(), checkpoint())
                    report("relaunched-$target", expectedActor)
                } else if (args.getString("inboxPhase") == "resurface") {
                    val dismissed = argument("inboxDismissedActivity").toLong()
                    assertEquals(dismissed, state().inboxDismissedActivityVersion)
                    assertTrue(state().activityVersion > dismissed)
                    report("resurfaced-$target", expectedActor)
                }
            }
        } finally {
            models.remove(false)
            instrumentation.runOnMainSync { model.foreground(false) }
            (AppModel::class.java.getDeclaredField("viewModelScope").apply { isAccessible = true }.get(model) as CoroutineScope).cancel()
            runBlocking { model.runtimes.close() }
            model.sharedEngine.close(); model.catalog.close()
            network.receipts.forEach { receipt ->
                instrumentation.sendStatus(0, Bundle().apply { putString("inboxReceipt", receipt) })
            }
            network.close()
            streams.client.dispatcher.cancelAll(); streams.client.connectionPool.evictAll()
            streams.client.dispatcher.executorService.shutdown()
            // Vault, queue and exact attempts deliberately retained for process relaunch/uncertain recovery.
        }
    }
    private fun count(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size
    private fun waitFor(block: () -> Boolean) = compose.waitUntil(60_000, block)

    /** Transparent real transport; refuses source writes and other origins/workspaces before any packet is sent. */
    private class GuardedNetwork(
        private val origin: TowerOrigin, private val workspace: String, private val app: String,
        private val scope: String, private val channel: String, private val task: String, private val file: String,
        private val objects: Set<String>, private val target: String, private val profile: String,
    ) : HttpTransport {
        private val real = OkHttpTransport()
        @Volatile var allowPrivateWrites = false
        @Volatile var loseOneReply = false
        @Volatile var exactReplayObserved = false
        private var lost: List<String>? = null
        val mutations = CopyOnWriteArrayList<List<String>>()
        val receipts = CopyOnWriteArrayList<String>()
        private val rowKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        private val v5 = "/api/v5/workspaces/$workspace/apps/$app"
        fun checkRead(request: HttpRequest) {
            val uri = URI(request.url)
            check(TowerOrigin("${uri.scheme}://${uri.rawAuthority}") == origin) { "Unexpected origin" }
            val path = uri.path
            val v4 = TowerAPI.base(workspace)
            check(path == TowerClient.DESCRIPTOR_PATH || path == TowerAPI.WORKSPACES_PATH || path.startsWith("$v4/") ||
                path.startsWith("$v5/") || objects.any { path == "/api/v4/storage/$it" || path == "/api/v4/storage/$it/content" }) { "Outside exact test workspace" }
            if (path.startsWith("$v4/channels/")) check(path.removePrefix("$v4/channels/").substringBefore('/') == channel)
            if (path.startsWith("$v4/scopes/")) check(path.removePrefix("$v4/scopes/").substringBefore('/') == scope)
            if (path.startsWith("$v4/tasks/")) check(path.removePrefix("$v4/tasks/").substringBefore('/') == task)
            if (path.startsWith("$v4/files/")) check(path.removePrefix("$v4/files/").substringBefore('/') == file)
            // This slice has no document/thread fixture grant.
            check(!path.startsWith("$v4/docs/") && !path.startsWith("$v4/threads/"))
        }
        override suspend fun send(request: HttpRequest): HttpResponse {
            checkRead(request)
            val path = URI(request.url).path
            val body = request.body?.let { Json.parseToJsonElement(it.decodeToString()).jsonObject }
            val privateRow = path.startsWith("$v5/tables/") && path.contains("/rows/")
            val mutation = privateRow && request.method in setOf("POST", "PATCH")
            if (request.method != "GET") {
                val read = request.method == "POST" && path.startsWith("$v5/") && (path.endsWith("/query") || path.endsWith("/snapshot"))
                check(read || allowPrivateWrites && mutation) { "Source or unapproved write refused" }
                if (path.endsWith("/snapshot")) check(body?.get("parent_id")?.jsonPrimitive?.content == file)
                if (mutation) {
                    check(request.header(AppDataApi.PROFILE_HEADER) == profile)
                    val table = path.removePrefix("$v5/tables/").substringBefore('/')
                    check(table == InboxCommands.table(target))
                    val data = requireNotNull(body?.get("data") as? JsonObject)
                    val type = if (table == "file_resource_view_states") "file" else "task"
                    val id = if (type == "file") file else task
                    val key = path.substringAfterLast('/')
                    check("$table:$key" in rowKeys || key == AppDataKeys.derivedRowId(AppDataFamily.RESOURCE_VIEW_STATE, type, id))
                    check(data.keys.all { it in setOf("resource_type", "resource_id", "scope_id", "channel_id", "viewed_activity_version", "inbox_version", "inbox_dismissed_activity_version", "inbox_unread_activity_version") })
                    if (request.method == "POST") {
                        check(data["resource_type"] == JsonPrimitive(type) && data["resource_id"] == JsonPrimitive(id))
                        check(data["scope_id"] == JsonPrimitive(scope) && data["channel_id"] == JsonPrimitive(channel))
                    }
                }
            }
            val fingerprint = listOf(request.method, request.url, request.header(AppDataApi.PROFILE_HEADER) ?: "", request.body?.decodeToString() ?: "")
            if (mutation) {
                synchronized(this) {
                    lost?.let { prior -> check(prior == fingerprint) { "Uncertain attempt changed" }; exactReplayObserved = true }
                    mutations.add(fingerprint)
                }
            }
            val response = real.send(request) // No body, actor, signature, response or retry rewriting.
            if (mutation) {
                val digest = java.security.MessageDigest.getInstance("SHA-256").digest(request.body ?: byteArrayOf())
                    .joinToString("") { "%02x".format(it) }
                val mutationId = body?.get("client_mutation_id")
                receipts.add("method=${request.method} status=${response.status} mutationId=$mutationId bodySha256=$digest replay=$exactReplayObserved discarded=${loseOneReply && response.status in 200..299}")
            }
            // Learn canonical imported row identities only for the exact granted resources.
            if (path.startsWith("$v5/tables/") && path.endsWith("/query") && response.status in 200..299) {
                val result = Json.parseToJsonElement(response.body.decodeToString()).jsonObject
                (result["rows"] as? JsonArray)?.forEach { element ->
                    val row = element.jsonObject
                    val data = (row["data"] as? JsonObject) ?: row
                    if (data["resource_id"] == JsonPrimitive(if (target == "file") file else task) && data["resource_type"] == JsonPrimitive(target))
                        row["id"]?.jsonPrimitive?.content?.let { rowKeys.add("${path.removePrefix("$v5/tables/").substringBefore('/')}:$it") }
                }
            }
            if (mutation && loseOneReply && response.status in 200..299) {
                synchronized(this) { lost = fingerprint; loseOneReply = false }
                throw IOException("Test discarded one genuine successful response; durable queue must recover exact attempt")
            }
            if (mutation && exactReplayObserved) synchronized(this) { lost = null }
            return response
        }
        fun close() { real.client.dispatcher.cancelAll(); real.client.connectionPool.evictAll(); real.client.dispatcher.executorService.shutdown() }
    }
}
