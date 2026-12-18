package studio.otherstuff.ambulando.core.wsenc

import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import studio.otherstuff.ambulando.core.transport.NotificationItem

/** Opening server rows of every sealed kind: what is projected, what waits and what is never shown. Keys and ids are public test values. */
class SealedRecordsTest {
    private val origin = "https://nstack.example"
    private val ws = "6f1f7c2e-3b4a-4c5d-8e9f-0a1b2c3d4e5f"
    private val channel = "11111111-2222-4333-8444-555555555555"
    private val parent = "bbbbbbbb-cccc-4ddd-8eee-ffffffffffff"
    private val record = "cccccccc-dddd-4eee-8fff-000000000000"
    private val key = ByteArray(32) { 0x42 }
    private val marker = "VECTOR-MARKER"

    @Before fun setUp() { EncryptedWorkspaceGuard.reset(); WorkspaceEncryption.reset(); EncryptedWorkspaceGuard.markEncrypted(origin, ws); hold(1) }
    @After fun tearDown() { EncryptedWorkspaceGuard.reset(); WorkspaceEncryption.reset() }

    private fun hold(epoch: Long) { val s = WorkspaceEncryption.session(origin, ws, "npub1me"); s.ring.install(epoch, key); s.ring.advanceTo(epoch) }
    private fun session() = WorkspaceEncryption.session(origin, ws, "npub1me")
    private fun env(e: SyncEnvelope) = Json.parseToJsonElement(e.canonicalJson()).jsonObject
    private fun row(vararg p: Pair<String, JsonElement>) = JsonObject(mapOf("id" to JsonPrimitive(record), "workspace_id" to JsonPrimitive(ws)) + p)
    private fun meta(e: SyncEnvelope) = "metadata" to JsonObject(mapOf("sync_enc" to env(e), "server" to JsonPrimitive("keeps")))
    private fun ready(o: Opened) = (o as Opened.Ready).row
    private fun str(o: JsonObject, k: String) = (o[k] as? JsonPrimitive)?.contentOrNull

    @Test fun everyKindOpensIntoTheColumnsItsParserReads() {
        val s = session()
        val task = ready(SealedRecords.open(origin, ws, SealedKind.TASK, row("channel_id" to JsonPrimitive(channel), "title" to JsonPrimitive("[encrypted]"), "description" to JsonPrimitive("[encrypted]"),
            meta(SealedRecords.sealTask(s, channel, record, "t $marker", "d $marker", buildJsonObject { put("k", "v") })))))
        assertEquals("t $marker", str(task, "title")); assertEquals("d $marker", str(task, "description"))
        assertNull(task["metadata"]!!.jsonObject["sync_enc"]); assertEquals("keeps", str(task["metadata"]!!.jsonObject, "server")); assertEquals("v", str(task["metadata"]!!.jsonObject, "k"))
        val noDescription = ready(SealedRecords.open(origin, ws, SealedKind.TASK, row("channel_id" to JsonPrimitive(channel), "description" to JsonPrimitive("[encrypted]"), meta(SealedRecords.sealTask(s, channel, record, "t", null)))))
        assertEquals(JsonNull, noDescription["description"])
        val comment = ready(SealedRecords.open(origin, ws, SealedKind.TASK_COMMENT, row("task_id" to JsonPrimitive(parent), "body" to JsonPrimitive("[encrypted]"), meta(SealedRecords.sealComment(s, parent, record, "c $marker")))))
        assertEquals("c $marker", str(comment, "body"))
        val docComment = ready(SealedRecords.open(origin, ws, SealedKind.DOC_COMMENT, row("doc_id" to JsonPrimitive(parent), meta(SealedRecords.sealComment(s, parent, record, "dc")))))
        assertEquals("dc", str(docComment, "body"))
        assertEquals("T", str(ready(SealedRecords.open(origin, ws, SealedKind.DOC, row("channel_id" to JsonPrimitive(channel), meta(SealedRecords.sealDocTitle(s, channel, record, "T"))))), "title"))
        assertEquals("F", str(ready(SealedRecords.open(origin, ws, SealedKind.FOLDER, row("channel_id" to JsonPrimitive(channel), meta(SealedRecords.sealFolder(s, channel, record, "F"))))), "title"))
        assertEquals("Th", str(ready(SealedRecords.open(origin, ws, SealedKind.THREAD, row("channel_id" to JsonPrimitive(channel), meta(SealedRecords.sealThreadTitle(s, channel, record, "Th"))))), "title"))
        val file = ready(SealedRecords.open(origin, ws, SealedKind.FILE, row("channel_id" to JsonPrimitive(channel), "display_name" to JsonPrimitive("[encrypted]"),
            meta(SealedRecords.sealFileMeta(s, channel, record, "a.pdf", "about", JsonObject(mapOf("mime" to JsonPrimitive("application/pdf"), "size" to JsonPrimitive(7))))))))
        assertEquals("a.pdf", str(file, "display_name")); assertEquals("application/pdf", str(file, "content_type")); assertEquals("about", str(file, "description"))
        val reaction = ready(SealedRecords.open(origin, ws, SealedKind.REACTION, row("target_id" to JsonPrimitive(parent), "emoji" to JsonPrimitive("[encrypted]"), "sync_enc" to env(SealedRecords.sealReaction(s, parent, record, "party")))))
        assertEquals("party", str(reaction, "emoji")); assertNull(reaction["sync_enc"])
    }

