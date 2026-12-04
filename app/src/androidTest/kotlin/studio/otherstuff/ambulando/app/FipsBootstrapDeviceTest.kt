package studio.otherstuff.ambulando.app

import android.content.Intent
import android.net.VpnService
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.fips.bundled.*

/** Small real-node diagnostic; no endpoint proof, account, backend mutation or socket bridge. */
@RunWith(AndroidJUnit4::class)
class FipsBootstrapDeviceTest {
    @Test fun missingMeshFailsPromptlyWithoutSocketAttempt() = kotlinx.coroutines.runBlocking {
        if (InstrumentationRegistry.getArguments().getString("fipsNoPeersExpected") != "true") return@runBlocking
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ActivityScenario.launch(MainActivity::class.java).use {
            assertNull(VpnService.prepare(context))
            try {
                context.startForegroundService(Intent(context, BundledFipsService::class.java))
                val deadline = System.currentTimeMillis()+20000
                while (FipsSharedRuntime.refresh() == null && System.currentTimeMillis()<deadline) Thread.sleep(100)
                assertNotNull(FipsSharedRuntime.refresh())
                assertFalse("This check requires the observed unavailable bootstrap", FipsMeshReadiness.connected(FipsNative.nativePeerStatus()))
                val started = System.currentTimeMillis()
                try { FipsNative.awaitMesh(); fail("A running engine with no authenticated peers must fail") }
                catch (failure: java.io.IOException) { assertTrue(failure.message.orEmpty().contains("no authenticated mesh peers")) }
                assertTrue("No-peer failure must not wait for TCP45s", System.currentTimeMillis()-started < 7000)
            } finally { context.stopService(Intent(context, BundledFipsService::class.java)) }
        }
    }
    @Test fun realNodeAuthenticatesMeshPeer() {
        if (InstrumentationRegistry.getArguments().getString("fipsBootstrap") != "true") return
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ActivityScenario.launch(MainActivity::class.java).use {
            assertNull("Approve VPN in internet regression first", VpnService.prepare(context))
            try {
                context.startForegroundService(Intent(context, BundledFipsService::class.java))
                val deadline = System.currentTimeMillis()+18000
                var connected = false
                while (!connected && System.currentTimeMillis()<deadline) {
                    Thread.sleep(1000)
                    val status = org.json.JSONObject(FipsNative.nativePeerStatus())
                    android.util.Log.i("FipsMeshProbe", status.toString())
                    val peers = status.optJSONObject("data")?.optJSONArray("peers")
                    connected = peers != null && (0 until peers.length()).any { peers.getJSONObject(it).optString("connectivity") == "connected" }
                }
                assertTrue("Embedded node must authenticate a real mesh peer", connected)
            } finally { context.stopService(Intent(context, BundledFipsService::class.java)) }
        }
    }
}
