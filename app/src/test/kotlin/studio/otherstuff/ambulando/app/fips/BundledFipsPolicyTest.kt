package studio.otherstuff.ambulando.app.fips

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import studio.otherstuff.ambulando.app.fips.bundled.*
import studio.otherstuff.ambulando.core.nostr.NostrKeys

@RunWith(RobolectricTestRunner::class)
class BundledFipsPolicyTest {
    private val peer = NostrKeys.npub("79be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798")!!
    private val origin = "http://$peer.fips:43100"
    @Test fun newOriginsUseBundledAndLegacyOriginsKeepSharedChoice() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("fips_routes", 0).edit().clear().commit()
        assertFalse(FipsRouteSelection.shared(context, origin))
        FipsRouteSelection.preserveExisting(context, listOf(origin))
        assertTrue(FipsRouteSelection.shared(context, origin))
        FipsRouteSelection.select(context, origin, false)
        FipsRouteSelection.preserveExisting(context, listOf(origin))
        assertFalse(FipsRouteSelection.shared(context, origin))
    }
    @Test fun constructionBeforeCatalogLoadDoesNotConsumeUpgradeMigration() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("fips_routes", 0).edit().clear().commit()
        FipsTransport(context).use {
            assertFalse(context.getSharedPreferences("fips_routes", 0).contains("legacy_shared_migrated"))
            FipsRouteSelection.preserveExisting(context, listOf(origin))
            assertTrue(FipsRouteSelection.shared(context, origin))
        }
    }
    @Test fun revokeDuringBlockedNativeStartupPreventsLaterPublication() {
        val fence = FipsStartFence()
        val started = java.util.concurrent.CountDownLatch(1)
        val finishNative = java.util.concurrent.CountDownLatch(1)
        var published = false
        val worker = Thread {
            started.countDown()
            finishNative.await()
            fence.publish { published = true }
        }
        worker.start()
        assertTrue(started.await(2, java.util.concurrent.TimeUnit.SECONDS))
        fence.invalidate { }
        finishNative.countDown()
        worker.join(2000)
        assertFalse(worker.isAlive)
        assertFalse(published)
        assertFalse(fence.active())
    }
    @Test fun runtimeGenerationAndDeadlineRevokeExactEndpointGrant() {
        var now = 0L
        val revoked = mutableListOf<String>()
        val policy = FipsSharedPolicy({ now }, { "request" }, revoked::add)
        val caller = FipsSharedCaller(12, "own.app", "a".repeat(64))
        val endpoint = FipsSharedEndpoint.parse(origin, peer)
        assertNull(policy.request(caller, endpoint))
        policy.updateBinding(FipsSharedBinding(7, "generation"))
        val request = policy.request(caller, endpoint)!!
        assertEquals("pending", request.state)
        assertFalse(policy.decide(request.id, caller.copy(uid = 13), true))
        assertTrue(policy.decide(request.id, caller, true))
        assertEquals("ready", policy.check(request.id, caller)?.state)
        policy.updateBinding(FipsSharedBinding(7, "new-generation"))
        assertNull(policy.check(request.id, caller))
        val second = policy.request(caller, endpoint)!!
        assertTrue(policy.decide(second.id, caller, true))
        now = FipsSharedPolicy.LEASE_MS
        assertNull(policy.check(second.id, caller))
        assertEquals(2, revoked.size)
    }
    @Test fun startedEngineIsNotMeshReadiness() {
        assertFalse(FipsMeshReadiness.connected("{}"))
        assertFalse(FipsMeshReadiness.connected("""{"status":"ok","data":{"peers":[]}}"""))
        assertFalse(FipsMeshReadiness.connected("""{"status":"ok","data":{"peers":[{"connectivity":"connecting"}]}}"""))
        assertTrue(FipsMeshReadiness.connected("""{"status":"ok","data":{"peers":[{"connectivity":"connected"}]}}"""))
        assertFalse(FipsMeshReadiness.connected("""{"status":"failed","data":{"peers":[{"connectivity":"connected"}]}}"""))
    }
    @Test fun readinessRejectsDnsCaptureDefaultRoutesAndOtherAddresses() {
        val address = FipsSharedEndpoint.parse(origin, peer).address
        val mesh = (listOf(0xfd.toByte()) + List(15) { 0.toByte() }) to 8
        fun matches(routes: List<Pair<List<Byte>, Int>> = listOf(mesh, address to 128),
                    dns: List<String> = emptyList(), addresses: List<Pair<List<Byte>, Int>> = listOf(address to 128)) =
            FipsSharedNetworkPolicy.matches(12, 12, true, address, addresses, dns, routes)
        assertTrue(matches())
        assertFalse(matches(dns = listOf("10.1.1.1")))
        assertFalse(matches(routes = listOf(mesh, List(16) { 0.toByte() } to 0)))
        assertFalse(matches(routes = listOf(mesh, List(4) { 0.toByte() } to 0)))
        assertFalse(matches(addresses = listOf(address to 128, List(4) { 0.toByte() } to 32)))
        assertFalse(matches(routes = emptyList()))
    }
    @Test fun privateProviderIsNotExportedAndAuthenticatesOnlyOwnUid() {
        val context = RuntimeEnvironment.getApplication()
        val provider = context.packageManager.resolveContentProvider("${context.packageName}.fips.bundled", 0)!!
        assertFalse(provider.exported)
        assertEquals(context.packageName, provider.packageName)
        assertNull(FipsSharedAccess.authenticate(context, android.os.Process.myUid() + 1, context.packageName))
    }
}
