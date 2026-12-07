package studio.otherstuff.ambulando.app.fips

import kotlinx.coroutines.launch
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
    val scope = rememberCoroutineScope()
    var shared by remember(origin) { mutableStateOf(origin?.let { FipsRouteSelection.shared(context, it) } ?: false) }
    var status by remember { mutableStateOf(BundledFipsService.status) }
    val start = {
        context.startForegroundService(Intent(context, BundledFipsService::class.java))
        status = "Starting FIPS…"
    }
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) start() else status = "VPN permission declined. No connection was opened."
    }
    Column {
        Text("FIPS connections")
        val remembered = remember { studio.otherstuff.ambulando.app.fips.bundled.FipsRememberedPermissions(context) }
        var permissions by remember { mutableStateOf(remembered.all()) }
        val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
        DisposableEffect(owner) {
            val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) permissions = remembered.all()
            }
            owner.lifecycle.addObserver(observer)
            onDispose { owner.lifecycle.removeObserver(observer) }
        }
        if (permissions.isEmpty()) Text("No remembered endpoint permissions.")
        permissions.forEach { permission ->
            Text("${permission.endpoint}\nIdentity: ${permission.identityNpub}\nApp: ${permission.packageName}\nCertificate: ${permission.certificate}\nPurpose: NStack")
            PrimaryButton("Revoke endpoint permission", onClick = {
                remembered.revoke(permission)
                // A remembered decision is separate from a live lease; close every matching live request.
                val caller = studio.otherstuff.ambulando.app.fips.bundled.FipsSharedCaller(android.os.Process.myUid(), permission.packageName, permission.certificate, permission.identityNpub)
                val endpoint = studio.otherstuff.ambulando.app.fips.bundled.FipsSharedEndpoint.parse(permission.endpoint, permission.peerNpub)
                studio.otherstuff.ambulando.app.fips.bundled.FipsSharedAccess.policy.revokeEndpoint(caller, endpoint)
                permissions = remembered.all()
            })
        }
        Text("FIPS connects directly to a peer host. Android permits one VPN at a time; starting Ambulando’s VPN may replace another VPN. Only Ambulando traffic uses its mesh routes.")
        if (origin != null) {
            PrimaryButton(if (shared) "Use bundled FIPS instead" else "Use shared Nostr Browser instead", onClick = {
                shared = !shared
                FipsRouteSelection.select(context, origin, shared)
            })
            Text(if (shared) "Selected: shared Nostr Browser (requires its running trusted provider)." else "Selected: bundled FIPS (Browser is not required).")
        }
        PrimaryButton("Export FIPS diagnostics", onClick = {
            scope.launch {
                val report = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    studio.otherstuff.ambulando.app.fips.bundled.FipsDiagnostics.report(context, shared)
                }
                runCatching { studio.otherstuff.ambulando.app.fips.bundled.FipsDiagnostics.share(context, report) }
                    .onFailure { status = "No sharing app available for FIPS diagnostics." }
            }
        })
        Text("After Verify fails, export before stopping FIPS. The report contains bounded connection stages and counters, without keys, tokens, content or peer addresses.")
        if (!shared) {
            PrimaryButton("Start bundled FIPS", onClick = {
                try {
                    val intent = VpnService.prepare(context)
                    if (intent != null) consent.launch(intent) else start()
                } catch (_: Exception) { status = "FIPS could not start. Return to this screen and retry." }
            })
            PrimaryButton("Check FIPS status", onClick = {
                scope.launch {
                    status = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        val peers = runCatching { studio.otherstuff.ambulando.app.fips.bundled.FipsNative.nativePeerStatus() }.getOrDefault("")
                        if (studio.otherstuff.ambulando.app.fips.bundled.FipsMeshReadiness.connected(peers))
                            "Authenticated mesh peer connected. Verify the selected NStack separately."
                        else "${BundledFipsService.status} No authenticated mesh peers yet; verify the selected NStack to start peer discovery."
                    }
                }
            })
            PrimaryButton("Stop bundled FIPS", onClick = {
                context.stopService(Intent(context, BundledFipsService::class.java))
                status = "Bundled FIPS stopped. Active peer connections are revoked."
            })
            Text(status)
        }
    }
}
