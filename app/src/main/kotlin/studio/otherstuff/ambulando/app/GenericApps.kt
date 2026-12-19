package studio.otherstuff.ambulando.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.surfaces.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.app.ui.deck.*
import studio.otherstuff.ambulando.app.ui.nav.*

/** Personal File pins are bookmarks, never permission grants or a replacement app catalogue. */
@Composable internal fun GenericApps(model: AppModel, content: @Composable (@Composable () -> Unit, @Composable () -> Unit) -> Unit) {
    val runtime=model.active ?: return
    val c=runtime.connection; val w=runtime.workspace
    val services=LocalAppServices.current
    val scope=rememberCoroutineScope(); val boundary=model.activeBoundaryId
    val pinsState=remember(c.id,w.id) { PinsState(runtime.store,c.id,w.id,scope) }
    DisposableEffect(pinsState) { pinsState.start(); onDispose { pinsState.stop() } }
    val pinResult by pinsState.state.collectAsState()
    val pins=pinResult.value
    val active = studio.otherstuff.ambulando.app.ui.shell.LocalEditorActive.current
    AppDiscoveryEffect(active && services.unlocked && !w.accessRemoved,c.id,w.id) { runtime.sync.refreshPins(c,w) }
    suspend fun setPinned(pinned: Boolean,id: String) {
        check(model.activeBoundaryId==boundary && services.unlocked && !w.accessRemoved)
        val old=runtime.store.reader.pin(c.id,w.id,PinRecord.ResourceType.FILE,id)
        model.writes.submit(WriteIntent(WriteKind.PIN_SET,id,buildJsonObject {
            put("resource_type","file"); put("pinned",pinned); put("expected_row_version",old?.rowVersion ?: 0)
            put("mutation_id",java.util.UUID.randomUUID().toString())
        }),c,w)
    }
    var adding by remember(boundary) { mutableStateOf(false) }; var link by remember(boundary) { mutableStateOf("") }
    var error by remember(boundary) { mutableStateOf<String?>(null) }; var busy by remember(boundary) { mutableStateOf(false) }
    var installed by remember(boundary) { mutableStateOf<List<Pair<FileRecord,GenericNapplet.Binding>>>(emptyList()) }
    val files = rememberShownQuery(runtime.store, emptyList<FileRecord>(), boundary, matches = ScreenInvalidation.files(w.id)) { runtime.store.reader.files(w.id) }
    suspend fun verify(id: String): Pair<FileRecord,GenericNapplet.Binding> = runtime.sync.genericNappletRead(id) {
        val api=model.fileNappletAPI(c,runtime.directTransport).fencedArtefactAPI(runtime.store.reader,runtime.workspace,id) { model.active === runtime && services.unlocked }; val file=api.artefactFile(w.id,w.appNpub,id)
        require(!file.accessRemoved && !file.archived && file.raw.string("record_state")!="deleted")
        val list=api.genericNappletHead(w.id,w.appNpub,id); val version=list.versions.single { it.id==list.currentVersionId }
        require(version.contentType?.substringBefore(';')=="text/html")
        val bytes=api.fileVersionBytes(w.id,w.appNpub,id,version); val html=GenericJson.text(bytes)
        FileNapplet.verifiedHTML(bytes,html,requireNotNull(version.sizeBytes),requireNotNull(version.sha256))
        file to requireNotNull(GenericNapplet.parse(html,file.raw.obj("metadata") ?: JsonObject(emptyMap())))
    }
    val local=remember(runtime) { LocalNappletContent(runtime.store,w,localContentOwner(c,w), { model.active === runtime && services.unlocked }) }
    // Launcher descriptors only; opening always verifies code and current authority in the host.
    val verifiedPins = remember(boundary) { FileDescriptorCache<Pair<FileRecord,GenericNapplet.Binding>>() }
    val ids=(pins.visibleItems.filter { it.pin.resourceType==PinRecord.ResourceType.FILE }.map { it.pin.resourceId } + pins.pending.values.filter { it.isPending && it.payloadObject["pinned"]==JsonPrimitive(true) && it.string("resource_type")=="file" }.mapNotNull { it.targetId }).distinct()
    AppDiscoveryEffect(active && services.unlocked && !w.accessRemoved,boundary,ids,files.filter { it.id in ids }.map { Triple(it.id,it.raw,it.accessRemoved) }) {
        val result=mutableListOf<Pair<FileRecord,GenericNapplet.Binding>>()
        for(id in ids) local.code(id)?.let { cached ->
            GenericNapplet.parse(cached.html,cached.file.raw.obj("metadata") ?: JsonObject(emptyMap()))?.let { result += cached.file to it }
        }
        installed=result.toList()
        result.clear()
        verifiedPins.retain(ids.toSet())
        for(id in ids) try {
            val known = files.firstOrNull { it.id == id }
            if (known?.accessRemoved == true || known?.let { runtime.store.reader.isChannelAccessRemoved(w.id,it.channelId) } == true) {
                verifiedPins.remove(id); continue
            }
            val cached = verifiedPins.get(known)
            val verified = cached ?: runtime.store.reader.withArtefactAccess(runtime.workspace,id,{ model.active === runtime && services.unlocked }) { verify(id) }.also {
                verifiedPins.put(it.first,it)
            }
            result += verified
        } catch(e: CancellationException) { throw e } catch(e: Exception) {
            verifiedPins.remove(id)
            if(transientNappletFailure(e)) local.code(id)?.let { cached ->
                GenericNapplet.parse(cached.html,cached.file.raw.obj("metadata") ?: JsonObject(emptyMap()))?.let { result += cached.file to it }
            }
        }
        if(model.activeBoundaryId==boundary) installed=result
    }
    content({
        PrivateCards(model)
        installed.distinctBy { it.first.id }.forEach { (file,b) -> key("file:${file.id}") {
            AppsCard(b.title, null, "File Napplet", "apps.generic", services.unlocked && !w.accessRemoved && !file.accessRemoved,
                icon=b.icon, onOpen={services.open(WorkRoute.File(w.id,file.id))}, actions={
                    if (LocalAppsManaging.current) TextButton(onClick={scope.launch { try { setPinned(false,file.id) } catch(e: CancellationException) { throw e } catch(_: Exception) { error="The bookmark could not be removed. Saved Files are unchanged." } }},modifier=Modifier.testTag("apps.uninstall")) { Text("Uninstall") }
                })
        } }
    }, {
            if (LocalAppsManaging.current) TextButton(enabled=services.unlocked && !w.accessRemoved,onClick={adding=true},modifier=Modifier.testTag("apps.addNapplet")) { Text("Add napplet") }
            error?.let { Text(it) }
    })
    if(adding) AlertDialog(onDismissRequest={if(!busy) adding=false},title={Text("Add napplet")},text={Column(Modifier.heightIn(max=400.dp).verticalScroll(rememberScrollState())) {
        Text("Choose an existing HTML File, or paste its File link. The File and its data stay in NStack. This list contains locally available Files and may be incomplete.")
        files.filter { ArtefactType.of(it)==ArtefactType.HTML }.take(30).forEach { f -> TextButton(onClick={link=f.id}) { Text(f.displayName) } }
        OutlinedTextField(value=link,onValueChange={link=it},label={Text("File link or UUID")},modifier=Modifier.testTag("apps.nappletLink"))
        error?.let { Text(it) }
    }},confirmButton={TextButton(enabled=!busy,onClick={busy=true; scope.launch {
        try {
            val id=genericFileId(link,c.origin,w.id)
            val (file,_)=verify(id); check(model.activeBoundaryId==boundary && services.unlocked)
            runtime.store.writer.upsertFiles(w.id,listOf(file)); setPinned(true,file.id)
            error=null; adding=false; services.open(WorkRoute.File(w.id,file.id))
        } catch(e: CancellationException) { throw e } catch(e: Exception) { android.util.Log.w("GenericApps","Existing File installation unavailable",e); error="This File could not be verified as a supported napplet. No File or data was created." } finally { busy=false }
    }}) {Text("Add and open")}},dismissButton={TextButton(enabled=!busy,onClick={adding=false}) {Text("Cancel")}})
}

