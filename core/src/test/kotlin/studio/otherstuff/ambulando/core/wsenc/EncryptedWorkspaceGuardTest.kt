package studio.otherstuff.ambulando.core.wsenc

import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.nostr.Hex
import studio.otherstuff.ambulando.core.transport.*

class EncryptedWorkspaceGuardTest {
    private val origin = "https://nstack.example"
    private val enc = "11111111-2222-4333-8444-555555555555"
    private val plain = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
    private val channel = "11111111-2222-4333-8444-555555555556"
    private val record = "99999999-8888-4777-8666-555555555555"
    private fun base(ws: String) = "/api/v4/flightdeck-pg/workspaces/$ws"
    private val envelope = """{"v":1,"alg":"A256GCM","epoch":1,"nonce":"BwcHBwcHBwcHBwcH","ct":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"}"""
    private val sig = """{"version":1}"""

    @Before fun setUp() { EncryptedWorkspaceGuard.reset(); EncryptedWorkspaceGuard.enforceDiscovery(true); EncryptedWorkspaceGuard.markEncrypted(origin, enc); EncryptedWorkspaceGuard.markPlaintext(origin, plain) }
    @After fun tearDown() = EncryptedWorkspaceGuard.reset()

    private fun refused(method: String, path: String, body: String?) =
        assertThrows(EncryptedWorkspaceRefused::class.java) { EncryptedWorkspaceGuard.check(origin, method, path, body?.toByteArray()) }
    private fun allowed(method: String, path: String, body: String?) = EncryptedWorkspaceGuard.check(origin, method, path, body?.toByteArray())

    @Test fun agentSetupOnlyAcceptsStructuralFields() {
        val key = studio.otherstuff.ambulando.core.support.TestKeys.NPUB
        val path = base(enc)
        allowed("POST", "$path/members", """{"member_npub":"$key","role":"member","kind":"agent"}""")
        refused("POST", "$path/members", """{"member_npub":"$key","role":"admin","kind":"agent"}""")
        allowed("POST", "$path/groups/$record/members", """{"member_npub":"$key"}""")
        refused("POST", "$path/groups/$record/members", """{"member_npub":"$key","name":"private"}""")
        allowed("DELETE", "$path/groups/$record/members/$record", null)
        refused("PUT", "$path/agent-notifications/access-profile", """{"actor_npub":"$key","scope":"workspace","profile":"notification_only","text":"private"}""")
    }

    @Test fun legacyWorkspaceIsUntouched() {
        allowed("POST", "${base(plain)}/channels/$channel/messages", """{"body":"hello","metadata":{}}""")
        allowed("POST", "${base(plain)}/channels/$channel/tasks", """{"title":"t"}""")
        allowed("POST", "/api/v5/workspaces/$plain/apps/npub1x/db/rows", """{"a":1}""")
        allowed("PUT", "/api/v4/storage/$record", """{"base64_data":"aGVsbG8="}""")
    }

    @Test fun sealedMessageIsAllowedPlaintextIsNot() {
        allowed("POST", "${base(enc)}/channels/$channel/messages", """{"id":"$record","enc":$envelope,"message_signature":$sig,"mentions":[{"type":"agent","npub":"npub1abc"}],"client_request_id":"c"}""")
        refused("POST", "${base(enc)}/channels/$channel/messages", """{"id":"$record","body":"hello","enc":$envelope,"message_signature":$sig}""")
        refused("POST", "${base(enc)}/channels/$channel/messages", """{"body":"PLAINTEXT-MARKER"}""")
        refused("POST", "${base(enc)}/channels/$channel/messages", """{"id":"$record","enc":$envelope}""") // unsigned
        refused("POST", "${base(enc)}/channels/$channel/messages", """{"id":"$record","enc":{"v":1},"message_signature":$sig}""")
        refused("POST", "${base(enc)}/channels/$channel/messages", """{"id":"$record","enc":$envelope,"message_signature":$sig,"mentions":[{"type":"agent","npub":"npub1abc","label":"Alice"}]}""")
        refused("POST", "${base(enc)}/channels/$channel/messages", null)
        allowed("PATCH", "${base(enc)}/messages/$record", """{"enc":$envelope,"row_version":3,"message_signature":$sig}""")
        refused("PATCH", "${base(enc)}/messages/$record", """{"body":"edit","row_version":3}""")
    }

