package studio.otherstuff.ambulando.app

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.fips.FipsConsentRequired
import studio.otherstuff.ambulando.app.fips.bundled.*
import studio.otherstuff.ambulando.app.ui.onboarding.ConnectScreen
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.nostr.*
import studio.otherstuff.ambulando.core.transport.*
import java.util.concurrent.atomic.AtomicInteger

/** Actual Compose/OS/provider journey with a synthetic read-only proof callback, never mesh success evidence. */
@RunWith(AndroidJUnit4::class)
class FipsConnectionUiDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    @Test fun approvalAutomaticallyContinuesOnlyAfterProviderCheck() {
        if (InstrumentationRegistry.getArguments().getString("fipsConnectionUi") != "true") return
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val payload = WireJson.parseToJsonElement(instrumentation.context.assets.open("instance-connection-v1/fips-only.json").bufferedReader().use { it.readText() }).jsonObject.getValue("payload")
        val event = NostrKeys.sign(NostrEventTemplate(30383, listOf(listOf("d", "nstack-instance-connection-v1")), payload.toString()), ByteArray(32) { 1 })
        val wire = buildJsonObject {
            put("kind", event.kind); put("created_at", event.createdAt)
            put("tags", JsonArray(event.tags.map { JsonArray(it.map(::JsonPrimitive)) })); put("content", event.content)
            put("pubkey", event.pubkey); put("id", event.id); put("sig", event.sig)
        }
        val code = InstanceConnection.PREFIX + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(wire.toString().toByteArray())
        val instance = InstanceConnection.parse(code)
        val origin = instance.origin("fips")
        val peer = FipsUrlPolicy.endpoint(origin.url)!!.peerNpub
        val endpoint = FipsSharedEndpoint.parse(origin.url, peer)
        val signer = NostrKeys.npub(event.pubkey)!!
        val caller = FipsSharedAccess.authenticate(context, android.os.Process.myUid(), context.packageName)!!.copy(identityNpub = signer)
        var requestId: String? = null
        val calls = AtomicInteger()
        val verified = mutableStateOf(false)
        try {
            compose.activity.setContent { AmbulandoTheme {
                if (verified.value) Text("Fixture provider verification completed")
                else ConnectScreen(signer, null, { error("Wrong descriptor route") }, connectInstanceQr = { text, mode ->
                    assertEquals(code, text); assertEquals("fips", mode)
                    if (calls.incrementAndGet() == 1) {
                        val request = FipsSharedAccess.policy.request(caller, endpoint)!!
                        requestId = request.id
                        val pending = PendingIntent.getActivity(context, 0, Intent(context, FipsSharedConsentActivity::class.java).apply {
                            data = Uri.parse("fips-shared-consent:${request.id}")
                        }, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
                        throw FipsConsentRequired({ resumed -> if (resumed()) pending else null }, { FipsSharedAccess.policy.release(request.id) })
                    }
                    assertEquals("ready", FipsSharedAccess.policy.check(requestId!!, caller)?.state)
                    verified.value = true
                }) { error("Wrong origin route") }
            } }
            compose.onNodeWithTag("connect.origin").performTextInput(code)
            // The code is parsed on paste into one confirmation card; the code's preferred FIPS route is shown, not asked.
            compose.waitUntil(5000) { compose.onAllNodesWithTag("connect.review").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("connect.route").assertTextContains("Connecting over FIPS", substring = true)
            compose.onNodeWithText("Start bundled FIPS").assertDoesNotExist()
            compose.onNodeWithText("Check FIPS status").assertDoesNotExist()
            compose.onNodeWithTag("connect.continue").performScrollTo()
            instrumentation.uiAutomation.takeScreenshot().also { bitmap ->
                java.io.FileOutputStream(java.io.File(context.getExternalFilesDir(null), "fips-review.png")).use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
            compose.onNodeWithTag("connect.continue").performClick()
            val deadline = System.currentTimeMillis()+25000
            var allowed = false
            while (!allowed && System.currentTimeMillis()<deadline) {
                compose.mainClock.advanceTimeBy(100)
                instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText("OK").orEmpty()
                    .forEach { it.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                allowed = instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText("Allow once").orEmpty()
                    .any { it.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                if (!allowed) Thread.sleep(100)
            }
            if (!allowed) compose.onRoot().printToLog("FipsUiProbe")
            assertTrue("Automatic startup must open exact endpoint approval: calls=${calls.get()} status=${BundledFipsService.status}", allowed)
            compose.waitUntil(10000) { verified.value }
            assertEquals("No manual check/confirm after native approval", 2, calls.get())
        } finally {
            requestId?.let { FipsSharedAccess.policy.release(it) }
            context.stopService(Intent(context, BundledFipsService::class.java))
        }
    }
}
