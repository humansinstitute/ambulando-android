package studio.otherstuff.ambulando.core.chat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.sample.SampleIds
import studio.otherstuff.ambulando.core.sample.SampleTower
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.support.*
import studio.otherstuff.ambulando.core.sync.SyncEngine
import studio.otherstuff.ambulando.core.sync.WorkspaceSync
import studio.otherstuff.ambulando.core.transport.HttpResponse
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.parseJsonObjectOrNull
import studio.otherstuff.ambulando.core.transport.string
import java.io.File

/** Staged text attachments through the durable draft, the outbox and a synthetic Tower. */
class TextAttachmentOutboxTest {
    @Test fun inaccessibleActorRetriesOnceWithoutRoutingAndCanBeDiscarded() = runBlocking {
        withRig { r, c, w, target ->
            val actor = Mention(MentionType.AGENT, "npub1example", "nstack")
            val body = "hello ${actor.token} @[File](mention:file:abc)"
            val error = """{"code":"validation_error","details":{"fields":[{"path":"metadata.mentions","code":"inaccessible_actor"}]}}"""
            val plain = OutboxRequest.plainMentionBody(body, listOf(actor), error.toByteArray())!!
            assertEquals("hello @nstack @[File](mention:file:abc)", plain)
            assertNull(OutboxRequest.plainMentionBody(body, listOf(actor, Mention(MentionType.PERSON, "other", "Bob")), error.toByteArray()))
            assertNull(OutboxRequest.plainMentionBody(body, listOf(actor), error.replace("inaccessible_actor", "unknown_actor").toByteArray()))
            val writer = r.store.writer
            val id = writer.enqueueSend(target, c.origin, c.signerNpub, w.appNpub, body, listOf(actor)).id
            val request = byteArrayOf(1)
            assertTrue(writer.freezeOutbox(id, request))
            assertTrue(writer.claimOutboxSend(id, request))
            assertFalse(writer.retryAsPlainMention(id, byteArrayOf(2), plain))
            assertTrue(writer.retryAsPlainMention(id, request, plain))
            assertFalse(writer.retryAsPlainMention(id, request, plain))
            val retry = r.store.reader.outboxItem(id)!!
            assertEquals(plain, retry.body)
            assertTrue(retry.mentions.isEmpty())
            assertNull(retry.request)
            assertEquals("1", r.store.reader.state("outbox-no-inherit:$id"))
            assertTrue(writer.freezeOutbox(id, request))
            writer.markOutbox(id, OutboxState.FAILED, 400, "validation_error")
            assertTrue(writer.discardOutbox(id, false, request) is OutboxRemoval.Removed)
            assertNull(r.store.reader.outboxItem(id))
            assertNull(r.store.reader.state("outbox-no-inherit:$id"))
        }
    }

    @Test fun rejectedActorResignsWithSameRequestIdAndPlainBody() = runBlocking {
        withRig { r, c, w, target ->
            val actor = Mention(MentionType.AGENT, TestKeys.NPUB, "nstack")
            val person = Mention(MentionType.PERSON, "other", "Bob")
            val body = "${actor.token} and ${person.token} @[Doc](mention:doc:abc)"
            val row = r.store.writer.enqueueSend(target, c.origin, c.signerNpub, w.appNpub, body, listOf(actor, person))
            val posts = mutableListOf<kotlinx.serialization.json.JsonObject>()
            val transport = object : HttpTransport {
                override suspend fun send(request: HttpRequest): HttpResponse {
                    if (request.method == "POST" && java.net.URI(request.url).path.endsWith("/messages")) {
                        posts += checkNotNull(parseJsonObjectOrNull(request.body!!))
                        if (posts.size == 1) return HttpResponse(400,
                            """{"code":"validation_error","details":{"fields":[{"path":"metadata.mentions","code":"inaccessible_actor"}]}}""".toByteArray())
                    }
                    return r.tower.send(request)
                }
            }
            OutboxSender(r.store, r.engine, r.sender.identity, transport).kick(c)
            withTimeout(15_000) { r.engine.waitUntilIdle() }
            assertEquals(listOf(row.id, row.id), posts.map { it.string("client_request_id") })
            assertNotNull(posts.first()["mentions"])
            assertNull(posts.last()["mentions"])
            assertEquals("@nstack and @Bob @[Doc](mention:doc:abc)", posts.last().string("body"))
            assertNull(r.store.reader.outboxItem(row.id))
        }
    }

