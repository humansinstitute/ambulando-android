package studio.otherstuff.ambulando.app

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Flag
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material3.*
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import studio.otherstuff.ambulando.app.ui.theme.IconButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.app.ui.nav.*
import studio.otherstuff.ambulando.app.ui.shell.LocalRouteExit
import studio.otherstuff.ambulando.app.ui.work.PickerRow
import studio.otherstuff.ambulando.core.chat.*
import studio.otherstuff.ambulando.core.deck.PersonalAgentLauncher
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.surfaces.PinRecord
import studio.otherstuff.ambulando.core.transport.MessageRecord

/** A phone thread keeps one Back action, its title, Pin and the thread menu. */
@Composable internal fun ThreadHeader(model: AppModel, threadId: String, enabled: Boolean, channelId: String? = null) {
    val w = model.workspace ?: return
    val exit = LocalRouteExit.current
    val compactActions = studio.otherstuff.ambulando.app.ui.shell.LocalCompactChatActions.current
    // Messages of the thread's own channel (or, when it is not known yet, of any channel) and the thread record.
    val messageChanges = remember(w.id, channelId) {
        channelId?.let { ScreenInvalidation.conversation(w.id, it) } ?: ScreenInvalidation.tables(w.id, setOf(StoreTable.MESSAGES, StoreTable.THREADS, StoreTable.CHANNELS))
    }
    val menu by remember(w.id, threadId, channelId) { model.store.liveQuery(messageChanges) {
        model.store.reader.threadMenu(w.id, threadId) to model.store.reader.thread(w.id, threadId)?.title
    } }.collectAsState(null)
    val record by remember(w.id, threadId) { model.store.liveQuery(ScreenInvalidation.thread(w.id)) { model.store.reader.thread(w.id, threadId) } }.collectAsState(null)
    val participants by remember(w.id, threadId, channelId) { model.store.liveQuery(messageChanges) {
        model.store.reader.conversationParticipants(w.id, threadId)
    } }.collectAsState(emptyList())
    var renaming by remember(threadId) { mutableStateOf(false) }
    var addToGoal by remember(threadId) { mutableStateOf(false) }
    if (addToGoal) AddToGoalSheet(model, studio.otherstuff.ambulando.core.goals.GoalLinkType.CHAT, threadId, record?.channelId) { addToGoal = false }
    Row(Modifier.fillMaxWidth().testTag("thread.header"), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        if (exit != null) IconButton(onClick = exit, modifier = Modifier.testTag("nav.back")) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back to conversations") }
        Column(Modifier.weight(1f).padding(start = 12.dp, top = 6.dp, bottom = 6.dp)) {
            Text(menu?.second?.let(MentionCodec::plain)?.takeIf { it.isNotBlank() } ?: menu?.first?.root?.body?.let(MentionCodec::plain)?.lineSequence()?.firstOrNull() ?: "Conversation", maxLines = if (compactActions != null) 1 else 2,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
            Text(listOfNotNull((record?.channelId ?: menu?.first?.root?.channelId)?.let { channelLabels(model)[it] }, participants.joinToString(", ").takeIf { it.isNotBlank() }).joinToString(" · "),
                maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall, color = studio.otherstuff.ambulando.app.ui.theme.Amb.colors.mutedForeground)
        }
        LocalThreadArtefacts.current?.let { artefacts ->
            IconButton(onClick = { artefacts.listing = true }, enabled = !artefacts.busy, modifier = Modifier.testTag("thread.artefacts.open")) {
                Icon(Icons.Outlined.FolderOpen, "Thread artefacts (${artefacts.members.size})")
            }
        }
        if (compactActions == null) RecordPin(model, PinRecord.ResourceType.THREAD, threadId)
        if (compactActions == null) IconButton(onClick = { addToGoal = true }, enabled = record != null, modifier = Modifier.testTag("thread.addToGoal")) { Icon(Icons.Outlined.Flag, "Add to goal") }
        MessageMenu(model, menu?.first?.root, menu?.first?.rootMessageId, menu?.first?.reference, menu?.first?.autopilotSource,
            enabled, "thread", "Thread menu", conversationThreadId = threadId, onRename = if (record != null) ({ renaming = true }) else null,
            extraItems = if (compactActions != null) { dismiss ->
                RecordPin(model, PinRecord.ResourceType.THREAD, threadId, inMenu = true, onInvoked = dismiss)
                DropdownMenuItem(text = { Text("Add to goal") }, enabled = record != null,
                    onClick = { dismiss(); addToGoal = true }, modifier = Modifier.testTag("thread.addToGoal"))
                studio.otherstuff.ambulando.app.ui.shell.CompactChatMenuItems(compactActions, dismiss)
            } else null)
    }
    if (renaming) record?.let { RenameThreadDialog(model, it) { renaming = false } }
}

/**
 * Renames the conversation online (Tower decides who may). The draft is kept in the field on any failure, with the
 * reason beside it; success stores Tower's answer so the header and lists follow.
 */
@Composable private fun RenameThreadDialog(model: AppModel, thread: studio.otherstuff.ambulando.core.transport.ThreadRecord, dismiss: () -> Unit) {
    val w = model.workspace ?: return; val c = model.connection ?: return
    val services = LocalAppServices.current
    // Fixed when the editor opens: a rename elsewhere is detected against this title and version, never overwritten.
    val originalTitle = remember(thread.id) { thread.title }
    val originalVersion = remember(thread.id) { thread.rowVersion }
    var title by remember(thread.id) { mutableStateOf(thread.title?.let(MentionCodec::plain).orEmpty()) }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = { if (!working) dismiss() }, title = { Text("Rename thread") }, text = {
        Column {
            OutlinedTextField(title, { title = it; error = null }, singleLine = true, label = { Text("Title") }, modifier = Modifier.testTag("thread.rename.field"))
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("thread.rename.error")) }
        }
    }, confirmButton = { TextButton(enabled = !working && title.isNotBlank() && services.unlocked, modifier = Modifier.testTag("thread.rename.save"), onClick = {
        working = true; error = null
        model.act {
            try {
                model.sync.renameThread(c, w, thread.id, title, originalVersion, originalTitle)
                dismiss()
            } catch (e: ThreadRenameException) { error = e.message } finally { working = false }
        }
    }) { Text(if (working) "Saving…" else "Save") } }, dismissButton = { TextButton(enabled = !working, onClick = dismiss) { Text("Cancel") } })
}

