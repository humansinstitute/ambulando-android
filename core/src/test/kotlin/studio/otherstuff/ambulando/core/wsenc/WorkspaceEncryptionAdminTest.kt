package studio.otherstuff.ambulando.core.wsenc

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import studio.otherstuff.ambulando.core.crypto.IdentityService
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.support.*
import studio.otherstuff.ambulando.core.transport.*

/**
 * Setup and custody against a synthetic NStack that keeps only wraps, public keys and structure (never a workspace key or invite secret):
 * creation, key publishing for an added member and agent, rotation after a removal with historical reads, and the secret-code invitation.
 */
class WorkspaceEncryptionAdminTest {
    private val origin = "https://nstack.example"
    private val marker = "PLAINTEXT-MARKER-9c1d"

    private class Persona(val npub: String, val identity: IdentityService) {
        val hex = NostrKeys.publicKeyHex(npub)!!
        val nip44: Nip44 = { peer, text, decrypt -> identity.nip44(hex, peer, text, decrypt) }
    }

    /** Stand-in for NStack's encryption routes; one instance per persona so the fake knows who is asking. */
    private class Nstack {
        var workspace: String? = null; var epoch = 0L; var rotationRequired = false
        val members = LinkedHashSet<String>(); val wraps = HashMap<String, MutableMap<Long, Pair<String, String>>>()   // npub -> epoch -> (wrapper, wrapped)
        val invites = HashMap<String, JsonObject>(); val redeemedBy = HashMap<String, String>()
        val requests = ArrayList<String>()
        fun transport(me: String) = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                requests += request.method + " " + request.url + " " + (request.body?.decodeToString() ?: "")
                val path = java.net.URI(request.url).path.removePrefix("/api/v4/flightdeck-pg")
                val b = request.body?.let { Json.parseToJsonElement(it.decodeToString()).jsonObject }
                fun ok(o: Any?) = HttpResponse(200, toJsonElement(o).toString().toByteArray())
                fun err(status: Int, code: String) = HttpResponse(status, toJsonElement(mapOf("code" to code)).toString().toByteArray())
                return when {
                    request.method == "POST" && path == "/workspaces/sync-encrypted" -> {
                        workspace = b!!["workspace_id"]!!.jsonPrimitive.content; epoch = 1; members += me
                        for (k in b["keys"]!!.jsonArray) wraps.getOrPut(k.jsonObject["npub"]!!.jsonPrimitive.content) { HashMap() }[1] = me to k.jsonObject["wrapped_key"]!!.jsonPrimitive.content
                        ok(mapOf("workspace_id" to workspace, "encryption" to mapOf("enabled" to true, "epoch" to 1, "rotation_required" to false)))
                    }
                    request.method == "GET" && path == "/workspaces/$workspace/sync-encryption" -> ok(mapOf("enabled" to true, "epoch" to epoch, "rotation_required" to rotationRequired,
                        "members_missing_key" to members.filter { m -> (1..epoch).any { wraps[m]?.containsKey(it) != true } },
                        "my_keys" to (wraps[me] ?: emptyMap()).map { (e, w) -> mapOf("epoch" to e, "wrapper_npub" to w.first, "wrapped_key" to w.second) }))
                    request.method == "GET" && path == "/workspaces/$workspace/members" -> ok(mapOf("members" to members.map { mapOf("actor" to mapOf("actor_id" to java.util.UUID.nameUUIDFromBytes(it.toByteArray()).toString(), "npub" to it, "kind" to "person")) }))
                    request.method == "POST" && path == "/workspaces/$workspace/sync-encryption/keys" -> {
                        val e = b!!["epoch"]!!.jsonPrimitive.long
                        for (k in b["keys"]!!.jsonArray) { val n = k.jsonObject["npub"]!!.jsonPrimitive.content; if (n in members || n == me) wraps.getOrPut(n) { HashMap() }[e] = me to k.jsonObject["wrapped_key"]!!.jsonPrimitive.content else return err(422, "not_member") }
                        ok(mapOf("epoch" to e))
                    }
                    request.method == "POST" && path == "/workspaces/$workspace/sync-encryption/rotate" -> {
                        if (b!!["expected_epoch"]!!.jsonPrimitive.long != epoch) return err(409, "rotation_conflict")
                        val npubs = b["keys"]!!.jsonArray.map { it.jsonObject["npub"]!!.jsonPrimitive.content }.toSet()
                        if (npubs != members) return err(422, "rotation_incomplete")
                        epoch = b["epoch"]!!.jsonPrimitive.long; rotationRequired = false
                        for (k in b["keys"]!!.jsonArray) wraps.getOrPut(k.jsonObject["npub"]!!.jsonPrimitive.content) { HashMap() }[epoch] = me to k.jsonObject["wrapped_key"]!!.jsonPrimitive.content
                        ok(mapOf("epoch" to epoch))
                    }
                    request.method == "POST" && path == "/workspaces/$workspace/sync-encryption/invites" -> { invites[b!!["invite_id"]!!.jsonPrimitive.content] = JsonObject(b + ("issuer" to JsonPrimitive(me))); ok(mapOf("ok" to true)) }
                    request.method == "POST" && path.matches(Regex("/workspaces/$workspace/sync-encryption/invites/[^/]+/redeem")) -> {
                        val id = path.substringBeforeLast('/').substringAfterLast('/'); val inv = invites[id] ?: return err(404, "invite_not_found")
                        val proof = b!!["proof"]!!.jsonObject
                        if (proof["pubkey"]!!.jsonPrimitive.content != inv["proof_pubkey"]!!.jsonPrimitive.content || !studio.otherstuff.ambulando.core.nostr.SignatureVerifier.verify(Json.decodeFromString<studio.otherstuff.ambulando.core.nostr.NostrEvent>(proof.toString())))
                            return err(404, "invite_not_found")
                        redeemedBy.putIfAbsent(id, me); if (redeemedBy[id] != me) return err(404, "invite_not_found")
                        members += me
                        ok(mapOf("wrapper_npub" to inv["issuer"], "wrap_pubkey" to inv["wrap_pubkey"], "wraps" to inv["wraps"]))
                    }
                    else -> err(404, "not_found")
                }
            }
        }
        fun everythingSent() = requests.joinToString("\n")
    }

    private lateinit var alice: Persona
    private lateinit var bob: Persona
    private lateinit var carol: Persona

    private suspend fun persona(nsec: String): Persona {
        val id = IdentityService(java.io.File(tempDir(), "vault.json"), studio.otherstuff.ambulando.core.support.MemorySecretStore()); id.importIdentity(nsec, TestKeys.PIN)
        return Persona(NostrKeys.npub(id.publicKeyHex())!!, id)
    }

    @Before fun setUp() = runBlocking {
        EncryptedWorkspaceGuard.reset(); EncryptedWorkspaceGuard.enforceDiscovery(true); WorkspaceEncryption.reset()
        alice = persona(TestKeys.NSEC); bob = persona(TestKeys.otherNsec()); carol = persona(TestKeys.syntheticNsec(0x13))
    }
    @After fun tearDown() { EncryptedWorkspaceGuard.reset(); WorkspaceEncryption.reset() }

    private fun client(n: Nstack, p: Persona) = TowerClient(TowerOrigin(origin), n.transport(p.npub), p.identity)
    private fun open(p: Persona, ws: String, epoch: Long, sealed: String): String {
        val env = SyncEnvelope.parse(Json.parseToJsonElement(sealed).jsonObject)
        val key = WorkspaceEncryption.session(origin, ws, p.npub).ring.keyFor(env.epoch)
        return String(WorkspaceCipher.open(key, EncryptionContext.task(ws, env.epoch, "11111111-2222-4333-8444-555555555555", "bbbbbbbb-cccc-4ddd-8eee-ffffffffffff"), env))
    }
    private fun seal(p: Persona, ws: String, text: String): String {
        val s = WorkspaceEncryption.session(origin, ws, p.npub)
        return SealedRecords.sealTask(s, "11111111-2222-4333-8444-555555555555", "bbbbbbbb-cccc-4ddd-8eee-ffffffffffff", text, null).canonicalJson()
    }

    @Test fun notificationProfileRecoveryReadsBeforeWritingAndBindsEachRequest(): Unit = runBlocking {
        val ws = java.util.UUID.randomUUID().toString()
        EncryptedWorkspaceGuard.markEncrypted(origin, ws)
        val agent = TestKeys.syntheticNpub(0x31)
        val nonces = mutableSetOf<String>()
        val methods = mutableListOf<String>()
        var saved = false
        val transport = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                val event = Json.parseToJsonElement(java.util.Base64.getDecoder().decode(request.header("Authorization")!!.removePrefix("Nostr ")).decodeToString()).jsonObject
                val nonce = event["tags"]!!.jsonArray.single { it.jsonArray.first() == JsonPrimitive("nonce") }.jsonArray[1].jsonPrimitive.content
                assertTrue(nonces.add(nonce))
                methods += request.method
                if (request.method == "PUT") {
                    assertEquals(jsonObjectOf("actor_npub" to agent, "scope" to "workspace", "profile" to "notification_only"),
                        Json.parseToJsonElement(request.body!!.decodeToString()))
                    saved = true
                } else assertTrue(request.url.endsWith("?actor_npub=$agent"))
                return HttpResponse(200, jsonObjectOf("actor_npub" to agent, "profile" to if (saved) JsonPrimitive("notification_only") else JsonNull).toString().toByteArray())
            }
        }
        repeat(2) {
            studio.otherstuff.ambulando.core.management.ensureNotificationProfile(TowerClient(TowerOrigin(origin), transport, alice.identity), ws, agent, alice.npub)
        }
        assertEquals(listOf("GET", "PUT", "GET", "GET"), methods)
    }

    @Test fun agentRecoveryTargetsOnlyTheReviewedAgentAndVerifiesDelivery(): Unit = runBlocking {
        val n = Nstack()
        val client = client(n, alice)
        val ws = WorkspaceEncryptionAdmin.create(client, alice.npub, alice.nip44).workspaceId
        val agent = TestKeys.syntheticNpub(0x31)
        n.members += bob.npub
        n.members += agent
        try { WorkspaceEncryptionAdmin.ensureAgentKey(client, ws, alice.npub, agent, null); fail() }
        catch (error: TowerError.Http) { assertEquals("agent_key_missing", error.code) }
        WorkspaceEncryptionAdmin.ensureAgentKey(client, ws, alice.npub, agent, alice.nip44)
        assertNull(n.wraps[bob.npub])
        val first = n.wraps.getValue(agent).getValue(1)
        WorkspaceEncryptionAdmin.ensureAgentKey(client, ws, alice.npub, agent, null)
        assertEquals(first, n.wraps.getValue(agent).getValue(1))
        n.rotationRequired = true
        try { WorkspaceEncryptionAdmin.ensureAgentKey(client, ws, alice.npub, agent, alice.nip44); fail() }
        catch (error: TowerError.Http) { assertEquals("key_state_unavailable", error.code) }
    }

    @Test fun createPublishRotateAndReadHistoryEndToEnd(): Unit = runBlocking {
        val n = Nstack()
        val created = WorkspaceEncryptionAdmin.create(client(n, alice), alice.npub, alice.nip44)
        val ws = created.workspaceId
        assertEquals(1L, created.epoch); assertTrue(EncryptedWorkspaceGuard.isEncrypted(origin, ws))
        val creation = n.requests.single()
        assertTrue(creation.contains("\"name\":\"Workspace\"") && creation.contains("\"initial_channel_name\":\"general\""))
        assertEquals(1, n.wraps.getValue(alice.npub).size)
        val old = seal(alice, ws, "epoch one $marker")
        // Bob and an agent are added as ordinary members and wait until a key holder publishes wraps.
        val agent = TestKeys.syntheticNpub(0x31)
        n.members += bob.npub; n.members += agent
        WorkspaceEncryption.refresh(client(n, bob), ws, bob.npub, bob.nip44).also { assertTrue(it!!.waiting) }
        val served = WorkspaceEncryptionAdmin.publishMissing(client(n, alice), ws, alice.npub, alice.nip44)
        assertEquals(setOf(bob.npub, agent), served.toSet())
        assertTrue(WorkspaceEncryptionAdmin.publishMissing(client(n, alice), ws, alice.npub, alice.nip44).isEmpty())   // idempotent
        val bobState = WorkspaceEncryption.refresh(client(n, bob), ws, bob.npub, bob.nip44)!!
        assertEquals(listOf(1L), bobState.installed); assertFalse(bobState.waiting)
        assertEquals("epoch one $marker", Json.parseToJsonElement(open(bob, ws, 1, old)).jsonObject["title"]!!.jsonPrimitive.content)
        // Bob is removed: the server demands a rotation, nobody can write until a holder publishes epoch 2 to exactly the remaining members.
        n.members.remove(bob.npub); n.rotationRequired = true
        val epoch2 = WorkspaceEncryptionAdmin.rotateToCurrentMembers(client(n, alice), ws, "npub1app", alice.npub, alice.nip44)
        assertEquals(2L, epoch2); assertFalse(n.rotationRequired)
        assertFalse("removed member gets no wrap for the new epoch", n.wraps.getValue(bob.npub).containsKey(2))
        assertTrue(n.wraps.getValue(agent).containsKey(2))
        // Alice seals at the new epoch and still reads history with the retained epoch-1 key.
        val fresh = seal(alice, ws, "epoch two $marker")
        assertEquals(2L, SyncEnvelope.parse(Json.parseToJsonElement(fresh).jsonObject).epoch)
        assertEquals("epoch one $marker", Json.parseToJsonElement(open(alice, ws, 1, old)).jsonObject["title"]!!.jsonPrimitive.content)
        // The removed member's client has no key for epoch 2 and waits (never plaintext).
        val bobOpen = WorkspaceEncryption.refresh(client(n, bob), ws, bob.npub, bob.nip44)
        assertTrue("no wrap for epoch 2: the removed member waits", bobOpen!!.waiting)
        assertTrue(runCatching { seal(bob, ws, "never $marker") }.exceptionOrNull() is WorkspaceEncryptionException.KeyMissing)
        assertEquals("epoch one $marker", Json.parseToJsonElement(open(bob, ws, 1, old)).jsonObject["title"]!!.jsonPrimitive.content)   // only what it already held
        // NStack never saw a workspace key: no 32-byte key material in any request, only wraps.
        assertFalse(n.everythingSent().contains(marker))
        val key1 = WorkspaceEncryption.session(origin, ws, alice.npub).ring.keyFor(1)
        assertFalse(n.everythingSent().contains(java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(key1)))
    }

    @Test fun secretInviteIsRedeemedOnceAndNeverRevealsTheSecretToNStack(): Unit = runBlocking {
        val n = Nstack()
        val ws = WorkspaceEncryptionAdmin.create(client(n, alice), alice.npub, alice.nip44).workspaceId
        val before = seal(alice, ws, "history $marker")
        val invite = WorkspaceEncryptionAdmin.createInvite(client(n, alice), ws, alice.npub, alice.nip44)
        val (inviteOrigin, inviteWs) = WorkspaceEncryptionAdmin.inspectInvite(invite.code)!!
        assertEquals(origin, inviteOrigin); assertEquals(ws, inviteWs)
        val secret = Json.parseToJsonElement(String(java.util.Base64.getUrlDecoder().decode(invite.code.removePrefix("nsinv1.")))).jsonObject["s"]!!.jsonPrimitive.content
        // Carol redeems on her own device: it installs every epoch and publishes her own wraps.
        val joined = WorkspaceEncryptionAdmin.redeemInvite(client(n, carol), invite.code, carol.npub, carol.nip44)
        assertEquals(ws, joined.workspaceId); assertEquals(1L, joined.epoch)
        assertEquals("history $marker", Json.parseToJsonElement(open(carol, ws, 1, before)).jsonObject["title"]!!.jsonPrimitive.content)
        assertTrue(n.wraps.getValue(carol.npub).containsKey(1))
        assertFalse("the invitation secret and code never reach NStack", n.everythingSent().contains(secret) || n.everythingSent().contains(invite.code))
        // The first redeemer owns the invitation; another npub is refused with the generic not-found.
        val second = runCatching { WorkspaceEncryptionAdmin.redeemInvite(client(n, bob), invite.code, bob.npub, bob.nip44) }.exceptionOrNull()
        assertTrue(second is TowerError.Http && second.status == 404)
        // A code for another NStack is refused before anything is sent.
        val other = Nstack(); val sent = other.requests.size
        val wrongOrigin = runCatching { WorkspaceEncryptionAdmin.redeemInvite(TowerClient(TowerOrigin("https://elsewhere.example"), other.transport(carol.npub), carol.identity), invite.code, carol.npub, carol.nip44) }.exceptionOrNull()
        assertTrue(wrongOrigin is WorkspaceEncryptionException.Invalid); assertEquals(sent, other.requests.size)
        assertNull(WorkspaceEncryptionAdmin.inspectInvite("nsinv1.garbage")); assertNull(WorkspaceEncryptionAdmin.inspectInvite("hello"))
    }

    @Test fun creationAndKeyRoutesRefuseNonNeutralOrPlaintextBodies() {
        val path = "/api/v4/flightdeck-pg/workspaces/sync-encrypted"
        val ok = """{"workspace_id":"6f1f7c2e-3b4a-4c5d-8e9f-0a1b2c3d4e5f","name":"Workspace","initial_scope_name":"General","initial_channel_name":"general","keys":[{"npub":"npub1x","wrapped_key":"w"}]}"""
        EncryptedWorkspaceGuard.check(origin, "POST", path, ok.toByteArray())
        for (bad in listOf(ok.replace("\"Workspace\"", "\"Acme payroll\""), ok.replace("\"general\"", "\"secret-plans\""), ok.replace("}]}", "}],\"description\":\"x\"}"), """{"keys":[]}""")) {
            assertThrows(EncryptedWorkspaceRefused::class.java) { EncryptedWorkspaceGuard.check(origin, "POST", path, bad.toByteArray()) }
        }
    }
}