internal fun genericFileId(input: String,origin: String,workspace: String): String {
    val s=input.trim(); if(GenericNapplet.uuid.matches(s)) return s
    val base=java.net.URI(origin); val u=base.resolve(java.net.URI(s))
    require(u.scheme==base.scheme && u.host==base.host && u.port==base.port && u.rawUserInfo==null)
    if(u.rawQuery!=null) {
        require(u.fragment==null)
        val pairs=u.rawQuery.split('&').map { part -> val p=part.split('=',limit=2); require(p.size==2); java.net.URLDecoder.decode(p[0],"UTF-8") to java.net.URLDecoder.decode(p[1],"UTF-8") }
        require(pairs.map { it.first }.distinct().size==pairs.size); val q=pairs.toMap()
        require(q["workspaceid"]==workspace && (u.path=="/flight-deck" || u.path=="/apps" || u.path=="/files"))
        val ids=listOfNotNull(q["nappletFile"],q["artefactid"],q["fileid"]); require(ids.size==1)
        return ids.single().also { require(GenericNapplet.uuid.matches(it)) }
    }
    require(u.fragment==null)
    val route=u.path.split('/').filter { it.isNotEmpty() }
    val id=route.lastOrNull() ?: error("Missing File ID")
    require(route==listOf("files",id) || route==listOf("workspaces",workspace,"files",id))
    return id.also { require(GenericNapplet.uuid.matches(it)) }
}
