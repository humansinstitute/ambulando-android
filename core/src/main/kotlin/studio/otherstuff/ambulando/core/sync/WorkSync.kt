package studio.otherstuff.ambulando.core.sync

import kotlinx.coroutines.ensureActive

import studio.otherstuff.ambulando.core.docs.DocumentBody
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.store.AccessTarget
import studio.otherstuff.ambulando.core.store.ChangeKey
import studio.otherstuff.ambulando.core.store.ConnectionRecord
import studio.otherstuff.ambulando.core.store.StoreTable
import studio.otherstuff.ambulando.core.store.isChannelAccessRemoved
import studio.otherstuff.ambulando.core.store.file
import studio.otherstuff.ambulando.core.store.doc
import studio.otherstuff.ambulando.core.store.markAccessRemoved
import studio.otherstuff.ambulando.core.store.replaceReactions
import studio.otherstuff.ambulando.core.store.saveDocBody
import studio.otherstuff.ambulando.core.store.saveListSync
import studio.otherstuff.ambulando.core.store.syncableChannels
import studio.otherstuff.ambulando.core.store.task
import studio.otherstuff.ambulando.core.store.thread
import studio.otherstuff.ambulando.core.store.upsertComments
import studio.otherstuff.ambulando.core.store.upsertDocs
import studio.otherstuff.ambulando.core.store.upsertFiles
import studio.otherstuff.ambulando.core.store.upsertFolders
import studio.otherstuff.ambulando.core.store.upsertTasks
import studio.otherstuff.ambulando.core.surfaces.TaskTreeWrites
import studio.otherstuff.ambulando.core.surfaces.artefactFile
import studio.otherstuff.ambulando.core.surfaces.ArtefactType
import studio.otherstuff.ambulando.core.store.upsertThreads
import studio.otherstuff.ambulando.core.store.upsertViewStates
import studio.otherstuff.ambulando.core.store.viewStates
import studio.otherstuff.ambulando.core.store.state
import studio.otherstuff.ambulando.core.chat.thread
import studio.otherstuff.ambulando.core.transport.CommentRecord
import studio.otherstuff.ambulando.core.transport.FileRecord
import studio.otherstuff.ambulando.core.transport.ReactionRecord
import studio.otherstuff.ambulando.core.transport.TowerError
import studio.otherstuff.ambulando.core.transport.ViewStateRecord
import studio.otherstuff.ambulando.core.transport.WorkspaceRecord
import studio.otherstuff.ambulando.core.transport.obj
import studio.otherstuff.ambulando.core.transport.string
import studio.otherstuff.ambulando.core.transport.channelDocs
import studio.otherstuff.ambulando.core.transport.channelFiles
import studio.otherstuff.ambulando.core.transport.channelFolders
import studio.otherstuff.ambulando.core.transport.channelTasks
import studio.otherstuff.ambulando.core.transport.doc
import studio.otherstuff.ambulando.core.transport.docBody
import studio.otherstuff.ambulando.core.transport.docComments
import studio.otherstuff.ambulando.core.transport.fileObject
import studio.otherstuff.ambulando.core.transport.fileVersionBytes
import studio.otherstuff.ambulando.core.transport.reactions
import studio.otherstuff.ambulando.core.transport.storageContent
import studio.otherstuff.ambulando.core.transport.task
import studio.otherstuff.ambulando.core.transport.taskComments
import studio.otherstuff.ambulando.core.transport.viewStates
import java.io.File

// Read paths for tasks, documents, files, the inbox and reactions. Like chat catch-up, every request is a keyed
// `SyncEngine` job (bounded concurrency, coalescing, cancellation, backoff) and results land in SQLite; screens only
// observe the store. Parsing happens inside the job, never on the main thread.
//
// Per-channel list jobs run only for channels sync may read (`syncableChannels`): a channel flagged as no longer
// visible, or in a flagged scope, is never requested again until Tower lists it again.

internal suspend fun WorkspaceSync.channelIds(workspace: WorkspaceRecord, scopeId: String?, excludeInbox: Boolean = false): List<String> =
    store.reader.syncableChannels(workspace.id)
        .filter { (scopeId == null || it.scopeId == scopeId) && (!excludeInbox || it.raw.obj("metadata")?.string("system_key") != "ambulando.inbox") }
        .map { it.id }

// MARK: Tasks

