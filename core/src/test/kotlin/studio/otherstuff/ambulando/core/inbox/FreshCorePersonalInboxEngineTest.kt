package studio.otherstuff.ambulando.core.inbox

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.appdata.*
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.support.decodeAuthorization
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import java.net.URI
import java.nio.file.Files

/**
 * End-to-end Fresh-Core Personal Inbox engine tests against an in-process synthetic generic server + real SQLite LocalStore.
 * Covers:
 * - Authoritative `Inbox > <npub>` containment (`allow_member_private_children=true`, `inherit_permissions=[]`)
 * - Human-signed kind-33358 capture + structured CoS mention
 * - Live selection-time server revalidation (binding CoS/assignment_revision, server creator, source_row_version, digest, options)
 * - No-proposal path strictly bound to direct CoS DM chat handoff or archive (rejects forged channel sends)
 * - Exact HTTP 404-only DM absence check (403/500 never swallowed as absent)
 * - Concurrent race CAS rejection and frozen client_mutation_id idempotent retry
 */
class FreshCorePersonalInboxEngineTest {
    private fun id(n: Int) = "00000000-0000-4000-8000-%012d".format(n)
    // Synthetic SampleTower workspace/app, so the runtime lifecycle test shares one exact boundary with the engine.
    private val workspaceId = studio.otherstuff.ambulando.core.sample.SampleIds.STUDIO
    private val humanActorId = id(10)
    private val cosActorId = id(20)
    private val intruderActorId = id(30)
    private val strategyScopeId = id(40)
    private val strategyChannelId = id(41)
    private val appNpub = studio.otherstuff.ambulando.core.sample.SampleIds.APP
    private val serviceNpub = TestKeys.syntheticNpub(0x22)
    private val cosNpub = TestKeys.syntheticNpub(0x44)
    private val intruderNpub = TestKeys.syntheticNpub(0x55)
    private val inboxKeys get() = PersonalInboxKeys.of(workspaceId, appNpub, TestKeys.NPUB)
    private val boundary = WorkspaceBoundary("https://one.sample.invalid", TestKeys.NPUB, appNpub, workspaceId)
    private val secret = Hex.decode(TestKeys.SECRET_HEX)!!
    private val signer = EventSigner { NostrKeys.sign(it, secret) }
    private val schema = javaClass.getResource("/app-schema/ambulando-core-v1.json")!!.readText()

    private class MemoryIntents : FreshCoreIntentStore {
        val state = mutableMapOf<String, String>()
        override suspend fun load(boundary: WorkspaceBoundary, key: String) = state[boundary.id + key]
        override suspend fun compareAndSet(
            boundary: WorkspaceBoundary,
            key: String,
            expected: String?,
            replacement: String,
        ): Boolean = synchronized(state) {
            if (state[boundary.id + key] != expected) false else { state[boundary.id + key] = replacement; true }
        }
    }

    private inner class SyntheticServer : HttpTransport {
        val rows = mutableMapOf<Pair<String, String>, JsonObject>()
        val resources = mutableMapOf<String, JsonObject>()
        val grants = mutableMapOf<String, List<JsonObject>>()
        val transactions = mutableListOf<JsonObject>()
        val receipts = mutableMapOf<String, Pair<String, JsonObject>>()
        var accessRevision = "0"
        var failRowStatusByKey = mutableMapOf<Pair<String, String>, Int>()
        var loseNextTxResponse = false
        var forceRowConflictOnNextTx = false
        var offline = false

        private val tables = parseJsonObject(schema.toByteArray(), "schema").obj("manifest")!!.obj("tables")!!

        init {
            seedRow("scopes", strategyScopeId, strategyScopeId, humanActorId, jsonObjectOf("name" to "Strategy", "kind" to "project"))
            seedRow("channels", strategyChannelId, strategyChannelId, humanActorId, jsonObjectOf("name" to "strategy", "kind" to "channel"))
        }

        fun seedRow(
            table: String,
            rowId: String,
            containerId: String,
            createdByActorId: String,
            data: JsonObject,
            rowVersion: String = "1",
        ) {
            val cols = tables.obj(table)!!.obj("columns")!!
            val filtered = data.filterKeys { it in cols }
            rows[table to rowId] = JsonObject(
                filtered + mapOf(
                    "id" to JsonPrimitive(rowId),
                    "workspace_id" to JsonPrimitive(workspaceId),
                    "container_id" to JsonPrimitive(containerId),
                    "row_version" to JsonPrimitive(rowVersion),
                    "created_by_actor_id" to JsonPrimitive(createdByActorId),
                    "updated_by_actor_id" to JsonPrimitive(createdByActorId),
                    "created_at" to JsonPrimitive("2026-12-01T09:00:00Z"),
                    "updated_at" to JsonPrimitive("2026-12-01T09:00:00Z"),
                    "deleted_at" to JsonNull,
                ),
            )
        }

        val manifestRejections = mutableListOf<String>()
        fun manifestViolation(table: String, data: JsonObject): String? {
            val columns = tables.obj(table)?.obj("columns") ?: return "unknown_table".also { manifestRejections += "$table:*" }
            for ((name, value) in data) {
                val column = columns.obj(name) ?: return "unknown_column".also { manifestRejections += "$table.$name" }
                if (value is JsonNull) {
                    if (column.bool("nullable") != true) return "column_not_nullable".also { manifestRejections += "$table.$name" }
                    continue
                }
                val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
                val allowed = column["enum"]?.jsonArray?.map { it.jsonPrimitive.content }
                if (allowed != null && text !in allowed) return "column_enum_violation".also { manifestRejections += "$table.$name=$text" }
                val max = column["max_len"]?.jsonPrimitive?.intOrNull
                if (max != null && text.length > max) return "column_too_long".also { manifestRejections += "$table.$name" }
            }
            return null
        }

        private fun reply(status: Int = 200, body: JsonObject) = HttpResponse(status, body.toString().toByteArray())

        override suspend fun send(request: HttpRequest): HttpResponse {
            if (offline) throw java.io.IOException("simulated offline device")
            val event = decodeAuthorization(request)
            assertTrue(SignatureVerifier.verify(event))
            assertEquals(TestKeys.PUBKEY_HEX, event.pubkey)
            val path = URI(request.url).path
            val body = request.body?.let(::parseJsonObjectOrNull)

            if (path.endsWith("/authority")) {
                return reply(
                    body = jsonObjectOf(
                        "workspace_id" to workspaceId,
                        "revision" to "0",
                        "members" to listOf(
                            jsonObjectOf("actor_id" to humanActorId, "npub" to TestKeys.NPUB, "kind" to "human", "role" to "owner"),
                            jsonObjectOf("actor_id" to cosActorId, "npub" to cosNpub, "kind" to "agent", "role" to "member"),
                            jsonObjectOf("actor_id" to intruderActorId, "npub" to intruderNpub, "kind" to "agent", "role" to "member"),
                        ),
                        "groups" to emptyList<Any>(),
                        "group_memberships" to emptyList<Any>(),
                    ),
                )
            }
            if (path == "/api/v5/workspaces/$workspaceId") {
                return reply(
                    body = jsonObjectOf(
                        "workspace" to jsonObjectOf(
                            "workspace_id" to workspaceId,
                            "service_npub" to serviceNpub,
                            "workspace_service_npub" to CoreBackendApi.namespaceIdentity(serviceNpub, TestKeys.NPUB, workspaceId),
                            "workspace_owner_npub" to TestKeys.NPUB,
                            "name" to "Fresh",
                            "description" to "",
                        ),
                    ),
                )
            }
            Regex("/resources/([0-9a-f-]{36})/grants$").find(path)?.let { match ->
                val resource = resources[match.groupValues[1]]
                // NStack requires resource.manage; in this fixture the human is the only manager of what it owns.
                if (resource == null || resource.string("owner_actor_id") != humanActorId) return reply(404, jsonObjectOf("code" to "unavailable"))
                return reply(body = jsonObjectOf("resource" to resource, "grants" to grants[resource.string("id")].orEmpty()))
            }
            if (path.endsWith("/resources/graph")) {
                return reply(
                    body = jsonObjectOf(
                        "workspace_id" to workspaceId,
                        "app_npub" to appNpub,
                        "access_revision" to accessRevision,
                        "resources" to resources.values.toList(),
                        "ancestor_links" to emptyList<Any>(),
                    ),
                )
            }

            // Single row read: /api/v5/workspaces/<w>/apps/<app>/tables/<table>/rows/<id>
            Regex("/tables/([a-z_]+)/rows/([a-f0-9-]{36})$").find(path)?.let { m ->
                val table = m.groupValues[1]
                val rowId = m.groupValues[2]
                failRowStatusByKey[table to rowId]?.let { status ->
                    return reply(status, jsonObjectOf("code" to if (status == 403) "forbidden" else "server_error"))
                }
                val row = rows[table to rowId] ?: return reply(404, jsonObjectOf("code" to "not_found"))
                return reply(body = jsonObjectOf("row" to row))
            }

            // Table query: /api/v5/workspaces/<w>/apps/<app>/tables/<table>/query
            Regex("/tables/([a-z_]+)/query$").find(path)?.let { m ->
                val table = m.groupValues[1]
                val wheres = body?.objects("where").orEmpty()
                val matched = rows.entries
                    .filter { it.key.first == table }
                    .map { it.value }
                    .filter { row ->
                        wheres.all { pred ->
                            val col = pred.string("column")!!
                            val expected = pred.string("value")
                            row.string(col) == expected
                        }
                    }
                    .sortedBy { it.string("id") ?: "" }
                return reply(body = jsonObjectOf("rows" to matched, "has_more" to false, "after" to null))
            }

            if (path.endsWith("/resources/transaction")) {
                val txBody = body!!
                val mutationId = txBody.string("client_mutation_id")!!
                val encoded = txBody.toString()
                receipts[mutationId]?.let { (prev, prevResult) ->
                    if (prev != encoded) return reply(409, jsonObjectOf("code" to "resource_mutation_reused"))
                    return reply(body = JsonObject(prevResult + ("replayed" to JsonPrimitive(true))))
                }
                if (forceRowConflictOnNextTx) {
                    forceRowConflictOnNextTx = false
                    return reply(409, jsonObjectOf("code" to "row_conflict"))
                }
                transactions += txBody
                val staging = rows.toMutableMap()
                val results = txBody.objects("ops")!!.map { op ->
                    val kind = op.string("kind")!!
                    when {
                        kind == "resource_create" -> {
                            val resId = op.string("resource_id")!!
                            if (resId in resources) return reply(409, jsonObjectOf("code" to "resource_exists"))
                            // Serialized like NStack's serializeCoreResource: the transaction actor owns what it creates.
                            resources[resId] = jsonObjectOf(
                                "id" to resId,
                                "owner_actor_id" to humanActorId,
                                "parent_resource_id" to op.string("parent_resource_id"),
                                "inherit_permissions" to (op["inherit_permissions"] ?: JsonArray(emptyList())),
                                "revision" to "1",
                                "allow_member_private_children" to (op.bool("allow_member_private_children") == true),
                            )
                            jsonObjectOf("kind" to kind, "resource_id" to resId)
                        }
                        kind == "resource_grants" -> {
                            val resId = op.string("resource_id")!!
                            val prev = resources[resId]
                            val nextRev = ((prev?.string("revision")?.toLongOrNull() ?: 1L) + 1L).toString()
                            if (prev != null) resources[resId] = JsonObject(prev + ("revision" to JsonPrimitive(nextRev)))
                            grants[resId] = op.objects("grants").orEmpty()
                            jsonObjectOf("kind" to kind, "resource_id" to resId)
                        }
                        else -> {
                            val table = op.string("table")!!
                            val rowKey = op.string("key")!!
                            val expectedVersion = op.string("expected_row_version")!!
                            // Enforce the actual installed manifest's column constraints, as NStack does.
                            manifestViolation(table, op.obj("data") ?: JsonObject(emptyMap()))?.let { code ->
                                return reply(422, jsonObjectOf("code" to code))
                            }
                            val existing = staging[table to rowKey]
                            if (expectedVersion == "0") {
                                if (existing != null) return reply(409, jsonObjectOf("code" to "row_already_exists"))
                                val containerId = op.string("container_id")!!
                                val values = op.obj("data") ?: JsonObject(emptyMap())
                                val created = JsonObject(
                                    values + mapOf(
                                        "id" to JsonPrimitive(rowKey),
                                        "workspace_id" to JsonPrimitive(workspaceId),
                                        "container_id" to JsonPrimitive(containerId),
                                        "row_version" to JsonPrimitive("1"),
                                        "created_by_actor_id" to JsonPrimitive(humanActorId),
                                        "updated_by_actor_id" to JsonPrimitive(humanActorId),
                                        "created_at" to JsonPrimitive("2026-12-01T09:05:00Z"),
                                        "updated_at" to JsonPrimitive("2026-12-01T09:05:00Z"),
                                        "deleted_at" to JsonNull,
                                    ),
                                )
                                staging[table to rowKey] = created
                                jsonObjectOf("kind" to kind, "table" to table, "row" to created)
                            } else {
                                if (existing == null || existing.string("row_version") != expectedVersion) {
                                    return reply(409, jsonObjectOf("code" to "row_conflict"))
                                }
                                val nextVer = (expectedVersion.toLong() + 1L).toString()
                                val values = op.obj("data") ?: JsonObject(emptyMap())
                                val updated = JsonObject(
                                    existing + values + mapOf(
                                        "row_version" to JsonPrimitive(nextVer),
                                        "updated_by_actor_id" to JsonPrimitive(humanActorId),
                                    ),
                                )
                                staging[table to rowKey] = updated
                                jsonObjectOf("kind" to kind, "table" to table, "row" to updated)
                            }
                        }
                    }
                }
                rows.clear()
                rows.putAll(staging)
                val responseObj = jsonObjectOf(
                    "status" to "committed",
                    "client_mutation_id" to mutationId,
                    "results" to results,
                    "access_revision" to accessRevision,
                )
                receipts[mutationId] = encoded to responseObj
                if (loseNextTxResponse) {
                    loseNextTxResponse = false
                    throw java.io.IOException("simulated network drop after server commit")
                }
                return reply(body = responseObj)
            }
            return reply(404, jsonObjectOf("code" to "unknown_route"))
        }
    }

