package studio.otherstuff.ambulando.core.inbox

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.appdata.FreshCoreCanonicalIds
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.TowerJson
import studio.otherstuff.ambulando.core.transport.jsonObjectOf
import java.io.File
import java.nio.file.Files
import java.time.Instant

class PersonalInboxProtocolAndStoreTest {
    private fun loadSharedFixtures(): JsonObject =
        TowerJson.parseToJsonElement(
            javaClass.classLoader!!.getResourceAsStream("personal-inbox/contract-fixtures-v1.json")!!
                .bufferedReader().use { it.readText() },
        ).jsonObject

    @Test fun validatesSharedCanonicalFixturesAndDeterministicDigest() {
        val fixtures = loadSharedFixtures()
        val valid = PersonalInboxProtocol.validateProposalJson(fixtures["valid_proposal"]!!.jsonObject)
        assertEquals(3, valid.options.size)
        assertTrue(valid.options[0].isRecommendation)
        assertTrue(valid.options[2].isChatHandoff)
        assertEquals("bc43dc297dd81bca1a7c9a6efba7374f433f370305ce388e08657644f45d0298", valid.contentSha256)

        // Reversed options order produces identical canonical SHA-256 digest
        val origOpts = fixtures["valid_proposal"]!!.jsonObject["options"]!!.jsonArray
        val reversed = JsonObject(fixtures["valid_proposal"]!!.jsonObject + ("options" to JsonArray(origOpts.reversed())))
        val validReversed = PersonalInboxProtocol.validateProposalJson(reversed)
        assertEquals(valid.contentSha256, validReversed.contentSha256)
    }

    @Test fun rejectsAllInvalidSharedFixtureCasesExplicitly() {
        val fixtures = loadSharedFixtures()
        val validBase = fixtures["valid_proposal"]!!.jsonObject
        for (el in fixtures["invalid_proposals"]!!.jsonArray) {
            val caseObj = el.jsonObject
            val caseName = caseObj["case"]!!.jsonPrimitive.content
            val expected = caseObj["expected_error"]!!.jsonPrimitive.content
            val opts = validBase["options"]!!.jsonArray.map { it.jsonObject }.toMutableList()
            val candidate = if (caseName == "missing_chat_handoff_option") {
                JsonObject(validBase + ("options" to JsonArray(opts.filter { it["is_chat_handoff"]?.jsonPrimitive?.booleanOrNull != true })))
            } else {
                val patch = caseObj["option_patch"]!!.jsonObject
                opts[0] = JsonObject(opts[0] + patch)
                JsonObject(validBase + ("options" to JsonArray(opts)))
            }
            val err = try {
                PersonalInboxProtocol.validateProposalJson(candidate)
                fail("Expected $expected for $caseName")
                return
            } catch (e: PersonalInboxValidationException) { e }
            assertEquals(caseName, expected, err.code)
        }
    }

