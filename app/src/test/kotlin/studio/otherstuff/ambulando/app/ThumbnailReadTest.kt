package studio.otherstuff.ambulando.app

import java.io.ByteArrayInputStream
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class ThumbnailReadTest {
    private val limit = 5 * 1024 * 1024

    private open class Source(bytes: ByteArray) : ByteArrayInputStream(bytes) {
        var closed = false
        override fun close() { closed = true }
        override fun read(buffer: ByteArray, offset: Int, length: Int) =
            super.read(buffer, offset, minOf(length, 997))
    }

    @Test fun preservesShortReadsThroughExactLimit() {
        for (size in listOf(1, limit - 1, limit)) {
            val bytes = ByteArray(size) { it.toByte() }
            val source = Source(bytes)
            assertArrayEquals(bytes, readThumbnail(source))
            assertTrue(source.closed)
        }
    }

    @Test fun rejectsEmptyAndStopsAtFirstOverflowByte() {
        for (size in listOf(0, limit + 1, limit + 100)) {
            val source = Source(ByteArray(size))
            assertThrows(IllegalArgumentException::class.java) { readThumbnail(source) }
            assertEquals(maxOf(0, size - limit - 1), source.available())
            assertTrue(source.closed)
        }
    }

    @Test fun closesOnReadFailure() {
        val source = object : Source(ByteArray(1)) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = throw IOException()
        }
        assertThrows(IOException::class.java) { readThumbnail(source) }
        assertTrue(source.closed)
    }
}
