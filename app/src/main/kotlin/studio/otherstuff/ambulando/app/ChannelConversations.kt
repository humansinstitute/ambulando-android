package studio.otherstuff.ambulando.app

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import studio.otherstuff.ambulando.app.ui.nav.AppServices
import studio.otherstuff.ambulando.app.ui.nav.WorkRoute
import studio.otherstuff.ambulando.core.chat.adoptConversation
import studio.otherstuff.ambulando.core.store.*

/** Capture the workspace before suspension; navigation must never cross an account switch. */
internal suspend fun AppModel.openChannelConversation(messageId: String, services: AppServices) {
    val c = connection ?: error("Open a workspace first.")
    val w = workspace ?: error("Open a workspace first.")
    val boundStore = store
    val current = services.beginNavigation()
    val thread = sync.adoptConversation(c, w, messageId)
    if (current() && connection?.id == c.id && workspace?.id == w.id && store === boundStore)
        services.open(WorkRoute.Thread(w.id, thread.channelId, thread.id, messageId))
}

internal suspend fun AppModel.deleteChannelConversation(messageId: String, observedRowVersion: Long?) {
    val c = connection ?: error("Open a workspace first.")
    val w = workspace ?: error("Open a workspace first.")
    val boundStore = store
    val sender = writes
    val message = boundStore.reader.message(w.id, messageId) ?: error("This message is unavailable.")
    check(connection?.id == c.id && workspace?.id == w.id && store === boundStore) { "The workspace changed. Reopen the message." }
    check(!message.deleted && !message.accessRemoved && !message.readOnly && !w.accessRemoved) { "This message is unavailable." }
    check(observedRowVersion != null && observedRowVersion > 0 && message.rowVersion == observedRowVersion) { "This message changed. Reopen the update before deleting it." }
    sender.submit(WriteIntent(WriteKind.MESSAGE_DELETE, message.id, buildJsonObject {
        put("channel_id", message.channelId); put("row_version", message.rowVersion)
        message.threadId?.let { put("thread_id", it) }
    }), c, w)
}
