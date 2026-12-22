package studio.otherstuff.ambulando.core.crypto

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.support.*
import studio.otherstuff.ambulando.core.surfaces.*
import studio.otherstuff.ambulando.core.transport.*
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.Base64
import java.util.UUID

/** In-memory owner private records with the existing CAS semantics: 16-item pages, `expected_revision`, 409 on mismatch. */
class PrivateRecordsFixture(private val owner: String) : HttpTransport {
    val namespaces = mutableMapOf<String, java.util.TreeMap<String, JsonObject>>()
    var online = true
    var loseNextReply = false
    val puts = mutableListOf<Pair<String, JsonObject>>()
    var beforePut: (String) -> Unit = {}

    fun space(ns: String) = namespaces.getOrPut(ns) { java.util.TreeMap() }
    fun revision(ns: String, key: String) = space(ns)[key]?.getValue("revision")?.jsonPrimitive?.content?.toLong() ?: 0L
    fun item(key: String, revision: Long, cipher: String) = buildJsonObject {
        put("key", key); put("revision", revision.toString()); put("ciphertext", cipher); put("updated_at", Instant.now().toString())
    }

    override suspend fun send(request: HttpRequest): HttpResponse {
        if (!online) throw IOException("offline")
        val auth = Base64.getDecoder().decode(request.header("Authorization")!!.removePrefix("Nostr "))
        val event = WireJson.decodeFromString<NostrEvent>(auth.decodeToString())
        assertTrue(SignatureVerifier.verify(event))
        assertEquals(owner, event.pubkey)
        assertEquals(NIP98.tags(request.url, request.method, request.body), event.tags)
        val path = request.url.substringAfter("/api/v4/user/private/").substringBefore('?')
        val ns = path.substringBefore('/')
        if (request.method == "GET") {
            val after = request.url.substringAfter("?after=", "")
            val page = space(ns).filterKeys { it > after }
            val batch = page.values.take(16)
            return HttpResponse(200, buildJsonObject {
                put("items", JsonArray(batch))
                put("next_after", if (page.size > 16) JsonPrimitive(page.keys.elementAt(15)) else JsonNull)
            }.toString().toByteArray())
        }
        val key = path.substringAfter('/')
        beforePut(key)
        val body = Json.parseToJsonElement(request.body!!.decodeToString()).jsonObject
        assertEquals(setOf("expected_revision", "ciphertext"), body.keys)
        val expected = body.getValue("expected_revision").jsonPrimitive.content.toLong()
        if (expected != revision(ns, key)) return HttpResponse(409, byteArrayOf())
        val saved = item(key, expected + 1, body.getValue("ciphertext").jsonPrimitive.content)
        space(ns)[key] = saved
        puts += key to saved
        if (loseNextReply) { loseNextReply = false; throw IOException("response lost") }
        return HttpResponse(200, saved.toString().toByteArray())
    }
}

class AgentProfilesTest {
    private val root = tempDir()
    private val fixture = Json.parseToJsonElement(javaClass.getResource("/agents/ambulando-agents-v2.json")!!.readText()).jsonObject
    private val agent = fixture.getValue("agent").jsonPrimitive.content
    private val host = fixture.getValue("host").jsonPrimitive.content
    private val otherHost = "4".repeat(64)
    private val base = "1".repeat(64)
    @After fun cleanup() { root.deleteRecursively() }

    private fun record(owner: String, json: String) =
        Json.decodeFromString<AgentRecord>(fixture.getValue(json).jsonObject.toString().replace("OWNER", owner))

    private suspend fun publish(identity: IdentityService, server: PrivateRecordsFixture, ns: String, r: AgentRecord): AgentRecord {
        val revision = server.revision(ns, r.key) + 1
        val value = r.copy(revision = revision.toString())
        val me = identity.publicKeyHex()
        val cipher = identity.nip44(me, me, Json.encodeToString(value), false)
        server.space(ns)[r.key] = server.item(r.key, revision, cipher)
        return value
    }

