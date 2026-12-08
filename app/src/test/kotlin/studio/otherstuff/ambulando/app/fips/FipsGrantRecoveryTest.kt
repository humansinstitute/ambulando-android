package studio.otherstuff.ambulando.app.fips

import android.app.PendingIntent
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ProviderInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.content.res.Resources
import android.database.Cursor
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowNetwork
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.transport.ConnectionIssue
import studio.otherstuff.ambulando.core.transport.FipsPeerEndpoint
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.SafeConnectionIssue
import studio.otherstuff.ambulando.core.transport.SharedConnectionException
import java.net.InetAddress

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [31])
class FipsGrantRecoveryTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val pkg = "com.wingmanbefree.wingman_app"
    private val uri = Uri.parse("content://$pkg.fips.shared")
    private val signature = Signature(byteArrayOf(7, 8, 9))
    private val npub = NostrKeys.npub("79be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798")!!
    private val peer = FipsPeerEndpoint(npub, "$npub.fips", 4443)
    private val origin = peer.origin
    private val network = ShadowNetwork.newInstance(901)
    private lateinit var context: Context
    private lateinit var consent: PendingIntent
    private var requestCount = 0
    private var checkCount = 0
    private var requestReplies: ArrayDeque<Bundle> = ArrayDeque()
    private var checkStatus = "revoked"

    private inner class NativeProvider : ContentProvider() {
        override fun onCreate() = true
        override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
            if (method == "release") return Bundle().apply { putInt("version", 1) }
            if (method == "request") {
                requestCount++
                return requestReplies.removeFirstOrNull() ?: Bundle().apply {
                    putInt("version", 1)
                    putString("status", "unavailable")
                }
            }
            checkCount++
            return Bundle().apply {
                putInt("version", 1)
                putString("requestId", arg ?: "old")
                putString("status", checkStatus)
            }
        }
        override fun query(u: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, sort: String?): Cursor? = null
        override fun getType(u: Uri): String? = null
        override fun insert(u: Uri, v: ContentValues?): Uri? = null
        override fun delete(u: Uri, s: String?, a: Array<out String>?) = 0
        override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
    }

    private fun readyBundle(id: String, binder: IBinder) = Bundle().apply {
        putInt("version", 1); putString("status", "ready"); putString("requestId", id); putString("grant", id)
        putString("endpoint", origin); putString("peerNpub", npub); putString("purpose", "nstack")
        putString("peerIpv6", InetAddress.getByAddress(peer.addressBytes).hostAddress); putByteArray("peerIpv6Bytes", peer.addressBytes)
        putLong("networkHandle", network.networkHandle); putString("generation", "gen-$id"); putBinder("lifecycle", binder)
        putLong("expiresAt", System.currentTimeMillis() / 1000 + 60); putLong("expiresElapsedRealtime", SystemClock.elapsedRealtime() + 60_000)
    }

    private fun consentBundle(id: String) = Bundle().apply {
        putInt("version", 1); putString("status", "consent_required"); putString("requestId", id)
        putParcelable("consentIntent", consent)
    }

    @Before fun setup() {
        requestCount = 0; checkCount = 0; requestReplies = ArrayDeque(); checkStatus = "revoked"
        val signing = SigningInfo().also { Shadows.shadowOf(it).setSignatures(arrayOf(signature)) }
        val ai = ApplicationInfo().apply { packageName = pkg; uid = 13579 }
        val info = ProviderInfo().apply { packageName = pkg; name = "NativeProvider"; authority = uri.authority; exported = true; applicationInfo = ai }
        Shadows.shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = pkg; applicationInfo = ai; signingInfo = signing; providers = arrayOf(info)
        })
        val resources = object : Resources(app.assets, app.resources.displayMetrics, app.resources.configuration) {
            override fun getStringArray(id: Int): Array<String> = if (id == studio.otherstuff.ambulando.app.R.array.fips_shared_providers)
                arrayOf("$pkg|${Sha256Hex.of(signature.toByteArray())}") else app.resources.getStringArray(id)
        }
        context = object : ContextWrapper(app) { override fun getResources() = resources }
        consent = PendingIntent.getActivity(app, 61, Intent("fixture.consent"), PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE)
        Shadows.shadowOf(consent).setCreatorPackage(pkg); Shadows.shadowOf(consent).setCreatorUid(ai.uid)
        val provider = NativeProvider().apply { attachInfo(app, info) }
        ShadowContentResolver.registerProviderInternal(uri.authority, provider)
        val cm = app.getSystemService(ConnectivityManager::class.java)
        Shadows.shadowOf(cm).setNetworkCapabilities(network, NetworkCapabilities().also { Shadows.shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_VPN) })
    }

    @Suppress("UNCHECKED_CAST")
    @Test fun revokedCachedLeaseFallsThroughToFreshGrantRequestInsteadOfDeadEndGrantError() = runBlocking {
        SharedFipsTransport(context).use { t ->
            t.bindProvider(uri)
            val staleLease = t.Lease(uri, "stale-1", peer, readyBundle("stale-1", Binder())).also { it.start() }
            val leases = t.javaClass.getDeclaredField("leases").apply { isAccessible = true }.get(t) as MutableMap<String, SharedFipsTransport.Lease>
            leases[origin] = staleLease
            // Provider reports the old lease revoked on check, then returns consent_required on the fresh request.
            checkStatus = "revoked"
            requestReplies.addLast(consentBundle("fresh-2"))

            try {
                t.send(HttpRequest("GET", "$origin/api/v4/test"))
                fail("Expected fresh consent handoff after stale lease recovery")
            } catch (e: FipsConsentRequired) {
                assertSame(consent, e.takeConsent())
            }
            assertEquals("check ran on stale lease before falling through", 1, checkCount)
            assertEquals("fresh request issued after stale lease closed", 1, requestCount)
            assertTrue("stale lease was removed", leases.isEmpty())
        }
    }

    @Test fun bundledStartupRetriesUnavailableUntilProviderReadyAndStopsWhenNotStarting() = runBlocking {
        val ownPkg = app.packageName
        val ownUri = Uri.parse("content://$ownPkg.fips.bundled")
        val ownSig = Signature(byteArrayOf(3, 4, 5))
        val ownSigning = SigningInfo().also { Shadows.shadowOf(it).setSignatures(arrayOf(ownSig)) }
        val ownAi = ApplicationInfo().apply { packageName = ownPkg; uid = android.os.Process.myUid() }
        val ownInfo = ProviderInfo().apply { packageName = ownPkg; name = "NativeProvider"; authority = ownUri.authority; exported = false; applicationInfo = ownAi }
        Shadows.shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = ownPkg; applicationInfo = ownAi; signingInfo = ownSigning; providers = arrayOf(ownInfo)
        })
        consent = PendingIntent.getActivity(app, 62, Intent("fixture.bundled.consent"), PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE)
        Shadows.shadowOf(consent).setCreatorPackage(ownPkg); Shadows.shadowOf(consent).setCreatorUid(ownAi.uid)
        val bundledProvider = NativeProvider().apply { attachInfo(app, ownInfo) }
        ShadowContentResolver.registerProviderInternal(ownUri.authority, bundledProvider)

        // While bundled FIPS is starting, two transient "unavailable" replies retry until consent_required arrives.
        var starting = true
        requestReplies.addLast(Bundle().apply { putInt("version", 1); putString("status", "unavailable") })
        requestReplies.addLast(Bundle().apply { putInt("version", 1); putString("status", "unavailable") })
        requestReplies.addLast(consentBundle("bundled-ready"))
        SharedFipsTransport(app, bundled = true, bundledStarting = { starting }).use { t ->
            try {
                t.send(HttpRequest("GET", "$origin/api/v4/test"))
                fail("Expected consent after startup retry")
            } catch (e: FipsConsentRequired) {
                assertSame(consent, e.takeConsent())
            }
            assertEquals(3, requestCount)
        }

        // When bundled FIPS is stopped (not starting), unavailable fails closed immediately with zero retries.
        requestCount = 0
        starting = false
        requestReplies.clear()
        requestReplies.addLast(Bundle().apply { putInt("version", 1); putString("status", "unavailable") })
        SharedFipsTransport(app, bundled = true, bundledStarting = { starting }).use { t ->
            val err = runCatching { t.send(HttpRequest("GET", "$origin/api/v4/test")) }.exceptionOrNull()
            assertTrue(err is SharedConnectionException)
            assertEquals(ConnectionIssue.GRANT, (err as SafeConnectionIssue).connectionIssue)
            assertEquals(1, requestCount)
        }
    }
}