    @Test fun messageEditUsesRowVersionOnlyAsTheServerRequires() {
        // NStack's message PATCH rejects expected_row_version and id with 422; send exactly row_version.
        refused("PATCH", "${base(enc)}/messages/$record", """{"enc":$envelope,"expected_row_version":3,"message_signature":$sig}""")
        refused("PATCH", "${base(enc)}/messages/$record", """{"id":"$record","enc":$envelope,"row_version":3,"message_signature":$sig}""")
        refused("PATCH", "${base(enc)}/messages/$record", """{"enc":$envelope,"message_signature":$sig}""")
        refused("PATCH", "${base(enc)}/messages/$record", """{"enc":$envelope,"row_version":0,"message_signature":$sig}""")
        refused("PATCH", "${base(enc)}/messages/$record", """{"enc":$envelope,"row_version":"3","message_signature":$sig}""")
        refused("PATCH", "${base(enc)}/messages/$record", """{"enc":$envelope,"row_version":3}""")
        allowed("PATCH", "${base(enc)}/messages/$record", """{"enc":$envelope,"row_version":3,"message_signature":$sig,"mentions":[{"type":"agent","npub":"npub1abc"}],"attachments":[{"storage_object_id":"$record"}]}""")
        refused("PATCH", "${base(enc)}/messages/$record", """{"enc":$envelope,"row_version":3,"message_signature":$sig,"mentions":[{"type":"agent","npub":"npub1abc","label":"A"}]}""")
        allowed("PATCH", "${base(plain)}/messages/$record", """{"body":"legacy edit","expected_row_version":3}""")
    }

    @Test fun profileAndInviteRoutesFollowTheBackend() {
        val actor = "dddddddd-eeee-4fff-8000-111111111111"
        allowed("PUT", "${base(enc)}/sync-encryption/profiles/$actor", """{"enc":$envelope}""")
        allowed("PUT", "${base(enc)}/sync-encryption/profiles/$actor", """{"enc":$envelope,"row_version":2}""")
        allowed("PUT", "${base(enc)}/sync-encryption/profiles/$actor", """{"enc":$envelope,"row_version":2,"expected_row_version":2}""")
        refused("PUT", "${base(enc)}/sync-encryption/profiles/$actor", """{"enc":$envelope,"row_version":2,"expected_row_version":3}""")
        refused("PUT", "${base(enc)}/sync-encryption/profiles/$actor", """{"display_name":"Alice"}""")
        refused("PUT", "${base(enc)}/sync-encryption/profiles/$actor", """{"enc":$envelope,"display_name":"Alice"}""")
        refused("PATCH", "${base(enc)}/members/$actor/profile", """{"display_name":"Alice"}""")
        refused("POST", "${base(enc)}/members", """{"npub":"npub1x","display_name":"Alice"}""".replace("\"npub\"", "\"npub\""))
        val invite = "ffffffff-0000-4111-8222-333333333333"
        allowed("POST", "${base(enc)}/sync-encryption/invites", """{"invite_id":"$invite","wrap_pubkey":"aa","proof_pubkey":"bb","wraps":[{"epoch":1,"wrapped_key":"w"}],"expires_at":"2026-12-25T00:00:00Z"}""")
        refused("POST", "${base(enc)}/sync-encryption/invites", """{"invite_id":"$invite","wrap_pubkey":"aa","proof_pubkey":"bb","wraps":[],"label":"For Bob"}""")
        refused("POST", "${base(enc)}/sync-encryption/invites", """{"invite_id":"$invite","wrap_pubkey":"aa","proof_pubkey":"bb","wraps":[],"secret":"s"}""")
        refused("POST", "${base(enc)}/sync-encryption/invites", """{"invite_id":"$invite"}""")
        allowed("POST", "${base(enc)}/sync-encryption/invites/$invite/redeem", """{"proof":{"kind":33361}}""")
        refused("POST", "${base(enc)}/sync-encryption/invites/$invite/redeem", """{"proof":{},"secret":"s"}""")
        allowed("POST", "${base(enc)}/sync-encryption/invites/$invite/revoke", "{}")
        refused("POST", "${base(enc)}/sync-encryption/invites/$invite/revoke", """{"reason":"x"}""")
        refused("POST", "${base(enc)}/sync-encryption/invites/$invite/other", "{}")
    }

