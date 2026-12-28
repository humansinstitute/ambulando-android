package studio.otherstuff.ambulando.core.inbox

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.appdata.*
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import java.io.IOException
import java.net.URI
import java.nio.file.Files

/** The typed Inbox engine against an in-process typed Tower (App Data tables + chat) and a real SQLite store. */
class TypedPersonalInboxEngineTest {
    private val ws = "00000000-0000-4000-8000-000000000001"
    private val app = studio.otherstuff.ambulando.core.sample.SampleIds.APP
    private val boundary = WorkspaceBoundary("https://typed.example", TestKeys.NPUB, app, ws)
    private val me = MemberRecord(ws, "a0000000-0000-4000-8000-000000000001", TestKeys.NPUB, "human", "Pete")
    // A real key pair for the Chief of Staff so the recorded wire can be replayed against the real backend, which checks mentions.
    private val rickSecretHex = "22".repeat(32)
    private val rick = MemberRecord(ws, "a0000000-0000-4000-8000-000000000002", NostrKeys.npub(NostrKeys.publicKeyHex(Hex.decode(rickSecretHex)!!))!!, "agent", "Rick")
    private val bob = MemberRecord(ws, "a0000000-0000-4000-8000-000000000003", TestKeys.syntheticNpub(0x45), "agent", "Bob")
    private val pkg = TypedInboxPackage.bundled()
    private val secret = Hex.decode(TestKeys.SECRET_HEX)!!
    private val signer = EventSigner { NostrKeys.sign(it, secret) }
    private val strategyChannel = "d0000000-0000-4000-8000-000000000041"
    private val keys = PersonalInboxKeys.of(ws, app, TestKeys.NPUB)
    private val memberMap = mapOf(me.actorId to me.npub, rick.actorId to rick.npub, bob.actorId to bob.npub)
    private fun uuid(kind: String, op: String) = java.util.UUID.nameUUIDFromBytes("${boundary.id}|personal-inbox|$kind|$op".toByteArray()).toString()

    private val humanTables = setOf("inbox_bindings", "capture_items", "capture_selections", "capture_handoffs")
    private val producerTables = setOf("capture_preparations", "capture_proposals", "proposal_options")

