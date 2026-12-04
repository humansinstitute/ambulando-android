package studio.otherstuff.ambulando.app

import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.fips.SharedFipsTransport
import studio.otherstuff.ambulando.app.fips.FipsConsentRequired
import studio.otherstuff.ambulando.app.fips.bundled.BundledFipsService
import studio.otherstuff.ambulando.core.transport.*

/** Opt-in on an isolated emulator; test origin is supplied from authorized public configuration. */
@RunWith(AndroidJUnit4::class)
class BundledFipsDeviceTest {
    @Test fun bundledRuntimeConsentHttpAndRevocationWithoutBrowser() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val originText = args.getString("fipsOrigin") ?: return@runBlocking
        val origin = TowerOrigin(originText)
        check(origin.isFips)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertTrue("Browser must be absent in this fixture", runCatching { context.packageManager.getPackageInfo("com.wingmanbefree.wingman_app", 0) }.isFailure)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            VpnService.prepare(context)?.let { permission ->
                scenario.onActivity { activity -> activity.startActivityForResult(permission, 901) }
                var approved = false
                val permissionDeadline = System.currentTimeMillis() + 5000
                while (!approved && System.currentTimeMillis() < permissionDeadline) {
                    approved = instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText("OK")
                        .orEmpty().any { it.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                    if (!approved) Thread.sleep(100)
                }
                assertTrue("Android VPN permission dialog must be approved", approved)
            }
            assertNull("Android must retain the actual VPN approval", VpnService.prepare(context))
            context.startForegroundService(Intent(context, BundledFipsService::class.java))
            val transport = SharedFipsTransport(context, bundled = true)
            try {
                val request = HttpRequest("GET", origin.url("/.well-known/nstack.json"))
                var consent: FipsConsentRequired? = null
                val deadline = System.currentTimeMillis() + 20_000
                while (System.currentTimeMillis() < deadline && consent == null) {
                    try { transport.send(request); fail("Endpoint must require consent") }
                    catch (e: FipsConsentRequired) { consent = e }
                    catch (_: java.io.IOException) { Thread.sleep(250) }
                }
                assertNotNull("Bundled VPN must become ready: ${BundledFipsService.status}", consent)
                val pending = consent!!.takeConsent { true }!!
                instrumentation.runOnMainSync { pending.send() }
                var allowed = false
                val promptDeadline = System.currentTimeMillis() + 5000
                while (!allowed && System.currentTimeMillis() < promptDeadline) {
                    val root = instrumentation.uiAutomation.rootInActiveWindow
                    val buttons = root?.findAccessibilityNodeInfosByText("Allow once").orEmpty()
                    allowed = buttons.any { it.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                    if (!allowed) Thread.sleep(100)
                }
                assertTrue("Exact peer consent dialog must appear", allowed)
                Thread.sleep(250)
                android.util.Log.i("FipsMeshProbe", studio.otherstuff.ambulando.app.fips.bundled.FipsNative.nativePeerStatus())
                val response = try { transport.send(request) } finally {
                    android.util.Log.i("FipsMeshProbe", studio.otherstuff.ambulando.app.fips.bundled.FipsNative.nativePeerStatus())
                }
                assertEquals(200, response.status)
                val descriptor = NStackDescriptor.parse(response.body, origin)
                assertNotNull(descriptor.stack?.towerNpub)
                val secret = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
                try {
                    val signer = studio.otherstuff.ambulando.core.nostr.EventSigner { template ->
                        studio.otherstuff.ambulando.core.nostr.NostrKeys.sign(template, secret)
                    }
                    val client = TowerClient(origin, transport, signer)
                    val discovery = client.exchange("GET", TowerAPI.WORKSPACES_PATH, null, null)
                    assertEquals("Real endpoint must accept exact-URL NIP-98 for disposable identity", 200, discovery.status)
                } finally { secret.fill(0) }

                val (head, chunks) = transport.open(request)
                try {
                    assertEquals(200, head.status)
                    val bytes = java.io.ByteArrayOutputStream()
                    while (true) {
                        val chunk = chunks.next() ?: break
                        bytes.write(chunk)
                        check(bytes.size() <= 262144)
                    }
                    NStackDescriptor.parse(bytes.toByteArray(), origin)
                } finally { chunks.cancel() }
                transport.releaseAll()
                try { transport.send(request); fail("Release must require fresh endpoint approval") }
                catch (_: FipsConsentRequired) {}
                context.stopService(Intent(context, BundledFipsService::class.java))
                Thread.sleep(300)
                try { transport.send(request); fail("Stopped VPN must fail closed") }
                catch (_: java.io.IOException) {}
            } finally {
                transport.close()
                context.stopService(Intent(context, BundledFipsService::class.java))
            }
        }
    }
}
