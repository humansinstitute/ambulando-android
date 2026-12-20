package studio.otherstuff.ambulando.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlinx.coroutines.flow.catch
import studio.otherstuff.ambulando.app.ui.nav.*
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import studio.otherstuff.ambulando.core.crypto.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.surfaces.*
import studio.otherstuff.ambulando.core.sync.SyncPriority
import studio.otherstuff.ambulando.core.workspaces.syncSiteLinks

internal data class LaunchApp(
    val definition: AppDefinition, val tag: String, val explicit: Boolean = false,
    val available: Boolean = true, val state: String = "active", val order: Long = 0, val review: Boolean = false,
    val installed: Boolean = false,
    val updateSite: ((String?) -> Unit)? = null,
    val open: () -> Unit,
)

// A File shortcut can survive a change of viewer. Never fall through to File
// details when this workspace has a private installation or a trust review.
internal fun preferredFiles(files: List<LaunchApp>, sites: List<LaunchApp>): List<LaunchApp> {
    val privateIds = sites.mapTo(hashSetOf()) { it.definition.id }
    return sites + files.filterNot { it.definition.id in privateIds }
}

// Keep the saved identity and any path, overrides or removal attached to it.
// Matching a name or alias here never grants launch authority.
internal fun savedSite(entries: List<AppEntry>, definition: AppDefinition): AppEntry? {
    val direct = entries.find { it.id == definition.id }
    if (direct != null || definition.kind != "file") return direct
    return entries.firstOrNull {
        it.definition.kind == "nsite" && listOf(it.definition.ref,it.destination).any { address ->
            java.net.URI(address).host.equals(definition.description,true)
        }
    }
}

// Installation grants a launch path, never consent to sync a personal listing.
internal fun installedListings(entries: List<AppEntry>, review: List<AppEntry>, sources: List<LaunchApp>): List<AppEntry> {
    val installed = sources.filter { it.installed }
        .mapTo(hashSetOf()) { it.definition }

    return review.filter { it.definition in installed && savedSite(entries,it.definition) == null && runCatching { it.validate() }.isSuccess }
        .distinctBy { it.id }
}

@Composable internal fun ConnectedToolbox(model: AppModel) {
    val runtime = model.active ?: return
    val c = runtime.connection
    val w = runtime.workspace
    val services = LocalAppServices.current
    if (!c.origin.startsWith("https://")) {
        Text("Personal Apps requires an HTTPS account service.")
        return
    }
    if (!services.unlocked || model.viewLocked || w.accessRemoved || model.identityState?.npub != c.signerNpub) {
        Text("Unlock your account to view Apps.")
        return
    }
    key(runtime,c.origin,c.signerNpub) {
        val sync = remember { AppsSync(model.environment.baseDir,model.catalog,c.origin,c.signerNpub,model.identity,model.transport) {
            model.active === runtime && !model.viewLocked && model.identityState?.npub == c.signerNpub
        } }
        val legacy = rememberShownQuery(runtime.store,emptyList<PersonalWappRecord>(),c.id,w.id,
            matches = { it.table == StoreTable.ACCESS || it.table == StoreTable.TOOLBOX }) {
            runtime.store.reader.legacyApps(c.id,w.id)
        }
        val builtins = listOf(
            LaunchApp(AppDefinition("builtin","goals","Goals","Your aims, checkpoints and linked work"),"apps.goals") { services.open(WorkRoute.Goals(w.id)) },
            LaunchApp(AppDefinition("builtin","daily-metrics","Daily Metrics","Your private daily tracker"),"apps.dailyMetrics") { services.open(WorkRoute.DailyMetrics(w.id)) },
            LaunchApp(AppDefinition("builtin","workspace-report","Workspace Report","Your accessible workspace activity"),"apps.workspaceReport") { services.open(WorkRoute.WorkspaceReport(w.id)) },
        )
        val web = legacy.filter { it.ownerNpub == null || it.ownerNpub == c.signerNpub }.map { row ->
            val icon = row.iconURL?.let { runCatching { appAddress(it) }.getOrNull() }
            val def = AppDefinition("wapp","${w.id}/${row.id}",row.title,row.description.orEmpty(),icon)
            LaunchApp(def,"toolbox.app",row.ownerNpub == c.signerNpub,row.safeLaunchURL != null,
                if (row.status == "deleted") "removed" else row.status,row.sortOrder.coerceAtLeast(0).toLong(),review=row.ownerNpub==null) {
                row.safeLaunchURL?.let { services.openUrl(it.toString()) }
            }
        }
        val active = studio.otherstuff.ambulando.app.ui.shell.LocalEditorActive.current
        AppDiscoveryEffect(active,runtime) {
            runtime.syncSiteLinks()
            runtime.sync.refreshToolbox(c,w)
        }
        GenericApps(model) { files, chooseFile ->
            NappletRuntimeApps(model) { installed, installer ->
                PrivateApps(model) { sites ->
                    LibraryScreen(model,sync,builtins + web + preferredFiles(files, sites) + installed) { add ->
                        chooseFile(installer,add)
                    }
                }
            }
        }
    }
}

