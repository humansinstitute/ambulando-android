package studio.otherstuff.ambulando.app

import android.content.Intent
import android.net.VpnService
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.fips.*
import studio.otherstuff.ambulando.app.fips.bundled.*
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.transport.*

/** Opt-in real peer/nonce proof. No workspace or account mutation. */
@RunWith(AndroidJUnit4::class)
class FipsLiveRendezvousDeviceTest {
    @Test fun selectedPeerReturnsFreshServiceProofWithOrdinaryInternet() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val origin = args.getString("liveFipsOrigin") ?: return@runBlocking
        val expectedService = requireNotNull(args.getString("liveServiceNpub"))
        val context = instrumentation.targetContext
        val signer = NostrKeys.npub(NostrKeys.publicKeyHex(ByteArray(32) { 1 }))
        fun click(text: String) {
            val deadline = System.currentTimeMillis() + 7_000
            while (System.currentTimeMillis() < deadline) {
                val nodes = instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(text).orEmpty()
                if (nodes.any { it.performAction(AccessibilityNodeInfo.ACTION_CLICK) }) return
                Thread.sleep(100)
            }
            error("Missing consent button: $text")
        }
        fun internet(stage: String) {
            assertTrue(java.net.InetAddress.getAllByName("example.com").isNotEmpty())
            val c = java.net.URL("https://example.com/").openConnection() as javax.net.ssl.HttpsURLConnection
            c.connectTimeout = 8_000; c.readTimeout = 8_000
            try { assertEquals(200, c.responseCode) } finally { c.disconnect() }
            android.util.Log.i("FipsLiveProof", "$stage app DNS/HTTPS PASS")
        }
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            internet("before")
            VpnService.prepare(context)?.let { permission ->
                activity.onActivity { it.startActivityForResult(permission, 901) }; click("OK")
            }
            assertNull(VpnService.prepare(context))
            val transport = SharedFipsTransport(context, bundled = true, identityNpub = { signer })
            try {
                context.startForegroundService(Intent(context, BundledFipsService::class.java))
                withTimeout(20_000) { while (FipsSharedRuntime.refresh() == null) delay(100) }
                val client = TowerClient(TowerOrigin(origin), transport, null)
                suspend fun approved(block: suspend () -> ByteArray): ByteArray = try { block() }
                catch (consent: FipsConsentRequired) {
                    requireNotNull(consent.takeConsent()).send(); click("Allow once"); block()
                }
                val started = System.currentTimeMillis()
                val descriptor = WireJson.parseToJsonElement(approved { client.getPublic(TowerClient.DESCRIPTOR_PATH) }.decodeToString()).jsonObject
                assertEquals(expectedService, descriptor.getValue("stack").jsonObject.getValue("tower_npub").jsonPrimitive.content)
                val nonce = Hex.encode(ByteArray(32).also { java.security.SecureRandom().nextBytes(it) })
                val path = "/api/v4/installation/identity-proof"
                val query = listOf("nonce" to nonce)
                val raw = WireJson.parseToJsonElement(client.getPublic(path, query).decodeToString()).jsonObject.getValue("proof")
                val proof = WireJson.decodeFromString<NostrEvent>(raw.toString())
                assertTrue(SignatureVerifier.verify(proof))
                assertEquals(30384, proof.kind)
                assertEquals(listOf(listOf("d", "nstack-connection-challenge-v1")), proof.tags)
                assertEquals(expectedService, NostrKeys.npub(proof.pubkey))
                val payload = WireJson.parseToJsonElement(proof.content).jsonObject
                assertEquals(nonce, payload.getValue("nonce").jsonPrimitive.content)
                assertEquals(client.origin.url(path, query), payload.getValue("request_url").jsonPrimitive.content)
                assertEquals(expectedService, payload.getValue("service_npub").jsonPrimitive.content)
                val now = System.currentTimeMillis()/1000
                assertTrue(proof.createdAt in (now-60)..(now+5))
                assertTrue(payload.getValue("expires_at").jsonPrimitive.long in (now+1)..(now+60))
                android.util.Log.i("FipsLiveProof", "PASS actual guarded descriptor and nonce-bound signed service proof in ${System.currentTimeMillis()-started}ms")
                internet("mesh-connected")
            } finally {
                transport.close(); context.stopService(Intent(context, BundledFipsService::class.java))
                delay(500)
            }
            internet("stopped")
        }
    }
}
