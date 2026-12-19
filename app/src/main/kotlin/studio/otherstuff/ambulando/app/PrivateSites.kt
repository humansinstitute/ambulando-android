package studio.otherstuff.ambulando.app

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import studio.otherstuff.ambulando.core.browser.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.sync.*
import studio.otherstuff.ambulando.core.transport.*

@Serializable
internal data class InstalledSite(
    val boundary: String, val file: String, val channel: String, val sourceScope: String?,
    val revision: Long, val digest: String, val size: Long, val manifest: SiteManifest,
    val installation: String? = null
) {
    val approvalScope get() = siteHash(Json.encodeToString(this).toByteArray())
    val profile get() = "site-" + siteHash(("$boundary/$file" + installation?.let { "/$it" }.orEmpty()).toByteArray())
    fun archive(root: File) = File(root,"$profile-$digest.zip")
    fun accessible(row: FileRecord?) = row != null && !row.accessRemoved && !row.archived &&
        row.channelId == channel && row.scopeId == sourceScope && row.storageObjectId != null &&
        row.raw.string("record_state") != "deleted" && row.raw.string("deleted_at") == null
}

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
                                store.writer.setState(key, Json.encodeToString(installed - site))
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

@Composable internal fun InstallSite(model: AppModel, file: FileRecord, cache: FileCache, version: FileVersionRecord?) {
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
    Button(enabled = !busy, onClick = {
        attempt {
            require(file.sha256?.matches(Regex("[0-9a-f]{64}")) == true && file.rowVersion > 0 && (file.sizeBytes ?: 0L) in 1L..8388608L)
            val local = runtime.sync.downloadForExport(c,w,file,cache,version)
            candidate = withContext(Dispatchers.IO) {
                require(local.length() == file.sizeBytes)
                val bytes = local.readBytes()
                val site = PrivateSite.verify(bytes,file.sizeBytes,file.sha256)
                InstalledSite(boundary,file.id,file.channelId,file.scopeId,file.rowVersion,
                    requireNotNull(file.sha256),requireNotNull(file.sizeBytes),site.manifest,
                    if (old == null) java.util.UUID.randomUUID().toString() else old.installation) to bytes
            }
        }
    }) { Text(if (busy) "Checking…" else if (old == null) "Install private NSite" else "Review NSite update") }
    if (failed) Text("Could not verify this NSite. Check File access, revision, package and alias.")
    val (site,bytes) = candidate ?: return
    val manifest = site.manifest
    AlertDialog(onDismissRequest = { candidate = null }, title = { Text("Trust ${manifest.alias}?") }, text = {
        Text("${manifest.name} can read its saved data and send it to these destinations after installation. Signing and encryption require separate approval.\n\n" +
            manifest.origins.joinToString("\n").ifEmpty { "No network access" } +
            "\n\n${c.origin}\n${w.label}\n${c.signerNpub}\nFile ${site.file} · Revision ${site.revision}\nSHA-256 ${site.digest}",
            Modifier.verticalScroll(rememberScrollState()))
    }, dismissButton = { TextButton(onClick = { candidate = null }) { Text("Cancel") } }, confirmButton = {
        Button(onClick = {
            candidate = null
            attempt {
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
                        store.writer.setState(key,Json.encodeToString(others + site))
                    }
                }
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
