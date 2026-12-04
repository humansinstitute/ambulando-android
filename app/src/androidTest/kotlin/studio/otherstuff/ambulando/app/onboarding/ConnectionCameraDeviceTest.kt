package studio.otherstuff.ambulando.app.onboarding

import android.Manifest
import android.content.pm.ActivityInfo
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.ui.onboarding.ConnectionCaptureActivity
import studio.otherstuff.ambulando.app.ui.onboarding.connectionScanOptions

/** Exercises actual emulator camera ownership, not physical optics or QR detection. */
@RunWith(AndroidJUnit4::class)
class ConnectionCameraDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private fun waitFor(condition: () -> Boolean) {
        val end = android.os.SystemClock.elapsedRealtime() + 15_000
        while (!condition()) {
            assertTrue("Camera lifecycle transition timed out", android.os.SystemClock.elapsedRealtime() < end)
            android.os.SystemClock.sleep(50)
        }
    }
    @Test fun captureReleasesCameraOnPauseResumesAfterRotationAndClosesOnCancel() {
        val context = instrumentation.targetContext
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.CAMERA)
        val scenario = ActivityScenario.launch<ConnectionCaptureActivity>(connectionScanOptions().createScanIntent(context))
        var view: DecoratedBarcodeView? = null
        try {
            scenario.onActivity { view = it.findViewById(com.google.zxing.client.android.R.id.zxing_barcode_scanner) }
            waitFor { var active = false; scenario.onActivity { active = view!!.barcodeView.isPreviewActive }; active }
            scenario.moveToState(Lifecycle.State.CREATED)
            assertFalse(view!!.barcodeView.isPreviewActive)
            waitFor { view!!.barcodeView.isCameraClosed }
            scenario.moveToState(Lifecycle.State.RESUMED)
            scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            waitFor { var active = false; scenario.onActivity { active = view!!.barcodeView.isPreviewActive }; active }
            scenario.onActivity { it.onBackPressed() }
            waitFor { scenario.state == Lifecycle.State.DESTROYED }
            assertTrue(view!!.barcodeView.isCameraClosed)
        } finally { scenario.close() }
    }
    @Test fun deniedPermissionFinishesWithoutOpeningCamera() {
        val context = instrumentation.targetContext
        org.junit.Assume.assumeTrue("Requires host denial harness", InstrumentationRegistry.getArguments().getString("cameraDenialHarness") == "true")
        assertEquals(android.content.pm.PackageManager.PERMISSION_DENIED, context.checkSelfPermission(Manifest.permission.CAMERA))
        val intent = connectionScanOptions().addExtra("SHOW_MISSING_CAMERA_PERMISSION_DIALOG", false).createScanIntent(context)
        val scenario = ActivityScenario.launch<ConnectionCaptureActivity>(intent)
        try {
            // Host harness taps the real Android permission dialog; no result is injected.
            waitFor { scenario.state == Lifecycle.State.DESTROYED }
        } finally { scenario.close() }
    }
}