    /** Typed App Data for one workspace as the human sees it, with Tower's receipts, CAS, unique keys and append-only tables. */
    private inner class TypedTower : HttpTransport {
        val rows = linkedMapOf<Pair<String, String>, JsonObject>()
        val receipts = mutableMapOf<String, String>()
        val forbidden = mutableListOf<String>()
        var loseReplyFor: String? = null
        var failFor: String? = null
        /** Fails before applying / loses the answer after applying the next write whose mutation id contains this text. */
        var failBeforeMutation: String? = null
        var loseAfterMutation: String? = null
        var counter = 0
        var denyQueries = false
        /** Every accepted request in order, so the exact bytes can be replayed against the real typed backend. */
        val wire = mutableListOf<JsonObject>()
        private fun reply(status: Int, o: JsonObject) = HttpResponse(status, o.toString().toByteArray())
        fun seedProducer(table: String, id: String, container: String, creator: String, data: JsonObject) {
            wire += jsonObjectOf("t" to "producer", "table" to table, "key" to id, "container" to container, "data" to data)
            seed(table, id, container, creator, data)
        }
        fun seed(table: String, id: String, container: String, creator: String, data: JsonObject) {
            rows[table to id] = JsonObject(data + mapOf("id" to JsonPrimitive(id), "workspace_id" to JsonPrimitive(ws), "container_id" to JsonPrimitive(container),
                "created_by_actor_id" to JsonPrimitive(creator), "row_version" to JsonPrimitive("1"), "deleted_at" to JsonNull, "created_at" to JsonPrimitive("2026-12-01T00:00:00Z"), "updated_at" to JsonPrimitive("2026-12-01T00:00:00Z")))
        }
        private fun violates(table: String, id: String, data: JsonObject): Boolean {
            fun same(col: String) = rows.entries.any { (k, v) -> k.first == table && k.second != id && v[col] != null && v[col] == data[col] }
            return when (table) {
                "capture_selections" -> rows.entries.any { (k, v) -> k.first == table && k.second != id && v["capture_item_id"] == data["capture_item_id"] && v["processing_generation"] == data["processing_generation"] } || same("operation_id")
                "capture_handoffs" -> same("selection_id") || same("operation_id")
                "inbox_bindings" -> same("owner_actor_id")
                else -> false
            }
        }
        private fun insertOne(table: String, key: String, body: JsonObject, data: JsonObject): JsonObject? {
            if (rows.containsKey(table to key) || violates(table, key, data)) return null
            seed(table, key, body["container_id"]!!.jsonPrimitive.content, me.actorId, data)
            return rows[table to key]
        }
        private fun updateOne(table: String, key: String, expected: String, data: JsonObject): JsonObject? {
            val cur = rows[table to key] ?: return null
            if (cur["row_version"]!!.jsonPrimitive.content != expected || table in setOf("capture_selections", "capture_proposals", "proposal_options")) return null
            rows[table to key] = JsonObject(cur + data + ("row_version" to JsonPrimitive((expected.toLong() + 1).toString())))
            return rows[table to key]
        }
        override suspend fun send(request: HttpRequest): HttpResponse {
            val path = URI(request.url).path.substringAfter("/apps/$app/")
            assertEquals("3", request.headers[TypedInboxInstaller.PROFILE_HEADER])
            if (failFor != null && path.contains(failFor!!)) { failFor = null; throw IOException("down") }
            val body = request.body?.let { parseJsonObjectOrNull(it) }
            val mutationId = body?.string("client_mutation_id")
            if (failBeforeMutation != null && mutationId?.contains(failBeforeMutation!!) == true) { failBeforeMutation = null; throw IOException("down before apply") }
            val result: HttpResponse = when {
                path == "batch" -> {
                    val mutation = body!!.string("client_mutation_id")!!
                    receipts[mutation]?.let { if (it == request.body!!.toString(Charsets.UTF_8)) return reply(200, jsonObjectOf("status" to "committed", "replayed" to true, "results" to emptyList<JsonObject>())) else return reply(409, jsonObjectOf("code" to "mutation_conflict")) }
                    val snapshot = LinkedHashMap(rows); val out = mutableListOf<JsonObject>()
                    var failure: HttpResponse? = null
                    for (op in body.getValue("ops").jsonArray.map { it.jsonObject }) {
                        val table = op.string("table")!!; val key = op.string("key")!!
                        if (table !in humanTables) { forbidden += table; failure = reply(404, jsonObjectOf("code" to "unavailable")); break }
                        val row = if (op.string("kind") == "insert") insertOne(table, key, op, op["data"]!!.jsonObject) else updateOne(table, key, op.string("expected_row_version")!!, op["data"]!!.jsonObject)
                        if (row == null) { failure = reply(409, jsonObjectOf("conflict" to true, "code" to "row_conflict")); break }
                        out += jsonObjectOf("row" to row)
                    }
                    if (failure != null) { rows.clear(); rows.putAll(snapshot); failure } else { receipts[mutation] = request.body!!.toString(Charsets.UTF_8); reply(200, jsonObjectOf("status" to "committed", "results" to out)) }
                }
                path.endsWith("/query") -> if (denyQueries) reply(403, jsonObjectOf("code" to "permission_denied")) else reply(200, jsonObjectOf("rows" to rows.filterKeys { it.first == path.substringAfter("tables/").substringBefore('/') }.values.toList(), "has_more" to false))
                path.contains("/rows/") -> {
                    val table = path.substringAfter("tables/").substringBefore('/'); val key = path.substringAfterLast('/')
                    when (request.method) {
                        "GET" -> rows[table to key]?.let { reply(200, jsonObjectOf("row" to it)) } ?: reply(404, jsonObjectOf("code" to "unavailable"))
                        else -> {
                            if (table !in humanTables) { forbidden += table; return reply(404, jsonObjectOf("code" to "unavailable")) }
                            val mutation = body!!.string("client_mutation_id")!!
                            receipts[mutation]?.let { return reply(200, jsonObjectOf("status" to "committed", "replayed" to true, "row" to rows[table to key])) }
                            val row = if (request.method == "POST") insertOne(table, key, body, body["data"]!!.jsonObject) else updateOne(table, key, body.string("expected_row_version")!!, body["data"]!!.jsonObject)
                            if (row == null) reply(409, jsonObjectOf("conflict" to true, "code" to "row_conflict", "row" to rows[table to key]))
                            else { receipts[mutation] = mutation; reply(200, jsonObjectOf("status" to "committed", "row" to row)) }
                        }
                    }
                }
                else -> error("unexpected $path")
            }
            if (result.status in 200..299 && request.method != "GET" && !path.endsWith("/query")) wire += jsonObjectOf("t" to "app", "method" to request.method, "path" to path, "body" to body)
            if (loseReplyFor != null && path.contains(loseReplyFor!!) && result.status in 200..299) { loseReplyFor = null; throw IOException("reply lost") }
            if (loseAfterMutation != null && mutationId?.contains(loseAfterMutation!!) == true && result.status in 200..299) { loseAfterMutation = null; throw IOException("reply lost") }
            return result
        }
    }

