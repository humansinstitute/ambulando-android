package studio.otherstuff.ambulando.app

import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.io.File
import okhttp3.HttpUrl.Companion.toHttpUrl
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.TowerError
import kotlinx.coroutines.*
import studio.otherstuff.ambulando.app.security.*
import studio.otherstuff.ambulando.core.crypto.IdentityState
import studio.otherstuff.ambulando.core.e1.*
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.transport.ChannelRecord

// Public routing for the isolated pilot. The application npub is the web pilot's namespace.
private const val ORIGIN = "https://mild-jam-gate.rick.runwingman.com"
private const val APP = "npub1dkpn5rdxj54ns7jnml8yqrhwu43z6q8qmazr66zl0s0c9jz3638s9ujwwg"

/** Ordinary onboarding must never connect directly to the encrypted pilot. */
internal class OrdinaryForkTransport(private val delegate: HttpTransport) : HttpTransport {
    override suspend fun send(request: HttpRequest): studio.otherstuff.ambulando.core.transport.HttpResponse {
        if (request.url.startsWith("https:", true) &&
            request.url.toHttpUrl().host.trimEnd('.') == ORIGIN.toHttpUrl().host) throw TowerError.UnsafePath
        return delegate.send(request)
    }
}

@Composable internal fun TestFork(model: AppModel) {
    val identity = model.identityState as? IdentityState.Unlocked
    if (identity == null || model.environment.isSample) {
        AmbulandoApp(model)
        return
    }
    var pilot by remember(identity.npub) { mutableStateOf(false) }
    if (pilot) {
        BackHandler { pilot = false }
        PilotWorkspace(model, identity.npub) { pilot = false }
    } else {
        Column(Modifier.fillMaxSize()) {
            TextButton(onClick = { pilot = true }, modifier = Modifier.statusBarsPadding().fillMaxWidth()) {
                Text("Open encrypted test workspace")
            }
            Box(Modifier.weight(1f)) { AmbulandoApp(model) }
        }
    }
}

internal fun pilot(model: AppModel, npub: String): E1Pilot {
    val actor = requireNotNull(NostrKeys.publicKeyHex(npub))
    val directory = File(model.environment.baseDir, "E1/$actor")
    val alias = "ambulando.testfork.e1.$actor"
    val vault = object : PilotVault {
        private val sealed by lazy {
            SealedFile(File(directory, "workspace.sealed"), KeystoreBox(alias, true), "$alias|$ORIGIN|$APP")
        }
        override fun read() = sealed.read()
        override fun write(bytes: ByteArray) = sealed.write(bytes)
    }
    return E1Pilot(model.identity, actor, ORIGIN, APP, vault, directory)
}