    private class Rig(val store: LocalStore, val engine: SyncEngine, val sender: OutboxSender, val sync: WorkspaceSync, val tower: SampleTower,
        val uploadContexts: MutableList<studio.otherstuff.ambulando.core.appdata.FreshCoreMessagingContext>)

    private suspend fun <T> withRig(directory: File = tempDir(), staging: File = tempDir(), body: suspend (Rig, studio.otherstuff.ambulando.core.store.ConnectionRecord, studio.otherstuff.ambulando.core.transport.WorkspaceRecord, ChatTarget) -> T): T {
        val identity = makeIdentity()
        val tower = SampleTower(tempDir()).also { it.prepare(TestKeys.NPUB) }
        val engine = SyncEngine()
        val store = LocalStore(directory)
        try {
            val sync = WorkspaceSync(store, engine, identity, tower)
            val connection = sync.connect(tower.origin)
            sync.discover(connection)
            withTimeout(15_000) { engine.waitUntilIdle() }
            val workspace = store.reader.workspaces(connection.id).first { it.id == SampleIds.STUDIO }
            val contexts=java.util.Collections.synchronizedList(mutableListOf<studio.otherstuff.ambulando.core.appdata.FreshCoreMessagingContext>())
            val observed=object: studio.otherstuff.ambulando.core.transport.HttpTransport {
                override suspend fun send(request: studio.otherstuff.ambulando.core.transport.HttpRequest): studio.otherstuff.ambulando.core.transport.HttpResponse {
                    val path=java.net.URI(request.url).path
                    if(path.endsWith("/storage/prepare") || path.startsWith("/api/v4/storage/")) {
                        contexts+=checkNotNull(kotlinx.coroutines.currentCoroutineContext()[studio.otherstuff.ambulando.core.appdata.FreshCoreMessagingContext]) { "Native outbox upload lost durable attachment context" }
                    }
                    return tower.send(request)
                }
            }
            val sender = OutboxSender(store, engine, identity, observed, staging)
            return body(Rig(store, engine, sender, sync, tower,contexts), connection, workspace, ChatTarget(connection.id, workspace.id, SampleIds.GENERAL))
        } finally { engine.cancelAll(); engine.close(); store.close() }
    }

    @Test fun draftAttachmentsAreDurableAndTextSavesNeverTouchThem() = runBlocking {
        val directory = tempDir(); val staging = tempDir()
        withRig(directory, staging) { r, _, _, target ->
            val a = r.sender.stageText("pasted\r\ntext", "Pasted text.txt", "paste")
            r.store.writer.setDraftAttachments(target, listOf(a))
            r.store.writer.saveDraft(target, Draft("hello", emptyList()))
            r.store.writer.saveDraft(target, Draft("", emptyList()))     // clearing the text must keep the attachment
            val draft = r.store.reader.draft(target)!!
            assertEquals(listOf(a), draft.attachments)
            assertEquals("pasted\r\ntext", r.sender.readStagedText(draft.attachments[0]))
            // Removing the last attachment with no text removes the draft row.
            r.store.writer.setDraftAttachments(target, emptyList())
            assertNull(r.store.reader.draft(target))
        }
    }

    @Test fun stagedBytesAreTheExactUtf8() = runBlocking {
        withRig { r, _, _, _ ->
            val text = "a\r\nb 😀 é\r\n"
            val a = r.sender.stageText(text, "n", "paste")
            assertEquals("n.txt", a.filename)
            assertEquals("file", a.kind)
            assertEquals(TextAttachments.bytes(text).size.toLong(), a.sizeBytes)
            assertEquals(TextAttachmentInfo(1, "paste", PastedTextPolicy.codePoints(text), 3), a.text)
            assertEquals(text, r.sender.readStagedText(a))
        }
    }