    private class ChatFake(val wire: MutableList<JsonObject>) : TypedInboxMessages {
        val sent = mutableListOf<Triple<String, String, String>>()   // channel, body, requestId
        val byRequest = mutableMapOf<String, SentTypedMessage>()
        var failSend = 0
        var refuseSend: TowerError.Http? = null
        var n = 0
        override suspend fun send(channelId: String, body: String, threadId: String?, requestId: String, signature: JsonObject, mentions: List<JsonObject>): SentTypedMessage {
            if (failSend > 0) { failSend--; throw IOException("chat down") }
            refuseSend?.let {
                wire += jsonObjectOf("t" to "message", "expect" to "refused", "channel" to channelId, "body" to body, "thread_id" to threadId, "client_request_id" to requestId, "message_signature" to signature, "mentions" to JsonArray(mentions))
                throw it
            }
            check(signature["nostr_event"]?.jsonObject?.get("kind")?.jsonPrimitive?.int == 33358 && signature["signer_npub"] != null)
            wire += jsonObjectOf("t" to "message", "channel" to channelId, "body" to body, "thread_id" to threadId, "client_request_id" to requestId, "message_signature" to signature, "mentions" to JsonArray(mentions))
            return byRequest.getOrPut(requestId) { n++; sent += Triple(channelId, body, requestId); SentTypedMessage("e0000000-0000-4000-8000-0000000000%02d".format(n), threadId ?: "f0000000-0000-4000-8000-0000000000%02d".format(n)) }
        }
        override suspend fun message(channelId: String, messageId: String) = byRequest.values.firstOrNull { it.messageId == messageId }?.let { TypedMessageBrief(messageId, "x", 1, it.threadId) }
        override suspend fun messages(channelId: String) = sent.filter { it.first == channelId }.map { s -> byRequest.getValue(s.third).let { TypedMessageBrief(it.messageId, s.second, 1, it.threadId) } }
        override suspend fun chiefOfStaffChannel(cosNpub: String) = "d0000000-0000-4000-8000-0000000000dd"
    }

    private class Fixture(val tower: TypedTowerRef, val port: MemoryTypedInboxPort, val chat: ChatFake, val store: LocalStore, val engine: TypedPersonalInboxEngine)
    private class TypedTowerRef

    private inner class World {
        val tower = TypedTower(); val chat = ChatFake(tower.wire)
        val port = MemoryTypedInboxPort(listOf(me, rick, bob), me)
        val store = LocalStore(Files.createTempDirectory("typed-inbox").toFile().let { java.io.File(it, "p.sqlite").also { f -> f.deleteOnExit() } })
        val engine = engineFor(store)
        var verify: (String?) -> Unit = {}
        fun engineFor(target: LocalStore) = TypedPersonalInboxEngine(
            boundary.id, ws, app, TestKeys.NPUB, TypedInboxSpace(port, TestKeys.NPUB, pkg.ownerPermissions, pkg.chiefOfStaffPermissions),
            TypedInboxTables(TowerClient(TowerOrigin(boundary.origin), tower, signer), ws, app, 3), chat, { port.members() }, signer, target, { verify(it) },
        )
        val channelId get() = port.channels.single().id
        suspend fun queueCapture(op: String, text: String = "Draft Q3 partner comparison", recipient: String? = rick.npub) = store.writer.enqueuePersonalInboxCapture(
            workspaceId = ws, channelId = keys.channelId, captureId = uuid("capture-item", op), messageId = uuid("capture-message", op), threadId = uuid("capture-thread", op),
            operationId = op, body = text, attachmentsJson = "[]",
            payloadJson = if (recipient == null) """{"raw_text":"legacy"}""" else jsonObjectOf("personal_recipient" to recipient, "raw_text" to text, "operation_id" to op, "captured_at" to "2026-12-01T08:00:00Z").toString(), capturedAt = "2026-12-01T08:00:00Z",
        )
        suspend fun provision() = engine.ensureProvisioned(rick.npub, "Rick", "autopilot", false)
        suspend fun drain() = engine.drainOutbox(rick.npub, "Rick", "autopilot", false, null)
        suspend fun activeCards() = store.reader.personalInboxActiveCards(keys, memberMap)

        fun seedProposal(capture: PersonalInboxCapture, creator: String = rick.actorId): PersonalInboxProposal {
            val cos = rick.npub
            val opt1 = PersonalInboxOption("10000000-0000-4000-8000-000000000001", "20000000-0000-4000-8000-000000000001", "opt_1", 1, true, false, "Route to #strategy", "r", "send_channel_message", 1,
                "d0000000-0000-4000-8000-000000000040", strategyChannel, null, "Strategy", "@[Rick](mention:agent:$cos) Please draft the brief.", listOf(PersonalInboxMention("agent", cos, "Rick")), "{}", "[]", "{}")
            val opt2 = PersonalInboxOption("10000000-0000-4000-8000-000000000002", "20000000-0000-4000-8000-000000000001", "chat_cos_dm", 2, false, true, "Talk", null, "send_cos_dm_thread", 1,
                null, null, null, "Chief of Staff DM", "@[Rick](mention:agent:$cos) Let's discuss.", listOf(PersonalInboxMention("agent", cos, "Rick")), "{}", "[]", "{}")
            val digest = PersonalInboxProtocol.canonicalProposalDigest(capture.id, capture.processingGeneration.toString(), capture.sourceMessageId, "1", "1", PERSONAL_INBOX_CONTRACT_VERSION, PERSONAL_INBOX_SKILL_VERSION, "Route.", JsonArray(emptyList()), JsonArray(emptyList()), listOf(opt1, opt2))
            tower.seedProducer("capture_proposals", opt1.proposalId, channelId, creator, jsonObjectOf("capture_item_id" to capture.id, "processing_generation" to capture.processingGeneration.toString(), "source_message_id" to capture.sourceMessageId,
                "source_row_version" to "1", "assignment_revision" to "1", "preparing_actor_npub" to cos, "contract_version" to PERSONAL_INBOX_CONTRACT_VERSION, "skill_version" to PERSONAL_INBOX_SKILL_VERSION,
                "interpretation" to "Route.", "topics_evidence_json" to "[]", "coverage_gaps_json" to "[]", "content_sha256" to digest))
            for (o in listOf(opt1, opt2)) tower.seedProducer("proposal_options", o.id, channelId, creator, jsonObjectOf("proposal_id" to o.proposalId, "option_key" to o.optionKey, "presentation_order" to o.presentationOrder,
                "is_recommendation" to o.isRecommendation, "is_chat_handoff" to o.isChatHandoff, "label" to o.label, "rationale" to o.rationale, "action_kind" to o.actionKind, "payload_version" to o.payloadVersion,
                "destination_scope_id" to o.destinationScopeId, "destination_channel_id" to o.destinationChannelId, "destination_thread_id" to o.destinationThreadId, "destination_label" to o.destinationLabel,
                "prepared_body" to o.preparedBody, "prepared_mentions_json" to PersonalInboxProtocol.encodeMentionsJson(o.preparedMentions), "action_payload_json" to "{}", "referenced_sources_json" to "[]", "preconditions_json" to "{}"))
            return PersonalInboxProposal(opt1.proposalId, ws, capture.id, capture.processingGeneration, capture.sourceMessageId, 1, 1, creator, cos, PERSONAL_INBOX_CONTRACT_VERSION, PERSONAL_INBOX_SKILL_VERSION, "Route.", null, "[]", "[]", digest, listOf(opt1, opt2))
        }
    }

