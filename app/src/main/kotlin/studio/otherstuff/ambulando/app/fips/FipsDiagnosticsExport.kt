package studio.otherstuff.ambulando.app.fips

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import studio.otherstuff.ambulando.app.BuildConfig
import studio.otherstuff.ambulando.app.fips.bundled.FipsDiagnostics
import studio.otherstuff.ambulando.app.ui.theme.PrimaryButton

/** Installed build, so a missing export can be told apart from an app that was never updated. */
internal fun installedBuildLabel() = "Installed build ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"

/** One-tap redacted FIPS report. Usable beside a connection failure, before any workspace exists. */
@Composable fun FipsDiagnosticsExport(origin: String?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var failure by remember { mutableStateOf<String?>(null) }
    Column {
        PrimaryButton("Export FIPS diagnostics", modifier = Modifier.testTag("fips.export"), onClick = {
            scope.launch {
                failure = null
                val shared = origin?.let { FipsRouteSelection.shared(context, it) } ?: false
                runCatching {
                    val report = withContext(Dispatchers.IO) { FipsDiagnostics.report(context, shared) }
                    FipsDiagnostics.share(context, report)
                }.onFailure { failure = "Diagnostics could not be shared. Check that a sharing app is available." }
            }
        })
        Text(installedBuildLabel(), modifier = Modifier.testTag("fips.build"))
        failure?.let { Text(it) }
    }
}