    @Test fun attachmentOnlyMessageUploadsThenSendsOnceWithTheContractMetadata() = runBlocking {
        withRig { r, c, w, target ->
            val text = "x".repeat(3000) + "\r\nend"
            val a = r.sender.stageText(text, "Pasted text.txt", "paste")
            r.store.writer.setDraftAttachments(target, listOf(a))
            val item = r.sender.send("", emptyList(), target, c, w, listOf(a))
            assertNotNull(item)
            assertNull("draft cleared in the same step", r.store.reader.draft(target))
            withTimeout(20_000) { r.engine.waitUntilIdle() }
            assertTrue(r.store.reader.outbox(target).isEmpty())
            val sent = r.store.reader.latestMessages(w.id, SampleIds.GENERAL, 500).filter { it.clientRequestId == item!!.id }
            assertEquals(1, sent.size)
            assertTrue(r.uploadContexts.isNotEmpty())
            assertTrue(r.uploadContexts.all { it.attachmentId==a.id && it.channelId==target.channelId &&
                it.boundary==studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary(c.origin,c.signerNpub,w.appNpub,w.id) })
            val att = studio.otherstuff.ambulando.core.transport.MessageAttachment.from(sent[0].raw).single()
            assertEquals("file", att.kind)
            assertEquals("Pasted text.txt", att.filename)
            assertEquals(TextAttachments.CONTENT_TYPE, att.mimeType)
            assertEquals(a.sha256, att.sha256)
            assertEquals(a.sizeBytes, att.sizeBytes)
            assertEquals(TextAttachmentInfo(1, "paste", PastedTextPolicy.codePoints(text), 2), att.textAttachment)
            // The text itself is not in the metadata or the body.
            assertFalse(sent[0].raw.toString().contains("x".repeat(100)))
            // Staged bytes are removed once accepted.
            assertFalse(File(r.sender.staging!!, a.staged).exists())
            // A repeated pass never sends it again.
            r.sender.kick(c, force = true)
            withTimeout(20_000) { r.engine.waitUntilIdle() }
            assertEquals(1, r.store.reader.latestMessages(w.id, SampleIds.GENERAL, 500).count { it.clientRequestId == item!!.id })
        }
    }

    @Test fun messagesWithAttachmentsStayInOrderAcrossTheQueue() = runBlocking {
        withRig { r, c, w, target ->
            val a1 = r.sender.stageText("first file", "Pasted text.txt", "paste")
            val a2 = r.sender.stageText("second file", "Pasted text 2.txt", "paste")
            val m1 = r.sender.send("one", emptyList(), target, c, w, listOf(a1))!!
            val m2 = r.sender.send("two", emptyList(), target, c, w, listOf(a2))!!
            withTimeout(20_000) { r.engine.waitUntilIdle() }
            val sent = r.store.reader.latestMessages(w.id, SampleIds.GENERAL, 500)
            val first = sent.single { it.clientRequestId == m1.id }
            val second = sent.single { it.clientRequestId == m2.id }
            assertTrue("first queued, first accepted", first.createdAt <= second.createdAt)
        }
    }

    @Test fun editOfAFailedSendReturnsTextAttachmentsToTheDraft() = runBlocking {
        withRig { r, c, w, target ->
            val a = r.sender.stageText("keep me", "Pasted text.txt", "paste")
            val queued = r.store.writer.enqueueSend(target, c.origin, c.signerNpub, w.appNpub, "body", emptyList(), listOf(a))
            r.store.writer.markOutbox(queued.id, OutboxState.FAILED, error = "x")
            r.sender.discard(queued.id, restoreDraft = true)
            val draft = r.store.reader.draft(target)!!
            assertEquals("body", draft.text)
            assertEquals(listOf(a.copy(objectId = null, uploadURL = null, complete = false)), draft.attachments)
            assertEquals("keep me", r.sender.readStagedText(draft.attachments[0]))
        }
    }

    @Test fun returnToDraftKeepsBothMessagesOnConflictAndTransfersStagedBytesWhenEmpty() = runBlocking {
        withRig { r, c, w, target ->
            val text = r.sender.stageText("Queued attachment", "Queued.txt", "paste")
            val photo = r.sender.stage(byteArrayOf(1, 2, 3), "Queued.png")
            val row = r.store.writer.enqueueSend(target, c.origin, c.signerNpub, w.appNpub, "Queued text", emptyList(), listOf(text, photo))
            r.store.writer.saveDraft(target, Draft("Newer text", emptyList()))
            val newer = r.sender.addDraftText(target, "Newer attachment")
            val draft = r.store.reader.draft(target)
            assertEquals(OutboxRemoval.DraftOccupied, r.sender.discard(row.id, restoreDraft = true))
            assertEquals(draft, r.store.reader.draft(target))
            assertEquals(row, r.store.reader.outboxItem(row.id))
            assertEquals("Newer attachment", r.sender.readStagedText(newer))

            r.sender.removeDraftText(target, newer.id)
            r.store.writer.saveDraft(target, Draft("", emptyList()))
            val restored = r.sender.discard(row.id, restoreDraft = true) as OutboxRemoval.Removed
            assertEquals("Queued text", restored.draft?.text)
            assertEquals(listOf(text, photo), restored.draft?.attachments)
            assertEquals(restored.draft, r.store.reader.draft(target))
            assertNull(r.store.reader.outboxItem(row.id))
            assertEquals("Queued attachment", r.sender.readStagedText(text))
            assertTrue(File(r.sender.staging!!, photo.staged).isFile)
        }
    }

