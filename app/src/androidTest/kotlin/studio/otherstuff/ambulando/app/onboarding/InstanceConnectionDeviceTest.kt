package studio.otherstuff.ambulando.app.onboarding

import android.content.ContextWrapper
import android.graphics.BitmapFactory
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.*
import studio.otherstuff.ambulando.app.ui.onboarding.*
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.crypto.*
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.store.*
import java.io.File
import java.net.InetAddress
import java.net.URI
import java.util.Base64

/** Production AppModel and UI against a disposable actual NStack/Postgres runtime.
 * Only the socket is bridged; exact original URL/body signatures are checked by NStack.
 * This does not establish physical camera optics or production mesh reachability. */
@RunWith(AndroidJUnit4::class)
class InstanceConnectionDeviceTest {
    @get:Rule val compose = createComposeRule()
    private class Memory : VaultSecretStore {
        private var bytes: ByteArray? = null
        override fun read() = bytes?.copyOf()
        override fun write(bytes: ByteArray) { this.bytes = bytes.copyOf() }
    }
    /** HTTPS is an explicit choice under Connection options, offered only when the code also carries FIPS. */
    private fun chooseHttpsRouteIfOffered() {
        compose.onNodeWithTag("connect.options").performScrollTo().performClick()
        if (compose.onAllNodesWithTag("connect.route.https").fetchSemanticsNodes().isNotEmpty()) compose.onNodeWithTag("connect.route.https").performScrollTo().performClick()
        compose.onNodeWithTag("connect.route").assertTextContains("Connecting over HTTPS", substring = true)
    }
    @Test fun actualQrReviewProofWorkspaceCreateAndSeparateSchemaApproval() {
        val args = InstrumentationRegistry.getArguments()
        val port = args.getString("instanceFixturePort")?.toIntOrNull()
        val signingOrigin = args.getString("instanceSigningOrigin")
        assumeTrue("Requires task-owned actual runtime socket bridge", port != null && signingOrigin != null)
        val socket = OkHttpClient.Builder().followRedirects(false).dns { listOf(InetAddress.getByName("127.0.0.1")) }.build()
        val requests = java.util.concurrent.CopyOnWriteArrayList<HttpRequest>()
        val bridge = object : HttpTransport { override suspend fun send(request: HttpRequest): HttpResponse = withContext(Dispatchers.IO) {
            requests += request
            val uri = URI(request.url)
            require(uri.scheme + "://" + uri.rawAuthority == signingOrigin) { "Test fixture refuses another route" }
            val builder = Request.Builder().url("http://fixture.fips:$port" + uri.rawPath + (uri.rawQuery?.let { "?$it" } ?: ""))
            request.headers.forEach { (key, value) -> builder.header(key, value) }
            socket.newCall(builder.method(request.method, request.body?.toRequestBody(null)).build()).execute().use { HttpResponse(it.code, it.body.bytes()) }
        } }
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(base.cacheDir, "instance-device-${java.util.UUID.randomUUID()}").also { it.mkdirs() }
        val context = object : ContextWrapper(base) {
            override fun getCacheDir() = File(root, "cache").also { it.mkdirs() }
            override fun getNoBackupFilesDir() = File(root, "private").also { it.mkdirs() }
        }
        val identity = IdentityService(File(root, "vault"), Memory())
        val owner = runBlocking { identity.importIdentity(Bech32.encode("nsec", ByteArray(32) { 7 }), "123456").npub!! }
        val origin = TowerOrigin(signingOrigin!!)
        val code = runBlocking {
            assertEquals(200, bridge.send(HttpRequest("POST", origin.url + "/__fresh_core_fixture/owner", mapOf("Content-Type" to "application/json"), jsonObjectOf("owner_npub" to owner).toString().toByteArray())).status)
            val r = bridge.send(HttpRequest("GET", origin.url + "/api/v4/installation/connection-envelope"))
            assertEquals(String(r.body), 200, r.status)
            val body = parseJsonObject(r.body, "fixture code")
            val code = body.string("envelope")!!
            val png = Base64.getDecoder().decode(body.obj("qr")!!.string("png_data_url")!!.substringAfter(','))
            val bitmap = BitmapFactory.decodeByteArray(png, 0, png.size)!!
            try { assertEquals(code, decodeConnectionQr(bitmap)) } finally { bitmap.recycle() }
            code
        }
        lateinit var model: AppModel
        compose.runOnUiThread { model = AppModel(AppEnvironment.Production(context), context, AppSessionDependencies(identity, bridge, object : EventStreamTransport { override suspend fun open(request: HttpRequest): Pair<HttpResponseHead, EventChunks> = error("No streaming needed during setup") }), restoreInteractiveIdentity = false) }
        try {
            compose.waitUntil(15_000) { model.identityState is IdentityState.Unlocked }
            requests.clear()
            compose.setContent { AmbulandoTheme {
                val flow = model.coreConnectionFlow
                if (flow != null) CoreConnectionPanel(flow, model::closeCoreConnection)
                else ConnectScreen(owner, null, { error("QR review must not request descriptor before confirmation") }, connectInstanceQr = model::connectInstanceQr) { error("QR must use instance path") }
            } }
            compose.onNodeWithTag("connect.origin").performTextInput(code)
            val reviewStart = android.os.SystemClock.elapsedRealtime()
            // Parsed on paste: the confirmation card appears with no network request and no separate check.
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("connect.review").fetchSemanticsNodes().isNotEmpty() }
            val reviewMs = android.os.SystemClock.elapsedRealtime() - reviewStart
            println("INSTANCE_QR_LOCAL_REVIEW_MS=$reviewMs requests=${requests.size}")
            assertTrue("Local review must be offline", requests.isEmpty())
            assertTrue(runBlocking { model.catalog.reader.connections() }.isEmpty())
            compose.onNodeWithTag("connect.cancelReview").performScrollTo().performClick()
            compose.onNodeWithTag("connect.origin").performTextInput(code)
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("connect.review").fetchSemanticsNodes().isNotEmpty() }
            assertTrue(requests.isEmpty())
            if (!origin.isFips) chooseHttpsRouteIfOffered()
            compose.onNodeWithTag("connect.continue").performScrollTo().performClick()
            compose.waitUntil(30_000) { model.coreConnectionFlow != null && !model.coreConnectionFlow!!.state.value.busy }
            val flow = model.coreConnectionFlow!!
            assertNull(flow.state.value.selected)
            assertTrue(runBlocking { model.catalog.reader.connections() }.isEmpty())
            val proof = requests.first()
            assertTrue(proof.url.startsWith(origin.url + "/api/v4/installation/identity-proof?nonce="))
            assertNull(proof.header("Authorization"))
            compose.onNodeWithTag("core.createToggle").performScrollTo().performClick()
            compose.onNodeWithTag("core.workspace.name").performScrollTo().performTextInput("Instance QR device workspace")
            compose.onNodeWithTag("core.create").performScrollTo().performClick()
            // The owner's side-effect-free review is prepared automatically; nothing is approved yet.
            compose.waitUntil(30_000) { flow.state.value.selected != null && flow.state.value.review != null && !flow.state.value.busy }
            assertNull(flow.state.value.issue)
            assertFalse(flow.state.value.installed)
            assertTrue(runBlocking { model.catalog.reader.connections() }.isEmpty())
            // One explicit tap approves exactly the reviewed setup, then the verified workspace opens by itself.
            compose.onNodeWithTag("core.approve").performScrollTo().performClick()
            compose.waitUntil(60_000) { model.coreConnectionFlow == null && model.workspace != null }
            assertEquals(flow.state.value.selected!!.workspaceId, model.workspace!!.id)
            val saved = runBlocking { model.catalog.reader.connections() }.single()
            assertEquals(origin.url, saved.origin)
            assertEquals(InstanceConnection.parse(code).serviceNpub, saved.towerNpub)
            assertTrue(requests.all { it.url.startsWith(origin.url + "/") })
            val evidence = File(base.filesDir, "instance-qr-evidence").also { it.mkdirs() }
            File(evidence, "actual-flow.txt").writeText("actualProductionModel=true\nlocalReviewMs=$reviewMs\ntransportSocketBridge=true\norigin=${origin.url}\nworkspace=${model.workspace!!.id}\nproofUnsigned=true\nexplicitCreateAutoReviewSetUpAndOpen=true\n")
        } finally {
            compose.runOnUiThread { (AppModel::class.java.getDeclaredField("viewModelScope").apply { isAccessible = true }.get(model) as CoroutineScope).cancel() }
            runBlocking { model.runtimes.close() }; model.sharedEngine.close(); model.catalog.close()
            socket.dispatcher.executorService.shutdown(); socket.connectionPool.evictAll()
            root.deleteRecursively()
        }
    }
    @Test fun leavingReviewRejectsLateProofWithoutStartingSetupOrPersisting() {
        val args = InstrumentationRegistry.getArguments()
        val port = args.getString("instanceFixturePort")?.toIntOrNull()
        val signingOrigin = args.getString("instanceSigningOrigin")
        assumeTrue("Requires task-owned actual runtime socket bridge", port != null && signingOrigin != null)
        val socket = OkHttpClient.Builder().followRedirects(false).dns { listOf(InetAddress.getByName("127.0.0.1")) }.build()
        val requests = java.util.concurrent.CopyOnWriteArrayList<HttpRequest>()
        val proofArrived = CompletableDeferred<Unit>()
        val releaseProof = CompletableDeferred<Unit>()
        val proofReturned = CompletableDeferred<Unit>()
        val bridge = object : HttpTransport { override suspend fun send(request: HttpRequest): HttpResponse = withContext(Dispatchers.IO + NonCancellable) {
            requests += request
            val isProof = request.url.contains("/installation/identity-proof?")
            if (isProof) { proofArrived.complete(Unit); releaseProof.await() }
            val uri = URI(request.url)
            require(uri.scheme + "://" + uri.rawAuthority == signingOrigin) { "Test fixture refuses another route" }
            val builder = Request.Builder().url("http://fixture.fips:$port" + uri.rawPath + (uri.rawQuery?.let { "?$it" } ?: ""))
            request.headers.forEach { (key, value) -> builder.header(key, value) }
            socket.newCall(builder.method(request.method, request.body?.toRequestBody(null)).build()).execute().use { HttpResponse(it.code, it.body.bytes()).also { if (isProof) proofReturned.complete(Unit) } }
        } }
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(base.cacheDir, "instance-device-${java.util.UUID.randomUUID()}").also { it.mkdirs() }
        val context = object : ContextWrapper(base) {
            override fun getCacheDir() = File(root, "cache").also { it.mkdirs() }
            override fun getNoBackupFilesDir() = File(root, "private").also { it.mkdirs() }
        }
        val identity = IdentityService(File(root, "vault"), Memory())
        val owner = runBlocking { identity.importIdentity(Bech32.encode("nsec", ByteArray(32) { 7 }), "123456").npub!! }
        val origin = TowerOrigin(signingOrigin!!)
        val code = runBlocking {
            assertEquals(200, bridge.send(HttpRequest("POST", origin.url + "/__fresh_core_fixture/owner", mapOf("Content-Type" to "application/json"), jsonObjectOf("owner_npub" to owner).toString().toByteArray())).status)
            val r = bridge.send(HttpRequest("GET", origin.url + "/api/v4/installation/connection-envelope"))
            assertEquals(String(r.body), 200, r.status)
            val body = parseJsonObject(r.body, "fixture code")
            val code = body.string("envelope")!!
            val png = Base64.getDecoder().decode(body.obj("qr")!!.string("png_data_url")!!.substringAfter(','))
            val bitmap = BitmapFactory.decodeByteArray(png, 0, png.size)!!
            try { assertEquals(code, decodeConnectionQr(bitmap)) } finally { bitmap.recycle() }
            code
        }
        lateinit var model: AppModel
        compose.runOnUiThread { model = AppModel(AppEnvironment.Production(context), context, AppSessionDependencies(identity, bridge, object : EventStreamTransport { override suspend fun open(request: HttpRequest): Pair<HttpResponseHead, EventChunks> = error("No streaming needed during setup") }), restoreInteractiveIdentity = false) }
        try {
            compose.waitUntil(15_000) { model.identityState is IdentityState.Unlocked }
            val visible = androidx.compose.runtime.mutableStateOf(true)
            var confirmationJob: Job? = null
            compose.setContent { AmbulandoTheme {
                if (visible.value) ConnectScreen(owner, null, { error("No raw entry") }, connectInstanceQr = { text, mode -> confirmationJob = currentCoroutineContext()[Job]; model.connectInstanceQr(text, mode) }) { error("Wrong route") }
                else androidx.compose.material3.Text("Review closed")
            } }
            compose.onNodeWithTag("connect.origin").performTextInput(code)
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("connect.review").fetchSemanticsNodes().isNotEmpty() }
            if (!origin.isFips) chooseHttpsRouteIfOffered()
            compose.onNodeWithTag("connect.continue").performScrollTo().performClick()
            compose.waitUntil(10_000) { proofArrived.isCompleted }
            compose.runOnIdle { visible.value = false }
            compose.onNodeWithText("Review closed").assertExists()
            releaseProof.complete(Unit)
            compose.waitUntil(10_000) { proofReturned.isCompleted && confirmationJob?.isCompleted == true }
            compose.waitForIdle()
            assertNull(model.coreConnectionFlow)
            assertTrue(runBlocking { model.catalog.reader.connections() }.isEmpty())
            assertFalse(requests.any { it.url.contains("/.well-known/") || it.url.contains("/api/v5/") })
        } finally {
            releaseProof.complete(Unit)
            compose.runOnUiThread { (AppModel::class.java.getDeclaredField("viewModelScope").apply { isAccessible = true }.get(model) as CoroutineScope).cancel() }
            runBlocking { model.runtimes.close() }; model.sharedEngine.close(); model.catalog.close()
            socket.dispatcher.executorService.shutdown(); socket.connectionPool.evictAll()
            root.deleteRecursively()
        }
    }

}
