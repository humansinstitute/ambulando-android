package studio.otherstuff.ambulando.core.agentcontrol

import java.time.Instant
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import studio.otherstuff.ambulando.core.crypto.Nip44Self
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.nostr.Hex
import studio.otherstuff.ambulando.core.nostr.NostrEvent
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.nostr.SignatureVerifier
import studio.otherstuff.ambulando.core.transport.EventChunks
import studio.otherstuff.ambulando.core.transport.EventStreamTransport
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.HttpResponse
import studio.otherstuff.ambulando.core.transport.HttpResponseHead
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerError
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.wsenc.SyncEnvelope

/**
 * End-to-end interoperability and regression tests for Android `AgentControlClient` + `AgentControlController`
 * against a strict in-process NStack `/api/v5/agent-control` contract double enforcing Rev 1 + Strengthened A.
 */
class AgentControlControllerTest {
    private val origin = "https://nstack.test.invalid"
    private val ownerSec = ByteArray(32) { (0x11 + it).toByte() }
    private val ownerNpub = NostrKeys.npub(NostrKeys.publicKeyHex(ownerSec))!!
    private val deviceASec = ByteArray(32) { (0x31 + it).toByte() }
    private val deviceANpub = NostrKeys.npub(NostrKeys.publicKeyHex(deviceASec))!!
    private val deviceBSec = ByteArray(32) { (0x51 + it).toByte() }
    private val deviceBNpub = NostrKeys.npub(NostrKeys.publicKeyHex(deviceBSec))!!
    private val cosSec = ByteArray(32) { (0x71 + it).toByte() }
    private val cosNpub = NostrKeys.npub(NostrKeys.publicKeyHex(cosSec))!!
    private val readerSec = ByteArray(32) { (0x81 + it).toByte() }
    private val readerNpub = NostrKeys.npub(NostrKeys.publicKeyHex(readerSec))!!
    private val agentSec = ByteArray(32) { (0x91 + it).toByte() }
    private val agentNpub = NostrKeys.npub(NostrKeys.publicKeyHex(agentSec))!!

    private var signatures = 0
    private fun signerFor(secret: ByteArray): EventSigner = EventSigner { template -> signatures++; NostrKeys.sign(template, secret) }

    private fun nip44For(secret: ByteArray): suspend (String, String, Boolean) -> String = { peerHex, text, decrypt ->
        val peer = Hex.decode(peerHex)!!
        if (decrypt) Nip44Self.decrypt(secret, text, peer) else Nip44Self.encrypt(secret, text, peer)
    }

    private fun controllerFor(
        server: FakeAgentControlServer,
        secret: ByteArray,
        signerNpub: String,
        cache: AgentControlCacheStore = MemoryAgentControlCache(),
    ): AgentControlController {
        val tower = TowerClient(TowerOrigin(origin), server, signerFor(secret))
        val client = AgentControlClient(tower, server)
        return AgentControlController(
            boundary = AgentControlBoundary(origin, ownerNpub, signerNpub),
            client = client,
            signer = signerFor(secret),
            nip44 = nip44For(secret),
            cache = cache,
            membershipTarget = { id ->
                if (id == server.selectedWorkspace) AgentMembershipTarget { true } else null
            },
            clock = { Instant.parse("2026-12-31T04:00:00Z") },
        )
    }

    @Test
    fun initPairCreateEditMultiAppAndZeroPlaintextGuarantee() = checkFirstMembership(false)

    @Test
    fun ownerEditBeforeFirstMembership() = checkFirstMembership(true)

