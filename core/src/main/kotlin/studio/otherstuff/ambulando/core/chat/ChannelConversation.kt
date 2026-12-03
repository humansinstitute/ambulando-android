package studio.otherstuff.ambulando.core.chat

import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.sync.SyncPriority
import studio.otherstuff.ambulando.core.sync.WorkspaceSync
import studio.otherstuff.ambulando.core.transport.*

/** An explicit user command; channel reads never move or rewrite historical messages. */
data class AdoptedConversation(val thread: ThreadRecord, val message: MessageRecord)

suspend fun TowerAPI.adoptConversation(workspace: WorkspaceRecord, source: MessageRecord): AdoptedConversation {
    require(source.workspaceId == workspace.id && source.threadId == null && !source.deleted && !source.accessRemoved && !source.readOnly)
    require(source.rowVersion > 0 && !workspace.accessRemoved)
    val descriptor = parseJsonObject(client.request(path = TowerAPI.base(workspace.id) + "/descriptor", appNpub = workspace.appNpub), "workspace capabilities")
    val caps = descriptor.strings("capabilities") ?: descriptor.obj("descriptor")?.strings("capabilities") ?: emptyList()
    check("pg_thread_source_adoption_v1" in caps) { "This connection needs an update to open this message as a thread. You can still delete the message." }
    val title = DeckConversationTitle.from(source.body)
    val response = client.request(method = "POST", path = TowerAPI.base(workspace.id) + "/channels/" + TowerAPI.uuid(source.channelId) + "/threads",
        appNpub = workspace.appNpub, jsonBody = jsonBody(buildJsonObject {
            put("title", title); put("source_message_id", source.id)
            put("adopt_source_message", true); put("source_row_version", source.rowVersion)
        }))
    val raw = parseJsonObject(response, "conversation")
    // Older servers may ignore opt-in fields and return only an empty thread. Never claim success or invent a binding.
    val thread = raw.obj("thread")?.let(ThreadRecord::parse) ?: throw TowerError.Malformed("conversation thread")
    val message = raw.obj("message")?.let(MessageRecord::parse)
        ?: throw IllegalStateException("This connection needs an update to open this message as a thread. You can still delete the message.")
    if (thread.workspaceId != workspace.id || thread.channelId != source.channelId || thread.sourceMessageId != source.id || thread.deleted || thread.archived ||
        message.workspaceId != workspace.id || message.channelId != source.channelId || message.id != source.id || message.threadId != thread.id ||
        message.body != source.body || message.deleted || message.rowVersion <= source.rowVersion) throw TowerError.Malformed("conversation binding")
    return AdoptedConversation(thread, message)
}

internal object DeckConversationTitle {
    fun from(body: String): String = firstLine(body).take(100).ifBlank { "Conversation" }
    private fun firstLine(body: String) = MentionCodec.plain(body).lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
}

suspend fun WorkspaceSync.adoptConversation(connection: ConnectionRecord, workspace: WorkspaceRecord, messageId: String): ThreadRecord =
    engine.perform("thread-record:${workspace.id}:adopt:$messageId", SyncPriority.USER) {
        identity.requireSigner(connection.signerNpub)
        check(!workspace.accessRemoved) { "This workspace is unavailable." }
        val source = store.reader.message(workspace.id, messageId) ?: error("This message is unavailable.")
        check(!source.deleted && !source.accessRemoved && !source.readOnly && !store.reader.isChannelAccessRemoved(workspace.id, source.channelId)) { "This message is unavailable." }
        source.threadId?.let { return@perform api(connection).thread(workspace.id, workspace.appNpub, it).also { row ->
            check(row.workspaceId == workspace.id && row.channelId == source.channelId && !row.deleted && !row.archived)
            store.writer.upsertThreads(workspace.id, listOf(row))
        } }
        val adopted = api(connection).adoptConversation(workspace, source)
        identity.requireSigner(connection.signerNpub)
        check(!store.reader.isChannelAccessRemoved(workspace.id, source.channelId)) { "This channel is unavailable." }
        store.writer.saveAdoptedConversation(adopted)
        adopted.thread
    }
