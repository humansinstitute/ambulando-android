package studio.otherstuff.ambulando.core.chat

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.appdata.FreshCoreMessagingContext
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.store.ChatTarget
import studio.otherstuff.ambulando.core.store.ConnectionRecord
import studio.otherstuff.ambulando.core.support.*
import studio.otherstuff.ambulando.core.sync.SyncEngine
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import java.io.File

class ComposerUploadTransferTest {
    @Test fun scheduledPasteCarriesOriginalChannelAndDurableAttachmentThroughEveryStorageStep() = runBlocking {
        val identity = makeIdentity()
        val connection = ConnectionRecord.create(TowerOrigin(Fixtures.ORIGIN), TestKeys.NPUB, TestKeys.syntheticNpub(0x22))
        val target = ChatTarget(connection.id, Fixtures.WORKSPACE_ID, Fixtures.CHANNEL_1)
        val attachment = "00000000-0000-4000-8000-000000000123"
        val objectId = "00000000-0000-4000-8000-000000000124"
        val bytes = "pasted file".toByteArray()
        val sha = Sha256Hex.of(bytes)
        val boundary = WorkspaceBoundary(connection.origin, connection.signerNpub, Fixtures.APP_NPUB, target.workspaceId)
        var complete = false
        val steps = mutableListOf<String>()
        val transport = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                // The fresh workspace adapter requires this authority context. The scheduler runs on its own scope.
                val context = currentCoroutineContext()[FreshCoreMessagingContext]
                if (context == null) return HttpResponse(501, jsonBody(jsonObjectOf("code" to "fresh_messaging_object_context_required")))
                assertEquals(boundary, context.boundary)
                assertEquals(target.channelId, context.channelId)
                assertEquals(attachment, context.attachmentId)
                val event = decodeAuthorization(request)
                assertTrue(event.tags.contains(listOf("u", request.url)))
                assertTrue(event.tags.contains(listOf("method", request.method)))
                request.body?.let { assertTrue(event.tags.contains(listOf("payload", Sha256Hex.of(it)))) }
                steps += request.method
                val value = when {
                    request.url.endsWith("/prepare") -> jsonObjectOf("object_id" to objectId, "is_public" to false, "upload_url" to "${connection.origin}/api/v4/storage/$objectId")
                    request.method == "PUT" -> jsonObjectOf("ok" to true)
                    request.url.endsWith("/complete") -> { complete = true; jsonObjectOf("completed_at" to "2026-12-08T00:00:00Z") }
                    else -> jsonObjectOf("object_id" to objectId, "is_public" to false, "sha256_hex" to sha, "size_bytes" to bytes.size, "completed_at" to if (complete) "2026-12-08T00:00:00Z" else null)
                }
                return HttpResponse(200, jsonBody(value))
            }
        }
        val engine = SyncEngine()
        val staged = File(tempDir(), "paste").also { it.writeBytes(bytes) }
        var saved: PreparedObject? = null
        try {
            val job = ComposerUploadJob(attachment, target, Fixtures.APP_NPUB, staged, "text/plain", "paste.txt", sha, null) { saved = it }
            val result = ComposerUploadTransfer(engine, identity, transport).upload(job, connection)
            assertEquals(objectId, result)
            assertEquals(objectId, saved?.objectId)
            assertEquals(listOf("POST", "GET", "PUT", "POST", "GET"), steps)
        } finally { engine.close(); staged.parentFile.deleteRecursively() }
    }
}