    private fun checkFirstMembership(edit: Boolean) = runBlocking {
        val server = FakeAgentControlServer(ownerNpub)
        val cache = MemoryAgentControlCache()
        val owner = controllerFor(server, ownerSec, ownerNpub, cache)

        // 1. Uninitialized returns Uninitialized (404 account_not_initialized)
        val uninit = owner.refresh()
        assertNotNull(uninit)
        assertFalse(uninit!!.initialized)
        assertTrue(owner.state.value is AgentControlUiState.Uninitialized)

        // 2. Owner initializes at epoch 1, policy_rev 1
        val initialized = owner.ensureInitialized()
        assertTrue(initialized.initialized)
        assertEquals(1L, initialized.currentEpoch)
        assertEquals(1L, initialized.policyRev)

        // 3. Pair device A and device B
        val afterPair = owner.pairDevice(deviceANpub, "Test host", "macos")
        assertEquals(1, afterPair.activeDevices.size)
        assertEquals("Test host", afterPair.activeDevices.single().metadata?.name)
        owner.pairDevice(deviceBNpub, "Backup Linux Host", "linux")

        // 4. Create agent on device A with multi-app workspace enrolment (no app_npub)
        val secretMarker = "TOP-SECRET-AGENT-INSTRUCTIONS-991"
        val workspaceId = "11111111-2222-4333-8444-555555555555"
        val desired = AgentDesiredState(
            agentId = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
            name = "Grug",
            about = "Complexity reviewer",
            instructions = secretMarker,
            providerMode = "byo_cli_sdk",
            cliKind = "antigravity",
            modelId = "gemini-4-neon-high",
            workingFolder = "/srv/example/.ambulando/grug",
            hostFolders = listOf(HostFolder("/srv/example/code", "read_only")),
            internetMode = "off",
            workspaces = listOf(
                AgentWorkspaceEnrollment(
                    origin = origin,
                    workspaceId = workspaceId,
                    trustedAuthors = listOf(ownerNpub),
                    allowUnmentionedDm = true,
                    allowedApps = listOf("*"),
                ),
            ),
        )
        val afterCreate = owner.createAgent(deviceANpub, desired)
        val created = afterCreate.agents.single()
        assertEquals("Grug", created.desired.name)
        assertEquals(secretMarker, created.desired.instructions)
        assertEquals(listOf("*"), created.desired.workspaces.single().allowedApps)

        val current = if (edit) {
            owner.updateDesired(created.agentId, created.desired.copy(instructions = "$secretMarker edited")).agents.single()
        } else created
        assertEquals(if (edit) 2L else 1L, current.desiredRev)
        assertTrue(server.admissions.isEmpty())

        // Recover an existing owner-created agent from a fresh signed provisioning report.
        val pending = AgentReportedState(
            agentId = created.agentId, agentNpub = agentNpub, pendingDesiredRev = current.desiredRev,
            pendingDesiredSigId = current.desiredSigId, pendingReason = "workspace_membership_required",
            connectionState = "stopped",
        )
        server.publishReportedFromDevice(deviceASec, deviceANpub, created.agentId, agentNpub, pending)
        val snapshot = owner.refresh()!!
        val provisioning = snapshot.agents.single()
        assertEquals(agentNpub, snapshot.pendingIdentity(provisioning))
        if (edit) {
            assertNull(snapshot.pendingIdentity(provisioning.copy(reported = pending.copy(pendingDesiredSigId = created.desiredSigId))))
        }
        assertTrue(provisioning.membershipStatus!!.contains("unavailable"))
        listOf(
            provisioning.copy(state = "removed"), provisioning.copy(state = "pending_owner_approval"),
            provisioning.copy(desiredSignerNpub = cosNpub), provisioning.copy(reportedStale = true),
            provisioning.copy(reportedRev = 2), provisioning.copy(agentNpub = readerNpub), provisioning.copy(desiredRev = 0),
            provisioning.copy(reported = pending.copy(agentId = "other")),
            provisioning.copy(reported = pending.copy(pendingDesiredSigId = null)),
            provisioning.copy(reported = pending.copy(appliedDesiredRev = 1)),
            provisioning.copy(reported = pending.copy(pendingDesiredRev = current.desiredRev + 1)),
        ).forEach { assertNull(snapshot.pendingIdentity(it)) }
        assertNull(snapshot.copy(signerNpub = cosNpub).pendingIdentity(provisioning))
        assertNull(snapshot.copy(devices = snapshot.devices.map { it.copy(revokedAt = "now") }).pendingIdentity(provisioning))
        server.selectedWorkspace = workspaceId
        server.admissionStatus = 503
        assertTrue(owner.refresh()!!.agents.single().membershipStatus!!.contains("retrying"))
        val restarted = controllerFor(server, ownerSec, ownerNpub, cache)
        restarted.loadCached()
        assertEquals(1, server.admissions.size)
        server.admissionStatus = 200
        assertTrue(restarted.refresh()!!.agents.single().membershipStatus!!.contains("Added"))
        assertEquals(server.admissions.first(), server.admissions.last())
        assertEquals(1, server.keyChecks)
        server.admissionStatus = 404
        assertTrue(owner.refresh()!!.agents.single().membershipStatus!!.contains("unavailable"))
        server.admissionStatus = 409
        assertTrue(owner.refresh()!!.agents.single().membershipStatus!!.contains("blocked"))
        server.admissionStatus = 403
        assertTrue(owner.refresh()!!.agents.single().membershipStatus!!.contains("denied"))
        assertEquals(1, server.keyChecks)

        // 5. Device A reports provisioned agent_npub and connected status
        server.publishReportedFromDevice(
            deviceSec = deviceASec,
            deviceNpub = deviceANpub,
            agentId = created.agentId,
            agentNpub = agentNpub,
            reported = AgentReportedState(
                agentId = created.agentId,
                agentNpub = agentNpub,
                appliedDesiredRev = current.desiredRev,
                connectionState = "connected",
                activeModelId = "gemini-4-neon-high",
                enrolledWorkspaces = listOf(workspaceId),
                updatedAt = "2026-12-31T04:01:00Z",
            ),
        )
        val refreshed = owner.refresh()!!
        assertEquals(agentNpub, refreshed.agents.single().resolvedAgentNpub)
        assertEquals("connected", refreshed.agents.single().reported?.connectionState)

        // 6. Zero plaintext guarantee: nothing sent over HTTP or stored on server contains secret markers
        val allWireText = server.recordedRequestBodies.joinToString("\n")
        assertFalse("Secret instructions leaked to NStack wire!", allWireText.contains(secretMarker))
        assertFalse("Agent name leaked to NStack wire!", allWireText.contains("Grug"))
        // Only the separately authenticated membership request may name its target.
        assertEquals(server.admissions.map { it.toString() }, server.recordedRequestBodies.filter { workspaceId in it })
        assertFalse("Folder path leaked to NStack wire!", allWireText.contains("/srv/example/code"))

        // 7. Local encrypted cache cold-loads instantaneously without network
        val coldOwner = controllerFor(server, ownerSec, ownerNpub, cache)
        val cachedView = coldOwner.loadCached()
        assertNotNull(cachedView)
        assertEquals("Grug", cachedView!!.agents.single().desired.name)
        assertTrue(coldOwner.state.value is AgentControlUiState.Ready)
    }

