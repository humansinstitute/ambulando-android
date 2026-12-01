package studio.otherstuff.ambulando.app

import androidx.compose.runtime.*
import studio.otherstuff.ambulando.core.context.NavChannel
import studio.otherstuff.ambulando.core.context.SidebarNavigation
import studio.otherstuff.ambulando.core.store.*

/** Display only: profile updates must never replace channel ids, stored titles or composer targets. */
@Composable internal fun channelLabels(model: AppModel): Map<String, String> {
    val workspace = model.workspace ?: return emptyMap()
    val connection = model.connection ?: return emptyMap()
    val people = rememberPeople(model, connection.id, workspace.id)
    return model.channels.associate { row -> row.id to SidebarNavigation.label(
        NavChannel(row.id, row.scopeId, row.name, row.kind, row.position, row.raw), connection.signerNpub, people?.names ?: emptyMap()) }
}

/** Existing connection-local profile cache; no profile fetch or membership changes. */
@Composable internal fun peopleDirectory(model: AppModel): studio.otherstuff.ambulando.core.profiles.PeopleDirectory? {
    val workspace = model.workspace ?: return null
    val connection = model.connection ?: return null
    return rememberPeople(model, connection.id, workspace.id)
}

/**
 * The workspace's people directory, live. A screen opened again starts from the last directory read in this boundary
 * (see [ScreenSnapshots]) instead of unresolved names.
 */
@Composable internal fun rememberPeople(model: AppModel, connectionId: String, workspaceId: String): studio.otherstuff.ambulando.core.profiles.PeopleDirectory? {
    val store = model.store
    val boundary = model.activeBoundaryId
    val key = "people|$connectionId|$workspaceId"
    val people by remember(boundary, store, connectionId, workspaceId) {
        store.liveQuery(ScreenInvalidation.people(workspaceId)) {
            val ticket = model.screenSnapshots.ticket(store)
            store.reader.people(connectionId, workspaceId).also { model.screenSnapshots.put(store, boundary, key, it, ticket) }
        }
    }.collectAsState(remember(boundary, store, connectionId, workspaceId) { model.screenSnapshots.get<studio.otherstuff.ambulando.core.profiles.PeopleDirectory>(store, boundary, key) })
    return people
}
