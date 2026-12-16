package studio.otherstuff.ambulando.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import studio.otherstuff.ambulando.app.ui.chat.statusLabel
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.AmbType
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import studio.otherstuff.ambulando.app.ui.work.FormDivider
import studio.otherstuff.ambulando.app.ui.work.FormGroup
import studio.otherstuff.ambulando.core.chat.ComposerUpload
import studio.otherstuff.ambulando.core.chat.MentionCodec
import studio.otherstuff.ambulando.core.crypto.IdentityState
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.transport.bool
import studio.otherstuff.ambulando.core.workspaces.WorkspaceRuntime

internal sealed class LocalQueueEntry {
    abstract val id: String
    abstract val workspaceLabel: String
    abstract val locationLabel: String
    abstract val title: String
    abstract val reason: String
    abstract val isActive: Boolean
    abstract val uncertainDelivery: Boolean
    abstract val removeLabel: String

    data class MessageSend(
        val item: OutboxItem,
        override val workspaceLabel: String,
        override val locationLabel: String,
        override val title: String,
        override val reason: String,
    ) : LocalQueueEntry() {
        override val id: String get() = "outbox:${item.id}"
        override val isActive: Boolean get() = item.state == OutboxState.SENDING
        override val uncertainDelivery: Boolean get() = item.canRemoveLocally
        override val removeLabel: String get() = if (uncertainDelivery) "Remove from local queue" else "Cancel send"
    }

    data class ComposerAttachmentUpload(
        val upload: ComposerUpload,
        override val workspaceLabel: String,
        override val locationLabel: String,
        override val title: String,
        override val reason: String,
    ) : LocalQueueEntry() {
        override val id: String get() = "upload:${upload.id}"
        override val isActive: Boolean get() = upload.isActive
        override val uncertainDelivery: Boolean get() = upload.prepared != null
        override val removeLabel: String get() = if (uncertainDelivery) "Remove from local queue" else "Remove upload"
    }

    data class FileAttachmentUpload(
        val item: WriteItem,
        override val workspaceLabel: String,
        override val locationLabel: String,
        override val title: String,
        override val reason: String,
    ) : LocalQueueEntry() {
        override val id: String get() = "write:${item.id}"
        override val isActive: Boolean get() = item.state == WriteState.SENDING
        override val uncertainDelivery: Boolean get() = item.payloadObject.bool("ambiguous") == true
        override val removeLabel: String get() = if (uncertainDelivery) "Remove from local queue" else "Remove upload"
    }
}

internal data class WorkspaceSyncIssueSummary(
    val boundaryId: String,
    val workspaceLabel: String,
    val reason: String,
)

internal data class LocalQueueSnapshot(
    val entries: List<LocalQueueEntry> = emptyList(),
    val workspaceIssues: List<WorkspaceSyncIssueSummary> = emptyList(),
    val locked: Boolean = false,
)

