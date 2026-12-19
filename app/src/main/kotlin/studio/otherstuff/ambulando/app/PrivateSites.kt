package studio.otherstuff.ambulando.app

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import studio.otherstuff.ambulando.core.workspaces.*
import kotlinx.serialization.json.Json
import studio.otherstuff.ambulando.core.browser.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.sync.*
import studio.otherstuff.ambulando.core.transport.*

internal typealias InstalledSite = studio.otherstuff.ambulando.core.workspaces.InstalledSite

internal fun FileRecord.isPrivatePackageCandidate() =
    displayName.endsWith(".zip",true) || contentType?.substringBefore(';') == "application/zip"

private val changes = Mutex()
private suspend fun LocalStore.installs(key: String): List<InstalledSite> =
    reader.state(key)?.let { Json.decodeFromString<List<InstalledSite>>(it) }.orEmpty()

private suspend fun LocalStore.allowed(site: InstalledSite, workspace: String) =
    site.accessible(reader.file(workspace,site.file)) &&
        reader.channel(workspace,site.channel)?.accessRemoved == false &&
        !reader.isChannelAccessRemoved(workspace,site.channel)

@Composable internal fun ObserveSites(model: AppModel) {
    val runtime = model.active ?: return
    val boundary = model.activeBoundaryId ?: return
    val workspace = runtime.workspace
    val root = model.environment.baseDir
    val browser = model.browser
    val blocked = model.identityState?.npub != runtime.connection.signerNpub || model.viewLocked || workspace.accessRemoved || model.identityState !is studio.otherstuff.ambulando.core.crypto.IdentityState.Unlocked
    DisposableEffect(runtime,boundary,blocked) { onDispose { browser.updateSites(emptyList(),root) } }
    LaunchedEffect(runtime,boundary,blocked) {
        if (blocked) return@LaunchedEffect
        val store = runtime.store
        store.liveQuery({ it.table in setOf(StoreTable.APP_STATE,StoreTable.FILES,StoreTable.CHANNELS,StoreTable.SCOPES,StoreTable.WORKSPACES) }) {
            store.installs("private-sites:$boundary").filter { it.boundary == boundary && store.allowed(it,workspace.id) }
        }.collect { sites ->
            if (model.active === runtime) browser.updateSites(sites,root)
        }
    }
}

@Composable internal fun PrivateCards(model: AppModel) {
    val scope = rememberCoroutineScope()
    val store = model.active?.store ?: return
    val root = model.environment.baseDir
    val browser = model.browser
    val runtime = model.active ?: return
    if (browser.locked || model.viewLocked || runtime.workspace.accessRemoved ||
        model.identityState?.npub != runtime.connection.signerNpub) return
    key(runtime) {
        val links by remember(runtime) {
            store.liveQuery({ it.table in setOf(StoreTable.APP_STATE,StoreTable.FILES,StoreTable.CHANNELS,
                StoreTable.SCOPES,StoreTable.WORKSPACES) }) { runtime.discoveredSites() }
        }.collectAsState(emptyList())
        links.forEach { link -> key(link.file) { LinkedCard(model,runtime,link) } }
    }
    browser.installations.forEach { site ->
        AppsCard(site.manifest.name,site.manifest.alias,"Private NSite","apps.private",onOpen = {
            browser.launchSite(site)
        }, actions = {
            if (LocalAppsManaging.current) TextButton(onClick = {
                scope.launch {
                    changes.withLock {
                        val key = "private-sites:${site.boundary}"
                        val installed = store.installs(key)
                        if (site in installed) {
                            withContext(NonCancellable + Dispatchers.Main.immediate) {
                                store.writer.saveSiteSelection(key,installed - site,site.file,true)
                                browser.updateSites(browser.installations - site,root)
                                studio.otherstuff.ambulando.app.web.WebProfiles.clear(site.profile)
                                withContext(Dispatchers.IO) { site.archive(root).delete() }
                            }
                        }
                    }
                }
            }) { Text("Remove from Apps") }
        })
    }
}

