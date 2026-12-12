package studio.otherstuff.ambulando.app

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import studio.otherstuff.ambulando.app.ui.nav.LocalAppServices
import studio.otherstuff.ambulando.app.ui.rich.RichActions
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.sync.*

@Composable internal fun storedRichActions(model: AppModel, allowRead: Boolean = true, wiki: studio.otherstuff.ambulando.core.docs.WikiLinkController? = null): RichActions {
    val services by rememberUpdatedState(LocalAppServices.current)
    val scope = rememberCoroutineScope()
    // One instance per screen and access state: a new one on every recomposition would make each rich text on screen
    // rebuild its styled string and measure again (for example on every keystroke in the composer).
    return remember(model, allowRead, wiki, scope) {
        RichActions({ kind, id -> services.openMention(kind, id) }, { url -> if (allowRead || !url.startsWith("storage://")) services.openUrl(url) }, { id, alt -> StoredImage(model, id, alt, allowRead) },
            openWiki = wiki?.let { w -> { target -> scope.launch { w.activate(target) }; Unit } })
    }
}

@Composable internal fun StoredImage(model: AppModel, id: String, alt: String, allowRead: Boolean) {
    val services = LocalAppServices.current
    val bitmap = rememberStoredBitmap(model, id, allowRead, 2048)
    bitmap?.let {
        Image(it, alt.ifBlank { "Image" }, Modifier.fillMaxWidth().heightIn(max = 400.dp)
            .clickable(onClickLabel = "View image") { services.viewImage(id, alt) }.testTag("image.stored.$id"))
    } ?: Text(if (alt.isBlank()) "Image not cached" else "$alt · image not cached")
}

/** A stored image decoded off the main thread, at most [maxSide] pixels on its long side; null until it is cached. */
@Composable internal fun rememberStoredBitmap(model: AppModel, id: String, allowRead: Boolean, maxSide: Int): ImageBitmap? {
    val w = model.workspace ?: return null
    val cache = remember(model.activeBoundaryId) { model.fileCache() }
    val local by remember(cache, w.id, id) { model.store.liveQuery({ it.workspaceId == w.id && it.table == StoreTable.FILES }) { cache.attachment(w.id, id) } }.collectAsState(null)
    val readable = allowRead && !w.accessRemoved
    val key = remember(cache, w.id, id, maxSide) { StoredBitmapCache.Key(cache, w.id, id, maxSide) }
    // A row scrolled back into view draws its image at once instead of a placeholder and a second decode.
    var bitmap by remember(key) { mutableStateOf(if (readable) StoredBitmapCache.get(key) else null) }
    val readableNow by rememberUpdatedState(readable)
    LaunchedEffect(cache, w.id, id, allowRead, w.accessRemoved) { if (readable) model.sync.downloadAttachment(model.connection!!, w, id, cache) }
    // Restarts (cancelling an in-flight decode) whenever access, the file or the image changes; nothing is read when denied.
    LaunchedEffect(key, local, readable) {
        if (!readable) { bitmap = null; return@LaunchedEffect }
        val file = local ?: return@LaunchedEffect // still looking for the file: a cached image stays
        bitmap = StoredBitmapCache.load(key, { readableNow }) { withContext(Dispatchers.IO) { decodeSampled(file, maxSide) } }
    }
    return bitmap.takeIf { readable }
}

internal fun decodeSampled(file: java.io.File, maxSide: Int): ImageBitmap? {
    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
    android.graphics.BitmapFactory.decodeFile(file.path, bounds)
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxSide) sample *= 2
    return android.graphics.BitmapFactory.decodeFile(file.path, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
}

/**
 * Decoded stored images of the workspace in front, bounded by bitmap bytes. A key holds its file cache instance by
 * identity (weakly), so another cache, even one at the same address after collection, never matches. Lock and a
 * workspace switch clear it and start a new epoch: a decode in flight across the clear is returned to nobody and not kept.
 */
internal object StoredBitmapCache {
    class Key(owner: Any, val workspaceId: String, val objectId: String, val maxSide: Int) {
        private val owner = java.lang.ref.WeakReference(owner)
        private val ownerHash = System.identityHashCode(owner)
        override fun equals(other: Any?): Boolean = other is Key && other.workspaceId == workspaceId && other.objectId == objectId &&
            other.maxSide == maxSide && owner.get().let { it != null && it === other.owner.get() }
        override fun hashCode(): Int = ((ownerHash * 31 + workspaceId.hashCode()) * 31 + objectId.hashCode()) * 31 + maxSide
    }

    private val maxBytes = (Runtime.getRuntime().maxMemory() / 8).coerceAtMost(64L * 1024 * 1024).toInt()
    private val cache = object : android.util.LruCache<Key, ImageBitmap>(maxBytes) {
        override fun sizeOf(key: Key, value: ImageBitmap): Int = value.width * value.height * 4
    }
    @Volatile private var epoch = 0L

    fun get(key: Key): ImageBitmap? = cache.get(key)

    /**
     * The cached image or a fresh decode, if the image may still be read before and after decoding and no clear happened
     * meanwhile; otherwise null, and nothing is kept.
     */
    suspend fun load(key: Key, readable: () -> Boolean, decode: suspend () -> ImageBitmap?): ImageBitmap? {
        if (!readable()) return null
        get(key)?.let { return it }
        val started = epoch
        val decoded = decode() ?: return null
        synchronized(this) {
            if (!readable() || epoch != started) return null
            cache.put(key, decoded)
        }
        return decoded
    }

    fun clear() = synchronized(this) { epoch += 1; cache.evictAll() }
}

/** The full-screen overlay for one stored image, decoded at a higher resolution than the inline preview. */
@Composable internal fun StoredImageViewer(model: AppModel, id: String, title: String, onShare: (() -> Unit)?, onDismiss: () -> Unit) {
    val w = model.workspace
    val bitmap = rememberStoredBitmap(model, id, w?.accessRemoved == false, 4096)
    studio.otherstuff.ambulando.app.ui.rich.ImageLightbox(bitmap, title, onDismiss, onShare)
}

/** Decode and project potentially large rich documents away from the input/render thread. */
@Composable internal fun RichDocument(model: AppModel, body: studio.otherstuff.ambulando.core.transport.DocBodyRecord, allowRead: Boolean, wiki: studio.otherstuff.ambulando.core.docs.WikiLinkController? = null) {
    var blocks by remember(body) { mutableStateOf(emptyList<studio.otherstuff.ambulando.core.docs.RenderBlock>()) }
    LaunchedEffect(body) { blocks = withContext(Dispatchers.Default) {
        studio.otherstuff.ambulando.core.docs.DocumentRender.blocks(studio.otherstuff.ambulando.core.docs.DocumentBody(body.bytes, body.contentType))
    } }
    val state = wiki?.state?.collectAsState()?.value
    LaunchedEffect(wiki, body) { wiki?.refresh() }
    // Bound links show their page's current title (after a rename) while the stored text stays as written.
    val shown = if (state != null) remember(blocks, state.context.docs) { studio.otherstuff.ambulando.core.docs.WikiLinks.retitled(blocks, state.context.docs) } else blocks
    studio.otherstuff.ambulando.app.ui.rich.RichBlocks(shown, actions = storedRichActions(model, allowRead, wiki))
    if (wiki != null && state != null) {
        LaunchedEffect(state.pendingOpen) { if (state.pendingOpen != null) wiki.openPendingCreated() }
        WikiSheets(wiki, state, rememberCoroutineScope())
    }
}
