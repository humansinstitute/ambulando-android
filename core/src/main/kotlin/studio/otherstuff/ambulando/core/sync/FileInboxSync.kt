package studio.otherstuff.ambulando.core.sync

import studio.otherstuff.ambulando.core.appdata.*
import studio.otherstuff.ambulando.core.context.WorkContext
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.*
import java.time.Instant
import studio.otherstuff.ambulando.core.surfaces.artefactFile

/** Bounded per-card jobs. One unavailable provider/file never blocks task/thread/document materialization. */
suspend fun WorkspaceSync.refreshFileInbox(connection: ConnectionRecord, workspace: WorkspaceRecord, context: WorkContext,
    priority: SyncPriority = SyncPriority.VISIBLE, force: Boolean = false) {
    if (inboxInstallation.sources.isEmpty() || workspace.accessRemoved) return
    if (appData?.decision(AppDataFamily.RESOURCE_VIEW_STATE)?.route != AppDataRoute.GENERIC) return
    val cutoff = Instant.ofEpochMilli(inboxInstallation.cardNow()).minusSeconds(5 * 86_400L)
    val candidates = store.reader.files(workspace.id, context).filter {
        !it.accessRemoved && !it.archived && runCatching { Instant.parse(it.updatedAt) >= cutoff }.getOrDefault(false)
    }.sortedByDescending { it.updatedAt }
    for (candidate in candidates) engine.enqueueRead("file-inbox:${workspace.id}:${candidate.id}", priority, force) {
        identity.requireReader(connection.signerNpub)
        FileInboxSources.hold(store, workspace.id, candidate.id)
        store.writer.touch(setOf(ChangeKey(StoreTable.VIEW_STATES, workspace.id)))
        val before = FileInboxSources.fence(store, workspace.id)
        val api = api(connection)
        // This existing authorized file read validates placement/access; private state is never source authority.
        val source = api.artefactFile(workspace.id, workspace.appNpub, candidate.id)
        if (source.accessRemoved || source.archived || !context.contains(source.scopeId, source.channelId) ||
            source.channelId !in channelIds(workspace, context.scopeId)) return@enqueueRead
        store.writer.upsertFiles(workspace.id, listOf(source))
        val transport = InboxTransport(api.client, workspace.id, workspace.appNpub, inboxInstallation)
        transport.verify()
        val selected = inboxInstallation.sources.singleOrNull { it.alias == "file_revisions" && it.profileVersion == transport.profile }
            ?: return@enqueueRead
        val capture = SourceSnapshotApi(api.client, SourceSnapshots.Context(workspace.id, workspace.appNpub)).capture(
            transport.capabilities!!, selected, source.id,
            current = { before == FileInboxSources.fence(store, workspace.id) },
            approved = inboxInstallation.sources, supportedPairs = inboxInstallation.pairs,
        )
        checkCancelled()
        val canonical = transport.natural("file", source.id)
        val state = canonical?.let { AppDataCodecs.viewStateFromRow(AppDataRow(it), capture.activityVersion.toLong(), null) }
            ?: ViewStateRecord(workspace.id, ViewStateRecord.ResourceType.FILE, source.id, source.scopeId, source.channelId,
                capture.activityVersion.toLong(), 0, updatedAt = source.updatedAt, inboxVersion = 0)
        checkCancelled()
        FileInboxSources.commit(store, workspace.id, workspace.appNpub, source, capture, selected, before, state)
    }
}
