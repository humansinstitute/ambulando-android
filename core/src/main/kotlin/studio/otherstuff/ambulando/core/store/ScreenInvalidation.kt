package studio.otherstuff.ambulando.core.store

import studio.otherstuff.ambulando.core.transport.MessageRecord

/**
 * Which change keys wake a screen's live query. Each matcher names the tables its read actually touches, so a sync burst
 * in one area (another channel's messages, tasks, docs, read state) does not re-run reads of an unrelated screen.
 *
 * Every matcher also accepts [StoreTable.ACCESS] (records deleted or no longer visible) and workspace-less keys (a whole
 * connection was reset), so revocation and deletion still refresh every screen of the workspace.
 */
object ScreenInvalidation {
    private fun ChangeKey.inWorkspace(w: String) = workspaceId == null || workspaceId == w

    /** True when `key` names one of `tables` (or an access change) in workspace `w`. */
    fun tables(w: String, tables: Set<StoreTable>): (ChangeKey) -> Boolean = { key ->
        key.inWorkspace(w) && (key.table == StoreTable.ACCESS || key.table in tables)
    }

    /** The people directory (`StoreReader.people` / `directoryMembers`): members, agents, public profiles, the workspace row. */
    val PEOPLE = setOf(StoreTable.MEMBERS, StoreTable.AGENTS, StoreTable.WORKSPACES)

    /** Profiles are connection-scoped (their key has no workspace), so they are matched for every workspace. */
    fun people(w: String): (ChangeKey) -> Boolean = { key -> key.table == StoreTable.PROFILES || tables(w, PEOPLE)(key) }

    /** Scopes, channels and their stored order (`app_state`): the navigation lists. */
    fun navigation(w: String): (ChangeKey) -> Boolean =
        tables(w, setOf(StoreTable.SCOPES, StoreTable.CHANNELS, StoreTable.APP_STATE, StoreTable.WORKSPACES))

    /** The sidebar snapshot (`NavSnapshot.load`): navigation lists, collapsed scopes, people names and unread markers. */
    fun navSnapshot(w: String): (ChangeKey) -> Boolean {
        val lists = tables(w, setOf(StoreTable.SCOPES, StoreTable.CHANNELS, StoreTable.APP_STATE, StoreTable.WORKSPACES, StoreTable.VIEW_STATES, StoreTable.FILES, StoreTable.MESSAGES, StoreTable.THREADS) + PEOPLE)
        return { key -> key.table == StoreTable.PROFILES || lists(key) }
    }

    /** Unread channel markers: view states filtered by the attention preference stored in `app_state`. */
    fun unread(w: String): (ChangeKey) -> Boolean = tables(w, setOf(StoreTable.VIEW_STATES, StoreTable.FILES, StoreTable.APP_STATE, StoreTable.CHANNELS))

    /** A thread record or its access flag (header, title, channel of a thread). */
    fun thread(w: String): (ChangeKey) -> Boolean = tables(w, setOf(StoreTable.THREADS, StoreTable.CHANNELS))

    /** The workspace agent list. */
    fun agents(w: String): (ChangeKey) -> Boolean = tables(w, setOf(StoreTable.AGENTS))

    /** Doc, file and task lists are filtered by context, which may resolve a scope's channels. */
    fun docs(w: String): (ChangeKey) -> Boolean = tables(w, setOf(StoreTable.DOCS, StoreTable.CHANNELS, StoreTable.SCOPES))
    fun docBody(w: String): (ChangeKey) -> Boolean = tables(w, setOf(StoreTable.DOCS, StoreTable.DOC_BODIES))
    fun files(w: String): (ChangeKey) -> Boolean = tables(w, setOf(StoreTable.FILES, StoreTable.FOLDERS, StoreTable.CHANNELS, StoreTable.SCOPES))
    fun tasks(w: String): (ChangeKey) -> Boolean = tables(w, setOf(StoreTable.TASKS, StoreTable.TASK_RELATIONSHIPS, StoreTable.CHANNELS, StoreTable.SCOPES))

    /** The person's queued writes for a workspace (some write keys carry no workspace). */
    fun writes(w: String): (ChangeKey) -> Boolean = { key -> key.table == StoreTable.WRITES && key.inWorkspace(w) }

    /** Reactions on messages of a workspace. */
    fun reactions(w: String): (ChangeKey) -> Boolean = tables(w, setOf(StoreTable.REACTIONS))

    /**
     * A conversation's messages (channel feed or effective thread transcript). Message and thread keys of another channel
     * are skipped unless that channel holds rows the screen shows (`shownChannels`: an effective thread may include
     * inherited messages stored under another channel). Keys without a channel are always relevant.
     */
    fun conversation(w: String, channelId: String, shownChannels: () -> Set<String> = { emptySet() }): (ChangeKey) -> Boolean = { key ->
        key.inWorkspace(w) && when (key.table) {
            StoreTable.MESSAGES, StoreTable.THREADS -> key.channelId == null || key.channelId == channelId || key.channelId in shownChannels()
            StoreTable.ACCESS, StoreTable.CHANNELS -> true
            else -> false
        }
    }

    /**
     * The channels a conversation's rows live in, for [conversation]'s `shownChannels`: its own channel, the channels of
     * the rows it shows, and for a thread every channel holding a row of its effective transcript (also off the page).
     */
    suspend fun conversationChannels(reader: StoreReader, w: String, channelId: String, threadId: String?, shown: List<MessageRecord>): Set<String> =
        shown.mapTo(hashSetOf(channelId)) { it.channelId } + (threadId?.let { reader.effectiveThreadChannels(w, it) } ?: emptySet())

    /** Agent progress in a conversation: activity rows, filtered by the conversation's trigger messages. */
    fun agentProgress(w: String, channelId: String): (ChangeKey) -> Boolean {
        val messages = conversation(w, channelId)
        return { key -> messages(key) || (key.table == StoreTable.AGENTS && key.inWorkspace(w)) }
    }

    /** Personal Inbox captures, proposals, selections, handoffs and local capture outbox. */
    fun personalInbox(w: String): (ChangeKey) -> Boolean =
        tables(w, setOf(StoreTable.PERSONAL_INBOX, StoreTable.MESSAGES, StoreTable.CHANNELS, StoreTable.MEMBERS, StoreTable.AGENTS))

    /** Routines library, builder drafts, channels, and workspace agents/members. */
    fun routines(w: String): (ChangeKey) -> Boolean {
        val base = tables(w, setOf(StoreTable.ROUTINES, StoreTable.CHANNELS, StoreTable.MEMBERS, StoreTable.AGENTS, StoreTable.WORKSPACES))
        return { key -> key.table == StoreTable.PROFILES || base(key) }
    }
}