    @Test fun drainSkipsSignedRowRetiredBySyncAfterItsSnapshotEvenWithAnotherKick() = runBlocking {
        withRig { r, c, w, target ->
            val first = r.store.writer.enqueueSend(target, c.origin, c.signerNpub, w.appNpub, "First", emptyList())
            val second = r.store.writer.enqueueSend(target, c.origin, c.signerNpub, w.appNpub, "Already received", emptyList())
            r.store.writer.freezeOutbox(second.id, OutboxRequest.build(second, r.sender.identity))
            val firstPost = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val posted = mutableListOf<String>()
            val transport = object : HttpTransport {
                override suspend fun send(request: HttpRequest): HttpResponse {
                    if (request.method == "POST" && java.net.URI(request.url).path.endsWith("/messages")) {
                        val id = checkNotNull(parseJsonObjectOrNull(request.body!!)?.string("client_request_id"))
                        posted += id
                        if (id == first.id) {
                            firstPost.complete(Unit)
                            release.await()
                        }
                    }
                    return r.tower.send(request)
                }
            }
            val sender = OutboxSender(r.store, r.engine, r.sender.identity, transport)
            sender.kick(c)
            try {
                withTimeout(5_000) { firstPost.await() }
                r.store.writer.upsertMessages(listOf(StoreFixtures.message(
                    Fixtures.newId(), second.body, "2026-01-01T00:00:00Z",
                    channel = target.channelId, workspace = w.id, clientRequestId = second.id,
                )))
                assertNull(r.store.reader.outboxItem(second.id))
                sender.kick(c)
            } finally {
                release.complete(Unit)
            }
            withTimeout(5_000) { r.engine.waitUntilIdle() }
            assertEquals(listOf(first.id), posted)
            assertTrue(r.store.reader.outbox(target).isEmpty())
        }
    }

    @Test fun discardWithoutRestoreRemovesStagedBytes() = runBlocking {
        withRig { r, c, w, target ->
            val a = r.sender.stageText("gone", "Pasted text.txt", "paste")
            val queued = r.store.writer.enqueueSend(target, c.origin, c.signerNpub, w.appNpub, "b", emptyList(), listOf(a))
            r.store.writer.markOutbox(queued.id, OutboxState.FAILED, error = "x")
            r.sender.discard(queued.id, restoreDraft = false)
            assertFalse(File(r.sender.staging!!, a.staged).exists())
        }
    }

    @Test fun sendRefusesAnAttachmentWhoseBytesAreGone() = runBlocking {
        withRig { r, c, w, target ->
            val a = r.sender.stageText("x", "Pasted text.txt", "paste")
            File(r.sender.staging!!, a.staged).delete()
            try { r.sender.send("", emptyList(), target, c, w, listOf(a)); fail() } catch (e: studio.otherstuff.ambulando.core.transport.FileTransferError) { }
            assertTrue(r.store.reader.outbox(target).isEmpty())
        }
    }

