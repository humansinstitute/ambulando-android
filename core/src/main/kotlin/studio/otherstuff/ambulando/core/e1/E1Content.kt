package studio.otherstuff.ambulando.core.e1

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** Container codec only. Callers must independently authenticate the expected header and epoch. */
internal object E1Content {
    private val workers = Dispatchers.Default.limitedParallelism(2)
    private const val INLINE = 262144
    private const val DOCUMENT = 16777216
    private fun maximum(h: List<String>) = if (h[8] == "record") INLINE else DOCUMENT
    private val random = SecureRandom()
    private val magic = "NSTKE1B!".toByteArray()
    private fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    private fun decode(value: String) = Base64.getUrlDecoder().decode(value).also { require(encode(it) == value) }
    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
    private fun header(h: List<String>): JsonArray {
        require(h.size == 20 && h.all { it.length <= 64 } && h.take(3) == listOf("nstack-content", "1", "HKDF-SHA256/AES-256-GCM"))
        require(h[4] == "flightdeck" && h[17].isEmpty() && h[18].isEmpty())
        require(when (h[5]) {
            "message", "task" -> h[8] == "record"
            "document" -> h[8] == "doc-body"
            else -> false
        })
        for (i in listOf(3, 6, 7, 10)) require(uuid.matches(h[i]))
        for (i in listOf(12, 13, 16)) require(h[i].isEmpty() || uuid.matches(h[i]))
        for (i in listOf(9, 11)) require(h[i].toLong() in 1..9007199254740991L && h[i].toLong().toString() == h[i])
        require(if (h[13].isEmpty()) h[19] == "none" else h[19] in listOf("root", "reply"))
        require(decode(h[14]).size == 32 && decode(h[15]).size == 12)
        return JsonArray(h.map(::JsonPrimitive))
    }

    private fun crypt(mode: Int, epoch: ByteArray, h: JsonArray, input: ByteArray): ByteArray {
        require(epoch.size == 32)
        fun domain(label: String) = """["nstack-content-$label","1",$h]""".toByteArray()
        val prk = hmac(decode(h[14].jsonPrimitive.content), epoch)
        val key = try { hmac(prk, domain("key") + 1.toByte()) } finally { prk.fill(0) }
        return try {
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, decode(h[15].jsonPrimitive.content)))
                updateAAD(domain("aad"))
                doFinal(input)
            }
        } finally { key.fill(0) }
    }

    private fun pack(h: JsonArray, encrypted: ByteArray): ByteArray {
        if (h[8].jsonPrimitive.content == "record") return JsonArray(listOf(h, JsonPrimitive(encode(encrypted)))).toString().toByteArray()
        val bytes = h.toString().toByteArray()
        require(bytes.size <= 4096)
        return ByteBuffer.allocate(12 + bytes.size + encrypted.size)
            .put(magic).putInt(bytes.size).put(bytes).put(encrypted).array()
    }

    class Sealed(val header: List<String>, val bytes: ByteArray)

    /** Parses and validates the authenticated container header structure without decrypting (for egress validation). */
    fun inspectHeader(bytes: ByteArray, purpose: String): List<String> {
        val h = if (purpose == "record") {
            require(bytes.size <= 4096 + 8 + (INLINE + 18) / 3 * 4)
            val text = bytes.decodeToString(throwOnInvalidSequence = true)
            val outer = Json.parseToJsonElement(text).jsonArray
            require(outer.size == 2)
            val headerArray = outer[0].jsonArray
            val fields = headerArray.map { it.jsonPrimitive.also { p -> require(p.isString) }.content }
            val validated = header(fields)
            require(fields[8] == "record")
            val ct = decode(outer[1].jsonPrimitive.also { p -> require(p.isString) }.content)
            require(ct.size in 16..(INLINE + 16) && MessageDigest.isEqual(pack(validated, ct), bytes))
            fields
        } else {
            require(purpose == "doc-body" && bytes.size in 28..(DOCUMENT + 4096 + 28))
            require(MessageDigest.isEqual(bytes.copyOfRange(0, 8), magic))
            val len = ByteBuffer.wrap(bytes, 8, 4).int
            require(len in 1..4096 && bytes.size >= 12 + len + 16 && bytes.size <= 12 + len + 16 + DOCUMENT)
            val rawHeader = bytes.copyOfRange(12, 12 + len).decodeToString(throwOnInvalidSequence = true)
            val headerArray = Json.parseToJsonElement(rawHeader).jsonArray
            val fields = headerArray.map { it.jsonPrimitive.also { p -> require(p.isString) }.content }
            val validated = header(fields)
            require(fields[8] == "doc-body" && validated.toString() == rawHeader)
            fields
        }
        return h
    }

    suspend fun seal(epoch: ByteArray, context: List<String>, plaintext: ByteArray) = withContext(workers) {
        require(context.size == 20 && plaintext.size <= maximum(context))
        val fields = context.toMutableList()
        fields[14] = encode(ByteArray(32).also(random::nextBytes))
        fields[15] = encode(ByteArray(12).also(random::nextBytes))
        val h = header(fields)
        Sealed(fields, pack(h, crypt(Cipher.ENCRYPT_MODE, epoch, h, plaintext)))
    }

    suspend fun open(epoch: ByteArray, expected: List<String>, bytes: ByteArray) = withContext(workers) {
        val h = header(expected)
        require(bytes.size <= if (expected[8] == "record") 4096 + 8 + (INLINE + 18) / 3 * 4 else DOCUMENT + 4096 + 28)
        val ciphertext = if (expected[8] == "record") {
            val text = bytes.decodeToString(throwOnInvalidSequence = true)
            val prefix = "[$h,\""
            require(text.startsWith(prefix) && text.endsWith("\"]"))
            decode(text.substring(prefix.length, text.length - 2))
        } else {
            val offset = 12 + h.toString().toByteArray().size
            require(bytes.size in (offset + 16)..(offset + 16 + DOCUMENT))
            bytes.copyOfRange(offset, bytes.size)
        }
        require(ciphertext.size in 16..(maximum(expected) + 16) && MessageDigest.isEqual(pack(h, ciphertext), bytes))
        crypt(Cipher.DECRYPT_MODE, epoch, h, ciphertext)
    }
}

internal fun hmac(key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
    init(SecretKeySpec(key, "HmacSHA256"))
    doFinal(data)
}
