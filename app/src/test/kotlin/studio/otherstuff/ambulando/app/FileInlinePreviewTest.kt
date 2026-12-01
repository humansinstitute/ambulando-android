package studio.otherstuff.ambulando.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileInlinePreviewTest {
    @Test fun kindsFollowTheContentTypeThenTheExtension() {
        assertEquals(PreviewKind.IMAGE, PreviewKind.of("image/png", "a.png"))
        assertEquals(PreviewKind.NONE, PreviewKind.of("image/svg+xml", "a.svg"))
        assertEquals(PreviewKind.PDF, PreviewKind.of("application/octet-stream", "Plan.PDF"))
        assertEquals(PreviewKind.TEXT, PreviewKind.of("text/plain; charset=utf-8", "notes"))
        assertEquals(PreviewKind.TEXT, PreviewKind.of("application/json", "a"))
        assertEquals(PreviewKind.TEXT, PreviewKind.of(null, "main.kt"))
        assertEquals(PreviewKind.NONE, PreviewKind.of("application/zip", "a.zip"))
    }

    @Test fun textPreviewKeepsLinesAndSaysWhenTheFileWasCut() {
        val (lines, more) = previewLines("one\r\ntwo\n\nfour".toByteArray(), 14)
        assertEquals(listOf("one", "two", "", "four"), lines)
        assertFalse(more)
        assertEquals(listOf("a", "b"), previewLines("a\nb\n".toByteArray(), 4).first)
        val big = ByteArray(300 * 1024) { if (it % 10 == 9) '\n'.code.toByte() else 'a'.code.toByte() }
        val (cut, truncated) = previewLines(big, big.size.toLong())
        assertTrue(truncated)
        assertTrue(cut.all { it.length <= 9 })
        assertTrue(cut.size in 1..(256 * 1024 / 10 + 1))
    }
}
