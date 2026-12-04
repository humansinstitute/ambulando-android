package studio.otherstuff.ambulando.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import studio.otherstuff.ambulando.app.ui.nav.LocalAppServices
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.sync.SyncPriority
import studio.otherstuff.ambulando.core.transport.*
import java.time.Instant
import java.util.UUID

@Composable internal fun FileOrganization(model:AppModel,channelId:String,folders:List<FolderRecord>,parentId:String?=null,folder:FolderRecord?=null,file:FileRecord?=null) {
    val runtime=model.active ?: return
    val services=LocalAppServices.current
    if(runtime.freshDocumentBegin==null || !services.unlocked) return
    val channel=model.channels.firstOrNull {it.id==channelId && !it.accessRemoved} ?: return
    if(channel.raw.bool("can_write")!=true && channel.raw.bool("can_manage")!=true) return
    var action by remember(runtime.boundary.id,folder?.id,file?.id,parentId) {mutableStateOf<String?>(null)}
    var menu by remember {mutableStateOf(false)}
    if(folder==null && file==null) TextButton(onClick={action="create"},modifier=Modifier.testTag("files.createFolder")){Text("New folder")}
    else Box {
        TextButton(onClick={menu=true},modifier=Modifier.testTag(if(folder!=null)"files.folderActions" else "files.organize")){Text("Edit")}
        DropdownMenu(expanded=menu,onDismissRequest={menu=false}) {
            DropdownMenuItem(text={Text("Rename and move")},onClick={menu=false;action="edit"})
            DropdownMenuItem(text={Text(if(folder?.archived==true || file?.archived==true)"Restore" else "Archive")},onClick={menu=false;action="archive"})
            if(folder!=null && (folder.raw.string("created_by_actor_npub")==runtime.connection.signerNpub || channel.raw.bool("can_manage")==true))
                DropdownMenuItem(text={Text("Delete empty folder")},onClick={menu=false;action="delete"})
        }
    }
    val cachedFolders by remember(runtime,channelId) {runtime.store.liveQuery({it.workspaceId==runtime.workspace.id && it.table in setOf(StoreTable.FOLDERS,StoreTable.ACCESS)}) {runtime.store.reader.folders(runtime.workspace.id,channelId)}}.collectAsState(folders)
    action?.let {operation -> FileOrganizationDialog(model,channelId,cachedFolders,parentId,folder,file,operation) {action=null} }
}

@Composable private fun FileOrganizationDialog(model:AppModel,channel:String,folders:List<FolderRecord>,parent:String?,folder:FolderRecord?,file:FileRecord?,operation:String,close:()->Unit) {
    val runtime=model.active ?: return
    val workspace=runtime.workspace;val connection=runtime.connection
    var name by remember {mutableStateOf(folder?.title ?: file?.displayName ?: "")}
    var description by remember {mutableStateOf(folder?.raw?.string("description") ?: file?.description ?: "")}
    var target by remember {mutableStateOf(folder?.parentFolderId ?: file?.folderId ?: parent)}
    var busy by remember {mutableStateOf(false)}
    var error by remember {mutableStateOf<String?>(null)}
    val request=remember {UUID.randomUUID().toString()}
    fun current()=model.active===runtime && model.workspace?.id==workspace.id
    fun submit() {
        busy=true;error=null
        model.act {
            try {
                runtime.engine.perform("file-organization:$channel",SyncPriority.USER) {
                    check(current());model.identity.requireSigner(connection.signerNpub)
                    val api=model.fileNappletAPI(connection,runtime.directTransport) {check(current())}
                    val base=TowerAPI.base(workspace.id)
                    val endpoint=if(operation=="create") "$base/channels/$channel/file-folders" else if(folder!=null) "$base/file-folders/${folder.id}" else "$base/files/${file!!.id}"
                    val method=if(operation=="create")"POST" else if(operation=="delete")"DELETE" else "PATCH"
                    val fields=mutableListOf<Pair<String,Any?>>("client_request_id" to request)
                    if(folder!=null || file!=null) fields+="row_version" to (folder?.rowVersion ?: file!!.rowVersion)
                    if(operation in setOf("create","edit")) {
                        fields+=(if(file!=null)"display_name" else "title") to name.trim()
                        fields+="description" to description
                        fields+=(if(file!=null)"folder_id" else "parent_folder_id") to target
                    }
                    if(operation=="archive") fields+="archived_at" to if(folder?.archived==true || file?.archived==true) null else Instant.now().toString()
                    val response=api.client.exchange(method,endpoint,workspace.appNpub,jsonObjectOf(*fields.toTypedArray()).toString().toByteArray())
                    if(response.status !in 200..299) throw TowerError.Http(response.status,parseJsonObjectOrNull(response.body)?.string("code"),null)
                    check(current())
                    val result=parseJsonObject(response.body,"file organization")
                    result.obj("folder")?.let {runtime.store.writer.upsertFolders(workspace.id,channel,listOf(FolderRecord.parse(it)),complete=false)}
                    result.obj("file")?.let {runtime.store.writer.upsertFiles(workspace.id,listOf(FileRecord.parse(it)))}
                    if(operation=="delete") runtime.store.writer.markAccessRemoved(workspace.id,AccessTarget.Folder(requireNotNull(folder).id))
                }
                if(current())close()
            } catch(e:kotlinx.coroutines.CancellationException){throw e}
            catch(e:Exception){if(current())error=e.message ?: "Could not save. Your entries are kept."}
            finally {busy=false}
        }
    }
    AlertDialog(onDismissRequest={if(!busy)close()},title={Text(when(operation){"create"->"New folder";"archive"->if(folder?.archived==true || file?.archived==true)"Restore item?" else "Archive item?";"delete"->"Delete empty folder?";else->"Rename and move"})},text={Column(Modifier.fillMaxWidth().heightIn(max=420.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        if(operation in setOf("create","edit")) {
            OutlinedTextField(name,{name=it},label={Text("Name")},singleLine=true,enabled=!busy,modifier=Modifier.testTag("files.organization.name"))
            OutlinedTextField(description,{description=it},label={Text("Description")},enabled=!busy)
            Text("Destination folder")
            Text("Channel root",Modifier.fillMaxWidth().clickable {target=null}.padding(8.dp),color=if(target==null)MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
            LazyColumn {items(folders.filter {it.id!=folder?.id && !it.deleted && !it.accessRemoved && !it.archived},key={it.id}) {item ->
                Text(item.title,Modifier.fillMaxWidth().clickable {target=item.id}.padding(8.dp),color=if(target==item.id)MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
            }}
        } else if(operation=="delete") Text("The folder must be empty. Source files and their version history are kept.")
        else Text("This changes its place in the file list. File contents, identities and version history are kept. Use Show archived to restore it.")
        error?.let {Text(it,color=MaterialTheme.colorScheme.error)}
    }},confirmButton={TextButton(enabled=!busy && (operation !in setOf("create","edit") || name.isNotBlank()),onClick=::submit){Text(if(busy)"Saving…" else if(operation=="delete")"Delete" else "Save")}},dismissButton={TextButton(enabled=!busy,onClick=close){Text("Cancel")}})
}