    @Test fun failedUploadRetriesAndSendsExactlyOnce() = runBlocking {
        val identity = makeIdentity()
        val tower = SampleTower(tempDir()).also { it.prepare(TestKeys.NPUB) }
        val engine = SyncEngine()
        val store = LocalStore(tempDir())
        var failures = 1
        val prepares = java.util.concurrent.atomic.AtomicInteger()
        val messagePosts = java.util.concurrent.atomic.AtomicInteger()
        val flaky = object : studio.otherstuff.ambulando.core.transport.HttpTransport {
            override suspend fun send(request: studio.otherstuff.ambulando.core.transport.HttpRequest): studio.otherstuff.ambulando.core.transport.HttpResponse {
                val url = request.url.substringBefore('?')
                if (request.method == "POST" && url.endsWith("/storage/prepare")) prepares.incrementAndGet()
                if (request.method == "POST" && url.endsWith("/messages")) messagePosts.incrementAndGet()
                if (request.method == "POST" && url.endsWith("/complete") && failures-- > 0) throw java.net.SocketTimeoutException("upload interrupted")
                return tower.send(request)
            }
        }
        try {
            val sync = WorkspaceSync(store, engine, identity, tower)
            val connection = sync.connect(tower.origin)
            sync.discover(connection); withTimeout(15_000) { engine.waitUntilIdle() }
            val workspace = store.reader.workspaces(connection.id).first { it.id == SampleIds.STUDIO }
            val target = ChatTarget(connection.id, workspace.id, SampleIds.GENERAL)
            val sender = OutboxSender(store, engine, identity, flaky, tempDir())
            val a = sender.stageText("retry me", "Pasted text.txt", "paste")
            val item = sender.send("with file", emptyList(), target, connection, workspace, listOf(a))!!
            withTimeout(20_000) { engine.waitUntilIdle() }
            // The interrupted upload is retried by the sender's own backoff; a user retry on top changes nothing.
            sender.retry(item.id, connection)
            withTimeout(20_000) { engine.waitUntilIdle() }
            assertEquals("the interrupted upload was attempted", -1, failures)
            assertEquals("only the finished upload's message is sent", 1, messagePosts.get())
            assertTrue(store.reader.outbox(target).isEmpty())
            assertEquals(1, prepares.get())
            assertEquals(1, store.reader.latestMessages(workspace.id, SampleIds.GENERAL, 500).count { it.clientRequestId == item.id })
        } finally { engine.cancelAll(); engine.close(); store.close() }
    }

    @Test fun deniedAttachmentDoesNotBlockPlainTextAndCanBeRetried() = runBlocking {
        withRig { r, connection, workspace, target ->
            val denyUpload = java.util.concurrent.atomic.AtomicBoolean(true)
            val deniedAttempts = java.util.concurrent.atomic.AtomicInteger()
            val transport = object : HttpTransport {
                override suspend fun send(request: HttpRequest): HttpResponse {
                    if (request.url.substringBefore('?').endsWith("/storage/prepare") && denyUpload.get()) {
                        deniedAttempts.incrementAndGet()
                        return HttpResponse(403, """{"code":"permission_denied"}""".toByteArray())
                    }
                    return r.tower.send(request)
                }
            }
            val sender = OutboxSender(r.store, r.engine, r.sender.identity, transport, r.sender.staging)
            val attachment = sender.stageText("original bytes", "Pasted text.txt", "paste")
            val older = r.store.writer.enqueueSend(target, connection.origin, connection.signerNpub,
                workspace.appNpub, "older message", emptyList(), listOf(attachment))
            val plain = sender.send("new plain text", emptyList(), target, connection, workspace)!!
            withTimeout(5_000) { r.engine.waitUntilIdle() }

            val saved = r.store.reader.outboxItem(older.id)!!
            assertEquals(OutboxState.FAILED, saved.state)
            assertEquals(403, saved.lastStatus)
            assertEquals("permission_denied", saved.lastCode)
            assertEquals("older message", saved.body)
            assertEquals("original bytes", sender.readStagedText(saved.attachments.single()))
            assertEquals(1, deniedAttempts.get())
            assertNull(r.store.reader.outboxItem(plain.id))
            val sent = r.store.reader.latestMessages(workspace.id, target.channelId, 500)
            assertEquals("new plain text", sent.single { it.clientRequestId == plain.id }.body)

            denyUpload.set(false)
            sender.retry(older.id, connection)
            withTimeout(5_000) { r.engine.waitUntilIdle() }
            assertTrue(r.store.reader.outbox(target).isEmpty())
            val afterRetry = r.store.reader.latestMessages(workspace.id, target.channelId, 500)
            assertEquals("older message", afterRetry.single { it.clientRequestId == older.id }.body)
            assertEquals(1, afterRetry.count { it.clientRequestId == plain.id })
        }
    }

    @Test fun repeatedPastesAreNumberedAndRemoveRenameAndEditKeepTheRest() = runBlocking {
        withRig { r, _, _, target ->
            val a = r.sender.addDraftText(target, "one")
            val b = r.sender.addDraftText(target, "two\r\n")
            val c = r.sender.addDraftText(target, "three")
            assertEquals(listOf("Pasted text.txt", "Pasted text 2.txt", "Pasted text 3.txt"), r.store.reader.draft(target)!!.attachments.map { it.filename })
            r.sender.removeDraftText(target, b.id)
            assertFalse(File(r.sender.staging!!, b.staged).exists())
            // The freed number is reused for the next paste.
            val d = r.sender.addDraftText(target, "four")
            assertEquals("Pasted text 2.txt", d.filename)
            val edited = r.sender.replaceDraftText(target, a.id, "one edited\r\nmore", "notes")!!
            assertEquals("notes.txt", edited.filename)
            assertEquals(TextAttachmentInfo(1, "paste", 16, 2), edited.text)
            assertFalse("old bytes removed", File(r.sender.staging!!, a.staged).exists())
            val list = r.store.reader.draft(target)!!.attachments
            assertEquals(listOf(a.id, c.id, d.id), list.map { it.id })
            assertEquals("one edited\r\nmore", r.sender.readStagedText(list[0]))
            assertEquals("three", r.sender.readStagedText(list[1]))
        }
    }

