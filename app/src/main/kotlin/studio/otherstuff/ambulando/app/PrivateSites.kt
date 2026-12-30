package studio.otherstuff.ambulando.app

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import java.io.File
import studio.otherstuff.ambulando.app.browser.BrowserTab
import studio.otherstuff.ambulando.app.browser.siteLaunchUrl
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import studio.otherstuff.ambulando.core.workspaces.*
import kotlinx.serialization.json.Json
import studio.otherstuff.ambulando.core.browser.*
import studio.otherstuff.ambulando.core.crypto.AppDefinition
import studio.otherstuff.ambulando.core.crypto.AppEntry
import studio.otherstuff.ambulando.core.crypto.AppsSync
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.sync.*
import studio.otherstuff.ambulando.core.transport.*

internal typealias InstalledSite = studio.otherstuff.ambulando.core.workspaces.InstalledSite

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
    DisposableEffect(runtime,boundary,blocked) { onDispose { browser.updateSites(emptyList(),root,null) } }
    LaunchedEffect(runtime,boundary,blocked) {
        if (blocked) return@LaunchedEffect
        val store = runtime.store
        store.liveQuery({ it.table in setOf(StoreTable.APP_STATE,StoreTable.FILES,StoreTable.CHANNELS,StoreTable.SCOPES,StoreTable.WORKSPACES) }) {
            store.installs("private-sites:$boundary").filter { it.boundary == boundary && store.allowed(it,workspace.id) }
        }.collect { sites ->
            // Revocation closes WebView tabs, which must happen on the main thread whatever scope collects.
            withContext(Dispatchers.Main.immediate) { if (model.active === runtime) browser.updateSites(sites,root,boundary) }
        }
    }
}

/** Launch and management actions of one verified installation, shown on its App card. */
internal data class SiteCard(
    val site: InstalledSite, val freshness: SiteFreshness,
    val openSource: () -> Unit, val uninstall: () -> Unit,
) {
    val status get() = when (freshness) {
        is SiteFreshness.UpdateAvailable -> "Update available · revision ${freshness.latest}"
        is SiteFreshness.Refused -> "Revision ${site.revision} · changed File refused"
        else -> "Revision ${site.revision}"
    }
}

internal fun siteDefinition(workspace: String, site: InstalledSite) =
    AppDefinition("file","$workspace/${site.file}",site.manifest.name,site.manifest.alias)

private sealed interface SiteReview {
    /** [update] is an explicit update of an installation, whose trust review already shows the revision change. */
    data class Link(val link: SiteLink, val destination: String? = null, val update: Boolean = false) : SiteReview
    data class Card(val file: String, val fallback: () -> Unit) : SiteReview
}

/**
 * Private NSite sources for Apps. [content] receives the launchers and a request to review the package behind a
 * saved File card that is not installed on this device; the request calls its fallback when the File is unknown
 * locally or is not a package candidate.
 */
