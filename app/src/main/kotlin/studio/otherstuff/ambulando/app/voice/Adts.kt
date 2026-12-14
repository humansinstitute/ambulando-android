package studio.otherstuff.ambulando.app.voice

import java.io.File
import java.io.RandomAccessFile

/** Android AAC-LC, 44.1 kHz. Power loss may leave an incomplete last frame.
 * Only trim that tail on confirmed send, never while the microphone owns the file. */
internal fun recoverAdts(file: File): Long {
    val length = file.length()
    var valid = 0L
    var frames = 0L
    file.inputStream().buffered().use { input ->
        val reader = java.io.DataInputStream(input)
        val header = ByteArray(7)
        while (length - valid >= header.size) {
            reader.readFully(header)
            fun byte(i: Int) = header[i].toInt() and 255
            require(byte(0) == 255 && byte(1) and 246 == 240 && byte(2) ushr 2 == 20 &&
                byte(6) and 3 == 0) { "Unexpected AAC frame. Recording kept locally." }
            val size = ((byte(3) and 3) shl 11) or (byte(4) shl 3) or (byte(5) ushr 5)
            require(size > header.size)
            if (valid + size > length) break
            var left = size.toLong() - header.size
            while (left > 0) {
                val skipped = input.skip(left)
                check(skipped > 0)
                left -= skipped
            }
            valid += size
            frames++
        }
    }
    require(frames > 0 && file.length() == length) { "No complete audio frames recovered." }
    if (valid < length) RandomAccessFile(file, "rw").use { it.setLength(valid); it.fd.sync() }
    return frames * 1024 * 1000 / 44100
}