    @Test
    fun strengthenedAPendingApprovalRepeatedRotationAndTamperResistance() = runBlocking {
        val server = FakeAgentControlServer(ownerNpub)
        val owner = controllerFor(server, ownerSec, ownerNpub)
        owner.ensureInitialized()
        owner.pairDevice(deviceANpub, "Mac Mini", "macos")
        owner.pairDevice(deviceBNpub, "Old Laptop", "macos")

        // Add CoS delegate + Reader delegate via PUT /policy
        owner.upsertDelegate(
            DelegateEntry(
                npub = cosNpub,
                scopes = listOf(DelegateScope.READ, DelegateScope.CONFIGURE, DelegateScope.CREATE_AGENT),
                allowedDevices = listOf("*"),
                allowHostEscalation = false,
                expiresAt = null,
            ),
        )
        owner.upsertDelegate(
            DelegateEntry(
                npub = readerNpub,
                scopes = listOf(DelegateScope.READ),
                allowedDevices = listOf(deviceANpub),
                allowHostEscalation = false,
                expiresAt = null,
            ),
        )

        // Create an active owner agent on device A + a delegate-proposed pending agent on device A
        val activeId = "11111111-2222-4333-8444-555555555555"
        owner.createAgent(
            deviceANpub,
            AgentDesiredState(agentId = activeId, name = "ActiveAgent", instructions = "Steady"),
        )

        val cos = controllerFor(server, cosSec, cosNpub)
        cos.refresh()
        val pendingId = "bbbbbbbb-cccc-4ddd-8eee-ffffffffffff"
        cos.createAgent(
            deviceANpub,
            AgentDesiredState(
                agentId = pendingId,
                name = "CosProposedAgent",
                instructions = "Proposed by Chief of Staff",
                hostFolders = listOf(HostFolder("/srv/example/work", "read_write")),
                internetMode = "always",
            ),
            state = AgentControlState.PENDING_OWNER_APPROVAL,
        )

        server.padProposal(pendingId, ownerSec, cosSec)
        val beforeRot = owner.refresh()!!
        val pendingBefore = beforeRot.agents.first { it.agentId == pendingId }
        assertTrue(pendingBefore.isPendingApproval)
        suspend fun assertBlocked(controller: AgentControlController, proposal: DecryptedAgent) {
            val before = signatures to server.requests
            assertFalse(proposal.canReject)
            assertTrue(runCatching { controller.rejectPendingAgent(proposal.agentId, proposal.desiredSigId) }.isFailure)
            assertTrue(runCatching { controller.removeAgent(proposal.agentId) }.isFailure)
            assertTrue(runCatching { controller.updateDesired(proposal.agentId, proposal.desired, AgentControlState.REMOVED) }.isFailure)
            assertTrue(runCatching { controller.approvePendingAgent(proposal.agentId, "") }.isFailure)
            assertEquals(before, signatures to server.requests)
            assertEquals(proposal.desiredSigId, controller.refresh()!!.agents.single { it.agentId == proposal.agentId && it.isPendingApproval }.desiredSigId)
        }
        assertBlocked(owner, pendingBefore)
        val originalProposalId = pendingBefore.desiredSigId
        assertEquals(cosNpub, pendingBefore.desiredSignerNpub)

        // Ordinary write cannot clear pending_owner_approval
        try {
            owner.updateDesired(pendingId, pendingBefore.desired.copy(name = "Sneaky"), state = AgentControlState.ACTIVE)
            fail("Ordinary updateDesired must refuse clearing pending_owner_approval")
        } catch (_: IllegalStateException) {
            // expected
        }

        // Rotation #1 (epoch 1 -> 2): revoke device B
        val afterRot1 = owner.revokeDevice(deviceBNpub)
        assertEquals(2L, afterRot1.currentEpoch)
        val pendingAfterRot1 = afterRot1.agents.first { it.agentId == pendingId }
        assertTrue("Pending state must survive rotation #1", pendingAfterRot1.isPendingApproval)
        assertEquals(cosNpub, pendingAfterRot1.desiredSignerNpub)
        assertEquals(originalProposalId, pendingAfterRot1.originSigId)
        assertEquals(ownerNpub, pendingAfterRot1.resealedByNpub)
        assertEquals(2L, pendingAfterRot1.desiredRev)
        val fresh = controllerFor(server, ownerSec, ownerNpub)
        fresh.refresh()
        assertBlocked(fresh, pendingAfterRot1)
        try {
            fresh.rejectPendingAgent(pendingId, pendingAfterRot1.desiredSigId)
            fail("Cannot reject without prior configuration")
        } catch (_: IllegalArgumentException) {}
        assertTrue(fresh.refresh()!!.agents.first { it.agentId == pendingId }.isPendingApproval)
        // Active continuity preserved on active agent too
        val activeAfterRot1 = afterRot1.agents.first { it.agentId == activeId }
        assertEquals(AgentControlState.ACTIVE, activeAfterRot1.controlState)
        assertEquals(ownerNpub, activeAfterRot1.desiredSignerNpub)

        // Rotation #2 (epoch 2 -> 3): revoke reader delegate (repeated rotation!)
        val afterRot2 = owner.revokeDelegate(readerNpub)
        assertEquals(3L, afterRot2.currentEpoch)
        val pendingAfterRot2 = afterRot2.agents.first { it.agentId == pendingId }
        assertTrue("Pending state must survive repeated rotation #2", pendingAfterRot2.isPendingApproval)
        assertEquals(cosNpub, pendingAfterRot2.desiredSignerNpub)
        assertEquals("origin_id must remain original unrotated event ID", originalProposalId, pendingAfterRot2.originSigId)
        assertEquals(3L, pendingAfterRot2.desiredRev)
        // Revoked reader delegate cannot refresh or access epoch 3
        val revokedReader = controllerFor(server, readerSec, readerNpub)
        revokedReader.refresh()
        assertTrue(revokedReader.state.value is AgentControlUiState.AccessRevoked)

        // Server stripping attack: if server flips pending -> active after rotation, client fails closed!
        server.tamperAgentState(pendingId, AgentControlState.ACTIVE)
        owner.refresh()
        val afterTamperState = owner.state.value as AgentControlUiState.Ready
        assertNotNull("Expected verification failure on server state stripping!", afterTamperState.lastError)
        assertTrue(afterTamperState.lastError!!.contains("verification failed", ignoreCase = true))
        server.tamperAgentState(pendingId, AgentControlState.PENDING_OWNER_APPROVAL)
        owner.refresh()

        // Stale approval proposal_id fails closed
        try {
            owner.approvePendingAgent(pendingId, expectedProposalId = "0".repeat(64))
            fail("Stale proposal_id must be rejected")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("Pending proposal changed"))
        }

