package studio.otherstuff.ambulando.core.wsenc

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.nostr.SignatureVerifier
import studio.otherstuff.ambulando.core.support.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

class LegacyDiscoveryTest {
    private val origin = "https://nstack.example"
    private val w = "11111111-2222-4333-8444-555555555555"
    private val app = TestKeys.syntheticNpub(17)
    private val path = TowerAPI.base(w) + "/channels/aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee/messages"
    private val marker = """{"body":"private-marker"}""".toByteArray()
    private val row: Map<String, Any?> = mapOf("identity" to mapOf("workspace_id" to w, "app_npub" to app),
        "membership" to mapOf("role" to "member"), "metadata" to emptyMap<String, Any>(),
        "encryption" to mapOf("enabled" to true))
    private var rows = listOf(row)
    private var status = 200
    private var probe: Pair<Int, Any?> = 404 to null
    private val http = StubTransport { r ->
        when {
            r.url.endsWith("/sync-encryption") -> probe
            r.url.substringBefore("?") == origin + TowerAPI.WORKSPACES_PATH -> status to mapOf("workspaces" to rows)
            else -> 201 to emptyMap<String, Any>()
        }
    }
    private lateinit var client: TowerClient

    @Before fun setup() = runBlocking {
        WorkspaceEncryption.reset()
        EncryptedWorkspaceGuard.reset()
        EncryptedWorkspaceGuard.enforceDiscovery(true)
        client = TowerClient(TowerOrigin(origin), http, makeIdentity())
    }
    @After fun reset() { WorkspaceEncryption.reset(); EncryptedWorkspaceGuard.reset() }

    private suspend fun write(appId: String? = app) {
        client.request("POST", path, appNpub = appId, jsonBody = marker)
    }
    private suspend fun blocked(action: suspend () -> Unit = { write() }) {
        val count = http.recorded.size
        try { action(); fail("expected unresolved state") } catch (_: EncryptionStateUnknown) {}
        assertTrue(http.recorded.drop(count).all { it.method == "GET" && it.body == null })
        assertFalse(EncryptedWorkspaceGuard.isResolved(origin, w))
    }

    @Test fun signedLegacyMembershipIsRequestLocalAndIndependentOfE1() = runBlocking {
        rows = listOf(row + ("metadata" to mapOf("encryption" to null)))
        assertEquals(false, WorkspaceEncryption.refresh(client, w, TestKeys.NPUB, null, app)?.enabled)
        write()
        assertEquals(listOf("GET", "GET", "GET", "GET", "POST"), http.recorded.map { it.method })
        http.recorded.forEach {
            val event = decodeAuthorization(it)
            assertEquals(TestKeys.PUBKEY_HEX, event.pubkey)
            assertTrue(SignatureVerifier.verify(event))
        }
        assertArrayEquals(marker, http.recorded.last().body)
        rows = emptyList()
        blocked()
    }

    @Test fun ambiguousMembershipOrGenesisNeverAuthorizesPlaintext() = runBlocking {
        val cases = listOf(emptyList(), listOf(row, row), listOf(row - "membership"),
            listOf(row + ("membership" to mapOf("role" to "unknown"))),
            listOf(row + ("identity" to mapOf("workspace_id" to w, "app_npub" to TestKeys.NPUB))),
            listOf(row + ("identity" to mapOf("workspace_id" to w.reversed(), "app_npub" to app))),
            listOf(row - "metadata"), listOf(row + ("metadata" to "bad")),
            listOf(row + ("encryption_epoch" to 2)),
            listOf(row + ("metadata" to mapOf("encryption" to mapOf("protocol" to "unknown")))),
            listOf(row + ("metadata" to mapOf("encryption" to false))),
            listOf(row + ("metadata" to mapOf("sync_enc" to true))),
            listOf(row + ("metadata" to mapOf("encryption_epoch" to 1))))
        for (candidate in cases) {
            rows = candidate
            assertNull(WorkspaceEncryption.refresh(client, w, TestKeys.NPUB, null, app))
            blocked()
        }
        rows = listOf(row)
        blocked { write(null) }
        assertNull(WorkspaceEncryption.refresh(client, w, app, null, app))
        status = 403
        blocked()
    }

    @Test fun invalidProbeDoesNotSelectLegacy() = runBlocking {
        for (bad in listOf(403 to null, 200 to mapOf("enabled" to "false"), 200 to mapOf("enabled" to false, "epoch" to 1),
            200 to emptyMap<String, Any>())) {
            probe = bad
            assertNull(WorkspaceEncryption.refresh(client, w, TestKeys.NPUB, null, app))
            blocked()
        }
        assertTrue(http.recorded.all { it.url.endsWith("/sync-encryption") })
    }

    @Test fun genesisPinsEvenWhenProbeDisappearsAfterEarlierPlaintext() = runBlocking {
        probe = 200 to mapOf("enabled" to false)
        assertFalse(WorkspaceEncryption.refresh(client, w, TestKeys.NPUB, null, app)!!.enabled)
        probe = 404 to null
        rows = listOf(row + ("metadata" to mapOf("encryption" to mapOf("protocol" to "nstack-sync-v1"))))
        assertTrue(WorkspaceEncryption.refresh(client, w, TestKeys.NPUB, null, app)!!.waiting)
        rows = listOf(row)
        try { write(); fail() } catch (_: EncryptedWorkspaceRefused) {}
        assertTrue(http.recorded.all { it.method == "GET" })
    }

    @Test fun genesisBlocksFirstWriteWithoutRefresh() = runBlocking {
        rows = listOf(row + ("metadata" to mapOf("encryption" to mapOf("protocol" to "nstack-sync-v1"))))
        try { write(); fail() } catch (_: EncryptionStateUnknown) {}
        assertTrue(EncryptedWorkspaceGuard.isEncrypted(origin, w))
        assertTrue(http.recorded.all { it.method == "GET" })
    }

    @Test fun pinnedWorkspaceCannotFallBack() = runBlocking {
        EncryptedWorkspaceGuard.markEncrypted(origin, w)
        assertTrue(WorkspaceEncryption.refresh(client, w, TestKeys.NPUB, null, app)!!.enabled)
        try { write(); fail() } catch (_: EncryptedWorkspaceRefused) {}
        assertTrue(http.recorded.all { it.url.endsWith("/sync-encryption") })
    }

    @Test fun freshCoreRequiresRealMetadataAndMatchingBoundary() = runBlocking {
        val boundary = WorkspaceBoundary(origin, TestKeys.NPUB, app, w)
        val url = "$origin/api/v5/workspaces/$w/apps/$app/resources/transaction"
        suspend fun check() = EncryptedWorkspaceGuard.checkUrl(client, url, "POST", marker, boundary, client.signer!!)
        blocked {
            EncryptedWorkspaceGuard.checkUrl(client, url, "POST", marker, boundary.copy(appNpub = TestKeys.NPUB), client.signer!!)
        }
        rows = listOf(row - "metadata")
        blocked { check() }
        rows = listOf(row)
        check()
        assertFalse(EncryptedWorkspaceGuard.isResolved(origin, w))
    }

    @Test fun switchedSignerCannotUseList() = runBlocking {
        val me = client.signer!!
        val other = studio.otherstuff.ambulando.core.crypto.IdentityService(java.io.File(tempDir(), "vault.json"), studio.otherstuff.ambulando.core.support.MemorySecretStore())
        other.importIdentity(TestKeys.otherNsec(), TestKeys.PIN)
        client = TowerClient(client.origin, http, EventSigner { template ->
            if (http.recorded.size >= 2) other.sign(template) else me.sign(template)
        })
        blocked()
    }
}