    @Test fun authoritativeProvenanceRejectsSpoofedContributorAndStaleAssignmentRevision() {
        val fixtures = loadSharedFixtures()
        val cosNpub = fixtures["canonical_ids"]!!.jsonObject["cos_npub"]!!.jsonPrimitive.content
        val ownerNpub = fixtures["canonical_ids"]!!.jsonObject["owner_npub"]!!.jsonPrimitive.content
        val rogueNpub = NostrKeys.npub("11".repeat(32))!!
        val validated = PersonalInboxProtocol.validateProposalJson(fixtures["valid_proposal"]!!.jsonObject)

        val binding = PersonalInboxBinding(
            id = "b1", workspaceId = "w1", channelId = "c1", ownerActorId = "a-owner", ownerNpub = ownerNpub,
            inboxScopeId = "s1", assignedCosActorId = "a-rick", assignedCosNpub = cosNpub, assignedCosDisplayName = "Rick",
            assignmentRevision = 2L, runtimeKind = "autopilot", skillVersion = "processing-inbox.v1",
            contractVersion = 1, provisioningState = "active", rowVersion = 2L,
        )
        val capture = PersonalInboxCapture(
            id = validated.captureItemId, workspaceId = "w1", channelId = "c1",
            sourceMessageId = validated.sourceMessageId, sourceThreadId = "t1",
            sourceRowVersion = 1L, capturedAt = "2026-12-07T03:00:00Z", processingGeneration = 1L,
            disposition = "active", activeProposalId = null, activeSelectionId = null,
            activeHandoffId = null, processedAt = null, rowVersion = 1L,
        )
        val members = mapOf("a-rick" to cosNpub, "a-rogue" to rogueNpub)

        val trusted = validated.copy(
            createdByActorId = "a-rick",
            preparingActorNpub = cosNpub,
            assignmentRevision = 2L,
        ).let { p -> p.copy(contentSha256 = PersonalInboxProtocol.canonicalProposalDigest(p)) }
        assertTrue(PersonalInboxProtocol.isTrustedProposal(trusted, binding, capture, members))

        // Spoofed contributor (created_by_actor_id = a-rogue, claiming Rick's npub)
        val spoofed = trusted.copy(createdByActorId = "a-rogue")
        assertFalse(PersonalInboxProtocol.isTrustedProposal(spoofed, binding, capture, members))

        // Stale assignment_revision (1 vs current 2)
        val staleRev = trusted.copy(assignmentRevision = 1L)
            .let { p -> p.copy(contentSha256 = PersonalInboxProtocol.canonicalProposalDigest(p)) }
        assertFalse(PersonalInboxProtocol.isTrustedProposal(staleRev, binding, capture, members))

        // Digest tamper
        val tampered = trusted.copy(contentSha256 = "0".repeat(64))
        assertFalse(PersonalInboxProtocol.isTrustedProposal(tampered, binding, capture, members))
    }

    @Test fun sqlitePersistenceSurvivesReopenPreservesFifoFencesSelectionAndSearchesProcessed() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("personal-inbox-store").toFile()
        val dbFile = File(dir, "partition.sqlite")
        val ws = "11111111-1111-4111-8111-111111111111"
        val ch = "66666666-6666-4666-8666-666666666666"
        val keys = PersonalInboxKeys(ws, "88888888-8888-4888-8888-888888888888", ch)
        val fixtures = loadSharedFixtures()
        val cosNpub = fixtures["canonical_ids"]!!.jsonObject["cos_npub"]!!.jsonPrimitive.content
        val ownerNpub = fixtures["canonical_ids"]!!.jsonObject["owner_npub"]!!.jsonPrimitive.content

