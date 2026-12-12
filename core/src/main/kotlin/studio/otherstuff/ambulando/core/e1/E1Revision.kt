package studio.otherstuff.ambulando.core.e1

import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.nostr.*

private val crypto = Dispatchers.Default.limitedParallelism(2)
private fun sha256(bytes: ByteArray) = Hex.encode(MessageDigest.getInstance("SHA-256").digest(bytes))

/** The expected route and revision come from the selected row, independently of the signed manifest. */
internal class E1Revision(
    val workspace: String, val family: String, val record: String, val revision: String, val author: String,
    val channel: String, val scope: String, val thread: String = "", val threadMode: String = "none",
    val previous: String = "", val baseVersion: String = ""
) {
    init {
        require(hex64.matches(author))
        if (previous.isEmpty()) require(baseVersion.isEmpty())
        else require(uuid4.matches(previous) && baseVersion.toLong() > 0 && baseVersion.toLong().toString() == baseVersion)
    }

    private fun header(epoch: String, keyId: String, generation: String, salt: String = "", nonce: String = "") =
        listOf("nstack-content", "1", "HKDF-SHA256/AES-256-GCM", workspace, "flightdeck", family,
            record, revision, if (family == "document") "doc-body" else "record", epoch, keyId, generation,
            channel, thread, salt, nonce, scope, "", "", threadMode)

    private fun manifest(h: List<String>, bytes: ByteArray, operation: String, notify: List<String>): String {
        require(uuid4.matches(operation) && notify.all(hex64::matches) && notify == notify.distinct().sorted())
        return buildJsonArray {
            add("nstack-write"); add("1"); add(JsonArray(h.map(::JsonPrimitive)))
            add(sha256(bytes)); add(author); add(previous); add(baseVersion)
            add(if (previous.isEmpty()) "create" else "update")
            add(operation); add(JsonArray(emptyList())); add(JsonArray(notify.map(::JsonPrimitive)))
        }.toString()
    }

    suspend fun seal(keys: E1JoinedKeys, body: ByteArray, signer: EventSigner, notify: List<String> = emptyList()) = withContext(crypto) {
        val policy = Json.decodeFromString<List<String>>(keys.policy.content)
        require(workspace == policy[2] && policy[5] == "encrypted_active")
        val sealed = E1Content.seal(keys.keys.getValue(policy[6].toLong()), header(policy[6], policy[7], policy[3]), body)
        val content = manifest(sealed.header, sealed.bytes, UUID.randomUUID().toString(), notify)
        val template = NostrEventTemplate(9338, listOf(listOf("protocol", "nstack-write-v1")), content)
        val event = signer.sign(template)
        require(event.pubkey == author && event.content == content && event.kind == template.kind &&
            event.tags == template.tags && event.createdAt == template.createdAt && SignatureVerifier.verify(event))
        event to sealed.bytes
    }

    suspend fun open(keys: E1JoinedKeys, event: NostrEvent, bytes: ByteArray) = withContext(crypto) {
        require(bytes.size <= if (family == "document") 16781340 else 353656)
        require(event.content.length <= 65536 && event.pubkey == author && event.kind == 9338 && event.createdAt > 0)
        require(event.tags == listOf(listOf("protocol", "nstack-write-v1")) && hex64.matches(event.id) && SignatureVerifier.verify(event))
        val m = Json.parseToJsonElement(event.content).jsonArray
        require(m.size == 11 && m[2].jsonArray.size == 20)
        val h = m[2].jsonArray.map { it.jsonPrimitive.content }
        val policy = Json.decodeFromString<List<String>>(keys.policy.content)
        require(policy[2] == workspace && policy[5] == "encrypted_active")
        require(h[11].toLong() in 1..policy[3].toLong() && h[9].toLong() in 1..policy[6].toLong())
        require(h == header(h[9], keys.keyIds.getValue(h[9].toLong()), h[11], h[14], h[15]))
        require(event.content == manifest(h, bytes, m[8].jsonPrimitive.content, m[10].jsonArray.map { it.jsonPrimitive.content }))
        E1Content.open(keys.keys.getValue(h[9].toLong()), h, bytes)
    }
}