    private suspend fun opened(identity: IdentityService, owner: String, item: JsonObject) =
        Json.parseToJsonElement(identity.nip44(owner, owner, item.getValue("ciphertext").jsonPrimitive.content, true)).jsonObject

    @Test fun sharedSpendingCommandIsBoundToTheExactAuthority() {
        val source = javaClass.getResource("/agents/spending-v2.json")!!.readText()
        val data = Json.parseToJsonElement(source).jsonObject
        val snapshot = Json.decodeFromJsonElement<AgentRecord>(data.getValue("snapshot"))
        val edit = Json.decodeFromJsonElement<AgentRecord>(data.getValue("command"))
        listOf(snapshot, edit).forEach { it.validate(AgentSlots.V2) }
        val command = requireNotNull(edit.command())
        val now = Instant.ofEpochSecond(1800000000)
        val swift = Json.parseToJsonElement(javaClass.getResource("/agents/spending-swift.json")!!.readText()).jsonObject
        assertEquals(snapshot, Json.decodeFromJsonElement<AgentRecord>(swift.getValue("snapshot")))
        val receipt = Json.decodeFromJsonElement<AgentRecord>(swift.getValue("receipt"))
        receipt.validate(AgentSlots.V2)
        val grant = requireNotNull(receipt.permission())
        assertEquals(command.request, grant.request)
        assertEquals(SpendingTerm.WEEK, grant.term)
        assertEquals(SpendingState.ACTIVE, grant.status(now))
        assertEquals(SpendingState.EXPIRED, grant.status(now.plusSeconds(604800)))
        assertTrue(command.validFor(edit, snapshot, now))
        assertEquals(edit.spendingRequest, Json.encodeToJsonElement(command))
        assertFalse(command.copy(payer = otherHost).validFor(edit, snapshot, now))
        assertFalse(command.copy(duration = -1).validFor(edit, snapshot, now))
        assertFalse(command.copy(revision = "2").validFor(edit, snapshot, now))
        assertFalse(command.validFor(edit, snapshot.copy(base = otherHost), now))
        assertFalse(command.validFor(edit, snapshot.copy(spending = null), now))
    }

    @Test fun spendingRequiresExplicitHostEvidenceAndExpiresAtTheBoundary() {
        val owner = "a".repeat(64)
        val snapshot = record(owner, "snapshot")
        assertNull(snapshot.permission())
        val now = Instant.ofEpochSecond(1700000000)
        for (term in SpendingTerm.entries) {
            val until = term.expiresAt(now)
            val permission = AgentSpending(owner, base, "active", term.seconds, until?.epochSecond)
            fun read(value: AgentSpending) = snapshot.copy(spending = Json.encodeToJsonElement(value)).permission()
            assertEquals(permission, read(permission))
            assertNull(read(permission.copy(payer = otherHost)))
            assertNull(read(permission.copy(state = "unknown")))
            assertEquals(SpendingState.INSUFFICIENT_CREDIT, permission.copy(state = "insufficient_credit").status(now))
            assertEquals(SpendingState.REVOKED, permission.copy(state = "revoked").status(now.plusSeconds(2000000)))
            if (until == null) assertEquals(SpendingState.ACTIVE, permission.status(now.plusSeconds(2000000)))
            else {
                assertNull(read(permission.copy(expiresAt = null)))
                assertEquals(SpendingState.ACTIVE, permission.status(until.minusNanos(1)))
                assertEquals(SpendingState.EXPIRED, permission.status(until))
            }
        }
    }

