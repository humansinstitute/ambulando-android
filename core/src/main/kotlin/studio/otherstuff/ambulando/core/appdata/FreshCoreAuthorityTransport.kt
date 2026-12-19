package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.transport.*
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import java.util.UUID

/** Native administration over current generic workspace authority and explicit resource grants. */
class FreshCoreAuthorityTransport(
    client: TowerClient, private val boundary: WorkspaceBoundary, private val backend: CoreBackendApi, schema: String,
    currentBoundary: suspend () -> WorkspaceBoundary?, intents: FreshCoreIntentStore, private val next: HttpTransport,
) : HttpTransport {
    private val engine=FreshCorePersonalEngine(client,boundary,backend,schema,currentBoundary,intents)
    private fun actor(member: CoreAuthorityMember)=jsonObjectOf("actor_id" to member.actorId,"npub" to member.npub,"kind" to member.kind,"role" to member.role)
    private fun fail(code: String,status: Int=422): Nothing=throw TowerError.Http(status,code,null)
    override suspend fun send(request: HttpRequest): HttpResponse=withContext(Dispatchers.IO) {
        engine.guard()
        val path=runCatching {java.net.URI(request.url).rawPath}.getOrNull()
        if(path?.startsWith(engine.legacy+"/")!=true) return@withContext next.send(request)
        val url=engine.url(request);val p=url.encodedPath.removePrefix(engine.legacy+"/").split('/')
        val owned=p.firstOrNull()=="groups" || p==listOf("members") && request.method=="POST" ||
            p.size>=3 && p[0] in setOf("scopes","channels") && p[2]=="grants"
        if(!owned) return@withContext next.send(request)
        try {
            if(url.queryParameterNames.any {it !in setOf("limit","cursor")}) throw TowerError.UnsafePath
            val input=engine.input(request)
            val authority=backend.authority(boundary.workspaceId);engine.guard()
            if(p[0]=="groups" || p==listOf("members")) {
                if(request.method=="GET" && p==listOf("groups")) return@withContext engine.response(jsonObjectOf("groups" to authority.groups.map { group ->
                    jsonObjectOf("id" to group.groupId,"group_id" to group.groupId,"name" to group.name,"kind" to group.kind,"membership_managed" to group.membershipManaged,
                        "members" to authority.groupMembers.filter {it.groupId==group.groupId}.map {link -> actor(authority.members.single {it.actorId==link.actorId})})
                },"next_cursor" to null))
                val ops=when {
                    request.method=="POST" && p==listOf("members") -> {
                        engine.fields(input,setOf("member_npub","role","kind"))
                        if(input.string("role") !in setOf(null,"member")) fail("workspace_role_unsupported",501)
                        listOf(CoreAuthorityOperation.AddMember(input.string("member_npub") ?: fail("member_required"),input.string("kind")=="agent"))
                    }
                    request.method=="POST" && p==listOf("groups") -> {
                        engine.fields(input,setOf("name","kind"));val name=input.string("name")?.takeIf {it.isNotBlank()} ?: fail("group_name_required")
                        listOf(CoreAuthorityOperation.CreateGroup(UUID.randomUUID().toString(),name))
                    }
                    p.size in 3..4 && p[0]=="groups" && p[2]=="members" && request.method in setOf("POST","DELETE") -> {
                        val group=engine.uuid(p[1]);if(authority.groups.none {it.groupId==group}) fail("unavailable",404)
                        val add=request.method=="POST"
                        if(add) engine.fields(input,setOf("member_npub","ensure_workspace_member","kind"))
                        val npub=if(add) input.string("member_npub") ?: fail("member_required") else authority.members.singleOrNull {it.actorId==engine.uuid(p[3])}?.npub ?: fail("unavailable",404)
                        val operations=mutableListOf<CoreAuthorityOperation>()
                        if(add && input.bool("ensure_workspace_member")==true && authority.members.none {it.npub==npub}) operations+=CoreAuthorityOperation.AddMember(npub,input.string("kind")=="agent")
                        operations+=CoreAuthorityOperation.GroupMember(group,npub,add);operations
                    }
                    else -> fail("fresh_authority_operation_unsupported",501)
                }
                // The core service rechecks exact owner/current authority revision under its writer lock.
                backend.changeAuthority(backend.authorityIntent(boundary.workspaceId,authority.revision,ops));engine.guard()
                return@withContext engine.response(jsonObjectOf("applied" to true))
            }
            val id=engine.uuid(p[1])
            val graph=engine.graph();val resource=graph.objects("resources")?.singleOrNull {it.string("id")==id} ?: fail("unavailable",404)
            if(resource.obj("effective_permissions")?.bool("manage")!=true) fail("resource_manage_required",403)
            val result=engine.generic("GET","/resources/$id/grants")
            val grants=result.objects("grants") ?: throw TowerError.Malformed("resource grants")
            fun native(grant:JsonObject)=JsonObject(grant+jsonObjectOf("principal" to authority.members.singleOrNull {it.actorId==grant.string("principal_id")}?.let(::actor),"resource_id" to id,"role" to if(p[0]=="scopes") {if(grant.bool("manage")==true) "scope_manager" else if(grant.bool("write")==true) "context_editor" else null} else null,"access_level" to if(grant.bool("manage")==true) "manage" else if(grant.bool("write")==true) "contribute" else "view",
                "permissions" to listOfNotNull(if(grant.bool("read")==true) "channel.read" else null,if(grant.bool("write")==true) "channel.write" else null,if(grant.bool("manage")==true) "channel.manage" else null)))
            if(request.method=="GET" && p.size==3) return@withContext engine.response(jsonObjectOf("grants" to (grants + listOfNotNull(resource.string("owner_actor_id")?.let { owner -> jsonObjectOf("principal_type" to "actor","principal_id" to owner,"read" to true,"write" to true,"manage" to true,"implicit_owner" to true) })).distinctBy {it.string("principal_type") to it.string("principal_id")}.map(::native),"revision" to resource["revision"],"can_manage" to true,"fresh_resource_access" to true,
                "principals" to jsonObjectOf("actors" to authority.members.map(::actor),"groups" to authority.groups.map {jsonObjectOf("id" to it.groupId,"group_id" to it.groupId,"name" to it.name)})))
            if(request.method !in setOf("POST","PUT","DELETE")) throw TowerError.UnsafePath
            input["expected_revision"]?.jsonPrimitive?.content?.let {if(it!=resource["revision"]?.jsonPrimitive?.content) fail("resource_revision_conflict",409)}
            val type=if(p.size==3) input.string("principal_type") else p.getOrNull(3)
            val principal=engine.uuid(if(p.size==3) input.string("principal_id") ?: fail("principal_required") else p.getOrNull(4) ?: fail("principal_required"))
            if(type !in setOf("actor","group")) fail("principal_type_invalid")
            if(type=="actor" && principal==resource.string("owner_actor_id")) fail("resource_owner_grant_immutable",409)
            val nextGrants=grants.filterNot {it.string("principal_type")==type && it.string("principal_id")==principal}.toMutableList()
            if(request.method!="DELETE" && input.bool("revoke")!=true) {
                val role=input.string("role")
                val level=input.string("access_level") ?: when(role){"context_editor"->"contribute";"scope_manager"->"manage";else->role}
                if(level !in setOf("view","contribute","manage")) fail("access_level_invalid")
                nextGrants+=jsonObjectOf("principal_type" to type,"principal_id" to principal,"read" to true,"write" to (level!="view"),"manage" to (level=="manage"))
            }
            val exact=nextGrants.map {jsonObjectOf("principal_type" to it.string("principal_type"),"principal_id" to it.string("principal_id"),"read" to it.bool("read"),"write" to it.bool("write"),"manage" to it.bool("manage"))}
            val mutation=engine.transact("grants:$id:${UUID.randomUUID()}",input) {listOf(jsonObjectOf("kind" to "resource_grants","resource_id" to id,"expected_revision" to resource["revision"],"grants" to exact))}
            val nextRevision=mutation.objects("results")?.singleOrNull {it.string("kind")=="resource_grants"}?.obj("resource")?.get("revision") ?: throw TowerError.Malformed("grant revision")
            val canManage=engine.graph().objects("resources")?.singleOrNull {it.string("id")==id}?.obj("effective_permissions")?.bool("manage")==true
            engine.response(jsonObjectOf("grants" to exact.map(::native),"revision" to nextRevision,"can_manage" to canManage,"fresh_resource_access" to true,
                "principals" to jsonObjectOf("actors" to authority.members.map(::actor),"groups" to authority.groups.map {jsonObjectOf("id" to it.groupId,"group_id" to it.groupId,"name" to it.name)})))
        } catch(e:TowerError.Http) {engine.response(jsonObjectOf("code" to e.code),e.status)}
    }
}
