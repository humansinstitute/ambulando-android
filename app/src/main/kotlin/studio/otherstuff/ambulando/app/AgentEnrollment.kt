package studio.otherstuff.ambulando.app

import studio.otherstuff.ambulando.core.sync.verifyPersonalChoice
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import studio.otherstuff.ambulando.core.appdata.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.surfaces.refreshAgents
import studio.otherstuff.ambulando.core.transport.*

/** Setup is an explicit online owner operation; the surrounding directory still
 * renders from SQLite while discovery and approval run in the sync scheduler. */
@Composable internal fun AgentEnrollment(model:AppModel) {
    val runtime=model.active ?: return
    if(runtime.freshDocumentBegin==null) return
    val services=studio.otherstuff.ambulando.app.ui.nav.LocalAppServices.current
    var open by remember(runtime.boundary.id) {mutableStateOf(false)}
    TextButton(enabled=services.unlocked && runtime.canSend,onClick={open=true},modifier=Modifier.testTag("agents.connect")) {Text("Connect agent")}
    if(open) AgentEnrollmentDialog(model,close={open=false})
}

/** The existing enrollment, fixed to the viewer's own Inbox channel with contribution access (proposals need it).
 * [onConnected] runs only after the host's receipt; the Inbox binds its Chief of Staff from that review. */
@Composable internal fun InboxAgentEnrollment(model:AppModel,inboxChannelId:String,preferredAgentNpub:String?,
    onConnected:suspend (FreshCoreAgentEnrollment.Review)->Unit,close:()->Unit) =
    AgentEnrollmentDialog(model,close,fixedChannel=inboxChannelId,requireEditing=true,preferredAgentNpub=preferredAgentNpub,onConnected=onConnected)

