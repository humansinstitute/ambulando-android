package studio.otherstuff.ambulando.app

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import studio.otherstuff.ambulando.app.ui.nav.LocalAppServices
import studio.otherstuff.ambulando.app.ui.shell.HostTopBar
import studio.otherstuff.ambulando.app.ui.shell.LocalRouteExit
import studio.otherstuff.ambulando.core.surfaces.*

/** The runtime sync for the active connection/workspace, rebuilt whenever its authority changes. */
internal class RuntimeSyncHandle(val sync: NappletRuntimeSync, val authority: JsonObject, val authorityKey: String)

/** One construction of the runtime sync, shared by the Apps launcher and a v3 File opened from anywhere. Null while authority is unavailable. */
@Composable internal fun rememberNappletRuntimeSync(model: AppModel): RuntimeSyncHandle? {
    val c = model.connection ?: return null; val w = model.workspace ?: return null
    val services = LocalAppServices.current; val boundary = model.activeBoundaryId
    val authority = runCatching { NappletRuntimeContext.create(c, w) }.getOrNull() ?: return null
    val authorityKey = GenericJson.canonical(authority)
    val sync = remember(boundary, authorityKey, services.unlocked) { NappletRuntimeSync(model.sync, c, w) {
        model.activeBoundaryId == boundary && model.connection?.id == c.id && model.workspace?.id == w.id && services.unlocked && model.identityState is studio.otherstuff.ambulando.core.crypto.IdentityState.Unlocked && model.identityState?.npub == c.signerNpub && model.workspace?.accessRemoved == false && runCatching { NappletRuntimeContext.create(requireNotNull(model.connection), requireNotNull(model.workspace)) == authority }.getOrDefault(false)
    } }
    DisposableEffect(sync) { onDispose { sync.clear() } }
    return RuntimeSyncHandle(sync, authority, authorityKey)
}

/**
 * A v3 napplet File opened by route (Files, channel artefacts, chat mentions). It runs in the same full-screen [NappletRuntimeHost] as an
 * app launched from Apps, but only when this exact File is the installed bundle: opening a File never installs it or widens access.
 */
@Composable internal fun NappletRuntimeFileHost(model: AppModel, file: studio.otherstuff.ambulando.core.transport.FileRecord, manifest: JsonObject) {
    val exit = LocalRouteExit.current
    val handle = rememberNappletRuntimeSync(model)
    val napplet = NappletRuntimeProtocol.text(manifest, "napplet_id")
    if (handle == null) { RuntimeFileNotice(file.displayName, "Reconnect to open this app.", exit); return }
    val sync = handle.sync
    val state by sync.state.collectAsState()
    var checked by remember(handle.authorityKey, file.id) { mutableStateOf(false) }
    var failed by remember(handle.authorityKey, file.id) { mutableStateOf(false) }
    LaunchedEffect(sync, file.id) {
        try { sync.refresh() } catch (e: CancellationException) { throw e } catch (_: Exception) { failed = true } finally { checked = true }
    }
    val installed = state.installations.firstOrNull { it.id == napplet && NappletRuntimeProtocol.text(it.bundle, "file_id") == file.id }
    when {
        installed != null -> key(model.activeBoundaryId, handle.authorityKey, installed.id) { NappletRuntimeHost(model, sync, installed.id) { exit?.invoke() } }
        !checked -> RuntimeFileNotice(file.displayName, "Opening…", exit)
        failed -> RuntimeFileNotice(file.displayName, "Workspace apps could not be checked. Close and reopen to retry.", exit)
        else -> RuntimeFileNotice(file.displayName, "This file is a workspace app that is not installed from this file. Install it from Apps ▸ Manage apps to open it.", exit)
    }
}

@Composable private fun RuntimeFileNotice(title: String, message: String, exit: (() -> Unit)?) {
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        HostTopBar(title, onBack = { exit?.invoke() }, backTag = "runtimefile.close", menuTag = "runtimefile.menu", showMenu = false, actions = emptyList())
        Text(message, Modifier.padding(16.dp).testTag("runtimefile.notice"))
    }
}
