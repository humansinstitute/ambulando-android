package studio.otherstuff.ambulando.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import studio.otherstuff.ambulando.app.ui.rich.ImageLightbox
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.core.chat.*
import studio.otherstuff.ambulando.core.store.ChatTarget

private data class DraftImage(val id: String, val token: String, val title: String, val upload: ComposerUpload? = null)

@Composable
internal fun ComposerPills(
    model: AppModel, target: ChatTarget, text: String, mentions: List<Mention>, uploads: List<ComposerUpload>,
    preview: String?, show: (String?) -> Unit, remove: (String) -> Unit,
) {
    val actors = remember(text, mentions) { MentionCodec.encode(text, mentions).mentions }
    val images = remember(text, target, uploads) {
        val pending = uploads.filter {
            it.target == target && it.kind == UploadToken.Kind.IMAGE && UploadToken.containsToken(it.token, text)
        }.map { DraftImage(it.id, it.token, it.filename, it) }
        val stored = StorageMarkdown.references(text).filter { it.kind == "image" }.map {
            DraftImage(it.storageObjectId, StorageMarkdown.image(it.storageObjectId, it.filename), it.filename)
        }
        // A completed upload changes representation. Keep the same position as its placeholder in the editor.
        (pending + stored).sortedBy { text.indexOf(it.id) }
    }
    if (actors.isEmpty() && images.isEmpty()) return
    var person by remember { mutableStateOf<Mention?>(null) }
    person?.takeIf { it in actors }?.let {
        AlertDialog(onDismissRequest = { person = null }, title = { Text(it.visible) },
            text = { Text(it.type.raw + "\n" + it.id) },
            confirmButton = { TextButton(onClick = { person = null }) { Text("Close") } })
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp)
        .testTag("chat.pills"), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        actors.forEach { actor ->
            Pill(actor.visible, "chat.person.${actor.id}", { person = actor })
        }
        images.forEachIndexed { index, image ->
            val upload = image.upload
            val id = image.id
            val label = "Image ${index + 1}"
            if (upload == null) {
                Pill(label, "chat.image.$id", { show(image.token) },
                    remove = if (image.token in text) ({ remove(image.token) }) else null)
                if (preview == image.token) key(id) { StoredImageViewer(model, id, image.title, null) { show(null) } }
            } else {
                Pill("$label · " + uploadPhase(upload.phase), "chat.upload.$id", { show(image.token) },
                    retry = if (upload.retryable && upload.phase is ComposerUpload.Phase.Failed) ({ model.uploads.retry(id) }) else null,
                    remove = { model.uploads.remove(id) })
                if (preview == image.token) key(id) {
                    val bitmap by produceState<ImageBitmap?>(null, upload.sha256) {
                        val file = model.uploads.stagedImage(target, id)
                        if (file != null && upload.sha256 != null) value = withContext(Dispatchers.IO) { decodeSampled(file, 2048) }
                    }
                    if (bitmap == null && upload.phase is ComposerUpload.Phase.Failed) {
                        AlertDialog(onDismissRequest = { show(null) }, title = { Text(label) },
                            text = { Text(uploadPhase(upload.phase)) },
                            confirmButton = { TextButton(onClick = { show(null) }) { Text("Close") } })
                    } else ImageLightbox(bitmap, label, { show(null) })
                }
            }
        }
    }
}

@Composable
private fun Pill(label: String, tag: String, open: () -> Unit, retry: (() -> Unit)? = null, remove: (() -> Unit)? = null) {
    Row(Modifier.padding(top = 4.dp).background(Amb.colors.muted, CircleShape), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.widthIn(max = 190.dp).heightIn(min = 44.dp).clickable(onClick = open)
            .padding(12.dp).testTag(tag), color = Amb.colors.primaryText, style = MaterialTheme.typography.labelLarge,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (retry != null) TextButton(onClick = retry) { Text("Retry") }
        if (remove != null) IconButton(onClick = remove) { Icon(Icons.Outlined.Close, "Remove $label") }
    }
}