    private fun fixture(verify: (String?) -> Unit = { check(it == cosNpub) }): Triple<SyntheticServer, LocalStore, FreshCorePersonalInboxEngine> {
        val server = SyntheticServer()
        val towerClient = TowerClient(TowerOrigin(boundary.origin), server, signer)
        val backend = CoreBackendApi(
            towerClient,
            CoreBackendBoundary(boundary.origin, boundary.signerNpub),
            serviceNpub,
        ) { CoreBackendBoundary(boundary.origin, boundary.signerNpub) }
        val intents = MemoryIntents()
        val messaging = FreshCoreMessagingClient(towerClient, boundary, backend, schema, { boundary }, intents)
        val dir = Files.createTempDirectory("personal-inbox-engine-test").toFile().also { it.deleteOnExit() }
        val dbFile = java.io.File(dir, "partition.sqlite").also { it.deleteOnExit() }
        val store = LocalStore(dbFile)
        val engine = FreshCorePersonalInboxEngine(messaging, store) { verify(it) }
        return Triple(server, store, engine)
    }

    private fun parseSignedEvent(json: String): NostrEvent {
        val obj = parseJsonObject(json.toByteArray(), "signed event")
        return NostrEvent(
            id = obj.string("id")!!,
            pubkey = obj.string("pubkey")!!,
            createdAt = obj["created_at"]!!.jsonPrimitive.long,
            kind = obj["kind"]!!.jsonPrimitive.int,
            tags = obj["tags"]!!.jsonArray.map { row -> row.jsonArray.map { it.jsonPrimitive.content } },
            content = obj.string("content")!!,
            sig = obj.string("sig")!!,
        )
    }

    private fun seedTrustedProposal(
        server: SyntheticServer,
        inboxChannelId: String,
        capture: PersonalInboxCapture,
        proposalId: String = id(500),
        option1Id: String = id(501),
        option2Id: String = id(502),
        creatorActorId: String = cosActorId,
        preparingNpub: String = cosNpub,
        assignmentRevision: String = "1",
        sourceRowVersion: String = "1",
    ): PersonalInboxProposal {
        val opt1Body = "@[Rick](mention:agent:$cosNpub) Please draft the Q3 partner brief."
        val opt1Mentions = listOf(PersonalInboxMention("agent", cosNpub, "Rick"))
        val opt2Body = "@[Rick](mention:agent:$cosNpub) Let's discuss this capture."
        val opt2Mentions = listOf(PersonalInboxMention("agent", cosNpub, "Rick"))
        val opt1 = PersonalInboxOption(
            id = option1Id, proposalId = proposalId, optionKey = "opt_1", presentationOrder = 1,
            isRecommendation = true, isChatHandoff = false,
            label = "Route to #strategy", rationale = "Matches Strategy channel",
            actionKind = "send_channel_message", payloadVersion = 1,
            destinationScopeId = strategyScopeId, destinationChannelId = strategyChannelId,
            destinationThreadId = null, destinationLabel = "Strategy / #strategy",
            preparedBody = opt1Body, preparedMentions = opt1Mentions,
            actionPayloadJson = "{}", referencedSourcesJson = "[]", preconditionsJson = "{}",
        )
        val opt2 = PersonalInboxOption(
            id = option2Id, proposalId = proposalId, optionKey = "chat_cos_dm", presentationOrder = 2,
            isRecommendation = false, isChatHandoff = true,
            label = "Talk it through with Rick", rationale = null,
            actionKind = "send_cos_dm_thread", payloadVersion = 1,
            destinationScopeId = null, destinationChannelId = null, destinationThreadId = null,
            destinationLabel = "Chief of Staff DM",
            preparedBody = opt2Body, preparedMentions = opt2Mentions,
            actionPayloadJson = "{}", referencedSourcesJson = "[]", preconditionsJson = "{}",
        )
        val digest = PersonalInboxProtocol.canonicalProposalDigest(
            captureItemId = capture.id,
            processingGeneration = capture.processingGeneration.toString(),
            sourceMessageId = capture.sourceMessageId,
            sourceRowVersion = sourceRowVersion,
            assignmentRevision = assignmentRevision,
            contractVersion = PERSONAL_INBOX_CONTRACT_VERSION,
            skillVersion = PERSONAL_INBOX_SKILL_VERSION,
            interpretation = "Route partner brief to Strategy.",
            topicsEvidence = JsonArray(emptyList()),
            coverageGaps = JsonArray(emptyList()),
            options = listOf(opt1, opt2),
        )
        server.seedRow(
            "capture_proposals",
            proposalId,
            inboxChannelId,
            creatorActorId,
            jsonObjectOf(
                "capture_item_id" to capture.id,
                "processing_generation" to capture.processingGeneration.toString(),
                "source_message_id" to capture.sourceMessageId,
                "source_row_version" to sourceRowVersion,
                "assignment_revision" to assignmentRevision,
                "preparing_actor_npub" to preparingNpub,
                "contract_version" to PERSONAL_INBOX_CONTRACT_VERSION,
                "skill_version" to PERSONAL_INBOX_SKILL_VERSION,
                "interpretation" to "Route partner brief to Strategy.",
                "topics_evidence_json" to "[]",
                "coverage_gaps_json" to "[]",
                "content_sha256" to digest,
            ),
        )
        for (opt in listOf(opt1, opt2)) {
            server.seedRow(
                "proposal_options",
                opt.id,
                inboxChannelId,
                creatorActorId,
                jsonObjectOf(
                    "proposal_id" to proposalId,
                    "option_key" to opt.optionKey,
                    "presentation_order" to opt.presentationOrder,
                    "is_recommendation" to opt.isRecommendation,
                    "is_chat_handoff" to opt.isChatHandoff,
                    "label" to opt.label,
                    "rationale" to opt.rationale,
                    "action_kind" to opt.actionKind,
                    "payload_version" to opt.payloadVersion,
                    "destination_scope_id" to opt.destinationScopeId,
                    "destination_channel_id" to opt.destinationChannelId,
                    "destination_thread_id" to opt.destinationThreadId,
                    "destination_label" to opt.destinationLabel,
                    "prepared_body" to opt.preparedBody,
                    "prepared_mentions_json" to PersonalInboxProtocol.encodeMentionsJson(opt.preparedMentions),
                    "action_payload_json" to opt.actionPayloadJson,
                    "referenced_sources_json" to opt.referencedSourcesJson,
                    "preconditions_json" to opt.preconditionsJson,
                ),
            )
        }
        return PersonalInboxProposal(
            id = proposalId,
            workspaceId = workspaceId,
            captureItemId = capture.id,
            processingGeneration = capture.processingGeneration,
            sourceMessageId = capture.sourceMessageId,
            sourceRowVersion = sourceRowVersion.toLong(),
            assignmentRevision = assignmentRevision.toLong(),
            createdByActorId = creatorActorId,
            preparingActorNpub = preparingNpub,
            contractVersion = PERSONAL_INBOX_CONTRACT_VERSION,
            skillVersion = PERSONAL_INBOX_SKILL_VERSION,
            interpretation = "Route partner brief to Strategy.",
            commentaryMessageId = null,
            topicsEvidenceJson = "[]",
            coverageGapsJson = "[]",
            contentSha256 = digest,
            options = listOf(opt1, opt2),
        )
    }