    @Test fun provisionsThePrivateChannelAndBindingFromTheSettingsAssignmentOnly() = runBlocking {
        val w = World(); val binding = w.provision()
        assertEquals(rick.npub, binding.assignedCosNpub); assertEquals(1L, binding.assignmentRevision)
        assertEquals(pkg.chiefOfStaffPermissions, w.port.grants.getValue(w.channelId)[rick.actorId]); assertFalse("comment.create" in w.port.grants.getValue(w.channelId).getValue(me.actorId))
        val again = w.provision(); assertEquals(1, w.port.channels.size); assertEquals(1L, again.assignmentRevision)
        assertEquals(1, w.tower.rows.keys.count { it.first == "inbox_bindings" })
        // An unset assignment never unassigns on its own.
        assertEquals(rick.npub, w.engine.ensureProvisioned(null, null, null, false).assignedCosNpub)
        w.store.close()
    }

    @Test fun foregroundRefreshDiscoversExistingInboxWithoutLocalChannelEvidenceOrProvisioning() = runBlocking {
        val w = World()
        val freshRoot = Files.createTempDirectory("typed-inbox-cold").toFile()
        val fresh = LocalStore(java.io.File(freshRoot, "p.sqlite"))
        try {
            w.provision(); w.queueCapture("remote-capture"); w.drain()
            val writes = w.port.writes.toList()
            val remoteRows = w.tower.rows.toMap()
            w.engineFor(fresh).syncInbox(rick.npub, "Rick", "autopilot", false, false)
            assertEquals("Draft Q3 partner comparison", fresh.reader.personalInboxActiveCards(keys, memberMap).single().sourceBody)
            assertNotNull(fresh.reader.personalInboxBinding(keys))
            assertEquals("Discovery must not repair grants", writes, w.port.writes)
            assertEquals("Discovery must not mutate server rows", remoteRows, w.tower.rows)
        } finally { fresh.close(); w.store.close(); freshRoot.deleteRecursively() }
    }

    @Test fun deniedInboxHydrationRetainsCachedCapturesAndQueuedWritesThenRecovers() = runBlocking {
        val w = World()
        try {
            w.provision(); w.queueCapture("sent-capture"); w.drain(); w.queueCapture("offline-capture", "Kept offline")
            val queued = w.store.reader.retryablePersonalInboxOutbox(ws, includeFailed = true)
            val cached = w.activeCards()
            w.tower.denyQueries = true
            try { w.engine.syncInbox(rick.npub, "Rick", "autopilot", false, false); fail("403 must not become a successful empty snapshot") }
            catch (e: TypedInboxTablesException) { assertEquals(403, e.status); assertEquals("permission_denied", e.code) }
            assertEquals(cached, w.activeCards())
            assertEquals(queued, w.store.reader.retryablePersonalInboxOutbox(ws, includeFailed = true))
            w.tower.denyQueries = false
            w.engine.syncInbox(rick.npub, "Rick", "autopilot", false, false)
            assertEquals(setOf("Draft Q3 partner comparison", "Kept offline"), w.activeCards().map { it.sourceBody }.toSet())
            assertEquals(queued, w.store.reader.retryablePersonalInboxOutbox(ws, includeFailed = true))
        } finally { w.store.close() }
    }

