package studio.otherstuff.ambulando.app.fips

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import studio.otherstuff.ambulando.app.fips.bundled.*
import studio.otherstuff.ambulando.core.nostr.NostrKeys

@RunWith(RobolectricTestRunner::class)
class FipsRememberedPermissionsTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val peer = NostrKeys.npub("79be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798")!!
    private val endpoint = FipsSharedEndpoint.parse("http://$peer.fips:43110", peer)
    private val caller = FipsSharedCaller(12, "own.app", "a".repeat(64), peer)
    @Before fun clearFixture() { context.getSharedPreferences("fips_endpoint_permissions", 0).edit().clear().commit() }
    @Test fun permissionPersistsButDoesNotPersistLiveLease() {
        val permissions = FipsRememberedPermissions(context)
        permissions.remember(caller, endpoint)
        assertTrue(FipsRememberedPermissions(context).allows(caller, endpoint))
        val policy = FipsSharedPolicy({ 0 })
        assertNull(policy.request(caller, endpoint))
        policy.updateBinding(FipsSharedBinding(1, "new-network"))
        assertEquals("pending", policy.request(caller, endpoint)?.state)
    }
    @Test fun permissionIsExactAcrossIdentityCertificatePackagePeerPortAndPurpose() {
        val permissions = FipsRememberedPermissions(context)
        permissions.remember(caller, endpoint)
        assertFalse(permissions.allows(caller.copy(identityNpub = ""), endpoint))
        assertFalse(permissions.allows(caller.copy(certificate = "b".repeat(64)), endpoint))
        assertFalse(permissions.allows(caller.copy(packageName = "other.app"), endpoint))
        assertFalse(permissions.allows(caller, FipsSharedEndpoint.parse("http://$peer.fips:43111", peer)))
        val entry = permissions.all().single()
        assertFalse(entry.copy(peerNpub = "other").matches(caller, endpoint))
        assertFalse(entry.copy(purpose = "sign").matches(caller, endpoint))
    }
    @Test fun revokeSurvivesRestartAndClosesOnlyMatchingLiveEndpoint() {
        val permissions = FipsRememberedPermissions(context)
        permissions.remember(caller, endpoint)
        val other = FipsSharedEndpoint.parse("http://$peer.fips:43111", peer)
        permissions.remember(caller, other)
        val policy = FipsSharedPolicy({ 0 })
        policy.updateBinding(FipsSharedBinding(1, "network"))
        val first = policy.request(caller, endpoint)!!
        val second = policy.request(caller, other)!!
        assertTrue(policy.decide(first.id, caller, true))
        assertTrue(policy.decide(second.id, caller, true))
        permissions.revoke(permissions.all().first { it.endpoint == endpoint.endpoint })
        policy.revokeEndpoint(caller, endpoint)
        assertNull(policy.check(first.id, caller))
        assertEquals("ready", policy.check(second.id, caller)?.state)
        assertFalse(FipsRememberedPermissions(context).allows(caller, endpoint))
        assertTrue(FipsRememberedPermissions(context).allows(caller, other))
    }
    @Test fun missingIdentityCannotBeRememberedAndCorruptionFailsClosed() {
        assertThrows(IllegalArgumentException::class.java) { FipsRememberedPermissions(context).remember(caller.copy(identityNpub = ""), endpoint) }
        context.getSharedPreferences("fips_endpoint_permissions", 0).edit().putString("permissions", "broken").commit()
        assertFalse(FipsRememberedPermissions(context).allows(caller, endpoint))
    }
}