@Composable internal fun PrivateApps(model: AppModel, content: @Composable (List<LaunchApp>, (String, () -> Unit) -> Unit) -> Unit) {
    val runtime = model.active ?: return
    val browser = model.browser
    if (browser.locked || model.viewLocked || runtime.workspace.accessRemoved ||
        model.identityState?.npub != runtime.connection.signerNpub) {
        content(emptyList()) { _, fallback -> fallback() }
        return
    }
    val links by remember(runtime) {
        runtime.store.liveQuery({ it.table in setOf(StoreTable.APP_STATE,StoreTable.FILES,StoreTable.CHANNELS,
            StoreTable.SCOPES,StoreTable.WORKSPACES) }) { runtime.discoveredSites() }
    }.collectAsState(emptyList())
    var selected by remember(runtime) { mutableStateOf<SiteReview?>(null) }
    var removing by remember(runtime) { mutableStateOf<InstalledSite?>(null) }
    val services = studio.otherstuff.ambulando.app.ui.nav.LocalAppServices.current
    val scope = rememberCoroutineScope()
    val workspace = runtime.workspace.id
    val sites = browser.installations.filter { it.boundary == runtime.boundary.id }
    // Freshness comes from locally synced File rows; the targeted background check below refreshes them.
    val latest by remember(runtime,sites) {
        runtime.store.liveQuery({ it.table == StoreTable.FILES }) {
            sites.associate { it.file to runtime.store.reader.file(workspace,it.file) }
        }
    }.collectAsState(emptyMap())
    val active = studio.otherstuff.ambulando.app.ui.shell.LocalEditorActive.current
    AppDiscoveryEffect(active,runtime,sites) { runtime.checkInstalledSites(sites) }
    val installed = sites.map { site ->
        val card = SiteCard(site,site.freshness(latest[site.file]),
            openSource = { services.open(studio.otherstuff.ambulando.app.ui.nav.WorkRoute.File(workspace,site.file)) },
            uninstall = { removing = site })
        LaunchApp(siteDefinition(workspace,site),
            "apps.private", review=true, installed=true, site=card, updateSite = { destination ->
                val link = SiteLink(1,workspace,site.file,site.channel,site.manifest.name,site.manifest.alias,site.revision,site.digest)
                selected = SiteReview.Link(link, destination, update = true)
            }) {
            // Launch from verified local bytes now; the freshness check never delays it.
            browser.launchSite(site)
            scope.launch { runtime.checkInstalledSites(listOf(site)) }
        }
    }
    val available = links.map { link ->
        LaunchApp(AppDefinition("file","$workspace/${link.file}",link.title,link.alias),
            "apps.private.link",review=true) { selected=SiteReview.Link(link) }
    }
    content((installed+available).distinctBy { it.definition.id }) { file, fallback -> selected = SiteReview.Card(file,fallback) }
    when (val review = selected) {
        is SiteReview.Link -> key(review) { LinkedCard(model,runtime,review.link,review.destination,review.update) { selected=null } }
        is SiteReview.Card -> key(review) { CardReview(model,runtime,review.file,review.fallback) { selected=null } }
        null -> Unit
    }
    removing?.let { site ->
        AlertDialog(onDismissRequest = { removing = null }, title = { Text("Uninstall ${site.manifest.name} from this device?") },
            text = { Text("This deletes the installed package and the app's saved data on this device. Back up anything important first. " +
                "Your App card, the source File and installations on other devices stay. Reinstalling starts with empty data.") },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Cancel") } },
            confirmButton = { TextButton(modifier = Modifier.testTag("site.uninstall.confirm"), onClick = {
                removing = null
                model.act { uninstallSite(model,runtime,site) }
            }) { Text("Uninstall") } })
    }
}

/** Deletes the local installation, its archive and WebView profile. The library card and high-water mark remain. */
internal suspend fun uninstallSite(model: AppModel, runtime: WorkspaceRuntime, site: InstalledSite) {
    val store = runtime.store
    val root = model.environment.baseDir
    val browser = model.browser
    changes.withLock {
        val key = "private-sites:${site.boundary}"
        val installed = store.installs(key)
        if (site !in installed) return
        withContext(NonCancellable + Dispatchers.Main.immediate) {
            val highWater = store.siteHighWater(site.boundary,site.file)
            store.writer.saveSiteSelection(key,installed - site,site.file,true,highWater.advance(site))
            // A delayed uninstall must never replace the observed installations of another boundary.
            if (model.active === runtime && model.activeBoundaryId == site.boundary && browser.observes(site.boundary))
                browser.updateSites(browser.installations - site,root,site.boundary)
            browser.revokeInstallation(site.approvalScope)
            studio.otherstuff.ambulando.app.web.WebProfiles.clear(site.profile)
            withContext(Dispatchers.IO) { site.archive(root).delete() }
        }
    }
}

@Composable private fun LinkedCard(model: AppModel, runtime: WorkspaceRuntime, link: SiteLink, destination: String?, update: Boolean, close: () -> Unit) {
    var checking by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var refused by remember { mutableStateOf<String?>(null) }
    var source by remember { mutableStateOf<FileRecord?>(null) }
    var changed by remember { mutableStateOf(false) }
    LaunchedEffect(link) {
            checking = true
            failed = false
            refused = null
            run {
                try {
                    val current = runtime.siteSource(link)
                    require(current.isPrivatePackageCandidate())
                    changed = !update && !link.matches(current)
                    source = current
                } catch (e: CancellationException) { throw e }
                catch (e: SiteChangeRefused) { refused = e.message }
                catch (_: Exception) { failed = true }
                finally { checking = false }
            }
    }
    if (failed) TextButton(onClick=close) { Text("Cannot verify File access. Dismiss") }
    // Access was verified; the File itself may not replace the trusted version (e.g. rolled back).
    refused?.let { text ->
        Text(text)
        TextButton(onClick=close) { Text("Dismiss") }
    }
    if (checking) Text("Checking access…")
    val current = source ?: return
    if (changed) {
        AlertDialog(onDismissRequest = { close() }, title = { Text("File changed") },
            text = { Text("The saved revision of ${link.title} no longer matches. Review revision ${current.rowVersion} before installing.") },
            confirmButton = { TextButton(onClick = { changed = false }) { Text("Review latest") } },
            dismissButton = { TextButton(onClick = { close() }) { Text("Cancel") } })
    } else {
        InstallSite(model,current,requireNotNull(runtime.fileCache),null,link,destination) { close() }
    }
}

