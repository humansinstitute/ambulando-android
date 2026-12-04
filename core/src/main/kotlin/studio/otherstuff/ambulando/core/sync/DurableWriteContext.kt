package studio.otherstuff.ambulando.core.sync

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

/** Local queue identity for app-owned transports. It is never serialized as a server
 * header, never authenticates a request and survives retries of the same durable item. */
class DurableWriteContext(val boundary: WorkspaceBoundary, val itemId: String) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<DurableWriteContext>
}
