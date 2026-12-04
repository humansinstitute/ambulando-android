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
import studio.otherstuff.ambulando.core.appdata.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.sync.SyncPriority
import studio.otherstuff.ambulando.core.transport.*

@Composable internal fun HierarchyMoveButton(model:AppModel,resourceId:String,title:String,isScope:Boolean) {
    val runtime=model.active ?: return
    if(runtime.freshDocumentBegin==null) return
    var open by remember(runtime.boundary.id,resourceId) {mutableStateOf(false)}
    TextButton(onClick={open=true},modifier=Modifier.testTag("management.moveParent")){Text(if(isScope)"Move scope…" else "Move channel to another scope…")}
    if(open) HierarchyMoveDialog(model,resourceId,title,isScope) {open=false}
}

@Composable private fun HierarchyMoveDialog(model:AppModel,resourceId:String,title:String,isScope:Boolean,close:()->Unit) {
    val runtime=model.active ?: return
    val connection=runtime.connection;val workspace=runtime.workspace;val boundary=runtime.boundary
    fun current()=model.active===runtime && model.workspace?.id==workspace.id
    val hierarchy=remember(runtime) {
        val raw=TowerClient(TowerOrigin(connection.origin),model.coreSetupTransport(),model.identity)
        val backend=CoreBackendApi(raw,CoreBackendBoundary(boundary.origin,boundary.signerNpub),checkNotNull(connection.towerNpub) {"Verify this backend before moving a resource."}) {
            if(current())CoreBackendBoundary(boundary.origin,boundary.signerNpub) else null
        }
        val schema=FreshCoreHierarchy::class.java.classLoader!!.getResourceAsStream("app-schema/ambulando-core-v1.json")!!.bufferedReader().use {it.readText()}
        FreshCoreHierarchy(raw,boundary,backend,schema,{if(current())boundary else null},FreshCoreSqliteIntentStore(runtime.store))
    }
    var target by remember {mutableStateOf<String?>(null)}
    var review by remember {mutableStateOf<FreshCoreHierarchy.Review?>(null)}
    var busy by remember {mutableStateOf(false)}
    var error by remember {mutableStateOf<String?>(null)}
    var actorNames by remember {mutableStateOf<Map<String,String>>(emptyMap())}
    LaunchedEffect(runtime) {actorNames=runtime.store.reader.directoryMembers(workspace.id).associate {it.actorId to it.label}}
    val choices=model.scopes.filter { !it.accessRemoved && it.kind!="dm" && it.id!=resourceId }
    fun perform(confirm:Boolean) {
        busy=true;error=null
        model.act {
            try {
                runtime.engine.perform("hierarchy-move:$resourceId",SyncPriority.USER) {
                    check(current());model.identity.requireSigner(connection.signerNpub)
                    if(confirm) {
                        hierarchy.confirm(checkNotNull(review));check(current())
                        runtime.sync.refreshWorkspace(connection,workspace,priority=SyncPriority.USER,force=true,refreshChildren=false)
                        if(!isScope) {
                            val native=TowerClient(TowerOrigin(boundary.origin),runtime.readTransport,model.identity)
                            val data=parseJsonObject(native.request(path=TowerAPI.base(workspace.id)+"/channels/$resourceId",appNpub=workspace.appNpub),"moved channel")
                            val channel=ChannelRecord.parse(data.obj("channel") ?: throw TowerError.Malformed("moved channel"))
                            check(current());runtime.store.writer.upsertChannels(workspace.id,channel.scopeId,listOf(channel),complete=false)
                        }
                    } else review=hierarchy.previewPreservingInheritance(resourceId,target)
                }
                if(confirm && current())close()
            } catch(e:kotlinx.coroutines.CancellationException){throw e}
            catch(e:Exception){if(current())error=e.message ?: "Could not move. Review the current access and try again."}
            finally {busy=false}
        }
    }
    AlertDialog(onDismissRequest={if(!busy)close()},title={Text("Move “$title”")},text={Column(Modifier.fillMaxWidth().heightIn(max=420.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        val snapshot=review
        if(snapshot==null) {
            Text("Choose a parent scope. Review who gains or loses access before confirming.")
            if(isScope) Text("Workspace root",Modifier.fillMaxWidth().clickable {target=null}.padding(8.dp),color=if(target==null)MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
            LazyColumn {items(choices,key={it.id}) {scope -> Text(scope.name,Modifier.fillMaxWidth().clickable {target=scope.id}.padding(8.dp),color=if(target==scope.id)MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)}}
        } else {
            Text("Destination: "+(choices.firstOrNull {it.id==snapshot.parentId}?.name ?: "Workspace root"))
            Text("${snapshot.affectedCount} resources affected. Record identities and history are kept.")
            if(snapshot.gained.isEmpty() && snapshot.lost.isEmpty())Text("No access changes.")
            LazyColumn {
                for((label,rows) in listOf("Gains" to snapshot.gained,"Loses" to snapshot.lost)) items(rows,key={label+it.string("actor_id")+it.string("resource_id")}) {row ->
                    val name=actorNames[row.string("actor_id")] ?: "Workspace member"
                    val source=model.scopes.firstOrNull {it.id==row.string("resource_id")}?.name ?: model.channels.firstOrNull {it.id==row.string("resource_id")}?.name ?: "Linked resource"
                    val rights=listOfNotNull(if(row.bool("read")==true)"read" else null,if(row.bool("write")==true)"contribute" else null,if(row.bool("manage")==true)"manage" else null).joinToString(", ")
                    Text("$name — $label $rights on $source",Modifier.padding(vertical=4.dp))
                }
            }
            TextButton(enabled=!busy,onClick={review=null}){Text("Choose another destination")}
        }
        error?.let {Text(it,color=MaterialTheme.colorScheme.error)}
    }},confirmButton={TextButton(enabled=!busy && (isScope || target!=null),onClick={perform(review!=null)}) {Text(if(busy)"Checking…" else if(review==null)"Review access changes" else "Confirm move")}},dismissButton={TextButton(enabled=!busy,onClick=close){Text("Cancel")}})
}
