package studio.otherstuff.ambulando.core.appdata

import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Durable composer/outbox target. One upload identity per attachment, persisted by the native caller.
 * Never derive this from the selected screen, filename, or last upload. */
data class FreshCoreMessagingContext(
    val boundary: WorkspaceBoundary,
    val channelId: String,
    val attachmentId: String,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<FreshCoreMessagingContext>
    init {
        for (id in listOf(channelId, attachmentId)) require(Regex("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}").matches(id))
    }
}
