package studio.otherstuff.ambulando.app

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import studio.otherstuff.ambulando.core.surfaces.WorkspaceAgentRecord
import studio.otherstuff.ambulando.core.surfaces.refreshAgents
import studio.otherstuff.ambulando.core.sync.SyncPriority
import studio.otherstuff.ambulando.core.transport.*
import java.util.UUID

/** Permission is a deliberate recipient choice, separate from installing an agent
 * or starting an empty inbox. Cached state renders without a network dependency. */
@Composable internal fun AgentInboxPermission(model:AppModel,agent:WorkspaceAgentRecord,channels:List<String>) {
    val runtime=model.active ?: return
    if(runtime.freshDocumentBegin==null) return
    val services=studio.otherstuff.ambulando.app.ui.nav.LocalAppServices.current
    val allowed=agent.raw.bool("inbox_updates_allowed")==true
    val verified=agent.raw.bool("fresh_runtime_verified")==true
    var requested by remember(runtime.boundary.id,agent.id) {mutableStateOf<Boolean?>(null)}
    var busy by remember {mutableStateOf(false)}
    var error by remember {mutableStateOf<String?>(null)}
    var mutation by remember {mutableStateOf(UUID.randomUUID().toString())}
    Checkbox(checked=allowed,enabled=services.unlocked && (verified || allowed),modifier=Modifier.testTag("agents.inbox.permission"),onCheckedChange={requested=it;error=null;mutation=UUID.randomUUID().toString()})
    val enabled=requested ?: return
    fun current()=model.active===runtime
    AlertDialog(onDismissRequest={if(!busy) requested=null},title={Text(if(enabled) "Allow inbox updates?" else "Stop inbox updates?")},text={
        Text(error ?: if(enabled) "Allow ${agent.displayName} to read your notification rules and write inbox updates. This grants no access to your messages, files or other sources." else "This agent will lose permission to read your inbox rules and produce updates. Your existing inbox remains available.")
    },confirmButton={TextButton(enabled=!busy,onClick={
        busy=true;error=null
        model.act {
            try {
                runtime.engine.perform("agent-inbox-grant:${agent.id}",SyncPriority.USER) {
                    check(current()) {"Workspace changed"}
                    val api=model.fileNappletAPI(runtime.connection,runtime.directTransport) {check(current())}
                    api.client.request(method="PUT",path=TowerAPI.base(runtime.workspace.id)+"/workspace-agents/${agent.id}/notification-producer-grant",appNpub=runtime.workspace.appNpub,
                        jsonBody=jsonObjectOf("enabled" to enabled,"expected_row_version" to agent.raw["inbox_grant_row_version"],"mutation_id" to mutation).toString().toByteArray())
                    check(current())
                    runtime.sync.refreshAgents(runtime.connection,runtime.workspace,channels,force=true)
                }
                if(current()) requested=null
            } catch(cancel:kotlinx.coroutines.CancellationException) {throw cancel}
            catch(failure:Exception) {if(current()) error=failure.message ?: "Could not save permission. Retry or refresh."}
            finally {if(current()) busy=false}
        }
    }) {Text(if(busy) "Saving…" else if(enabled) "Allow" else "Stop")}},dismissButton={TextButton(enabled=!busy,onClick={requested=null}) {Text("Cancel")}})
}