internal suspend fun loadLocalQueueSnapshot(model: AppModel): LocalQueueSnapshot {
    val unlocked = model.identityState as? IdentityState.Unlocked ?: return LocalQueueSnapshot(locked = true)
    val npub = unlocked.npub
    val runtimes = model.entries
        .filter { it.enabled && it.connection.signerNpub == npub && !it.workspace.accessRemoved }
        .mapNotNull { it.runtime }
    val items = ArrayList<LocalQueueEntry>()
    val issues = ArrayList<WorkspaceSyncIssueSummary>()

    for (rt in runtimes) {
        val w = rt.workspace
        val c = rt.connection
        val status = rt.engine.status.value
        val validationIssue = rt.validationIssue.value
        val workspaceReason = when {
            status.errors.isNotEmpty() -> status.errors.values.first()
            validationIssue != null -> validationIssue
            status.connectionFailures.isNotEmpty() -> "Offline or reconnecting to NStack."
            !rt.canSend -> "Waiting for workspace connection and verification."
            else -> null
        }
        if (workspaceReason != null) {
            issues += WorkspaceSyncIssueSummary(rt.boundary.id, w.label, workspaceReason)
        }

        val channelsById = runCatching { rt.store.reader.channels(w.id).associateBy { it.id } }.getOrDefault(emptyMap())
        suspend fun conversationAccessible(channelId: String, threadId: String?): Boolean {
            if (rt.store.reader.isChannelAccessRemoved(w.id, channelId)) return false
            if (threadId != null && rt.store.reader.isAccessRemoved(w.id, FlaggedTable.THREADS, threadId)) return false
            return true
        }
        suspend fun locationLabel(channelId: String, threadId: String?): String {
            val channelName = channelsById[channelId]?.name?.takeIf { it.isNotBlank() } ?: "Channel"
            val threadTitle = threadId?.let { runCatching { rt.store.reader.thread(w.id, it)?.title }.getOrNull() }
                ?.takeIf { it.isNotBlank() }
            return if (threadTitle != null) "$channelName · $threadTitle" else channelName
        }

        // 1. Local chat outbox sends for this account across accessible conversations.
        val outboxRows = runCatching { rt.store.reader.outbox(c.id, npub) }.getOrDefault(emptyList())
        for (row in outboxRows) {
            if (row.workspaceId != w.id || row.origin != c.origin || row.appNpub != w.appNpub) continue
            if (!conversationAccessible(row.channelId, row.threadId)) continue
            val decoded = MentionCodec.decode(row.body).text.trim()
            val preview = when {
                decoded.isNotEmpty() -> decoded
                row.attachments.size == 1 -> "Attachment: ${row.attachments.single().filename}"
                row.attachments.isNotEmpty() -> "${row.attachments.size} attachments"
                else -> "Pending message"
            }
            val reason = when {
                row.state == OutboxState.SENDING -> "Sending…"
                !rt.canSend -> listOfNotNull(row.statusLabel(false), validationIssue).distinct().joinToString(" — ")
                !row.lastError.isNullOrBlank() -> row.lastError!!
                else -> row.statusLabel(rt.canSend)
            }
            items += LocalQueueEntry.MessageSend(
                item = row,
                workspaceLabel = w.label,
                locationLabel = locationLabel(row.channelId, row.threadId),
                title = preview,
                reason = reason,
            )
        }

        // 2. Composer image/file uploads (live failed/pending + persisted interrupted uploads after restart).
        val uploads = runCatching { rt.uploads.inspectPending(c.id, w.id, w.appNpub) }.getOrDefault(emptyList())
        for (upload in uploads) {
            if (!conversationAccessible(upload.target.channelId, upload.target.threadId)) continue
            val reason = when (val phase = upload.phase) {
                is ComposerUpload.Phase.Failed -> phase.message
                ComposerUpload.Phase.Preparing -> "Preparing upload…"
                ComposerUpload.Phase.Waiting -> if (!rt.canSend) "Waiting for workspace connection and verification." else "Waiting to upload…"
                ComposerUpload.Phase.Uploading -> "Uploading…"
                is ComposerUpload.Phase.Done -> continue
            }
            items += LocalQueueEntry.ComposerAttachmentUpload(
                upload = upload,
                workspaceLabel = w.label,
                locationLabel = locationLabel(upload.target.channelId, upload.target.threadId),
                title = upload.filename.ifBlank { "Attachment upload" },
                reason = reason,
            )
        }

        // 3. Durable file upload writes (Files tab uploads) for accessible channels.
        val fileWrites = runCatching { rt.store.reader.writes(c.id, npub) }.getOrDefault(emptyList())
            .filter { it.kind == WriteKind.FILE_UPLOAD && it.workspaceId == w.id && it.origin == c.origin && it.appNpub == w.appNpub }
        for (write in fileWrites) {
            val channelId = write.string("channel_id")
            if (channelId != null && rt.store.reader.isChannelAccessRemoved(w.id, channelId)) continue
            val name = write.string("file_name") ?: write.string("display_name") ?: "File upload"
            val location = channelId?.let { channelsById[it]?.name?.takeIf { n -> n.isNotBlank() } } ?: "Files"
            val reason = when {
                write.state == WriteState.SENDING -> "Uploading…"
                !rt.canSend -> listOfNotNull("Waiting for workspace connection and verification.", validationIssue).distinct().joinToString(" — ")
                !write.lastError.isNullOrBlank() -> write.lastError!!
                write.state == WriteState.FAILED -> "Upload failed."
                write.state == WriteState.RETRYING -> "Retrying upload…"
                else -> "Waiting to upload…"
            }
            items += LocalQueueEntry.FileAttachmentUpload(
                item = write,
                workspaceLabel = w.label,
                locationLabel = location,
                title = name,
                reason = reason,
            )
        }
    }

    return LocalQueueSnapshot(entries = items, workspaceIssues = issues, locked = false)
}