    @Test fun serverMetadataWinsOverSealedMetadataSoCommentStatusStaysCurrent() {
        val e = SealedRecords.sealComment(session(), parent, record, "x", buildJsonObject { put("comment_status", "open") })
        val opened = ready(SealedRecords.open(origin, ws, SealedKind.DOC_COMMENT, row("doc_id" to JsonPrimitive(parent), "metadata" to JsonObject(mapOf("sync_enc" to env(e), "comment_status" to JsonPrimitive("resolved"))))))
        assertEquals("resolved", str(opened["metadata"]!!.jsonObject, "comment_status"))
    }

    @Test fun tamperedMovedPlaintextAndWronglyTypedRowsAreRejected() {
        val e = SealedRecords.sealTask(session(), channel, record, "t", "d")
        val good = row("channel_id" to JsonPrimitive(channel), meta(e))
        assertTrue(SealedRecords.open(origin, ws, SealedKind.TASK, good) is Opened.Ready)
        // moved to another channel, another record id, another workspace, another kind
        assertTrue(SealedRecords.open(origin, ws, SealedKind.TASK, row("channel_id" to JsonPrimitive("99999999-2222-4333-8444-555555555555"), meta(e))) is Opened.Rejected)
        assertTrue(SealedRecords.open(origin, ws, SealedKind.TASK, JsonObject(good + ("id" to JsonPrimitive(parent)))) is Opened.Rejected)
        assertTrue(SealedRecords.open(origin, ws, SealedKind.DOC, good) is Opened.Rejected)
        assertTrue(SealedRecords.open(origin, ws, SealedKind.TASK_COMMENT, row("task_id" to JsonPrimitive(channel), meta(e))) is Opened.Rejected)
        // a plaintext row injected by the server, and a bit-flipped ciphertext
        assertTrue(SealedRecords.open(origin, ws, SealedKind.TASK, row("channel_id" to JsonPrimitive(channel), "title" to JsonPrimitive("INJECTED plaintext"))) is Opened.Rejected)
        val flipped = JsonObject(env(e) + ("ct" to JsonPrimitive(e.canonicalJson().let { env(e)["ct"]!!.jsonPrimitive.content.replaceRange(0, 1, if (env(e)["ct"]!!.jsonPrimitive.content[0] == 'A') "B" else "A") })))
        assertTrue(SealedRecords.open(origin, ws, SealedKind.TASK, row("channel_id" to JsonPrimitive(channel), "metadata" to JsonObject(mapOf("sync_enc" to flipped)))) is Opened.Rejected)
    }