        // Legitimate one-tap owner approval with exact current pending desired_sig.id succeeds!
        val currentPendingId = (owner.state.value as AgentControlUiState.Ready).view.agents
            .first { it.agentId == pendingId }.desiredSigId
        val bytes = server.desiredBytes(pendingId, ownerSec)
        assertTrue(bytes.decodeToString().endsWith("  "))
        val afterApprove = owner.approvePendingAgent(pendingId, expectedProposalId = currentPendingId)
        val approved = afterApprove.agents.first { it.agentId == pendingId }
        assertEquals(AgentControlState.ACTIVE, approved.controlState)
        assertEquals(ownerNpub, approved.desiredSignerNpub)
        assertNull("Reseal provenance clears after explicit owner approval", approved.resealedByNpub)
        assertEquals(4L, approved.desiredRev)
        assertTrue(bytes.contentEquals(server.desiredBytes(pendingId, ownerSec)))
        cos.refresh()
        cos.updateDesired(pendingId, approved.desired.copy(name = "Changed"), AgentControlState.PENDING_OWNER_APPROVAL)
        val edit = owner.refresh()!!.agents.single { it.agentId == pendingId }
        assertNotNull(edit.lastApprovedDesired)
        assertBlocked(owner, edit)
    }

    @Test
    fun delegateNarrowingAutomaticallyRotatesAndAntiRollbackFailsClosed() = runBlocking {
        val server = FakeAgentControlServer(ownerNpub)
        val cache = MemoryAgentControlCache()
        val owner = controllerFor(server, ownerSec, ownerNpub, cache)
        owner.ensureInitialized()
        owner.pairDevice(deviceANpub, "Mac A", "macos")
        owner.pairDevice(deviceBNpub, "Mac B", "macos")

        // Add delegate with wildcard "*" -> stays on epoch 1 via PUT /policy
        val added = owner.upsertDelegate(
            DelegateEntry(cosNpub, listOf(DelegateScope.READ, DelegateScope.CONFIGURE), listOf("*")),
        )
        assertEquals(1L, added.currentEpoch)
        assertEquals(2L, added.policyRev)

        // Narrow delegate allowed_devices from ["*"] to [deviceANpub] -> auto-routes to POST /rotate (epoch 2)!
        val narrowed = owner.upsertDelegate(
            DelegateEntry(cosNpub, listOf(DelegateScope.READ, DelegateScope.CONFIGURE), listOf(deviceANpub)),
        )
        assertEquals(2L, narrowed.currentEpoch)
        assertEquals(3L, narrowed.policyRev)
        assertEquals(listOf(deviceANpub), narrowed.delegates.single().allowedDevices)

        // Anti-rollback floor check: if server rolls back current_epoch to 1, client rejects fail-closed!
        server.simulateRollbackEpoch(1L)
        val freshController = controllerFor(server, ownerSec, ownerNpub, cache)
        freshController.loadCached()
        freshController.refresh()
        val st = freshController.state.value as AgentControlUiState.Ready
        assertNotNull(st.lastError)
        assertTrue("Expected rollback error, got ${st.lastError}", st.lastError!!.contains("rollback", ignoreCase = true))
    }

    @Test
    fun liveSseWakeCursorExpiredAndAccessRevoked() = runBlocking {
        val server = FakeAgentControlServer(ownerNpub)
        val owner = controllerFor(server, ownerSec, ownerNpub)
        owner.ensureInitialized()
        owner.pairDevice(deviceANpub, "Mac Mini", "macos")

        val streamJob = launch { owner.watchStream() }
        kotlinx.coroutines.withTimeout(2000) { while (server.opens < 1) delay(10) }
        server.pushSseFrame("event: session_expired\ndata: {}\n\n")
        kotlinx.coroutines.withTimeout(800) { while (server.opens < 2) delay(10) }
        kotlinx.coroutines.withTimeout(3000) { while (server.opens < 3) delay(10) }
        server.eof()
        delay(150)
        assertEquals(3, server.opens)
        assertFalse((owner.state.value as AgentControlUiState.Ready).streamConnected)
        kotlinx.coroutines.withTimeout(4000) { while (server.opens < 4) delay(10) }
        // Push an SSE wake after an agent is created on the server
        val agentId = "cccccccc-dddd-4eee-8fff-111111111111"
        owner.createAgent(deviceANpub, AgentDesiredState(agentId = agentId, name = "StreamAgent"))
        server.pushSseFrame("event: event\nid: 5\ndata: {\"cursor\":5,\"event_type\":\"agent_desired\"}\n\n")
        delay(100)
        assertTrue((owner.state.value as AgentControlUiState.Ready).view.agents.any { it.agentId == agentId })

        // Access revoked terminates stream cleanly
        server.pushSseFrame("event: error\ndata: {\"code\":\"access_revoked\"}\n\n")
        delay(100)
        assertTrue(owner.state.value is AgentControlUiState.AccessRevoked)
        streamJob.cancelAndJoin()
    }

    /**
     * Strict in-process NStack `/api/v5/agent-control` test double enforcing NIP-98 direct auth,
     * Strengthened A kind 33362 tags, revision/epoch CAS, rotation provenance, and SSE wakes.
     */
    @Test
    fun strictProposal() {
        val id = "bbbbbbbb-cccc-4ddd-8eee-ffffffffffff"
        val json = """{"agent_id":"$id","name":"Review","workspaces":[{"origin":"https://example.org","workspace_id":"$id","allowed_apps":[]}]}"""
        val desired = verifiedProposal(json.toByteArray(), id)
        assertTrue(AgentControlValidation.validateDesired(desired).workspaces.single().allowedApps.isEmpty())
        assertTrue(runCatching { verifiedProposal(json.toByteArray(), id.uppercase()) }.isFailure)
        assertTrue(runCatching { verifiedProposal(json.replace("[]", "[],\"extra\":true").toByteArray(), id) }.isFailure)
    }

    @Test
    fun loopbackStream() = runBlocking {
        val http = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val transport = studio.otherstuff.ambulando.core.transport.OkHttpEventStreamTransport()
        http.createContext("/") { exchange ->
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { out ->
                val frames = "event: ready\ndata: {\"cursor\":4}\n\nid: 5\nevent: event\ndata: {\"cursor\":5,\"event_type\":\"agent_desired\"}\n\n" +
                    if (exchange.requestURI.query.contains("cursor=4")) "event: session_expired\ndata: {\"cursor\":5}\n\n"
                    else "event: error\ndata: {\"code\":\"access_revoked\"}\n\n"
                frames.chunked(3).forEach { out.write(it.toByteArray()); out.flush() }
            }
        }
        http.start()
        try {
            val tower = TowerClient(TowerOrigin(origin), FakeAgentControlServer(ownerNpub), signerFor(ownerSec))
            val client = AgentControlClient(tower, object : EventStreamTransport { override suspend fun open(req: HttpRequest) =
                transport.open(HttpRequest("GET", "http://127.0.0.1:${http.address.port}/?" + req.url.substringAfter('?')))
            })
            for (cursor in 4L..5L) {
                val signals = mutableListOf<AgentControlStreamSignal>()
                kotlinx.coroutines.withTimeout(5000) { client.streamOnce(cursor) { signals.add(it) } }
                assertEquals(listOf(AgentControlStreamSignal.Ready(4), AgentControlStreamSignal.Wake(5, "agent_desired"),
                    if (cursor == 4L) AgentControlStreamSignal.SessionExpired(5) else AgentControlStreamSignal.TerminalError("access_revoked")), signals)
            }
        } finally {
            http.stop(0)
            transport.client.connectionPool.evictAll()
            transport.client.dispatcher.executorService.shutdown()
        }
    }

    private class FakeAgentControlServer(private val expectedOwnerNpub: String) : HttpTransport, EventStreamTransport {
        val recordedRequestBodies = mutableListOf<String>()

        private var initialized = false
        private var currentEpoch = 1L
        private var policyRev = 1L
        private var policy: DelegationPolicy? = null
        private var policySig: NostrEvent? = null
        private var cursor = 0L
        private val keys = HashMap<String, KeyWrapRecord>()
        private val devices = LinkedHashMap<String, StoredDevice>()
        private val agents = LinkedHashMap<String, StoredAgent>()
        var opens = 0
        fun eof() { sseChannel?.close() }
        private var sseChannel: Channel<ByteArray>? = null

        private data class KeyWrapRecord(val epoch: Long, val wrapperNpub: String, val wrappedKey: String)
        private data class StoredDevice(
            val deviceNpub: String,
            var metaEnc: SyncEnvelope?,
            var metaSig: NostrEvent?,
            var metaRev: Long,
            var revokedAt: String? = null,
        )
        private data class StoredAgent(
            val agentId: String,
            val deviceNpub: String,
            var agentNpub: String?,
            var state: AgentControlState,
            var desiredEnc: SyncEnvelope,
            var desiredSig: NostrEvent,
            var desiredSignerNpub: String,
            var desiredResealedByNpub: String? = null,
            var desiredOriginSig: NostrEvent? = null,
            var desiredRev: Long,
            var reportedEnc: SyncEnvelope? = null,
            var reportedSig: NostrEvent? = null,
            var reportedRev: Long = 0L,
        )

        private fun ownerKey(ownerSecret: ByteArray): ByteArray {
            val wrap = keys.getValue(expectedOwnerNpub)
            return AgentControlCrypto.parseWrappedKeyPlaintext(
                Nip44Self.decrypt(ownerSecret, wrap.wrappedKey, Hex.decode(NostrKeys.publicKeyHex(wrap.wrapperNpub)!!)!!),
                expectedOwnerNpub, currentEpoch,
            )
        }

        fun padProposal(agentId: String, ownerSecret: ByteArray, delegateSecret: ByteArray) {
            val row = agents.getValue(agentId)
            val aad = AgentControlAad(expectedOwnerNpub, currentEpoch, AgentControlSlot.DESIRED, agentId, row.desiredRev)
            val padded = desiredBytes(agentId, ownerSecret) + "  ".toByteArray()
            row.desiredEnc = AgentControlCrypto.seal(ownerKey(ownerSecret), aad, padded)
            row.desiredSig = NostrKeys.sign(AgentControlCrypto.slotEventTemplate(aad, row.desiredEnc, row.deviceNpub), delegateSecret)
        }

        fun desiredBytes(agentId: String, ownerSecret: ByteArray): ByteArray {
            val row = agents.getValue(agentId)
            return AgentControlCrypto.open(ownerKey(ownerSecret), AgentControlAad(expectedOwnerNpub, currentEpoch,
                AgentControlSlot.DESIRED, agentId, row.desiredRev), row.desiredEnc)
        }

        fun tamperAgentState(agentId: String, forcedState: AgentControlState) {
            agents.getValue(agentId).state = forcedState
        }

        fun simulateRollbackEpoch(epoch: Long) {
            currentEpoch = epoch
        }

        fun pushSseFrame(frame: String) {
            sseChannel?.trySend(frame.toByteArray(Charsets.UTF_8))
        }

        fun publishReportedFromDevice(
            deviceSec: ByteArray,
            deviceNpub: String,
            agentId: String,
            agentNpub: String,
            reported: AgentReportedState,
        ) {
            val row = agents.getValue(agentId)
            val wrap = keys.getValue(deviceNpub)
            val key = AgentControlCrypto.parseWrappedKeyPlaintext(
                Nip44Self.decrypt(deviceSec, wrap.wrappedKey, Hex.decode(NostrKeys.publicKeyHex(wrap.wrapperNpub)!!)!!),
                expectedOwnerNpub,
                currentEpoch,
            )
            val nextRev = row.reportedRev + 1L
            val aad = AgentControlAad(expectedOwnerNpub, currentEpoch, AgentControlSlot.REPORTED, agentId, nextRev)
            val plain = AgentControlPayloadJson.encodeToString(AgentReportedState.serializer(), reported).toByteArray(Charsets.UTF_8)
            val enc = AgentControlCrypto.seal(key, aad, plain)
            val sig = NostrKeys.sign(AgentControlCrypto.slotEventTemplate(aad, enc, deviceNpub = deviceNpub), deviceSec)
            row.agentNpub = agentNpub
            row.reportedEnc = enc
            row.reportedSig = sig
            row.reportedRev = nextRev
            cursor++
        }

        private fun authenticateCaller(request: HttpRequest): String {
            val auth = request.header("Authorization") ?: error("missing Authorization")
            require(auth.startsWith("Nostr "))
            val decoded = java.util.Base64.getDecoder().decode(auth.removePrefix("Nostr ")).decodeToString()
            val event = Json { ignoreUnknownKeys = true }.decodeFromString(NostrEvent.serializer(), decoded)
            require(event.kind == 27235 && SignatureVerifier.verify(event)) { "invalid NIP-98" }
            val uTag = event.tags.first { it[0] == "u" }[1]
            val mTag = event.tags.first { it[0] == "method" }[1]
            require(uTag == request.url && mTag == request.method.uppercase()) { "NIP-98 url/method mismatch" }
            if (request.body != null) {
                val pTag = event.tags.first { it[0] == "payload" }[1]
                require(pTag == Sha256Hex.of(request.body)) { "NIP-98 payload sha256 mismatch" }
            }
            return NostrKeys.npub(event.pubkey)!!
        }

        private fun jsonResp(status: Int, body: JsonObject): HttpResponse =
            HttpResponse(status, body.toString().toByteArray(Charsets.UTF_8), mapOf("Cache-Control" to "private, no-store"))

        private fun err(status: Int, code: String, msg: String = code): HttpResponse =
            jsonResp(status, JsonObject(mapOf("error" to JsonPrimitive(code), "code" to JsonPrimitive(code), "message" to JsonPrimitive(msg))))

        var selectedWorkspace: String? = null
        var admissionStatus = 403
        var keyChecks = 0
        val admissions = mutableListOf<JsonObject>()
        var requests = 0
        override suspend fun send(request: HttpRequest): HttpResponse {
            requests++
            val caller = authenticateCaller(request)
            val rawBody = request.body?.decodeToString().orEmpty()
            if (rawBody.isNotEmpty()) recordedRequestBodies += rawBody
            val uri = java.net.URI(request.url)
            val path = uri.path
            val body = if (rawBody.isNotEmpty()) Json.parseToJsonElement(rawBody).jsonObject else JsonObject(emptyMap())

            if (path.endsWith("/workspace-memberships")) {
                assertEquals(expectedOwnerNpub, caller)
                assertEquals("POST", request.method)
                val a = agents.values.single()
                assertEquals("/api/v5/agent-control/agents/${a.agentId}/workspace-memberships", path)
                assertEquals(mapOf("workspace_id" to selectedWorkspace, "agent_npub" to a.agentNpub,
                    "desired_sig_id" to a.desiredSig.id, "reported_sig_id" to a.reportedSig!!.id),
                    body.mapValues { it.value.jsonPrimitive.content })
                admissions += body
                return jsonResp(admissionStatus, JsonObject(mapOf("ok" to JsonPrimitive(admissionStatus == 200))))
            }
            if (path.endsWith("/$selectedWorkspace/sync-encryption")) {
                keyChecks++
                return jsonResp(200, JsonObject(mapOf("enabled" to JsonPrimitive(false))))
            }
            if (path == "/api/v5/agent-control/init" && request.method == "POST") {
                if (caller != expectedOwnerNpub) return err(403, "forbidden")
                if (initialized) return err(409, "already_initialized")
                val pol = DelegationPolicy.parse(body.getValue("delegation_policy").jsonObject, expectedOwnerNpub)
                require(pol.policyRev == 1L && pol.delegates.isEmpty())
                val sig = AgentControlCrypto.parseNostrEvent(body.getValue("delegation_policy_sig").jsonObject)
                AgentControlCrypto.verifyPolicySignature(sig, pol)
                val wrap = AgentControlCrypto.assertNip44V2Payload(body.getValue("wrapped_key").jsonPrimitive.content)
                initialized = true
                currentEpoch = 1L
                policyRev = 1L
                policy = pol
                policySig = sig
                keys[expectedOwnerNpub] = KeyWrapRecord(1L, expectedOwnerNpub, wrap)
                return jsonResp(201, JsonObject(mapOf("owner_npub" to JsonPrimitive(expectedOwnerNpub), "current_epoch" to JsonPrimitive(1), "policy_rev" to JsonPrimitive(1), "cursor" to JsonPrimitive(cursor))))
            }

            if (!initialized) {
                return if (caller == expectedOwnerNpub) err(404, "account_not_initialized") else err(403, "forbidden")
            }

            val role = when {
                caller == expectedOwnerNpub -> "owner"
                devices[caller] != null -> if (devices[caller]!!.revokedAt != null) return err(403, "device_revoked") else "device"
                policy!!.delegates.any { it.npub == caller } -> "delegate"
                else -> return err(403, "forbidden")
            }

            if (path == "/api/v5/agent-control" && request.method == "GET") {
                val myWrap = keys[caller]?.takeIf { it.epoch == currentEpoch }
                val wrapJson = myWrap?.let {
                    JsonObject(
                        mapOf(
                            "epoch" to JsonPrimitive(it.epoch),
                            "wrapper_npub" to JsonPrimitive(it.wrapperNpub),
                            "wrapped_key" to JsonPrimitive(it.wrappedKey),
                        ),
                    )
                } ?: JsonNull
                val visibleDevices = devices.values.filter {
                    when (role) {
                        "owner" -> true
                        "device" -> it.deviceNpub == caller
                        else -> it.revokedAt == null && policy!!.delegates.first { d -> d.npub == caller }.allowsDevice(it.deviceNpub)
                    }
                }
                val visibleDeviceIds = visibleDevices.map { it.deviceNpub }.toSet()
                val visibleAgents = agents.values.filter { it.deviceNpub in visibleDeviceIds }
                return jsonResp(
                    200,
                    JsonObject(
                        mapOf(
                            "owner_npub" to JsonPrimitive(expectedOwnerNpub),
                            "current_epoch" to JsonPrimitive(currentEpoch),
                            "policy_rev" to JsonPrimitive(policyRev),
                            "delegation_policy" to policy!!.toJsonObject(),
                            "delegation_policy_sig" to policySig!!.toJsonObject(),
                            "my_key_wrap" to wrapJson,
                            "devices" to JsonArray(visibleDevices.map { d ->
                                JsonObject(
                                    mapOf(
                                        "device_npub" to JsonPrimitive(d.deviceNpub),
                                        "meta_enc" to (d.metaEnc?.let { AgentControlCrypto.envelopeToJsonObject(it) } ?: JsonNull),
                                        "meta_sig" to (d.metaSig?.toJsonObject() ?: JsonNull),
                                        "meta_rev" to JsonPrimitive(d.metaRev),
                                        "revoked_at" to (d.revokedAt?.let { JsonPrimitive(it) } ?: JsonNull),
                                    ),
                                )
                            }),
                            "agents" to JsonArray(visibleAgents.map { a ->
                                JsonObject(
                                    mapOf(
                                        "agent_id" to JsonPrimitive(a.agentId),
                                        "device_npub" to JsonPrimitive(a.deviceNpub),
                                        "agent_npub" to (a.agentNpub?.let { JsonPrimitive(it) } ?: JsonNull),
                                        "state" to JsonPrimitive(a.state.wire),
                                        "desired_enc" to AgentControlCrypto.envelopeToJsonObject(a.desiredEnc),
                                        "desired_sig" to a.desiredSig.toJsonObject(),
                                        "desired_signer_npub" to JsonPrimitive(a.desiredSignerNpub),
                                        "desired_resealed_by_npub" to (a.desiredResealedByNpub?.let { JsonPrimitive(it) } ?: JsonNull),
                                        "desired_origin_sig" to (a.desiredOriginSig?.toJsonObject() ?: JsonNull),
                                        "desired_rev" to JsonPrimitive(a.desiredRev),
                                        "reported_enc" to (a.reportedEnc?.let { AgentControlCrypto.envelopeToJsonObject(it) } ?: JsonNull),
                                        "reported_sig" to (a.reportedSig?.toJsonObject() ?: JsonNull),
                                        "reported_rev" to JsonPrimitive(a.reportedRev),
                                    ),
                                )
                            }),
                            "cursor" to JsonPrimitive(cursor),
                        ),
                    ),
                )
            }

            if (path.startsWith("/api/v5/agent-control/devices/") && request.method == "PUT") {
                val devNpub = path.removePrefix("/api/v5/agent-control/devices/")
                val expRev = body.getValue("expected_rev").jsonPrimitive.long
                val enc = AgentControlCrypto.parseEnvelope(body.getValue("meta_enc").jsonObject)
                val sig = AgentControlCrypto.parseNostrEvent(body.getValue("meta_sig").jsonObject)
                val existing = devices[devNpub]
                if (existing != null && existing.revokedAt != null) return err(403, "device_revoked")
                val nextRev = if (existing == null) 1L else existing.metaRev + 1L
                if (existing == null && expRev != 0L) return err(409, "revision_conflict")
                if (existing != null && expRev != existing.metaRev) return err(409, "revision_conflict")
                AgentControlCrypto.verifySlotSignature(sig, caller, AgentControlAad(expectedOwnerNpub, currentEpoch, AgentControlSlot.DEVICE, devNpub, nextRev), enc)
                devices[devNpub] = StoredDevice(devNpub, enc, sig, nextRev)
                body["wrapped_key"]?.jsonPrimitive?.contentOrNull?.let { wrap ->
                    keys[devNpub] = KeyWrapRecord(currentEpoch, expectedOwnerNpub, AgentControlCrypto.assertNip44V2Payload(wrap))
                }
                cursor++
                return jsonResp(if (existing == null) 201 else 200, JsonObject(mapOf("cursor" to JsonPrimitive(cursor))))
            }

            if (path == "/api/v5/agent-control/policy" && request.method == "PUT") {
                if (role != "owner") return err(403, "forbidden")
                val expRev = body.getValue("expected_policy_rev").jsonPrimitive.long
                if (expRev != policyRev) return err(409, "revision_conflict")
                val nextPol = DelegationPolicy.parse(body.getValue("delegation_policy").jsonObject, expectedOwnerNpub)
                if (AgentControlCrypto.policyChangeRequiresRotation(policy!!, nextPol)) return err(409, "rotation_required")
                val sig = AgentControlCrypto.parseNostrEvent(body.getValue("delegation_policy_sig").jsonObject)
                AgentControlCrypto.verifyPolicySignature(sig, nextPol)
                policy = nextPol
                policySig = sig
                policyRev = nextPol.policyRev
                body["key_wraps"]?.jsonArray?.forEach { el ->
                    val w = el.jsonObject
                    keys[w.getValue("recipient_npub").jsonPrimitive.content] = KeyWrapRecord(
                        currentEpoch,
                        expectedOwnerNpub,
                        AgentControlCrypto.assertNip44V2Payload(w.getValue("wrapped_key").jsonPrimitive.content),
                    )
                }
                cursor++
                return jsonResp(200, JsonObject(mapOf("cursor" to JsonPrimitive(cursor))))
            }

            if (path == "/api/v5/agent-control/rotate" && request.method == "POST") {
                if (role != "owner") return err(403, "forbidden")
                val expEpoch = body.getValue("expected_epoch").jsonPrimitive.long
                if (expEpoch != currentEpoch) return err(409, "epoch_mismatch")
                val nextEpoch = currentEpoch + 1L
                val revokeDevs = body["revoke_devices"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty().toSet()
                val nextPol = body["delegation_policy"]?.jsonObject?.let {
                    val p = DelegationPolicy.parse(it, expectedOwnerNpub)
                    val s = AgentControlCrypto.parseNostrEvent(body.getValue("delegation_policy_sig").jsonObject)
                    AgentControlCrypto.verifyPolicySignature(s, p)
                    policySig = s
                    policyRev = p.policyRev
                    p
                } ?: policy!!

                val survivingDevs = devices.values.filter { it.revokedAt == null && it.deviceNpub !in revokeDevs }.map { it.deviceNpub }.toSet()
                val expectedRecipients = setOf(expectedOwnerNpub) + survivingDevs + nextPol.delegates.map { it.npub }
                val newWraps = body.getValue("key_wraps").jsonArray.associate {
                    val w = it.jsonObject
                    w.getValue("recipient_npub").jsonPrimitive.content to AgentControlCrypto.assertNip44V2Payload(w.getValue("wrapped_key").jsonPrimitive.content)
                }
                if (newWraps.keys != expectedRecipients) return err(422, "invalid_wrapped_key")

                val expectedAgents = agents.values.filter { it.state != AgentControlState.REMOVED && it.deviceNpub in survivingDevs }.associateBy { it.agentId }
                val submittedAgents = body.getValue("agents").jsonArray
                if (submittedAgents.size != expectedAgents.size) return err(422, "invalid_sync_envelope")

                for (el in submittedAgents) {
                    val obj = el.jsonObject
                    val id = obj.getValue("agent_id").jsonPrimitive.content
                    val row = expectedAgents[id] ?: return err(422, "invalid_sync_envelope")
                    val expRev = obj.getValue("expected_desired_rev").jsonPrimitive.long
                    if (expRev != row.desiredRev) return err(409, "revision_conflict")
                    val nextRev = row.desiredRev + 1L
                    val enc = AgentControlCrypto.parseEnvelope(obj.getValue("desired_enc").jsonObject)
                    val sig = AgentControlCrypto.parseNostrEvent(obj.getValue("desired_sig").jsonObject)
                    val originSig = row.desiredOriginSig ?: row.desiredSig
                    // Enforce Strengthened A exact reseal tags!
                    AgentControlCrypto.verifySlotSignature(
                        event = sig,
                        expectedSignerNpub = expectedOwnerNpub,
                        aad = AgentControlAad(expectedOwnerNpub, nextEpoch, AgentControlSlot.DESIRED, id, nextRev),
                        envelope = enc,
                        deviceNpub = row.deviceNpub,
                        desiredMode = DesiredProofMode.Reseal(
                            state = row.state,
                            originSignerNpub = row.desiredSignerNpub,
                            originEventId = originSig.id,
                        ),
                    )
                    row.desiredEnc = enc
                    row.desiredSig = sig
                    row.desiredResealedByNpub = expectedOwnerNpub
                    row.desiredOriginSig = originSig
                    row.desiredRev = nextRev
                    row.reportedEnc = null
                    row.reportedSig = null
                }

                revokeDevs.forEach { devices.getValue(it).revokedAt = "2026-12-31T04:05:00Z" }
                survivingDevs.forEach {
                    devices.getValue(it).metaEnc = null
                    devices.getValue(it).metaSig = null
                }
                keys.clear()
                newWraps.forEach { (r, w) -> keys[r] = KeyWrapRecord(nextEpoch, expectedOwnerNpub, w) }
                policy = nextPol
                currentEpoch = nextEpoch
                cursor++
                return jsonResp(200, JsonObject(mapOf("current_epoch" to JsonPrimitive(currentEpoch), "cursor" to JsonPrimitive(cursor))))
            }

            if (path == "/api/v5/agent-control/agents" && request.method == "POST") {
                val id = body.getValue("agent_id").jsonPrimitive.content
                val dev = body.getValue("device_npub").jsonPrimitive.content
                val state = body["state"]?.jsonPrimitive?.contentOrNull?.let { AgentControlState.fromWire(it) } ?: AgentControlState.ACTIVE
                val enc = AgentControlCrypto.parseEnvelope(body.getValue("desired_enc").jsonObject)
                val sig = AgentControlCrypto.parseNostrEvent(body.getValue("desired_sig").jsonObject)
                AgentControlCrypto.verifySlotSignature(
                    sig, caller,
                    AgentControlAad(expectedOwnerNpub, currentEpoch, AgentControlSlot.DESIRED, id, 1L),
                    enc, deviceNpub = dev, desiredMode = DesiredProofMode.Standard,
                )
                agents[id] = StoredAgent(id, dev, null, state, enc, sig, caller, desiredRev = 1L)
                cursor++
                return jsonResp(201, JsonObject(mapOf("cursor" to JsonPrimitive(cursor))))
            }

            if (path.startsWith("/api/v5/agent-control/agents/") && path.endsWith("/desired") && request.method == "PUT") {
                val id = path.removePrefix("/api/v5/agent-control/agents/").removeSuffix("/desired")
                val row = agents[id] ?: return err(404, "agent_not_found")
                val expRev = body.getValue("expected_desired_rev").jsonPrimitive.long
                if (expRev != row.desiredRev) return err(409, "revision_conflict")
                val nextRev = row.desiredRev + 1L
                val requestedState = body["state"]?.jsonPrimitive?.contentOrNull?.let { AgentControlState.fromWire(it) }
                val nextState = requestedState ?: row.state
                if (role == "delegate" && (nextState == AgentControlState.REMOVED || (row.state == AgentControlState.PENDING_OWNER_APPROVAL && nextState == AgentControlState.ACTIVE))) {
                    return err(403, "delegate_scope_denied")
                }
                val enc = AgentControlCrypto.parseEnvelope(body.getValue("desired_enc").jsonObject)
                val sig = AgentControlCrypto.parseNostrEvent(body.getValue("desired_sig").jsonObject)
                val expectedMode = when {
                    nextState == AgentControlState.REMOVED -> DesiredProofMode.Remove
                    row.state == AgentControlState.PENDING_OWNER_APPROVAL && nextState == AgentControlState.ACTIVE ->
                        DesiredProofMode.Approve(row.desiredSig.id)
                    else -> DesiredProofMode.Standard
                }
                AgentControlCrypto.verifySlotSignature(
                    sig, caller,
                    AgentControlAad(expectedOwnerNpub, currentEpoch, AgentControlSlot.DESIRED, id, nextRev),
                    enc, deviceNpub = row.deviceNpub, desiredMode = expectedMode,
                )
                row.desiredEnc = enc
                row.desiredSig = sig
                row.desiredSignerNpub = caller
                row.desiredResealedByNpub = null
                row.desiredOriginSig = null
                row.desiredRev = nextRev
                row.state = nextState
                cursor++
                return jsonResp(200, JsonObject(mapOf("cursor" to JsonPrimitive(cursor))))
            }

            return err(404, "not_found")
        }

        override suspend fun open(request: HttpRequest): Pair<HttpResponseHead, EventChunks> {
            authenticateCaller(request)
            val ch = Channel<ByteArray>(Channel.UNLIMITED)
            sseChannel = ch
            opens++
            if (opens == 2) {
                ch.close()
                return HttpResponseHead(410, emptyMap()) to object : EventChunks {
                    override suspend fun next(): ByteArray? = null
                    override fun cancel() {}
                }
            }
            ch.trySend("event: ready\ndata: {\"cursor\":$cursor}\n\n".toByteArray(Charsets.UTF_8))
            val chunks = object : EventChunks {
                override suspend fun next(): ByteArray? = ch.receiveCatching().getOrNull()
                override fun cancel() { ch.close() }
            }
            return HttpResponseHead(200, mapOf("Content-Type" to "text/event-stream")) to chunks
        }
    }
}
