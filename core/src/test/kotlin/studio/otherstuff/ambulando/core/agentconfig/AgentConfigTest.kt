package studio.otherstuff.ambulando.core.agentconfig

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import studio.otherstuff.ambulando.core.appdata.TypedWrite
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.routines.RoutineAssignment
import studio.otherstuff.ambulando.core.routines.RoutineClient
import studio.otherstuff.ambulando.core.routines.RoutineTriggerConsent
import studio.otherstuff.ambulando.core.routines.WorkspaceRoutineDevice
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.support.StubTransport
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.support.tempDir
import studio.otherstuff.ambulando.core.sync.SyncEngine
import studio.otherstuff.ambulando.core.sync.SyncPriority
import studio.otherstuff.ambulando.core.sync.SyncScheduler
import studio.otherstuff.ambulando.core.sync.SyncSnapshot
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerJson
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import studio.otherstuff.ambulando.core.wsenc.EncryptedWorkspaceGuard
import java.time.Instant

/** Android port of storage 7 / contract draft 5 (sol `agents-contract.js`), checked against the shared vectors. */
class AgentConfigTest {
    private val ws = "2e5caefd-dd65-45d2-b747-ee874e8e5fc9"
    private val otherWs = "3e5caefd-dd65-45d2-b747-ee874e8e5fc9"
    private val owner = "a942733d-a8b4-44d2-b18f-6a1ef8c1f4d9"
    private val rick = "b942733d-a8b4-44d2-b18f-6a1ef8c1f4d9"
    private val stranger = "c942733d-a8b4-44d2-b18f-6a1ef8c1f4d9"
    private val otherOwner = "e942733d-a8b4-44d2-b18f-6a1ef8c1f4d9"
    private val machine = "d942733d-a8b4-44d2-b18f-6a1ef8c1f4d9"
    private val otherMachine = "d942733d-a8b4-44d2-b18f-6a1ef8c1f4da"
    private val agent = "f942733d-a8b4-44d2-b18f-6a1ef8c1f4d9"
    private val ownerNpub = TestKeys.NPUB
    private val rickNpub = TestKeys.syntheticNpub(0x22)
    private val strangerNpub = TestKeys.syntheticNpub(0x33)
    private val boundary = WorkspaceBoundary("https://sb4.example", TestKeys.NPUB, "npub1hd37reqgfcnz3pvzj4grknd2nkzc94p9ercmunrxx22razr2rfxsw6dns5", ws)
    private val members = listOf(AgentMember(owner, ownerNpub, false, "Owner"), AgentMember(rick, rickNpub, true, "Rick"),
        AgentMember(stranger, strangerNpub, false, "Stranger"))

    private val settings = AgentSettings("Researcher", AgentHarness.CLAUDE_CODE, "claude-opus-5-5", listOf(TestKeys.NPUB),
        AgentInternet.OFF, listOf(AgentFolder.of("/srv/work/notes", AgentFolderMode.READ_ONLY)), "1")
    private val narrow = settings.copy(instructors = emptyList(), folders = emptyList())
    private val wide = settings.copy(internet = AgentInternet.DAY)
    private val models = listOf("claude_code/claude-opus-5-5", "claude_code/claude-sonnet-5-5", "pi")
    private val mac = AgentMachine(machine, "Mac mini", TestKeys.NPUB, false, models, "2026-12-20T00:00:00Z")

    private fun id(n: Int) = "00000000-0000-4000-8000-%012d".format(n)
    private fun at(n: Int) = "2026-12-20T00:%02d:00Z".format(n % 60)

    private fun edition(rev: Int, by: String?, s: AgentSettings = settings, kind: AgentEditionKind = if (rev == 1) AgentEditionKind.CREATE else AgentEditionKind.EDIT,
                        idN: Int = rev, base: String? = if (kind == AgentEditionKind.CREATE || kind == AgentEditionKind.ADOPT || rev == 1) null else id(rev - 1),
                        home: String = ws, binding: String = machine, ownerId: String = owner, created: String = at(idN)) =
        AgentEdition(id(idN), ownerId, agent, rev, kind, base, home, binding, s, by, created)

    private fun row(e: AgentEdition) = JsonObject(e.rowData() + mapOf("id" to JsonPrimitive(e.id),
        "created_by_actor_id" to JsonPrimitive(e.createdByActorId ?: owner), "created_at" to JsonPrimitive(e.createdAt ?: at(0)), "row_version" to JsonPrimitive("1")))

    private fun statusRow(idN: Int, by: String, requested: String, requestedNo: Int, applied: String?, appliedNo: Int, state: String = "applied",
                          ownerId: String = owner, created: String = "2026-12-20T01:%02d:00Z".format(idN % 60)) =
        JsonObject(mapOf("id" to JsonPrimitive(id(100 + idN)), "owner_id" to JsonPrimitive(ownerId), "agent_id" to JsonPrimitive(agent),
            "created_by_actor_id" to JsonPrimitive(by), "created_at" to JsonPrimitive(created),
            "payload" to JsonObject(linkedMapOf(
                "schema" to JsonPrimitive(AgentStatus.SCHEMA), "agent_id" to JsonPrimitive(agent), "machine_binding_id" to JsonPrimitive(machine),
                "requested_edition_id" to JsonPrimitive(requested), "requested_revision_no" to JsonPrimitive(requestedNo),
                "applied_edition_id" to JsonPrimitive(applied ?: ""), "applied_revision_no" to JsonPrimitive(if (applied == null) 0 else appliedNo),
                "state" to JsonPrimitive(state), "reason" to JsonPrimitive(""), "agent_npub" to JsonPrimitive(TestKeys.NPUB)))))

    private fun status(idN: Int, by: String, requested: Int, applied: Int?, state: String = "applied", ownerId: String = owner,
                       created: String = "2026-12-20T01:%02d:00Z".format(idN % 60)) =
        AgentStatus.parse(statusRow(idN, by, id(requested), requested, applied?.let { id(it) }, applied ?: 0, state, ownerId, created))


    @Test fun onlyAppliedWorkspaceNamesArePublishedToTheDirectory() {
        val snapshot = AgentConfigSnapshot(ownerActorId = owner, members = members,
            editions = listOf(row(edition(1, owner)), row(edition(2, owner, settings.copy(name = "Draft")))),
            statuses = listOf(statusRow(1, owner, id(2), 2, id(1), 1, "awaiting_local_approval")))
        assertEquals(mapOf(TestKeys.NPUB to "Researcher"), snapshot.appliedNames(ws))
        assertTrue(snapshot.appliedNames(id(999)).isEmpty())
        assertTrue(snapshot.copy(statuses = emptyList()).appliedNames(ws).isEmpty())
    }

    @Test fun onlyCompletedChiefProvisioningProvidesAnInitialName() {
        val chain = listOf(event(1, "", 1, "propose"), event(2, id(1), 1, "approve"), event(3, id(2), 1, "claim"))
        val claimed = AgentConfigSnapshot(ownerActorId = owner, selfActorId = owner, events = chain, availability = "ready")
        assertTrue(claimed.appliedNames(ws).isEmpty())
        val done = JsonObject(event(4, id(3), 1, "provisioned") + ("reason" to JsonPrimitive(TestKeys.NPUB)))
        assertEquals(mapOf(TestKeys.NPUB to "Scout"), claimed.copy(events = chain + done).appliedNames(ws))
        assertTrue(claimed.copy(events = chain + done + done).appliedNames(ws).isEmpty())
    }

    private fun offerRow(binding: String, offered: Boolean = true, by: String = owner, n: Int = 300, created: String = at(n), ids: List<String>? = models) =
        JsonObject(mapOf("id" to JsonPrimitive(id(n)), "owner_id" to JsonPrimitive(owner), "binding_id" to JsonPrimitive(binding),
            "created_by_actor_id" to JsonPrimitive(by), "created_at" to JsonPrimitive(created),
            "payload" to JsonObject(linkedMapOf("schema" to JsonPrimitive(AgentMachineOffer.SCHEMA), "binding_id" to JsonPrimitive(binding),
                "label" to JsonPrimitive("Mac mini"), "offered" to JsonPrimitive(offered),
                "model_ids" to JsonArray(ids.orEmpty().map { JsonPrimitive(it) }), "models_reported_at" to JsonPrimitive(if (ids == null) "" else "2026-12-20T00:00:00Z")))))

    private fun shared() = TowerJson.parseToJsonElement(javaClass.classLoader!!.getResourceAsStream("agents/shared-vectors.json")!!.bufferedReader().readText()).jsonObject