    @Test fun provisionCaptureAndAtomicSelectionVerifyLiveStateAndSignAsHuman() = runBlocking {
        val (server, store, engine) = fixture()
        val scopeId = engine.provisionSharedInboxScope()
        assertEquals(true, server.resources[scopeId]?.bool("allow_member_private_children"))

        val binding = engine.provisionPersonalInbox(cosNpub, "Rick", "autopilot")
        val channelId = FreshCoreCanonicalIds.personalInboxChannel(workspaceId, appNpub, TestKeys.NPUB)
        assertEquals(scopeId, server.resources[channelId]?.string("parent_resource_id"))
        assertEquals(cosActorId, binding.assignedCosActorId)
        assertEquals(1L, binding.assignmentRevision)

        engine.submitCapture("Draft Q3 partner comparison", "op-cap-1")
        val memberMap = mapOf(humanActorId to TestKeys.NPUB, cosActorId to cosNpub, intruderActorId to intruderNpub)
        val capture = store.reader.personalInboxActiveCards(inboxKeys, memberMap).single().capture
        assertEquals("active", capture.disposition)

        val proposal = seedTrustedProposal(server, channelId, capture)
        val selectedOption = proposal.options.first()
        val txCountBefore = server.transactions.size

        // Simulate timeout drop on first call, then idempotent replay with same operationId
        server.loseNextTxResponse = true
        try {
            engine.executeOptionSelection(capture, proposal, selectedOption, "op-sel-1")
            fail("Expected simulated IOException")
        } catch (_: java.io.IOException) {
            // expected
        }
        // Replay with exact same operationId must reuse frozen client_mutation_id without duplicate destination message
        engine.executeOptionSelection(capture, proposal, selectedOption, "op-sel-1")
        assertEquals(txCountBefore + 1, server.transactions.size)

        val processedCard = store.reader.personalInboxProcessedCards(inboxKeys, memberMap).single()
        assertEquals("processed", processedCard.capture.disposition)
        val selection = processedCard.selection!!
        assertEquals(selectedOption.preparedBody, selection.selectedOutgoingBody)
        assertNotNull(selection.signedInstructionEventJson)
        assertNotNull(selection.signedEventId)
        val signedEvent = parseSignedEvent(selection.signedInstructionEventJson!!)
        assertEquals(33358, signedEvent.kind)
        assertEquals(TestKeys.PUBKEY_HEX, signedEvent.pubkey)
        assertTrue(SignatureVerifier.verify(signedEvent))

        // Concurrent second device attempt against already-processed capture fails cleanly without signing
        val txAfter = server.transactions.size
        try {
            engine.executeOptionSelection(capture, proposal, selectedOption, "op-sel-2")
            fail("Expected 409 capture_already_processed")
        } catch (e: TowerError.Http) {
            assertEquals(409, e.status)
            assertEquals("capture_already_processed", e.code)
        }
        assertEquals(txAfter, server.transactions.size)
        store.close()
    }

    @Test fun liveSelectionTimeValidationRejectsStaleCosForeignCreatorEditedSourceAndForgedNoProposal() = runBlocking {
        val (server, store, engine) = fixture()
        engine.provisionSharedInboxScope()
        engine.provisionPersonalInbox(cosNpub, "Rick", "autopilot")
        engine.submitCapture("Check partner timeline", "op-cap-2")
        val channelId = FreshCoreCanonicalIds.personalInboxChannel(workspaceId, appNpub, TestKeys.NPUB)
        val memberMap = mapOf(humanActorId to TestKeys.NPUB, cosActorId to cosNpub, intruderActorId to intruderNpub)
        val capture = store.reader.personalInboxActiveCards(inboxKeys, memberMap).single().capture
        val proposal = seedTrustedProposal(server, channelId, capture)
        val opt1 = proposal.options.first()

        // 1. Forged no-proposal send_channel_message rejected BEFORE signing
        val txBefore = server.transactions.size
        try {
            engine.executeOptionSelection(capture, null, opt1, "op-forged-no-prop")
            fail("Expected proposal_required_for_option")
        } catch (e: PersonalInboxValidationException) {
            assertEquals("proposal_required_for_option", e.code)
        }
        assertEquals(txBefore, server.transactions.size)

        // 2. Live source message edited (row_version bumped to 2 while capture.source_row_version is 1)
        val srcMsg = server.rows["messages" to capture.sourceMessageId]!!
        server.rows["messages" to capture.sourceMessageId] = JsonObject(srcMsg + ("row_version" to JsonPrimitive("2")))
        try {
            engine.executeOptionSelection(capture, proposal, opt1, "op-stale-src")
            fail("Expected 409 capture_source_edited_stale")
        } catch (e: TowerError.Http) {
            assertEquals(409, e.status)
            assertEquals("capture_source_edited_stale", e.code)
        }
        assertEquals(txBefore, server.transactions.size)
        server.rows["messages" to capture.sourceMessageId] = srcMsg

        // 3. Server proposal created by foreign actor (not bound CoS)
        val spoofedProposal = seedTrustedProposal(
            server, channelId, capture,
            proposalId = id(600), option1Id = id(601), option2Id = id(602),
            creatorActorId = intruderActorId, preparingNpub = cosNpub,
        )
        try {
            engine.executeOptionSelection(capture, spoofedProposal, spoofedProposal.options.first(), "op-spoof")
            fail("Expected proposal_untrusted_or_stale")
        } catch (e: PersonalInboxValidationException) {
            assertEquals("proposal_untrusted_or_stale", e.code)
        }
        assertEquals(txBefore, server.transactions.size)

        // 4. Live binding assignment_revision bumped (CoS reassigned after proposal prepared)
        val bindingId = FreshCoreCanonicalIds.personalInboxBinding(workspaceId, appNpub, TestKeys.NPUB)
        val oldBinding = server.rows["inbox_bindings" to bindingId]!!
        server.rows["inbox_bindings" to bindingId] = JsonObject(oldBinding + ("assignment_revision" to JsonPrimitive("2")))
        try {
            engine.executeOptionSelection(capture, proposal, opt1, "op-stale-rev")
            fail("Expected proposal_untrusted_or_stale")
        } catch (e: PersonalInboxValidationException) {
            assertEquals("proposal_untrusted_or_stale", e.code)
        }
        assertEquals(txBefore, server.transactions.size)
        store.close()
    }

