package studio.otherstuff.ambulando.core.managedai

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import studio.otherstuff.ambulando.core.crypto.NIP98
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.obj
import studio.otherstuff.ambulando.core.transport.parseJsonObjectOrNull
import studio.otherstuff.ambulando.core.transport.string
import java.util.UUID

/** Personal ledger projection from the managed Tinfoil relay, independent of the workspace hosting balance. */
data class ManagedAiCredit(val available: String, val admission: Admission) {
    enum class Admission { READY, INSUFFICIENT_CREDIT, DEBT }
}

/** Only the canonical self account can be read. No workspace account selector or write route. */
class ManagedAiCreditReader(private val transport: HttpTransport) {
    suspend fun read(npub: String, signer: EventSigner): ManagedAiCredit {
        val body = get(ACCOUNT_URL, npub, signer)
        val projection = parseJsonObjectOrNull(body)
        val owner = projection?.obj("owner")
        val amount = projection?.obj("available")?.string("display")
        val admission = when (projection?.obj("admission")?.string("state")) {
            "ok" -> ManagedAiCredit.Admission.READY
            "insufficient_credit" -> ManagedAiCredit.Admission.INSUFFICIENT_CREDIT
            "debt" -> ManagedAiCredit.Admission.DEBT
            else -> null
        }
        if ((projection?.get("version") as? JsonPrimitive)?.intOrNull != 1 || projection.string("currency") != "USD" ||
            owner?.string("kind") != "person" || owner.string("npub") != npub ||
            amount == null || !USD_DISPLAY.matches(amount) || admission == null
        ) throw ManagedAiCreditError("The managed AI service returned an unexpected balance.")
        return ManagedAiCredit(amount, admission)
    }

    suspend fun usage(npub: String, signer: EventSigner, before: String? = null): AiUsage {
        val url = "$ACCOUNT_URL/usage?limit=25" + (before?.let {
            require(validLedgerId(it))
            "&before=$it"
        } ?: "")
        return decodeUsage(get(url, npub, signer), npub, before)
    }

    private suspend fun get(url: String, npub: String, signer: EventSigner): ByteArray {
        val authorization = NIP98.authorization(url, "GET", null) { template ->
            val event = signer.sign(template.copy(tags = template.tags + listOf(listOf("nonce", UUID.randomUUID().toString().replace("-", "")))))
            check(NostrKeys.npub(event.pubkey) == npub) { "The signed-in identity changed." }
            event
        }
        currentCoroutineContext().ensureActive()
        val response = transport.send(HttpRequest("GET", url, mapOf("Authorization" to authorization, "Accept" to "application/json")))
        if (response.status != 200) throw ManagedAiCreditError("Managed AI credit is unavailable (HTTP ${response.status}).")
        return response.body
    }

    companion object {
        internal const val ACCOUNT_URL = "https://ambulando-ai.a.otherstuff.ai/v1/account"
        private val USD_DISPLAY = Regex("-?USD [0-9]{1,12}\\.[0-9]{2}")
    }
}

class ManagedAiCreditError(message: String) : Exception(message)