@Composable private fun LibraryScreen(model: AppModel, sync: AppsSync, sources: List<LaunchApp>, fileActions: @Composable ((AppDefinition) -> Unit) -> Unit) {
    val runtime = model.active ?: return
    val services = LocalAppServices.current
    val scope = rememberCoroutineScope()
    val active = studio.otherstuff.ambulando.app.ui.shell.LocalEditorActive.current
    var message by remember { mutableStateOf("") }
    var refreshed by remember { mutableStateOf(false) }
    val state by remember(sync) {
        model.catalog.liveQuery({ it.table == StoreTable.APP_STATE }) { sync.local() }.catch { message="Unable to read the local library." }
    }.collectAsState(null)
    suspend fun refresh() {
        model.catalogSync.engine.enqueue(sync.cacheKey,SyncPriority.VISIBLE,true) {
            try { sync.refresh(); refreshed=true; message="" }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { message="Sync unavailable. Saved changes stay on this device until reconnect." }
        }
    }
    AppDiscoveryEffect(active,sync) {
        refresh()
    }
    val snapshot = state
    if (snapshot == null) { Text(message.ifEmpty { "Opening Apps…" }); return }
    val entries = snapshot.entries.sortedWith(compareBy<AppEntry> { it.order }.thenBy { it.id })
    var managing by remember { mutableStateOf(false) }
    var archived by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var adding by remember { mutableStateOf(false) }
    var edit by remember { mutableStateOf<AppEntry?>(null) }
    var details by remember { mutableStateOf<AppEntry?>(null) }
    var removing by remember { mutableStateOf<AppEntry?>(null) }
    var resolving by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val marketplace = rememberMarketplace(model)
    var reviewing by remember { mutableStateOf(false) }
    val explicit = sources.filter { it.explicit }.map { AppEntry(it.definition,state=it.state,order=it.order) }
    val uncertain = sources.filter { source ->
        source.review && !(source.installed && savedSite(entries,source.definition)?.id?.let { it != source.definition.id } == true)
    }.map { AppEntry(it.definition,state=it.state,order=it.order) }
    val review = key(snapshot, explicit, uncertain) {
        produceState(emptyList<AppEntry>()) {
            value = withContext(Dispatchers.Default) { reviewLegacyApps(entries,explicit,uncertain,snapshot.resolved).review }
        }.value
    }
    val installations = remember(entries,review,sources.filter { it.installed }.map { it.definition }) {
        installedListings(entries,review,sources)
    }
    val displayed = if (managing) entries + installations else entries
    fun save(next: List<AppEntry>, resolve: Boolean=false, reviewed: List<AppEntry> = emptyList()) {
        if (!resolve && edit != null && edit !in entries && edit !in installations) { message="The app changed. Reopen the editor to review the latest version."; return }
        if (busy || snapshot.conflict != null && !resolve) { message="Review pending changes first."; return }
        busy=true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { sync.edit(snapshot,next,reviewed) }
                message=""; edit=null; adding=false; removing=null; resolving=false; reviewing=false
                refresh()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { message="Could not save. Check the address, library size and latest changes." }
            finally { busy=false }
        }
    }
    fun replace(entry: AppEntry) = save(entries.filterNot { it.id == entry.id } + entry,
        reviewed=review.filter { it.id==entry.id })
    LaunchedEffect(refreshed,snapshot,explicit,uncertain,busy) {
        if (!refreshed || snapshot.pending || snapshot.conflict!=null || busy) return@LaunchedEffect
        val plan = withContext(Dispatchers.Default) { reviewLegacyApps(entries,explicit,uncertain,snapshot.resolved) }
        if (plan.entries == entries) return@LaunchedEffect
        val imported = explicit.filter { candidate -> entries.none { it.id == candidate.id } && candidate in plan.entries }
        try {
            withContext(Dispatchers.IO) { sync.edit(snapshot,plan.entries,imported) }
            refresh()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { message="Could not import previous apps. Check the library size and try again." }
    }
    fun trustedSite(entry: AppEntry): InstalledSite? {
        val host=runCatching { java.net.URI(entry.destination).host }.getOrNull() ?: return null
        // A browser alias alone cannot establish a publisher or grant cross-workspace access.
        if (entry.definition.publisher != null || entry.definition.permissions.isNotEmpty()) return null
        return model.browser.installations.singleOrNull { it.boundary==runtime.boundary.id && it.manifest.alias==host }
    }
    fun open(entry: AppEntry) {
        val source = sources.firstOrNull { it.definition.id == entry.id && it.available }
        when {
            entry.definition.kind=="nsite" -> trustedSite(entry)?.let { model.browser.launchSite(it,entry.destination) } ?: run { details=entry }
            entry.definition.kind=="web" -> services.openUrl(entry.destination)
            entry.definition.kind == "github" -> marketplace.open(entry.definition)
            source != null -> source.open()
            else -> details=entry
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
        Text("Apps",style=MaterialTheme.typography.headlineMedium)
        Row {
            Button(onClick={adding=true},modifier=Modifier.testTag("apps.add")) { Text("Add app") }
            TextButton(onClick={managing=!managing; archived=false; query=""},modifier=Modifier.testTag("apps.manage")) { Text(if (managing) "Done" else "Manage apps") }
        }
        if (review.isNotEmpty() && snapshot.conflict==null) {
            TextButton(onClick={reviewing=true},modifier=Modifier.testTag("apps.review")) {
                Text("Review previous apps (${review.distinctBy { it.id }.size})")
            }
        }
        if (snapshot.conflict != null) TextButton(onClick={resolving=true}) { Text("Review changes from another device") }
        else if (snapshot.pending || message.isNotEmpty()) TextButton(onClick={scope.launch { refresh() }}) { Text("Sync now") }
        if (message.isNotEmpty()) Text(message)
        if (managing) {
            OutlinedTextField(query,{query=it},label={Text("Search apps")})
            Row {
                listOf("active","archived").forEach { tab ->
                    FilterChip(selected=archived==(tab=="archived"),onClick={archived=tab=="archived"},
                        label={Text(tab.replaceFirstChar { it.uppercase() }+" ("+displayed.count { it.state==tab }+")")})
                }
            }
        }
        val synced = if (!managing || archived) emptyList() else sources.filter { source ->
            source.tag == "apps.private.link" && review.any { it.definition == source.definition } &&
                entries.none { it.id == source.definition.id } &&
                (source.definition.name + " " + source.definition.description).contains(query,true)
        }
        synced.forEach { source ->
            TextButton(onClick=source.open,modifier=Modifier.testTag("review."+source.definition.id)) {
                Text("Review synced NSite · " + source.definition.name)
            }
        }
        val visible=displayed.filter { it.state == (if (archived) "archived" else "active") && (it.name+" "+it.description).contains(query,true) }
        if (visible.isEmpty() && synced.isEmpty()) Text(if (managing) "No matching apps" else "Add an app to get started.")
        AppsGrid {
            visible.forEachIndexed { index,entry -> key(entry.id) {
                val source = sources.firstOrNull { it.definition.id == entry.id }
                var menu by remember { mutableStateOf(false) }
                val installedOnly = entry in installations
                val category = when {
                    source?.tag in listOf("apps.private","apps.private.link") || entry.definition.kind == "nsite" -> "NSite"
                    entry.definition.kind == "napplet" || source?.tag == "apps.generic" -> "Naplet"
                    else -> ""
                }
                AppsCard(entry.name,entry.description,if (installedOnly) "$category · Installed" else category,source?.tag ?: "apps.item",
                    logos=listOfNotNull(entry.thumbnail?.let(LauncherLogoSource::parse)),onOpen={open(entry)}) {
                    Box {
                        TextButton(onClick={menu=true},modifier=Modifier.testTag("options."+entry.id)) { Text("•••  Options") }
                        DropdownMenu(menu,{menu=false}) {
                            @Composable fun action(title: String, run: () -> Unit) {
                                DropdownMenuItem(text={Text(title)},onClick={menu=false; run()})
                            }
                            action("Open") { open(entry) }
                            val updater = if (entry.definition.kind == "nsite") {
                                trustedSite(entry)?.let { site ->
                                    sources.singleOrNull { it.definition.id == "file:${runtime.workspace.id}/${site.file}" }
                                }
                            } else source
                            updater?.updateSite?.let { update ->
                                action("Update to latest") {
                                    update(if (entry.definition.kind == "nsite") entry.destination else null)
                                }
                            }
                            if (installedOnly) action("Add to library") { replace(entry) }
                            action(if (installedOnly) "Edit and add" else "Edit") { edit=entry }
                            if (!installedOnly) action("Change thumbnail") { edit=entry }
                            action("App details") { details=entry }
                            action(if (archived) "Restore" else "Archive") { replace(entry.copy(state=if (archived) "active" else "archived")) }
                            fun move(to: Int) {
                                val reordered=entries.toMutableList()
                                val target=entries.indexOf(visible[to])
                                reordered.remove(entry); reordered.add(target,entry)
                                save(reordered.mapIndexed { i,e -> e.copy(order=i.toLong()) })
                            }
                            if (!installedOnly && index>0) action("Move earlier") { move(index-1) }
                            if (!installedOnly && index<visible.lastIndex && visible[index+1] in entries) action("Move later") { move(index+1) }
                            if (installedOnly) action("Hide on this device") { save(entries, reviewed=listOf(entry)) }
                            else action("Remove from library") { removing=entry }
                        }
                    }
                }
            } }
        }
    }
    if (adding) AddApp(model,sources,entries,marketplace,fileActions,message,{adding=false}) { def ->
        val old=entries.find { it.id==def.id }
        replace(old?.copy(definition=def,state="active") ?: AppEntry(def,order=(entries.maxOfOrNull { it.order } ?: -1)+1))
    }
    edit?.let { entry -> AppEditor(model,entry,message,{edit=null}) { replace(it) } }
    details?.let { e ->
        val d=e.definition
        val available = sources.any { it.definition.id==e.id && it.available } || d.kind=="web" || (d.kind=="nsite" && trustedSite(e)!=null) || marketplace.installed(d)
        AlertDialog(onDismissRequest={details=null},title={Text(e.name)},text={Text(listOfNotNull(
            e.description,"Source · "+d.ref,d.publisher?.let { "Publisher · $it" },d.version?.let { "Version · $it" },
            "Permissions · "+d.permissions.joinToString().ifEmpty { "None declared" },
            if (available) "Available here" else "Unavailable here. Check workspace access or installation.",
            if (snapshot.pending) "Waiting to sync" else "Personal library").joinToString("\n\n"))},
            confirmButton={TextButton(onClick={details=null}) { Text("Done") }})
    }
    removing?.let { e -> AlertDialog(onDismissRequest={removing=null},title={Text("Remove ${e.name}?")},
        text={Text("The app and its data will stay intact.")},confirmButton={TextButton(onClick={replace(e.copy(state="removed"))}) { Text("Remove") }},
        dismissButton={TextButton(onClick={removing=null}) { Text("Cancel") }}) }
    if (reviewing && review.isNotEmpty()) AppSheet("Review previous apps",{reviewing=false}) {
        Text("Choose which listing to keep. Your files and installations stay on this device.")
        review.groupBy { it.id }.forEach { (id,candidates) ->
            val existing=entries.find { it.id==id }
            Text(id,style=MaterialTheme.typography.labelSmall)
            if (existing!=null) {
                Text("Personal library",style=MaterialTheme.typography.titleMedium)
                ListingSummary(existing)
            }
            TextButton(onClick={save(entries,reviewed=candidates)},modifier=Modifier.testTag("keep.$id")) {
                Text(if (existing==null) "Leave out of Apps" else "Keep my personal listing")
            }
            candidates.forEach { candidate ->
                Text("Previous listing",style=MaterialTheme.typography.titleMedium)
                ListingSummary(candidate)
                val valid=runCatching { candidate.validate() }.isSuccess
                TextButton(enabled=valid,onClick={replace(candidate)},modifier=Modifier.testTag("accept.$id")) {
                    Text(when { !valid -> "Cannot verify listing"; existing!=null -> "Use previous listing"; else -> "Add to library" })
                }
            }
            HorizontalDivider()
        }
    }
    if (resolving) snapshot.conflict?.let { remote -> ResolveApps(entries,remote,{resolving=false}) { save(it,true) } }
}

@Composable private fun AppSheet(title: String, close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest=close) {
        Surface(shape=MaterialTheme.shapes.large) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(18.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Text(title,style=MaterialTheme.typography.titleLarge)
                content()
                TextButton(onClick=close) { Text("Cancel") }
            }
        }
    }
}

