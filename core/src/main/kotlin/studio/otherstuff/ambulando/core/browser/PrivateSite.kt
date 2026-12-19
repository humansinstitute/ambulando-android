package studio.otherstuff.ambulando.core.browser

import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.Inflater
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class SiteManifest(val version: Int, val name: String, val alias: String, val origins: List<String>) {
    init {
        require(version == 1 && name.matches(Regex("""[\p{L}\p{N}][\p{L}\p{N} ._()-]{0,63}""")))
        require(alias.matches(Regex("""[a-z0-9](?:[a-z0-9-]{0,11}[a-z0-9])?\.ambulando""")))
        require(origins.size <= 16 && origins.distinct() == origins)
        origins.forEach {
            val uri = URI(it)
            val host = requireNotNull(uri.host)
            require(host == host.lowercase() && host.length <= 253 && '.' in host && !host.endsWith('.') && host.last().isLetter())
            require(uri.port == -1 || uri.port in 1..65535)
            require(it == "https://" + host + if (uri.port == -1) "" else ":${uri.port}")
        }
    }

    fun permits(url: String) = url.length <= 8192 && origins.any { url == it || url.startsWith("$it/") } &&
        runCatching { URI(url).fragment == null }.getOrDefault(false)
}

fun siteHash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

class PrivateSite(val manifest: SiteManifest, val html: String) {
    companion object {
        fun verify(bytes: ByteArray, size: Long?, digest: String?): PrivateSite {
            require(bytes.size in 22..8388608 && bytes.size.toLong() == size && siteHash(bytes) == digest)
            // Compatibility with the original offline release. No unpinned GUIDE archive is executable.
            val legacy = digest == "5526374af353b51d5eef4b8184600f74a402060a84a27d483119d6906ea8ad4c"
            val parts = SiteArchive(bytes, legacy).read()
            if (legacy) {
                val html = parts.getValue("index.html")
                require(siteHash(html.toByteArray()) == "2978c6b2f396ad714e43c657d25a5ff2f8b7e2f48e4a45919ff1213374e82aa4")
                val name = html.substringAfter("<title>").substringBefore(" •")
                return PrivateSite(SiteManifest(1,name,name.lowercase() + ".ambulando",emptyList()),html)
            }
            return PrivateSite(Json.decodeFromString(parts.getValue("nsite.json")), parts.getValue("index.html"))
        }
    }
}

// Validate both ZIP directories before interpreting content. Never resolve an archive path on disk.
private class SiteArchive(val data: ByteArray, val legacy: Boolean) {
    private val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    private fun short(at: Int) = buffer.getShort(at).toInt() and 65535
    private fun int(at: Int) = buffer.getInt(at)
    private fun offset(at: Int) = int(at).also { require(it in 0..data.size) }

    fun read(): Map<String, String> {
        val end = data.size - 22
        require(int(end) == 0x06054b50 && int(end+4) == 0 && int(end+8) == 0x20002 && short(end+20) == 0)
        val directory = offset(end+16)
        require(directory + offset(end+12) == end)
        var p = directory
        val ranges = sortedMapOf<Int, Int>()
        val parts = mutableMapOf<String, String>()
        repeat(2) {
            val local = offset(p+42)
            val flags = short(p+8)
            val method = short(p+10)
            val length = short(p+28)
            val size = int(p+24)
            val compressed = offset(p+20)
            require(int(p) == 0x02014b50 && int(local) == 0x04034b50 && short(p+34) == 0)
            require(flags and 0x80e == flags && method in listOf(0,8))
            require(buffer.getLong(p+8) == buffer.getLong(local+6) && short(local+26) == length)
            val name = data.decodeToString(p+46,p+46+length,true)
            require(name == data.decodeToString(local+30,local+30+length,true) && name !in parts)
            require(size in 1..when(name) {
                "index.html" -> 16777216
                (if (legacy) "GUIDE.txt" else "nsite.json") -> 16384
                else -> error("Unexpected member")
            })
            val start = local + 30 + length + short(local+28)
            val stop = start + compressed
            val descriptor = flags and 8 != 0
            val next = stop + if (descriptor) 16 else 0
            require(next <= directory && ranges.put(local,next) == null)
            if (descriptor) require(int(stop) == 0x08074b50)
            for (i in listOf(0,4,8)) {
                val field = int(p+16+i)
                require(int(local+14+i) == field || descriptor && int(local+14+i) == 0)
                if (descriptor) require(int(stop+4+i) == field)
            }
            val plain = if (method == 0) data.copyOfRange(start,stop) else {
                val decoder = Inflater(true)
                try {
                    decoder.setInput(data,start,compressed)
                    ByteArray(size+1).also {
                        require(decoder.inflate(it) == size && decoder.finished() && decoder.remaining == 0)
                    }.copyOf(size)
                } finally { decoder.end() }
            }
            require(plain.size == size && CRC32().apply { update(plain) }.value.toInt() == int(p+16))
            parts[name] = plain.decodeToString(throwOnInvalidSequence = true)
            p += 46 + length + short(p+30) + short(p+32)
        }
        var cursor = 0
        ranges.forEach { (start, next) -> require(start == cursor); cursor = next }
        require(cursor == directory && p == end)
        return parts
    }
}
