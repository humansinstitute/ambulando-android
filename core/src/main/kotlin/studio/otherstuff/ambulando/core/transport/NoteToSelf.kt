package studio.otherstuff.ambulando.core.transport

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.management.ScopeChannelRequests

/** Private, boundary-scoped create uncertainty survives relock and process recreation. It is never a write queue. */
interface SelfNoteJournal {
    suspend fun uncertain(): Boolean
    suspend fun setUncertain(value: Boolean)
}

data class SelfConversation(val scope: ScopeRecord, val channel: ChannelRecord)

/** Explicit Solo action. Caller serializes clicks and supplies its current account/workspace guard. */
suspend fun TowerAPI.openSelfConversation(
    workspace: String, app: String, human: String, journal: SelfNoteJournal, checkCurrent: () -> Unit,
): SelfConversation {
    checkCurrent()
    val me = obj(client.request(path = TowerAPI.base(workspace) + "/me", appNpub = app), "identity")
    checkCurrent()
    SelfChannelAccess.requireHuman(me, human, workspace)
    suspend fun discover(): Pair<List<ScopeRecord>, List<ChannelRecord>> {
        checkCurrent()
        val scopes = pages(TowerAPI.base(workspace) + "/scopes", app, "scopes").map(ScopeRecord::parse)
        checkCurrent()
        require(scopes.all { it.workspaceId == workspace })
        val visible = scopes.filter { it.kind == "dm" && !it.accessRemoved && SelfChannelAccess.active(it.raw) }
        val channels = visible.flatMap { scope ->
            checkCurrent()
            pages(TowerAPI.base(workspace) + "/scopes/${TowerAPI.uuid(scope.id)}/channels", app, "channels").map(ChannelRecord::parse).also { rows ->
                checkCurrent()
                require(rows.all { it.workspaceId == workspace && it.scopeId == scope.id })
            }
        }.filter { SelfChannelAccess.isSelf(it, workspace, human) }.distinctBy { it.id }
        check(channels.size <= 1) { "More than one private Note to self conversation was found. Choose your personal conversation before continuing." }
        return visible to channels
    }
    val (scopes, existing) = discover()
    existing.singleOrNull()?.let { channel ->
        journal.setUncertain(false); checkCurrent()
        return SelfConversation(scopes.single { it.id == channel.scopeId }, channel)
    }
    check(!journal.uncertain()) { "A previous Note to self creation could not be confirmed. Discovery found no conversation yet; no duplicate request was sent. Refresh or ask a workspace manager to check." }
    checkCurrent()
    val scope = scopes.firstOrNull() ?: freshFiles?.ensureDmScope(this,human)
        ?: error("Note to self is unavailable: this workspace has no direct-message scope.")
    // The existing create route has no idempotency contract. Persist uncertainty BEFORE crossing the send boundary.
    journal.setUncertain(true); checkCurrent()
    val request = ScopeChannelRequests.createDirectMessage(workspace, scope.id, human, human)
    val created = try {
        val result = obj(client.request(method = request.method, path = request.path, appNpub = app, jsonBody = jsonBody(request.body!!)), "channel")
        checkCurrent()
        ChannelRecord.parse(result.obj("channel") ?: throw TowerError.Malformed("channel")).also {
            require(it.scopeId == scope.id && SelfChannelAccess.isSelf(it, workspace, human)) { "Tower did not confirm your private Note to self participants." }
        }
    } catch (e: CancellationException) { throw e
    } catch (e: Exception) {
        checkCurrent()
        // A lost reply can still have created the channel. Recovery is read-only and never repeats the POST.
        val recovered = discover()
        val channel = recovered.second.singleOrNull() ?: throw e
        journal.setUncertain(false); checkCurrent()
        return SelfConversation(recovered.first.single { it.id == channel.scopeId }, channel)
    }
    journal.setUncertain(false); checkCurrent()
    return SelfConversation(scope, created)
}