/** Shared header/message menu; all mutation controls also respect local access loss and author identity. */
@Composable internal fun MessageMenu(
    model: AppModel, message: MessageRecord?, rootId: String?, reference: String?, autopilot: MessageRecord?,
    enabled: Boolean, prefix: String, label: String, conversationThreadId: String? = message?.effectiveThreadId ?: message?.threadId, onRename: (() -> Unit)? = null,
    /** Edit of the author's own message (shown only when given). */
    onEdit: (() -> Unit)? = null,
    onReact: (() -> Unit)? = null,
    /** Delete handled by the screen (its dialog outlives a row that scrolls away); otherwise the menu confirms itself. */
    onDelete: (() -> Unit)? = null,
    extraItems: (@Composable (() -> Unit) -> Unit)? = null,
) {
    val w = model.workspace ?: return
    val c = model.connection ?: return
    val services = LocalAppServices.current
    val context = LocalContext.current
    var expanded by remember(message?.id, reference) { mutableStateOf(false) }
    var reminding by remember(c.id, w.id, message?.id) { mutableStateOf(false) }
    var reminderTask by remember(c.id, w.id, message?.id) { mutableStateOf<studio.otherstuff.ambulando.core.transport.TaskRecord?>(null) }
    var gettingItDone by remember(message?.id) { mutableStateOf(false) }
    var deleting by remember(message?.id) { mutableStateOf(false) }
    var failure by remember(message?.id) { mutableStateOf<String?>(null) }
    var branching by remember(message?.id) { mutableStateOf(false) }
    val branchRequestId = remember(message?.id) { "branch:${java.util.UUID.randomUUID()}" }
    var tagging by remember(c.id, w.id, message?.id) { mutableStateOf(false) }
    val people by remember(c.id, w.id) { model.store.liveQuery({ it.workspaceId == w.id || it.table == StoreTable.PROFILES }) { model.store.reader.people(c.id, w.id) } }.collectAsState(null)
    val chief = model.chiefOfStaffAssignment?.takeIf { it.workspaceId == w.id && it.appNpub == w.appNpub && it.isAssigned }
    val chiefName = chief?.assignedNpub?.let { chiefTagName(it, people?.person(it), chief.assignedDisplayName) }
    val edits by remember(c.id, w.id, message?.id) { model.store.liveQuery({ it.table == StoreTable.WRITES }) {
        message?.let { model.store.reader.workspaceWrites(c.id, w.id, it.id).any { write -> write.kind == WriteKind.MESSAGE_EDIT } } ?: false
    } }.collectAsState(false)
    val writable = enabled && services.unlocked && message?.accessRemoved != true
    val canMutate = writable && message?.readOnly != true
    fun copy(text: String) { context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, text)) }
    Box {
        IconButton(onClick = { expanded = true }, enabled = extraItems != null || message != null || reference != null || autopilot != null || onRename != null,
            modifier = Modifier.testTag("$prefix.actions")) { Icon(Icons.Outlined.MoreHoriz, label) }
        DropdownMenu(expanded, { expanded = false }) {
            extraItems?.invoke { expanded = false }
            if (onReact != null) DropdownMenuItem({ Text("Add reaction") }, enabled = canMutate,
                onClick = { expanded = false; onReact() }, modifier = Modifier.testTag("$prefix.menu.react"))
            if (message != null && !message.deleted && rootId != null) DropdownMenuItem({ Text("Get it done") }, enabled = writable,
                onClick = { expanded = false; gettingItDone = true }, modifier = Modifier.testTag("$prefix.menu.getitdone"))
            if (!BuildConfig.GRANDPARENT_CHAT && message != null && !message.deleted) DropdownMenuItem(
                { Text(if (reminding) "Saving reminder…" else "Remind me") }, enabled = services.unlocked && !message.accessRemoved && !w.accessRemoved && !reminding,
                onClick = {
                    expanded = false; reminding = true
                    val entry = model.activeEntry
                    model.act {
                        try { reminderTask = model.saveChatReminder(requireNotNull(entry), message, conversationThreadId) }
                        catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (e: Exception) { failure = e.message ?: "Could not confirm the reminder. Try again to check the same request." }
                        finally { reminding = false }
                    }
                }, modifier = Modifier.testTag("$prefix.menu.remind"))
            if (message != null) DropdownMenuItem({ Text("Copy message") },
                onClick = { expanded = false; copy(MentionCodec.plain(message.body)) }, modifier = Modifier.testTag("$prefix.menu.copy"))
            if (prefix != "thread" && message != null && message.threadId != null && !message.deleted) DropdownMenuItem(
                { Text(if (branching) "Branching…" else "Branch from here") }, enabled = writable && !branching, onClick = {
                    expanded = false; branching = true
                    model.act {
                        try {
                            val recipient = model.store.reader.members(w.id).firstOrNull { it.npub == message.senderNpub && it.isAgent }?.npub
                                ?: model.store.reader.workspaceAgents(w.id).firstOrNull { it.agentNpub == message.senderNpub }?.agentNpub
                            val created = model.sync.branchThread(c, w, message, recipient, branchRequestId, conversationThreadId)
                            services.open(WorkRoute.Thread(w.id, created.channelId, created.id))
                        } finally { branching = false }
                    }
                }, modifier = Modifier.testTag("$prefix.menu.branch"))
            if (autopilot != null) DropdownMenuItem({ Text("Autopilot Link") }, onClick = {
                expanded = false
                model.act {
                    val launchers = PersonalAgentLauncher.decodeList(model.store.reader.state(PersonalAgentLauncher.stateKey(c.id, w.id)))
                    val url = AutopilotSessionLink.resolve(autopilot, w.raw, launchers)
                    if (url != null) services.openUrl(url) else failure = "This workspace has no supported HTTPS Autopilot address for this session."
                }
            }, modifier = Modifier.testTag("$prefix.menu.autopilot"))
            if (reference != null) DropdownMenuItem({ Text("Copy reference") }, onClick = { expanded = false; copy(reference) },
                modifier = Modifier.testTag("$prefix.menu.ref"))
            if (onRename != null) DropdownMenuItem({ Text("Rename thread") }, enabled = writable, onClick = { expanded = false; onRename() },
                modifier = Modifier.testTag("$prefix.menu.rename"))
            if (chiefName != null && message != null && canTagChiefMessage(message, c.signerNpub)) DropdownMenuItem(
                { Text(if (tagging) "Saving tag…" else "Tag: $chiefName") }, enabled = canMutate && !w.accessRemoved && !tagging && !edits,
                onClick = {
                    expanded = false; tagging = true
                    model.tagChiefOfStaff(message) { error -> tagging = false; if (error != null) failure = error }
                }, modifier = Modifier.testTag("$prefix.menu.tagChiefOfStaff"))
            if (onEdit != null && message?.readOnly != true) DropdownMenuItem({ Text("Edit message") }, enabled = canMutate,
                onClick = { expanded = false; onEdit() }, modifier = Modifier.testTag("$prefix.menu.edit"))
            if (message != null && !message.deleted && message.senderNpub == c.signerNpub && !message.readOnly) DropdownMenuItem({ Text("Delete message") }, enabled = writable,
                onClick = { expanded = false; if (onDelete != null) onDelete() else deleting = true }, modifier = Modifier.testTag("$prefix.menu.delete"))
        }
    }
    if (gettingItDone && message != null && rootId != null) GetItDoneDialog(model, message, rootId, conversationThreadId, writable) { gettingItDone = false }
    if (deleting && message != null) AlertDialog(onDismissRequest = { deleting = false }, title = { Text("Delete this message for everyone?") },
        confirmButton = { TextButton(destructive = true, enabled = writable, modifier = Modifier.testTag("$prefix.delete.confirm"), onClick = {
            if (model.submit(WriteIntent(WriteKind.MESSAGE_DELETE, message.id, buildJsonObject {
                put("channel_id", message.channelId); put("row_version", message.rowVersion); message.threadId?.let { put("thread_id", it) }
            }))) deleting = false
        }) { Text("Delete") } }, dismissButton = { TextButton(onClick = { deleting = false }) { Text("Cancel") } })
    reminderTask?.let { task -> AlertDialog(onDismissRequest = { reminderTask = null }, title = { Text("Reminder saved") },
        text = { Text("Saved to your Note to self task board.") },
        confirmButton = { TextButton(onClick = { reminderTask = null; services.open(WorkRoute.Task(w.id, task.id)) }, modifier = Modifier.testTag("reminder.openTask")) { Text("Open task") } },
        dismissButton = { TextButton(onClick = { reminderTask = null }) { Text("Done") } }) }
    failure?.let { AlertDialog(onDismissRequest = { failure = null }, text = { Text(it) }, confirmButton = { TextButton(onClick = { failure = null }) { Text("OK") } }) }
}

