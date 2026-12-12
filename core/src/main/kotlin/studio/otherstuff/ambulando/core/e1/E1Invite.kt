package studio.otherstuff.ambulando.core.e1

import java.util.Base64
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.nostr.*

internal val hex64 = Regex("[a-f0-9]{64}")
internal val uuid4 = Regex("[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}")

internal fun decode32(value: String): ByteArray {
    require(value.length == 43)
    return Base64.getUrlDecoder().decode(value).also {
        require(it.size == 32 && Base64.getUrlEncoder().withoutPadding().encodeToString(it) == value)
    }
}

/** Safe local review. Does not redeem, retain the token, or expose key material. */
fun previewE1Workspace(input: String, expectedOrigin: String): String =
    E1Invite.parse(input.trim(), expectedOrigin).use { it.workspace }

private fun eventTemplate(label: String, fields: List<String>, now: Long) =
    NostrEventTemplate(9340, listOf(listOf("protocol", "$label-v1")),
        JsonArray((listOf(label, "1") + fields).map(::JsonPrimitive)).toString(), now)

/** Holds the private fragment in memory only. Never serialize this object or pass a link to transport. */
internal class E1Invite private constructor(
    private val origin: String,
    val workspace: String, val anchorId: String, private val inviter: String,
    private val manifest: String, private val commitment: String, private val secret: ByteArray?
) : AutoCloseable {
    companion object {
        fun parse(input: String, expectedOrigin: String): E1Invite {
            try {
                val token = input.substringAfter("#e1-invite=")
                require(token.length in 1..2048 && token.matches(Regex("[A-Za-z0-9_-]+")))
                val bytes = Base64.getUrlDecoder().decode(token)
                val a = try {
                    require(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) == token)
                    Json.decodeFromString<List<String>>(bytes.decodeToString(throwOnInvalidSequence = true))
                } finally { bytes.fill(0) }
                require(a.size == 9 && a[0] == "wm-e1-invite" && a[1] == "2")
                require(expectedOrigin.matches(Regex("https://[a-z0-9.-]+(:[0-9]+)?")))
                require(a[2].isEmpty() || a[2] == expectedOrigin)
                require(uuid4.matches(a[3]) && a.slice(4..6).all(hex64::matches))
                decode32(a[7])
                return E1Invite(expectedOrigin, a[3], a[5], a[4], a[6], a[7], a[8].takeIf(String::isNotEmpty)?.let(::decode32))
            } catch (_: Exception) {
                // Decoder exceptions can contain the original input.
                throw IllegalArgumentException("Invalid E1 invitation")
            }
        }
    }

    private var closed = false
    internal suspend fun unwrap(ciphertext: String, actor: String, identity: studio.otherstuff.ambulando.core.crypto.IdentityService?): String {
        check(!closed)
        return if (secret == null) requireNotNull(identity).nip44(actor, inviter, ciphertext, true)
        else derived("wrap") { studio.otherstuff.ambulando.core.crypto.Nip44Self.decrypt(it, ciphertext, Hex.decode(inviter)!!) }
    }
    /** Returns untrusted server bytes. No membership or key state changes locally. */
    suspend fun redeem(client: studio.otherstuff.ambulando.core.transport.TowerClient, actor: String, appNpub: String, now: Long): ByteArray {
        require(origin == client.origin.url && NostrKeys.isValidNpub(appNpub))
        val body = request(actor, requireNotNull(client.signer), now)
        return client.request("POST", "/api/v4/flightdeck-pg/workspaces/$workspace/encryption/invite-anchors/$anchorId/redeem",
            appNpub = appNpub, jsonBody = body.toString().toByteArray())
    }

    override fun close() {
        closed = true
        secret?.fill(0)
    }

    private fun <T> derived(purpose: String, use: (ByteArray) -> T): T {
        check(!closed)
        for (i in 0..255) {
            val key = hmac(requireNotNull(secret), "nstack-prewrapped-invite-v1:$purpose:$i".toByteArray())
            try {
                if (NostrKeys.isValidSecret(key)) return use(key)
            } finally { key.fill(0) }
        }
        error("Invalid invitation derivation")
    }

    suspend fun request(actor: String, signer: EventSigner, now: Long): JsonObject {
        require(!closed && hex64.matches(actor) && now > 0)
        val proof = secret?.let {
            derived("redeem") { key ->
                NostrKeys.sign(eventTemplate("nstack-invite-redemption", listOf(anchorId, actor), now), key)
            }
        }
        val template = eventTemplate("nstack-invite-acceptance", listOf(workspace, anchorId, proof?.id.orEmpty()), now)
        val event = signer.sign(template)
        require(event.pubkey == actor && event.createdAt == now && event.kind == template.kind &&
            event.tags == template.tags && event.content == template.content && SignatureVerifier.verify(event))
        return buildJsonObject {
            put("acceptance_event", event.toJsonObject())
            proof?.let { put("code_proof", it.toJsonObject()) }
        }
    }

    /** Checks the invitation pins only. Policy lineage and grant validation must precede installation. */
    fun verifyAnchor(event: NostrEvent, actor: String, policyId: String, now: Long) {
        require(!closed && hex64.matches(actor) && hex64.matches(policyId))
        require(event.id == anchorId && event.pubkey == inviter && SignatureVerifier.verify(event))
        val a = Json.decodeFromString<List<String>>(event.content)
        require(a.size == 15 && event.createdAt > 0)
        val expected = eventTemplate("nstack-invite-anchor", a.drop(2), event.createdAt)
        require(event.kind == expected.kind && event.tags == expected.tags && event.content == expected.content)
        require(a[2] == workspace && uuid4.matches(a[3]) && a[4] == inviter && a[7] == "prewrapped")
        require(a[8] == policyId && a[9] == manifest && a[10] == commitment && hex64.matches(a[14]))
        require(a[11].toLong().toString() == a[11] && a[11].toLong() > now && now > 0)
        val challenge = decode32(a[12])
        if (secret == null) {
            require(a[5] == actor && a[6] == "known_recipient" && a[13] == actor)
        } else {
            require(a[5].isEmpty() && a[6] == "open_onboarding")
            require(derived("wrap") { NostrKeys.publicKeyHex(it) } == a[13])
            require(derived("redeem") { NostrKeys.xOnlyPublicKey(it) }.contentEquals(challenge))
        }
    }
}
