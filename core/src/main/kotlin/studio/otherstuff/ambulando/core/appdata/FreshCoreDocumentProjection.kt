package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.JsonObject
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary

/** One metadata-only authority snapshot for a bounded list/sync page. This is not write authority or a body cache. */
data class FreshCoreDocumentProjection internal constructor(
    val boundary: WorkspaceBoundary,
    val authority: CoreAuthoritySnapshot,
    val graph: JsonObject,
)
