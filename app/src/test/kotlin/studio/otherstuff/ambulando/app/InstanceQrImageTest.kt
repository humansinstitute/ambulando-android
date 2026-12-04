package studio.otherstuff.ambulando.app

import android.graphics.BitmapFactory
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import studio.otherstuff.ambulando.app.ui.onboarding.*
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.core.nostr.WireJson
import studio.otherstuff.ambulando.core.transport.InstanceConnection

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class InstanceQrImageTest {
    @get:Rule val compose = createComposeRule()
    @Test fun actualProducerPngDecodesToExactCopiedBytesAndLocalInstance() {
        listOf("dual", "fips-only", "https-only", "fips-port80").forEach { name ->
            val f = WireJson.parseToJsonElement(javaClass.getResource("/instance-connection-v1/$name.json")!!.readText()).jsonObject
            val bitmap = javaClass.getResourceAsStream("/instance-connection-v1/$name.png").use { BitmapFactory.decodeStream(it) }!!
            try {
                val decoded = decodeConnectionQr(bitmap)
                assertEquals(f.getValue("code").jsonPrimitive.content, decoded)
                assertEquals(f.getValue("payload"), InstanceConnection.parse(decoded, f.getValue("clock").jsonPrimitive.long).payload)
            } finally { bitmap.recycle() }
        }
    }
    @Test fun cameraLuminanceFramesDecodeAcrossRotationsAndRepeatedFrames() {
        val fixture = WireJson.parseToJsonElement(javaClass.getResource("/instance-connection-v1/dual.json")!!.readText()).jsonObject
        val bitmap = javaClass.getResourceAsStream("/instance-connection-v1/dual.png").use { BitmapFactory.decodeStream(it) }!!
        try {
            val width = bitmap.width; val height = bitmap.height
            val bytes = ByteArray(width * height) { index -> (bitmap.getPixel(index % width, index / width) and 255).toByte() }
            listOf(0, 90, 180, 270, 0).forEach { rotation ->
                val frame = com.journeyapps.barcodescanner.SourceData(bytes, width, height, android.graphics.ImageFormat.NV21, rotation)
                frame.cropRect = android.graphics.Rect(0, 0, width, height)
                val reader = com.google.zxing.MultiFormatReader().apply { setHints(mapOf(com.google.zxing.DecodeHintType.POSSIBLE_FORMATS to listOf(com.google.zxing.BarcodeFormat.QR_CODE))) }
                val result = com.journeyapps.barcodescanner.Decoder(reader).decode(frame.createSource())
                assertEquals(fixture.getValue("code").jsonPrimitive.content, result?.text)
            }
        } finally { bitmap.recycle() }
    }
    @Test fun cameraOptionsAreQrOnlySingleShotNoImageRetention() {
        val intent = connectionScanOptions().createScanIntent(androidx.test.core.app.ApplicationProvider.getApplicationContext())
        assertEquals("QR_CODE", intent.getStringExtra("SCAN_FORMATS"))
        assertFalse(intent.getBooleanExtra("BEEP_ENABLED", true))
        assertFalse(intent.getBooleanExtra("BARCODE_IMAGE_ENABLED", true))
        assertFalse(intent.getBooleanExtra("SCAN_ORIENTATION_LOCKED", true))
    }
    @Test fun invalidInstanceNeverConnectsAndPasteKeepsImageAndCameraFallbacks() {
        var calls = 0
        compose.setContent { AmbulandoTheme { ConnectScreen(null, null, { calls++; error("No network before valid review") }, connectInstanceQr = { _, _ -> calls++ }) { calls++ } } }
        compose.onNodeWithTag("connect.origin").performTextInput("nstack:instance:v2:abc")
        compose.onNodeWithTag("connect.check").performScrollTo().performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Invalid or unsupported instance QR. Check the source and try again.").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Import QR image").assertExists()
        compose.onNodeWithTag("connect.camera").assertExists()
        compose.runOnIdle { assertEquals(0, calls) }
    }
    private fun currentCode(): String {
        val fixture = WireJson.parseToJsonElement(javaClass.getResource("/instance-connection-v1/dual.json")!!.readText()).jsonObject
        val event = studio.otherstuff.ambulando.core.nostr.NostrKeys.sign(
            studio.otherstuff.ambulando.core.nostr.NostrEventTemplate(30383, listOf(listOf("d", "nstack-instance-connection-v1")), fixture.getValue("payload").toString()), ByteArray(32) { 1 })
        val raw = buildJsonObject {
            put("kind", event.kind); put("created_at", event.createdAt)
            put("tags", JsonArray(event.tags.map { JsonArray(it.map(::JsonPrimitive)) }))
            put("content", event.content); put("pubkey", event.pubkey); put("id", event.id); put("sig", event.sig)
        }.toString()
        return InstanceConnection.PREFIX + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(raw.toByteArray())
    }
    @Test fun dualTransportNeedsReviewAndPassesExactExplicitHttpsChoice() {
        val code = currentCode()
        val confirmations = mutableListOf<Pair<String, String>>()
        compose.setContent { AmbulandoTheme { ConnectScreen(null, null, { error("Review must be offline") }, connectInstanceQr = { text, mode -> confirmations += text to mode; error("Synthetic proof denial") }) { error("Wrong route") } } }
        compose.onNodeWithTag("connect.origin").performTextInput(code)
        compose.onNodeWithTag("connect.check").performScrollTo().performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("Verify NStack and choose workspace").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { assertTrue(confirmations.isEmpty()) }
        compose.onNodeWithText("HTTPS", useUnmergedTree = true).performScrollTo().performClick()
        compose.onNodeWithText("Verify NStack and choose workspace").performScrollTo().performClick()
        compose.waitUntil(5000) { confirmations.isNotEmpty() }
        compose.runOnIdle { assertEquals(listOf(code to "https"), confirmations) }
        compose.onNodeWithText("Synthetic proof denial").assertExists()
        compose.onNodeWithText("✓ HTTPS").assertExists()
        compose.onNodeWithText("Cancel review").performScrollTo().performClick()
        compose.onNodeWithTag("connect.origin").assertTextContains(code)
        compose.runOnIdle { assertEquals(1, confirmations.size) }
    }
    @Test fun rawOriginStillUsesDescriptorThenExplicitConnect() {
        val calls = mutableListOf<String>()
        compose.setContent { AmbulandoTheme { ConnectScreen(null, null, { address -> calls += "check:" + address; Result.success(DescriptorSummaryModel("Available", emptyList(), emptyList(), false)) }) { address -> calls += "connect:" + address } } }
        compose.onNodeWithTag("connect.origin").performTextInput("https://raw.example")
        compose.onNodeWithTag("connect.check").performScrollTo().performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithTag("connect.go").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { assertEquals(listOf("check:https://raw.example"), calls) }
        compose.onNodeWithTag("connect.go").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("check:https://raw.example", "connect:https://raw.example"), calls) }
    }

}