@Composable private fun AgentEnrollmentDialog(model:AppModel,close:()->Unit,fixedChannel:String?=null,requireEditing:Boolean=false,
    preferredAgentNpub:String?=null,onConnected:(suspend (FreshCoreAgentEnrollment.Review)->Unit)?=null) {
    val runtime=model.active ?: return
    val boundary=runtime.boundary
    var dismissed by remember {mutableStateOf(false)}
    fun current()=model.active===runtime && !dismissed
    // Bindings carry the exact installed profile this workspace's runtime verified, never a bundled default.
    val verifiedSchema by produceState<String?>(null,boundary.id) {
        value=withContext(Dispatchers.IO) { verifiedCoreMode(model.catalog,boundary)?.let { AmbulandoCorePackage.verified(flexibleLong(it["manifest_version"]),it.string("manifest_sha256")) }?.schemaJson }
    }
    val schema=verifiedSchema ?: return
    val controller=remember(boundary.id,schema) {
        val raw=TowerClient(TowerOrigin(boundary.origin),model.coreSetupTransport(),model.identity)
        val backendBoundary=CoreBackendBoundary(boundary.origin,boundary.signerNpub)
        val backend=CoreBackendApi(raw,backendBoundary,checkNotNull(runtime.connection.towerNpub)) {if(current()) backendBoundary else null}
        FreshCoreAgentEnrollment(raw,boundary,backend,schema,{if(current()) boundary else null},FreshCoreSqliteIntentStore(runtime.store)) { bot ->
            runtime.store.reader.verifyPersonalChoice(raw, runtime.connection, runtime.workspace, bot)
        }
    }
    var endpoint by remember {mutableStateOf("")}
    var channels by remember {mutableStateOf<List<ChannelRecord>>(emptyList())}
    var selectedChannel by remember {mutableStateOf<String?>(fixedChannel ?: model.context.channelId)}
    var targets by remember {mutableStateOf<FreshCoreEnrollmentHost.Targets?>(null)}
    var selectedProfile by remember {mutableStateOf<FreshCoreEnrollmentHost.Profile?>(null)}
    var editing by remember {mutableStateOf(requireEditing)}
    var review by remember {mutableStateOf<FreshCoreAgentEnrollment.Review?>(null)}
    var retry by remember {mutableStateOf(false)}
    var busy by remember {mutableStateOf(false)}
    var error by remember {mutableStateOf<String?>(null)}
    var result by remember {mutableStateOf<FreshCoreAgentEnrollment.Result?>(null)}
    var channelMenu by remember {mutableStateOf(false)}
    var profileMenu by remember {mutableStateOf(false)}
    var stage by remember { mutableStateOf("") }
    fun message(failure:Exception):String=when((failure as? TowerError.Http)?.code) {
        "open_personal_inbox"->"Open your Inbox to connect your chosen Chief of Staff."
        "runtime_actor_unavailable"->"Confirm this key belongs to an agent member in Members, then retry."
        "agent_key_missing","key_state_unavailable"->"Ask a key holder to finish rotation and publish missing workspace keys, then retry."
        "agent_groups_pending"->"NStack has not confirmed both Workspace and Agents membership. Refresh Groups and retry without inviting again."
        "runtime_profile_changed"->"Check that this agent is enabled on the original host, then review setup again."
        "watcher_disabled"->"Enable this subscription in Autopilot, then retry."
        "watcher_stopped","watcher_error"->"Check the subscription and watcher logs in Autopilot. Restart the watcher and retry."
        "agent_activity_pending"->"No live signed activity yet. Mention this agent in the selected channel, then retry while it is working."
        "channel_owner_required"->"Only this channel’s owner can connect an agent."
        "workspace_owner_add_agent_required"->"Ask the workspace owner to add this agent, then review the connection again."
        "agent_dm_participant_required"->"Choose a channel, or a direct conversation that already includes this agent."
        "enrollment_plan_expired","enrollment_review_changed","enrollment_policy_changed","enrollment_configuration_changed"->"The setup changed. Review its current state before approving again."
        "app_update_required"->"Review the Ambulando update for this workspace before connecting an agent."
        "enrollment_pending"->"Resume the saved setup before starting another one."
        "consumer_owner_step_up_required","consumer_owner_access_denied"->"Use the identity that owns this Autopilot installation."
        else->if((failure as? TowerError.Http)?.status in setOf(404,503)) "This Autopilot installation is not ready for agent enrollment." else "Could not finish setup. Retry the saved request, or review the current state."
    }
    fun perform(action:suspend ()->Unit) {
        busy=true;error=null;stage=""
        model.act {
            try {runtime.engine.perform("agent-enrollment:${boundary.workspaceId}",studio.otherstuff.ambulando.core.sync.SyncPriority.USER) {withContext(Dispatchers.IO) {check(current()) {"Workspace changed"};action()}}}
            catch(cancel:kotlinx.coroutines.CancellationException) {throw cancel}
            catch(failure:Exception) {if(current()) error=listOf(stage,message(failure)).filter { it.isNotEmpty() }.joinToString(" · ")}
            finally {if(current()) busy=false}
        }
    }
    LaunchedEffect(boundary.id) {
        val cached=runtime.store.reader.channels(boundary.workspaceId).filter {!it.accessRemoved && it.raw.string("archived_at")==null}
        if(current()) channels=cached
        val pending=controller.pending()
        if(current() && pending!=null) {
            if(fixedChannel!=null && pending.channelId!=fixedChannel) error="Another agent setup is saved. Resume it from the agent list before connecting your Inbox."
            else {review=pending;endpoint=pending.hostOrigin;selectedChannel=pending.channelId;retry=true}
        }
    }
    fun dismiss() {if(!busy) {dismissed=true;close()}}
    AlertDialog(onDismissRequest=::dismiss,title={Text(if(review==null) "Connect an agent" else if(retry) "Resume agent setup" else "Review agent connection")},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            if(result!=null) {
                Text("Subscription running. Verified live signed activity from this agent in the selected channel.")
                if(fixedChannel==null) Text("Inbox delivery is a separate permission under Access in the agent’s details.")
            } else if(review!=null) {
                Text("3 · Check the details before approving", style = MaterialTheme.typography.titleSmall)
                val approved=review!!
                AgentEnrollmentSummary(approved.channelName,approved.profileLabel,approved.botNpub,approved.hostOrigin,approved.addsMember,approved.addsEditing)
                if(retry) Text("This approved request is saved. Retrying reuses its exact plan; it does not undo changes already applied.")
            } else {
                Text("1 · Find your Autopilot host", style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(endpoint,onValueChange={endpoint=it;targets=null;selectedProfile=null},label={Text("Autopilot endpoint")},placeholder={Text("https://autopilot.example")},singleLine=true,enabled=!busy,modifier=Modifier.testTag("agents.enrollment.endpoint"))
                Text("Use the configured HTTPS or shared FIPS endpoint. Discovery makes no changes.")
                TextButton(enabled=!busy && endpoint.isNotBlank(),onClick={perform {
                    val host=controller.host(TowerOrigin(endpoint));val loaded=host.targets();val owned=controller.ownedChannels()
                    check(current());targets=loaded;channels=owned
                    selectedProfile=loaded.profiles.firstOrNull {fixedChannel == null || it.npub == preferredAgentNpub}
                    if(fixedChannel!=null) selectedChannel=fixedChannel.takeIf {id->owned.any {it.id==id}}
                    else if(owned.none {it.id==selectedChannel}) selectedChannel=owned.firstOrNull()?.id
                    if(loaded.profiles.isEmpty()) error="No enabled agent is available to this identity."
                    else if(selectedProfile==null) error="Your chosen Chief of Staff is unavailable on this host."
                    else if(fixedChannel!=null && selectedChannel==null) error="Your Inbox is not ready for an agent yet. Open it again after it syncs."
                    else if(owned.isEmpty()) error="No channel owned by this identity is available."
                }},modifier=Modifier.testTag("agents.enrollment.discover")) {Text("Load agents and owned channels")}
                if(targets!=null) {
                    Text("2 · Choose an agent and access", style = MaterialTheme.typography.titleSmall)
                    Box {
                        OutlinedButton(enabled=!busy,onClick={profileMenu=true}) {Text(selectedProfile?.label ?: "Choose agent")}
                        DropdownMenu(profileMenu,onDismissRequest={profileMenu=false}) {targets!!.profiles.filter {fixedChannel == null || it.npub == preferredAgentNpub}.forEach {profile->
                            DropdownMenuItem(text={Text(profile.label)},onClick={selectedProfile=profile;profileMenu=false})
                        }}
                    }
                    if(fixedChannel==null) Box {
                        OutlinedButton(enabled=!busy,onClick={channelMenu=true}) {Text(channels.firstOrNull {it.id==selectedChannel}?.name ?: "Choose channel")}
                        DropdownMenu(channelMenu,onDismissRequest={channelMenu=false}) {channels.forEach {channel->
                            DropdownMenuItem(text={Text(channel.name)},onClick={selectedChannel=channel.id;channelMenu=false})
                        }}
                    } else Text("Channel: your Inbox")
                    if(!requireEditing) Row {Checkbox(checked=editing,onCheckedChange={editing=it},enabled=!busy);Text("Add channel contribution access",Modifier.padding(top=12.dp))}
                    Text(if(requireEditing) "The agent can read and add proposals to your Inbox. Existing grants are preserved; this never adds channel management rights."
                        else "Read access is required. Existing grants are preserved; this never adds channel management rights.")
                }
            }
            if (busy && stage.isNotEmpty()) Text(stage)
            error?.let {Text(it,color=MaterialTheme.colorScheme.error,modifier=Modifier.testTag("agents.enrollment.error"))}
        }
    },confirmButton={
        if(result!=null) TextButton(onClick=::dismiss) {Text("Done")}
        else TextButton(enabled=!busy && (review!=null || targets!=null && selectedProfile!=null && selectedChannel!=null),onClick={
            if(review==null) perform {
                val next=controller.review(controller.host(TowerOrigin(endpoint)),checkNotNull(selectedChannel),checkNotNull(selectedProfile),editing)
                check(current());review=next
            } else perform {
                retry=true
                val approved=review!!
                check(fixedChannel == null || approved.botNpub == preferredAgentNpub)
                val saved=controller.approve(approved, studio.otherstuff.ambulando.core.wsenc.unlockedNip44(model.identity, boundary.signerNpub), bindInbox = onConnected) { stage=it }
                check(current());result=saved;retry=false
                runtime.sync.refreshAgents(runtime.connection,runtime.workspace,channels.map {it.id},force=true)
            }
        },modifier=Modifier.testTag("agents.enrollment.confirm")) {Text(if(busy) "Working…" else if(review==null) "Review connection" else if(retry) "Retry approved setup" else "Approve and connect")}
    },dismissButton={
        Column {
            if(review!=null && retry && !busy && result==null) TextButton(onClick={perform {controller.reviewCurrentState(review!!);check(current());review=null;retry=false;targets=null;selectedProfile=null}}) {Text("Review current setup")}
            TextButton(enabled=!busy,onClick=::dismiss) {Text(if(retry) "Close" else "Cancel")}
        }
    })
}

@Composable internal fun AgentEnrollmentSummary(channel:String,agent:String,npub:String,host:String,addsMember:Boolean,editing:Boolean) {
    Column(verticalArrangement=Arrangement.spacedBy(8.dp),modifier=Modifier.testTag("agents.enrollment.review")) {
        Text("Agent: $agent");Text(npub);Text("Channel: $channel");Text("Autopilot: $host")
        if(addsMember) Text("Add this agent as a workspace member.")
        Text(if(editing) "Allow channel reading and contribution, including messages, tasks, documents and files under channel rules." else "Add channel read access. Existing permissions are preserved.")
        Text("In an encrypted workspace, this shares available workspace keys, including history, with the agent if its current key is missing.")
        Text("Allow app-data signing for this agent in this workspace. Record permissions still apply. The watcher can publish signed progress; it receives no channel management rights.")
        Text("This does not install or upgrade a schema, grant inbox delivery, or start an agent task.")
    }
}