    @Test fun anEncryptedWorkspaceNeverFallsBackToPlaintext() {
        val plainBody = """{"body":"PLAINTEXT-MARKER"}"""
        val path = "${base(plain)}/channels/$channel/messages"
        assertTrue(EncryptedWorkspaceGuard.observeServerState(origin, plain, true))
        // later the server says enabled:false, 404, an error, or nothing readable
        for (answer in listOf(false, null, false, null)) {
            assertTrue("still encrypted after server answer $answer", EncryptedWorkspaceGuard.observeServerState(origin, plain, answer))
            refused("POST", path, plainBody)
            refused("PATCH", "${base(plain)}/messages/$record", """{"body":"x","row_version":1}""")
            refused("POST", "${base(plain)}/channels/$channel/tasks", """{"title":"PLAINTEXT-MARKER"}""")
        }
        // a workspace never seen as encrypted stays plaintext whatever the server answers
        assertFalse(EncryptedWorkspaceGuard.observeServerState(origin, "22222222-3333-4444-8555-666666666666", false))
        assertFalse(EncryptedWorkspaceGuard.observeServerState(origin, "22222222-3333-4444-8555-666666666666", null))
        EncryptedWorkspaceGuard.markPlaintext(origin, "22222222-3333-4444-8555-666666666666")
        allowed("POST", "${base("22222222-3333-4444-8555-666666666666")}/channels/$channel/messages", plainBody)
        // another origin is a different boundary
        assertThrows(EncryptionStateUnknown::class.java) { EncryptedWorkspaceGuard.check("https://other.example", "POST", path, plainBody.toByteArray()) }
        EncryptedWorkspaceGuard.markPlaintext("https://other.example", plain)
        EncryptedWorkspaceGuard.check("https://other.example", "POST", path, plainBody.toByteArray())
    }

    @Test fun theStickyMarkSurvivesARestart() {
        val saved = LinkedHashSet<String>()
        val store = object : EncryptedWorkspaceMarks { override fun load() = saved.toSet(); override fun add(key: String) { saved += key } }
        EncryptedWorkspaceGuard.reset(); EncryptedWorkspaceGuard.configure(store)
        EncryptedWorkspaceGuard.observeServerState(origin, plain, true)
        assertEquals(1, saved.size)
        EncryptedWorkspaceGuard.reset() // process restart: memory gone, nothing fetched yet, server unreachable
        assertFalse(EncryptedWorkspaceGuard.isEncrypted(origin, plain))
        EncryptedWorkspaceGuard.configure(store)
        assertTrue(EncryptedWorkspaceGuard.isEncrypted(origin, plain))
        refused("POST", "${base(plain)}/channels/$channel/messages", """{"body":"PLAINTEXT-MARKER"}""")
        assertTrue(EncryptedWorkspaceGuard.observeServerState(origin, plain, null))
    }