/** A saved File card without a local installation: review the package directly instead of showing File details. */
@Composable private fun CardReview(model: AppModel, runtime: WorkspaceRuntime, fileId: String, fallback: () -> Unit, close: () -> Unit) {
    var source by remember { mutableStateOf<FileRecord?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(fileId) {
        val local = runtime.store.reader.file(runtime.workspace.id,fileId)
        // Ordinary ZIPs keep opening File details. Legacy packages qualify once trusted here or shared as an NSite.
        val known = local != null && (local.isDeclaredNSite() ||
            runtime.store.siteHighWater(runtime.boundary.id,fileId) != null ||
            runtime.discoveredSites().any { it.file == fileId })
        if (local == null || !local.isPrivatePackageCandidate() || !known) { close(); fallback(); return@LaunchedEffect }
        if (!runtime.siteInstallsEnabled()) { message = "Private NSites cannot be installed in an encrypted workspace."; return@LaunchedEffect }
        message = "Checking access…"
        try {
            source = runtime.siteFile(fileId)
            message = null
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { message = "Cannot verify File access. Reconnect and retry." }
    }
    message?.let { text ->
        if (text == "Checking access…") Text(text)
        else AlertDialog(onDismissRequest = close, title = { Text("Install unavailable") }, text = { Text(text) },
            confirmButton = { TextButton(onClick = close) { Text("Dismiss") } })
    }
    val current = source ?: return
    InstallSite(model,current,requireNotNull(runtime.fileCache),null,automatic = true) { close() }
}

@Composable internal fun InstallSite(model: AppModel, file: FileRecord, cache: FileCache, version: FileVersionRecord?,
    link: SiteLink? = null, destination: String? = null, automatic: Boolean = false, close: () -> Unit = {}) {
    val runtime = model.active ?: return
    val boundary = model.activeBoundaryId ?: return
    val c = runtime.connection
    val w = runtime.workspace
    if (file.workspaceId != w.id || !file.isPrivatePackageCandidate()) return
    val root = model.environment.baseDir
    val scope = rememberCoroutineScope()
    val key = "private-sites:$boundary"
    val store = runtime.store
    var candidate by remember(boundary,file) { mutableStateOf<Triple<InstalledSite,ByteArray,String>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    val declared = file.isDeclaredNSite()
    fun attempt(block: suspend () -> Unit) {
        busy = true
        failure = null
        scope.launch {
            try { block() } catch (e: CancellationException) { throw e }
            catch (e: SiteChangeRefused) { failure = e.message }
            catch (e: SiteFailure) { failure = e.message }
            catch (_: Exception) {
                failure = if (declared) "Could not verify this NSite. Check File access, revision, package and alias."
                    else "This ZIP is not a verifiable private NSite package."
            }
            finally { busy = false }
        }
    }
    val old = model.browser.installations.find { it.file == file.id && it.boundary == boundary }
    val current = old != null && old.revision == file.rowVersion && old.digest == file.sha256
    if (link == null && !automatic && old != null) {
        Button(onClick = { model.browser.launchSite(old) }, modifier = Modifier.testTag("site.open")) {
            Text("Open ${old.manifest.name}" + if (current) "" else " · revision ${old.revision}")
        }
        if (current) return
    }
    if (!runtime.siteInstallsEnabled()) {
        if (declared || old != null) Text("Private NSites cannot be installed or updated in an encrypted workspace. Installed versions still open.")
        return
    }
    fun review() {
        attempt {
            require(file.sha256?.matches(Regex("[0-9a-f]{64}")) == true && file.rowVersion > 0 && (file.sizeBytes ?: 0L) in 1L..8388608L)
            val bytes = if (old != null) {
                // Updates bypass the export cache and the installed archive.
                if (link != null) require(old.accessible(file) && old.revision == link.revision && old.digest == link.sha256)
                runtime.freshSiteBytes(file)
            } else {
                val local = runtime.sync.downloadForExport(c,w,file,cache,version)
                withContext(Dispatchers.IO) {
                    require(local.length() == file.sizeBytes)
                    local.readBytes()
                }
            }
            val (site,html) = withContext(Dispatchers.IO) {
                val site = PrivateSite.verify(bytes,file.sizeBytes,file.sha256)
                require(siteLaunchUrl(site.manifest.alias, destination) != null)
                if (link != null && link.matches(file)) require(site.manifest.alias == link.alias)
                InstalledSite(boundary,file.id,file.channelId,file.scopeId,file.rowVersion,
                    requireNotNull(file.sha256),requireNotNull(file.sizeBytes),site.manifest,
                    old?.installation ?: java.util.UUID.randomUUID().toString(),
                    if (old?.revision == file.rowVersion && old.versionAuthor == null) null else file.siteAuthor()) to site.html
            }
            // Refuse rollback, same-revision substitution, alias takeover or changed identity before asking for trust.
            siteChange(old,site,store.siteHighWater(boundary,site.file))
            if (store.installs(key).any { it.file != site.file && it.manifest.alias == site.manifest.alias })
                throw SiteFailure("Another installed NSite in this workspace already uses ${site.manifest.alias}.")
            candidate = Triple(site,bytes,html)
        }
    }
    if (link != null || automatic) LaunchedEffect(link,file) { review() }
    if (link == null && !automatic) {
        val label = when {
            busy -> "Checking…"
            old != null -> "Review NSite update"
            declared -> "Install private NSite"
            else -> "Install as private NSite"
        }
        if (declared || old != null) Button(enabled = !busy, onClick = { review() }, modifier = Modifier.testTag("site.review")) { Text(label) }
        else TextButton(enabled = !busy, onClick = { review() }, modifier = Modifier.testTag("site.review")) { Text(label) }
    }
    failure?.let { text ->
        Text(text)
        if (link != null || automatic) TextButton(onClick = close) { Text("Dismiss and retry from Apps") }
    }
    val (site,bytes,html) = candidate ?: return
    val manifest = site.manifest
    val update = old != null && old.revision != site.revision
    val canRenew = old != null && site.canRenewApprovalsFrom(old)
    var renew by remember(old, site) { mutableStateOf(canRenew) }
    AlertDialog(onDismissRequest = { candidate = null; close() }, title = { Text("Trust ${manifest.alias}?") }, text = {
        androidx.compose.foundation.layout.Column(Modifier.verticalScroll(rememberScrollState())) {
            if (canRenew) {
                androidx.compose.foundation.layout.Row {
                    Checkbox(checked = renew, onCheckedChange = { renew = it })
                    Text("Keep saved key permissions for this same-author update. Timed permissions end.")
                }
            }
            Text((if (update) "Update ${manifest.name} from revision ${old?.revision} to ${site.revision}. Its saved data on this device stays and the new version starts with it, so changes it makes to that data remain even if the update is not completed. " +
                    "Previous approvals expire unless renewed.\n\n" else "") +
                "${manifest.name} can read its saved data and send it to these destinations after installation. Signing and encryption require separate approval.\n\n" +
                manifest.origins.joinToString("\n").ifEmpty { "No network access" } +
                "\n\n${c.origin}\n${w.label}\n${c.signerNpub}\nFile ${site.file} · Revision ${site.revision}\nSHA-256 ${site.digest}")
        }
    }, dismissButton = { TextButton(onClick = { candidate = null; close() }) { Text("Cancel") } }, confirmButton = {
        Button(onClick = {
            candidate = null
            busy = true
            failure = null
            // The new viewer covers this screen, so the commit runs in the model scope and reports there.
            model.act {
                try {
                    // Prove the source did not change during review.
                    val fresh = if (link != null) runtime.siteSource(link) else runtime.siteFile(file.id)
                    require(fresh.rowVersion == file.rowVersion && fresh.sha256 == file.sha256 &&
                        fresh.storageObjectId == file.storageObjectId && fresh.siteVersion() == file.siteVersion() &&
                        fresh.siteAuthor() == file.siteAuthor() && fresh.scopeId == file.scopeId && fresh.channelId == file.channelId)
                    val change = installSite(model,runtime,site,old,bytes,html,destination,canRenew && renew)
                    if (change == SiteChange.INSTALL) runCatching { addSiteCard(model,runtime,site) }
                    runtime.syncSiteLinks(force = true)
                    close()
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    val text = (e as? SiteChangeRefused)?.message ?: (e as? SiteFailure)?.message
                        ?: "Could not ${if (old == null) "install" else "update"} ${manifest.name}. Check File access and retry. Nothing changed."
                    failure = text
                    if (model.browser.presented) model.browser.hide()
                    model.showNotice(text)
                } finally { busy = false }
            }
        }) { Text(if (old == null) "Trust and install" else "Trust and update") }
    })
}

internal class SiteFailure(message: String) : Exception(message)

/**
 * Commits a reviewed version. The new viewer must load before SQLite records the installation; until then the
 * previous archive, installation and tabs stay intact. Afterwards older viewers close and their approvals end.
 */
private suspend fun installSite(model: AppModel, runtime: WorkspaceRuntime, site: InstalledSite, old: InstalledSite?,
    bytes: ByteArray, html: String, destination: String?, renew: Boolean): SiteChange {
    val store = runtime.store
    val w = runtime.workspace
    val browser = model.browser
    val key = "private-sites:${site.boundary}"
    return changes.withLock {
        val all = store.installs(key)
        val previous = all.singleOrNull { it.file == site.file }
        require(previous == old)
        val highWater = store.siteHighWater(site.boundary,site.file)
        val change = siteChange(previous,site,highWater)
        val others = all.filterNot { it.file == site.file }
        if (others.any { it.manifest.alias == site.manifest.alias })
            throw SiteFailure("Another installed NSite in this workspace already uses ${site.manifest.alias}.")
        require(store.allowed(site,w.id))
        var tab: BrowserTab? = null
        var committed = false
        try {
            commitSiteArchive(model.environment.baseDir,site,previous,bytes, validate = {
                val current = store.reader.file(w.id,site.file)
                require(current?.rowVersion == site.revision && (site.versionAuthor == null || current.siteAuthor() == site.versionAuthor) && (current.sha256 == site.digest || current.sha256 == null && current.storageObjectId != null) &&
                    store.allowed(site,w.id))
                check(model.active === runtime && !browser.locked && !model.viewLocked && !w.accessRemoved)
            }, commit = {
                store.writer.saveSiteSelection(key,others + site,site.file,false,highWater.advance(site))
            }, stage = {
                tab = try { browser.stageSite(site,html,destination) }
                    catch (e: CancellationException) { throw e }
                    catch (e: SiteFailure) { throw e }
                    catch (e: Exception) { throw SiteFailure("The new version could not start (${e.message}). The previous version is kept.") }
            })
            committed = true
        } finally {
            tab?.let { browser.finishStage(site,it,committed) }
        }
        if (previous != null && previous.approvalScope != site.approvalScope) {
            if (renew) browser.renewInstallation(previous, site)
            else browser.revokeInstallation(previous.approvalScope)
        }
        change
    }
}

internal fun AppModel.appsSync(runtime: WorkspaceRuntime): AppsSync {
    val c = runtime.connection
    return AppsSync(environment.baseDir,catalog,c.origin,c.signerNpub,identity,transport) {
        active === runtime && !viewLocked && identityState?.npub == c.signerNpub
    }
}

/** First consent adds (or restores) one App card bound to the workspace and File, shown with its alias. */
private suspend fun addSiteCard(model: AppModel, runtime: WorkspaceRuntime, site: InstalledSite) {
    if (!runtime.connection.origin.startsWith("https://")) return
    val sync = model.appsSync(runtime)
    val snapshot = withContext(Dispatchers.IO) { sync.local() }
    if (snapshot.conflict != null) return
    val definition = siteDefinition(runtime.workspace.id,site)
    val next = withSiteCard(snapshot.entries,definition) ?: return
    // The consent is the review: the installed listing never returns under Review previous apps.
    withContext(Dispatchers.IO) { sync.edit(snapshot,next,listOf(AppEntry(definition))) }
    model.catalogSync.engine.enqueue(sync.cacheKey,SyncPriority.VISIBLE,true) {
        try { sync.refresh() } catch (e: CancellationException) { throw e } catch (_: Exception) { /* Pending until reconnect. */ }
    }
}

// The caller serializes installation changes. Keep the old ZIP until the state write succeeds.
internal suspend fun commitSiteArchive(
    root: File, site: InstalledSite, previous: InstalledSite?, bytes: ByteArray,
    validate: suspend () -> Unit, commit: suspend () -> Unit, stage: suspend () -> Unit = {}
) {
    val target = site.archive(root)
    val prior = previous?.archive(root)
    // Identical verified bytes may repair a damaged archive at the same path.
    // Atomic replacement leaves a valid archive for either SQLite revision.
    val shared = prior == target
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
        }
        // The new viewer loads while the previous installation remains committed. Cancellation keeps the old version.
        stage()
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) {
            validate()
            commit()
            committed = true
        }
    } finally {
        withContext(NonCancellable + Dispatchers.IO) {
            temp?.delete()
            if (!shared && promoted && !committed) target.delete()
            if (!shared && committed) prior?.delete()
        }
    }
}