@Composable private fun GetItDoneDialog(model: AppModel, message: MessageRecord, rootId: String, threadId: String?, enabled: Boolean, dismiss: () -> Unit) {
    val w = model.workspace ?: return
    val members by remember(model.store, w.id) { model.store.liveQuery({ it.workspaceId == w.id || it.table == studio.otherstuff.ambulando.core.store.StoreTable.PROFILES }) { model.store.reader.directoryMembers(w.id) } }.collectAsState(emptyList())
    val messages by produceState(listOf(message), w.id, message.id) {
        value = threadId?.let { model.store.reader.threadMessages(w.id, it, 6) }?.takeIf { it.isNotEmpty() } ?: listOf(message)
    }
    var title by remember { mutableStateOf("") }
    var extra by remember { mutableStateOf("") }
    var output by remember { mutableStateOf(GetItDone.Output.CHAT) }
    var assignee by remember { mutableStateOf<String?>(null) }
    var failure by remember { mutableStateOf(false) }
    var assigneeChosen by remember { mutableStateOf(false) }
    LaunchedEffect(members) {
        if (!assigneeChosen && message.senderNpub != model.connection?.signerNpub) {
            members.firstOrNull { it.npub == message.senderNpub }?.let { assignee = it.npub; assigneeChosen = true }
        }
    }
    AlertDialog(onDismissRequest = dismiss, title = { Text("Get it done") }, text = {
        Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()).testTag("getitdone.form")) {
            OutlinedTextField(title, { title = it }, label = { Text("What should happen?") }, modifier = Modifier.testTag("getitdone.title"))
            PickerRow("Output", output.label, GetItDone.Output.entries.map { it.label to it }, { output = it }, tag = "getitdone.output")
            PickerRow("Assignee", members.firstOrNull { it.npub == assignee }?.label ?: "Unassigned",
                listOf<Pair<String, String?>>("Unassigned" to null) + members.map { it.label to it.npub }, { assignee = it; assigneeChosen = true }, tag = "getitdone.assignee")
            OutlinedTextField(extra, { extra = it }, label = { Text("Extra instructions (optional)") }, maxLines = 4, modifier = Modifier.testTag("getitdone.extra"))
            Text(GetItDone.excerpt(messages), style = MaterialTheme.typography.bodySmall, maxLines = 4)
            if (failure) Text("Could not queue the task. Check your connection and try again.")
        }
    }, confirmButton = { TextButton(enabled = enabled && title.isNotBlank(), modifier = Modifier.testTag("getitdone.create"), onClick = {
        if (model.submit(GetItDone.intent(message.copy(threadId = threadId), rootId, title, output, extra, assignee, messages))) dismiss() else failure = true
    }) { Text("Create task") } }, dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } })
}