    @Test fun sealedTasksCommentsDocsFilesAndReactionsAreAllowedPlaintextIsNot() {
        allowed("POST", "${base(enc)}/channels/$channel/tasks", """{"id":"$record","enc":$envelope,"state":"new","priority":"sand","client_request_id":"c","assigned_to_npub":"npub1x"}""")
        refused("POST", "${base(enc)}/channels/$channel/tasks", """{"id":"$record","title":"secret","enc":$envelope}""")
        refused("POST", "${base(enc)}/channels/$channel/tasks", """{"title":"secret"}""")
        refused("POST", "${base(enc)}/channels/$channel/tasks", """{"id":"$record","enc":$envelope,"metadata":{"k":"v"}}""")
        allowed("PATCH", "${base(enc)}/tasks/$record", """{"enc":$envelope,"row_version":2,"priority":"rock"}""")
        allowed("PATCH", "${base(enc)}/tasks/$record", """{"assigned_to_npub":"npub1x","row_version":2}""")
        refused("PATCH", "${base(enc)}/tasks/$record", """{"enc":$envelope,"priority":"rock"}""") // compare-and-set needs a version
        refused("PATCH", "${base(enc)}/tasks/$record", """{"enc":$envelope,"expected_row_version":2,"state":"new"}""")
        refused("PATCH", "${base(enc)}/tasks/$record", """{"title":"secret","row_version":2}""")
        allowed("POST", "${base(enc)}/tasks/$record/state", """{"state":"done"}""")
        refused("POST", "${base(enc)}/tasks/$record/state", """{"state":"done","note":"secret"}""")
        allowed("POST", "${base(enc)}/tasks/$record/comments", """{"id":"$record","enc":$envelope,"mentions":[{"type":"agent","npub":"npub1abc"}]}""")
        refused("POST", "${base(enc)}/tasks/$record/comments", """{"id":"$record","body":"secret","enc":$envelope}""")
        refused("POST", "${base(enc)}/tasks/$record/comments", """{"id":"$record","enc":$envelope,"mentions":[{"type":"agent","npub":"npub1abc","label":"A"}]}""")
        allowed("POST", "${base(enc)}/docs/$record/comments", """{"id":"$record","enc":$envelope,"parent_comment_id":"$record"}""")
        allowed("PATCH", "${base(enc)}/docs/$record/comments/$record", """{"comment_status":"resolved","row_version":2}""")
        refused("PATCH", "${base(enc)}/docs/$record/comments/$record", """{"comment_status":"resolved","row_version":2,"enc":$envelope}""")
        allowed("POST", "${base(enc)}/channels/$channel/docs", """{"id":"$record","enc":$envelope,"storage_object_id":"$record"}""")
        refused("POST", "${base(enc)}/channels/$channel/docs", """{"id":"$record","enc":$envelope,"title":"secret"}""")
        refused("POST", "${base(enc)}/channels/$channel/docs", """{"title":"secret","summary":"s"}""")
        allowed("PATCH", "${base(enc)}/docs/$record", """{"enc":$envelope,"storage_object_id":"$record","row_version":4,"base_body_sha256_hex":"ab","lease_token":"t","base_available":true}""")
        refused("PATCH", "${base(enc)}/docs/$record", """{"body":"secret","row_version":1}""")
        refused("PATCH", "${base(enc)}/docs/$record", """{"summary":"secret","row_version":1}""")
        allowed("POST", "${base(enc)}/channels/$channel/files", """{"id":"$record","enc":$envelope,"storage_object_id":"$record","folder_id":"$record"}""")
        refused("POST", "${base(enc)}/channels/$channel/files", """{"id":"$record","enc":$envelope,"display_name":"secret.pdf"}""")
        allowed("POST", "${base(enc)}/files/$record/versions", """{"storage_object_id":"$record","base_version_id":"v","client_mutation_id":"m"}""")
        refused("POST", "${base(enc)}/files/$record/versions", """{"storage_object_id":"$record","summary":"secret"}""")
        allowed("POST", "${base(enc)}/channels/$channel/file-folders", """{"id":"$record","enc":$envelope}""")
        allowed("POST", "${base(enc)}/channels/$channel/threads", """{"id":"$record","enc":$envelope,"source_message_id":"$record"}""")
        allowed("PATCH", "${base(enc)}/threads/$record", """{"enc":$envelope,"row_version":1}""")
        allowed("POST", "${base(enc)}/reactions", """{"id":"$record","enc":$envelope,"target_type":"message","target_id":"$record"}""")
        refused("POST", "${base(enc)}/reactions", """{"target_type":"message","target_id":"$record","emoji":"party"}""")
        allowed("DELETE", "${base(enc)}/reactions/$record", null)
        allowed("DELETE", "${base(enc)}/messages/$record", null)
        refused("DELETE", "${base(enc)}/messages/$record", """{"reason":"secret"}""")
        allowed("POST", "${base(enc)}/edit-leases/acquire", """{"resource_type":"document","resource_id":"$record"}""")
        allowed("POST", "${base(plain)}/channels/$channel/tasks", """{"title":"legacy is unaffected"}""")
    }

