package studio.otherstuff.ambulando.app.integration

import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.AmbulandoApplication
import studio.otherstuff.ambulando.app.AppEnvironment
import studio.otherstuff.ambulando.app.AppModel
import studio.otherstuff.ambulando.app.AppSessionDependencies
import studio.otherstuff.ambulando.app.MainActivity
import studio.otherstuff.ambulando.app.ui.shell.AppSection
import studio.otherstuff.ambulando.core.appdata.AppDataFamily
import studio.otherstuff.ambulando.core.appdata.AppDataRoute
import studio.otherstuff.ambulando.core.chat.PastedItem
import studio.otherstuff.ambulando.core.chat.UploadToken
import studio.otherstuff.ambulando.core.crypto.IdentityService
import studio.otherstuff.ambulando.core.crypto.VaultSecretStore
import studio.otherstuff.ambulando.core.sample.SampleIds
import studio.otherstuff.ambulando.core.sample.SampleTower
import studio.otherstuff.ambulando.core.store.ChatTarget
import studio.otherstuff.ambulando.core.store.OutboxState
import studio.otherstuff.ambulando.core.store.conversations
import studio.otherstuff.ambulando.core.store.enqueueSend
import studio.otherstuff.ambulando.core.store.freezeOutbox
import studio.otherstuff.ambulando.core.store.markOutbox
import studio.otherstuff.ambulando.core.store.outboxItem
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.HttpResponse
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.TowerJson
import studio.otherstuff.ambulando.core.transport.jsonBody
import studio.otherstuff.ambulando.core.transport.string
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * Android device/emulator verification: launches MainActivity with a synthetic App Data fixture
 * that serves 503 and unapproved storage v6, verifies Home shows no yellow error banner, verifies
 * chat send and composer image upload succeed during the hold, and verifies recovery on refresh.
 */
