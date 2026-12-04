package studio.otherstuff.ambulando.core.transport

import kotlinx.serialization.json.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import studio.otherstuff.ambulando.core.nostr.*
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Base64
import okhttp3.HttpUrl.Companion.toHttpUrl

/** Signed public backend locator, never a workspace grant or app approval. */
@ConsistentCopyVisibility
data class InstanceConnection private constructor(val payload: JsonObject) {
    val serviceNpub get() = text(payload, "service_npub")
    val modes get() = payload.getValue("transports").jsonObject.keys.toList()
    val preferred get() = text(payload.getValue("policy").jsonObject, "preferred")
    fun origin(mode: String = preferred): TowerOrigin {
        require(mode in modes) { "Unsupported connection transport" }
        val t = payload.getValue("transports").jsonObject.getValue(mode).jsonObject
        return if (mode == "fips") TowerOrigin(FipsPeerEndpoint(text(t, "peer_npub"), text(t, "host"), t.getValue("port").jsonPrimitive.int).origin)
        else TowerOrigin(text(t, "url"))
    }

    fun verifyProof(event: NostrEvent, nonce: String, requestUrl: String, now: Long = System.currentTimeMillis() / 1000) {
        val p = signed(event, 30384, "nstack-connection-challenge-v1", now)
        require(p.keys == setOf("nonce", "service_npub", "request_url", "expires_at")) { "Invalid service proof fields" }
        val expiry = integer(p, "expires_at")
        require(nonce.matches(Regex("[0-9a-f]{64}")) && text(p, "nonce") == nonce && text(p, "request_url") == requestUrl &&
            text(p, "service_npub") == serviceNpub && NostrKeys.npub(event.pubkey) == serviceNpub &&
            event.createdAt in (now - 60)..(now + 5) && expiry > now && expiry <= now + 60 && expiry >= event.createdAt) {
            "Service proof mismatch or expired. No connection was saved."
        }
    }

    companion object {
        const val PREFIX = "nstack:instance:v1:"
        const val MAX_BYTES = 2200
        private val eventKeys = listOf("kind", "created_at", "tags", "content", "pubkey", "id", "sig")
        fun parse(envelope: String, now: Long = System.currentTimeMillis() / 1000): InstanceConnection {
            require(envelope.length <= MAX_BYTES && envelope.toByteArray().size <= MAX_BYTES && envelope.startsWith(PREFIX)) { "Unsupported or oversized instance connection QR" }
            val encoded = envelope.removePrefix(PREFIX)
            require(encoded.matches(Regex("[A-Za-z0-9_-]+"))) { "Invalid connection encoding" }
            val bytes = Base64.getUrlDecoder().decode(encoded)
            require(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) == encoded) { "Noncanonical connection encoding" }
            val raw = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
            val o = WorkspaceConnection.canonical(raw)
            ordered(o, eventKeys)
            integer(o, "kind"); integer(o, "created_at")
            val event = WireJson.decodeFromString<NostrEvent>(raw)
            val p = signed(event, 30383, "nstack-instance-connection-v1", now)
            ordered(p, listOf("type", "version", "service_npub", "transports", "policy"))
            require(text(p, "type") == "nstack-instance" && integer(p, "version") == 1L) { "Unsupported instance connection version" }
            val service = text(p, "service_npub"); npub(service)
            require(NostrKeys.npub(event.pubkey) == service) { "Instance service identity mismatch" }
            val t = p.getValue("transports").jsonObject
            require(t.isNotEmpty() && t.keys.toList() == listOf("fips", "https").filter { it in t }) { "Invalid instance transports" }
            t["fips"]?.jsonObject?.let { f ->
                ordered(f, listOf("peer_npub", "host", "port"))
                npub(text(f, "peer_npub"))
                val port = integer(f, "port"); require(port in 1..65535)
                FipsPeerEndpoint(text(f, "peer_npub"), text(f, "host"), port.toInt())
            }
            t["https"]?.jsonObject?.let { h ->
                ordered(h, listOf("url"))
                val url = text(h, "url")
                require(url.all { it.code in 33..126 } && !TowerOrigin(url).isFips && TowerOrigin(url).url == url) { "Noncanonical HTTPS origin" }
                require(url.toHttpUrl().toString().removeSuffix("/") == url && canonicalNumericHost(url.toHttpUrl().host)) { "Noncanonical HTTPS host or port" }
            }
            val policy = p.getValue("policy").jsonObject
            ordered(policy, listOf("preferred", "fallback"))
            require(text(policy, "preferred") == (if ("fips" in t) "fips" else "https") && text(policy, "fallback") == "none") { "Invalid instance transport policy" }
            return InstanceConnection(p)
        }
        internal fun proof(raw: ByteArray): NostrEvent {
            require(raw.size <= 8192) { "Service proof is too large" }
            val result = WorkspaceConnection.canonical(Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw)).toString())
            require(result.keys == setOf("proof")) { "Invalid service proof response" }
            val event = result.getValue("proof").jsonObject
            require(event.keys == eventKeys.toSet()) { "Invalid service proof event" }
            integer(event, "kind"); integer(event, "created_at")
            return WireJson.decodeFromString<NostrEvent>(event.toString())
        }
        private fun text(o: JsonObject, key: String) = WorkspaceConnection.text(o, key)
        private fun integer(o: JsonObject, key: String): Long = o.getValue(key).jsonPrimitive.let {
            require(!it.isString); it.longOrNull ?: error("Invalid connection integer")
        }
        private fun ordered(o: JsonObject, keys: List<String>) { require(o.keys.toList() == keys) { "Invalid or noncanonical instance fields" } }
        // WHATWG treats a numeric final label as IPv4. Refuse aliases that Java/OkHttp
        // would retain as DNS (127.1, 0x7f000001, octal and overflowing numeric hosts).
        private fun canonicalNumericHost(host: String): Boolean {
            val last = host.trimEnd('.').substringAfterLast('.')
            if (!last.matches(Regex("(?:[0-9]+|0[xX][0-9a-fA-F]+)"))) return true
            val parts = host.split('.')
            return parts.size == 4 && parts.all { it.toIntOrNull()?.let { n -> n in 0..255 && n.toString() == it } == true }
        }
        private fun npub(value: String) { require(NostrKeys.publicKeyHex(value)?.let { NostrKeys.npub(it) } == value) { "Invalid canonical npub" } }
        private fun signed(event: NostrEvent, kind: Int, tag: String, now: Long): JsonObject {
            require(event.kind == kind && event.createdAt in 0..(now + 300) && event.tags == listOf(listOf("d", tag)) &&
                event.id.matches(Regex("[0-9a-f]{64}")) && event.pubkey.matches(Regex("[0-9a-f]{64}")) && event.sig.matches(Regex("[0-9a-f]{128}")) && SignatureVerifier.verify(event)) { "Invalid signed instance connection" }
            return WorkspaceConnection.canonical(event.content)
        }
    }
}

/** Public proof over the exact selected guarded transport; no credentials, redirects or fallback. */
suspend fun TowerClient.verifyInstance(connection: InstanceConnection, mode: String) = withContext(Dispatchers.Default) {
    require(origin == connection.origin(mode)) { "Selected connection transport changed" }
    val nonce = Hex.encode(ByteArray(32).also { SecureRandom().nextBytes(it) })
    val query = listOf("nonce" to nonce)
    val url = origin.url(INSTANCE_PROOF_PATH, query)
    connection.verifyProof(InstanceConnection.proof(getPublic(INSTANCE_PROOF_PATH, query)), nonce, url)
}

internal const val INSTANCE_PROOF_PATH = "/api/v4/installation/identity-proof"
