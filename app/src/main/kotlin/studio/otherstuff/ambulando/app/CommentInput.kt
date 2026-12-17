package studio.otherstuff.ambulando.app

import android.content.ClipboardManager
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import studio.otherstuff.ambulando.app.ui.chat.*
import java.io.File
import java.util.UUID

private fun thumbnail(bytes: ByteArray): android.graphics.Bitmap? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    if (options.outWidth <= 0 || options.outHeight <= 0) return null
    options.inJustDecodeBounds = false
    while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize.coerceAtLeast(1) > 320) {
        options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
    }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
}

@Composable
private fun Preview(id: String, load: suspend (String) -> ByteArray) {
    val bitmap by produceState<android.graphics.Bitmap?>(null, id) {
        value = withContext(Dispatchers.IO) {
            try { thumbnail(load(id)) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        }
    }
    bitmap?.let {
        Image(it.asImageBitmap(), "Screenshot", Modifier.size(76.dp), contentScale = ContentScale.Fit)
    } ?: Text("Image", style = MaterialTheme.typography.labelSmall)
}

private val screenshot = Regex("""!\[screenshot[^\]]*\]\(storage://([a-fA-F0-9-]{36})\)""", RegexOption.IGNORE_CASE)

@Composable
internal fun CommentBody(body: String, load: suspend (String) -> ByteArray) {
    val text = body.replace(screenshot, "").trim()
    if (text.isNotEmpty()) Text(text, style = MaterialTheme.typography.bodyMedium)
    screenshot.findAll(body).take(8).forEach { Preview(it.groupValues[1], load) }
}

@Composable
internal fun CommentInput(
    tag: String, text: String, enabled: Boolean, images: List<String>, folder: File,
    staging: (Boolean) -> Unit,
    change: (String, List<String>) -> Unit,
) {
    val context = LocalContext.current
    val clipboard = context.getSystemService(ClipboardManager::class.java)
    val scope = rememberCoroutineScope()
    val latest by rememberUpdatedState(change)
    val currentText by rememberUpdatedState(text)
    val currentImages by rememberUpdatedState(images)
    var failed by remember { mutableStateOf(false) }
    var pending by remember { mutableIntStateOf(0) }
    fun paste(uri: Uri, release: () -> Unit): Boolean {
        if (!enabled || uri.scheme != "content") return false
        pending++
        staging(true)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val id = withContext(Dispatchers.IO) {
                    val resolver = context.contentResolver
                    val mime = resolver.getType(uri)
                    val ext = when (mime) {
                        "image/png" -> "png"
                        "image/jpeg" -> "jpeg"
                        "image/webp" -> "webp"
                        else -> error("Unsupported image")
                    }
                    val bytes = requireNotNull(resolver.openInputStream(uri)).use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            require(out.size() + n <= 16 * 1024 * 1024)
                            out.write(buffer, 0, n)
                        }
                        out.toByteArray()
                    }
                    requireNotNull(thumbnail(bytes)).recycle()
                    folder.mkdirs()
                    File(folder, "${UUID.randomUUID()}.$ext").apply { writeBytes(bytes) }.name
                }
                latest(currentText, currentImages + id)
                failed = false
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
            finally { pending--; staging(pending > 0); release() }
        }
        return true
    }
    val fromClipboard: () -> Unit = {
        val clip = clipboard.primaryClip
        val image = clip?.let { data -> (0 until data.itemCount).firstNotNullOfOrNull { data.getItemAt(it).uri } }
        failed = image == null || !paste(image) {}
    }
    var extra by remember { mutableFloatStateOf(0f) }
    val line = with(LocalDensity.current) { MaterialTheme.typography.bodyLarge.lineHeight.toPx() }
    val added = (extra / line).toInt()
    Box(Modifier.fillMaxWidth().height(24.dp).testTag("$tag.resize")
        .draggable(rememberDraggableState { extra = (extra - it).coerceIn(0f, line * 12) },
            Orientation.Vertical, enabled = enabled), contentAlignment = Alignment.Center) {
        Box(Modifier.size(42.dp, 4.dp).background(MaterialTheme.colorScheme.outline, CircleShape))
    }
    if (failed) Text("Couldn’t paste image. Use PNG, JPEG or WebP up to 16 MB.")
    Row(Modifier.horizontalScroll(rememberScrollState())) {
        images.forEach { id ->
            key(id) {
                Box(Modifier.size(88.dp)) {
                    Preview(id) { File(folder, it).readBytes() }
                    IconButton(enabled = enabled, onClick = { change(text, images - id) },
                        modifier = Modifier.align(Alignment.TopEnd).background(MaterialTheme.colorScheme.surface, CircleShape)) {
                        Icon(Icons.Outlined.Close, "Remove screenshot")
                    }
                }
            }
        }
    }
    ComposerRichInput(enabled, ::paste, fromClipboard) {
        OutlinedTextField(value = text, onValueChange = { change(it, images) }, enabled = enabled,
            minLines = if (added == 0) 1 else 7 + added, maxLines = 7 + added,
            trailingIcon = {
                IconButton(enabled = enabled && pending == 0, onClick = fromClipboard) {
                    Icon(Icons.Outlined.ContentPaste, "Paste screenshot")
                }
            },
            placeholder = { Text(if (tag.endsWith("rootInput")) "Add feedback" else "Reply…") },
            modifier = Modifier.fillMaxWidth().testTag(tag).composerImagePasteMenu(clipboard, enabled, fromClipboard))
    }
}

// Each local screenshot is immutable and belongs to one draft. Reuse completed uploads
// if the comment request fails or its acknowledgement is lost.
internal suspend fun commentPostBody(
    text: String, images: List<String>, folder: File, upload: suspend (File) -> String,
): String = withContext(Dispatchers.IO) {
    val links = images.map { name ->
        val image = File(folder, name)
        val receipt = File(folder, "$name.object")
        val id = receipt.takeIf { it.isFile }?.readText()?.takeIf { studio.otherstuff.ambulando.core.transport.isUUID(it) }
            ?: upload(image).also {
                require(studio.otherstuff.ambulando.core.transport.isUUID(it))
                receipt.writeText(it)
            }
        "![screenshot.${image.extension}](storage://$id)"
    }
    (listOf(text).filter { it.isNotBlank() } + links).joinToString("\n\n")
}

internal fun removeCommentImage(folder: File, name: String) {
    File(folder, name).delete()
    File(folder, "$name.object").delete()
}