@Composable private fun ListingSummary(entry: AppEntry) {
    Text(listOf(entry.name,entry.description,entry.destination,entry.thumbnail ?: "No thumbnail",
        "${entry.state} · order ${entry.order}").filter { it.isNotEmpty() }.joinToString("\n"))
}

@Composable private fun ResolveApps(local: List<AppEntry>, remote: List<AppEntry>, close: () -> Unit, save: (List<AppEntry>) -> Unit) {
    val choices = remember(local,remote) { mutableStateMapOf<String,AppEntry>() }
    val groups = (local+remote).distinct().groupBy { it.id }
    AppSheet("Review both versions",close) {
        groups.filterValues { it.size>1 }.forEach { (id,options) ->
            Text(id)
            options.forEachIndexed { i,e ->
                TextButton(onClick={choices[id]=e}) {
                    Text((if (i==0) "This device" else "Other device")+" · ${e.name} · ${e.state} · ${e.order}\n${e.description}\n${e.destination}\n${e.thumbnail.orEmpty()}"+if (choices[id]==e) " ✓" else "")
                }
            }
        }
        Button(enabled=groups.all { it.value.size==1 || it.key in choices },onClick={
            save(groups.map { choices[it.key] ?: it.value.first() })
        }) { Text("Save reviewed library") }
    }
}