    @Test fun theFirstWriteIntoAnUnreadWorkspaceIsRefusedBeforeItCanLeakPlaintext() {
        val fresh = "33333333-4444-4555-8666-777777777777"
        for ((m, p, b) in listOf(Triple("POST", "${base(fresh)}/channels/$channel/messages", """{"body":"PLAINTEXT-MARKER"}"""),
            Triple("POST", "${base(fresh)}/channels/$channel/tasks", """{"title":"PLAINTEXT-MARKER"}"""),
            Triple("DELETE", "${base(fresh)}/messages/$record", null as String?), Triple("POST", "/api/v5/workspaces/$fresh/apps/npub1x/db/rows", """{"a":1}"""))) {
            assertThrows(EncryptionStateUnknown::class.java) { EncryptedWorkspaceGuard.check(origin, m, p, b?.toByteArray()) }
        }
        allowed("GET", "${base(fresh)}/channels/$channel/messages", null) // reads never leak
        // a legacy answer (no epoch) resolves it as plaintext; a restart forgets that and asks again
        EncryptedWorkspaceGuard.markPlaintext(origin, fresh)
        allowed("POST", "${base(fresh)}/channels/$channel/tasks", """{"title":"legacy"}""")
        EncryptedWorkspaceGuard.markEncrypted(origin, fresh)
        refused("POST", "${base(fresh)}/channels/$channel/tasks", """{"title":"PLAINTEXT-MARKER"}""")
        // a plaintext verdict can never override an encrypted mark
        EncryptedWorkspaceGuard.markPlaintext(origin, fresh)
        assertTrue(EncryptedWorkspaceGuard.isEncrypted(origin, fresh))
        // redeeming a sync-encrypted invitation is allowed into a workspace the invitee cannot read yet
        allowed("POST", "${base("44444444-5555-4666-8777-888888888888")}/sync-encryption/invites/$record/redeem", """{"proof":{}}""")
    }

    @Test fun unsupportedSurfacesFailClosed() {
        refused("POST", "${base(enc)}/channels/$channel/canvases", """{"x":1}""")
        refused("POST", "${base(enc)}/messages/$record/reactions", """{"emoji":"+"}""")
        refused("PUT", "${base(enc)}/channels/$channel/anything", """{"x":1}""")
        refused("POST", "/api/v5/workspaces/$enc/apps/npub1x/db/rows", """{"a":1}""")
        allowed("GET", "${base(enc)}/search", null) // reads are not blocked; the server refuses search itself
    }

    @Test fun storageIsNeutralAndBlobOnly() {
        allowed("POST", "${base(enc)}/storage/prepare", """{"file_name":"nstack-sync.bin","content_type":"application/octet-stream","size_bytes":40}""")
        refused("POST", "${base(enc)}/storage/prepare", """{"file_name":"salary.pdf","content_type":"application/pdf","size_bytes":40}""")
        refused("POST", "${base(enc)}/storage/prepare", """{"file_name":"nstack-sync.bin","content_type":"application/octet-stream","size_bytes":40,"metadata":{"k":"v"}}""")
        EncryptedWorkspaceGuard.trackObject(origin, record)
        refused("PUT", "/api/v4/storage/$record", """{"base64_data":"${Base64.getEncoder().encodeToString("PLAINTEXT-MARKER".toByteArray())}"}""")
        refused("PUT", "/api/v4/storage/$record", """{"other":1}""")
        val blob = WorkspaceCipher.sealBlob(ByteArray(32) { 1 }, enc, 1, record, "x".toByteArray())
        allowed("PUT", "/api/v4/storage/$record", """{"base64_data":"${Base64.getEncoder().encodeToString(blob)}"}""")
        allowed("PUT", "/api/v4/storage/$plain", """{"base64_data":"aGVsbG8="}""") // untracked (legacy) object
    }