/** One job per channel (the task list route is per channel). */
suspend fun WorkspaceSync.refreshTasks(
    connection: ConnectionRecord, workspace: WorkspaceRecord, scopeId: String? = null, priority: SyncPriority = SyncPriority.VISIBLE, force: Boolean = false,
    failedJobKeys: Set<String>? = null, recoveryReadOnly: Boolean = false,
) {
    val channels = runCatching { channelIds(workspace, scopeId, excludeInbox = failedJobKeys == null) }.getOrNull() ?: return
    for (channel in channels) {
        val key = WorkspaceSync.tasksKey(workspace.id, channel)
        // Opt-in proof recovery selects only exact keys built from this workspace’s stored channels.
        if (failedJobKeys != null && key !in failedJobKeys) continue
        if (!force && !recoveryReadOnly && key in inaccessibleChannelLists && key !in engine.status.value.errors) continue
        engine.enqueueRead(key, priority, force) {
            identity.requireReader(connection.signerNpub)
            try {
                val tasks = api(connection).channelTasks(workspace.id, workspace.appNpub, channel)
                checkCancelled()
                inaccessibleChannelLists.remove(key)
                store.writer.upsertTasks(workspace.id, tasks, completeChannel = channel)
                store.writer.saveListSync(workspace.id, key, complete = true)
            } catch (e: TowerError.Http) {
                if (!WorkspaceSync.lost(e)) throw e
                // Only this channel's tasks are unreadable (e.g. a narrow-grant channel without task.read);
                // keep the channel itself usable and never raise a global blocking banner.
                store.writer.markAccessRemoved(workspace.id, AccessTarget.ChannelTasks(channel))
                if (recoveryReadOnly) throw e
                inaccessibleChannelLists.add(key)
            }
        }
    }
}

/** Task detail: the task and its comments (user priority). */
suspend fun WorkspaceSync.refreshTask(
    connection: ConnectionRecord, workspace: WorkspaceRecord, taskId: String, priority: SyncPriority = SyncPriority.USER, force: Boolean = false,
) {
    engine.enqueueRead(WorkspaceSync.taskKey(workspace.id, taskId), priority, force) {
        val cached = store.reader.task(workspace.id, taskId)
        if (workspace.accessRemoved || cached?.accessRemoved == true || cached?.channelId?.let { store.reader.isChannelAccessRemoved(workspace.id, it) } == true) return@enqueueRead
        identity.requireReader(connection.signerNpub)
        val api = api(connection)
        try {
            val task = api.task(workspace.id, workspace.appNpub, taskId)
            store.writer.upsertTasks(workspace.id, listOf(task))
            val comments = api.taskComments(workspace.id, workspace.appNpub, taskId)
            checkCancelled()
            store.writer.upsertComments(workspace.id, comments, complete = CommentRecord.Parent.TASK to task.id)
        } catch (e: TowerError.Http) {
            if (!WorkspaceSync.lost(e)) throw e
            store.writer.markAccessRemoved(workspace.id, AccessTarget.Task(taskId))
        }
    }
}

/**
 * One parent's direct-child list (Tower's paged `/tasks/:id/relationships`), stored with its membership and read state.
 * Descendants are not read here: each expanded child enqueues its own job. A tracked list is refreshed when its task or one
 * of its children changes, on open, on identity unlock and by the detail screen's foreground fallback.
 */
suspend fun WorkspaceSync.refreshTaskRelationships(
    connection: ConnectionRecord, workspace: WorkspaceRecord, taskId: String, priority: SyncPriority = SyncPriority.USER, force: Boolean = false,
) {
    engine.enqueueRead(WorkspaceSync.taskRelationshipsKey(workspace.id, taskId), priority, force) {
        if (workspace.accessRemoved) return@enqueueRead
        identity.requireReader(connection.signerNpub)
        TaskTreeWrites(store, identity, transport).loadRelationships(connection, workspace, taskId)
    }
}

// MARK: Documents

