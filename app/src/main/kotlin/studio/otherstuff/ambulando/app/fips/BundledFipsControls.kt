package studio.otherstuff.ambulando.app.fips

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import studio.otherstuff.ambulando.app.fips.bundled.BundledFipsService
import studio.otherstuff.ambulando.app.ui.theme.PrimaryButton

/** Starting the app-owned VPN is always a foreground user action, separate from endpoint consent. */
@Composable fun BundledFipsControls(origin: String? = null) {
    if (android.os.Build.VERSION.SDK_INT < 30) {
        Text("Direct FIPS connections require Android 11 or newer. HTTPS connections remain available.")
        return
    }
    val context = LocalContext.current
    var shared by remember(origin) { mutableStateOf(origin?.let { FipsRouteSelection.shared(context, it) } ?: false) }
    var status by remember { mutableStateOf(BundledFipsService.status) }
    val start = {
        context.startForegroundService(Intent(context, BundledFipsService::class.java))
        status = "Starting FIPS. Check the service again when the VPN is ready."
    }
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) start() else status = "VPN permission declined. No connection was opened."
    }
    Column {
        Text("FIPS connects directly to a peer host. Android permits one VPN at a time; starting Ambulando’s VPN may replace another VPN. Only Ambulando traffic uses its mesh routes.")
        if (origin != null) {
            PrimaryButton(if (shared) "Use bundled FIPS instead" else "Use shared Nostr Browser instead", onClick = {
                shared = !shared
                FipsRouteSelection.select(context, origin, shared)
            })
            Text(if (shared) "Selected: shared Nostr Browser (requires its running trusted provider)." else "Selected: bundled FIPS (Browser is not required).")
        }
        if (!shared) {
            PrimaryButton("Start bundled FIPS", onClick = {
                try {
                    val intent = VpnService.prepare(context)
                    if (intent != null) consent.launch(intent) else start()
                } catch (_: Exception) { status = "FIPS could not start. Return to this screen and retry." }
            })
            PrimaryButton("Check FIPS status", onClick = { status = BundledFipsService.status })
            PrimaryButton("Stop bundled FIPS", onClick = {
                context.stopService(Intent(context, BundledFipsService::class.java))
                status = "Bundled FIPS stopped. Active peer connections are revoked."
            })
            Text(status)
        }
    }
}
