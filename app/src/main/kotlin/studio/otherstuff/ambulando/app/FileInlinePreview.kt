package studio.otherstuff.ambulando.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color as AndroidColor
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.withContext
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.AmbType

/** What the file screen can draw itself from the downloaded copy. Everything else is saved, opened in another app or shared. */
enum class PreviewKind {
    IMAGE, PDF, TEXT, NONE;

    companion object {
        fun of(contentType: String?, name: String): PreviewKind {
            val type = contentType?.lowercase()?.substringBefore(';')?.trim().orEmpty()
            val ext = name.substringAfterLast('.', "").lowercase()
            return when {
                type.startsWith("image/") && type != "image/svg+xml" -> IMAGE
                type.contains("pdf") || ext == "pdf" -> PDF
                type.startsWith("text/") || type == "application/json" || type.contains("markdown") || type.contains("csv") ||
                    ext in setOf("txt", "md", "csv", "json", "log", "xml", "yml", "yaml", "kt", "swift", "js", "ts", "py", "sh") -> TEXT
                else -> NONE
            }
        }
    }
}

/** Files up to this size preview as soon as the screen opens; larger ones wait for "Show preview". */
const val PREVIEW_AUTO_LIMIT_BYTES: Long = 25L * 1024 * 1024

private const val TEXT_PREVIEW_BYTES = 256 * 1024
private const val PDF_PREVIEW_PAGES = 8

/** The lines of a text preview: at most the first 256 KB, cut at a line end, and whether more was left out. */
internal fun previewLines(bytes: ByteArray, total: Long): Pair<List<String>, Boolean> {
    val cut = if (bytes.size > TEXT_PREVIEW_BYTES) bytes.copyOf(TEXT_PREVIEW_BYTES) else bytes
    var text = cut.toString(Charsets.UTF_8)
    val truncated = total > cut.size
    if (truncated) text = text.substringBeforeLast('\n', text)
    val lines = text.split("\n").map { it.trimEnd('\r') }
    return (if (lines.size > 1 && lines.last().isEmpty()) lines.dropLast(1) else lines) to truncated
}

/** Draws the downloaded copy: an image at its pixel size, a PDF's first pages, or text with line numbers in mono. */
@Composable
internal fun FileInlinePreview(file: File, kind: PreviewKind, name: String, modifier: Modifier = Modifier, onShown: () -> Unit = {}) {
    val amb = Amb.colors
    val view = LocalView.current
    var ready by remember(file) { mutableStateOf(false) }
    var visible by remember(file) { mutableStateOf(false) }
    LaunchedEffect(file, ready, visible) { if (ready && visible) onShown() }
    val decoded = { ready = true }
    Column(modifier.onGloballyPositioned { coordinates ->
        val bounds = coordinates.boundsInWindow()
        visible = view.isShown && bounds.width > 0 && bounds.height > 0 && bounds.right > 0 && bounds.bottom > 0 &&
            bounds.left < view.width && bounds.top < view.height
    }.fillMaxWidth().background(amb.card, RoundedCornerShape(Amb.radiusPanel)).padding(12.dp).testTag("file.preview"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (kind) {
            PreviewKind.IMAGE -> ImagePreview(file, name, decoded)
            PreviewKind.PDF -> PdfPreview(file, name, decoded)
            PreviewKind.TEXT -> TextPreview(file, decoded)
            PreviewKind.NONE -> Text("No preview for this kind of file.", fontSize = AmbType.footnote, color = amb.mutedForeground)
        }
    }
}

@Composable
private fun ImagePreview(file: File, name: String, onShown: () -> Unit) {
    val amb = Amb.colors
    var bitmap by remember(file) { mutableStateOf<Bitmap?>(null) }
    var size by remember(file) { mutableStateOf<Pair<Int, Int>?>(null) }
    var failed by remember(file) { mutableStateOf(false) }
    LaunchedEffect(file) {
        withContext(Dispatchers.IO) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2048) sample *= 2
            val decoded = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
            if (decoded == null) failed = true else { bitmap = decoded; size = bounds.outWidth to bounds.outHeight }
        }
    }
    LaunchedEffect(file, bitmap != null) { if (bitmap != null) onShown() }
    bitmap?.let {
        Image(it.asImageBitmap(), contentDescription = "Preview of $name", contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp).background(amb.canvas, RoundedCornerShape(Amb.radiusControl)))
    }
    size?.let { (w, h) -> Text("$w × $h px", fontSize = AmbType.caption, color = amb.mutedForeground) }
    if (failed) Text("This image could not be drawn. Open it in another app.", fontSize = AmbType.footnote, color = amb.destructive)
}