    @Test fun aMissingKeyWaitsAndANeverSeenWorkspaceWaits() {
        val old = SealedRecords.sealTask(session(), channel, record, "t", "d")
        // a record sealed at epoch 2 while only epoch 1 is held
        val s2 = WorkspaceEncryption.session("https://other.example", ws, "npub1me"); s2.ring.install(2, key); s2.ring.advanceTo(2)
        val future = SealedRecords.sealTask(s2, channel, record, "t", "d")
        val waiting = SealedRecords.open(origin, ws, SealedKind.TASK, row("channel_id" to JsonPrimitive(channel), meta(future)))
        assertEquals(2L, (waiting as Opened.Waiting).epoch)
        assertTrue(runCatching { WorkspaceEncryption.openRecords(origin, ws, SealedKind.TASK, listOf(row("channel_id" to JsonPrimitive(channel), meta(future)))) }.exceptionOrNull() is WorkspaceEncryptionException.KeyMissing)
        assertEquals(1, WorkspaceEncryption.openRecords(origin, ws, SealedKind.TASK, listOf(row("channel_id" to JsonPrimitive(channel), meta(old)))).size)
        // historical keys keep opening old content after a newer epoch is current
        hold(2); assertEquals(1, WorkspaceEncryption.openRecords(origin, ws, SealedKind.TASK, listOf(row("channel_id" to JsonPrimitive(channel), meta(old)))).size)
    }

    @Test fun deletedRowsAndServerCreatedThreadsPassWithoutPlaceholderText() {
        val deleted = ready(SealedRecords.open(origin, ws, SealedKind.TASK, row("record_state" to JsonPrimitive("deleted"), "title" to JsonPrimitive("[encrypted]"), "channel_id" to JsonPrimitive(channel))))
        assertEquals("", str(deleted, "title"))
        val thread = ready(SealedRecords.open(origin, ws, SealedKind.THREAD, row("channel_id" to JsonPrimitive(channel), "title" to JsonPrimitive("[encrypted]"))))
        assertEquals("", str(thread, "title"))
        // an undeleted, unsealed task is never passed through
        assertTrue(SealedRecords.open(origin, ws, SealedKind.TASK, row("channel_id" to JsonPrimitive(channel), "title" to JsonPrimitive("[encrypted]"))) is Opened.Rejected)
    }

    @Test fun legacyWorkspaceRowsAreReturnedUnchangedAndTheRecordSyncGateOpensSealedTables() {
        val legacy = "7a1f7c2e-3b4a-4c5d-8e9f-0a1b2c3d4e5f"
        val plain = JsonObject(mapOf("id" to JsonPrimitive(record), "title" to JsonPrimitive("plain title")))
        assertSame(plain, ready(SealedRecords.open(origin, legacy, SealedKind.TASK, plain)).let { plain })
        assertEquals(plain, (SealedRecords.open(origin, legacy, SealedKind.TASK, plain) as Opened.Ready).row)
        val e = SealedRecords.sealComment(session(), parent, record, "via sync")
        val gated = WorkspaceEncryption.openCoreRow(origin, ws, "task_comments", row("task_id" to JsonPrimitive(parent), "body" to JsonPrimitive("[encrypted]"), meta(e)))!!
        assertEquals("via sync", str(gated, "body"))
        // unsupported tables with sealed content or placeholders are never stored; plain rows of other tables pass
        assertNull(WorkspaceEncryption.openCoreRow(origin, ws, "canvases", row("body" to JsonPrimitive("[encrypted]"))))
        assertNull(WorkspaceEncryption.openCoreRow(origin, ws, "tasks", row("channel_id" to JsonPrimitive(channel), "title" to JsonPrimitive("[encrypted]"))))
        assertNotNull(WorkspaceEncryption.openCoreRow(origin, ws, "scopes", row("name" to JsonPrimitive("Workspace"))))
    }

    @Test fun anEncryptedWorkspacesNotificationNeverShowsTheServerPlaceholderAsContent() {
        val n = NotificationItem.parse(buildJsonObject {
            put("id", record); put("workspace_id", ws); put("change_seq", 1); put("row_version", 1)
            putJsonObject("presentation") { put("title", "[encrypted]"); put("body", "[encrypted]") }
        })
        assertEquals(NotificationItem.ENCRYPTED_TITLE, n.title); assertEquals("", n.body)
    }
}