suspend fun WorkspaceSync.refreshDocs(
    connection: ConnectionRecord, workspace: WorkspaceRecord, scopeId: String? = null, priority: SyncPriority = SyncPriority.VISIBLE, force: Boolean = false,
    failedJobKeys: Set<String>? = null, recoveryReadOnly: Boolean = false,
) {
    val channels = runCatching { channelIds(workspace, scopeId, excludeInbox = failedJobKeys == null) }.getOrNull() ?: return
    for (channel in channels) {
        val key = WorkspaceSync.docsKey(workspace.id, channel)
        // Opt-in proof recovery selects only exact keys built from this workspace’s stored channels.
        if (failedJobKeys != null && key !in failedJobKeys) continue
        if (!force && !recoveryReadOnly && key in inaccessibleChannelLists && key !in engine.status.value.errors) continue
        engine.enqueueRead(key, priority, force) {
            identity.requireReader(connection.signerNpub)
            try {
                val page = api(connection).channelDocs(workspace.id, workspace.appNpub, channel)
                checkCancelled()
                inaccessibleChannelLists.remove(key)
                // A possibly truncated page is never used to flag local documents.
                store.writer.upsertDocs(workspace.id, page.items, completeChannel = if (page.complete) channel else null)
                store.writer.saveListSync(workspace.id, key, complete = page.complete)
            } catch (e: TowerError.Http) {
                if (!WorkspaceSync.lost(e)) throw e
                store.writer.markAccessRemoved(workspace.id, AccessTarget.ChannelDocs(channel))
                if (recoveryReadOnly) throw e
                inaccessibleChannelLists.add(key)
            }
        }
    }
}

/** Opening a document fetches its canonical body (verified) and comments. */
suspend fun WorkspaceSync.refreshDoc(
    connection: ConnectionRecord, workspace: WorkspaceRecord, docId: String, priority: SyncPriority = SyncPriority.USER, force: Boolean = false,
) {
    engine.enqueueRead(WorkspaceSync.docKey(workspace.id, docId), priority, force) {
        val cached = store.reader.doc(workspace.id, docId)
        if (workspace.accessRemoved || cached?.accessRemoved == true || cached?.channelId?.let { store.reader.isChannelAccessRemoved(workspace.id, it) } == true) return@enqueueRead
        identity.requireReader(connection.signerNpub)
        val api = api(connection)
        try {
            val (doc, body) = api.docBody(workspace.id, workspace.appNpub, docId)
            checkCancelled()
            store.writer.saveDocBody(body, doc, searchText = DocumentBody(body.bytes, body.contentType).markdown)
            val comments = api.docComments(workspace.id, workspace.appNpub, docId)
            checkCancelled()
            store.writer.upsertComments(workspace.id, comments, complete = CommentRecord.Parent.DOC to doc.id)
        } catch (e: TowerError.Http) {
            if (!WorkspaceSync.lost(e)) throw e
            store.writer.markAccessRemoved(workspace.id, AccessTarget.Doc(docId))
        }
    }
}

// MARK: Files

suspend fun WorkspaceSync.refreshFiles(
    connection: ConnectionRecord, workspace: WorkspaceRecord, scopeId: String? = null, priority: SyncPriority = SyncPriority.VISIBLE, force: Boolean = false,
    failedJobKeys: Set<String>? = null, recoveryReadOnly: Boolean = false,
) {
    val channels = runCatching { channelIds(workspace, scopeId, excludeInbox = failedJobKeys == null) }.getOrNull() ?: return
    for (channel in channels) {
        val key = WorkspaceSync.filesKey(workspace.id, channel)
        // Opt-in proof recovery selects only exact keys built from this workspace’s stored channels.
        if (failedJobKeys != null && key !in failedJobKeys) continue
        if (!force && !recoveryReadOnly && key in inaccessibleChannelLists && key !in engine.status.value.errors) continue
        engine.enqueueRead(key, priority, force) {
            identity.requireReader(connection.signerNpub)
            val api = api(connection)
            try {
                val files = api.channelFiles(workspace.id, workspace.appNpub, channel)
                checkCancelled()
                store.writer.upsertFiles(workspace.id, files.items, completeChannel = if (files.complete) channel else null)
                val folders = api.channelFolders(workspace.id, workspace.appNpub, channel)
                checkCancelled()
                inaccessibleChannelLists.remove(key)
                store.writer.upsertFolders(workspace.id, channel, folders.items, complete = folders.complete)
                store.writer.saveListSync(workspace.id, key, complete = files.complete)
            } catch (e: TowerError.Http) {
                if (!WorkspaceSync.lost(e)) throw e
                store.writer.markAccessRemoved(workspace.id, AccessTarget.ChannelFiles(channel))
                if (recoveryReadOnly) throw e
                inaccessibleChannelLists.add(key)
            }
        }
    }
}

