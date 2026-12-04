package studio.otherstuff.ambulando.core.appdata

import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Explicit upload target supplied by the fresh-only sync owner, never inferred from the last opened editor.
 * The app row must already exist (content_state=uploading is suitable for creates). Keep clientMutationId durable
 * across retries. Scope with withContext; simultaneous editors each retain their own target and full boundary.
 */
data class FreshCoreDocumentContext(
    val boundary: WorkspaceBoundary,
    val table: String,
    val recordId: String,
    val clientMutationId: String,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<FreshCoreDocumentContext>
    init {
        require(table in setOf("docs", "files", "doc_recovery_versions", "private_document_uploads"))
        for (id in listOf(recordId, clientMutationId)) require(Regex("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}").matches(id))
    }
}