    @Test fun encryptedSpendingSurvivesRestartAndReceiptWithoutReplayingOnProfileEdit() = runBlocking {
        val identity = makeIdentity(directory = root)
        val owner = identity.publicKeyHex()
        val server = PrivateRecordsFixture(owner)
        fun client() = AgentProfileMailbox(root, "https://test.invalid", owner, identity, server) { true }
        val ns = AgentSlots.V2
        val snapshot = record(owner, "snapshot")
        var permission = AgentSpending(owner, base, "off")
        suspend fun report() = publish(identity, server, ns, snapshot.copy(spending = Json.encodeToJsonElement(permission)))
        report()
        val mailbox = client()
        mailbox.sync()
        for (action in SpendingAction.entries) {
            val row = mailbox.read().single()
            mailbox.changeSpending(row, action, SpendingTerm.DAY.takeIf { action == SpendingAction.APPROVE })
            assertTrue(client().read().single().queued)
            report() // a host heartbeat alone does not invalidate the request
            client().sync(spendingOnly = true)
            val pending = mailbox.read().single()
            assertEquals(ProfileState.PENDING, pending.state)
            val edit = requireNotNull(pending.edit)
            val command = requireNotNull(edit.command())
            val start = Instant.ofEpochSecond(command.createdAt)
            assertTrue(command.validFor(edit, snapshot.copy(spending = Json.encodeToJsonElement(permission)), start.plusSeconds(179)))
            assertFalse(command.validFor(edit, snapshot.copy(spending = Json.encodeToJsonElement(permission)), start.plusSeconds(180)))
            assertFalse(command.validFor(edit, snapshot.copy(spending = Json.encodeToJsonElement(permission.copy(authority = otherHost))), start))
            assertEquals(action.name.lowercase(), command.action)
            assertEquals(if (action == SpendingAction.REVOKE) 0L else 86400L, command.duration)
            assertNull(edit.spending)
            assertEquals(snapshot.name, edit.name)
            permission = permission.copy(request = command.request, duration = 86400,
                state = if (action == SpendingAction.REVOKE) "revoked" else "active",
                expiresAt = command.createdAt + 86400)
            report()
            mailbox.sync()
            assertEquals(ProfileState.UP_TO_DATE, mailbox.read().single().state)
        }
        val row = mailbox.read().single()
        mailbox.save(row, requireNotNull(row.profile))
        mailbox.sync()
        val wire = opened(identity, owner, server.puts.last().second)
        assertFalse(wire.containsKey("spendingRequest"))
        assertFalse(wire.containsKey("spending"))
    }

    @Test fun sharedWireFixtureKeysAndRecords() = runBlocking {
        assertEquals(AgentSlots.V2, fixture.getValue("namespace").jsonPrimitive.content)
        assertEquals(fixture.getValue("profileKey").jsonPrimitive.content, AgentSlots.profile(agent))
        assertEquals(fixture.getValue("profileKey").jsonPrimitive.content, AgentSlots.profile(fixture.getValue("agentUppercase").jsonPrimitive.content))
        assertNotEquals(fixture.getValue("notProfileKeyOfUppercaseBytes").jsonPrimitive.content, AgentSlots.profile(agent))
        assertEquals(fixture.getValue("hostKey").jsonPrimitive.content, AgentSlots.host(host, agent))
        val owner = makeIdentity(directory = root).publicKeyHex()
        listOf("snapshot", "profile", "receipt").forEach { record(owner, it).validate(AgentSlots.V2) }
        // e_ requests belong only to v1 and p_ only to v2.
        val e = record(owner, "profile").copy(key = AgentSlots.edit(host, agent))
        e.validate(AgentSlots.V1)
        assertTrue(runCatching { e.validate(AgentSlots.V2) }.isFailure)
        assertTrue(runCatching { record(owner, "profile").validate(AgentSlots.V1) }.isFailure)
        // A p_ request must be pending with a request ID; tolerant reading allows unknown fields but writes none.
        assertTrue(runCatching { record(owner, "profile").copy(status = "applied").validate(AgentSlots.V2) }.isFailure)
        assertEquals(14, Json.encodeToJsonElement(record(owner, "profile")).jsonObject.keys.size)
    }