// MARK: Inbox

/** View states (unread and attention), then the few records they point at that are not stored yet. */
suspend fun WorkspaceSync.refreshInbox(
    connection: ConnectionRecord, workspace: WorkspaceRecord, priority: SyncPriority = SyncPriority.VISIBLE, force: Boolean = false,
    hydrationChannelId: String? = null,
) {
    engine.enqueueRead(WorkspaceSync.inboxKey(workspace.id) + (hydrationChannelId?.let { ":channel:$it" } ?: ""), priority, force) {
        identity.requireReader(connection.signerNpub)
        val api = api(connection)
        val w = workspace.id
        val states = try {
            api.viewStates(w, workspace.appNpub)
        } catch (_: studio.otherstuff.ambulando.core.appdata.AppDataError.Unresolved) {
            // Preserve cached view states without raising a global workspace banner; recovery refreshes once confirmed.
            deferAppData(studio.otherstuff.ambulando.core.appdata.AppDataFamily.RESOURCE_VIEW_STATE)
            return@enqueueRead
        }
        clearDeferredAppData(studio.otherstuff.ambulando.core.appdata.AppDataFamily.RESOURCE_VIEW_STATE)
        checkCancelled()
        val retainedFiles = if (appData?.decision(studio.otherstuff.ambulando.core.appdata.AppDataFamily.RESOURCE_VIEW_STATE)?.route == studio.otherstuff.ambulando.core.appdata.AppDataRoute.GENERIC) {
            val present = states.mapTo(HashSet()) { it.id }
            store.reader.viewStates(w).filter { it.resourceType == ViewStateRecord.ResourceType.FILE && it.id !in present }
        } else emptyList()
        store.writer.upsertViewStates(w, states + retainedFiles, complete = true)
        var fetched = 0
        for (state in states) {
            // Channel Deck keeps the complete personal baseline but hydrates only its own missing records.
            if (hydrationChannelId != null && state.channelId != hydrationChannelId) continue
            if (!(state.unread || state.needsAttention) || fetched >= WorkspaceSync.INBOX_HYDRATION_LIMIT) continue
            checkCancelled()
            when (state.resourceType) {
                ViewStateRecord.ResourceType.TASK -> {
                    if (store.reader.task(w, state.resourceId) != null) continue
                    fetched += 1
                    readOrNull { api.task(w, workspace.appNpub, state.resourceId) }?.let { store.writer.upsertTasks(w, listOf(it)) }
                }
                ViewStateRecord.ResourceType.DOCUMENT -> {
                    if (store.reader.doc(w, state.resourceId) != null) continue
                    fetched += 1
                    readOrNull { api.doc(w, workspace.appNpub, state.resourceId) }?.let { store.writer.upsertDocs(w, listOf(it)) }
                }
                ViewStateRecord.ResourceType.THREAD -> {
                    if (store.reader.thread(w, state.resourceId) != null) continue
                    fetched += 1
                    readOrNull { api.thread(w, workspace.appNpub, state.resourceId) }?.let { store.writer.upsertThreads(w, listOf(it)) }
                }
                // Files arrive with their channel's file listing, never one by one from the inbox.
                ViewStateRecord.ResourceType.FILE -> Unit
            }
        }
    }
}

/**
 * Foreground resume and network return: re-read the viewer's read/unread state now. Another device's read or Mark unread
 * may never arrive as a live `resource_view_state` hint, and an ordinary refresh can sit behind a failure backoff left by
 * an earlier offline attempt, so this bypasses that backoff for the inbox key only.
 *
 * - Local reads and Mark unread not yet confirmed survive an older snapshot (the store keeps the higher read position and
 *   a local inbox change until the server's inbox version passes it).
 * - Offline, the read fails without touching cached state; the next resume or network return tries again. A failed
 *   catch-up is never suppressed by [WorkspaceSync.INBOX_RESUME_SPACING_MILLIS].
 * - Signals arriving together (foreground start, then the network callback) share one read.
 * - Nothing is read for a workspace whose access is gone or whose identity cannot read.
 */
