package studio.otherstuff.ambulando.app

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.*
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import studio.otherstuff.ambulando.core.chat.*
import studio.otherstuff.ambulando.core.crypto.*
import studio.otherstuff.ambulando.core.nostr.Bech32
import studio.otherstuff.ambulando.core.sample.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.*
import java.io.File
import java.io.ByteArrayOutputStream
import java.nio.file.Files

/** Real composer -> storage completion -> mounted bitmap reader. Synthetic Tower; no personal identity/data. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class UploadedImageRefreshTest {
    @get:Rule val compose = createComposeRule()
    private class Memory : VaultSecretStore {
        private var data: ByteArray? = null
        override fun read() = data?.copyOf()
        override fun write(bytes: ByteArray) { data = bytes.copyOf() }
    }
    @Test fun uploadedBytesAreAvailableBeforeLiveMarkdownAndSurviveReopenWithoutDownload() = scenario(true)
    @Test fun mountedImageRefreshesWhenAuthenticatedDownloadFinishes() = scenario(false)

    private fun scenario(localUpload: Boolean) {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val root = Files.createTempDirectory("uploaded-image-refresh").toFile()
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication() as Context) {
            override fun getCacheDir() = File(root, "cache").also { it.mkdirs() }
        }
        val identity = IdentityService(File(root, "vault"), Memory())
        val npub = runBlocking { identity.importIdentity(Bech32.encode("nsec", ByteArray(32) { 29 }), "123456").npub!! }
        val tower = SampleTower(File(root, "tower")).also { it.prepare(npub) }
        val second = SampleTower(File(root, "second"), originUrl = "https://second.sample.invalid").also { it.prepare(npub) }
        val downloadGate = CompletableDeferred<Unit>()
        var downloads = 0
        val transport = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                if (request.url.contains("/storage/") && request.url.endsWith("/content")) {
                    downloads++; downloadGate.await()
                }
                return (if (request.url.startsWith(second.origin.url)) second else tower).send(request)
            }
        }
        lateinit var model: AppModel
        compose.runOnUiThread { model = AppModel(AppEnvironment.Sample(context), context, AppSessionDependencies(identity, transport, tower.events), restoreInteractiveIdentity = false) }
        try {
            compose.waitUntil(30000) { model.active?.validated == true }
            runBlocking { model.sharedEngine.waitUntilIdle() }
            val w = model.workspace!!; val c = model.connection!!
            val bytes = ByteArrayOutputStream().also { out -> Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.GREEN) }.compress(Bitmap.CompressFormat.PNG, 100, out) }.toByteArray()
            val shown = mutableStateOf<String?>(null)
            val mounted = mutableStateOf(true)
            val reading = mutableStateOf(true)
            var cachedAtReplacement = false
            if (localUpload) {
                val target = ChatTarget(c.id, w.id, SampleIds.GENERAL)
                var draft = ""
                val host = object : UploadTokenHost {
                    override val uploadTarget = target
                    override val uploadText get() = draft
                    override fun replaceUploadToken(token: String, replacement: String): Boolean {
                        if (!draft.contains(token)) return false
                        draft = draft.replace(token, replacement)
                        val id = replacement.substringAfter("storage://").substringBefore(')')
                        cachedAtReplacement = model.fileCache().attachment(w.id, id)?.readBytes()?.contentEquals(bytes) == true
                        shown.value = id
                        return true
                    }
                }
                compose.runOnIdle {
                    model.uploads.attach(host)
                    draft = model.uploads.paste(listOf(PastedItem(UploadToken.Kind.IMAGE, read = { bytes })), target, w.appNpub, "message").single()
                }
                compose.waitUntil(10000) { shown.value != null }
                Assert.assertTrue("Uploaded local bytes must be cached before the active draft receives storage Markdown", cachedAtReplacement)
            } else {
                shown.value = runBlocking { TowerAPI(TowerClient(TowerOrigin(c.origin), tower, identity)).store(w.id, w.appNpub, bytes, "image/png", "image.png", null) {} }
            }
            compose.setContent {
                if (mounted.value) shown.value?.let { id ->
                    val bitmap = rememberStoredBitmap(model, id, reading.value, 2048)
                    Text(if (bitmap == null) "Image not cached" else "Image visible")
                }
            }
            if (!localUpload) {
                compose.waitUntil(5000) { downloads > 0 }
                compose.onNodeWithText("Image not cached").assertExists()
                downloadGate.complete(Unit)
            }
            compose.waitUntil(5000) { compose.onAllNodesWithText("Image visible").fetchSemanticsNodes().isNotEmpty() }
            compose.runOnIdle { mounted.value = false }
            compose.waitForIdle()
            compose.runOnIdle { mounted.value = true }
            compose.waitUntil(5000) { compose.onAllNodesWithText("Image visible").fetchSemanticsNodes().isNotEmpty() }
            if (localUpload) {
                Assert.assertEquals("Local upload/reopen must not redownload", 0, downloads)
                val original = model.entries.first { it.id == model.activeBoundaryId }
                runBlocking { model.connect(second.origin.url) }
                compose.waitUntil(10000) { model.entries.any { it.connection.origin == second.origin.url && it.workspace.id == w.id } }
                val foreign = model.entries.first { it.connection.origin == second.origin.url && it.workspace.id == w.id }
                compose.runOnIdle { reading.value = false; model.openWorkspace(foreign) }
                compose.waitUntil(10000) { model.activeBoundaryId == foreign.id }
                compose.waitUntil(5000) { compose.onAllNodesWithText("Image not cached").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("Image visible").assertDoesNotExist()
                Assert.assertNull(model.fileCache().attachment(w.id, shown.value!!))
                // Reading is allowed again once the original workspace is back in front (images are read only while they may be).
                compose.runOnIdle { reading.value = true; model.openWorkspace(original) }
                compose.waitUntil(10000) { model.activeBoundaryId == original.id }
                compose.waitUntil(5000) { compose.onAllNodesWithText("Image visible").fetchSemanticsNodes().isNotEmpty() }
            }
        } finally {
            downloadGate.complete(Unit)
            compose.runOnUiThread { (AppModel::class.java.getDeclaredField("viewModelScope").apply { isAccessible = true }.get(model) as CoroutineScope).cancel() }
            runBlocking { model.runtimes.close() }; model.sharedEngine.close(); model.catalog.close()
            Dispatchers.resetMain(); root.deleteRecursively()
        }
    }
}
