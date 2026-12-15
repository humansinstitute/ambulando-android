package studio.otherstuff.ambulando.app

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout
import studio.otherstuff.ambulando.core.surfaces.NappletBridgeError
import studio.otherstuff.ambulando.core.surfaces.NappletMedia
import studio.otherstuff.ambulando.core.surfaces.NappletMediaBinding

/**
 * Host-owned player for a runtime 4 `present`. It sits outside the napplet's WebView and owns the bytes; the frame only
 * learns the outcome: closed after playback started, cancelled before, or error with a contract code.
 */
@Composable internal fun NappletPlayer(binding: NappletMediaBinding, load: suspend () -> NappletMedia, recheck: suspend () -> Unit,
                                       finish: (state: String, code: String?) -> Unit) {
    var media by remember(binding) { mutableStateOf<NappletMedia?>(null) }
    var started by remember(binding) { mutableStateOf(false) }
    val done = rememberUpdatedState(finish)
    LaunchedEffect(binding) {
        try { media = withTimeout(10 * 60 * 1000L) { load() } }
        catch (_: kotlinx.coroutines.TimeoutCancellationException) { done.value("error", "timeout") }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { done.value("error", (e as? NappletBridgeError)?.code ?: "unavailable") }
    }
    // While open, recheck metadata every 20 s and on resume. Only a definite denial, removal or change revokes;
    // a transient network failure keeps playing.
    var resumed by remember(binding) { mutableIntStateOf(0) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, e -> if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) resumed++ }
        lifecycle.addObserver(observer); onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(binding, media != null, resumed) {
        if (media == null) return@LaunchedEffect
        while (true) {
            try { recheck() }
            catch (e: CancellationException) { throw e }
            catch (e: NappletBridgeError) { if (e.code != "offline") { done.value("revoked", null); return@LaunchedEffect } }
            catch (_: Exception) {}
            kotlinx.coroutines.delay(20_000)
        }
    }
    fun close() = done.value(if (started) "closed" else "cancelled", null)
    Dialog(onDismissRequest = ::close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxWidth().padding(12.dp).testTag("napplet.player"), shape = MaterialTheme.shapes.large) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Ambulando player", style = MaterialTheme.typography.titleMedium)
                Text("Private original played by Ambulando. The app that opened it cannot see or copy it.", style = MaterialTheme.typography.bodySmall)
                val loaded = media
                if (loaded == null) {
                    Text("Checking access and loading the original…")
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    TextButton(onClick = ::close, modifier = Modifier.testTag("napplet.player.cancel")) { Text("Cancel") }
                } else OriginalPlayback(loaded.bytes, onStarted = { started = true }, onFailed = { done.value("error", "unsupported") }, close = ::close)
            }
        }
    }
}