    @Test fun directCosDmCheckTreatsOnlyExact404AsAbsentAndPropagates403And500() = runBlocking {
        val (server, store, engine) = fixture()
        engine.provisionSharedInboxScope()
        engine.provisionPersonalInbox(cosNpub, "Rick", "autopilot")
        engine.submitCapture("Need to discuss roadmap", "op-cap-3")
        val memberMap = mapOf(humanActorId to TestKeys.NPUB, cosActorId to cosNpub, intruderActorId to intruderNpub)
        val capture = store.reader.personalInboxActiveCards(inboxKeys, memberMap).single().capture
        val (dmBody, dmMentions) = PersonalInboxProtocol.buildChatHandoffPayload("Need to discuss roadmap", cosNpub, "Rick")
        val dmOption = PersonalInboxOption(
            id = "direct-chat", proposalId = "", optionKey = "chat_cos_dm", presentationOrder = 1,
            isRecommendation = false, isChatHandoff = true, label = "Discuss with Rick", rationale = null,
            actionKind = "send_cos_dm_thread", payloadVersion = 1,
            destinationScopeId = null, destinationChannelId = null, destinationThreadId = null,
            destinationLabel = "Chief of Staff DM", preparedBody = dmBody, preparedMentions = dmMentions,
            actionPayloadJson = "{}", referencedSourcesJson = "[]", preconditionsJson = "{}",
        )
        val dmChannelId = FreshCoreCanonicalIds.directMessage(workspaceId, appNpub, listOf(TestKeys.NPUB, cosNpub).sorted())
        val txBefore = server.transactions.size

        // 403 on DM channel lookup must NOT silently create DM — must propagate 403!
        server.failRowStatusByKey["channels" to dmChannelId] = 403
        try {
            engine.executeOptionSelection(capture, null, dmOption, "op-dm-403")
            fail("Expected 403 propagation")
        } catch (e: TowerError.Http) {
            assertEquals(403, e.status)
        }
        assertEquals(txBefore, server.transactions.size)

        // 500 on DM channel lookup must also propagate, not create DM!
        server.failRowStatusByKey["channels" to dmChannelId] = 500
        try {
            engine.executeOptionSelection(capture, null, dmOption, "op-dm-500")
            fail("Expected 500 propagation")
        } catch (e: TowerError.Http) {
            assertEquals(500, e.status)
        }
        assertEquals(txBefore, server.transactions.size)

        // Exact 404 (absent DM) atomically creates canonical CoS DM and delivers human-signed message!
        server.failRowStatusByKey.remove("channels" to dmChannelId)
        engine.executeOptionSelection(capture, null, dmOption, "op-dm-ok")
        assertNotNull(server.rows["channels" to dmChannelId])
        assertEquals("dm", server.rows["channels" to dmChannelId]?.string("kind"))
        val updated = store.reader.personalInboxProcessedCards(inboxKeys, memberMap).single().capture
        assertEquals("processed", updated.disposition)
        store.close()
    }

    @Test fun endToEndAppLifecycleOnlineFirstCaptureOfflineReopenReconnectReadyProposalUncertainSelectionAndCosReassign() = runBlocking {
        val server = SyntheticServer()
        val dir = Files.createTempDirectory("personal-inbox-lifecycle").toFile().also { it.deleteOnExit() }
        val dbFile = java.io.File(dir, "partition.sqlite").also { it.deleteOnExit() }
        val memberMap = mapOf(
            humanActorId to TestKeys.NPUB,
            cosActorId to cosNpub,
            intruderActorId to intruderNpub,
        )
        fun openSession(): Pair<LocalStore, FreshCorePersonalInboxEngine> {
            val store = LocalStore(dbFile)
            val towerClient = TowerClient(TowerOrigin(boundary.origin), server, signer)
            val backend = CoreBackendApi(
                towerClient,
                CoreBackendBoundary(boundary.origin, boundary.signerNpub),
                serviceNpub,
            ) { CoreBackendBoundary(boundary.origin, boundary.signerNpub) }
            val intents = FreshCoreSqliteIntentStore(store)
            val messaging = FreshCoreMessagingClient(towerClient, boundary, backend, schema, { boundary }, intents)
            return store to FreshCorePersonalInboxEngine(messaging, store) { check(it == cosNpub) }
        }

        val inboxChannelId = FreshCoreCanonicalIds.personalInboxChannel(workspaceId, appNpub, TestKeys.NPUB)
        val inboxScopeId = FreshCoreCanonicalIds.personalInboxScope(workspaceId, appNpub)

        // 1. Online first capture: missing binding holds until explicit setup.
        val (store1, engine1) = openSession()
        val op1 = "11111111-1111-4111-8111-000000000001"
        val cap1Id = java.util.UUID.nameUUIDFromBytes("${boundary.id}|personal-inbox|capture-item|$op1".toByteArray()).toString()
        val msg1Id = java.util.UUID.nameUUIDFromBytes("${boundary.id}|personal-inbox|capture-message|$op1".toByteArray()).toString()
        val thr1Id = java.util.UUID.nameUUIDFromBytes("${boundary.id}|personal-inbox|capture-thread|$op1".toByteArray()).toString()
        store1.writer.enqueuePersonalInboxCapture(
            workspaceId = workspaceId, channelId = inboxChannelId,
            captureId = cap1Id, messageId = msg1Id, threadId = thr1Id, operationId = op1,
            body = "First online thought", attachmentsJson = "[]",
            payloadJson = jsonObjectOf("personal_recipient" to cosNpub, "raw_text" to "First online thought", "operation_id" to op1, "captured_at" to "2026-12-01T08:00:00Z").toString(),
            capturedAt = "2026-12-01T08:00:00Z",
        )
        assertTrue(runCatching { engine1.drainOutbox(cosNpub, "Rick", "autopilot") }.isFailure)
        engine1.ensureProvisioned(cosNpub, "Rick", "autopilot")
        val drain1 = engine1.drainOutbox(cosNpub, "Rick", "autopilot")
        assertEquals(1, drain1.flushedCount)
        assertEquals(0, drain1.remainingCount)
        assertEquals(true, server.resources[inboxScopeId]?.bool("allow_member_private_children"))
        assertEquals(inboxScopeId, server.resources[inboxChannelId]?.string("parent_resource_id"))
        assertEquals(1L, store1.reader.personalInboxBinding(inboxKeys)?.assignmentRevision)

        // 2. Offline capture #2 -> process death (close SQLite) -> reopen SQLite -> reconnect -> automatic outbox flush
        server.offline = true
        val op2 = "11111111-1111-4111-8111-000000000002"
        val cap2Id = java.util.UUID.nameUUIDFromBytes("${boundary.id}|personal-inbox|capture-item|$op2".toByteArray()).toString()
        val msg2Id = java.util.UUID.nameUUIDFromBytes("${boundary.id}|personal-inbox|capture-message|$op2".toByteArray()).toString()
        val thr2Id = java.util.UUID.nameUUIDFromBytes("${boundary.id}|personal-inbox|capture-thread|$op2".toByteArray()).toString()
        store1.writer.enqueuePersonalInboxCapture(
            workspaceId = workspaceId, channelId = inboxChannelId,
            captureId = cap2Id, messageId = msg2Id, threadId = thr2Id, operationId = op2,
            body = "Offline thought while on plane", attachmentsJson = "[]",
            payloadJson = jsonObjectOf("personal_recipient" to cosNpub, "raw_text" to "Offline thought while on plane", "operation_id" to op2, "captured_at" to "2026-12-01T09:00:00Z").toString(),
            capturedAt = "2026-12-01T09:00:00Z",
        )
        val offlineDrain = runCatching { engine1.drainOutbox(cosNpub, "Rick", "autopilot") }.getOrNull()
        assertEquals(1, store1.reader.pendingPersonalInboxOutbox(workspaceId).size)
        // Simulate process death & reopen!
        store1.close()

        val (store2, engine2) = openSession()
        // Cached offline card is visible immediately before network returns!
        val cachedBeforeReconnect = store2.reader.personalInboxActiveCards(inboxKeys, memberMap)
        assertEquals(listOf(cap1Id, cap2Id), cachedBeforeReconnect.map { it.capture.id })
        assertTrue(cachedBeforeReconnect[1].isPendingOffline)

        // Reconnect: drainOutbox flushes exact op2 to server
        server.offline = false
        val reconnectDrain = engine2.drainOutbox(cosNpub, "Rick", "autopilot")
        assertEquals(1, reconnectDrain.flushedCount)
        assertEquals(0, reconnectDrain.remainingCount)
        assertEquals(0, store2.reader.pendingPersonalInboxOutbox(workspaceId).size)

        // 3. CoS publishes proposal on server -> targeted syncInbox() projects Ready card into SQLite
        val syncedCap2 = store2.reader.personalInboxActiveCards(inboxKeys, memberMap).first { it.capture.id == cap2Id }.capture
        val proposal = seedTrustedProposal(server, inboxChannelId, syncedCap2)
        val syncRes = engine2.syncInbox(cosNpub, "Rick", "autopilot")
        assertEquals(2, syncRes.captureCount)
        assertEquals(1, syncRes.proposalCount)
        val readyCard = store2.reader.personalInboxActiveCards(inboxKeys, memberMap).first { it.capture.id == cap2Id }
        assertEquals(PreparationDisplayState.READY, readyCard.preparationState)
        assertEquals(proposal.id, readyCard.proposal?.id)

        // 4. Selection fails mid-flight (network drop after server commit) -> close/reopen -> drain replays EXACT operationId
        val chosenOption = readyCard.proposal!!.options.first()
        val selOpId = "22222222-2222-4222-8222-000000000001"
        val selPayload = PersonalInboxProtocol.pinRecipient(PersonalInboxProtocol.encodeSelectionOutboxPayload(readyCard.capture, readyCard.proposal, chosenOption), cosNpub)
        assertTrue(store2.writer.enqueuePersonalInboxSelection(workspaceId, cap2Id, 1L, selOpId, selPayload))
        val txCountBeforeSelect = server.transactions.size
        server.loseNextTxResponse = true
        val uncertainDrain = engine2.drainOutbox(cosNpub, "Rick", "autopilot", onlyCaptureItemId = cap2Id)
        assertEquals(0, uncertainDrain.flushedCount)
        assertEquals(1, uncertainDrain.remainingCount)
        assertEquals("uncertain", store2.reader.pendingPersonalInboxOutbox(workspaceId).single().state)
        // Reopen app process after uncertain selection
        store2.close()

        val (store3, engine3) = openSession()
        val reconcileDrain = engine3.drainOutbox(cosNpub, "Rick", "autopilot", includeFailed = true, onlyCaptureItemId = cap2Id)
        assertEquals(1, reconcileDrain.flushedCount)
        assertEquals(0, reconcileDrain.remainingCount)
        // Server received EXACTLY ONE selection transaction (frozen client_mutation_id replayed!)
        assertEquals(txCountBeforeSelect + 1, server.transactions.size)
        assertEquals(listOf(cap1Id), store3.reader.personalInboxActiveCards(inboxKeys, memberMap).map { it.capture.id })
        val processed = store3.reader.personalInboxProcessedCards(inboxKeys, memberMap).single()
        assertEquals(cap2Id, processed.capture.id)
        assertEquals(strategyChannelId, processed.handoff?.destinationChannelId)

        // 5. CoS reassignment reconciles binding & bumps assignment_revision to 2
        engine3.ensureProvisioned(intruderNpub, "Atlas", "cloud")
        val reassigned = store3.reader.personalInboxBinding(inboxKeys)!!
        assertEquals(intruderNpub, reassigned.assignedCosNpub)
        assertEquals("cloud", reassigned.runtimeKind)
        assertEquals(2L, reassigned.assignmentRevision)
        store3.close()
    }