@Composable private fun LinkedCard(model: AppModel, runtime: WorkspaceRuntime, link: SiteLink) {
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var source by remember { mutableStateOf<FileRecord?>(null) }
    var changed by remember { mutableStateOf(false) }
    AppsCard(link.title,link.alias,if (checking) "Checking access…" else "Private NSite · Download on open",
        "apps.private.link",!checking && source == null,onOpen = {
            checking = true
            failed = false
            scope.launch {
                try {
                    val current = runtime.siteSource(link)
                    require(current.isPrivatePackageCandidate())
                    changed = !link.matches(current)
                    source = current
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { failed = true }
                finally { checking = false }
            }
        }, actions = {
            if (LocalAppsManaging.current) TextButton(onClick = {
                scope.launch {
                    changes.withLock {
                        val key = "private-sites:${runtime.boundary.id}"
                        if (runtime.store.installs(key).none { it.file == link.file })
                            runtime.store.writer.setState("$key:hidden:${link.file}","1")
                    }
                }
            }) { Text("Remove from Apps") }
        })
    if (failed) Text("Cannot verify File access. Tap the app to retry.")
    val current = source ?: return
    if (changed) {
        AlertDialog(onDismissRequest = { source = null }, title = { Text("File changed") },
            text = { Text("The saved revision of ${link.title} no longer matches. Review revision ${current.rowVersion} before installing.") },
            confirmButton = { TextButton(onClick = { changed = false }) { Text("Review latest") } },
            dismissButton = { TextButton(onClick = { source = null }) { Text("Cancel") } })
    } else {
        InstallSite(model,current,requireNotNull(runtime.fileCache),null,link) { source = null }
    }
}

@Composable internal fun InstallSite(model: AppModel, file: FileRecord, cache: FileCache, version: FileVersionRecord?,
    link: SiteLink? = null, close: () -> Unit = {}) {
    val runtime = model.active ?: return
    val boundary = model.activeBoundaryId ?: return
    val c = runtime.connection
    val w = runtime.workspace
    if (file.workspaceId != w.id || !file.isPrivatePackageCandidate()) return
    val root = model.environment.baseDir
    val scope = rememberCoroutineScope()
    val key = "private-sites:$boundary"
    val store = runtime.store
    var candidate by remember(boundary,file) { mutableStateOf<Pair<InstalledSite,ByteArray>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    fun attempt(block: suspend () -> Unit) {
        busy = true
        failed = false
        scope.launch {
            try { block() } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
            finally { busy = false }
        }
    }
    val old = model.browser.installations.find { it.file == file.id && it.boundary == boundary }
    if (old != null && old.digest == file.sha256) {
        Button(onClick = { model.browser.launchSite(old) }) { Text("Open ${old.manifest.name}") }
        return
    }
    fun review() {
        attempt {
            require(file.sha256?.matches(Regex("[0-9a-f]{64}")) == true && file.rowVersion > 0 && (file.sizeBytes ?: 0L) in 1L..8388608L)
            val local = runtime.sync.downloadForExport(c,w,file,cache,version)
            candidate = withContext(Dispatchers.IO) {
                require(local.length() == file.sizeBytes)
                val bytes = local.readBytes()
                val site = PrivateSite.verify(bytes,file.sizeBytes,file.sha256)
                if (link != null && link.matches(file)) require(site.manifest.alias == link.alias)
                InstalledSite(boundary,file.id,file.channelId,file.scopeId,file.rowVersion,
                    requireNotNull(file.sha256),requireNotNull(file.sizeBytes),site.manifest,
                    if (old == null) java.util.UUID.randomUUID().toString() else old.installation) to bytes
            }
        }
    }
    if (link != null) LaunchedEffect(link,file) { review() }
    if (link == null) Button(enabled = !busy, onClick = { review() }) { Text(if (busy) "Checking…" else if (old == null) "Install private NSite" else "Review NSite update") }
    if (failed) {
        Text("Could not verify this NSite. Check File access, revision, package and alias.")
        if (link != null) TextButton(onClick = close) { Text("Dismiss and retry from Apps") }
    }
    val (site,bytes) = candidate ?: return
    val manifest = site.manifest
    AlertDialog(onDismissRequest = { candidate = null; close() }, title = { Text("Trust ${manifest.alias}?") }, text = {
        Text("${manifest.name} can read its saved data and send it to these destinations after installation. Signing and encryption require separate approval.\n\n" +
            manifest.origins.joinToString("\n").ifEmpty { "No network access" } +
            "\n\n${c.origin}\n${w.label}\n${c.signerNpub}\nFile ${site.file} · Revision ${site.revision}\nSHA-256 ${site.digest}",
            Modifier.verticalScroll(rememberScrollState()))
    }, dismissButton = { TextButton(onClick = { candidate = null; close() }) { Text("Cancel") } }, confirmButton = {
        Button(onClick = {
            candidate = null
            attempt {
                if (link != null) {
                    val fresh = runtime.siteSource(link)
                    require(fresh.rowVersion == file.rowVersion && fresh.sha256 == file.sha256 &&
                        fresh.storageObjectId == file.storageObjectId && fresh.siteVersion() == file.siteVersion() &&
                        fresh.scopeId == file.scopeId)
                }
                changes.withLock {
                    val all = store.installs(key)
                    val previous = all.singleOrNull { it.file == site.file }
                    require(previous == old && (previous == null || previous.manifest.alias == manifest.alias &&
                        previous.revision < site.revision && previous.channel == site.channel && previous.sourceScope == site.sourceScope))
                    val others = all.filterNot { it.file == site.file }
                    require(others.none { it.manifest.alias == manifest.alias })
                    require(store.allowed(site,w.id))
                    commitSiteArchive(root,site,previous,bytes, validate = {
                        val current = store.reader.file(w.id,site.file)
                        require(current?.rowVersion == site.revision && (current.sha256 == site.digest || current.sha256 == null && current.storageObjectId != null) &&
                            current.storageObjectId == file.storageObjectId && store.allowed(site,w.id))
                        check(model.active === runtime && !model.browser.locked && !model.viewLocked && !w.accessRemoved)
                    }) {
                        store.writer.saveSiteSelection(key,others + site,site.file,false)
                        // The discovery card leaves composition as soon as SQLite publishes the install.
                        if (link != null) model.act {
                            val browser = model.browser
                            withTimeoutOrNull(10_000) {
                                snapshotFlow { site in browser.installations || model.active !== runtime || browser.locked }
                                    .first { it }
                                if (model.active === runtime && !model.viewLocked && !browser.locked &&
                                    store.allowed(site,w.id)) browser.launchSite(site)
                            }
                        }
                    }
                }
                runtime.syncSiteLinks(force = true)
                close()
            }
        }) { Text(if (old == null) "Trust and install" else "Trust and update") }
    })
}

// The caller serializes installation changes. Keep the old ZIP until the state write succeeds.
internal suspend fun commitSiteArchive(
    root: File, site: InstalledSite, previous: InstalledSite?, bytes: ByteArray,
    validate: suspend () -> Unit, commit: suspend () -> Unit
) {
    val target = site.archive(root)
    val prior = previous?.archive(root)
    require(prior != target)
    var temp: File? = null
    var promoted = false
    var committed = false
    try {
        withContext(Dispatchers.IO) {
            File.createTempFile("site",".tmp",root).also { temp = it }.writeBytes(bytes)
        }
        validate()
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) {
            withContext(Dispatchers.IO) {
                check(requireNotNull(temp).renameTo(target))
                promoted = true
            }
            validate()
            commit()
            committed = true
        }
    } finally {
        withContext(NonCancellable + Dispatchers.IO) {
            temp?.delete()
            if (promoted && !committed) target.delete()
            if (committed) prior?.delete()
        }
    }
}
