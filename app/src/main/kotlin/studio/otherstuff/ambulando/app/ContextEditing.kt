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
import studio.otherstuff.ambulando.core.context.WorkContext
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.surfaces.*
import studio.otherstuff.ambulando.core.sync.SyncPriority
import studio.otherstuff.ambulando.core.transport.*
import java.util.UUID

/** Fresh app editing uses ordinary native forms and cached choices; the server checks each confirmed write. */
@Composable internal fun ContextEditing(model: AppModel, scopeId: String, node: ContextNode? = null) {
    val runtime=model.active ?: return
    val services=LocalAppServices.current
    if(runtime.freshDocumentBegin==null || !services.unlocked || node?.accessRemoved==true) return
    val scope=model.scopes.firstOrNull {it.id==scopeId && !it.accessRemoved} ?: return
    if(scope.raw.bool("can_write")!=true && scope.raw.bool("can_manage")!=true) return
    var action by remember(runtime.boundary.id,scopeId,node?.id) {mutableStateOf<String?>(null)}
    var menu by remember {mutableStateOf(false)}
    if(node==null) TextButton(onClick={action="create"},modifier=Modifier.testTag("context.add")) {Text("Add component")}
    else Box {
        TextButton(onClick={menu=true},modifier=Modifier.testTag("context.actions")) {Text("Edit")}
        DropdownMenu(expanded=menu,onDismissRequest={menu=false}) {
            for((id,label) in listOf("create" to "Add child","rename" to "Rename","move" to "Move","links" to "Linked records","delete" to "Delete"))
                DropdownMenuItem(text={Text(label)},onClick={menu=false;action=id})
        }
    }
    val selected=action ?: return
    ContextEditDialog(model,scopeId,node,selected) {action=null}
}

private data class ContextChoice(val id: String,val label: String,val type: String)