@Composable private fun AppEditor(model: AppModel, entry: AppEntry, message: String, close: () -> Unit, save: (AppEntry) -> Unit) {
    var name by remember { mutableStateOf(entry.name) }
    var description by remember { mutableStateOf(entry.description) }
    var destination by remember { mutableStateOf(entry.destination) }
    var image by remember { mutableStateOf(entry.thumbnail.orEmpty()) }
    var imageChanged by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    AppSheet("Edit app",close) {
        OutlinedTextField(name,{name=it},label={Text("Name")})
        OutlinedTextField(description,{description=it},label={Text("Description")})
        if (entry.definition.editableDestination) OutlinedTextField(destination,{destination=it},label={Text("Destination")})
        OutlinedTextField(image,{image=it; imageChanged=true},label={Text("Thumbnail URL")})
        studio.otherstuff.ambulando.app.ui.deck.LauncherLogo(listOfNotNull(LauncherLogoSource.parse(image)),name,56.dp)
        TextButton(onClick={image=""; imageChanged=true}) { Text("Clear thumbnail") }
        ThumbnailUpload(model) { image=it; imageChanged=true }
        if (error.isNotEmpty() || message.isNotEmpty()) Text(error.ifEmpty { message })
        Button(onClick={
            try {
                val overrides=buildJsonObject {
                    entry.overrides.forEach { (k,v) -> put(k,v) }
                    if (name != entry.name) put("name",name.trim())
                    if (description != entry.description) put("description",description)
                    if (destination != entry.destination) put("destination",appAddress(destination))
                    if (imageChanged) put("thumbnail_url",if (image.isBlank()) JsonNull else JsonPrimitive(appAddress(image)))
                }
                save(entry.copy(overrides=overrides).also { it.validate() })
            } catch (_: Exception) { error="Enter a name and valid HTTPS addresses." }
        }) { Text("Save") }
    }
}