    @Test fun aQueuedCaptureIsSentOnceAndRecordedEvenWhenTheReplyToTheRowIsLost() = runBlocking {
        val w = World(); w.provision(); w.queueCapture("op-1")
        w.tower.loseReplyFor = "capture_items"
        val first = w.drain(); assertEquals(0, first.flushed); assertEquals(1, first.remaining)
        val second = w.drain(); assertEquals(1, second.flushed); assertEquals(0, second.remaining)
        assertEquals(1, w.chat.sent.size)   // same request id: one message
        assertEquals(1, w.tower.rows.keys.count { it.first == "capture_items" })
        val card = w.activeCards().single(); assertEquals(uuid("capture-item", "op-1"), card.capture.id); assertEquals(keys.channelId, card.capture.channelId)
        assertTrue(w.chat.sent.single().second.contains("mention:agent:${rick.npub}"))
        assertTrue(w.tower.forbidden.isEmpty())
        w.store.close()
    }

    @Test fun unpinnedLegacyCaptureStaysQueuedEvenIfUnassigned() = runBlocking {
        val w = World()
        w.queueCapture("legacy", recipient = null)
        assertEquals(1, w.engine.drainOutbox(null, null, null, false, null).remaining)
        assertTrue(w.port.channels.isEmpty())
        w.provision()
        assertEquals(1, w.drain().remaining)
        assertTrue(w.chat.sent.isEmpty())
        w.store.close()
    }

    @Test fun eachSendRequiresFreshChoiceAndOnlyExplicitClearRetries() = runBlocking {
        val w = World()
        w.provision()
        w.queueCapture("one")
        w.queueCapture("two")
        var reads = 0
        w.verify = { check(++reads == 1) }
        assertTrue(runCatching { w.drain() }.isFailure)
        assertEquals(1, w.chat.sent.size)
        assertTrue(runCatching { w.engine.disconnectExisting() }.isFailure)
        w.engine.syncInbox(null, null, null, true, true)
        assertEquals(rick.npub, w.store.reader.personalInboxBinding(keys)?.assignedCosNpub)
        w.verify = { check(it == null) }
        w.port.rejectRemoval = true
        assertTrue(runCatching { w.engine.disconnectExisting() }.isFailure)
        w.port.rejectRemoval = false
        w.engine.disconnectExisting()
        assertNull(w.store.reader.personalInboxBinding(keys)?.assignedCosNpub)
        assertTrue(runCatching { w.drain() }.isFailure)
        assertEquals(1, w.chat.sent.size)
        w.store.close()
    }

    @Test fun anOfflineCaptureStaysLocalAndNothingIsPostedUntilTheChannelIsVerified() = runBlocking {
        val w = World(); w.provision(); w.queueCapture("op-off")
        w.port.groupGrant = true   // someone widened the channel: refuse, keep the capture
        try { w.drain(); fail() } catch (e: PersonalInboxValidationException) { assertEquals("inbox_channel_unexpected_grants", e.code) }
        assertEquals(0, w.chat.sent.size); assertEquals(0, w.tower.rows.keys.count { it.first == "capture_items" })
        assertEquals(1, w.activeCards().size)
        assertEquals(1, w.store.reader.retryablePersonalInboxOutbox(ws, includeFailed = true, captureItemId = null).size)
        w.store.close()
    }

    @Test fun selectionClaimsBeforeAnyMessageAndReplaysWithoutASecondChoiceOrMessage() = runBlocking {
        val w = World(); w.provision(); w.queueCapture("op-2"); w.drain(); w.engine.syncInbox(rick.npub, "Rick", "autopilot", false, false)
        val capture = w.activeCards().single().capture
        val proposal = w.seedProposal(capture)
        val option = proposal.options.first()
        w.chat.failSend = 1
        try { w.engine.executeOptionSelection(capture, proposal, option, "op-sel"); fail() } catch (_: IOException) { }
        // The claim exists already; nothing was sent and the capture is still active.
        assertEquals(1, w.tower.rows.keys.count { it.first == "capture_selections" }); assertEquals(1, w.tower.rows.keys.count { it.first == "capture_handoffs" })
        assertEquals("pending", w.tower.rows.getValue("capture_handoffs" to uuid("handoff", "op-sel")).string("status")); assertEquals(0, w.chat.sent.count { it.first == strategyChannel })
        w.engine.executeOptionSelection(capture, proposal, option, "op-sel")
        assertEquals(1, w.chat.sent.count { it.first == strategyChannel }); assertEquals(1, w.tower.rows.keys.count { it.first == "capture_selections" })
        assertEquals("processed", w.tower.rows.getValue("capture_items" to capture.id).string("disposition"))
        assertEquals("confirmed", w.tower.rows.getValue("capture_handoffs" to uuid("handoff", "op-sel")).string("status"))
        assertEquals("processed", w.store.reader.personalInboxProcessedCards(keys, memberMap).single().capture.disposition)
        assertTrue(w.tower.forbidden.isEmpty())
        // A second device choosing differently is refused without sending anything.
        val sentBefore = w.chat.sent.size
        try { w.engine.executeOptionSelection(capture, proposal, proposal.options[1], "op-other"); fail() } catch (e: TowerError.Http) { assertEquals("capture_already_processed", e.code) }
        assertEquals(sentBefore, w.chat.sent.size)
        w.store.close()
    }

