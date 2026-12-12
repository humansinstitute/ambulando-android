package studio.otherstuff.ambulando.core.e1

import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.Hex

class E1ContentTest {
    // NStack workspace-encryption-e1-vectors.json, 32f4e08a, synthetic fixtures only.
    @Test fun authenticatedWebContainers() = runBlocking {
        val vectors = Json.parseToJsonElement(javaClass.getResource("/fixtures/e1-content.json")!!.readText()).jsonObject
        val key = Hex.decode(vectors.getValue("epoch").jsonPrimitive.content)!!
        for (item in vectors.getValue("cases").jsonArray) {
            fun field(name: String) = item.jsonObject.getValue(name).jsonPrimitive.content
            val h = Json.decodeFromString<List<String>>(field("header_j"))
            val bytes = if (h[8] == "record") field("container_utf8").toByteArray() else Base64.getUrlDecoder().decode(field("container_b64url"))
            assertEquals(field("content_digest"), Hex.encode(MessageDigest.getInstance("SHA-256").digest(bytes)))
            val plain = Hex.decode(field("plaintext_hex"))!!
            assertArrayEquals(plain, E1Content.open(key, h, bytes))
            val fresh = E1Content.seal(key, h, plain)
            assertNotEquals(h[15], fresh.header[15])
            assertArrayEquals(plain, E1Content.open(key, fresh.header, fresh.bytes))
            assertTrue(runCatching { E1Content.open(ByteArray(32), h, bytes) }.isFailure)
            assertTrue(runCatching { E1Content.open(key, h.toMutableList().apply { set(3, h[6]) }, bytes) }.isFailure)
            assertTrue(runCatching { E1Content.open(key, h, plain) }.isFailure)
            bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
            assertTrue(runCatching { E1Content.open(key, h, bytes) }.isFailure)
            assertTrue(runCatching { E1Content.seal(key, h.toMutableList().apply { set(5, "file") }, plain) }.isFailure)
        }
    }
}