@Composable private fun ContextEditDialog(model:AppModel,scopeId:String,node:ContextNode?,action:String,close:()->Unit) {
    val runtime=model.active ?: return
    val boundary=runtime.boundary
    val workspace=runtime.workspace
    val connection=runtime.connection
    var title by remember(boundary.id,node?.id,action) {mutableStateOf(if(action=="rename") node?.component?.title.orEmpty() else "")}
    var parent by remember {mutableStateOf(if(action=="create")node?.id else node?.component?.parentId)}
    var selected by remember {mutableStateOf<ContextChoice?>(null)}
    var choices by remember {mutableStateOf<List<ContextChoice>>(emptyList())}
    var references by remember {mutableStateOf<List<ContextReferenceRecord>>(emptyList())}
    var busy by remember {mutableStateOf(false)}
    var error by remember {mutableStateOf<String?>(null)}
    val requestId=remember {UUID.randomUUID().toString()}
    fun current()=model.active===runtime && model.workspace?.id==workspace.id && model.context.scopeId==scopeId
    LaunchedEffect(boundary.id,scopeId,node?.id,action) {
        val context=WorkContext(scopeId=scopeId)
        if(action=="move") {
            fun flatten(nodes:List<ContextNode>,depth:Int=0):List<ContextChoice> = nodes.flatMap { candidate ->
                if(candidate.id==node?.id) emptyList() else listOf(ContextChoice(candidate.id,"  ".repeat(depth)+candidate.component.title,"component"))+flatten(candidate.children,depth+1)
            }
            choices=flatten(runtime.store.reader.contextTree(workspace.id,scopeId))
        } else if(action=="links") {
            references=runtime.store.reader.contextReferences(workspace.id,requireNotNull(node).id).filter {it.raw.bool("access_removed")!=true}
            choices=runtime.store.reader.tasks(workspace.id,context).filterNot {it.accessRemoved}.map {ContextChoice(it.id,it.title,"task")}+
                runtime.store.reader.docs(workspace.id,context).filterNot {it.accessRemoved}.map {ContextChoice(it.id,it.title,"doc")}+
                runtime.store.reader.files(workspace.id,context).filterNot {it.accessRemoved}.map {ContextChoice(it.id,it.displayName,"file")}
        }
    }
    fun submit(method:String,path:String,body:kotlinx.serialization.json.JsonObject?) {
        if(busy) return
        busy=true;error=null
        model.act {
            try {
                runtime.engine.perform("context-edit:$scopeId",SyncPriority.USER) {
                    check(current()) {"Open the original scope to finish this change."}
                    val api=model.fileNappletAPI(connection,runtime.directTransport) {check(current())}
                    val response=api.client.exchange(method,TowerAPI.base(workspace.id)+path,workspace.appNpub,body?.toString()?.toByteArray())
                    if(response.status !in 200..299) throw TowerError.Http(response.status,parseJsonObjectOrNull(response.body)?.string("code"),null)
                    check(current())
                    val data=parseJsonObject(response.body,"context edit")
                    data.obj("component")?.let { runtime.store.writer.upsertContextComponents(workspace.id,scopeId,listOf(ContextComponentRecord.parse(it)),complete=false) }
                    if(method=="DELETE" && action=="delete") runtime.store.writer.removeContextComponent(workspace.id,requireNotNull(node).id)
                    runtime.sync.refreshContextTree(connection,workspace,scopeId,force=true)
                    node?.let {runtime.sync.refreshContextReferences(connection,workspace,scopeId,it.id,force=true)}
                }
                if(current())close()
            } catch(e:kotlinx.coroutines.CancellationException) {throw e}
            catch(e:Exception) {if(current())error=e.message ?: "Could not save. Your entries are kept."}
            finally {busy=false}
        }
    }
    val base="/scopes/$scopeId/context/components"
    AlertDialog(onDismissRequest={if(!busy)close()},title={Text(when(action){"create"->"Add component";"rename"->"Rename component";"move"->"Move component";"links"->"Linked records";else->"Delete component?"})},text={
        Column(Modifier.fillMaxWidth().heightIn(max=420.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            if(action in setOf("create","rename")) OutlinedTextField(value=title,onValueChange={title=it},label={Text("Name")},singleLine=true,enabled=!busy,modifier=Modifier.testTag("context.name"))
            if(action=="delete") Text("Delete “${node?.component?.title}”? Linked records are kept. Remove its children and links first.")
            if(action=="move") {
                Text("Choose its new parent. The server checks the current tree before saving.")
                Text("Scope root",Modifier.fillMaxWidth().clickable {parent=null}.padding(8.dp),color=if(parent==null)MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                LazyColumn {items(choices,key={it.id}) {choice -> Text(choice.label,Modifier.fillMaxWidth().clickable {parent=choice.id}.padding(8.dp),color=if(parent==choice.id)MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)}}
            }
            if(action=="links") {
                Text("Links grant no access to the source record.")
                LazyColumn {
                    items(references,key={"reference:"+it.id}) {reference ->
                        Row(Modifier.fillMaxWidth()) {
                            Text(reference.resolvedTitle ?: "Linked ${reference.targetTypeName}",Modifier.weight(1f).padding(8.dp))
                            TextButton(enabled=!busy,onClick={submit("DELETE","$base/${node!!.id}/references/${reference.id}",jsonObjectOf("row_version" to reference.rowVersion))}) {Text("Remove")}
                        }
                    }
                    items(choices,key={it.type+it.id}) {choice ->
                        Text("${choice.label} · ${choice.type}",Modifier.fillMaxWidth().clickable {selected=choice}.padding(8.dp),color=if(selected==choice)MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
            error?.let {Text(it,color=MaterialTheme.colorScheme.error)}
        }
    },confirmButton={TextButton(enabled=!busy && when(action){"create","rename"->title.isNotBlank();"links"->selected!=null;else->true},onClick={
        when(action) {
            "create"->submit("POST",base,jsonObjectOf("title" to title.trim(),"parent_id" to parent,"sort_order" to 0,"client_request_id" to requestId))
            "rename"->submit("PATCH","$base/${node!!.id}",jsonObjectOf("title" to title.trim(),"row_version" to node.component.rowVersion,"client_request_id" to requestId))
            "move"->submit("PATCH","$base/${node!!.id}",jsonObjectOf("parent_id" to parent,"row_version" to node.component.rowVersion,"client_request_id" to requestId))
            "delete"->submit("DELETE","$base/${node!!.id}",jsonObjectOf("row_version" to node.component.rowVersion))
            "links"->selected?.let {submit("POST","$base/${node!!.id}/references",jsonObjectOf("target_type" to it.type,"target" to jsonObjectOf("record_id" to it.id),"client_request_id" to requestId))}
        }
    }) {Text(if(busy)"Saving…" else if(action=="delete")"Delete" else if(action=="links")"Add link" else "Save")}},dismissButton={TextButton(enabled=!busy,onClick=close){Text("Cancel")}})
}
