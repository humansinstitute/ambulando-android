package studio.otherstuff.ambulando.app

import studio.otherstuff.ambulando.core.crypto.IdentityState
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.*

/** Existing-only Solo destination, resolved by participants in the current workspace partition. */
internal suspend fun AppModel.openPersonalConversation(entry: WorkspaceEntry): SelfConversation {
    val epoch = wikiContextEpoch
    fun current() {
        check(activeEntry === entry && wikiContextEpoch == epoch && entry.enabled && !entry.workspace.accessRemoved && !viewLocked &&
            identityState is IdentityState.Unlocked && identityState?.npub == entry.connection.signerNpub) {
            "Return to the original unlocked account and workspace to open Note to self."
        }
    }
    current()
    val runtime = requireNotNull(entry.runtime)
    val w = entry.workspace
    val c = entry.connection
    suspend fun local(): SelfConversation? {
        val scopes = runtime.store.reader.scopes(w.id).filter {
            it.workspaceId == w.id && it.kind == "dm" && !it.accessRemoved && SelfChannelAccess.active(it.raw)
        }
        val scopeIds = scopes.mapTo(HashSet()) { it.id }
        val channels = runtime.store.reader.channels(w.id).filter {
            it.scopeId in scopeIds && SelfChannelAccess.isSelf(it, w.id, c.signerNpub)
        }.distinctBy { it.id }
        check(channels.size <= 1) { "More than one private Note to self channel was found. No channel was selected." }
        current()
        return channels.singleOrNull()?.let { SelfConversation(scopes.single { scope -> scope.id == it.scopeId }, it) }
    }
    local()?.let { return it }
    // Only missing navigation metadata is discovered. Never provision a replacement on a navigation tap.
    runtime.engine.perform("note-self:deck:${w.id}", studio.otherstuff.ambulando.core.sync.SyncPriority.USER) {
        val api = towerAPI(c)
        val scopes = api.scopes(w.id, w.appNpub)
        current()
        require(scopes.all { it.workspaceId == w.id })
        runtime.store.writer.upsertScopes(w.id, scopes, complete = false)
        for (scope in scopes.filter { it.kind == "dm" && !it.accessRemoved && SelfChannelAccess.active(it.raw) }) {
            val channels = api.channels(w.id, scope.id, w.appNpub)
            current()
            require(channels.all { it.workspaceId == w.id && it.scopeId == scope.id })
            runtime.store.writer.upsertChannels(w.id, scope.id, channels, complete = false)
        }
    }
    current()
    return local() ?: error("Your Note to self Deck is unavailable. No replacement was created.")
}
