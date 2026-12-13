package studio.otherstuff.ambulando.app

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import studio.otherstuff.ambulando.core.chat.catchUpChannel
import studio.otherstuff.ambulando.core.crypto.IdentityService
import studio.otherstuff.ambulando.core.crypto.VaultSecretStore
import studio.otherstuff.ambulando.core.docs.DocumentBody
import studio.otherstuff.ambulando.core.e1.E1Vault
import studio.otherstuff.ambulando.core.e1.E1WorkspaceTransport
import studio.otherstuff.ambulando.core.e1.previewE1Invite
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.sync.SyncPriority
import studio.otherstuff.ambulando.core.sync.refreshDocs
import studio.otherstuff.ambulando.core.sync.refreshTasks
import studio.otherstuff.ambulando.core.transport.EventStreamTransport
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.HttpResponse
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.OkHttpTransport

/**
 * Opt-in read-only hosted check using a disposable open invitation file supplied via `E1_HOSTED_INVITE_FILE`.
 * Never prints or logs the invitation, creates a fresh synthetic identity, and performs ZERO server writes
 * beyond the single invite redemption itself.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TestForkHostedReadOnlyTest {
    private class MemoryVaultSecret : VaultSecretStore {
        private var data: ByteArray? = null
        override fun read(): ByteArray? = data?.copyOf()
        override fun write(data: ByteArray) { this.data = data.copyOf() }
    }

    private class MemoryE1Vault : E1Vault {
        private var data: ByteArray? = null
        override fun read(): ByteArray? = data?.copyOf()
        override fun write(bytes: ByteArray) { data = bytes.copyOf() }
        override fun delete() { data?.fill(0); data = null }
    }

    @Test
    fun joinHostedEncryptedPilotReadOnlyViaOrdinaryAppModelAndSqlite() = runBlocking {
        val invitePath = System.getenv("E1_HOSTED_INVITE_FILE")
        assumeTrue("Opt-in hosted test only", BuildConfig.TEST_FORK && !invitePath.isNullOrBlank())
        val inviteFile = File(invitePath!!)
        assertTrue("Invite file missing", inviteFile.isFile)
        val inviteText = inviteFile.readText().trim()
        assertTrue("Invite file empty", inviteText.isNotEmpty())

        // Validate invite locally BEFORE making any network call so a one-use invite is never wasted.
        val explicitOrigin = System.getenv("E1_HOSTED_ORIGIN")?.trim()?.takeIf { it.isNotEmpty() }
        val preview = previewE1Invite(inviteText, explicitOrigin)
        val resolvedOrigin = preview.origin
        assertNotNull("Invitation has no origin and E1_HOSTED_ORIGIN is unset", resolvedOrigin)
        println("Hosted preview OK: workspace=${preview.workspaceId} origin=$resolvedOrigin open=${preview.isOpenCode}")

        val context = ApplicationProvider.getApplicationContext<Context>()
        context.noBackupFilesDir.listFiles()?.forEach { it.deleteRecursively() }
        val env = AppEnvironment.Production(context)
        val identity = IdentityService(File(env.baseDir, "synthetic-hosted.vault"), MemoryVaultSecret())
        identity.createIdentity("583164")

        // Guarded read-only wrapper: permits ONLY invite redeem + GET/HEAD reads; blocks any accidental server mutation!
        val rawHttp = OkHttpTransport()
        val readOnlyTransport = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                val method = request.method.uppercase()
                val isRedeem = method == "POST" && request.url.contains("/encryption/invite-anchors/") && request.url.endsWith("/redeem")
                if (method != "GET" && method != "HEAD" && !isRedeem) {
                    throw IllegalStateException("Read-only hosted check refused mutation $method")
                }
                return rawHttp.send(request)
            }
        }
        val vaults = mutableMapOf<String, E1Vault>()
        val deps = AppSessionDependencies(
            identity = identity,
            transport = readOnlyTransport,
            streams = object : EventStreamTransport {
                override suspend fun open(request: HttpRequest) = throw java.io.IOException("SSE skipped in JVM hosted read-only check")
            },
            e1Vault = { b -> vaults.getOrPut(b.id) { MemoryE1Vault() } },
        )
        val model = AppModel(env, context, deps, restoreInteractiveIdentity = false)
        try {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            kotlinx.coroutines.delay(50)
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            model.joinEncryptedInvite(inviteText, resolvedOrigin)
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            val entry = model.entries.single { it.workspace.id == preview.workspaceId }
            val rt = requireNotNull(entry.runtime) { "Encrypted runtime did not start" }
            assertNotNull("Expected E1 session on encrypted workspace", rt.e1Session)
            rt.awaitStarted()
            model.runtimes.waitUntilIdle()

            val scopes = rt.store.reader.scopes(preview.workspaceId)
            val channels = rt.store.reader.channels(preview.workspaceId)
            assertTrue("Expected at least one scope in ordinary SQLite", scopes.isNotEmpty())
            assertTrue("Expected at least one channel in ordinary SQLite", channels.isNotEmpty())

            // Explicitly catch up every channel's messages, tasks, and docs (incl. doc titles + S3 bodies) into ordinary SQLite!
            for (ch in channels) {
                rt.sync.catchUpChannel(entry.connection, entry.workspace, ch.id, SyncPriority.USER, force = true)
            }
            rt.sync.refreshTasks(entry.connection, entry.workspace, priority = SyncPriority.USER, force = true)
            rt.sync.refreshDocs(entry.connection, entry.workspace, priority = SyncPriority.USER, force = true)
            model.runtimes.waitUntilIdle()

            val allMessages = channels.flatMap { ch -> rt.store.reader.latestMessages(preview.workspaceId, ch.id, 200) }
            val allTasks = rt.store.reader.tasks(preview.workspaceId, limit = 500)
            val allDocs = rt.store.reader.docs(preview.workspaceId, limit = 500)

            val decryptedMessages = allMessages.filter { !it.deleted && it.body.isNotBlank() && it.body != E1WorkspaceTransport.NOTICE_UNVERIFIED_MESSAGE && it.body != E1WorkspaceTransport.NOTICE_MISSING_KEY_MESSAGE }
            val decryptedTasks = allTasks.filter { it.title.isNotBlank() && it.title != E1WorkspaceTransport.NOTICE_UNVERIFIED_TASK && it.title != E1WorkspaceTransport.NOTICE_MISSING_KEY_TASK }
            val decryptedDocs = allDocs.filter { it.title.isNotBlank() && it.title != E1WorkspaceTransport.NOTICE_UNVERIFIED_DOC && it.title != E1WorkspaceTransport.NOTICE_MISSING_KEY_DOC && it.title != E1WorkspaceTransport.NOTICE_UNAVAILABLE_DOC }
            val cachedDocBodies = decryptedDocs.mapNotNull { d -> rt.store.reader.docBody(preview.workspaceId, d.id)?.let { d to it } }

            println("Hosted ordinary SQLite counts: scopes=${scopes.size} channels=${channels.size} msgs=${allMessages.size} (decrypted=${decryptedMessages.size}) tasks=${allTasks.size} (decrypted=${decryptedTasks.size}) docs=${allDocs.size} (decrypted=${decryptedDocs.size}, bodiesPreCachedBeforeOpen=${cachedDocBodies.size})")
            println("Held epochs=${rt.e1Session!!.pinnedPolicyId()?.take(8)} canSend=${rt.canSend} validationIssue=${rt.validationIssue.value}")

            assertTrue("Expected decrypted messages in ordinary SQLite", decryptedMessages.isNotEmpty())
            assertTrue("Expected decrypted tasks in ordinary SQLite", decryptedTasks.isNotEmpty())
            assertTrue("Expected decrypted doc titles in ordinary SQLite BEFORE opening any doc", decryptedDocs.isNotEmpty())
            assertEquals("Expected every decrypted doc to have verified S3 body cached in SQLite before open", decryptedDocs.size, cachedDocBodies.size)
            for ((doc, body) in cachedDocBodies) {
                assertTrue("Doc body should parse cleanly", DocumentBody(body.bytes, body.contentType).markdown.isNotEmpty() || body.bytes.isNotEmpty())
                assertNotEquals("[encrypted]", doc.title)
            }
            // Verify write gate opened cleanly after verified join + catchUp (even though our test transport blocks mutations).
            assertTrue("Expected write gate open after verified join and governance catch-up", rt.canSend)
            assertNull("Expected no validation issue", rt.validationIssue.value)
        } finally {
            model.runtimes.close()
            context.noBackupFilesDir.listFiles()?.forEach { it.deleteRecursively() }
        }
    }
}