        try {
            val store1 = LocalStore(dbFile)
            store1.writer.upsertPersonalInboxRow(ws, "inbox_bindings", jsonObjectOf(
                "id" to "88888888-8888-4888-8888-888888888888", "container_id" to ch,
                "owner_actor_id" to "a-owner", "owner_npub" to ownerNpub,
                "assigned_cos_actor_id" to "a-rick", "assigned_cos_npub" to cosNpub,
                "assigned_cos_display_name" to "Rick", "assignment_revision" to "1",
                "runtime_kind" to "autopilot", "provisioning_state" to "active", "row_version" to "1",
            ))

            // Enqueue captures out of chronological order including one older than 5 days (no age cutoff!)
            val fifoCases = fixtures["fifo_ordering_cases"]!!.jsonArray.map { it.jsonObject }
            for (c in fifoCases.reversed()) {
                val id = c["id"]!!.jsonPrimitive.content
                val ts = c["captured_at"]!!.jsonPrimitive.content
                store1.writer.enqueuePersonalInboxCapture(
                    workspaceId = ws, channelId = ch, captureId = id,
                    messageId = "msg-$id", threadId = "thr-$id", operationId = "op-$id",
                    body = "Thought for $id", attachmentsJson = "[]", payloadJson = "{}",
                    capturedAt = ts,
                )
            }

            // Local selection fencing: first enqueue succeeds, second tap on same generation returns false
            val firstId = fifoCases[0]["id"]!!.jsonPrimitive.content
            assertTrue(store1.writer.enqueuePersonalInboxSelection(ws, firstId, 1L, "sel-op-1", "{}"))
            assertFalse(store1.writer.enqueuePersonalInboxSelection(ws, firstId, 1L, "sel-op-2", "{}"))

            store1.close()

            // Reopen SQLite partition (simulates process death & relaunch)
            val store2 = LocalStore(dbFile)
            val members = mapOf("a-rick" to cosNpub, "a-owner" to ownerNpub)
            val active = store2.reader.personalInboxActiveCards(keys, members, Instant.parse("2026-12-07T04:00:00Z"))
            assertEquals(4, active.size)
            assertEquals(
                fifoCases.sortedBy { it["expected_rank"]!!.jsonPrimitive.int }.map { it["id"]!!.jsonPrimitive.content },
                active.map { it.capture.id },
            )
            // First item shows SUBMITTING because its selection outbox survived process death
            assertEquals(PreparationDisplayState.SUBMITTING, active[0].preparationState)
            assertTrue(active[0].isPendingOffline)
            assertEquals(5, store2.reader.pendingPersonalInboxOutbox(ws).size)

            // Mark first item processed with selection + handoff and verify Processed search
            store2.writer.completePersonalInboxOutbox(ws, "sel-op-1")
            store2.writer.upsertPersonalInboxRow(ws, "capture_selections", jsonObjectOf(
                "id" to "sel-1", "container_id" to ch, "capture_item_id" to firstId,
                "processing_generation" to "1", "option_key" to "opt_1", "selection_kind" to "proposal_option",
                "operation_id" to "sel-op-1", "selected_outgoing_body" to "Ask Rick to draft partner brief",
                "selected_mentions_json" to "[]", "selected_at" to "2026-12-07T03:20:00Z", "row_version" to "1",
            ))
            store2.writer.upsertPersonalInboxRow(ws, "capture_handoffs", jsonObjectOf(
                "id" to "ho-1", "container_id" to ch, "capture_item_id" to firstId, "selection_id" to "sel-1",
                "operation_id" to "sel-op-1", "action_kind" to "send_channel_message", "status" to "confirmed",
                "destination_channel_id" to "44444444-4444-4444-8444-444444444444",
                "destination_thread_id" to "55555555-5555-4555-8555-555555555555",
                "destination_label" to "Strategy / #strategy", "completed_at" to "2026-12-07T03:20:00Z", "row_version" to "1",
            ))
            store2.writer.upsertPersonalInboxRow(ws, "capture_items", jsonObjectOf(
                "id" to firstId, "container_id" to ch, "source_message_id" to "msg-$firstId",
                "source_thread_id" to "thr-$firstId", "source_row_version" to "1",
                "captured_at" to fifoCases[0]["captured_at"]!!.jsonPrimitive.content,
                "processing_generation" to "1", "disposition" to "processed",
                "active_selection_id" to "sel-1", "active_handoff_id" to "ho-1",
                "processed_at" to "2026-12-07T03:20:00Z", "row_version" to "1",
            ))

            val processed = store2.reader.personalInboxProcessedCards(keys, members, "strategy")
            assertEquals(1, processed.size)
            assertEquals("Strategy / #strategy", processed[0].handoff?.destinationLabel)
            assertEquals("Ask Rick to draft partner brief", processed[0].selection?.selectedOutgoingBody)
            assertEquals(3, store2.reader.personalInboxActiveCards(keys, members).size)

            // Canonical IDs are deterministic & isolated across users/workspaces
            val chA = FreshCoreCanonicalIds.personalInboxChannel(ws, fixtures["canonical_ids"]!!.jsonObject["app_npub"]!!.jsonPrimitive.content, ownerNpub)
            val chB = FreshCoreCanonicalIds.personalInboxChannel(ws, fixtures["canonical_ids"]!!.jsonObject["app_npub"]!!.jsonPrimitive.content, cosNpub)
            assertNotEquals(chA, chB)
            store2.close()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun typedRuntimeCountsAsConnectedForTheAssignedAutopilotAgentOnly() {
        val ws = "11111111-1111-4111-8111-111111111111"
        val cos = TestKeys.syntheticNpub(0x44)
        val binding = PersonalInboxBinding("b1", ws, "66666666-6666-4666-8666-666666666666", "a-owner", TestKeys.NPUB, "s1", "a-cos", cos, "Rick", 1L, "autopilot", PERSONAL_INBOX_SKILL_VERSION, 1, "active", 1L)
        fun agent(npub: String = cos, archived: Boolean = false) = studio.otherstuff.ambulando.core.surfaces.WorkspaceAgentRecord.parse(jsonObjectOf(
            "id" to "22222222-2222-4222-8222-222222222222", "workspace_id" to ws, "agent_npub" to npub, "display_name" to "Rick", "archived_at" to if (archived) "2026-12-01T00:00:00Z" else null))
        assertTrue(PersonalInboxProtocol.isTypedRuntimeConnected(binding, listOf(agent())))
        assertFalse(PersonalInboxProtocol.isTypedRuntimeConnected(null, listOf(agent())))
        assertFalse(PersonalInboxProtocol.isTypedRuntimeConnected(binding.copy(runtimeKind = "cloud"), listOf(agent())))
        assertFalse(PersonalInboxProtocol.isTypedRuntimeConnected(binding.copy(runtimeKind = null), listOf(agent())))
        assertFalse("another agent", PersonalInboxProtocol.isTypedRuntimeConnected(binding, listOf(agent(TestKeys.syntheticNpub(0x55)))))
        assertFalse("archived", PersonalInboxProtocol.isTypedRuntimeConnected(binding, listOf(agent(archived = true))))
    }

    @Test fun runtimeCountsAsConnectedOnlyWithAVerifiedEnrollmentOnTheInboxChannel() {
        val ws = "11111111-1111-4111-8111-111111111111"
        val channel = "66666666-6666-4666-8666-666666666666"
        val cos = TestKeys.syntheticNpub(0x44)
        val binding = PersonalInboxBinding("b1", ws, channel, "a-owner", TestKeys.NPUB, "s1", "a-cos", cos, "Rick",
            1L, "autopilot", PERSONAL_INBOX_SKILL_VERSION, 1, "active", 1L)
        fun agent(container: String = channel, npub: String = cos, verified: Boolean = true, producer: String? = "p1", archived: Boolean = false) =
            studio.otherstuff.ambulando.core.surfaces.WorkspaceAgentRecord.parse(jsonObjectOf(
                "id" to "22222222-2222-4222-8222-222222222222", "workspace_id" to ws, "agent_npub" to npub, "display_name" to "Rick",
                "container_id" to container, "runtime_actor_npub" to npub, "producer_resource_id" to producer,
                "fresh_runtime_verified" to verified, "archived_at" to if (archived) "2026-12-01T00:00:00Z" else null))
        assertTrue(PersonalInboxProtocol.isRuntimeConnected(binding, listOf(agent())))
        assertFalse(PersonalInboxProtocol.isRuntimeConnected(null, listOf(agent())))
        assertFalse(PersonalInboxProtocol.isRuntimeConnected(binding.copy(runtimeKind = null), listOf(agent())))
        assertFalse(PersonalInboxProtocol.isRuntimeConnected(binding.copy(assignedCosNpub = null), listOf(agent())))
        assertFalse("enrollment on another channel", PersonalInboxProtocol.isRuntimeConnected(binding, listOf(agent(container = "77777777-7777-4777-8777-777777777777"))))
        assertFalse("another agent", PersonalInboxProtocol.isRuntimeConnected(binding, listOf(agent(npub = TestKeys.syntheticNpub(0x55)))))
        assertFalse("not verified", PersonalInboxProtocol.isRuntimeConnected(binding, listOf(agent(verified = false))))
        assertFalse("no producer", PersonalInboxProtocol.isRuntimeConnected(binding, listOf(agent(producer = null))))
        assertFalse("archived", PersonalInboxProtocol.isRuntimeConnected(binding, listOf(agent(archived = true))))
    }

    @Test fun navigationLeavesOutOnlyTheCanonicalInboxScopeAndItsChannels() {
        val ws = "11111111-1111-4111-8111-111111111111"; val app = TestKeys.syntheticNpub(0x5F)
        val inbox = FreshCoreCanonicalIds.personalInboxScope(ws, app)
        val scopes = listOf("ordinary" to "Strategy", inbox to "Inbox", "other-inbox" to "Inbox")
        val channels = listOf("c1" to "ordinary", "mine" to inbox, "c3" to "other-inbox")
        val (s, c) = PersonalInboxProtocol.withoutInboxContainers(ws, app, scopes, channels, { it.first }, { it.second })
        assertEquals(listOf("ordinary", "other-inbox"), s.map { it.first })   // a scope merely named Inbox stays
        assertEquals(listOf("c1", "c3"), c.map { it.first })
        // Non-fresh workspaces (no canonical id) are unchanged.
        assertEquals(scopes to channels, PersonalInboxProtocol.withoutInboxContainers("legacy", "not-an-npub", scopes, channels, { it.first }, { it.second }))
    }
}