@Composable private fun AddApp(model: AppModel, sources: List<LaunchApp>, entries: List<AppEntry>, marketplace: Marketplace,
    fileActions: @Composable ((AppDefinition) -> Unit) -> Unit, notice: String, close: () -> Unit, add: (AppDefinition) -> Unit) {
    val runtime = model.active ?: return
    val workspace = runtime.workspace
    val service = remember(runtime) { WorkspaceOffers(model.towerAPI(runtime.connection),workspace.id,workspace.appNpub) }
    var tab by remember { mutableStateOf("Explore") }
    var query by remember { mutableStateOf("") }
    var link by remember { mutableStateOf("") }
    var offers by remember { mutableStateOf<Offers?>(null) }
    var error by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<AppDefinition?>(null) }
    var curate by remember { mutableStateOf<Pair<WorkspaceOffer?,AppDefinition?>?>(null) }
    var counter by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    fun request(change: Pair<WorkspaceOffer?,AppDefinition?>?=null) {
        offers=null
        error=""
        scope.launch {
            runtime.sync.engine.enqueue("apps-offers:${workspace.id}",SyncPriority.VISIBLE,true) {
                try {
                    check(model.active === runtime && !model.viewLocked)
                    if (change != null) service.change(change.first,change.second)
                    val result=service.load()
                    if (model.active === runtime && !model.viewLocked) offers=result
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { offers=null; error="Workspace library unavailable. Check access and retry." }
            }
        }
    }
    AppDiscoveryEffect(tab=="Workspace",runtime,counter) {
        while (isActive) { request(); delay(30000) }
    }
    AppSheet("Add app",close) {
        Row {
            listOf("Explore","Workspace").forEach { name -> FilterChip(tab==name,{tab=name;error=""},{Text(name)}) }
        }
        Row {
            listOf("From link","From file").forEach { name -> FilterChip(tab==name,{tab=name;error=""},{Text(name)}) }
        }
        if (tab == "Explore") Text("Add installed NSites and Naplets below. Use From link for an NSite address or From file for a Naplet.")
        if (notice.isNotEmpty()) Text(notice)
        if (error.isNotEmpty()) Text(error)
        when (tab) {
            "From link" -> {
                OutlinedTextField(link,{link=it},label={Text("HTTPS link or NSite address")})
                Button(onClick={
                    try {
                        val url=appAddress(link)
                        val host=java.net.URI(url).host
                        val kind=if (host.endsWith(".ambulando")) "nsite" else "web"
                        // Reuse the verified package identity for its root alias.
                        val packageSite = sources.singleOrNull {
                            it.installed && it.definition.kind == "file" && it.definition.description == host &&
                                url == "https://$host/"
                        }?.definition
                        selected = packageSite?.let { savedSite(entries,it)?.definition ?: it } ?: AppDefinition(kind,url,host)
                    } catch (_: Exception) { error="Enter an HTTPS link without credentials." }
                }) { Text("Continue") }
            }
            "From file" -> fileActions(add)
            else -> {
                OutlinedTextField(query,{query=it},label={Text("Search available apps")})
                val current = offers
                val defs=if (tab=="Workspace") current?.available.orEmpty().map { it.definition }
                    else sources.filter { it.state!="removed" }.map {
                        if (it.installed) savedSite(entries,it.definition)?.definition ?: it.definition else it.definition
                    } + marketplace.releases.map { it.definition }
                if (tab=="Workspace") {
                    TextButton(onClick={counter++}) { Text("Refresh") }
                    if (current?.curate==true) {
                        Text("Offer a personal app to members")
                        entries.filter { e ->
                            e.state=="active" && e.definition.canOffer(workspace.id,
                                sources.any { it.definition.id==e.id && it.available && (it.tag=="apps.generic" || it.tag.startsWith("runtime.app.")) },
                                marketplace.releases)
                        }.forEach { e ->
                            val previous=current.available.find { it.definition.id==e.id }
                            TextButton(onClick={curate=previous to e.definition}) { Text((if (previous==null) "Offer " else "Update offer for ")+e.definition.name) }
                        }
                    }
                }
                defs.distinctBy { it.id }.filter { (it.name+" "+it.description).contains(query,true) }.forEach { def ->
                    val old=entries.find { it.id==def.id }
                    val update=def.kind=="github" && old!=null && old.definition!=def
                    Text(def.name,style=MaterialTheme.typography.titleMedium)
                    if (old==null && sources.any { it.definition.id==def.id && !it.explicit && def.kind!="builtin" }) Text("Review before adding")
                    if (def.description.isNotBlank()) Text(def.description)
                    TextButton(modifier=Modifier.testTag("add."+def.id),enabled=old?.state!="active" || update,onClick={selected=def}) {
                        Text(when { update -> "Review update"; old?.state=="active" -> "Added"; else -> "Add" })
                    }
                    if (tab=="Workspace" && current?.curate==true) TextButton(onClick={
                        curate=current.available.single { it.definition==def } to null
                    }) { Text("Withdraw offer") }
                }
            }
        }
    }
    curate?.let { change ->
        val def=change.second ?: requireNotNull(change.first).definition
        AlertDialog(onDismissRequest={curate=null},title={Text(if (change.second==null) "Withdraw offer?" else "Share with workspace members?")},
            text={Text(def.name+"\n"+def.ref+"\n"+def.description+"\n"+def.thumbnail_url.orEmpty())},
            confirmButton={TextButton(onClick={curate=null;request(change)}) { Text("Confirm") }},
            dismissButton={TextButton(onClick={curate=null}) { Text("Cancel") }})
    }
    selected?.let { def ->
        val release=marketplace.releases.find { it.definition==def }
        val allowed=def.kind!="github" || release!=null && def.permissions.isEmpty()
        AlertDialog(onDismissRequest={selected=null},title={Text("Add ${def.name}?")},
            text={Text(listOfNotNull(def.ref,def.publisher,def.version,release?.commit,"Permissions · "+def.permissions.joinToString().ifEmpty { "None declared" },
                if (!allowed) "Unapproved or unsupported release" else null).joinToString("\n"))},
            confirmButton={TextButton(enabled=allowed,onClick={
                selected=null
                fun accept() { if (release!=null) marketplace.install(release) { add(def) } else add(def) }
                if (tab!="Workspace") accept() else scope.launch {
                    runtime.sync.engine.enqueue("apps-verify:${workspace.id}",SyncPriority.VISIBLE,true) {
                        try {
                            require(service.load().available.any { it.definition==def })
                            withContext(Dispatchers.Main) {
                                if (scope.isActive && model.active===runtime && !model.viewLocked) accept()
                            }
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { offers=null; error="Offer or access changed. Refresh the workspace library." }
                    }
                }
            }) { Text("Add to library") }},dismissButton={TextButton(onClick={selected=null}) { Text("Cancel") }})
    }
}