    @Test fun migrationHoldsLegacyDraftsUntilExplicitReplacement() = runBlocking {
        val identity = makeIdentity(directory = root)
        val owner = identity.publicKeyHex()
        val server = PrivateRecordsFixture(owner)
        var active = true
        val agents = OwnedAgents(root, "https://test.invalid", owner, identity, server) { active }
        val v1 = record(owner, "snapshot").copy(key = AgentSlots.host(host, agent))
        publish(identity, server, AgentSlots.V1, v1)
        agents.sync()
        val before = agents.read().single()
        assertFalse(before.migrated)
        // Older hosts are read-only: no new legacy edit can be created through the unified model.
        assertEquals(EditBlock.LEGACY_HOST, before.block)
        assertTrue(runCatching { before.edit("ada", "x", "", "") }.isFailure)
        assertTrue(runCatching { agents.save(before, OwnedAgentEdit(host, agent, base, "ada", "x", "", "")) }.isFailure)
        // An offline v1 draft saved by an earlier version is preserved for review and never uploaded.
        agents.legacy.save(before.legacy.single(), OwnedAgentEdit(host, agent, base, "ada", "Legacy", "Writes briefs", "Be brief."))
        agents.sync()
        val kept = agents.read().single()
        assertTrue(kept.queued && kept.held)
        assertEquals("Legacy", kept.draft!!.displayName)
        assertTrue("legacy draft must not be uploaded", server.puts.isEmpty())
        publish(identity, server, AgentSlots.V2, record(owner, "snapshot"))
        agents.sync()
        val migrated = agents.read().single()
        assertTrue(migrated.migrated)
        assertTrue(migrated.held)
        assertEquals(1, migrated.legacyOutstanding.size)
        assertEquals("Legacy", migrated.draft!!.displayName)
        assertTrue("legacy draft must not be uploaded after migration", server.puts.isEmpty())
        // Legacy edits are closed for a migrated agent.
        assertTrue(runCatching { agents.legacy.save(migrated.legacy.single(), migrated.legacy.single().hostProfile.let {
            OwnedAgentEdit(host, agent, base, "x", "", "", "") }, agents.profiles.hosted()) }.isFailure)
        // Explicit replacement queues the v2 profile and drops the unsent v1 draft.
        agents.save(migrated, migrated.edit("ada", "Ada Lovelace", "Writes briefs", "Be brief."))
        val replaced = agents.read().single()
        assertTrue(replaced.legacyOutstanding.isEmpty())
        assertFalse(replaced.legacy.single().queued)
        assertEquals(ProfileState.PENDING, replaced.state)
        agents.sync()
        assertEquals(listOf(AgentSlots.profile(agent)), server.puts.map { it.first })
        val sent = opened(identity, owner, server.puts.single().second)
        val expected = record(owner, "profile")
        assertEquals(expected.copy(request = sent.getValue("request").jsonPrimitive.content), Json.decodeFromJsonElement<AgentRecord>(sent))
        assertEquals(ProfileState.PENDING, agents.read().single().state)
        // The host's matching receipt completes the edit; no automatic follow-up writes.
        publish(identity, server, AgentSlots.V2, record(owner, "receipt").copy(request = sent.getValue("request").jsonPrimitive.content))
        agents.sync()
        val done = agents.read().single()
        assertEquals(ProfileState.UP_TO_DATE, done.state)
        assertEquals("Ada Lovelace", done.profile!!.displayName)
        assertEquals(1, server.puts.size)
        active = false
        assertTrue(runCatching { agents.read() }.isFailure)
    }

    @Test fun openEditorSurvivesHeartbeatButCannotRebaseOntoAnotherGeneration() = runBlocking {
        val identity = makeIdentity(directory = root)
        val owner = identity.publicKeyHex()
        val server = PrivateRecordsFixture(owner)
        val agents = OwnedAgents(root, "https://test.invalid", owner, identity, server) { true }
        val snapshot = record(owner, "snapshot")
        suspend fun refresh(value: AgentRecord): OwnedAgent {
            publish(identity, server, AgentSlots.V2, value)
            agents.sync()
            return agents.read().single()
        }
        val opened = refresh(snapshot)
        assertTrue(opened.sameEditBase(refresh(snapshot)))
        assertFalse(opened.sameEditBase(refresh(snapshot.copy(base = otherHost, name = "New name"))))
        assertTrue(runCatching { agents.save(opened, opened.edit("Old draft", "", "", "")) }.isFailure)
        assertFalse(agents.read().single().queued)
    }

