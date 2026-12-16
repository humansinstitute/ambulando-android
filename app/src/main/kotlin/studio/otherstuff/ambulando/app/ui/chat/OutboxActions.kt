package studio.otherstuff.ambulando.app.ui.chat

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import studio.otherstuff.ambulando.app.ui.theme.Amb
import androidx.compose.material3.AlertDialog
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import studio.otherstuff.ambulando.core.chat.MentionCodec
import studio.otherstuff.ambulando.core.store.OutboxItem
import studio.otherstuff.ambulando.core.store.OutboxState

internal fun OutboxItem.statusLabel(canSend: Boolean): String = when {
    state == OutboxState.SENDING -> "Sending…"
    !canSend -> "Waiting for workspace connection and verification"
    state == OutboxState.AWAITING_SIGNATURE -> "Waiting to sign"
    state == OutboxState.QUEUED -> "Queued to send"
    state == OutboxState.RETRYING -> lastError ?: "Waiting to retry"
    else -> lastError ?: "Failed to send"
}

/** Retry always uses the selected outbox row. Returning to draft is available only before a request has been signed. */
@Composable
internal fun OutboxActions(
    item: OutboxItem,
    canSend: Boolean,
    onRetry: suspend (OutboxItem) -> Unit,
    onEdit: (suspend (OutboxItem) -> Unit)?,
    onCancel: (suspend (OutboxItem) -> Unit)?,
    inlineRetryTag: String? = null,
    actionScope: CoroutineScope = rememberCoroutineScope(),
) {
    val context = LocalContext.current
    val tag = "chat.outbox.${item.id}"
    val body = remember(item.body) { MentionCodec.decode(item.body).text }
    val mutable = item.state != OutboxState.SENDING
    val canEdit = item.canRestoreDraft && onEdit != null
    val localOnly = item.canRemoveLocally
    val canCancel = (item.canCancelSend || localOnly) && onCancel != null
    val removalLabel = if (localOnly) "Remove from local queue" else "Cancel send"
    val canRetry = mutable && canSend
    val inlineRetry = canRetry && inlineRetryTag != null &&
        (item.state == OutboxState.FAILED || item.state == OutboxState.RETRYING)
    var expanded by remember(item.id) { mutableStateOf(false) }
    var confirmation by remember(item.id, canCancel, localOnly) { mutableStateOf<OutboxItem?>(null) }
    var busy by remember(item.id) { mutableStateOf(false) }
    fun submit(action: suspend (OutboxItem) -> Unit) {
        if (busy) return
        expanded = false
        confirmation = null
        busy = true
        actionScope.launch {
            try { action(item) } finally { busy = false }
        }
    }
    if (inlineRetry && inlineRetryTag != null) TextButton(onClick = { submit(onRetry) }, enabled = !busy, modifier = Modifier.testTag(inlineRetryTag)) {
        Text("Retry saved send")
    }
    if (body.isBlank() && (!canRetry || inlineRetry) && !canEdit && !canCancel) return
    Box {
        TextButton(onClick = { expanded = true }, enabled = !busy, modifier = Modifier.testTag("$tag.actions")) {
            Text("Message actions")
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            if (body.isNotBlank()) DropdownMenuItem(
                text = { Text("Copy text") },
                onClick = {
                    expanded = false
                    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Message text", body))
                },
                modifier = Modifier.testTag("$tag.copy"),
            )
            if (canRetry && !inlineRetry) DropdownMenuItem(
                text = { Text(if (item.state == OutboxState.FAILED || item.state == OutboxState.RETRYING) "Retry saved send" else "Try sending") },
                onClick = { submit(onRetry) },
                modifier = Modifier.testTag("chat.outbox.retry.${item.id}"),
            )
            if (canEdit) DropdownMenuItem(
                text = { Text("Return to draft") },
                onClick = { submit(onEdit) },
                modifier = Modifier.testTag("$tag.edit"),
            )
            if (canCancel) DropdownMenuItem(
                text = { Text(removalLabel, color = Amb.colors.destructive) },
                onClick = { expanded = false; confirmation = item },
                modifier = Modifier.testTag("$tag.cancel"),
            )
        }
    }
    val selected = confirmation
    if (selected != null && canCancel && selected.request.contentEquals(item.request)) AlertDialog(
        onDismissRequest = { confirmation = null },
        title = { Text(if (localOnly) "Remove from local queue?" else "Cancel this send?") },
        text = { Text(if (localOnly)
            "This message may already have been delivered. Removing it stops retries on this device. It won’t delete anything on the server. A delivered message can still appear in chat."
        else "Remove this saved message and its queued attachments from this device?") },
        dismissButton = { TextButton(onClick = { confirmation = null }) { Text("Keep message") } },
        confirmButton = {
            TextButton(onClick = { submit { onCancel(selected) } }, modifier = Modifier.testTag("$tag.confirmCancel")) {
                Text(removalLabel, color = Amb.colors.destructive)
            }
        },
    )
}