    @Test fun existingComposerTextAndMentionsSurviveAPaste() = runBlocking {
        withRig { r, _, _, target ->
            r.store.writer.saveDraft(target, Draft("keep this text", emptyList()))
            r.sender.addDraftText(target, "big")
            r.store.writer.saveDraft(target, Draft("keep this text!", emptyList()))
            val draft = r.store.reader.draft(target)!!
            assertEquals("keep this text!", draft.text)
            assertEquals(1, draft.attachments.size)
        }
    }

    @Test fun draftAttachmentsSurviveReopeningTheStore() = runBlocking {
        val dir = tempDir(); val staging = tempDir()
        var id = ""
        withRig(dir, staging) { r, _, _, target -> id = r.sender.addDraftText(target, "persist\r\n").id }
        withRig(dir, staging) { r, _, _, target ->
            val a = r.store.reader.draft(target)!!.attachments.single()
            assertEquals(id, a.id)
            assertEquals("persist\r\n", r.sender.readStagedText(a))
        }
    }

    @Test fun sentAttachmentIsEditedIntoVersionsAndConflictsKeepTheLocalEdit() = runBlocking {
        val identity = makeIdentity()
        withRig { r, c, w, target ->
            val text = "original text\r\nline 2"
            val a = r.sender.stageText(text, "Pasted text.txt", "paste")
            val item = r.sender.send("", emptyList(), target, c, w, listOf(a))!!
            withTimeout(20_000) { r.engine.waitUntilIdle() }
            val message = r.store.reader.latestMessages(w.id, SampleIds.GENERAL, 500).single { it.clientRequestId == item.id }
            val attachment = studio.otherstuff.ambulando.core.transport.MessageAttachment.from(message.raw).single()
            val api = studio.otherstuff.ambulando.core.transport.TowerAPI(
                studio.otherstuff.ambulando.core.transport.TowerClient(studio.otherstuff.ambulando.core.transport.TowerOrigin(c.origin), r.tower, identity),
            )
            val service = TextAttachmentService(TextEditStore(tempDir()), TextCache(tempDir()))
            fun begin(t: String, file: String?, base: String?) = service.beginEdit(
                studio.otherstuff.ambulando.core.transport.newRequestId(), c.id, w.id, message.channelId, w.appNpub, message.id, attachment, "Pasted text.txt", t, file, base,
            )
            val first = service.save(api, begin("edit one", null, null).id)
            assertEquals(TextEditState.SAVED, first.state)
            val second = service.save(api, begin("edit two", first.fileId, first.baseVersionId).id)
            assertEquals(TextEditState.SAVED, second.state)
            val history = service.history(api, w.id, w.appNpub, message.channelId, message.id, attachment)
            assertEquals(listOf("Original", "Edit 1", "Edit 2"), history.entries.map { it.label })
            assertEquals(text, TextAttachments.text(service.read(api, w.id, w.appNpub, history.fileId, history.entries[0])))
            assertEquals("edit one", TextAttachments.text(service.read(api, w.id, w.appNpub, history.fileId, history.entries[1])))
            // A stale base conflicts and keeps the edit; rebasing saves it as the newest version.
            val stale = service.save(api, begin("stale edit", first.fileId, first.baseVersionId).id)
            assertEquals(TextEditState.CONFLICT, stale.state)
            assertEquals("stale edit", service.edits.text(stale))
            service.rebase(api, stale.id)
            assertEquals(TextEditState.SAVED, service.save(api, stale.id).state)
            assertEquals(4, service.history(api, w.id, w.appNpub, message.channelId, message.id, attachment).entries.size)
            // The signed message and its original attachment are unchanged.
            val after = r.store.reader.latestMessages(w.id, SampleIds.GENERAL, 500).single { it.id == message.id }
            assertEquals(message.raw, after.raw)
        }
    }
}