    @Test fun olderHostKeepsLegacyDraftForReviewUntilDiscarded() = runBlocking {
        val identity = makeIdentity(directory = root)
        val owner = identity.publicKeyHex()
        val server = PrivateRecordsFixture(owner)
        val agents = OwnedAgents(root, "https://test.invalid", owner, identity, server) { true }
        publish(identity, server, AgentSlots.V1, record(owner, "snapshot"))
        agents.sync()
        agents.legacy.save(agents.read().single().legacy.single(), OwnedAgentEdit(host, agent, base, "ada", "Kept", "", ""))
        repeat(2) { agents.sync() }
        val kept = agents.read().single()
        assertTrue(server.puts.isEmpty())
        assertEquals(EditBlock.LEGACY_HOST, kept.block)
        assertTrue(kept.discardable && kept.held)
        assertEquals("Kept", kept.draft!!.displayName)
        assertEquals(1, kept.legacyOutstanding.size)
        agents.discard(kept)
        val cleared = agents.read().single()
        assertFalse(cleared.queued || cleared.held)
        assertEquals(ProfileState.UP_TO_DATE, cleared.state)
        assertTrue(server.puts.isEmpty())
    }

    @Test fun deliveredLegacyEditNeedsReviewBeforeProfileUploads() = runBlocking {
        val identity = makeIdentity(directory = root)
        val owner = identity.publicKeyHex()
        val server = PrivateRecordsFixture(owner)
        val agents = OwnedAgents(root, "https://test.invalid", owner, identity, server) { true }
        publish(identity, server, AgentSlots.V1, record(owner, "snapshot"))
        agents.sync()
        val row = agents.read().single()
        // An earlier version delivered this v1 edit before upgrade.
        agents.legacy.save(row.legacy.single(), OwnedAgentEdit(host, agent, base, "ada", "Delivered", "", ""))
        agents.legacy.sync()
        assertEquals(AgentSlots.edit(host, agent), server.puts.single().first)
        agents.sync()
        assertFalse(agents.read().single().queued)
        publish(identity, server, AgentSlots.V2, record(owner, "snapshot"))
        agents.sync()
        val migrated = agents.read().single()
        assertTrue(migrated.held)
        assertFalse(migrated.legacyOutstanding.single().queued)
        agents.resolveLegacy(migrated)
        val reviewed = agents.read().single()
        assertFalse(reviewed.held)
        assertTrue(reviewed.legacyOutstanding.isEmpty())
        agents.save(reviewed, reviewed.edit("ada", "After review", "", ""))
        agents.sync()
        assertEquals(AgentSlots.profile(agent), server.puts.last().first)
    }

    @Test fun offlineSaveLostReplyAndCompetingDevice() = runBlocking {
        val identity = makeIdentity(directory = root)
        val owner = identity.publicKeyHex()
        val server = PrivateRecordsFixture(owner)
        val box = AgentProfileMailbox(root, "https://test.invalid", owner, identity, server) { true }
        publish(identity, server, AgentSlots.V2, record(owner, "snapshot"))
        box.sync()
        server.online = false
        val first = box.read().single()
        assertEquals(host, first.target!!.host)
        assertFalse(first.target!!.offline(Instant.now()))
        box.save(first, OwnedAgentEdit(host, agent, base, "ada", "Offline", "", "Private instructions"))
        assertTrue(runCatching { box.sync() }.isFailure)
        assertTrue(box.read().single().queued)
        assertEquals(ProfileState.PENDING, box.read().single().state)
        assertFalse(root.walk().filter { it.isFile }.any { it.readText().contains("Private instructions") })
        // Reconnect with a lost response: the next full scan resolves it without a second write.
        server.online = true
        server.loseNextReply = true
        assertTrue(runCatching { box.sync() }.isFailure)
        box.sync()
        assertEquals(1, server.puts.size)
        assertFalse(box.read().single().queued)
        // Another device saves a different profile at the same revision first.
        val pending = box.read().single()
        publish(identity, server, AgentSlots.V2, record(owner, "receipt").copy(request = pending.request!!, displayName = "Offline"))
        box.sync()
        val applied = box.read().single()
        assertEquals(ProfileState.UP_TO_DATE, applied.state)
        val receiptBase = "2".repeat(64)
        box.save(applied, OwnedAgentEdit(host, agent, receiptBase, "ada", "Mine", "", ""))
        server.beforePut = { key ->
            server.beforePut = {}
            runBlocking { publish(identity, server, AgentSlots.V2, record(owner, "profile").copy(base = receiptBase,
                displayName = "Theirs", request = UUID.randomUUID().toString())) }
            assertEquals(AgentSlots.profile(agent), key)
        }
        box.sync()
        val conflict = box.read().single()
        assertEquals(ProfileState.CONFLICT, conflict.state)
        assertTrue(conflict.collision)
        assertTrue(runCatching { box.save(conflict, OwnedAgentEdit(host, agent, receiptBase, "ada", "Again", "", "")) }.isFailure)
        val putsBefore = server.puts.size
        box.sync()
        assertEquals("no automatic overwrite of a concurrent change", putsBefore, server.puts.size)
        box.discard(conflict)
        assertEquals("Theirs", box.read().single().profile!!.displayName)
        assertEquals(ProfileState.PENDING, box.read().single().state)
    }

