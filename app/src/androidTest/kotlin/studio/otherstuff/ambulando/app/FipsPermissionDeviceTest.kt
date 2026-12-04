package studio.otherstuff.ambulando.app

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.os.*
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.fips.bundled.*
import studio.otherstuff.ambulando.core.nostr.NostrKeys

/** Real private provider/certificate/UI/persistence; intentionally makes no backend reachability claim. */
@RunWith(AndroidJUnit4::class)
class FipsPermissionDeviceTest {
    @Test fun rememberedEndpointPermissionAndExplicitRevoke() {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("fipsPermissionPhase") ?: return
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val peer = NostrKeys.npub("79be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798")!!
        val endpoint = FipsSharedEndpoint.parse("http://$peer.fips:43110", peer)
        val caller = FipsSharedAccess.authenticate(context, Process.myUid(), context.packageName)!!.copy(identityNpub = peer)
        args.getString("expectedCertificate")?.let { assertEquals(it, caller.certificate) }
        val permissions = FipsRememberedPermissions(context)
        val uri = Uri.parse("content://${context.packageName}.fips.bundled")
        val callback = Messenger(Handler(Looper.getMainLooper()) { true })
        fun request(identity: String = peer, target: FipsSharedEndpoint = endpoint): Bundle = context.contentResolver.call(uri, "request", null, Bundle().apply {
            putInt("version", 1); putString("identityNpub", identity); putString("endpoint", target.endpoint)
            putString("peerNpub", target.peerNpub); putString("purpose", "nstack"); putParcelable("callback", callback)
        })!!
        ActivityScenario.launch(MainActivity::class.java).use {
            assertNull("Approve OS VPN permission using internet regression first", VpnService.prepare(context))
            try {
                context.startForegroundService(Intent(context, BundledFipsService::class.java))
                val deadline = System.currentTimeMillis()+20000
                while (FipsSharedRuntime.refresh() == null && System.currentTimeMillis()<deadline) Thread.sleep(100)
                assertNotNull(FipsSharedRuntime.refresh())
                if (phase == "remember") {
                    assertFalse(permissions.allows(caller, endpoint))
                    val response = request()
                    assertEquals("consent_required", response.getString("status"))
                    @Suppress("DEPRECATION") val pending = response.getParcelable<PendingIntent>("consentIntent")!!
                    instrumentation.runOnMainSync { pending.send() }
                    val promptDeadline = System.currentTimeMillis()+5000
                    var clicked = false
                    while (!clicked && System.currentTimeMillis()<promptDeadline) {
                        val buttons = instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText("Always allow").orEmpty()
                        if (buttons.isNotEmpty()) {
                            val bitmap = instrumentation.uiAutomation.takeScreenshot()
                            java.io.FileOutputStream(java.io.File(context.getExternalFilesDir(null), "fips-permission.png")).use { stream ->
                                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, stream)
                            }
                            bitmap.recycle()
                        }
                        clicked = buttons.any { it.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                        if (!clicked) Thread.sleep(100)
                    }
                    assertTrue("Always allow must be available for this exact identity/certificate", clicked)
                    val saveDeadline = System.currentTimeMillis()+3000
                    while (!permissions.allows(caller, endpoint) && System.currentTimeMillis()<saveDeadline) Thread.sleep(100)
                    assertTrue(permissions.allows(caller, endpoint))
                } else {
                    assertTrue("Actual prior-process permission must persist", permissions.allows(caller, endpoint))
                    assertEquals("ready", request().getString("status"))
                    assertEquals("consent_required", request(identity = "").getString("status"))
                    val other = FipsSharedEndpoint.parse("http://$peer.fips:43111", peer)
                    assertEquals("consent_required", request(target = other).getString("status"))
                    // Lock closes live leases but preserves only the remembered decision.
                    instrumentation.uiAutomation.executeShellCommand("input keyevent 223").close()
                    Thread.sleep(300)
                    assertNull(FipsSharedRuntime.refresh())
                    instrumentation.uiAutomation.executeShellCommand("input keyevent 224").close()
                    instrumentation.uiAutomation.executeShellCommand("wm dismiss-keyguard").close()
                    Thread.sleep(300)
                    assertNotNull(FipsSharedRuntime.refresh())
                    val live = request()
                    assertEquals("ready", live.getString("status"))
                    permissions.revoke(permissions.all().single { it.matches(caller, endpoint) })
                    FipsSharedAccess.policy.revokeEndpoint(caller, endpoint)
                    assertNull(FipsSharedAccess.policy.check(live.getString("requestId")!!, caller))
                    assertEquals("consent_required", request().getString("status"))
                    assertFalse(FipsRememberedPermissions(context).allows(caller, endpoint))
                }
                android.util.Log.i("FipsPermissionProbe", "$phase PASS certificate=${caller.certificate}")
            } finally { context.stopService(Intent(context, BundledFipsService::class.java)) }
        }
    }
}