@Composable private fun PilotWorkspace(model: AppModel, npub: String, exit: () -> Unit) {
    val session = remember(npub) { pilot(model, npub) }
    val scope = rememberCoroutineScope()
    val window = (LocalView.current.context as? android.app.Activity)?.window
    DisposableEffect(session) {
        val wasSecure = window?.attributes?.flags?.and(WindowManager.LayoutParams.FLAG_SECURE) != 0
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            session.close()
            if (!wasSecure) window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
    var joined by remember { mutableStateOf<Boolean?>(null) }
    var link by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    var channels by remember { mutableStateOf(emptyList<ChannelRecord>()) }
    var channel by remember { mutableStateOf<ChannelRecord?>(null) }
    var section by remember { mutableStateOf(PilotSection.Chat) }
    var rows by remember { mutableStateOf(emptyList<PilotItem>()) }
    var refresh by remember { mutableIntStateOf(0) }
    var queued by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var original by remember { mutableStateOf<PilotItem?>(null) }

    LaunchedEffect(session) {
        try { joined = session.resume() }
        catch (_: Exception) { status = "Cannot unlock stored keys. Lock and unlock your account to retry." }
    }
    LaunchedEffect(joined, refresh) {
        if (joined != true) return@LaunchedEffect
        fun select(list: List<ChannelRecord>) {
            channels = list
            channel = list.find { it.id == channel?.id } ?: list.firstOrNull()
        }
        try {
            queued = session.pending()
            if (channels.isEmpty()) select(session.channels(true))
            select(session.channels(false))
            if (queued > 0) {
                session.flush()
                queued = session.pending()
                status = ""
                refresh++
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { status = "Sync paused. Cached content and pending edits remain on this device." }
    }
    LaunchedEffect(channel, section, refresh) {
        val selected = channel ?: return@LaunchedEffect
        try {
            val local = session.read(selected, section, true)
            rows = local
            session.catchUp()
            val fresh = session.read(selected, section, false)
            rows = fresh
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { status = "Couldn’t verify the latest content. Showing available local data." }
    }

    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding().imePadding().padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = exit) { Text("Workspaces") }
                TextButton(onClick = { session.close(); exit(); model.lock() }) { Text("Lock") }
            }
            Text("Encrypted workspace", style = MaterialTheme.typography.headlineSmall)
            Text("Test Fork  ·  Files, audio, images, attachments and agent mentions unavailable", style = MaterialTheme.typography.bodySmall)
            if (status.isNotEmpty()) Text(status, color = MaterialTheme.colorScheme.error)
            when (joined) {
                null -> if (status.isEmpty()) LinearProgressIndicator()
                false -> {
                    OutlinedTextField(link, { link = it }, label = { Text("Paste private invitation link") },
                        visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth().testTag("pilot.link"))
                    Button(enabled = !busy && link.isNotBlank(), onClick = {
                        val input = link
                        link = ""
                        busy = true
                        scope.launch {
                            try { session.join(input); status = ""; joined = true }
                            catch (e: CancellationException) { throw e }
                            catch (_: Exception) { status = "Couldn’t verify this invitation. Check the account, link and connection." }
                            finally { busy = false }
                        }
                    }) { Text(if (busy) "Verifying…" else "Join workspace") }
                }
                true -> {
                    val selected = channel
                    if (editing && selected != null) {
                        BackHandler { editing = false }
                        PilotEditor(section, original, { editing = false }) { title, text ->
                            session.enqueue(selected, section, title, text, original)
                            queued = session.pending()
                            editing = false
                            status = ""
                            refresh++
                        }
                    } else {
                        var menu by remember { mutableStateOf(false) }
                        Row {
                            Box(Modifier.weight(1f)) {
                                TextButton(onClick = { menu = true }) { Text(selected?.name ?: "Channels") }
                                DropdownMenu(menu, { menu = false }) {
                                    channels.forEach { entry ->
                                        DropdownMenuItem(text = { Text(entry.name) }, onClick = {
                                            rows = emptyList(); channel = entry; menu = false
                                        })
                                    }
                                }
                            }
                            TextButton(onClick = { status = ""; refresh++ }) { Text(if (queued > 0) "Retry ($queued)" else "Refresh") }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            PilotSection.entries.forEach { tab ->
                                FilterChip(section == tab, onClick = {
                                    if (section != tab) { rows = emptyList(); section = tab; status = "" }
                                }, label = { Text(tab.name) })
                            }
                        }
                        LazyColumn(Modifier.weight(1f)) {
                            items(rows, key = { it.id }) { item ->
                                ListItem(headlineContent = { Text(item.title.ifEmpty { item.body }) },
                                    supportingContent = { if (item.title.isNotEmpty()) Text(item.body, maxLines = 3) },
                                    trailingContent = {
                                        if (section != PilotSection.Chat) TextButton(onClick = {
                                            original = item; editing = true
                                        }) { Text("Open") }
                                    })
                                HorizontalDivider()
                            }
                        }
                        Button(onClick = { original = null; editing = true }, enabled = selected != null,
                            modifier = Modifier.fillMaxWidth()) {
                            Text(when (section) {
                                PilotSection.Chat -> "New message"
                                PilotSection.Tasks -> "New task"
                                PilotSection.Documents -> "New document"
                            })
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun PilotEditor(section: PilotSection, item: PilotItem?, cancel: () -> Unit, save: suspend (String, String) -> Unit) {
    var title by remember { mutableStateOf(item?.title.orEmpty()) }
    var body by remember { mutableStateOf(item?.body.orEmpty()) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxSize()) {
        if (section != PilotSection.Chat) OutlinedTextField(title, { title = it }, label = { Text("Title") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(body, { body = it }, modifier = Modifier.fillMaxWidth().weight(1f),
            label = { Text(if (section == PilotSection.Tasks) "Description" else "Text") })
        if (failed) Text("Couldn’t save securely. Check required fields. Rich documents and mentions may require the web editor.")
        Row {
            TextButton(onClick = cancel, enabled = !busy) { Text("Cancel") }
            Button(enabled = !busy, onClick = {
                busy = true
                scope.launch {
                    try { save(title, body) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { failed = true }
                    finally { busy = false }
                }
            }) { Text(if (section == PilotSection.Chat) "Send" else "Save") }
        }
    }
}