    @Test fun hostReceiptStatesAndBindingRules() = runBlocking {
        val identity = makeIdentity(directory = root)
        val owner = identity.publicKeyHex()
        val server = PrivateRecordsFixture(owner)
        val box = AgentProfileMailbox(root, "https://test.invalid", owner, identity, server) { true }
        publish(identity, server, AgentSlots.V2, record(owner, "snapshot"))
        box.sync()
        val row = box.read().single()
        box.save(row, OwnedAgentEdit(host, agent, base, "ada", "Rejected", "", ""))
        box.sync()
        val request = box.read().single().request!!
        publish(identity, server, AgentSlots.V2, record(owner, "snapshot").copy(status = "rejected", request = request))
        box.sync()
        assertEquals(ProfileState.FAILED, box.read().single().state)
        assertEquals("Rejected", box.read().single().draft!!.displayName)
        publish(identity, server, AgentSlots.V2, record(owner, "snapshot").copy(status = "conflict", request = request))
        box.sync()
        assertEquals(ProfileState.CONFLICT, box.read().single().state)
        // The host's configuration changed under a pending edit.
        val retry = box.read().single()
        box.save(retry, OwnedAgentEdit(host, agent, base, "ada", "Retry", "", ""))
        box.sync()
        publish(identity, server, AgentSlots.V2, record(owner, "snapshot").copy(base = "9".repeat(64)))
        box.sync()
        assertEquals(ProfileState.CONFLICT, box.read().single().state)
        // A second host for the same agent makes the edit target ambiguous: no edit, no duplicate profile.
        publish(identity, server, AgentSlots.V2, record(owner, "snapshot").copy(host = otherHost, key = AgentSlots.host(otherHost, agent)))
        box.sync()
        val ambiguous = box.read().single()
        assertEquals(2, ambiguous.hosts.size)
        assertNull(ambiguous.target)
        assertTrue(runCatching { box.save(ambiguous, OwnedAgentEdit(host, agent, "9".repeat(64), "ada", "", "", "")) }.isFailure)
        assertEquals(1, server.space(AgentSlots.V2).keys.count { it.startsWith("p_") })
        // A record bound to another owner is rejected and does not replace the verified cache.
        publish(identity, server, AgentSlots.V2, record(owner, "snapshot").copy(owner = agent))
        assertTrue(runCatching { box.sync() }.isFailure)
        assertEquals(2, box.read().single().hosts.size)
    }

    @Test fun accountAndOriginPartitionsAndLock() = runBlocking {
        val identity = makeIdentity(directory = root)
        val owner = identity.publicKeyHex()
        val server = PrivateRecordsFixture(owner)
        publish(identity, server, AgentSlots.V2, record(owner, "snapshot"))
        OwnedAgents(root, "https://test.invalid", owner, identity, server) { true }.sync()
        assertEquals(1, OwnedAgents(root, "https://test.invalid", owner, identity, server) { true }.read().size)
        assertTrue(OwnedAgents(root, "https://elsewhere.invalid", owner, identity, server) { true }.read().isEmpty())
        val other = IdentityService(File(root, "second"), MemorySecretStore())
        other.createIdentity("123456")
        assertTrue(OwnedAgents(root, "https://test.invalid", other.publicKeyHex(), other, server) { true }.read().isEmpty())
        identity.lock()
        assertTrue(runCatching { OwnedAgents(root, "https://test.invalid", owner, identity, server) { true }.read() }.isFailure)
    }