    @Test fun foreignOrMisplacedInboxIsNeverAdoptedAndNeverReceivesACapture() = runBlocking {
        val scopeId = FreshCoreCanonicalIds.personalInboxScope(workspaceId, appNpub)
        val channelId = inboxKeys.channelId
        val bindingId = inboxKeys.bindingId
        fun resource(id: String, owner: String, parent: String?, inherit: List<String> = emptyList(), allowChildren: Boolean = false) =
            jsonObjectOf("id" to id, "owner_actor_id" to owner, "parent_resource_id" to parent, "inherit_permissions" to inherit,
                "revision" to "1", "allow_member_private_children" to allowChildren)
        val forgedBinding = jsonObjectOf(
            "owner_actor_id" to humanActorId, "owner_npub" to TestKeys.NPUB, "inbox_scope_id" to scopeId,
            "assigned_cos_actor_id" to intruderActorId, "assigned_cos_npub" to intruderNpub, "assignment_revision" to "1",
            "runtime_kind" to "autopilot", "provisioning_state" to "active",
        )
        suspend fun queue(store: LocalStore, op: String) = store.writer.enqueuePersonalInboxCapture(
            workspaceId = workspaceId, channelId = channelId,
            captureId = java.util.UUID.nameUUIDFromBytes("${boundary.id}|personal-inbox|capture-item|$op".toByteArray()).toString(),
            messageId = java.util.UUID.nameUUIDFromBytes("${boundary.id}|personal-inbox|capture-message|$op".toByteArray()).toString(),
            threadId = java.util.UUID.nameUUIDFromBytes("${boundary.id}|personal-inbox|capture-thread|$op".toByteArray()).toString(),
            operationId = op, body = "Private thought", attachmentsJson = "[]",
            payloadJson = jsonObjectOf("personal_recipient" to cosNpub, "raw_text" to "Private thought", "operation_id" to op, "captured_at" to "2026-12-01T08:00:00Z").toString(),
            capturedAt = "2026-12-01T08:00:00Z",
        )

        // 1. Another actor pre-created this viewer's canonical channel (readable to the viewer) and forged a binding
        //    claiming the viewer as owner. The capture must stay local; nothing is written there.
        run {
            val (server, store, engine) = fixture()
            server.resources[scopeId] = resource(scopeId, humanActorId, null, allowChildren = true)
            server.resources[channelId] = resource(channelId, intruderActorId, scopeId)
            server.seedRow("inbox_bindings", bindingId, channelId, intruderActorId, forgedBinding)
            val op = "55555555-5555-4555-8555-000000000001"
            queue(store, op)
            val error = runCatching { engine.drainOutbox(cosNpub, "Rick", "autopilot") }.exceptionOrNull()
            assertEquals("inbox_channel_foreign_owner", (error as? PersonalInboxValidationException)?.code)
            assertTrue(server.rows.keys.none { it.first == "capture_items" || it.first == "messages" && it.second != strategyChannelId })
            assertEquals(op, store.reader.retryablePersonalInboxOutbox(workspaceId, includeFailed = true).single().operationId)
            assertNull("forged binding never enters the local Inbox", store.reader.personalInboxBinding(inboxKeys))
            store.close()
        }
        // 2. Own channel but a binding row stamped by another creator (owner fields forged) is refused.
        run {
            val (server, store, engine) = fixture()
            server.resources[scopeId] = resource(scopeId, humanActorId, null, allowChildren = true)
            server.resources[channelId] = resource(channelId, humanActorId, scopeId)
            server.seedRow("inbox_bindings", bindingId, channelId, intruderActorId, forgedBinding)
            val error = runCatching { engine.ensureProvisioned(cosNpub, "Rick", "autopilot") }.exceptionOrNull()
            assertEquals("inbox_binding_foreign", (error as? PersonalInboxValidationException)?.code)
            store.close()
        }
        // 3. Unexpected placement: wrong parent, or inheriting permissions from the shared scope.
        for ((placement, expected) in listOf(
            resource(channelId, humanActorId, strategyScopeId) to "inbox_channel_parent_mismatch",
            resource(channelId, humanActorId, scopeId, inherit = listOf("read")) to "inbox_channel_inherits_permissions",
        )) {
            val (server, store, engine) = fixture()
            server.resources[scopeId] = resource(scopeId, humanActorId, null, allowChildren = true)
            server.resources[channelId] = placement
            server.seedRow("inbox_bindings", bindingId, channelId, humanActorId, forgedBinding)
            val error = runCatching { engine.ensureProvisioned(cosNpub, "Rick", "autopilot") }.exceptionOrNull()
            assertEquals(expected, (error as? PersonalInboxValidationException)?.code)
            store.close()
        }
        // 3b. Own, correctly placed channel whose direct grants reach beyond the owner and the assigned CoS contributor.
        fun grant(type: String, id: String, manage: Boolean = false) =
            jsonObjectOf("principal_type" to type, "principal_id" to id, "read" to true, "write" to true, "manage" to manage)
        for (extra in listOf(
            listOf(grant("actor", cosActorId), grant("actor", intruderActorId)),
            listOf(grant("actor", cosActorId), grant("workspace", workspaceId)),
            listOf(grant("actor", cosActorId, manage = true)),
        )) {
            val (server, store, engine) = fixture()
            server.resources[scopeId] = resource(scopeId, humanActorId, null, allowChildren = true)
            server.resources[channelId] = resource(channelId, humanActorId, scopeId)
            server.grants[channelId] = extra
            server.seedRow("inbox_bindings", bindingId, channelId, humanActorId, JsonObject(forgedBinding + ("assigned_cos_actor_id" to JsonPrimitive(cosActorId))))
            val error = runCatching { engine.ensureProvisioned(cosNpub, "Rick", "autopilot") }.exceptionOrNull()
            assertEquals(extra.toString(), "inbox_channel_unexpected_grants", (error as? PersonalInboxValidationException)?.code)
            store.close()
        }
        // 3c. Agent enrollment grants the agent first; assigning exactly that agent is allowed and replaces the grant list,
        //     while assigning someone else over that grant is still refused.
        for ((assign, expected) in listOf(cosNpub to null, intruderNpub to "inbox_channel_unexpected_grants")) {
            val (server, store, engine) = fixture()
            server.resources[scopeId] = resource(scopeId, humanActorId, null, allowChildren = true)
            server.resources[channelId] = resource(channelId, humanActorId, scopeId)
            server.grants[channelId] = listOf(grant("actor", cosActorId))
            server.seedRow("inbox_bindings", bindingId, channelId, humanActorId, JsonObject(forgedBinding + mapOf(
                "assigned_cos_actor_id" to JsonNull, "assigned_cos_npub" to JsonNull, "assignment_revision" to JsonPrimitive("0"),
                "provisioning_state" to JsonPrimitive("unassigned"))))
            val error = runCatching { engine.ensureProvisioned(assign, "Agent", "autopilot") }.exceptionOrNull()
            assertEquals(error?.toString(), expected, (error as? PersonalInboxValidationException)?.code ?: error?.toString())
            if (expected == null) assertEquals(listOf(cosActorId), server.grants[channelId]!!.map { it.string("principal_id") })
            store.close()
        }
        // 4. A newer readable foreign binding/capture projected by sync never replaces or joins the viewer's Inbox.
        run {
            val (_, store, engine) = fixture()
            engine.provisionPersonalInbox(cosNpub, "Rick", "autopilot")
            val own = store.reader.personalInboxBinding(inboxKeys)!!
            val foreign = PersonalInboxKeys.of(workspaceId, appNpub, intruderNpub)
            store.writer.upsertPersonalInboxRow(workspaceId, "inbox_bindings", JsonObject(forgedBinding + mapOf(
                "id" to JsonPrimitive(foreign.bindingId), "container_id" to JsonPrimitive(foreign.channelId), "row_version" to JsonPrimitive("99"))))
            store.writer.upsertPersonalInboxRow(workspaceId, "capture_items", jsonObjectOf(
                "id" to id(900), "container_id" to foreign.channelId, "source_message_id" to id(901), "source_thread_id" to id(902),
                "source_row_version" to "1", "captured_at" to "2026-12-01T07:00:00Z", "processing_generation" to "1",
                "disposition" to "active", "row_version" to "1"))
            assertEquals(own, store.reader.personalInboxBinding(inboxKeys))
            assertTrue(store.reader.personalInboxActiveCards(inboxKeys, emptyMap()).none { it.capture.id == id(900) })
            store.close()
        }
    }