@RunWith(AndroidJUnit4::class)
class AppDataHomeChatRecoveryDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    private enum class CapMode { UNAVAILABLE_503, STORAGE_V6, HEALTHY_GENERIC }

    private fun storageV6Capabilities(readVersion: String): HttpResponse {
        val tables = buildJsonArray {
            add(buildJsonObject {
                put("name", "resource_view_states"); put("profile", "MR")
                put("key_scope", "actor"); put("policy_mode", "owner_only")
                put("binding", buildJsonObject { put("state", "active"); put("verified", true) })
            })
            if (readVersion == "2") {
                add(buildJsonObject {
                    put("name", "file_resource_view_states"); put("profile", "MR")
                    put("key_scope", "actor"); put("policy_mode", "owner_only")
                    put("binding", buildJsonObject { put("state", "active"); put("verified", true) })
                })
            }
        }
        val body = buildJsonObject {
            put("contract", "app-data-v5"); put("app_slug", "ambulando")
            put("manifest_version", readVersion)
            put("manifest_sha256", if (readVersion == "2") "a1372dc90a9ed00d504ca2f10c523891851beab08f3e412bf9bdfad08464c2bf" else "2aa33c758776e0cbf3c77a102ea17495b07646085f37901ce30e0a67aec9fe91")
            put("storage_manifest_version", "6")
            put("storage_manifest_sha256", "687eda7ca74f4dc323fb5510400b199b7c4d39afc58ce043bd33050fa91e724c")
            put("read_profile", buildJsonObject { put("version", readVersion); put("verified", true) })
            put("ready", true); put("tables", tables)
        }
        return HttpResponse(200, jsonBody(body), mapOf("Content-Type" to "application/json"))
    }

    @Test fun homeChatAndUploadStayUsableDuringAppDataFailureAndRecover() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as AmbulandoApplication
        val root = File(app.cacheDir, "appdata-device-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(app) { override fun getCacheDir() = root }
        val environment = AppEnvironment.Sample(context)
        var vaultKey: ByteArray? = null
        val identity = IdentityService(File(root, "identity/vault").also { it.parentFile!!.mkdirs() }, object : VaultSecretStore {
            override fun read() = vaultKey
            override fun write(data: ByteArray) { vaultKey = data.copyOf() }
        })
        val signer = runBlocking { identity.createIdentity("123456").npub!! }
        val sources = SampleTower(File(root, "sources")).also { it.prepare(signer) }
        val generic = GenericInboxFixture(sources, signer)
        val capMode = AtomicReference(CapMode.UNAVAILABLE_503)
        val transport = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                val path = URI(request.url).path
                if (path == "/.well-known/nstack.json") {
                    val original = sources.send(request)
                    val descriptor = TowerJson.parseToJsonElement(original.body.decodeToString()).jsonObject
                    val services = descriptor["services"]!!.jsonArray.map { raw ->
                        val s = raw.jsonObject
                        if (s.string("kind") != "tower") raw
                        else JsonObject(s + ("capabilities" to JsonArray((s["capabilities"] as? JsonArray ?: JsonArray(emptyList())) + JsonPrimitive("app-data.v5"))))
                    }
                    return HttpResponse(200, JsonObject(descriptor + ("services" to JsonArray(services))).toString().toByteArray())
                }
                if (path.startsWith("/api/v5/") && path.endsWith("/capabilities")) {
                    return when (capMode.get()!!) {
                        CapMode.UNAVAILABLE_503 -> HttpResponse(503, """{"code":"app_data_unavailable"}""".toByteArray(), mapOf("Content-Type" to "application/json"))
                        CapMode.STORAGE_V6 -> storageV6Capabilities(request.header("x-nstack-app-data-manifest-version") ?: "1")
                        CapMode.HEALTHY_GENERIC -> generic.send(request)
                    }
                }
                return generic.send(request)
            }
        }
        lateinit var model: AppModel
        @Suppress("UNCHECKED_CAST")
        val models = AmbulandoApplication::class.java.getDeclaredField("models").apply { isAccessible = true }.get(app) as MutableMap<Boolean, AppModel>
        val previous = models[true]
        instrumentation.runOnMainSync {
            model = AppModel(environment, app, AppSessionDependencies(identity, transport, sources.events), restoreInteractiveIdentity = false)
            models[true] = model
        }
        try {
            ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java).putExtra(AppEnvironment.SAMPLE_EXTRA, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)).use {
                compose.waitUntil(30_000) { model.workspaces.any { it.id == SampleIds.STUDIO } }
                compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == SampleIds.STUDIO }) }
                compose.waitUntil(30_000) { model.active?.validated == true && model.active?.canSend == true }
                compose.runOnIdle { model.refresh(force = true) }
                compose.waitForIdle()
                runBlocking { model.sharedEngine.waitUntilIdle() }

                // Home must NOT display the yellow App Data banner while App Data /capabilities returns 503.
                compose.onNodeWithText("Stored content is available. Update failed", substring = true).assertDoesNotExist()
                assertEquals(emptyMap<String, String>(), model.active!!.engine.status.value.errors)

                // Open a real chat conversation, upload an image and send a message during App Data 503.
                compose.runOnIdle { model.selectContext(SampleIds.SCOPE_AMBULANDO, SampleIds.GENERAL); model.section = AppSection.CHAT }
                compose.waitUntil(20_000) { compose.onAllNodesWithTag("chat.inbox").fetchSemanticsNodes().isNotEmpty() }
                val row = runBlocking { model.store.reader.conversations(SampleIds.STUDIO, setOf(SampleIds.GENERAL), model.connection!!.signerNpub).first() }
                compose.onNodeWithTag("chat.inbox.rows").performScrollToNode(hasTestTag("chat.inbox.row.${row.id}"))
                compose.onNodeWithTag("chat.inbox.row.${row.id}").performClick()
                compose.waitUntil(20_000) { compose.onAllNodes(hasTestTag("chat.composer") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }

                val bytes = ByteArrayOutputStream().also { out ->
                    Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.GREEN) }.compress(Bitmap.CompressFormat.PNG, 100, out)
                }.toByteArray()
                val target = ChatTarget(model.connection!!.id, SampleIds.STUDIO, SampleIds.GENERAL, row.threadId)
                val releaseUpload = CompletableDeferred<Unit>()
                var token = ""
                compose.runOnIdle {
                    token = model.uploads.paste(
                        listOf(PastedItem(UploadToken.Kind.IMAGE, read = { runBlocking { releaseUpload.await() }; bytes })),
                        target,
                        model.workspace!!.appNpub,
                        "message",
                    ).single()
                }
                compose.onNodeWithTag("chat.composer").performTextReplacement("Sent during App Data 503 $token")
                compose.waitForIdle()
                releaseUpload.complete(Unit)
                compose.waitUntil(15_000) {
                    compose.onNodeWithTag("chat.composer").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.EditableText].text.contains("storage://")
                }
                val text = compose.onNodeWithTag("chat.composer").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.EditableText].text
                val uploadedId = text.substringAfter("storage://").substringBefore(')')
                compose.onNodeWithTag("chat.send").performClick()
                compose.waitUntil(15_000) { compose.onAllNodesWithTag("image.stored.$uploadedId").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("Stored content is available. Update failed", substring = true).assertDoesNotExist()

                // Switch to an unapproved newer storage manifest (v6) and refresh Home: still no banner!
                capMode.set(CapMode.STORAGE_V6)
                compose.runOnIdle { model.refresh(force = true) }
                compose.waitForIdle()
                runBlocking { model.sharedEngine.waitUntilIdle() }
                compose.onNodeWithText("Stored content is available. Update failed", substring = true).assertDoesNotExist()
                assertEquals(emptyMap<String, String>(), model.active!!.engine.status.value.errors)

                // Finally recover to healthy profile 2 generic App Data and refresh -> routes resolve to GENERIC!
                capMode.set(CapMode.HEALTHY_GENERIC)
                compose.runOnIdle { model.refresh(force = true) }
                compose.waitUntil(20_000) {
                    model.active?.appData?.route(AppDataFamily.RESOURCE_VIEW_STATE, SampleIds.STUDIO, model.workspace!!.appNpub) == AppDataRoute.GENERIC
                }
                compose.onNodeWithText("Stored content is available. Update failed", substring = true).assertDoesNotExist()
                assertEquals(emptyMap<String, String>(), model.active!!.engine.status.value.errors)

                // Verify Avatar -> Advanced -> See queue on device: remove a stalled send and confirm clean empty state.
                val stalled = runBlocking {
                    val rt = model.active!!
                    val c = model.connection!!
                    val w = model.workspace!!
                    val item = rt.store.writer.enqueueSend(target, c.origin, c.signerNpub, w.appNpub, "Device queue check", emptyList())
                    rt.store.writer.freezeOutbox(item.id, byteArrayOf(7, 8, 9))
                    rt.store.writer.markOutbox(item.id, OutboxState.FAILED, error = "Rejected for test")
                    item
                }
                compose.runOnIdle { model.selectContext(null, null); model.section = AppSection.HOME }
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("settings", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
                compose.onAllNodesWithTag("settings", useUnmergedTree = true).onFirst().performClick()
                compose.onNodeWithText("App Settings").performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("settings.page.Advanced").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("settings.page.Advanced").performScrollTo().performClick()
                compose.onNodeWithTag("settings.advanced.queue").performClick()
                compose.waitUntil(10_000) {
                    compose.onAllNodesWithTag("queue.item.outbox:${stalled.id}").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag("queue.item.outbox:${stalled.id}.remove").performScrollTo().performClick()
                compose.onNodeWithText("may already have been delivered", substring = true).assertExists()
                compose.onNodeWithTag("queue.confirmRemove").performClick()
                compose.waitUntil(10_000) {
                    compose.onAllNodesWithTag("queue.empty").fetchSemanticsNodes().isNotEmpty()
                }
                assertNull(runBlocking { model.active!!.store.reader.outboxItem(stalled.id) })
            }
        } finally {
            instrumentation.runOnMainSync { if (previous != null) models[true] = previous else models.remove(true) }
            runBlocking { model.runtimes.close(); model.sharedEngine.close(); model.catalog.close() }
            root.deleteRecursively()
        }
    }
}
