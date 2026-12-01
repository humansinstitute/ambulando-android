package studio.otherstuff.ambulando.app.ui.rich

import android.util.LruCache
import studio.otherstuff.ambulando.core.docs.DocumentRender
import studio.otherstuff.ambulando.core.docs.RenderBlock

/**
 * Parsed Markdown of chat bodies, keyed by the text itself (parsing is a pure function of it). A conversation fills it off
 * the main thread when it reads its rows, so composing a row while scrolling or typing does not parse again. Bounded by
 * characters of source text, and cleared when the person locks the app or another workspace comes in front.
 */
object MarkdownCache {
    private const val MAX_CHARS = 1_000_000

    private val cache = object : LruCache<String, List<RenderBlock>>(MAX_CHARS) {
        override fun sizeOf(key: String, value: List<RenderBlock>): Int = key.length + 1
    }

    fun blocks(text: String): List<RenderBlock> = cache.get(text) ?: DocumentRender.markdownBlocks(text).also { cache.put(text, it) }

    fun clear() = cache.evictAll()
}