    @Test fun legacyAndStaleCapturesNeverRepairLiveBinding() = runBlocking {
        var checks = 0
        val (server, store, engine) = fixture { check(++checks == 1) }
        engine.ensureProvisioned(cosNpub, "Rick", "autopilot")
        fun stable(kind: String, op: String) = java.util.UUID.nameUUIDFromBytes("${boundary.id}|personal-inbox|$kind|$op".toByteArray()).toString()
        for (op in listOf("legacy", "one", "two")) {
            val payload = jsonObjectOf("raw_text" to op).toString()
            store.writer.enqueuePersonalInboxCapture(workspaceId, inboxKeys.channelId, stable("capture-item", op),
                stable("capture-message", op), stable("capture-thread", op), op, op, "[]",
                if (op == "legacy") payload else PersonalInboxProtocol.pinRecipient(payload, cosNpub), "2026-12-01T08:00:00Z")
        }
        assertTrue(runCatching { engine.drainOutbox(cosNpub) }.isFailure)
        assertEquals(2, checks)
        assertEquals(2, store.reader.retryablePersonalInboxOutbox(workspaceId, true).size)
        engine.reassignChiefOfStaff(intruderNpub, "Atlas")
        val before = server.transactions.size
        assertTrue(runCatching { engine.drainOutbox(cosNpub) }.isFailure)
        engine.syncInbox(cosNpub, "Rick", "autopilot", true)
        assertEquals(before, server.transactions.size)
        assertEquals(intruderNpub, store.reader.personalInboxBinding(inboxKeys)?.assignedCosNpub)
        store.close()
    }

    @Test fun wrongInboxProfileBlockedBeforeApprovalAndSavedRetry() = runBlocking {
        val server = SyntheticServer()
        val client = TowerClient(TowerOrigin(boundary.origin), server, signer)
        val backend = CoreBackendApi(client, CoreBackendBoundary(boundary.origin, boundary.signerNpub), serviceNpub) {
            CoreBackendBoundary(boundary.origin, boundary.signerNpub)
        }
        val intents = MemoryIntents()
        val checked = mutableListOf<String>()
        val controller = FreshCoreAgentEnrollment(client, boundary, backend, schema, { boundary }, intents) {
            checked += it
            check(it == cosNpub) { "wrong profile" }
        }
        val review = FreshCoreAgentEnrollment.Review(jsonObjectOf("channel_id" to inboxKeys.channelId, "bot_npub" to intruderNpub))
        suspend fun reject(candidate: FreshCoreAgentEnrollment.Review) {
            assertEquals("wrong profile", runCatching { controller.approve(candidate) }.exceptionOrNull()?.message)
        }
        reject(review)
        assertNull(controller.pending())
        assertTrue(intents.compareAndSet(boundary, "agent-enrollment:pending", null, review.value.toString()))
        reject(checkNotNull(controller.pending()))
        assertEquals(listOf(intruderNpub, intruderNpub), checked)
        assertTrue(server.transactions.isEmpty())
    }

    @Test fun failedBindingCompletionCanResumeWithTheGrantedAgent() = runBlocking {
        val (server, store, engine) = fixture()
        try {
            engine.ensureProvisioned(null, null, null)
            server.grants[inboxKeys.channelId] = listOf(jsonObjectOf("principal_type" to "actor",
                "principal_id" to cosActorId, "read" to true, "write" to true, "manage" to false))
            server.forceRowConflictOnNextTx = true
            assertTrue(runCatching { engine.ensureProvisioned(cosNpub, "Rick", "autopilot") }.isFailure)
            assertNull(store.reader.personalInboxBinding(inboxKeys)?.assignedCosNpub)
            val resumed = engine.ensureProvisioned(cosNpub, "Rick", "autopilot")
            assertEquals(cosNpub, resumed.assignedCosNpub)
            assertEquals("autopilot", resumed.runtimeKind)
            assertEquals(listOf(cosActorId), server.grants.getValue(inboxKeys.channelId).map { it.string("principal_id") })
        } finally { store.close() }
    }

    private suspend fun pregrant(server: SyntheticServer, store: LocalStore, actor: String, npub: String,
        change: (JsonObject) -> JsonObject = { it }) {
        val channel = inboxKeys.channelId
        val resource = server.resources.getValue(channel)
        val grants = server.grants[channel].orEmpty()
        val review = jsonObjectOf("channel_id" to channel, "operation_id" to "switch", "manager_actor" to humanActorId,
            "bot_npub" to npub, "channel_resource" to resource, "source_write" to true, "channel_grants" to grants)
        assertTrue(FreshCoreSqliteIntentStore(store).compareAndSet(boundary, "agent-enrollment:pending", null, change(review).toString()))
        server.resources[channel] = JsonObject(resource + ("revision" to JsonPrimitive((resource.string("revision")!!.toLong() + 1).toString())))
        server.grants[channel] = grants + listOf(jsonObjectOf("principal_type" to "actor", "principal_id" to actor,
            "read" to true, "write" to true, "manage" to false))
    }

    @Test fun interruptedReplacementResumesOrRemovesBothEvenAfterFailedSwitch() = runBlocking {
        for (finish in listOf(false, true)) for (failedSwitch in listOf(false, true)) {
            var choice: String? = intruderNpub
            val (server, store, engine) = fixture { check(choice == it) }
            try {
                engine.ensureProvisioned(cosNpub, "Rick", "autopilot")
                val channel = inboxKeys.channelId
                pregrant(server, store, intruderActorId, intruderNpub)
                suspend fun switch() = engine.ensureProvisioned(intruderNpub, "Atlas", "autopilot")
                assertTrue(runCatching { engine.disconnectExisting() }.isFailure)
                if (failedSwitch) {
                    server.forceRowConflictOnNextTx = true
                    assertTrue(runCatching { switch() }.isFailure)
                }
                assertEquals(2, server.grants.getValue(channel).size)
                if (finish) {
                    repeat(2) { assertEquals(intruderNpub, switch().assignedCosNpub) }
                    assertEquals(listOf(intruderActorId), server.grants.getValue(channel).map { it.string("principal_id") })
                }
                choice = null
                server.forceRowConflictOnNextTx = true
                assertTrue(runCatching { engine.disconnectExisting() }.isFailure)
                val before = server.transactions.size
                repeat(2) { engine.disconnectExisting() }
                assertEquals(before + 1, server.transactions.size)
                assertTrue(server.grants.getValue(channel).isEmpty())
                assertNull(store.reader.personalInboxBinding(inboxKeys)!!.assignedCosNpub)
                assertTrue(FreshCoreSqliteIntentStore(store).load(boundary, "agent-enrollment:pending")!!.contains("superseded"))
            } finally { store.close() }
        }
    }

    @Test fun lostReplacementRemovalReplyReprojectsUnassignedWithoutAnotherWrite() = runBlocking {
        val (server, store, engine) = fixture { }
        try {
            engine.ensureProvisioned(cosNpub, "Rick", "autopilot")
            pregrant(server, store, intruderActorId, intruderNpub)
            server.loseNextTxResponse = true
            assertTrue(runCatching { engine.disconnectExisting() }.isFailure)
            val before = server.transactions.size
            engine.disconnectExisting()
            assertEquals(before, server.transactions.size)
            assertNull(store.reader.personalInboxBinding(inboxKeys)!!.assignedCosNpub)
            assertTrue(server.grants.getValue(inboxKeys.channelId).isEmpty())
        } finally { store.close() }
    }

    @Test fun removalRejectsUnprovenReplacementAndUnexpectedGrantsWithoutWriting() = runBlocking {
        for (fault in listOf("completed", "channel_id", "manager_actor", "bot_npub", "source_write", "revision",
            "read", "write", "manage", "principal_type", "duplicate", "extra", "missing", "snapshot")) {
            val (server, store, engine) = fixture { }
            try {
                engine.ensureProvisioned(cosNpub, "Rick", "autopilot")
                val channel = inboxKeys.channelId
                pregrant(server, store, intruderActorId, intruderNpub) { review ->
                    when (fault) {
                        "completed" -> JsonObject(review + (fault to JsonPrimitive(true)))
                        "source_write" -> JsonObject(review + (fault to JsonPrimitive(false)))
                        "channel_id", "manager_actor", "bot_npub" -> JsonObject(review + (fault to JsonPrimitive("foreign")))
                        "missing" -> jsonObjectOf()
                        "snapshot" -> JsonObject(review + ("channel_grants" to JsonArray(emptyList())))
                        else -> review
                    }
                }
                val grants = server.grants[channel].orEmpty()
                val b = grants.last()
                when (fault) {
                    "revision" -> server.resources[channel] = JsonObject(server.resources.getValue(channel) + ("revision" to JsonPrimitive("99")))
                    "duplicate" -> server.grants[channel] = grants + listOf(b)
                    "extra" -> server.grants[channel] = grants + listOf(JsonObject(b + ("principal_id" to JsonPrimitive("third"))))
                    "read", "write", "manage", "principal_type" -> server.grants[channel] = grants.dropLast(1) +
                        listOf(JsonObject(b + (fault to JsonPrimitive(fault == "manage"))))
                }
                val before = server.transactions.size
                assertTrue(fault, runCatching { engine.ensureProvisioned(intruderNpub, "Atlas", "autopilot") }.isFailure)
                val failure = runCatching { engine.disconnectExisting() }.exceptionOrNull()
                assertEquals(fault, "inbox_channel_unexpected_grants", (failure as? PersonalInboxValidationException)?.code)
                assertEquals(before, server.transactions.size)
            } finally { store.close() }
        }
    }

