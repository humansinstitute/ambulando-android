package studio.otherstuff.ambulando.app

import android.content.Intent
import android.net.VpnService
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.fips.bundled.BundledFipsService
import java.net.InetAddress
import java.net.URL

/** Opt-in real networking regression on an owned emulator, never a user's installation. */
@RunWith(AndroidJUnit4::class)
class FipsInternetDeviceTest {
    @Test fun ordinaryInternetSurvivesBundledVpn() {
        val arguments = InstrumentationRegistry.getArguments()
        if (arguments.getString("fipsInternet") != "true") return
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        fun internet(stage: String) {
            val start = System.currentTimeMillis()
            val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
            android.util.Log.i("FipsInternetProbe", "$stage active=${cm.activeNetwork} status=${BundledFipsService.status}")
            cm.allNetworks.forEach { network -> android.util.Log.i("FipsInternetProbe", "$stage $network ${cm.getNetworkCapabilities(network)} ${cm.getLinkProperties(network)}") }
            assertTrue("$stage DNS", InetAddress.getAllByName("example.com").isNotEmpty())
            val connection = URL("https://example.com/").openConnection() as javax.net.ssl.HttpsURLConnection
            connection.connectTimeout = 8000
            connection.readTimeout = 8000
            try { assertEquals("$stage HTTPS", 200, connection.responseCode) }
            finally { connection.disconnect() }
            android.util.Log.i("FipsInternetProbe", "$stage DNS/HTTPS PASS ${System.currentTimeMillis()-start}ms")
            if (arguments.getString("separateInternetProbe") == "true") {
                val token = "$stage-${android.os.SystemClock.elapsedRealtime()}"
                instrumentation.uiAutomation.executeShellCommand("am start -n studio.otherstuff.fipsinternetprobe/.InternetProbe --es stage $token").close()
                val deadline = System.currentTimeMillis()+12000
                var result = ""
                while (!result.contains("$token PASS") && !result.contains("$token FAIL") && System.currentTimeMillis()<deadline) {
                    Thread.sleep(100)
                    result = instrumentation.uiAutomation.executeShellCommand("logcat -d -s SeparateInternetProbe:I *:S").use { descriptor ->
                        java.io.FileInputStream(descriptor.fileDescriptor).bufferedReader().readText()
                    }
                }
                assertTrue("Separate app internet must pass at $stage: $result", result.contains("$token PASS"))
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            internet("before")
            VpnService.prepare(context)?.let { permission ->
                scenario.onActivity { it.startActivityForResult(permission, 901) }
                val deadline = System.currentTimeMillis() + 5000
                while (VpnService.prepare(context) != null && System.currentTimeMillis() < deadline) {
                    instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText("OK")
                        .orEmpty().forEach { it.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                    Thread.sleep(100)
                }
            }
            assertNull(VpnService.prepare(context))
            try {
                context.startForegroundService(Intent(context, BundledFipsService::class.java))
                internet("startup")
                Thread.sleep(3000)
                internet("running")
                Thread.sleep(5000)
                internet("settled")
                val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
                cm.allNetworks.filter { cm.getNetworkCapabilities(it)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true }.forEach {
                    val links = cm.getLinkProperties(it)!!
                    assertTrue("VPN must not capture public DNS", links.dnsServers.isEmpty())
                    assertFalse("VPN must not install default routes", links.routes.any { route -> route.destination.prefixLength == 0 })
                }
                if (arguments.getString("fipsNetworkSwitch") == "true") {
                    instrumentation.uiAutomation.executeShellCommand("svc wifi disable").close()
                    Thread.sleep(2000)
                    internet("wifi-to-mobile")
                    instrumentation.uiAutomation.executeShellCommand("svc wifi enable").close()
                    Thread.sleep(3000)
                    internet("mobile-to-wifi")
                }
            } finally {
                if (arguments.getString("fipsNetworkSwitch") == "true") instrumentation.uiAutomation.executeShellCommand("svc wifi enable").close()
                context.stopService(Intent(context, BundledFipsService::class.java))
                Thread.sleep(500)
            }
            internet("stopped")
        }
    }
}