    private val memberIds = setOf(owner, rick, stranger)
    private fun authority(vararg delegates: String) = AgentAuthority(owner, delegates.toSet(), memberActorIds = memberIds)

    private fun chain(editions: List<AgentEdition>, auth: AgentAuthority = authority(), applied: Int? = null) =
        AgentConfigProjection.requestedEdition(editions, auth, agent, applied?.let { id(it) })

    // Wire shape (storage 7)

    @Test fun editionRowsCarryOwnerAgentAndPayloadWithNoNulls() {
        val e = edition(1, owner)
        assertEquals(setOf("owner_id", "agent_id", "payload"), e.rowData().keys)
        val p = e.payload()
        assertEquals(setOf("schema", "agent_id", "revision_no", "kind", "base_edition_id", "home_workspace_id", "machine_binding_id",
            "name", "harness", "model_id", "instructors", "internet", "folders", "template"), p.keys)
        assertEquals(JsonPrimitive(""), p["base_edition_id"])
        assertFalse(p.toString().contains("null"))
        listOf("purpose", "personality", "AGENTS", "memory", "skills", "nsec", "credential").forEach { assertFalse(it, p.toString().contains(it, ignoreCase = true)) }
        assertEquals(e, AgentEdition.parse(row(e)))
        // The row's agent_id column must equal the payload's.
        try { AgentEdition.parse(JsonObject(row(e) + ("agent_id" to JsonPrimitive(otherWs)))); fail() } catch (_: AgentConfigException) {}
    }

    @Test fun androidVectorRoundTripsByValue() {
        val vector = TowerJson.parseToJsonElement(javaClass.classLoader!!.getResourceAsStream("agents/agent-edition-v1.json")!!.bufferedReader().readText()).jsonObject
        val payload = vector["payload"]!!.jsonObject
        assertEquals(payload, AgentEdition.parsePayload(payload, vector["id"]!!.jsonPrimitive.content, owner, null, null).payload())
    }

    @Test fun parserRejectsAnythingOutsideTheClosedSchema() {
        val good = edition(2, owner).payload()
        fun rejects(p: JsonObject) = try { AgentEdition.parsePayload(p, id(2), owner, null, null); fail("accepted $p") } catch (_: AgentConfigException) {}
        rejects(JsonObject(good + ("purpose" to JsonPrimitive("x"))))
        rejects(JsonObject(good - "template"))
        rejects(JsonObject(good + ("harness" to JsonPrimitive("claude_code@1.2"))))
        rejects(JsonObject(good + ("internet" to JsonPrimitive("sometimes"))))
        rejects(JsonObject(good + ("kind" to JsonPrimitive("create"))))           // create is revision 1 with no base
        rejects(JsonObject(good + ("base_edition_id" to JsonPrimitive(""))))      // an edit names its base
        rejects(JsonObject(good + ("base_edition_id" to JsonPrimitive("NOT-A-UUID"))))
        rejects(JsonObject(good + ("model_id" to JsonPrimitive("bad model"))))
        rejects(JsonObject(good + ("instructors" to JsonArray(listOf(JsonPrimitive("not-an-npub"))))))
        rejects(JsonObject(good + ("revision_no" to JsonPrimitive("2"))))
        rejects(JsonObject(good + ("folders" to JsonArray(listOf(JsonObject(mapOf("path" to JsonPrimitive("/a/../etc"), "mode" to JsonPrimitive("read_only"))))))))
        AgentEdition.parsePayload(good, id(2), owner, null, null)
        try { AgentEdition.parse(JsonObject(row(edition(2, owner)) + ("deleted_at" to JsonPrimitive("2026-12-20T00:00:00Z")))); fail() } catch (_: AgentConfigException) {}
    }

