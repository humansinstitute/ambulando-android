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

    @Before fun setUp() { EncryptedWorkspaceGuard.reset(); EncryptedWorkspaceGuard.markEncrypted(origin, enc) }
    @After fun tearDown() = EncryptedWorkspaceGuard.reset()

    private fun refused(method: String, path: String, body: String?) =
        assertThrows(EncryptedWorkspaceRefused::class.java) { EncryptedWorkspaceGuard.check(origin, method, path, body?.toByteArray()) }
    private fun allowed(method: String, path: String, body: String?) = EncryptedWorkspaceGuard.check(origin, method, path, body?.toByteArray())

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
        allowed("PATCH", "${base(enc)}/messages/$record", """{"enc":$envelope,"expected_row_version":3,"message_signature":$sig}""")
        refused("PATCH", "${base(enc)}/messages/$record", """{"body":"edit","expected_row_version":3}""")
    }

    @Test fun docsAndTasksAreRefusedUntilNStackSupportsThem() {
        refused("POST", "${base(enc)}/channels/$channel/docs", """{"id":"$record","enc":$envelope}""")
        refused("PATCH", "${base(enc)}/tasks/$record", """{"enc":$envelope,"expected_row_version":2,"state":"new"}""")
        refused("POST", "${base(enc)}/channels/$channel/tasks", """{"id":"$record","title":"secret","enc":$envelope}""")
        refused("POST", "${base(enc)}/channels/$channel/tasks", """{"title":"secret"}""")
        refused("PATCH", "${base(enc)}/docs/$record", """{"body":"secret","expected_row_version":1}""")
        allowed("POST", "${base(plain)}/channels/$channel/tasks", """{"title":"legacy is unaffected"}""")
    }

    @Test fun unsupportedSurfacesFailClosed() {
        refused("POST", "${base(enc)}/channels/$channel/canvases", """{"x":1}""")
        refused("POST", "${base(enc)}/messages/$record/reactions", """{"emoji":"+"}""")
        refused("DELETE", "${base(enc)}/messages/$record", null)
        refused("POST", "${base(enc)}/tasks/$record/state", """{"state":"done"}""")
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
        Unit
    }
}