    @Test fun removeRetriesInterruptedEnrollmentWithUnassignedOrMissingBinding() = runBlocking {
        for (missing in listOf(false, true)) {
            var confirmed = false
            val (server, store, engine) = fixture { check(confirmed && it == null) }
            try {
                engine.ensureProvisioned(null, null, null)
                if (missing) server.rows.remove("inbox_bindings" to inboxKeys.bindingId)
                val channel = inboxKeys.channelId
                pregrant(server, store, cosActorId, cosNpub)
                val before = server.transactions.size
                assertTrue(runCatching { engine.disconnectExisting() }.isFailure)
                assertEquals(before, server.transactions.size)
                confirmed = true
                engine.disconnectExisting()
                engine.disconnectExisting()
                assertEquals(before + 1, server.transactions.size)
                assertTrue(server.grants.getValue(channel).isEmpty())
                if (missing) assertNull(server.rows["inbox_bindings" to inboxKeys.bindingId])
            } finally { store.close() }
        }
    }

    @Test fun clearFailureDoesNotAuthorizeBackgroundReconciliation() = runBlocking {
        var confirmed = false
        val (server, store, engine) = fixture { check(confirmed && it == null) }
        engine.ensureProvisioned(cosNpub, "Rick", "autopilot")
        val before = server.transactions.size
        assertTrue(runCatching { engine.disconnectExisting() }.isFailure)
        engine.syncInbox(null, null, null, true, true)
        assertEquals(before, server.transactions.size)
        assertEquals(cosNpub, store.reader.personalInboxBinding(inboxKeys)?.assignedCosNpub)
        confirmed = true
        engine.disconnectExisting()
        assertNull(store.reader.personalInboxBinding(inboxKeys)?.assignedCosNpub)
        store.close()
    }

    @Test fun ownerRetryPreparesAFailedPreparationAgainExactlyOnceAndNeverBumpsPendingOperations() = runBlocking {
        val (server, store, engine) = fixture()
        val channelId = inboxKeys.channelId
        fun stable(kind: String, op: String) = java.util.UUID.nameUUIDFromBytes("${boundary.id}|personal-inbox|$kind|$op".toByteArray()).toString()
        engine.ensureProvisioned(cosNpub, "Rick", "autopilot")
        suspend fun capture(op: String) {
            store.writer.enqueuePersonalInboxCapture(workspaceId, channelId, stable("capture-item", op), stable("capture-message", op),
                stable("capture-thread", op), op, "Thought $op", "[]",
                jsonObjectOf("personal_recipient" to cosNpub, "raw_text" to "Thought $op", "operation_id" to op, "captured_at" to "2026-12-01T08:00:00Z").toString(), "2026-12-01T08:00:00Z")
            assertEquals(1, engine.drainOutbox(cosNpub, "Rick", "autopilot").flushedCount)
        }
        fun prep(captureId: String, generation: Long, status: String, lease: String = "2026-01-01T00:00:00Z") = server.seedRow(
            "capture_preparations", java.util.UUID.randomUUID().toString(), channelId, cosActorId, jsonObjectOf(
                "capture_item_id" to captureId, "processing_generation" to generation.toString(), "assignment_revision" to "1",
                "assigned_producer_actor_id" to cosActorId, "status" to status, "lease_expires_at" to lease))
        fun serverCapture(id: String) = server.rows["capture_items" to id]!!
        suspend fun retry(captureId: String, generation: Long, op: String = java.util.UUID.randomUUID().toString()) =
            store.writer.enqueuePersonalInboxRetry(workspaceId, captureId, generation, op,
                jsonObjectOf("personal_recipient" to cosNpub, "capture_item_id" to captureId, "processing_generation" to generation.toString()).toString())

        val opA = "77777777-7777-4777-8777-000000000001"; capture(opA); val cap = stable("capture-item", opA)
        val before = serverCapture(cap)
        prep(cap, 1, "failed"); engine.syncInbox(cosNpub, "Rick", "autopilot")
        assertEquals(PreparationDisplayState.FAILED, store.reader.personalInboxActiveCards(inboxKeys, emptyMap()).single().preparationState)

        // 1. Failed current preparation: one CAS advance, original message/source/time kept, proposal cleared.
        assertTrue(retry(cap, 1)); assertEquals(1, engine.drainOutbox(cosNpub, "Rick", "autopilot").flushedCount)
        val after = serverCapture(cap)
        assertEquals("2", after.string("processing_generation")); assertNull(after.string("active_proposal_id"))
        for (k in listOf("source_message_id", "source_thread_id", "source_row_version", "captured_at")) assertEquals(k, before[k], after[k])
        assertEquals(2L, store.reader.personalInboxActiveCards(inboxKeys, emptyMap()).single().capture.processingGeneration)
        val committed = server.transactions.size

        // 2. A stale double tap / second device for the old generation reconciles; nothing advances again.
        assertTrue(retry(cap, 1)); engine.drainOutbox(cosNpub, "Rick", "autopilot")
        assertEquals("2", serverCapture(cap).string("processing_generation")); assertEquals(committed, server.transactions.size)
        assertTrue(store.reader.retryablePersonalInboxOutbox(workspaceId, includeFailed = true).isEmpty())

        // 3. A concurrent change at commit (CAS conflict) completes without a bump.
        prep(cap, 2, "expired"); server.forceRowConflictOnNextTx = true
        assertTrue(retry(cap, 2)); engine.drainOutbox(cosNpub, "Rick", "autopilot")
        assertEquals("2", serverCapture(cap).string("processing_generation"))
        assertTrue(store.reader.retryablePersonalInboxOutbox(workspaceId, includeFailed = true).isEmpty())

        // 4. Lost answer after commit: the same frozen operation replays; the generation advances once.
        val opC = "77777777-7777-4777-8777-0000000000c0"
        server.loseNextTxResponse = true
        assertTrue(retry(cap, 2, opC)); engine.drainOutbox(cosNpub, "Rick", "autopilot")
        assertEquals("uncertain", store.reader.retryablePersonalInboxOutbox(workspaceId, includeFailed = true).single().state)
        val afterLost = server.transactions.size
        engine.drainOutbox(cosNpub, "Rick", "autopilot", includeFailed = true)
        assertEquals("3", serverCapture(cap).string("processing_generation")); assertEquals(afterLost, server.transactions.size)

        // 5. An active (unexpired) preparation is not prepared again.
        prep(cap, 3, "preparing", lease = "2999-01-01T00:00:00Z")
        assertTrue(retry(cap, 3)); engine.drainOutbox(cosNpub, "Rick", "autopilot")
        assertEquals("3", serverCapture(cap).string("processing_generation"))

        // 6. A pending selection or local capture keeps its exact operation; re-preparation is refused locally.
        engine.syncInbox(cosNpub, "Rick", "autopilot")
        val card = store.reader.personalInboxActiveCards(inboxKeys, emptyMap()).single()
        assertTrue(store.writer.enqueuePersonalInboxSelection(workspaceId, cap, card.capture.processingGeneration, "sel-op",
            PersonalInboxProtocol.encodeSelectionOutboxPayload(card.capture, null, PersonalInboxOption("archive_capture", "", "archive_capture", 99,
                false, false, "Archive", null, "archive_capture", 1, null, null, null, "Archived", "Archive capture", emptyList(), "{}", "[]", "{}"))))
        assertFalse(retry(cap, card.capture.processingGeneration))
        server.offline = true
        val opD = "77777777-7777-4777-8777-0000000000d0"
        store.writer.enqueuePersonalInboxCapture(workspaceId, channelId, stable("capture-item", opD), stable("capture-message", opD),
            stable("capture-thread", opD), opD, "Offline", "[]", jsonObjectOf("personal_recipient" to cosNpub, "raw_text" to "Offline", "operation_id" to opD).toString(), "2026-12-01T09:00:00Z")
        assertFalse(retry(stable("capture-item", opD), 1))
        store.close()
    }

    @Test fun assignedChiefOfStaffWithoutRuntimePersistsOnlyManifestValidStates() = runBlocking {
        val (server, store, engine) = fixture()
        // Assigned CoS, runtime not yet chosen: persisted state stays a manifest enum value; the UI derives "runtime
        // setup required" from the null runtime_kind.
        val binding = engine.provisionPersonalInbox(cosNpub, "Rick", runtimeKind = null)
        assertEquals("active", binding.provisioningState)
        assertNull(binding.runtimeKind)
        assertEquals(cosNpub, binding.assignedCosNpub)
        val unassigned = engine.reassignChiefOfStaff(null)
        assertEquals("unassigned", unassigned.provisioningState)
        val reassigned = engine.reassignChiefOfStaff(intruderNpub, "Atlas", runtimeKind = null)
        assertEquals("active", reassigned.provisioningState)
        assertNull(reassigned.runtimeKind)
        val bindingRow = server.rows.entries.single { it.key.first == "inbox_bindings" }.value
        assertEquals("active", bindingRow.string("provisioning_state"))
        assertTrue(server.manifestRejections.toString(), server.manifestRejections.isEmpty())
        store.close()
    }