    @Test fun keyRoutesAllowedWithKnownFieldsOnly() {
        allowed("POST", "${base(enc)}/sync-encryption/keys", """{"epoch":1,"keys":[{"npub":"npub1x","wrapped_key":"w"}]}""")
        allowed("POST", "${base(enc)}/sync-encryption/rotate", """{"expected_epoch":1,"epoch":2,"keys":[]}""")
        refused("POST", "${base(enc)}/sync-encryption/keys", """{"epoch":1,"note":"hi"}""")
    }

    @Test fun towerClientRefusesBeforeSigningOrSending() = runBlocking {
        var sent = 0
        val transport = object : HttpTransport { override suspend fun send(request: HttpRequest): HttpResponse { sent++; return HttpResponse(200, "{}".toByteArray()) } }
        val secret = ByteArray(32) { 3 }
        val signer = studio.otherstuff.ambulando.core.nostr.EventSigner { NostrKeys.sign(it, secret) }
        val client = TowerClient(TowerOrigin(origin), transport, signer)
        client.exchange("POST", "${base(plain)}/channels/$channel/messages", null, """{"body":"ok legacy"}""".toByteArray())
        assertEquals(1, sent)
        try { client.exchange("POST", "${base(enc)}/channels/$channel/messages", null, """{"body":"PLAINTEXT-MARKER"}""".toByteArray()); fail() } catch (_: EncryptedWorkspaceRefused) {}
        try { client.request("POST", "${base(enc)}/channels/$channel/docs", jsonBody = """{"title":"PLAINTEXT-MARKER"}""".toByteArray()); fail() } catch (_: EncryptedWorkspaceRefused) {}
        assertEquals(1, sent)
        // a never-read workspace: the state is read first; when it cannot be read nothing else is sent
        val fresh = "33333333-4444-4555-8666-777777777777"
        val seen = ArrayList<String>()
        val failing = TowerClient(TowerOrigin(origin), object : HttpTransport { override suspend fun send(request: HttpRequest): HttpResponse { seen += request.method + " " + request.url; return HttpResponse(503, "{}".toByteArray()) } }, signer)
        try { failing.exchange("POST", "${base(fresh)}/channels/$channel/tasks", null, """{"title":"PLAINTEXT-MARKER"}""".toByteArray()); fail() } catch (_: EncryptionStateUnknown) {}
        assertEquals(1, seen.size); assertTrue(seen.single().startsWith("GET ") && seen.single().endsWith("${base(fresh)}/sync-encryption"))
        // the state says encrypted: the plaintext write is refused and still never sent
        val marker = ArrayList<String>()
        val encrypted = TowerClient(TowerOrigin(origin), object : HttpTransport { override suspend fun send(request: HttpRequest): HttpResponse { marker += request.method; return HttpResponse(200, """{"enabled":true,"epoch":1}""".toByteArray()) } }, signer)
        try { encrypted.exchange("POST", "${base(fresh)}/channels/$channel/tasks", null, """{"title":"PLAINTEXT-MARKER"}""".toByteArray()); fail() } catch (_: EncryptedWorkspaceRefused) {}
        assertEquals(listOf("GET"), marker)
        // a legacy workspace (enabled:false, no epoch) resolves as plaintext once and the writes go through
        val other = "55555555-6666-4777-8888-999999999999"
        val legacySeen = ArrayList<String>()
        val legacy = TowerClient(TowerOrigin(origin), object : HttpTransport { override suspend fun send(request: HttpRequest): HttpResponse { legacySeen += request.method; return if (request.method == "GET") HttpResponse(200, """{"enabled":false,"epoch":null}""".toByteArray()) else HttpResponse(201, "{}".toByteArray()) } }, signer)
        legacy.exchange("POST", "${base(other)}/channels/$channel/tasks", null, """{"title":"legacy"}""".toByteArray())
        legacy.exchange("POST", "${base(other)}/channels/$channel/tasks", null, """{"title":"legacy 2"}""".toByteArray())
        assertEquals(listOf("GET", "POST", "POST"), legacySeen)

        Unit
    }
}