    @Test fun aPermanentlyRefusedDestinationFailsTheHandoffAndStartsANewGenerationInsteadOfBlockingTheCapture() = runBlocking {
        val w = World(); w.provision(); w.queueCapture("op-ref"); w.drain(); w.engine.syncInbox(rick.npub, "Rick", "autopilot", false, false)
        val capture = w.activeCards().single().capture; val proposal = w.seedProposal(capture)
        w.chat.refuseSend = TowerError.Http(400, "validation_error", null)
        try { w.engine.executeOptionSelection(capture, proposal, proposal.options.first(), "op-ref-sel"); fail() } catch (e: TowerError.Http) { assertEquals(400, e.status) }
        val handoff = w.tower.rows.getValue("capture_handoffs" to uuid("handoff", "op-ref-sel"))
        assertEquals("failed", handoff.string("status")); assertEquals("validation_error", handoff.string("error_code"))
        assertEquals("2", w.tower.rows.getValue("capture_items" to capture.id).string("processing_generation")); assertEquals("active", w.tower.rows.getValue("capture_items" to capture.id).string("disposition"))
        assertEquals(0, w.chat.sent.count { it.first == strategyChannel })
        // Replaying the refused choice never sends it and never marks the capture processed.
        w.chat.refuseSend = null
        try { w.engine.executeOptionSelection(capture, proposal, proposal.options.first(), "op-ref-sel"); fail() } catch (e: PersonalInboxValidationException) { assertTrue(e.code in setOf("selection_failed_previously", "capture_already_processed")) } catch (e: TowerError.Http) { assertEquals("capture_already_processed", e.code) }
        assertEquals(0, w.chat.sent.count { it.first == strategyChannel }); assertEquals("active", w.tower.rows.getValue("capture_items" to capture.id).string("disposition"))
        w.store.close()
    }

    @Test fun aFinishedHandoffReplayedAfterALostFinishAnswerSendsAndWritesNothingMore() = runBlocking {
        val w = World(); w.provision(); w.queueCapture("op-fin"); w.drain(); w.engine.syncInbox(rick.npub, "Rick", "autopilot", false, false)
        val capture = w.activeCards().single().capture; val proposal = w.seedProposal(capture)
        w.tower.loseReplyFor = "batch"   // the first batch (claim) succeeds on the server but its answer is lost
        try { w.engine.executeOptionSelection(capture, proposal, proposal.options.first(), "op-fin-sel"); fail() } catch (_: IOException) { }
        w.engine.executeOptionSelection(capture, proposal, proposal.options.first(), "op-fin-sel")
        assertEquals(1, w.chat.sent.count { it.first == strategyChannel }); assertEquals(1, w.tower.rows.keys.count { it.first == "capture_selections" })
        val before = w.chat.sent.size
        w.engine.executeOptionSelection(capture, proposal, proposal.options.first(), "op-fin-sel")   // everything already done
        assertEquals(before, w.chat.sent.size); assertEquals("processed", w.tower.rows.getValue("capture_items" to capture.id).string("disposition"))
        w.store.close()
    }

    private suspend fun selectionWorld(op: String): Triple<World, PersonalInboxCapture, PersonalInboxProposal> {
        val w = World(); w.provision(); w.queueCapture(op); w.drain(); w.engine.syncInbox(rick.npub, "Rick", "autopilot", false, false)
        val capture = w.activeCards().single().capture
        return Triple(w, capture, w.seedProposal(capture))
    }