    @Test fun directoryMergesSourcesFiltersAndGatesSections() = runBlocking {
        val identity = makeIdentity(directory = root)
        val owner = identity.publicKeyHex()
        val server = PrivateRecordsFixture(owner)
        publish(identity, server, AgentSlots.V2, record(owner, "snapshot"))
        val agents = OwnedAgents(root, "https://test.invalid", owner, identity, server) { true }
        agents.sync()
        val owned = agents.read()
        val npub = NostrKeys.npub(agent)!!
        val coworker = NostrKeys.npub("5".repeat(64))!!
        val member = NostrKeys.npub("6".repeat(64))!!
        fun install(id: String, who: String, caps: List<String>) = WorkspaceAgentRecord("w", id, who, "Installed", null, caps, 0, true, false, 1, "", buildJsonObject { })
        val all = AgentDirectory.merge(owned, listOf(install("a", npub, listOf("chat")), install("b", coworker, emptyList())),
            listOf(member to "Helper"), workspaceAvailable = true, launchers = setOf(npub))
        assertEquals(3, all.size)
        val mine = all.single { it.npub == npub }
        assertTrue(mine.mine && mine.inWorkspace && mine.launcher)
        assertEquals("Ada", mine.name)
        assertEquals(AgentSection.entries.toList(), mine.sections())
        val ws = all.single { it.npub == coworker }
        assertFalse(ws.canEdit)
        assertEquals(listOf(AgentSection.OVERVIEW, AgentSection.ACCESS, AgentSection.ACTIVITY, AgentSection.ADVANCED), ws.sections())
        assertEquals(listOf(npub), AgentDirectory.visible(all, AgentFilter.MINE, "").map { it.npub })
        assertEquals(3, AgentDirectory.visible(all, AgentFilter.WORKSPACE, "").size)
        assertTrue(AgentDirectory.visible(all, AgentFilter.DEVICE, "").isEmpty())
        assertEquals(listOf(npub), AgentDirectory.visible(all, AgentFilter.ALL, "studio mac").map { it.npub })
        assertEquals(listOf(member), AgentDirectory.visible(all, AgentFilter.ALL, "helper").map { it.npub })
        // A draft saved here is an indicator, never a This device source.
        agents.save(owned.single(), owned.single().edit("ada", "Local", "", ""))
        val local = AgentDirectory.merge(agents.read(), emptyList(), emptyList(), workspaceAvailable = true)
        assertTrue(local.single().savedHere)
        assertTrue(AgentDirectory.visible(local, AgentFilter.DEVICE, "").isEmpty())
        // Only a verified host key running on this device counts, and the filter is offered only where hosting exists.
        val hosted = AgentDirectory.merge(agents.read(), emptyList(), emptyList(), workspaceAvailable = true, deviceHosts = setOf(host))
        assertEquals(listOf(npub), AgentDirectory.visible(hosted, AgentFilter.DEVICE, "").map { it.npub })
        assertEquals(listOf(AgentFilter.ALL, AgentFilter.MINE, AgentFilter.WORKSPACE), AgentDirectory.filters(canHost = false))
        assertEquals(AgentFilter.entries.toList(), AgentDirectory.filters(canHost = true))
        // Workspace access removal hides only workspace rows; account-owned agents remain.
        val removed = AgentDirectory.merge(owned, listOf(install("b", coworker, emptyList())), listOf(member to null), workspaceAvailable = false)
        assertEquals(listOf(npub), removed.map { it.npub })
        assertEquals(listOf(AgentSection.OVERVIEW, AgentSection.ACCESS, AgentSection.ADVANCED), removed.single().sections())
    }
}