    /**
     * Production lifecycle, not helper calls: a real [studio.otherstuff.ambulando.core.workspaces.WorkspaceRuntime]
     * (validation, write gate, foreground catch-up poll, pause, network-return resume) owns the partition; its
     * application runtime exposes the real engine's outbox exactly as CoreConnectionHost wires it. Nothing here
     * opens or calls the Inbox screen, switches workspace or regenerates an operation ID.
     */
    @Test fun openValidatedWorkspaceDrainsQueuedInboxWorkThroughRuntimeAcrossOutageWithoutSwitchOrNewIds() = runBlocking {
        val sample = studio.otherstuff.ambulando.core.sample.SampleTower(
            studio.otherstuff.ambulando.core.support.tempDir(), originUrl = boundary.origin,
        ).also { it.prepare(TestKeys.NPUB) }
        val inbox = SyntheticServer()
        val catchUps = java.util.concurrent.atomic.AtomicInteger()
        val http = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                return sample.send(request)
            }
        }
        val events = object : EventStreamTransport {
            override suspend fun open(request: HttpRequest) = sample.events.open(request)
        }
        val identity = studio.otherstuff.ambulando.core.support.makeIdentity()
        val scheduler = studio.otherstuff.ambulando.core.sync.SyncEngine(maxConcurrent = 4, maxPerGroup = 3)
        val catalog = LocalStore(studio.otherstuff.ambulando.core.support.tempDir())
        val pool = studio.otherstuff.ambulando.core.store.WorkspaceStorePool(catalog, java.io.File(studio.otherstuff.ambulando.core.support.tempDir(), "Workspaces"))
        val engines = java.util.Collections.synchronizedList(ArrayList<FreshCorePersonalInboxEngine>())
        fun application(store: LocalStore): studio.otherstuff.ambulando.core.workspaces.WorkspaceApplicationRuntime {
            val towerClient = TowerClient(TowerOrigin(boundary.origin), inbox, signer)
            val backend = CoreBackendApi(towerClient, CoreBackendBoundary(boundary.origin, boundary.signerNpub), serviceNpub) {
                CoreBackendBoundary(boundary.origin, boundary.signerNpub)
            }
            val messaging = FreshCoreMessagingClient(towerClient, boundary, backend, schema, { boundary }, FreshCoreSqliteIntentStore(store))
            val engine = FreshCorePersonalInboxEngine(messaging, store) { check(it == cosNpub) }.also { engines += it }
            return object : studio.otherstuff.ambulando.core.workspaces.WorkspaceApplicationRuntime {
                override val transport: HttpTransport = http
                override suspend fun catchUp() {
                    catchUps.incrementAndGet()
                    if (inbox.offline) throw java.io.IOException("simulated outage during catch-up")
                }
                override suspend fun hasPendingWrites() =
                    store.reader.retryablePersonalInboxOutbox(boundary.workspaceId, includeFailed = false).isNotEmpty()
                override suspend fun drainPendingWrites() {
                    val binding = store.reader.personalInboxBinding(inboxKeys)
                    engine.drainOutbox(binding?.assignedCosNpub, binding?.assignedCosDisplayName, binding?.runtimeKind)
                }
            }
        }
        val runtimes = studio.otherstuff.ambulando.core.workspaces.WorkspaceRuntimes(catalog, pool) { hook ->
            studio.otherstuff.ambulando.core.workspaces.RuntimeEnvironment(
                scheduler, identity, http, events, null,
                studio.otherstuff.ambulando.core.support.tempDir(), studio.otherstuff.ambulando.core.support.tempDir(),
                studio.otherstuff.ambulando.core.support.tempDir(), null, kotlinx.coroutines.Dispatchers.Unconfined, hook,
                applicationRuntime = { _, _, store -> application(store) },
            )
        }
        try { kotlinx.coroutines.withTimeout(90_000) {
            val connection = studio.otherstuff.ambulando.core.sync.WorkspaceSync(catalog, scheduler, identity, http).connect(sample.origin)
            runtimes.discover(connection, studio.otherstuff.ambulando.core.sync.SyncPriority.USER, true)
            scheduler.waitUntilIdle()
            val workspace = catalog.reader.workspaces(connection.id).first { it.id == workspaceId }
            val runtime = runtimes.enable(connection, workspace)
            waitFor(20_000) { runtime.canSend }
            assertEquals(boundary, runtime.boundary)
            runtime.setForeground(true)
            val store = runtime.store
            val inboxChannelId = FreshCoreCanonicalIds.personalInboxChannel(workspaceId, appNpub, TestKeys.NPUB)
            fun stableId(kind: String, op: String) =
                java.util.UUID.nameUUIDFromBytes("${boundary.id}|personal-inbox|$kind|$op".toByteArray()).toString()
            suspend fun queueCapture(op: String, text: String) = store.writer.enqueuePersonalInboxCapture(
                workspaceId = workspaceId, channelId = inboxChannelId,
                captureId = stableId("capture-item", op), messageId = stableId("capture-message", op), threadId = stableId("capture-thread", op),
                operationId = op, body = text, attachmentsJson = "[]",
                payloadJson = jsonObjectOf("personal_recipient" to cosNpub, "raw_text" to text, "operation_id" to op, "captured_at" to "2026-12-01T08:00:00Z").toString(),
                capturedAt = "2026-12-01T08:00:00Z",
            )
            suspend fun pending() = store.reader.retryablePersonalInboxOutbox(workspaceId, includeFailed = true)
            fun capturesOnServer() = inbox.rows.keys.filter { it.first == "capture_items" }.map { it.second }.toSet()

            // 1. Online: explicit Connect precedes background sending.
            engines.last().ensureProvisioned(cosNpub, "Rick", "autopilot")
            val op1 = "33333333-3333-4333-8333-000000000001"
            queueCapture(op1, "Thought while online")
            runtime.kickSenders()
            waitFor(10_000) { pending().isEmpty() }
            assertEquals(setOf(stableId("capture-item", op1)), capturesOnServer())

            // 2. Transient outage of the app backend only; the workspace stays open and validated (no switch, no reopen).
            //    The failed send keeps its exact operation; recovery comes from the foreground catch-up poll alone.
            inbox.offline = true
            val op2 = "33333333-3333-4333-8333-000000000002"
            queueCapture(op2, "Thought during a blip")
            runtime.kickSenders()
            waitFor(10_000) { pending().singleOrNull()?.state in setOf("queued", "uncertain") }
            assertEquals(op2, pending().single().operationId)
            waitFor(15_000) { !runtime.validated }   // the poll observed the outage and closed the write gate
            inbox.offline = false
            // Network return: the app's NetworkReturn handler resumes enabled runtimes (same instance; no switch).
            val resumed = runtimes.enable(connection, workspace, force = true)
            assertSame(runtime, resumed)
            waitFor(20_000) { pending().isEmpty() }
            assertEquals(setOf(stableId("capture-item", op1), stableId("capture-item", op2)), capturesOnServer())

            // 3. Short blip that never fails the poll: the next successful catch-up alone drains (Inbox offscreen, no kick).
            val txBefore = inbox.transactions.size
            val op3 = "33333333-3333-4333-8333-000000000003"
            inbox.loseNextTxResponse = true          // commit lands, response lost: unknown outcome
            queueCapture(op3, "Thought whose response was lost")
            runtime.kickSenders()
            waitFor(10_000) { pending().singleOrNull()?.state == "uncertain" }
            assertTrue(runtime.validated)
            val pollsBefore = catchUps.get()
            waitFor(20_000) { pending().isEmpty() }
            assertTrue("drained by the foreground catch-up poll", catchUps.get() > pollsBefore)
            // Exactly one committed transaction for op3: the frozen intent replayed; no new IDs were minted.
            assertEquals(txBefore + 1, inbox.transactions.size)
            assertEquals(3, capturesOnServer().size)
            assertTrue(stableId("capture-item", op3) in capturesOnServer())

            // 4. Uncertain human selection replays the same operation through the runtime and processes once.
            val memberMap = mapOf(humanActorId to TestKeys.NPUB, cosActorId to cosNpub, intruderActorId to intruderNpub)
            engines.last().syncInbox(cosNpub, "Rick", "autopilot")
            val cap3 = store.reader.personalInboxActiveCards(inboxKeys, memberMap).first { it.capture.id == stableId("capture-item", op3) }.capture
            seedTrustedProposal(inbox, inboxChannelId, cap3)
            engines.last().syncInbox(cosNpub, "Rick", "autopilot")
            val ready = store.reader.personalInboxActiveCards(inboxKeys, memberMap).first { it.capture.id == cap3.id }
            val selectionOp = "44444444-4444-4444-8444-000000000001"
            assertTrue(store.writer.enqueuePersonalInboxSelection(workspaceId, cap3.id, ready.capture.processingGeneration, selectionOp,
                PersonalInboxProtocol.pinRecipient(PersonalInboxProtocol.encodeSelectionOutboxPayload(ready.capture, ready.proposal, ready.proposal!!.options.first()), cosNpub)))
            val txBeforeSelect = inbox.transactions.size
            inbox.loseNextTxResponse = true
            runtime.kickSenders()
            waitFor(10_000) { pending().singleOrNull()?.state == "uncertain" }
            assertEquals(selectionOp, pending().single().operationId)
            waitFor(20_000) { pending().isEmpty() }
            assertEquals(txBeforeSelect + 1, inbox.transactions.size)
            assertEquals(1, inbox.rows.keys.count { it.first == "capture_selections" })

            // 5. A paused workspace sends nothing: the write gate owns the app queue too.
            runtimes.disable(runtime.boundary.id)
            val txPaused = inbox.transactions.size
            val op4 = "33333333-3333-4333-8333-000000000004"
            queueCapture(op4, "Thought while paused")
            runtime.kickSenders()
            kotlinx.coroutines.delay(1_500)
            assertEquals(txPaused, inbox.transactions.size)
            assertEquals(op4, pending().single().operationId)
        } } finally {
            runCatching { runtimes.close() }
            scheduler.close()
        }
    }
}
