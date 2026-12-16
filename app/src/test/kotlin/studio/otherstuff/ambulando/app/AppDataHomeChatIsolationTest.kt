package studio.otherstuff.ambulando.app

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import studio.otherstuff.ambulando.core.appdata.AppDataFamily
import studio.otherstuff.ambulando.core.appdata.AppDataRoute
import studio.otherstuff.ambulando.core.chat.PastedItem
import studio.otherstuff.ambulando.core.chat.UploadToken
import studio.otherstuff.ambulando.core.chat.UploadTokenHost
import studio.otherstuff.ambulando.core.crypto.IdentityService
import studio.otherstuff.ambulando.core.crypto.VaultSecretStore
import studio.otherstuff.ambulando.core.nostr.Bech32
import studio.otherstuff.ambulando.core.sample.SampleIds
import studio.otherstuff.ambulando.core.sample.SampleTower
import studio.otherstuff.ambulando.core.store.ChatTarget
import studio.otherstuff.ambulando.core.store.WriteIntent
import studio.otherstuff.ambulando.core.store.WriteKind
import studio.otherstuff.ambulando.core.store.outbox
import studio.otherstuff.ambulando.core.store.sentMessage
import studio.otherstuff.ambulando.core.surfaces.refreshPins
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.HttpResponse
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.TowerJson
import studio.otherstuff.ambulando.core.transport.jsonBody
import studio.otherstuff.ambulando.core.transport.string
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/**
 * AppModel-level verification of Home refresh, chat sends (ordered with drafts), and composer image
 * uploads during both App Data 503 failure and unapproved newer storage manifests (v6), plus manual
 * Home refresh recovery once App Data becomes healthy.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class AppDataHomeChatIsolationTest {
    @get:Rule val compose = createComposeRule()

    private class MemoryVault : VaultSecretStore {
        private var stored: ByteArray? = null
        override fun read() = stored?.copyOf()
        override fun write(data: ByteArray) { stored = data.copyOf() }
    }

    private enum class Mode { UNAVAILABLE_503, STORAGE_V6, HEALTHY_NOT_INSTALLED }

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
            put("contract", "app-data-v5")
            put("app_slug", "ambulando")
            put("manifest_version", readVersion)
            put("manifest_sha256", if (readVersion == "2") "a1372dc90a9ed00d504ca2f10c523891851beab08f3e412bf9bdfad08464c2bf" else "2aa33c758776e0cbf3c77a102ea17495b07646085f37901ce30e0a67aec9fe91")
            put("storage_manifest_version", "6")
            put("storage_manifest_sha256", "687eda7ca74f4dc323fb5510400b199b7c4d39afc58ce043bd33050fa91e724c")
            put("read_profile", buildJsonObject { put("version", readVersion); put("verified", true) })
            put("ready", true)
            put("tables", tables)
        }
        return HttpResponse(200, jsonBody(body), mapOf("Content-Type" to "application/json"))
    }

    @Test fun homeRefreshChatAndUploadWorkDuring503AndRecoverOnRefresh() = runScenario(Mode.UNAVAILABLE_503)

    @Test fun homeRefreshChatAndUploadWorkDuringUnapprovedStorageV6() = runScenario(Mode.STORAGE_V6)

    private fun runScenario(initialMode: Mode) {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val root = Files.createTempDirectory("appdata-home-chat").toFile()
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication() as Context) {
            override fun getCacheDir() = File(root, "cache").also { it.mkdirs() }
        }
        val identity = IdentityService(File(root, "vault"), MemoryVault())
        val npub = runBlocking { identity.importIdentity(Bech32.encode("nsec", ByteArray(32) { 41 }), "123456").npub!! }
        val tower = SampleTower(File(root, "tower")).also { it.prepare(npub) }
        val mode = AtomicReference(initialMode)
        val typedPinWrites = CopyOnWriteArrayList<String>()
        val transport = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                val path = URI(request.url).path
                if (path == "/.well-known/nstack.json") {
                    val original = tower.send(request)
                    val descriptor = TowerJson.parseToJsonElement(original.body.decodeToString()).jsonObject
                    val services = descriptor["services"]!!.jsonArray.map { raw ->
                        val s = raw.jsonObject
                        if (s.string("kind") != "tower") raw
                        else JsonObject(s + ("capabilities" to JsonArray((s["capabilities"] as? JsonArray ?: JsonArray(emptyList())) + JsonPrimitive("app-data.v5"))))
                    }
                    return HttpResponse(200, JsonObject(descriptor + ("services" to JsonArray(services))).toString().toByteArray())
                }
                if (path.startsWith("/api/v5/") && path.endsWith("/capabilities")) {
                    return when (mode.get()!!) {
                        Mode.UNAVAILABLE_503 -> HttpResponse(503, """{"code":"app_data_unavailable"}""".toByteArray(), mapOf("Content-Type" to "application/json"))
                        Mode.STORAGE_V6 -> storageV6Capabilities(request.header("x-nstack-app-data-manifest-version") ?: "1")
                        Mode.HEALTHY_NOT_INSTALLED -> HttpResponse(404, """{"code":"not_installed"}""".toByteArray(), mapOf("Content-Type" to "application/json"))
                    }
                }
                if (path.contains("/me/pins/")) typedPinWrites.add(path)
                return tower.send(request)
            }
        }
        lateinit var model: AppModel
        compose.runOnUiThread {
            model = AppModel(AppEnvironment.Sample(context), context, AppSessionDependencies(identity, transport, tower.events), restoreInteractiveIdentity = false)
        }
        try {
            compose.waitUntil(30_000) { model.workspaces.any { it.id == SampleIds.STUDIO } }
            compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == SampleIds.STUDIO }) }
            compose.waitUntil(30_000) { model.workspace?.id == SampleIds.STUDIO && model.active?.validated == true && model.active?.canSend == true }
            val rt = model.active!!
            val c = model.connection!!
            val w = model.workspace!!

            // Home refresh (including pins, inbox, workspace/directory) must raise zero yellow error banners.
            compose.runOnIdle { model.refresh(force = true) }
            runBlocking { rt.sync.refreshPins(c, w, force = true) }
            runBlocking { model.sharedEngine.waitUntilIdle() }
            assertEquals("Home sync errors must stay empty during App Data hold", emptyMap<String, String>(), rt.engine.status.value.errors)
            assertNull(rt.validationIssue.value)
            assertTrue("write gate must remain open", rt.canSend)

            // Composer image upload succeeds during App Data hold.
            val pngBytes = ByteArrayOutputStream().also { out ->
                Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.BLUE) }.compress(Bitmap.CompressFormat.PNG, 100, out)
            }.toByteArray()
            val target = ChatTarget(c.id, w.id, SampleIds.GENERAL)
            var draft = ""
            var uploadedMarkdown: String? = null
            val host = object : UploadTokenHost {
                override val uploadTarget = target
                override val uploadText get() = draft
                override fun replaceUploadToken(token: String, replacement: String): Boolean {
                    if (!draft.contains(token)) return false
                    draft = draft.replace(token, replacement)
                    uploadedMarkdown = replacement
                    return true
                }
            }
            compose.runOnIdle {
                model.uploads.attach(host)
                draft = model.uploads.paste(listOf(PastedItem(UploadToken.Kind.IMAGE, read = { pngBytes })), target, w.appNpub, "message").single()
            }
            compose.waitUntil(15_000) { uploadedMarkdown?.contains("storage://") == true }

            // Ordered chat sends deliver through the outbox while App Data is held.
            var firstId: String? = null
            var secondId: String? = null
            var sendErr: Exception? = null
            compose.runOnIdle {
                model.send(target, "First message during App Data hold $uploadedMarkdown", c, w, sendFailed = { sendErr = it }, enqueued = { firstId = it }, accepted = {})
            }
            compose.waitUntil(15_000) {
                val id = firstId
                id != null && runBlocking { rt.store.reader.sentMessage(w.id, id) != null }
            }
            assertNull(sendErr)
            compose.runOnIdle {
                model.send(target, "Second ordered message", c, w, sendFailed = { sendErr = it }, enqueued = { secondId = it }, accepted = {})
            }
            compose.waitUntil(15_000) {
                val id = secondId
                id != null && runBlocking { rt.store.reader.sentMessage(w.id, id) != null }
            }
            assertNull(sendErr)
            assertEquals(emptyMap<String, String>(), rt.engine.status.value.errors)

            if (initialMode == Mode.UNAVAILABLE_503) {
                // Pin write stays held with zero typed fallback during 503, then recovers on manual Home refresh.
                runBlocking {
                    rt.writes.submit(WriteIntent(WriteKind.PIN_SET, SampleIds.GENERAL, buildJsonObject {
                        put("resource_type", "channel"); put("pinned", true); put("expected_row_version", 0); put("mutation_id", "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
                    }), c, w)
                }
                assertTrue("held pin must not use typed route during 503", typedPinWrites.isEmpty())
                mode.set(Mode.HEALTHY_NOT_INSTALLED)
                compose.runOnIdle { model.refresh(force = true) }
                compose.waitUntil(20_000) { rt.appData.route(AppDataFamily.PERSONAL_PIN, w.id, w.appNpub) == AppDataRoute.TYPED && typedPinWrites.isNotEmpty() }
                assertEquals(emptyMap<String, String>(), rt.engine.status.value.errors)
            }
        } finally {
            compose.runOnUiThread {
                (AppModel::class.java.getDeclaredField("viewModelScope").apply { isAccessible = true }.get(model) as CoroutineScope).cancel()
            }
            runBlocking { model.runtimes.close() }
            model.sharedEngine.close()
            model.catalog.close()
            Dispatchers.resetMain()
            root.deleteRecursively()
        }
    }
}