    @Test fun everyCrashBoundaryOfTheSelectionResumesToExactlyOneMessageOneSelectionAndAProcessedCaptureNeverEarlier() = runBlocking {
        // Boundary A: the claim reaches Tower but its answer is lost. B: the message is sent but the finishing write never lands.
        // C: the finishing write lands but its answer is lost. D: everything done, local bookkeeping repeated.
        for ((name, arm) in listOf<Pair<String, (TypedTower, ChatFake) -> Unit>>(
            "A-claim-answer-lost" to { t, _ -> t.loseAfterMutation = "inbox-claim" },
            "B-finish-never-lands" to { t, _ -> t.failBeforeMutation = "inbox-finish" },
            "C-finish-answer-lost" to { t, _ -> t.loseAfterMutation = "inbox-finish" },
        )) {
            val (w, capture, proposal) = selectionWorld("op-$name")
            arm(w.tower, w.chat)
            try { w.engine.executeOptionSelection(capture, proposal, proposal.options.first(), "sel-$name"); fail(name) } catch (_: IOException) { }
            val mid = w.tower.rows.getValue("capture_items" to capture.id).string("disposition")
            assertEquals(name + " must not be processed before the finish landed unless the finish answer alone was lost", if (name.startsWith("C-")) "processed" else "active", mid)
            w.engine.executeOptionSelection(capture, proposal, proposal.options.first(), "sel-$name")
            assertEquals(name, 1, w.chat.sent.count { it.first == strategyChannel })
            assertEquals(name, 1, w.tower.rows.keys.count { it.first == "capture_selections" }); assertEquals(name, 1, w.tower.rows.keys.count { it.first == "capture_handoffs" })
            assertEquals(name, "processed", w.tower.rows.getValue("capture_items" to capture.id).string("disposition"))
            assertEquals(name, "confirmed", w.tower.rows.getValue("capture_handoffs" to uuid("handoff", "sel-$name")).string("status"))
            w.engine.executeOptionSelection(capture, proposal, proposal.options.first(), "sel-$name")   // D: a repeat changes nothing
            assertEquals(name, 1, w.chat.sent.count { it.first == strategyChannel })
            w.store.close()
        }
    }

    @Test fun twoDevicesChoosingDifferentOptionsOnlyOneEverClaimsAndOnlyTheWinnerSends() = runBlocking {
        val (w, capture, proposal) = selectionWorld("op-race")
        // Device 2 already claimed option 2 (its claim is on Tower) before device 1 acts.
        w.engine.executeOptionSelection(capture, proposal, proposal.options[1], "device-2")
        val sentByTwo = w.chat.sent.size
        try { w.engine.executeOptionSelection(capture, proposal, proposal.options.first(), "device-1"); fail() } catch (e: TowerError.Http) { assertEquals("capture_already_processed", e.code) }
        assertEquals(sentByTwo, w.chat.sent.size); assertEquals(1, w.tower.rows.keys.count { it.first == "capture_selections" })
        w.store.close()
    }

    @Test fun aProposalFromAnyoneButTheAssignedChiefOfStaffIsNeverActed() = runBlocking {
        val w = World(); w.provision(); w.queueCapture("op-3"); w.drain(); w.engine.syncInbox(rick.npub, "Rick", "autopilot", false, false)
        val capture = w.activeCards().single().capture
        val forged = w.seedProposal(capture, creator = bob.actorId)
        try { w.engine.executeOptionSelection(capture, forged, forged.options.first(), "op-forged"); fail() } catch (e: PersonalInboxValidationException) { assertEquals("proposal_untrusted_or_stale", e.code) }
        assertEquals(0, w.chat.sent.count { it.first == strategyChannel }); assertEquals(0, w.tower.rows.keys.count { it.first == "capture_selections" })
        w.store.close()
    }

    @Test fun archiveNeedsNoMessageAndTheHumanNeverWritesProducerTables() = runBlocking {
        val w = World(); w.provision(); w.queueCapture("op-4"); w.drain(); w.engine.syncInbox(rick.npub, "Rick", "autopilot", false, false)
        val capture = w.activeCards().single().capture
        val archive = PersonalInboxOption("30000000-0000-4000-8000-000000000001", "", "archive_capture", 99, false, false, "Archive", null, "archive_capture", 1, null, null, null, "Archive", "", emptyList(), "{}", "[]", "{}")
        w.engine.executeOptionSelection(capture, null, archive, "op-arch")
        assertEquals("archived", w.tower.rows.getValue("capture_items" to capture.id).string("disposition")); assertEquals(1, w.chat.sent.size)
        assertTrue(w.tower.forbidden.isEmpty())
        w.store.close()
    }

    @Test fun retryAdvancesTheGenerationOnlyForAFailedPreparation() = runBlocking {
        val w = World(); w.provision(); w.queueCapture("op-5"); w.drain(); w.engine.syncInbox(rick.npub, "Rick", "autopilot", false, false)
        val capture = w.activeCards().single().capture
        try { w.engine.retryPreparation(capture.id, 1, "op-retry-0"); fail() } catch (e: PersonalInboxValidationException) { assertEquals("retry_not_needed", e.code) }
        w.tower.seed("capture_preparations", "40000000-0000-4000-8000-000000000001", w.channelId, rick.actorId, jsonObjectOf("capture_item_id" to capture.id, "processing_generation" to "1", "assignment_revision" to "1", "status" to "failed"))
        w.engine.retryPreparation(capture.id, 1, "op-retry-1")
        assertEquals("2", w.tower.rows.getValue("capture_items" to capture.id).string("processing_generation"))
        w.store.close()
    }

    @Test fun pinningAutopilotForTheAlreadyAssignedAgentChangesOnlyTheRuntimeNotTheAgentOrItsGrant() = runBlocking {
        val w = World(); val first = w.engine.ensureProvisioned(rick.npub, "Rick", null, false)
        assertNull(first.runtimeKind)
        val grantsBefore = w.port.grants.getValue(w.channelId).toMap()
        val pinned = w.engine.ensureProvisioned(rick.npub, "Rick", "autopilot", false)
        assertEquals("autopilot", pinned.runtimeKind); assertEquals(rick.npub, pinned.assignedCosNpub)
        assertEquals(grantsBefore, w.port.grants.getValue(w.channelId).toMap()); assertEquals(1, w.port.channels.size)
        w.store.close()
    }