@Composable
private fun PdfPreview(file: File, name: String, onShown: () -> Unit) {
    val amb = Amb.colors
    var pages by remember(file) { mutableStateOf<List<Bitmap>>(emptyList()) }
    var total by remember(file) { mutableStateOf(0) }
    var failed by remember(file) { mutableStateOf(false) }
    LaunchedEffect(file) {
        withContext(Dispatchers.IO) {
            runCatching {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                    PdfRenderer(fd).use { renderer ->
                        total = renderer.pageCount
                        val out = ArrayList<Bitmap>()
                        for (i in 0 until minOf(renderer.pageCount, PDF_PREVIEW_PAGES)) {
                            coroutineContext.ensureActive()
                            renderer.openPage(i).use { page ->
                                val width = 1080
                                val height = (width.toFloat() * page.height / page.width).toInt().coerceAtLeast(1)
                                val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(AndroidColor.WHITE) }
                                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                out += bmp
                            }
                            pages = out.toList()
                        }
                    }
                }
            }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; failed = true }
        }
    }
    LaunchedEffect(file, pages.isNotEmpty()) { if (pages.isNotEmpty()) onShown() }
    pages.forEachIndexed { index, bmp ->
        Image(bmp.asImageBitmap(), contentDescription = "$name, page ${index + 1} of $total", contentScale = ContentScale.FillWidth, modifier = Modifier.fillMaxWidth())
    }
    if (total > PDF_PREVIEW_PAGES) Text("Showing the first $PDF_PREVIEW_PAGES of $total pages. Open the PDF in another app for the rest.", fontSize = AmbType.caption, color = amb.mutedForeground)
    if (failed) Text("This PDF could not be drawn. Open it in another app.", fontSize = AmbType.footnote, color = amb.destructive)
}

@Composable
private fun TextPreview(file: File, onShown: () -> Unit) {
    val amb = Amb.colors
    var lines by remember(file) { mutableStateOf<List<String>?>(null) }
    var truncated by remember(file) { mutableStateOf(false) }
    LaunchedEffect(file) {
        withContext(Dispatchers.IO) {
            val head = file.inputStream().use { input ->
                val buffer = ByteArray(TEXT_PREVIEW_BYTES + 1)
                var filled = 0
                while (filled < buffer.size) { val n = input.read(buffer, filled, buffer.size - filled); if (n < 0) break; filled += n }
                buffer.copyOf(filled)
            }
            val (result, more) = previewLines(head, file.length())
            lines = result; truncated = more
        }
    }
    LaunchedEffect(file, lines != null) { if (lines != null) onShown() }
    val shown = lines
    if (shown != null) {
        val digits = shown.size.toString().length
        Column(Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()).semantics { contentDescription = "File text" }) {
            shown.forEachIndexed { i, line ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text((i + 1).toString().padStart(digits), fontFamily = FontFamily.Monospace, fontSize = AmbType.caption, color = amb.mutedForeground, modifier = Modifier.widthIn(min = 8.dp))
                    Text(line.ifEmpty { " " }, fontFamily = FontFamily.Monospace, fontSize = AmbType.caption, color = amb.foreground, modifier = Modifier.weight(1f))
                }
            }
        }
        if (truncated) Text("Showing the start of the file. Save or open it in another app for the rest.", fontSize = AmbType.caption, color = amb.mutedForeground)
    }
}