suspend fun WorkspaceSync.catchUpInboxAfterResume(
    connection: ConnectionRecord, workspace: WorkspaceRecord, visible: Boolean, nowMillis: Long = System.nanoTime() / 1_000_000,
) {
    if (workspace.accessRemoved) return
    try { identity.requireReader(connection.signerNpub) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { return }
    val key = WorkspaceSync.inboxKey(workspace.id)
    val last = inboxResumeAt[workspace.id]
    if (last != null && nowMillis - last in 0 until WorkspaceSync.INBOX_RESUME_SPACING_MILLIS && engine.failureCount(key) == 0) return
    inboxResumeAt[workspace.id] = nowMillis
    refreshInbox(connection, workspace, if (visible) SyncPriority.VISIBLE else SyncPriority.BACKGROUND, force = true)
}

// MARK: Reactions

/** Reactions for the newest messages of one conversation (`scope` is a channel or thread id). */
suspend fun WorkspaceSync.refreshReactions(
    connection: ConnectionRecord, workspace: WorkspaceRecord, scope: String, messageIds: List<String>, priority: SyncPriority = SyncPriority.VISIBLE,
) {
    val targets = messageIds.takeLast(WorkspaceSync.REACTION_TARGET_LIMIT)
    if (targets.isEmpty()) return
    engine.enqueueRead(WorkspaceSync.reactionsKey(workspace.id, scope), priority) {
        identity.requireReader(connection.signerNpub)
        val api = api(connection)
        val all = ArrayList<ReactionRecord>()
        val done = ArrayList<String>()
        for (target in targets) {
            checkCancelled()
            val list = readOrNull { api.reactions(workspace.id, workspace.appNpub, "message", target) } ?: continue
            all += list
            done += target
        }
        store.writer.replaceReactions(workspace.id, done, all)
    }
}

/** A read whose failure only skips that record (cancellation still propagates). */
internal suspend fun <T> readOrNull(block: suspend () -> T): T? = try {
    block()
} catch (c: kotlinx.coroutines.CancellationException) {
    throw c
} catch (_: Exception) {
    checkCancelled()
    null
}

// MARK: Downloads

/**
 * Downloaded file content, content-addressed under the app's cache directory so the system may purge it. A cached copy
 * is used only when its bytes still hash to the file's current sha256.
 */
class FileCache(val root: File) {
    companion object {
        private val UNSAFE = Regex("[/\\\\:\\x00-\\x1f]")

        fun safeName(name: String): String {
            val cleaned = name.replace(UNSAFE, "_").trim()
            return cleaned.ifEmpty { "file" }.take(120)
        }
    }

    fun file(record: FileRecord): File {
        val version = record.sha256?.take(16) ?: "v${record.rowVersion}"
        return File(File(File(root, record.workspaceId), "${record.id}-$version"), safeName(record.displayName))
    }

    fun cached(record: FileRecord): File? {
        val f = file(record)
        if (!f.exists()) return null
        val sha = record.sha256
        if (sha != null && runCatching { Sha256Hex.ofFile(f) }.getOrNull() != sha) return null
        return f
    }

    internal fun store(bytes: ByteArray, record: FileRecord): File {
        val target = file(record)
        target.parentFile.mkdirs()
        val temp = File(target.parentFile, target.name + ".part")
        temp.writeBytes(bytes)
        if (!temp.renameTo(target)) { target.delete(); if (!temp.renameTo(target)) throw java.io.IOException("cache write failed") }
        return target
    }

    fun attachment(workspaceId: String, objectId: String): File? = attachmentFile(workspaceId, objectId).takeIf { it.exists() }

    /** Same completed-object cache for local uploads and authenticated downloads; no public URL or shared cache. */
    fun storeAttachment(workspaceId: String, objectId: String, bytes: ByteArray): File {
        require(studio.otherstuff.ambulando.core.transport.isUUID(workspaceId) && studio.otherstuff.ambulando.core.transport.isUUID(objectId))
        return attachmentFile(workspaceId, objectId).also { studio.otherstuff.ambulando.core.crypto.AtomicFiles.write(it, bytes) }
    }

    internal fun attachmentFile(workspaceId: String, objectId: String): File = File(File(File(root, workspaceId), "attachments"), objectId)

    /** Removes cached content of one workspace (disconnect, workspace removal). */
    fun purge(workspaceId: String) { File(root, workspaceId).deleteRecursively() }
}

/**
 * User-initiated download through the typed object route; the verified bytes land in the cache. (Unsigned
 * object-store downloads through a background transfer seam are not wired on Android yet: the typed route is always
 * used.)
 */
private suspend fun WorkspaceSync.transferMetadata(connection:ConnectionRecord,workspace:WorkspaceRecord,file:FileRecord):FileRecord {
    if(largeTransfers?.typed!=true || file.sizeBytes!=null && file.sha256!=null) return file
    val detail=api(connection).artefactFile(workspace.id,workspace.appNpub,file.id)
    require(detail.channelId==file.channelId && detail.storageObjectId==file.storageObjectId && detail.sizeBytes!=null)
    return detail
}

suspend fun WorkspaceSync.download(connection: ConnectionRecord, workspace: WorkspaceRecord, file: FileRecord, cache: FileCache, version: studio.otherstuff.ambulando.core.transport.FileVersionRecord? = null) {
    engine.enqueueRead(WorkspaceSync.downloadKey(workspace.id, file.id), SyncPriority.USER, force = true) {
        identity.requireReader(connection.signerNpub)
        if (workspace.accessRemoved || file.accessRemoved || store.reader.isChannelAccessRemoved(workspace.id, file.channelId)) return@enqueueRead
        val detail=if(version==null) transferMetadata(connection,workspace,file) else file
        if(largeTransfers!=null && (detail.sizeBytes ?: 0)>8_388_608) {
            require(version==null || version.fileId==file.id && version.sha256==file.sha256)
            largeTransfers.download(detail,cache.file(file),version?.id)
            store.writer.touch(setOf(ChangeKey(StoreTable.FILES,workspace.id)))
            return@enqueueRead
        }
        val bytes = if (version == null) api(connection).fileObject(workspace.id, workspace.appNpub, file.id).bytes
            else { require(version.fileId == file.id); api(connection).fileVersionBytes(workspace.id, workspace.appNpub, file.id, version) }
        checkCancelled()
        if (file.sha256 != null && studio.otherstuff.ambulando.core.nostr.Sha256Hex.of(bytes) != file.sha256) throw studio.otherstuff.ambulando.core.transport.FileTransferError.Integrity
        cache.store(bytes, file)
        store.writer.touch(setOf(ChangeKey(StoreTable.FILES, workspace.id)))
    }
}

/** Awaited, user-initiated export: errors reach the save UI instead of becoming background retries. */
suspend fun WorkspaceSync.downloadForExport(connection: ConnectionRecord, workspace: WorkspaceRecord, file: FileRecord, cache: FileCache, version: studio.otherstuff.ambulando.core.transport.FileVersionRecord? = null): File =
    engine.perform("export:${workspace.id}:${file.id}:${version?.id.orEmpty()}") {
        identity.requireReader(connection.signerNpub)
        require(!workspace.accessRemoved && !file.accessRemoved && !store.reader.isChannelAccessRemoved(workspace.id, file.channelId)) { "This file is no longer available to you." }
        require(version == null || (version.fileId == file.id && version.sha256 != null && version.sha256 == file.sha256))
        cache.cached(file) ?: run {
            val detail=if(version==null) transferMetadata(connection,workspace,file) else file
            if(largeTransfers!=null && (detail.sizeBytes ?: 0)>8_388_608) return@run largeTransfers.download(detail,cache.file(file),version?.id)
            val bytes = if (version == null) api(connection).fileObject(workspace.id, workspace.appNpub, file.id).bytes
                else { require(version.fileId == file.id); api(connection).fileVersionBytes(workspace.id, workspace.appNpub, file.id, version) }
            if (file.sha256 != null && studio.otherstuff.ambulando.core.nostr.Sha256Hex.of(bytes) != file.sha256) throw studio.otherstuff.ambulando.core.transport.FileTransferError.Integrity
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            cache.store(bytes, file).also { store.writer.touch(setOf(ChangeKey(StoreTable.FILES, workspace.id))) }
        }
    }

suspend fun WorkspaceSync.openLargeAttachment(connection:ConnectionRecord,workspace:WorkspaceRecord,channel:String,
    attachment:studio.otherstuff.ambulando.core.transport.MessageAttachment,cache:FileCache):File {
    val id=studio.otherstuff.ambulando.core.transport.TowerAPI.uuid(attachment.storageObjectId)
    return engine.perform("attachment-export:${workspace.id}:$id",SyncPriority.USER) {
        identity.requireSigner(connection.signerNpub)
        require(!workspace.accessRemoved && !store.reader.isChannelAccessRemoved(workspace.id,channel))
        val target=cache.attachmentFile(workspace.id,id)
        requireNotNull(largeTransfers).downloadMessage(channel,attachment,target)
        store.writer.touch(setOf(ChangeKey(StoreTable.FILES,workspace.id)))
        target
    }
}

/** Chat attachment bytes (signed `GET /api/v4/storage/:id/content` on the pinned origin), cached by object id. */
suspend fun WorkspaceSync.downloadAttachment(connection: ConnectionRecord, workspace: WorkspaceRecord, objectId: String, cache: FileCache) {
    engine.enqueueRead(WorkspaceSync.attachmentKey(workspace.id, objectId), SyncPriority.VISIBLE) {
        val target = cache.attachmentFile(workspace.id, objectId)
        if (target.exists()) return@enqueueRead
        identity.requireSigner(connection.signerNpub)
        val sealed = studio.otherstuff.ambulando.core.wsenc.EncryptedWorkspaceGuard.isEncrypted(connection.origin, workspace.id)
        // Multipart/large-object transfers are not supported in a sealed workspace: bytes come through the signed route and are opened here.
        if(!sealed && largeTransfers?.downloadAttachment(objectId,target)==true) {
            store.writer.touch(setOf(ChangeKey(StoreTable.FILES,workspace.id)))
            return@enqueueRead
        }
        val downloaded = api(connection).storageContent(objectId)
        checkCancelled()
        // Sealed workspace: only a verified, decrypted blob is cached; ciphertext is never kept as the file.
        val bytes = if (sealed) studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryption.openBlob(connection.origin, workspace.id, objectId, downloaded) else downloaded
        cache.storeAttachment(workspace.id, objectId, bytes)
        store.writer.touch(setOf(ChangeKey(StoreTable.FILES, workspace.id)))
    }
}

/** Lightweight File resolution for native navigation; no body, versions or editor assets. */
suspend fun WorkspaceSync.threadFileMetadata(connection: ConnectionRecord, workspace: WorkspaceRecord, fileId: String): FileRecord =
    engine.perform(WorkspaceSync.threadFileMetadataKey(workspace.id, fileId), SyncPriority.VISIBLE) {
        check(!workspace.accessRemoved) { "Workspace access is unavailable." }
        identity.requireReader(connection.signerNpub)
        val cached = store.reader.file(workspace.id, fileId)
        check(cached?.accessRemoved != true && cached?.channelId?.let { store.reader.isChannelAccessRemoved(workspace.id, it) } != true) { "File access is unavailable." }
        val file = api(connection).artefactFile(workspace.id, workspace.appNpub, fileId)
        checkCancelled()
        require(!file.archived)
        store.writer.upsertFiles(workspace.id, listOf(file))
        file
    }

/** Shared-reference discovery resolves labels without opening editors or manufacturing exact revision context. */
suspend fun WorkspaceSync.threadArtefactTitle(
    connection: ConnectionRecord, workspace: WorkspaceRecord,
    member: studio.otherstuff.ambulando.core.chat.ThreadArtefactMember,
): String {
    if (member.kind == "file") {
        val file = threadFileMetadata(connection, workspace, member.id)
        require(ArtefactType.of(file) in listOf(ArtefactType.WHITEBOARD, ArtefactType.HTML)) { "This file opens in the native reader and cannot be attached as an editor context." }
        return file.displayName
    }
    return engine.perform(WorkspaceSync.docMetadataKey(workspace.id, member.id), SyncPriority.VISIBLE) {
        check(!workspace.accessRemoved) { "Workspace access is unavailable." }
        identity.requireReader(connection.signerNpub)
        val cached = store.reader.doc(workspace.id, member.id)
        check(cached?.accessRemoved != true && cached?.channelId?.let { store.reader.isChannelAccessRemoved(workspace.id, it) } != true) { "Document access is unavailable." }
        val doc = api(connection).doc(workspace.id, workspace.appNpub, member.id)
        checkCancelled()
        require(doc.id == member.id && !doc.archived)
        store.writer.upsertDocs(workspace.id, listOf(doc))
        doc.title
    }
}