    @Test fun aCaptureSentBeforeAnyAssignmentKeepsItsOriginalBodyAndLaterAssignmentWritesNoMessage() = runBlocking {
        val w = World(); w.engine.ensureProvisioned(null, null, null, true)
        w.queueCapture("op-pre", "Think about the partner brief", recipient = "")
        w.engine.drainOutbox(null, null, null, false, null)
        assertEquals(1, w.chat.sent.size); assertEquals("Think about the partner brief", w.chat.sent.single().second)   // no mention, nothing added
        val rowsBefore = w.tower.rows.keys.count { it.first == "capture_items" }
        w.engine.ensureProvisioned(rick.npub, "Rick", "autopilot", false)   // the assignment arrives later
        assertEquals(1, w.chat.sent.size); assertEquals(rowsBefore, w.tower.rows.keys.count { it.first == "capture_items" })
        assertEquals("Think about the partner brief", w.chat.sent.single().second)
        assertEquals("active", w.tower.rows.getValue("capture_items" to uuid("capture-item", "op-pre")).string("disposition"))
        w.store.close()
    }

    @Test fun reassignmentBumpsTheRevisionAndMovesTheGrantToTheNewAgent() = runBlocking {
        val w = World(); w.provision()
        val b = w.engine.ensureProvisioned(bob.npub, "Bob", "autopilot", false)
        assertEquals(bob.npub, b.assignedCosNpub); assertEquals(2L, b.assignmentRevision)
        val g = w.port.grants.getValue(w.channelId); assertNull(g[rick.actorId]); assertEquals(pkg.chiefOfStaffPermissions, g[bob.actorId])
        val none = w.engine.ensureProvisioned(null, null, null, true)
        assertNull(none.assignedCosNpub); assertEquals(setOf(me.actorId), w.port.grants.getValue(w.channelId).keys)
        w.store.close()
    }

    @Test fun recordsTheExactWireOfTheHappyPathForReplayAgainstTheRealBackend() = runBlocking {
        val out = System.getenv("TYPED_INBOX_WIRE_OUT")
        val w = World(); w.provision(); w.queueCapture("op-wire", "Draft Q3 partner comparison"); w.drain(); w.engine.syncInbox(rick.npub, "Rick", "autopilot", false, false)
        val capture = w.activeCards().single().capture
        val proposal = w.seedProposal(capture)
        w.engine.executeOptionSelection(capture, proposal, proposal.options.first(), "op-wire-sel")
        assertTrue(w.tower.wire.any { it.string("t") == "message" } && w.tower.wire.any { it.string("path")?.endsWith("batch") == true })
        if (!out.isNullOrBlank()) java.io.File(out).writeText(JsonObject(mapOf("workspace" to JsonPrimitive(ws), "app" to JsonPrimitive(app), "channel" to JsonPrimitive(w.channelId), "strategyChannel" to JsonPrimitive(strategyChannel),
            "owner_actor" to JsonPrimitive(me.actorId), "cos_actor" to JsonPrimitive(rick.actorId), "owner_secret_hex" to JsonPrimitive(TestKeys.SECRET_HEX), "cos_secret_hex" to JsonPrimitive(rickSecretHex), "steps" to JsonArray(w.tower.wire))).toString())
        w.store.close()
    }

    @Test fun recordsTheWireOfAPermanentlyRefusedDestinationForReplayAgainstTheRealBackend() = runBlocking {
        val out = System.getenv("TYPED_INBOX_WIRE_FAILURE_OUT")
        val w = World(); w.provision(); w.queueCapture("op-wire-f", "Draft Q3 partner comparison"); w.drain(); w.engine.syncInbox(rick.npub, "Rick", "autopilot", false, false)
        val capture = w.activeCards().single().capture
        val proposal = w.seedProposal(capture)
        w.chat.refuseSend = TowerError.Http(400, "validation_error", null)
        try { w.engine.executeOptionSelection(capture, proposal, proposal.options.first(), "op-wire-f-sel"); fail() } catch (_: TowerError.Http) { }
        if (!out.isNullOrBlank()) java.io.File(out).writeText(JsonObject(mapOf("workspace" to JsonPrimitive(ws), "app" to JsonPrimitive(app), "channel" to JsonPrimitive(w.channelId), "strategyChannel" to JsonPrimitive(strategyChannel),
            "owner_actor" to JsonPrimitive(me.actorId), "cos_actor" to JsonPrimitive(rick.actorId), "owner_secret_hex" to JsonPrimitive(TestKeys.SECRET_HEX), "cos_secret_hex" to JsonPrimitive(rickSecretHex), "steps" to JsonArray(w.tower.wire))).toString())
        w.store.close()
    }
}