@Composable
internal fun LocalQueueScreen(model: AppModel, onBack: () -> Unit) {
    val amb = Amb.colors
    val scope = rememberCoroutineScope()
    BackHandler(onBack = onBack)

    var refreshTick by remember { mutableIntStateOf(0) }
    var snapshot by remember { mutableStateOf(LocalQueueSnapshot()) }
    var pendingRemoval by remember { mutableStateOf<LocalQueueEntry?>(null) }
    var busy by remember { mutableStateOf(false) }

    val runtimesKey = model.entries
        .filter { it.enabled && !it.workspace.accessRemoved }
        .map { it.id to it.runtime?.store?.path }

    LaunchedEffect(model.identityState, runtimesKey, refreshTick) {
        snapshot = loadLocalQueueSnapshot(model)
    }

    // Reactively re-read local SQLite queues, composer uploads, and runtime status without network calls.
    LaunchedEffect(model.identityState, runtimesKey) {
        val runtimes: List<WorkspaceRuntime> = model.entries
            .filter { it.enabled && !it.workspace.accessRemoved }
            .mapNotNull { it.runtime }
        if (runtimes.isEmpty()) return@LaunchedEffect
        val signals = buildList {
            for (rt in runtimes) {
                add(rt.store.changes.stream())
                add(rt.uploads.items)
                add(rt.engine.status)
                add(rt.readiness)
            }
        }
        merge(*signals.toTypedArray()).collect {
            snapshot = loadLocalQueueSnapshot(model)
        }
    }

    Column(Modifier.fillMaxSize().background(amb.canvas).safeDrawingPadding()) {
        Row(
            Modifier.fillMaxWidth().background(amb.background).padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack, modifier = Modifier.testTag("queue.back")) { Text("‹  Advanced") }
            Text(
                "Local queue",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f).padding(start = 4.dp),
            )
        }

        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            if (snapshot.locked) {
                FormGroup("Account locked") {
                    Text(
                        "Unlock your account to inspect or manage local queued sends and uploads.",
                        fontSize = AmbType.body,
                        color = amb.mutedForeground,
                        modifier = Modifier.padding(16.dp).testTag("queue.locked"),
                    )
                }
                return@Column
            }

            if (snapshot.workspaceIssues.isNotEmpty()) {
                FormGroup(
                    "Workspace sync status",
                    "Workspace connection or sync issues are separate from your local send queue.",
                ) {
                    Column(Modifier.testTag("queue.workspaceIssues")) {
                        snapshot.workspaceIssues.forEachIndexed { index, issue ->
                            if (index > 0) FormDivider()
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(issue.workspaceLabel, fontSize = AmbType.body, fontWeight = FontWeight.SemiBold, color = amb.foreground)
                                Text(issue.reason, fontSize = AmbType.caption, color = amb.mutedForeground)
                            }
                        }
                    }
                }
            }

            FormGroup(
                "Pending sends and failed uploads (${snapshot.entries.size})",
                "Read directly from this device. Removing an item keeps your drafts and other queued work.",
            ) {
                if (snapshot.entries.isEmpty()) {
                    val emptyText = if (snapshot.workspaceIssues.isNotEmpty()) {
                        "Your local queue is empty. No messages or uploads are waiting on this device — the workspace sync failure above is separate from your send queue."
                    } else {
                        "Your local queue is empty. No messages or uploads are waiting to send."
                    }
                    Text(
                        emptyText,
                        fontSize = AmbType.body,
                        color = amb.mutedForeground,
                        modifier = Modifier.padding(16.dp).testTag("queue.empty"),
                    )
                } else {
                    snapshot.entries.forEachIndexed { index, entry ->
                        if (index > 0) FormDivider()
                        Column(
                            Modifier.fillMaxWidth().padding(16.dp).testTag("queue.item.${entry.id}"),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                "${entry.workspaceLabel} · ${entry.locationLabel}",
                                fontSize = AmbType.caption,
                                fontWeight = FontWeight.SemiBold,
                                color = amb.primaryText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                entry.title,
                                fontSize = AmbType.body,
                                color = amb.foreground,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                entry.reason,
                                fontSize = AmbType.caption,
                                color = amb.mutedForeground,
                            )
                            if (entry.isActive) {
                                Text(
                                    "In progress — cannot remove while active.",
                                    fontSize = AmbType.caption,
                                    color = amb.mutedForeground,
                                    modifier = Modifier.padding(top = 4.dp).testTag("queue.item.${entry.id}.active"),
                                )
                            } else {
                                Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.End) {
                                    TextButton(
                                        onClick = { pendingRemoval = entry },
                                        enabled = !busy,
                                        modifier = Modifier.testTag("queue.item.${entry.id}.remove"),
                                    ) {
                                        Text(entry.removeLabel, color = amb.destructive)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val target = pendingRemoval
    val liveTarget = target?.let { t -> snapshot.entries.firstOrNull { it.id == t.id } }
    if (target != null && liveTarget != null && !liveTarget.isActive && liveTarget.uncertainDelivery == target.uncertainDelivery) {
        val dialogTitle = when {
            target.uncertainDelivery -> "Remove from local queue?"
            target is LocalQueueEntry.MessageSend -> "Cancel this send?"
            else -> "Remove this upload?"
        }
        val dialogBody = when {
            target is LocalQueueEntry.MessageSend && target.uncertainDelivery ->
                "This message may already have been delivered. Removing it stops retries on this device. It won’t delete anything on the server. A delivered message can still appear in chat."
            target.uncertainDelivery ->
                "This upload may already have reached the server. Removing it stops retries on this device and keeps your draft text and other queued items."
            target is LocalQueueEntry.MessageSend ->
                "Remove this saved message and its queued attachments from this device? Your drafts and other queued items are kept."
            else ->
                "Remove this failed upload from this device? Your draft text and other queued items are kept."
        }
        val keepLabel = if (target is LocalQueueEntry.MessageSend) "Keep message" else "Keep upload"
        AlertDialog(
            onDismissRequest = { pendingRemoval = null },
            title = { Text(dialogTitle) },
            text = { Text(dialogBody) },
            dismissButton = {
                TextButton(onClick = { pendingRemoval = null }, modifier = Modifier.testTag("queue.keep")) {
                    Text(keepLabel)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (busy) return@TextButton
                        val chosen = target
                        pendingRemoval = null
                        busy = true
                        scope.launch {
                            try {
                                when (chosen) {
                                    is LocalQueueEntry.MessageSend -> model.removeQueuedSend(chosen.item)
                                    is LocalQueueEntry.ComposerAttachmentUpload -> model.removeQueuedComposerUpload(chosen.upload)
                                    is LocalQueueEntry.FileAttachmentUpload -> model.removeQueuedFileUpload(chosen.item)
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } finally {
                                busy = false
                                refreshTick++
                            }
                        }
                    },
                    modifier = Modifier.testTag("queue.confirmRemove"),
                ) {
                    Text(target.removeLabel, color = amb.destructive)
                }
            },
        )
    }
}
