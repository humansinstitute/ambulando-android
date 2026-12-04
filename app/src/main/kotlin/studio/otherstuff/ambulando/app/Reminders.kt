package studio.otherstuff.ambulando.app

import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.crypto.IdentityState
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.*

internal fun AppModel.newReminderSaver(store: LocalStore) = ReminderSaver(object : ReminderJournal {
    override suspend fun read(key: String): JsonObject? = store.reader.state(key)?.let { Json.parseToJsonElement(it).jsonObject }
    override suspend fun write(key: String, body: JsonObject) { store.writer.setState(key, body.toString()) }
}, reminderMutex)

/** Capture and recheck the exact signed-in boundary around every suspension; never substitute the bot/owner. */
internal suspend fun AppModel.personalReminderBoard(entry: WorkspaceEntry): ChannelRecord {
    check(!BuildConfig.GRANDPARENT_CHAT)
    fun current() { check(activeEntry === entry && entry.enabled && !entry.workspace.accessRemoved && identityState is IdentityState.Unlocked && identityState?.npub == entry.connection.signerNpub) { "Unlock the original account and workspace to open Reminders." } }
    current()
    val api = towerAPI(entry.connection)
    // /me binds the real human, rather than a workspace owner or cached assignment.
    val me = Json.parseToJsonElement(api.client.request(path = TowerAPI.base(entry.workspace.id) + "/me", appNpub = entry.workspace.appNpub).toString(Charsets.UTF_8)).jsonObject
    current()
    Reminders.requireHuman(me, entry.connection.signerNpub, entry.workspace.id)
    val board = api.reminderBoard(entry.workspace.id, entry.workspace.appNpub, entry.connection.signerNpub)
    current()
    return board
}

internal suspend fun AppModel.saveChatReminder(entry: WorkspaceEntry, source: MessageRecord, threadId: String?): TaskRecord {
    check(source.workspaceId == entry.workspace.id) { "The source belongs to another workspace." }
    val board = personalReminderBoard(entry)
    val c = entry.connection; val w = entry.workspace; val store = requireNotNull(entry.runtime).store
    val api = towerAPI(c)
    fun current() { check(activeEntry === entry && identityState is IdentityState.Unlocked && identityState?.npub == c.signerNpub && entry.enabled && !entry.workspace.accessRemoved) { "The account or workspace changed. Return to the original workspace to retry." } }
    current()
    val fresh = api.message(w.id, w.appNpub, source.id) ?: error("The source message is no longer available to you.")
    check(fresh.id == source.id && fresh.channelId == source.channelId && !fresh.deleted && !fresh.accessRemoved)
    current()
    val title = threadId?.let {
        val response = Json.parseToJsonElement(api.client.request(path = TowerAPI.base(w.id) + "/threads/${TowerAPI.uuid(it)}", appNpub = w.appNpub).toString(Charsets.UTF_8)).jsonObject
        val thread = ThreadRecord.parse(response.obj("thread") ?: error("The conversation title could not be verified."))
        check(thread.workspaceId == w.id && thread.id == it && thread.channelId == fresh.channelId && !thread.accessRemoved)
        current()
        thread.title
    }
    val task = newReminderSaver(store).save(entry.boundary.id, w.id, c.signerNpub, source.id,
        prepare = { Reminders.body(board.id, c.signerNpub, title, fresh) },
        post = { request ->
            current()
            check(request.string("channel_id") == board.id) { "Your personal board changed. The original reminder request was preserved." }
            api.saveReminder(w.id, w.appNpub, request)
        })
    current()
    store.writer.upsertTasks(w.id, listOf(task))
    return task
}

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
            it.workspaceId == w.id && it.kind == "dm" && !it.accessRemoved && Reminders.active(it.raw)
        }
        val scopeIds = scopes.mapTo(HashSet()) { it.id }
        val channels = runtime.store.reader.channels(w.id).filter {
            it.scopeId in scopeIds && Reminders.isSelf(it, w.id, c.signerNpub)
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
        for (scope in scopes.filter { it.kind == "dm" && !it.accessRemoved && Reminders.active(it.raw) }) {
            val channels = api.channels(w.id, scope.id, w.appNpub)
            current()
            require(channels.all { it.workspaceId == w.id && it.scopeId == scope.id })
            runtime.store.writer.upsertChannels(w.id, scope.id, channels, complete = false)
        }
    }
    current()
    return local() ?: error("Your Note to self Deck is unavailable. No replacement was created.")
}
