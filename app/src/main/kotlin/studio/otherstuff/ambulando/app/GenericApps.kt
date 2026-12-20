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
@Composable internal fun GenericApps(model: AppModel, content: @Composable (List<LaunchApp>, @Composable (NappletRuntimeSync?, (studio.otherstuff.ambulando.core.crypto.AppDefinition) -> Unit) -> Unit) -> Unit) {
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
    var link by remember(boundary) { mutableStateOf("") }
    var error by remember(boundary) { mutableStateOf<String?>(null) }; var busy by remember(boundary) { mutableStateOf(false) }
    var installed by remember(boundary) { mutableStateOf<List<Pair<FileRecord,GenericNapplet.Binding>>>(emptyList()) }
    val files = rememberShownQuery(runtime.store, emptyList<FileRecord>(), boundary, matches = ScreenInvalidation.files(w.id)) { runtime.store.reader.files(w.id) }
    suspend fun inspect(id: String): Pair<FileRecord,String> = runtime.sync.genericNappletRead(id) {
        val api=model.fileNappletAPI(c,runtime.directTransport).fencedArtefactAPI(runtime.store.reader,runtime.workspace,id) { model.active === runtime && services.unlocked }; val file=api.artefactFile(w.id,w.appNpub,id)
        require(!file.accessRemoved && !file.archived && file.raw.string("record_state")!="deleted")
        val list=api.genericNappletHead(w.id,w.appNpub,id); val version=list.versions.single { it.id==list.currentVersionId }
        require(version.contentType?.substringBefore(';')=="text/html")
        val bytes=api.fileVersionBytes(w.id,w.appNpub,id,version); val html=GenericJson.text(bytes)
        FileNapplet.verifiedHTML(bytes,html,requireNotNull(version.sizeBytes),requireNotNull(version.sha256))
        file to html
    }
    suspend fun verify(id: String): Pair<FileRecord,GenericNapplet.Binding> {
        val (file,html)=inspect(id)
        return file to requireNotNull(GenericNapplet.parse(html,file.raw.obj("metadata") ?: JsonObject(emptyMap())))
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
    content(installed.distinctBy { it.first.id }.map { (file,b) ->
        LaunchApp(studio.otherstuff.ambulando.core.crypto.AppDefinition("file","${w.id}/${file.id}",b.title),
            "apps.generic", explicit = true, available = services.unlocked && !w.accessRemoved && !file.accessRemoved) {
            services.open(WorkRoute.File(w.id,file.id))
        }
    }) { sync, add ->
        var review by remember { mutableStateOf<Pair<String,JsonObject>?>(null) }
        var publisher by remember { mutableStateOf(c.signerNpub) }
        val selected=review
        if (selected==null) {
            Text("Choose an existing file or paste a file link.")
            files.filter { !it.accessRemoved && !it.archived && ArtefactType.of(it)==ArtefactType.HTML }.take(30).forEach { f ->
                TextButton(onClick={link=f.id}) { Text(f.displayName) }
            }
            OutlinedTextField(link,{link=it},label={Text("File link or UUID")},modifier=Modifier.testTag("apps.nappletLink"))
        } else {
            Text("Install ${NappletRuntimeProtocol.text(selected.second,"title")}? This changes the workspace installation and requires publication authority.")
            OutlinedTextField(publisher,{publisher=it},label={Text("Authorized publisher npub")})
        }
        error?.let { Text(it) }
        TextButton(enabled=!busy && link.isNotBlank(),modifier=Modifier.testTag("apps.addNapplet"),onClick={
            busy=true
            scope.launch {
                try {
                    error=null
                    val id=genericFileId(link,c.origin,w.id)
                    if (selected!=null) {
                        require(selected.first==id)
                        val installedApp=requireNotNull(sync).installFile(id,publisher.trim(),selected.second)
                        check(model.active===runtime && services.unlocked)
                        add(studio.otherstuff.ambulando.core.crypto.AppDefinition("napplet","${w.id}/${installedApp.id}",
                            NappletRuntimeProtocol.text(installedApp.manifest,"title")))
                        sync.refresh()
                    } else {
                        val (file,html)=inspect(id)
                        require(file.id==id && file.workspaceId==w.id)
                        check(model.active===runtime && services.unlocked)
                        val manifest=runCatching { NappletRuntimeProtocol.parse(html) }.getOrNull()
                        if (manifest!=null) {
                            requireNotNull(sync)
                            review=id to manifest
                        } else {
                            val binding=requireNotNull(GenericNapplet.parse(html,file.raw.obj("metadata") ?: JsonObject(emptyMap())))
                            runtime.store.writer.upsertFiles(w.id,listOf(file))
                            setPinned(true,file.id)
                            add(studio.otherstuff.ambulando.core.crypto.AppDefinition("file","${w.id}/$id",binding.title))
                        }
                    }
                } catch(e: CancellationException) { throw e }
                catch(_: Exception) { error="Cannot verify this file or its permissions. Check access and try again." }
                finally { busy=false }
            }
        }) { Text(if (selected==null) "Continue" else "Install and add") }
    }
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
