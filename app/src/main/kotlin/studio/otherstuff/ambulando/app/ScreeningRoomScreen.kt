package studio.otherstuff.ambulando.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import studio.otherstuff.ambulando.app.ui.nav.LocalAppServices
import studio.otherstuff.ambulando.core.crypto.IdentityState
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.surfaces.*
import studio.otherstuff.ambulando.core.sync.*
import studio.otherstuff.ambulando.core.transport.*

private val Cinema = darkColorScheme(
    primary = Color(0xFFFFC16F), onPrimary = Color(0xFF2C1901),
    surface = Color(0xFF121417), surfaceVariant = Color(0xFF22262A),
)

@Composable internal fun ScreeningRoomScreen(model: AppModel) {
    val runtime = model.active ?: return
    val connection = model.connection ?: return
    val workspace = model.workspace ?: return
    val store = runtime.store
    fun current() = model.active === runtime && !runtime.workspace.accessRemoved &&
        model.identityState is IdentityState.Unlocked && model.identityState?.npub == connection.signerNpub
    if (!LocalAppServices.current.unlocked || !current()) {
        Text("Unlock the workspace to review videos.")
        return
    }
    key(model.activeBoundaryId, store) {
        val projects by remember {
            store.liveQuery(ScreenInvalidation.files(workspace.id)) { store.reader.screeningEntries(workspace.id) }
        }.collectAsState(null)
        var selected by remember { mutableStateOf<String?>(null) }
        var refresh by remember { mutableIntStateOf(0) }
        LaunchedEffect(refresh) {
            runtime.sync.refreshFiles(connection, workspace, priority = SyncPriority.BACKGROUND, force = refresh > 0)
        }
        val entry = projects?.find { it.id == selected }
        MaterialTheme(colorScheme = Cinema) {
            Surface(Modifier.fillMaxSize()) {
                if (entry == null) {
                    ScreeningIndex(projects, { refresh++ }, { selected = it.id })
                } else key(entry) {
                    BackHandler { selected = null }
                    val sync = runtime.sync
                    val reader = remember(entry) {
                        ScreeningReader(model.fileNappletAPI(connection).fencedArtefactAPI(store.reader, workspace, entry.id, ::current),
                            workspace.id, workspace.appNpub, entry)
                    }
                    ScreeningDetail(entry, { selected = null }, {
                        sync.genericNappletRead(entry.id) { reader.project() }
                    }, { film ->
                        sync.genericNappletRead(film.fileId) {
                            store.reader.withArtefactAccess(workspace, film.fileId, ::current) { reader.versions(film) }
                        }
                    }, { film, version ->
                        sync.genericNappletRead(film.fileId) {
                            store.reader.withArtefactAccess(workspace, film.fileId, ::current) { reader.play(film, version) }
                        }
                    })
                }
            }
        }
    }
}

@Composable internal fun ScreeningIndex(entries: List<ScreeningEntry>?, refresh: () -> Unit, open: (ScreeningEntry) -> Unit) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text("Screening Room", style = MaterialTheme.typography.headlineMedium)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Channel projects", Modifier.padding(top = 14.dp), color = MaterialTheme.colorScheme.primary)
                TextButton(onClick = refresh) { Text("Refresh") }
            }
        }
        if (entries == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        else if (entries.isEmpty()) item { Text("No submissions in synced channels yet. Ask your agent to submit a Screening Room project, then refresh.") }
        else items(entries, key = { it.id }) { entry ->
            Card(onClick = { open(entry) }, modifier = Modifier.fillMaxWidth().testTag("screening.project")) {
                Column(Modifier.padding(16.dp)) {
                    Text(entry.label, style = MaterialTheme.typography.titleLarge)
                    Text(entry.channelName, color = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

@Composable private fun <T : Any> LoadCut(
    label: String, load: suspend () -> T, content: @Composable (T) -> Unit,
) {
    var retry by remember { mutableIntStateOf(0) }
    var result by remember(retry) { mutableStateOf<Result<T>?>(null) }
    LaunchedEffect(retry) {
        result = try { Result.success(load()) }
        catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            Result.failure(e)
        } catch (e: Exception) { Result.failure(e) }
    }
    val value = result?.getOrNull()
    when {
        value != null -> content(value)
        result == null -> {
            Text(label)
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        else -> {
            Text("Couldn’t load this item. Check access and connection or refresh the project list.")
            TextButton(onClick = { retry++ }) { Text("Retry") }
        }
    }
}

@Composable internal fun ScreeningDetail(
    entry: ScreeningEntry, close: () -> Unit, project: suspend () -> ScreeningProject,
    versions: suspend (ScreeningVideo) -> List<FileVersionRecord>,
    play: suspend (ScreeningVideo, String) -> ByteArray,
) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        TextButton(onClick = close) { Text("‹  Projects  /  " + entry.channelName) }
        LoadCut("Checking project…", project) { submission ->
            Text(submission.title, style = MaterialTheme.typography.headlineSmall)
            submission.description?.let { Text(it) }
            var index by remember { mutableIntStateOf(0) }
            val film = submission.videos[index]
            var picker by remember { mutableStateOf(false) }
            Box {
                OutlinedButton(onClick = { picker = true }, modifier = Modifier.testTag("screening.films")) {
                    Text("${index + 1} of ${submission.videos.size}   ·   ${film.title}   ▾")
                }
                DropdownMenu(expanded = picker, onDismissRequest = { picker = false }) {
                    submission.videos.forEachIndexed { i, video ->
                        DropdownMenuItem(text = { Text("${i + 1}   ${video.title}") }, onClick = { picker = false; index = i })
                    }
                }
            }
            film.note?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
            key(index) {
                LoadCut("Checking revisions…", { versions(film) }) { cuts ->
                    var active by remember { mutableStateOf(cuts.single { it.id == film.submitted }) }
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        cuts.forEach { cut ->
                            val marker = when (cut.id) {
                                film.submitted -> " · Submitted"
                                cuts.first().id -> " · Latest"
                                else -> ""
                            }
                            FilterChip(selected = cut == active, onClick = { active = cut },
                                label = { Text("V${cut.versionNumber}$marker") })
                        }
                    }
                    key(active.id) {
                        val bytes = active.sizeBytes ?: 0L
                        val limit = minOf(MAX_DOWNLOAD_BYTES.toLong(), Runtime.getRuntime().maxMemory() / 6)
                        var requested by remember { mutableStateOf(false) }
                        Text("V${active.versionNumber}    ${active.createdAt.take(10)}    ${"%.1f".format(bytes / 1_000_000.0)} MB")
                        when {
                            bytes !in 1..limit -> Text("This cut exceeds the player’s memory allowance. Open the original in Files.")
                            !requested -> Button(onClick = { requested = true }, modifier = Modifier.testTag("screening.play")) { Text("Play original") }
                            else -> LoadCut("Downloading original…", { play(film, active.id) }) { data ->
                                OriginalPlayback(data) { requested = false }
                            }
                        }
                    }
                }
            }
        }
    }
}