    @Test fun wideningMatchesTheSharedVectors() {
        assertTrue(shared()["contract"]!!.jsonPrimitive.content.startsWith("ambulando-agents-r3 draft 5"))
        for (v in shared()["expands_access"]!!.jsonArray.map { it.jsonObject }) {
            fun s(o: JsonObject) = narrow.copy(internet = AgentInternet.from(o["internet"]!!.jsonPrimitive.content)!!,
                folders = o["folders"]!!.jsonArray.map { f -> AgentFolder.of(f.jsonObject["path"]!!.jsonPrimitive.content, AgentFolderMode.from(f.jsonObject["mode"]!!.jsonPrimitive.content)!!) },
                instructors = o["instructors"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty())
            val expands = s(v["next"]!!.jsonObject).widens(s(v["applied"]!!.jsonObject)).isNotEmpty()
            assertEquals(v["name"]!!.jsonPrimitive.content, v["expands"]!!.jsonPrimitive.content.toBoolean(), expands)
        }
        assertEquals(listOf("internet", "folders", "instructors"), wide.widens(null))
        assertTrue(narrow.widens(settings).isEmpty())
    }

    // Machine model IDs: harness-qualified, only what the machine reports

    @Test fun modelsMatchTheSharedVectors() {
        val v = shared()["model_usable"]!!.jsonObject
        val reported = v["model_ids"]!!.jsonArray.map { it.jsonPrimitive.content }
        for (c in v["cases"]!!.jsonArray.map { it.jsonObject }) {
            val h = AgentHarness.from(c["harness"]!!.jsonPrimitive.content)!!
            assertEquals(c.toString(), c["usable"]!!.jsonPrimitive.content.toBoolean(), AgentModels.usable(reported, h, c["model_id"]!!.jsonPrimitive.content))
        }
        for ((harness, choices) in v["choices"]!!.jsonObject) {
            val expected = choices.jsonArray.map { it.jsonObject["model_id"]!!.jsonPrimitive.content to it.jsonObject["label"]!!.jsonPrimitive.content }
            assertEquals(harness, expected, AgentModels.choices(reported, AgentHarness.from(harness)!!))
        }
        assertFalse(AgentModels.usable(null, AgentHarness.PI, ""))       // not reported: nothing is assumed
        assertEquals(emptyList<Pair<String, String>>(), AgentModels.choices(null, AgentHarness.CLAUDE_CODE))
    }

    @Test fun modelIdsAreTrustedOnlyWhenWellFormed() {
        assertEquals(listOf("claude_code/claude-opus-5-5", "pi"), AgentModelIds.parse(JsonArray(listOf(JsonPrimitive("claude_code/claude-opus-5-5"), JsonPrimitive("pi")))))
        assertEquals(emptyList<String>(), AgentModelIds.parse(JsonArray(emptyList())))
        assertNull(AgentModelIds.parse(null))
        assertNull(AgentModelIds.parse(JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("a")))))
        assertNull(AgentModelIds.parse(JsonArray(listOf(JsonPrimitive(" leading")))))
        assertNull(AgentModelIds.parse(JsonArray(List(AgentModelIds.MAX + 1) { JsonPrimitive("m$it") })))
        assertNull(AgentModelIds.parse(JsonArray(listOf(JsonPrimitive(3)))))
    }

    @Test fun directoryRowsCarryModelIdsExceptWhenRevokedOrAbsent() {
        fun device(revoked: Boolean, ids: JsonArray?) = WorkspaceRoutineDevice.parse(JsonObject(buildMap {
            put("binding_id", JsonPrimitive(machine)); put("executor_id", JsonPrimitive(machine)); put("device_suite", JsonPrimitive("nostr-v1"))
            put("name", JsonPrimitive("Mac mini")); put("public_key", JsonPrimitive(TestKeys.PUBKEY_HEX)); put("signer_npub", JsonPrimitive(TestKeys.NPUB))
            put("verified_fingerprint", JsonPrimitive(studio.otherstuff.ambulando.core.nostr.Sha256Hex.of(TestKeys.PUBKEY_HEX.chunked(2).map { it.toInt(16).toByte() }.toByteArray())))
            put("revoked", JsonPrimitive(revoked)); put("group_ids", JsonArray(emptyList()))
            ids?.let { put("model_ids", it); put("models_reported_at", JsonPrimitive("2026-12-20T00:00:00Z")) }
        }))
        val ids = JsonArray(listOf(JsonPrimitive("claude_code/claude-opus-5-5")))
        assertEquals(listOf("claude_code/claude-opus-5-5"), device(false, ids).modelIds)
        assertEquals("2026-12-20T00:00:00Z", device(false, ids).modelsReportedAt)
        assertNull(device(true, ids).modelIds)
        assertNull(device(false, null).modelIds)
    }

    // requestedEdition: nothing is reserved

    @Test fun anUntrustedRowCannotReserveARevisionIncludingMaxInt() {
        val good = listOf(edition(1, owner), edition(2, owner, narrow))
        val squat = listOf(
            edition(2, stranger, wide, idN = 90, created = at(0)),                                         // earlier, but not authorised
            edition(Int.MAX_VALUE, owner, wide, idN = 91, base = id(2)),                                   // wrong number for its base
            edition(3, owner, wide, idN = 92, base = id(77)),                                              // unknown base
            edition(Int.MAX_VALUE, stranger, wide, kind = AgentEditionKind.BACKUP, idN = 93, base = null), // max-int root-level row
        )
        val c = chain(good + squat)
        assertEquals(id(2), c.requested!!.id)
        assertEquals(listOf(id(90)), c.rejected.map { it.id })
        assertEquals(setOf(id(91), id(92), id(93)), c.ignored.map { it.id }.toSet())
        val a = AgentConfigProjection.project(good + squat, emptyList(), authority()).single()
        assertEquals(3, a.nextRevisionNo)
        // A path whose real head is at the maximum cannot be extended, and says so rather than wrapping.
        val top = AgentEdition(id(5), owner, agent, Int.MAX_VALUE, AgentEditionKind.EDIT, id(4), ws, machine, settings, owner, at(5))
        val exhausted = RemoteAgent(agent, AgentChain(top, top, top, listOf(top), emptyList(), emptyList()), AgentEditor.OWNER, null, null)
        try { exhausted.nextRevisionNo; fail() } catch (e: AgentConfigException) { assertEquals("revision_exhausted", e.code) }
    }

    @Test fun staleSiblingsLoseToTheOwnerThenTheEarliestAndAreSurfacedAsConflicts() {
        val root = edition(1, owner)
        val byRick = edition(2, rick, narrow, idN = 20, created = at(1))
        val byOwner = edition(2, owner, narrow.copy(name = "Owner's"), idN = 21, created = at(9))
        val c = chain(listOf(root, byRick, byOwner), authority(rick))
        assertEquals(id(21), c.requested!!.id)                         // owner over delegate, whatever the time
        assertEquals(listOf(id(20) to id(21)), c.conflicts.map { it.id to it.winnerId })   // the superseded sibling is surfaced
        assertTrue(c.ignored.isEmpty())
        val twoDelegates = chain(listOf(root, byRick, edition(2, stranger, narrow, idN = 22, created = at(0))), authority(rick, stranger))
        assertEquals(id(22), twoDelegates.requested!!.id)              // then the earliest server time
        // Once applied, the applied sibling stays the path even if a "better" one exists.
        assertEquals(id(20), chain(listOf(root, byRick, byOwner), authority(rick), applied = 20).requested!!.id)
    }

    @Test fun revokingADelegateKeepsAppliedRevisionsAndRejectsPendingOnes() {
        val editions = listOf(edition(1, owner), edition(2, rick, narrow), edition(3, rick, narrow.copy(name = "Later")))
        assertEquals(id(3), chain(editions, authority(rick), applied = 2).requested!!.id)
        val after = chain(editions, authority(), applied = 2)          // grant revoked
        assertEquals(id(2), after.requested!!.id)                      // no rollback of what was applied
        assertEquals(listOf(id(3)), after.rejected.map { it.id })      // the unapplied edit is rejected
        assertEquals(id(2), after.baseline!!.id)                       // the owner continues from the applied revision
        val ownerNext = AgentConfigProjection.project(editions, listOf(status(1, owner, 2, 2)), authority()).single()
        assertEquals(3, ownerNext.nextRevisionNo)
        // Without an applied status, a revoked delegate's edits are all rejected.
        assertEquals(id(1), chain(editions, authority()).requested!!.id)
    }

    @Test fun onlyCurrentWorkspaceChiefCanEdit() {
        val agents = members
        val current = studio.otherstuff.ambulando.core.chiefofstaff.ChiefOfStaffAssignment(
            ws, ownerNpub, "app", 2, rick, rickNpub, "Rick", null, owner, ownerNpub, at(1))
        assertEquals(rick, current.agentEditor(ws, ownerNpub, "app", agents, null))
        assertNull(current.agentEditor(otherWs, ownerNpub, "app", agents, null))
        assertNull(current.agentEditor(ws, ownerNpub, "app", members.map { it.copy(isAgent = false) }, null))
        assertNull(current.agentEditor(ws, ownerNpub, "app", agents, current.copy(assignmentRevision = 3)))
        val revoked = current.copy(assignedActorId = null, assignedNpub = null)
        assertNull(current.agentEditor(ws, ownerNpub, "app", agents, revoked))
        assertNull(revoked.agentEditor(ws, ownerNpub, "app", agents, null))
        val legacy = AgentConfigSnapshot(ownerActorId = owner, selfActorId = rick, members = agents,
            selfIsDelegate = true, grants = listOf(JsonObject(mapOf("grantee_id" to JsonPrimitive(rick),
                "id" to JsonPrimitive(id(201)), "created_by_actor_id" to JsonPrimitive(owner),
                "can_read" to JsonPrimitive(true), "can_write" to JsonPrimitive(true)))))
        assertFalse(legacy.authority.isDelegate(rick))
        assertTrue(legacy.copy(chiefActorId = rick).authority.isDelegate(rick))
    }

    @Test fun delegatesNeedAnAssignmentToACurrentMember() {
        assertTrue(AgentAuthority(owner, setOf(rick), memberActorIds = memberIds).isDelegate(rick))
        assertFalse(AgentAuthority(owner, setOf(rick), memberActorIds = setOf(owner)).isDelegate(rick))   // former member
        assertFalse(AgentAuthority(owner, emptySet(), memberActorIds = memberIds).isDelegate(stranger))
        assertFalse(AgentAuthority(owner, setOf(rick), memberActorIds = null).isDelegate(rick))          // members unknown: fail closed
        // Adopt and promote by a delegate never enter the chain.
        val backup = edition(1, owner, kind = AgentEditionKind.BACKUP, home = otherWs)
        assertEquals(listOf(id(2)), chain(listOf(backup, edition(2, rick, kind = AgentEditionKind.PROMOTE)), authority(rick)).rejected.map { it.id })
        assertNull(chain(listOf(edition(1, rick, kind = AgentEditionKind.ADOPT)), authority(rick)).requested)
    }

    @Test fun rowsOutsideTheOwnerScopeAreNeverShownOrApplied() {
        val foreign = edition(1, otherOwner, ownerId = otherOwner)
        assertNull(chain(listOf(foreign)).requested)
        assertTrue(AgentConfigProjection.project(listOf(foreign), emptyList(), authority()).isEmpty())
    }

    @Test fun editsKeepTheRootBindingAndHomeAndBackupsArePassiveUntilPromoted() {
        val moved = edition(2, owner, binding = otherMachine)
        val rehomed = edition(2, owner, home = otherWs, idN = 3)
        assertEquals(id(1), chain(listOf(edition(1, owner), moved, rehomed)).requested!!.id)
        val backups = listOf(edition(1, owner, kind = AgentEditionKind.BACKUP, home = otherWs), edition(2, owner, kind = AgentEditionKind.BACKUP, home = otherWs))
        val passive = chain(backups)
        assertNull(passive.requested)
        assertEquals(id(2), passive.head!!.id)
        val promoted = chain(backups + edition(3, owner, kind = AgentEditionKind.PROMOTE) + edition(4, owner, narrow))
        assertEquals(id(4), promoted.requested!!.id)
        assertEquals(id(3), promoted.root!!.id)
        // A root wins over a backup sibling at the same step.
        assertEquals(id(11), chain(listOf(edition(1, owner, kind = AgentEditionKind.BACKUP, home = otherWs, idN = 10, created = at(0)), edition(1, owner, idN = 11))).root!!.id)
    }

    @Test fun forgedOrOutOfScopeStatusIsIgnoredAndTheNewestOwnerStatusWins() {
        val rows = listOf(status(1, owner, 1, 1, created = "2026-12-20T01:00:00Z"), status(2, owner, 2, 1, "awaiting_local_approval", created = "2026-12-20T02:00:00Z"),
            status(3, rick, 2, 2, created = "2026-12-20T03:00:00Z"),                       // a delegate cannot report status
            status(4, owner, 2, 2, ownerId = otherOwner, created = "2026-12-20T04:00:00Z")) // another owner's scope
        assertEquals(id(102), AgentConfigProjection.currentStatus(rows, authority(rick), agent)!!.id)
        // A forged applied id cannot anchor the chain either: only the owner's status counts.
        val editions = listOf(edition(1, owner), edition(2, stranger, wide))
        val a = AgentConfigProjection.project(editions, listOf(status(5, stranger, 2, 2)), authority()).single()
        assertEquals(id(1), a.requested!!.id)
        assertNull(a.status)
        val malformed = JsonObject(mapOf("id" to JsonPrimitive(id(9)), "owner_id" to JsonPrimitive(owner), "agent_id" to JsonPrimitive(agent),
            "payload" to JsonObject(mapOf("schema" to JsonPrimitive(AgentStatus.SCHEMA)))))
        try { AgentStatus.parse(malformed); fail() } catch (_: AgentConfigException) {}
    }

    @Test fun offersComeOnlyFromTheOwnerAndTheNewestPerBindingWins() {
        val offers = listOf(offerRow(machine, n = 300, created = at(1)), offerRow(machine, offered = false, n = 301, created = at(2)),
            offerRow(otherMachine, n = 302), offerRow(machine, by = rick, n = 303, created = at(5))).map { AgentMachineOffer.parse(it) }
        assertEquals(setOf(otherMachine), AgentConfigProjection.offeredBindings(offers, authority(rick)).keys)
    }

    // AgentWriteRules: what this device sends

    private fun check(e: AgentEdition, editions: List<AgentEdition> = emptyList(), signer: String = ownerNpub, auth: AgentAuthority = authority(),
                      offers: List<JsonObject> = emptyList(), machines: List<AgentMachine> = listOf(mac), applied: Int? = null): String? {
        val view = AgentConfigProjection.project(editions, listOfNotNull(applied?.let { status(1, owner, it, it) }), auth).firstOrNull()
        val offered = AgentConfigProjection.offeredBindings(offers.map { AgentMachineOffer.parse(it) }, auth)
        return AgentWriteRules.check(e, view, signer, ownerNpub, auth, members, machines, offered)
    }

    @Test fun theOwnerCreatesAndEditsOnTheirMachinesWithUsableModels() {
        assertNull(check(edition(1, null)))
        assertEquals("model_unavailable", check(edition(1, null, settings.copy(modelId = "claude-haiku-5-5"))))
        assertEquals("model_unavailable", check(edition(1, null, settings.copy(modelId = ""))))      // claude_code reports no default
        assertNull(check(edition(1, null, settings.copy(harness = AgentHarness.PI, modelId = ""))))  // pi is default-only
        assertEquals("machine_unknown", check(edition(1, null, binding = otherMachine)))
        assertEquals("machine_revoked", check(edition(1, null), machines = listOf(mac.copy(revoked = true))))
        assertNull(check(edition(2, null, wide), listOf(edition(1, owner))))
        assertEquals("not_member", check(edition(1, null), signer = TestKeys.syntheticNpub(0x55)))
        assertEquals("not_authorised", check(edition(1, null), signer = strangerNpub))
        assertEquals("not_authorised", check(edition(1, null, ownerId = otherOwner)))
        assertEquals("owner_only", check(edition(1, null, kind = AgentEditionKind.ADOPT)))         // adopt: owner session on the machine only
    }

    @Test fun anEditMustStepFromTheHeadSoAStaleBaseIsAConflict() {
        val editions = listOf(edition(1, owner), edition(2, owner, narrow))
        assertEquals("conflict", check(edition(2, null, idN = 40), editions))                       // stale base (rev 1)
        assertEquals("conflict", check(edition(4, null, idN = 41, base = id(2)), editions))         // wrong number
        assertEquals("conflict", check(edition(1, null, idN = 42), editions))                       // second create
        assertNull(check(edition(3, null, idN = 43), editions))
        assertEquals("binding_changed", check(edition(3, null, idN = 44, binding = otherMachine), editions))
    }

    @Test fun delegatesCreateOnlyOnOfferedMachinesAndNeverWidenOrPromote() {
        val d = authority(rick)
        assertEquals("binding_not_offered", check(edition(1, null), signer = rickNpub, auth = d))
        assertNull(check(edition(1, null), signer = rickNpub, auth = d, offers = listOf(offerRow(machine))))
        assertEquals("binding_not_offered", check(edition(1, null), signer = rickNpub, auth = d, offers = listOf(offerRow(machine, offered = false))))
        val editions = listOf(edition(1, owner))
        assertNull(check(edition(2, null, narrow), editions, rickNpub, d))
        assertEquals("owner_approval_required", check(edition(2, null, wide), editions, rickNpub, d))
        assertNull(check(edition(2, null, narrow), editions, rickNpub, d, listOf(offerRow(machine))))
        for (w in listOf(wide, settings.copy(instructors = listOf(TestKeys.NPUB, rickNpub)),
            settings.copy(folders = listOf(AgentFolder.of("/srv/work/notes", AgentFolderMode.READ_WRITE))),
            settings.copy(folders = settings.folders + AgentFolder.of("/srv/work/notes/sub", AgentFolderMode.READ_ONLY))))
            assertEquals(w.toString(), "owner_approval_required", check(edition(2, null, w), editions, rickNpub, d, listOf(offerRow(machine))))
        assertEquals("owner_only", check(edition(2, null, kind = AgentEditionKind.PROMOTE), listOf(edition(1, owner, kind = AgentEditionKind.BACKUP, home = otherWs)), rickNpub, d))
        // An unapplied delegate edit is not the baseline: a later delegate edit is still measured from the owner's.
        val chained = listOf(edition(1, owner, narrow), edition(2, rick, narrow))
        assertNull(check(edition(3, null, narrow), chained, rickNpub, d, listOf(offerRow(machine))))
        assertEquals("owner_approval_required", check(edition(3, null, narrow.copy(internet = AgentInternet.DAY)), chained, rickNpub, d, listOf(offerRow(machine))))
    }

    @Test fun afterRevocationThePendingEditIsRejectedAndTheOwnerContinues() {
        val editions = listOf(edition(1, owner), edition(2, rick, narrow))
        assertEquals("not_authorised", check(edition(3, null, narrow), editions, rickNpub, authority(), applied = 2))
        assertNull(check(edition(3, null, narrow), editions, ownerNpub, authority(), applied = 2))
    }

    // Local-first sync

    private class FakeRemote(var rows: AgentConfigServerRows, val outcomes: ArrayDeque<(PendingAgentEdition) -> AgentSendResult>,
                             var available: AgentConfigAvailability = AgentConfigAvailability.Ready) : AgentConfigRemote {
        val sent = mutableListOf<Pair<String, JsonObject>>()
        val attempts = mutableListOf<JsonObject>()
        var loseAcknowledgement = false
        override suspend fun decide(entry: JsonObject): AgentSendResult {
            attempts += entry
            if (loseAcknowledgement) {
                val committed = JsonObject(entry.getValue("data").jsonObject + mapOf(
                    "id" to entry.getValue("id"), "created_by_actor_id" to JsonPrimitive(rows.ownerActorId)))
                rows = rows.copy(events = rows.events + committed)
            }
            return AgentSendResult.Retry(503, "offline")
        }
        var fetches = 0
        override suspend fun availability() = available
        override suspend fun send(pending: PendingAgentEdition): AgentSendResult {
            sent += pending.mutationId to pending.edition.rowData()
            // A committed row is what the next read returns, as on NStack.
            return outcomes.removeFirst()(pending).also { r -> if (r is AgentSendResult.Committed && r.row != null) rows = rows.copy(editions = rows.editions + r.row) }
        }
        override suspend fun fetch() = rows.also { fetches++ }
    }

    private fun serverRows(editions: List<AgentEdition> = emptyList(), offers: List<JsonObject> = emptyList(),
                           statuses: List<JsonObject> = emptyList(), self: String = owner, selfIsDelegate: Boolean = false) =
        AgentConfigServerRows(editions.map { row(it) }, statuses, emptyList(), offers, if (self == owner) listOf(mac) else emptyList(), members, owner, ownerNpub, self, selfIsDelegate, self.takeIf { selfIsDelegate })

    /** Records posted jobs without running them, so each test drives [AgentConfigSync.run] itself. */
    private class RecordingScheduler : SyncScheduler {
        val posted = mutableListOf<Pair<String, SyncPriority>>()
        override val status = MutableStateFlow(SyncSnapshot())
        override suspend fun snapshot() = status.value
        override suspend fun enqueue(key: String, priority: SyncPriority, force: Boolean, delayMillis: Long?, work: SyncEngine.Work) { posted += key to priority }
        override suspend fun enqueueRead(key: String, priority: SyncPriority, force: Boolean, delayMillis: Long?, work: SyncEngine.Work) { posted += key to priority }
        override suspend fun recovered(key: String) {}
        override fun post(key: String, priority: SyncPriority, force: Boolean, delayMillis: Long?, work: SyncEngine.Work) { posted += key to priority }
        override suspend fun cancel(key: String) {}
        override suspend fun cancelPrefix(prefix: String) {}
        override suspend fun cancelAll() {}
        override suspend fun waitUntilIdle() {}
        override suspend fun failureCount(key: String) = 0
        override suspend fun <T> perform(key: String, priority: SyncPriority, work: suspend () -> T): T = work()
    }

    private fun <T> withSync(remote: FakeRemote, signer: String = ownerNpub, workspace: String = ws, block: suspend (AgentConfigSync, LocalStore) -> T): T = runBlocking {
        LocalStore(tempDir()).use { store ->
            var n = 0
            val sync = AgentConfigSync(store, RecordingScheduler(), "b1", workspace, AgentConfigStore.key(boundary.copy(workspaceId = workspace)), signer, { remote },
                now = { Instant.parse("2026-12-20T00:00:00Z") }, newId = { id(500 + n++) })
            sync.run()     // the first background read supplies authority, offers and the machine directory
            block(sync, store)
        }
    }

    @Test fun saveIsDurableBeforeAnyNetworkAndSurvivesRestart() = runBlocking {
        val dir = tempDir()
        val key = AgentConfigStore.key(boundary)
        LocalStore(dir).use { store -> AgentConfigStore.enqueue(store, ws, key, edition(1, null), "m1") }
        LocalStore(dir).use { store ->
            val s = AgentConfigStore.load(store, key)
            assertEquals(edition(1, null).payload(), s.pending.single().edition.payload())
            assertEquals("Requested revision 1 · Not applied yet · Saved here, not sent", s.agents().single().statusLine())
        }
    }

    @Test fun createRetriesWithTheSameIdsAndNeverMakesASecondAgent() {
        val fake = FakeRemote(serverRows(), ArrayDeque(listOf({ _ -> AgentSendResult.Retry(503, null) }, { _ -> AgentSendResult.Committed(null) })))
        withSync(fake) { sync, _ ->
            val created = sync.create(settings, mac)
            assertEquals("agents:config:b1", sync.jobKey)
            try { sync.run(); fail() } catch (_: AgentConfigRetryException) {}
            assertEquals(1, sync.snapshot().pending.size)
            sync.run()
            assertEquals(2, fake.sent.size)
            assertEquals(fake.sent[0], fake.sent[1])               // same mutation id and row: the server replays, no second agent
            assertEquals(JsonPrimitive(created.agentId), fake.sent[0].second["agent_id"])
            assertEquals(JsonPrimitive(owner), fake.sent[0].second["owner_id"])
            assertTrue(sync.snapshot().pending.isEmpty())
        }
    }

    @Test fun aSaveReplacedOrDiscardedWhileItsSendIsInFlightIsNeverReAddedByTheOutcome() {
        for (outcome in listOf<AgentSendResult>(AgentSendResult.Retry(503, "offline"), AgentSendResult.Refused(403, "not_authorised"), AgentSendResult.Conflict("stale"))) {
            lateinit var sync: AgentConfigSync
            var replacement: AgentEdition? = null
            val fake = FakeRemote(serverRows(), ArrayDeque(listOf({ _ ->
                // The person edits again while the first save is on the wire.
                kotlinx.coroutines.runBlocking { replacement = sync.edit(sync.snapshot().agents().single(), settings.copy(name = "Renamed")) }
                outcome
            })))
            withSync(fake) { s, _ ->
                sync = s
                s.create(settings, mac)
                try { s.run() } catch (_: AgentConfigRetryException) {}
                val pending = s.snapshot().pending
                assertEquals("$outcome", listOf(replacement!!.id), pending.map { it.edition.id })
                assertEquals(PendingAgentEdition.PendingState.QUEUED, pending.single().state)
                s.discard(s.snapshot().agents().single())
                assertTrue(s.snapshot().pending.isEmpty())
            }
        }
    }

    @Test fun aLaterEditIsRebasedOntoAnEarlierSaveThatLandsWhileItWasInFlight() {
        // Committed on the wire, and a retry NStack had in fact applied: either way the later edit is kept and stacked on top.
        for (landedOnRetry in listOf(false, true)) {
            lateinit var sync: AgentConfigSync
            lateinit var fake: FakeRemote
            fake = FakeRemote(serverRows(), ArrayDeque(listOf(
                { p ->
                    kotlinx.coroutines.runBlocking { sync.edit(sync.snapshot().agents().single(), settings.copy(name = "Renamed")) }
                    val landed = row(p.edition.copy(createdByActorId = owner, createdAt = at(20)))
                    if (landedOnRetry) { fake.rows = fake.rows.copy(editions = fake.rows.editions + landed); AgentSendResult.Retry(503, "offline") }
                    else AgentSendResult.Committed(landed)
                },
                { p -> AgentSendResult.Committed(row(p.edition.copy(createdByActorId = owner, createdAt = at(21)))) },
            )))
            withSync(fake) { s, _ ->
                sync = s
                val created = s.create(settings, mac)
                try { s.run() } catch (_: AgentConfigRetryException) {}
                s.run()   // the later edit, rebased, goes out as revision 2
                assertEquals("landedOnRetry=$landedOnRetry", 2, fake.sent.size)
                assertTrue(s.snapshot().pending.isEmpty())
                val agent = s.snapshot().agents().single()
                assertEquals(2, agent.chain.path.size)
                assertEquals(created.id, agent.chain.path.first().id)
                assertEquals(AgentEditionKind.EDIT, agent.head!!.kind)
                assertEquals(2, agent.head!!.revisionNo)
                assertEquals(created.id, agent.head!!.baseEditionId)
                assertEquals("Renamed", agent.requested!!.settings.name)
                assertTrue(agent.chain.conflicts.isEmpty() && agent.chain.rejected.isEmpty())
            }
        }
    }

    @Test fun staleRequestedStatusCannotRestoreAFormerEditorsAuthority() {
        val eds = listOf(edition(1, owner), edition(2, stranger, settings.copy(name = "Peer")))
        val fake = FakeRemote(serverRows(eds, offers = listOf(offerRow(machine)), self = rick, selfIsDelegate = true)
            .let { it.copy(statuses = listOf(statusRow(1, owner, id(2), 2, id(1), 1, "awaiting_local_approval"))) }, ArrayDeque())
        withSync(fake, signer = rickNpub) { sync, _ ->
            val a = sync.snapshot().agents().single()
            assertEquals(listOf(id(2)), a.chain.rejected.map { it.id })
            val e = sync.edit(a, settings.copy(name = "Rick"))
            assertEquals(id(1), e.baseEditionId)
            assertEquals(2, e.revisionNo)
        }
    }

    @Test fun theOwnerStartsAloneWithNoGrantOfferOrDelegate() {
        // Nothing exists yet: no agent_grants, no agent_machines offer, no delegate. Only the owner's enrolled directory.
        val fake = FakeRemote(serverRows(), ArrayDeque(listOf({ p -> AgentSendResult.Committed(row(p.edition.copy(createdByActorId = owner, createdAt = at(20)))) })))
        withSync(fake) { sync, _ ->
            val s = sync.snapshot()
            assertTrue(s.isOwner && s.grants.isEmpty() && s.offers.isEmpty())
            assertEquals(listOf(machine), s.choosableMachines.map { it.bindingId })   // the directory, not offers
            sync.create(settings, mac)
            sync.run()
            assertEquals(1, fake.sent.size)
            assertEquals(1, sync.snapshot().agents().single().requested!!.revisionNo)
        }
    }

    @Test fun aChiefOfStaffDraftsOnlyOnAnEnrolledBindingTheOwnerOffersAndNeverSeesTheDirectory() {
        val fake = FakeRemote(serverRows(offers = listOf(offerRow(machine)), self = rick, selfIsDelegate = true), ArrayDeque())
        withSync(fake, signer = rickNpub) { sync, _ ->
            val s = sync.snapshot()
            assertTrue(s.machines.isEmpty())                                           // no directory access for a delegate
            assertEquals(listOf(machine), s.choosableMachines.map { it.bindingId })   // only the owner's offer
            sync.create(settings, s.choosableMachines.single())
            try { sync.create(settings, mac.copy(bindingId = otherMachine)); fail() } catch (e: AgentConfigException) { assertEquals("binding_not_offered", e.code) }
        }
        // Without a grant the same person sees nothing and cannot draft.
        withSync(FakeRemote(serverRows(self = rick), ArrayDeque()), signer = rickNpub) { sync, _ ->
            assertTrue(sync.snapshot().agents().isEmpty() && sync.snapshot().choosableMachines.isEmpty())
            try { sync.create(settings, mac); fail() } catch (e: AgentConfigException) { assertEquals("not_authorised", e.code) }
        }
    }

    @Test fun editsStepFromTheHeadAndAnUnsentEditIsReplacedInPlace() {
        val fake = FakeRemote(serverRows(listOf(edition(1, owner), edition(2, owner, narrow))), ArrayDeque())
        withSync(fake) { sync, _ ->
            val first = sync.edit(sync.snapshot().agents().single(), narrow.copy(name = "One"))
            assertEquals(3, first.revisionNo)
            assertEquals(id(2), first.baseEditionId)
            val again = sync.edit(sync.snapshot().agents().single(), narrow.copy(name = "Two"))
            assertEquals(3, again.revisionNo)
            assertEquals("Two", sync.snapshot().pending.single().edition.settings.name)
        }
    }

    @Test fun aStaleQueuedEditIsRejectedAsAConflictAndCanBeRebased() {
        val fake = FakeRemote(serverRows(listOf(edition(1, owner))), ArrayDeque(listOf({ p -> AgentSendResult.Committed(row(p.edition.copy(createdByActorId = owner, createdAt = at(30)))) })))
        withSync(fake) { sync, _ ->
            sync.edit(sync.snapshot().agents().single(), narrow)
            // Someone else's revision 2 lands first.
            fake.rows = serverRows(listOf(edition(1, owner), edition(2, owner, settings.copy(name = "Elsewhere"), idN = 60)))
            sync.run()
            val a = sync.snapshot().agents().single()
            assertEquals("conflict", a.pending!!.code)
            assertTrue(fake.sent.isEmpty())
            val rebased = sync.edit(a, a.pending!!.edition.settings)
            assertEquals(id(60), rebased.baseEditionId)
            assertEquals(3, rebased.revisionNo)
            sync.run()
            assertEquals(1, fake.sent.size)
        }
    }

    @Test fun aDelegateSendsNarrowEditsAndLosesTheRightOnRevocationWithoutRollback() {
        val start = listOf(edition(1, owner))
        val fake = FakeRemote(serverRows(start, offers = listOf(offerRow(machine)), self = rick, selfIsDelegate = true),
            ArrayDeque(listOf({ p -> AgentSendResult.Committed(row(p.edition.copy(createdByActorId = rick, createdAt = at(31)))) })))
        withSync(fake, signer = rickNpub) { sync, _ ->
            try { sync.edit(sync.snapshot().agents().single(), wide); fail() } catch (e: AgentConfigException) { assertEquals("owner_approval_required", e.code) }
            val sent = sync.edit(sync.snapshot().agents().single(), narrow)
            sync.run()
            assertEquals(1, fake.sent.size)
            // The machine applies revision 2; then the owner revokes the grant. A queued third edit is rejected, revision 2 stays.
            val applied = start + sent.copy(createdByActorId = rick, createdAt = at(31))
            val st = statusRow(50, owner, sent.id, 2, sent.id, 2)
            fake.rows = serverRows(applied, offers = listOf(offerRow(machine)), statuses = listOf(st), self = rick, selfIsDelegate = true)
            sync.run()
            sync.edit(sync.snapshot().agents().single(), narrow.copy(name = "After"))
            fake.rows = serverRows(applied, statuses = listOf(st), self = rick, selfIsDelegate = false)
            sync.run()
            val a = sync.snapshot().agents().single()
            assertEquals("not_authorised", a.pending!!.code)
            assertEquals(PendingAgentEdition.PendingState.FAILED, a.pending!!.state)
            assertEquals(sent.id, a.requested!!.id)
            assertEquals(1, fake.sent.size)
        }
    }

    @Test fun backupsChainInTheTargetAndOnlyTheOwnerPromotes() {
        val source = edition(3, owner, home = otherWs, idN = 70)
        val fake = FakeRemote(serverRows(), ArrayDeque(listOf({ p -> AgentSendResult.Committed(row(p.edition.copy(createdByActorId = owner, createdAt = at(40)))) })))
        withSync(fake) { sync, _ ->
            val b = sync.backup(source)
            assertEquals(1, b.revisionNo)
            assertEquals(AgentEditionKind.BACKUP, b.kind)
            assertEquals(otherWs, b.homeWorkspaceId)
            sync.run()
            val a = sync.snapshot().agents().single()
            assertTrue(a.isBackupOnly)
            val p = sync.promote(a, mac)
            assertEquals(2, p.revisionNo)
            assertEquals(b.id, p.baseEditionId)
            assertEquals(ws, p.homeWorkspaceId)
            try { sync.backup(source.copy(homeWorkspaceId = ws)); fail() } catch (e: AgentConfigException) { assertEquals("invalid_backup", e.code) }
        }
    }


    @Test fun anEncryptedOrUnreadyWorkspaceSendsNothingAndKeepsTheEdit() = runBlocking {
        for (state in listOf(AgentConfigAvailability.EncryptedWorkspaceUnsupported, AgentConfigAvailability.NeedsSchemaUpdate, AgentConfigAvailability.Unavailable("encryption_state_unknown"))) {
            LocalStore(tempDir()).use { store ->
                val key = AgentConfigStore.key(boundary)
                AgentConfigStore.enqueue(store, ws, key, edition(1, null), "m1")
                val fake = FakeRemote(serverRows(), ArrayDeque(), available = state)
                AgentConfigSync(store, RecordingScheduler(), "b1", ws, key, ownerNpub, { fake }).run()
                assertTrue(fake.sent.isEmpty())
                assertEquals(0, fake.fetches)
                val s = AgentConfigStore.load(store, key)
                assertEquals(1, s.pending.size)
                assertEquals(state.wire, s.availability)
            }
        }
    }

    @Test fun theClientRefusesKnownEncryptedAndUnresolvedWorkspacesWithoutAnyRequest() = runBlocking {
        val transport = StubTransport { 500 to null }
        val tower = TowerClient(TowerOrigin("https://sb4.example"), transport, null)
        val routines = RoutineClient(tower, ws, boundary.appNpub, TestKeys.NPUB)
        val client = AgentConfigClient(tower, ws, boundary.appNpub, TestKeys.NPUB, AgentConfigProfile(7, "0".repeat(64)), routines, TestKeys.NPUB)
        try {
            EncryptedWorkspaceGuard.reset()
            EncryptedWorkspaceGuard.enforceDiscovery(true)
            assertEquals(AgentConfigAvailability.Unavailable("encryption_state_unknown"), client.availability())
            EncryptedWorkspaceGuard.markEncrypted("https://sb4.example", ws)
            assertEquals(AgentConfigAvailability.EncryptedWorkspaceUnsupported, client.availability())
            assertTrue(transport.recorded.isEmpty())
            assertEquals(AgentConfigAvailability.NotBundled, AgentConfigClient(tower, ws, boundary.appNpub, TestKeys.NPUB, null, routines, TestKeys.NPUB).availability())
        } finally { EncryptedWorkspaceGuard.reset() }
    }

    @Test fun identicalAgentIdsInTwoBoundariesStaySeparate() = runBlocking {
        LocalStore(tempDir()).use { store ->
            val other = AgentConfigStore.key(boundary.copy(workspaceId = otherWs))
            AgentConfigStore.enqueue(store, ws, AgentConfigStore.key(boundary), edition(1, null), "m1")
            AgentConfigStore.enqueue(store, otherWs, other, edition(1, null, settings.copy(name = "Other"), home = otherWs), "m2")
            assertEquals("Researcher", AgentConfigStore.load(store, AgentConfigStore.key(boundary)).agents().single().name)
            assertEquals("Other", AgentConfigStore.load(store, other).agents().single().name)
        }
    }

    // Routine trigger consent

    @Test fun consentTemplateMatchesTheSharedVectorAndSignsAsTheAuthor() {
        val v = shared()["consent_event"]!!.jsonObject
        val i = v["input"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content }
        val a = RoutineAssignment(i["channelId"]!!, i["routineId"]!!, i["versionId"]!!, i["decisionId"]!!, i["bindingId"]!!, i["payloadSha256"]!!)
        val t = RoutineTriggerConsent.template(i["workspaceId"]!!, i["appNpub"]!!, i["recordId"]!!, i["ownerId"]!!, a, createdAt = 1)
        val e = v["event"]!!.jsonObject
        assertEquals(e["kind"]!!.jsonPrimitive.content.toInt(), t.kind)
        assertEquals(e["content"]!!.jsonPrimitive.content, t.content)
        assertEquals(e["tags"]!!.jsonArray.map { tag -> tag.jsonArray.map { it.jsonPrimitive.content } }, t.tags)
        val signed = NostrKeys.sign(t, NostrKeys.secretKey(TestKeys.NSEC)!!)
        assertTrue(studio.otherstuff.ambulando.core.nostr.SignatureVerifier.verify(signed))
        val data = RoutineTriggerConsent.rowData(i["ownerId"]!!, a, signed)
        assertEquals(setOf("owner_id", "channel_id", "routine_id", "version_id", "decision_id", "binding_id", "payload_sha256", "consent", "proof"), data.keys)
        assertEquals(signed, TowerJson.decodeFromString(studio.otherstuff.ambulando.core.nostr.NostrEvent.serializer(), data["proof"]!!.jsonPrimitive.content))
    }

    @Test fun anEqualConsentByTheSameAuthorIsReusedNotWrittenAgain() {
        val a = RoutineAssignment(id(1), id(2), id(3), id(4), machine, "a".repeat(64))
        val proof = NostrKeys.sign(RoutineTriggerConsent.template(ws, boundary.appNpub, id(9), owner, a), NostrKeys.secretKey(TestKeys.NSEC)!!)
        val row = JsonObject(RoutineTriggerConsent.rowData(owner, a, proof) + ("created_by_actor_id" to JsonPrimitive(owner)))
        assertTrue(RoutineTriggerConsent.equal(row, owner, owner, a))
        assertFalse(RoutineTriggerConsent.equal(row, owner, rick, a))                                         // another author
        assertFalse(RoutineTriggerConsent.equal(row, owner, owner, a.copy(payloadSha256 = "b".repeat(64))))     // another digest
        assertFalse(RoutineTriggerConsent.equal(JsonObject(row + ("deleted_at" to JsonPrimitive("2026-12-20T00:00:00Z"))), owner, owner, a))
    }

    @Test fun anExistingEqualConsentIsReusedBeforeAnythingIsSignedOrWritten() = runBlocking {
        val a = RoutineAssignment(id(1), id(2), id(3), id(4), machine, "a".repeat(64))
        val proof = NostrKeys.sign(RoutineTriggerConsent.template(ws, boundary.appNpub, id(8), owner, a), NostrKeys.secretKey(TestKeys.NSEC)!!)
        val existing = JsonObject(RoutineTriggerConsent.rowData(owner, a, proof) + ("id" to JsonPrimitive(id(8))) + ("created_by_actor_id" to JsonPrimitive(owner)))
        val transport = StubTransport { r -> if (r.method == "POST" && r.url.endsWith("/tables/${RoutineTriggerConsent.TABLE}/query")) 200 to mapOf("rows" to listOf(existing)) else 500 to null }
        val auth = studio.otherstuff.ambulando.core.nostr.EventSigner { NostrKeys.sign(it, NostrKeys.secretKey(TestKeys.NSEC)!!) }  // NIP-98 only
        val tower = TowerClient(TowerOrigin("https://sb4.example"), transport, auth)
        var signed = 0
        val signer = studio.otherstuff.ambulando.core.nostr.EventSigner { signed++; NostrKeys.sign(it, NostrKeys.secretKey(TestKeys.NSEC)!!) }
        val r = RoutineTriggerConsent.write(tower, AgentConfigProfile(7, "0".repeat(64)), ws, boundary.appNpub, ownerRequester, rick, signer, a, id(9), id(10))
        assertEquals(RoutineTriggerConsent.Outcome.AlreadySigned, r)
        assertEquals(0, signed)
        assertEquals(listOf("POST"), transport.recorded.map { it.method })   // the query only; no insert
    }

    private val ownerRequester get() = RoutineTriggerConsent.Requester(ownerNpub, owner, ownerNpub, owner, false, setOf(owner, rick, stranger))
    private val rickRequester get() = RoutineTriggerConsent.Requester(rickNpub, rick, ownerNpub, owner, true, setOf(owner, rick, stranger))

    @Test fun consentNeedsTheOwnerOrACurrentMemberDelegateWhoDidNotWriteTheEdition() {
        val r = RoutineTriggerConsent
        assertNull(r.refusal(ownerRequester, rick))
        assertNull(r.refusal(ownerRequester, owner))                                      // the owner may enable their own edition
        assertNull(r.refusal(rickRequester, owner))                                       // delegated, someone else's edition
        assertEquals("self_authorisation", r.refusal(rickRequester, rick))                // never their own edition
        assertEquals("not_authorised", r.refusal(rickRequester.copy(selfIsDelegate = false), owner))   // no live grant
        assertEquals("not_authorised", r.refusal(rickRequester.copy(memberActorIds = setOf(owner)), owner))   // no longer a member
        assertEquals("not_authorised", r.refusal(rickRequester.copy(memberActorIds = null), owner))   // members unknown: fail closed
        assertEquals("not_member", r.refusal(rickRequester.copy(selfActorId = null), owner))
        assertEquals("not_member", r.refusal(rickRequester.copy(ownerActorId = null), owner))
        // Signing with the owner's npub is not enough without being the owner's actor.
        assertEquals("not_authorised", r.refusal(ownerRequester.copy(selfActorId = stranger), rick))
    }

    @Test fun aDelegatedConsentIsSignedByTheRequesterInTheOwnersScope() = runBlocking {
        val a = RoutineAssignment(id(1), id(2), id(3), id(4), machine, "a".repeat(64))
        var inserted: JsonObject? = null
        val transport = StubTransport { q ->
            when {
                q.url.endsWith("/tables/${RoutineTriggerConsent.TABLE}/query") -> 200 to mapOf("rows" to emptyList<Any>())
                q.method == "POST" && q.url.contains("/tables/${RoutineTriggerConsent.TABLE}/rows/") -> {
                    inserted = TowerJson.parseToJsonElement(String(q.body!!)).jsonObject
                    200 to mapOf("row" to mapOf("id" to id(9), "row_version" to "1"))
                }
                else -> 500 to null
            }
        }
        val auth = studio.otherstuff.ambulando.core.nostr.EventSigner { NostrKeys.sign(it, NostrKeys.secretKey(TestKeys.NSEC)!!) }
        val tower = TowerClient(TowerOrigin("https://sb4.example"), transport, auth)
        var signed = 0
        val signer = studio.otherstuff.ambulando.core.nostr.EventSigner { signed++; NostrKeys.sign(it, NostrKeys.secretKey(TestKeys.NSEC)!!) }
        val out = RoutineTriggerConsent.write(tower, AgentConfigProfile(7, "0".repeat(64)), ws, boundary.appNpub, rickRequester, owner, signer, a, id(9), id(10))
        assertEquals(RoutineTriggerConsent.Outcome.Signed, out)
        assertEquals(1, signed)
        val data = inserted!!["data"]!!.jsonObject
        assertEquals(owner, data["owner_id"]!!.jsonPrimitive.content)                     // the owner's scope, by column
        assertEquals(id(4), data["decision_id"]!!.jsonPrimitive.content)                  // the exact decision and target
        assertEquals(machine, data["binding_id"]!!.jsonPrimitive.content)
    }

    @Test fun refusedConsentSignsNothingAndSaysWhy() = runBlocking {
        val transport = StubTransport { 500 to null }
        val tower = TowerClient(TowerOrigin("https://sb4.example"), transport, null)
        val a = RoutineAssignment(id(1), id(2), id(3), id(4), machine, "a".repeat(64))
        var signed = 0
        val signer = studio.otherstuff.ambulando.core.nostr.EventSigner { signed++; NostrKeys.sign(it, NostrKeys.secretKey(TestKeys.NSEC)!!) }
        val profile = AgentConfigProfile(7, "0".repeat(64))
        assertEquals(RoutineTriggerConsent.Outcome.NotApplied("not_bundled"), RoutineTriggerConsent.write(tower, null, ws, boundary.appNpub, ownerRequester, rick, signer, a, id(9), id(10)))
        assertEquals(RoutineTriggerConsent.Outcome.NotApplied("self_authorisation"), RoutineTriggerConsent.write(tower, profile, ws, boundary.appNpub, rickRequester, rick, signer, a, id(9), id(10)))
        assertEquals(RoutineTriggerConsent.Outcome.NotApplied("not_authorised"),
            RoutineTriggerConsent.write(tower, profile, ws, boundary.appNpub, rickRequester.copy(selfIsDelegate = false), owner, signer, a, id(9), id(10)))
        assertEquals(0, signed)
        assertTrue(transport.recorded.isEmpty())
    }

    // Bundled storage 7 profile

    @Test fun theBundledProfileIsTheReviewedSolReleaseFixtureAndIsVerifiedByDigest() {
        assertEquals(AgentConfigProfile(7, AgentConfigProfile.REVIEWED_SHA256), AgentConfigProfile.bundled)
        val release = javaClass.classLoader!!.getResourceAsStream("app-schema/ambulando-agents-v7.json")!!.bufferedReader().readText()
        assertEquals(AgentConfigProfile(7, AgentConfigProfile.REVIEWED_SHA256), AgentConfigProfile.reviewed(release, 7, AgentConfigProfile.REVIEWED_SHA256))
        // Any change to the manifest, or a different pin, refuses the profile.
        val tampered = release.replaceFirst("\"max_bytes\": 16384", "\"max_bytes\": 16385")
        assertTrue(tampered != release)
        try { AgentConfigProfile.reviewed(tampered, 7, AgentConfigProfile.REVIEWED_SHA256); fail() } catch (_: IllegalArgumentException) {}
        try { AgentConfigProfile.reviewed(release, 7, "0".repeat(64)); fail() } catch (_: IllegalArgumentException) {}
    }
    private fun event(n: Int, previous: String, revision: Int, action: String) = TowerJson.parseToJsonElement("""
        {"id":"${id(n)}","agent_id":"$agent","owner_id":"$owner","previous_id":"$previous",
         "created_by_actor_id":"${if (action == "propose") rick else owner}","revision_no":$revision,
         "action":"$action","reason":"review","spec":${if (action != "propose") "null" else """
          {"machine_binding_id":"$machine","name":"Scout","harness":"codex","model_id":"example",
           "instructions":"Research only","working_folder":"/work","folders":[{"path":"/work","mode":"read_only"}],
           "internet":"off","instructors":[]}"""}}
    """).jsonObject

    @Test fun existingStorageNineNeedsVerifiedEventBindingAndExactDigest() = runBlocking {
        val sha = approvalProfile!!.sha256
        var digest = sha
        var verified = true
        val transport = StubTransport { request ->
            if (request.url.endsWith("/encryption/state")) 200 to mapOf("workspace_id" to ws, "mode" to "standard")
            else {
                assertTrue(request.url.endsWith("/capabilities"))
                200 to mapOf("contract" to "app-data-v5", "app_slug" to "ambulando", "ready" to true,
                    "storage_manifest_version" to "9", "storage_manifest_sha256" to digest,
                    "manifest_version" to "9", "manifest_sha256" to sha,
                    "read_profile" to mapOf("verified" to true, "version" to "9"),
                    "tables" to (AgentConfigProfile.TABLES + EVENTS).map {
                        mapOf("name" to it, "binding" to mapOf("verified" to (verified || it != EVENTS), "state" to "active"))
                    })
            }
        }
        val auth = studio.otherstuff.ambulando.core.nostr.EventSigner { NostrKeys.sign(it, NostrKeys.secretKey(TestKeys.NSEC)!!) }
        val tower = TowerClient(TowerOrigin("https://sb4.example"), transport, auth)
        val client = AgentConfigClient(tower, ws, boundary.appNpub, TestKeys.NPUB, AgentConfigProfile.bundled,
            RoutineClient(tower, ws, boundary.appNpub, TestKeys.NPUB), TestKeys.NPUB)
        assertEquals(AgentConfigAvailability.Ready, client.availability())
        verified = false
        assertTrue(client.availability() is AgentConfigAvailability.Unavailable)
        verified = true
        digest = "0".repeat(64)
        assertTrue(client.availability() is AgentConfigAvailability.Unavailable)
    }

    @Test fun rejectAndRevokeUseOnlyTheReviewedEventHead() {
        for (action in listOf("reject", "revoke")) {
            val remote = proposals()
            if (action == "revoke") remote.rows = remote.rows.copy(events = remote.rows.events + event(2, id(1), 1, "approve"))
            withSync(remote) { sync, _ ->
                val review = sync.snapshot().reviews().single()
                sync.decide(review, action, "Stop")
                assertTrue(runCatching { sync.run() }.exceptionOrNull() is AgentConfigRetryException)
                val entry = remote.attempts.single()
                assertEquals(review.head, entry.getValue("data").jsonObject.text("previous_id"))
                assertEquals(action, entry.getValue("data").jsonObject.text("action"))
                assertTrue(remote.sent.isEmpty())
            }
        }
    }

    @Test fun exactEventTableAndVersionEightBaseMatchCandidatePin() {
        assertEquals(9L, approvalProfile?.version)
    }

    private fun proposals() = FakeRemote(serverRows(offers = listOf(offerRow(machine))).copy(
        chiefActorId = rick, events = listOf(event(1, "", 1, "propose"))), ArrayDeque())

    @Test fun offlineOwnerDecisionRetriesIdenticallyAndStopsOnRevocation() {
        val remote = proposals()
        withSync(remote) { sync, store ->
            val review = sync.snapshot().reviews().single()
            sync.decide(review, "approve", "")
            assertTrue(runCatching { sync.decide(review, "reject", "") }.isFailure)
            assertTrue(remote.attempts.isEmpty())
            val restarted = AgentConfigSync(store, RecordingScheduler(), "b1", ws, sync.key, ownerNpub, { remote })
            repeat(2) { assertTrue(runCatching { restarted.run() }.exceptionOrNull() is AgentConfigRetryException) }
            assertEquals(remote.attempts.first().toString(), remote.attempts.last().toString())
            val data = remote.attempts.first().getValue("data").jsonObject
            assertEquals(id(1), data.text("previous_id"))
            assertEquals(kotlinx.serialization.json.JsonNull, data["spec"])
            remote.rows = remote.rows.copy(chiefActorId = null)
            restarted.run()
            assertEquals(2, remote.attempts.size)
            assertTrue("error" in restarted.snapshot().decisions.single())
        }
    }

    @Test fun changedRevisionNeedsFreshReviewAndForksFailClosed() {
        val remote = proposals()
        withSync(remote) { sync, _ ->
            val original = sync.snapshot().reviews().single()
            assertTrue(runCatching { sync.decide(original, "request_changes", " ") }.isFailure)
            sync.decide(original, "approve", "")
            remote.rows = remote.rows.copy(events = listOf(event(3, id(2), 2, "propose"),
                event(2, id(1), 1, "request_changes")) + remote.rows.events)
            sync.run()
            assertTrue(remote.attempts.isEmpty())
            val state = sync.snapshot()
            assertEquals(2, state.reviews().single().revision)
            assertTrue(runCatching { state.decision(original, "approve", "") }.isFailure)
            assertTrue(state.copy(events = state.events + event(4, id(1), 1, "reject")).reviews().isEmpty())
            val approved = state.copy(events = state.events + event(5, id(3), 2, "approve"))
            assertEquals(listOf("revoke"), approved.reviews().single().actions)
            assertTrue(approved.copy(events = approved.events + event(6, id(5), 2, "claim")).reviews().single().actions.isEmpty())
        }
    }
    @Test fun lostReplyIsReconciledWithoutSecondDecision() {
        val remote = proposals().apply { loseAcknowledgement = true }
        withSync(remote) { sync, _ ->
            sync.decide(sync.snapshot().reviews().single(), "request_changes", "Use read-only access")
            assertTrue(runCatching { sync.run() }.exceptionOrNull() is AgentConfigRetryException)
            sync.run()
            assertEquals(1, remote.attempts.size)
            assertTrue(sync.snapshot().decisions.isEmpty())
            assertEquals("request_changes", sync.snapshot().reviews().single().action)
        }
    }
}
