package studio.otherstuff.ambulando.core.managedai

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import studio.otherstuff.ambulando.core.crypto.IdentityError
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerError
import studio.otherstuff.ambulando.core.transport.isUUID
import studio.otherstuff.ambulando.core.transport.jsonBody
import studio.otherstuff.ambulando.core.transport.parseJsonObject
import studio.otherstuff.ambulando.core.transport.parseJsonObjectOrNull
import studio.otherstuff.ambulando.core.transport.string

/**
 * Managed AI credit on the Ambulando account website (ambulando-web `docs/contracts/account-v1.md` and
 * `ai-service-v1.md` §6). The website is a separate origin from NStack: [client] is a signed client bound to the
 * website origin, and every request carries an exact-request NIP-98 signature by the person's own key.
 *
 * Money is shown from the single managed-AI ledger; this client never computes balances. Checkout is hosted; only the
 * server's verified state counts, never a redirect. BYO providers and installed CLI adapters never use this API.
 */
class ManagedAiAPI(private val client: TowerClient) {
    companion object {
        val TOPUP_OPTIONS_USD_CENTS = listOf(2500, 5000)

        fun idPath(base: String, id: String, suffix: String = ""): String {
            if (!isUUID(id) || id != id.lowercase()) throw TowerError.UnsafePath
            return "$base/$id$suffix"
        }
    }

    private suspend fun send(method: String, path: String, body: JsonObject? = null): JsonObject {
        val payload = if (method == "GET") null else jsonBody(body ?: JsonObject(emptyMap()))
        val exchange = try { client.exchange(method, path, null, payload) }
        catch (e: CancellationException) { throw e }
        catch (e: IdentityError) { throw e }
        catch (e: TowerError) { throw e }
        catch (e: Exception) { throw ManagedAiFailure(ManagedAiFailure.Kind.NETWORK) }
        if (exchange.status !in 200..299) {
            val error = parseJsonObjectOrNull(exchange.body)
            throw ManagedAiFailure.classify(exchange.status, error?.string("code") ?: error?.string("error"), error?.string("error"))
        }
        return try { parseJsonObject(exchange.body, "managed-ai") } catch (e: Exception) { throw ManagedAiFailure(ManagedAiFailure.Kind.MALFORMED) }
    }

    /** Balances, admission state, Cloud subscriptions and recent top-ups. */
    suspend fun account(): ManagedAiAccount = ManagedAiAccount.parse(send("GET", "/api/ai/account"))

    /** Starts a hosted USD 25 or USD 50 top-up. The amount must be one of [TOPUP_OPTIONS_USD_CENTS]. */
    suspend fun startTopup(amountCents: Int): ManagedAiCheckout {
        if (amountCents !in TOPUP_OPTIONS_USD_CENTS) throw ManagedAiFailure(ManagedAiFailure.Kind.INVALID_AMOUNT)
        val o = send("POST", "/api/ai/topups", JsonObject(mapOf("amountCents" to JsonPrimitive(amountCents), "returnTo" to JsonPrimitive("app"))))
        return ManagedAiCheckout(o.req("topupId"), o.string("checkoutUrl"))
    }

    /** Verifies the top-up with the payment provider server-side; `credited` is the only state that added credit. */
    suspend fun topup(id: String): ManagedAiTopup = ManagedAiTopup.parse(send("GET", idPath("/api/ai/topups", id)))

    /** Starts the Cloud subscription setup (USD 50/month) with a return to this app. */
    suspend fun startCloud(): ManagedAiCheckout {
        val o = send("POST", "/api/cloud/setup", JsonObject(mapOf("returnTo" to JsonPrimitive("app"))))
        return ManagedAiCheckout(o.req("attemptId"), o.string("checkoutUrl"))
    }

    /** Resumable: re-derives the setup state from the provider and the operation receipts. */
    suspend fun setup(id: String): CloudSetup = CloudSetup.parse(send("GET", idPath("/api/cloud/setup", id)))
}

class ManagedAiFailure(val kind: Kind, val code: String? = null, override val message: String? = null) : Exception(message ?: kind.name) {
    enum class Kind { NETWORK, MALFORMED, UNAUTHENTICATED, NOT_FOUND, INVALID_AMOUNT, SUBSCRIPTION_EXISTS, LIVE_PAYMENTS_DISABLED, UNAVAILABLE, REJECTED }
    companion object {
        fun classify(status: Int, code: String?, message: String?): ManagedAiFailure = ManagedAiFailure(
            when {
                status == 401 -> Kind.UNAUTHENTICATED
                status == 404 -> Kind.NOT_FOUND
                code == "subscription_exists" -> Kind.SUBSCRIPTION_EXISTS
                code == "live_payments_disabled" -> Kind.LIVE_PAYMENTS_DISABLED
                code == "ai_service_unavailable" || code == "stripe_not_configured" || status >= 500 -> Kind.UNAVAILABLE
                status == 400 -> Kind.INVALID_AMOUNT
                else -> Kind.REJECTED
            },
            code, message,
        )
    }
}

internal fun JsonObject.req(key: String): String = string(key) ?: throw ManagedAiFailure(ManagedAiFailure.Kind.MALFORMED)
private fun JsonObject.reqObj(key: String): JsonObject = this[key] as? JsonObject ?: throw ManagedAiFailure(ManagedAiFailure.Kind.MALFORMED)
private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.content?.toLongOrNull()

/** A ledger amount: exact pico-USD as a decimal string plus the server's display text. Never used for arithmetic here. */
data class Amount(val picoUsd: String, val display: String) {
    val isZero: Boolean get() = picoUsd.trimStart('-').all { it == '0' }
    companion object {
        fun parse(o: JsonObject) = Amount(o.req("pico_usd"), o.req("display"))
    }
}

enum class AdmissionState { OK, INSUFFICIENT_CREDIT, DEBT, UNKNOWN }

data class ManagedAiAccount(
    val available: Boolean,
    val reason: String?,
    val availableCredit: Amount?,
    val monthlyIncluded: Amount?,
    val monthlyExpiresAt: String?,
    val purchased: Amount?,
    val held: Amount?,
    val openCalls: Int,
    val debt: Amount?,
    val admission: AdmissionState,
    val topupOptionsUsdCents: List<Int>,
    val activeSubscription: Boolean,
    val testPayments: Boolean,
) {
    companion object {
        fun parse(o: JsonObject): ManagedAiAccount {
            if ((o["available"] as? JsonPrimitive)?.content != "true") {
                return ManagedAiAccount(false, o.string("reason"), null, null, null, null, null, 0, null, AdmissionState.UNKNOWN, ManagedAiAPI.TOPUP_OPTIONS_USD_CENTS, false, false)
            }
            val p = o.reqObj("projection")
            if (p.long("version") != 1L) throw ManagedAiFailure(ManagedAiFailure.Kind.MALFORMED)
            val monthly = p.reqObj("monthly_included")
            val held = p.reqObj("held")
            val state = when ((p.reqObj("admission")).string("state")) {
                "ok" -> AdmissionState.OK; "insufficient_credit" -> AdmissionState.INSUFFICIENT_CREDIT; "debt" -> AdmissionState.DEBT; else -> AdmissionState.UNKNOWN
            }
            val options = (p["topup_options_usd_cents"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content?.toIntOrNull() }?.filter { it in ManagedAiAPI.TOPUP_OPTIONS_USD_CENTS }
            val subs = (o["subscriptions"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.string("status") } ?: emptyList()
            return ManagedAiAccount(
                true, null, Amount.parse(p.reqObj("available")), Amount.parse(monthly), monthly.string("expires_at"), Amount.parse(p.reqObj("purchased")),
                Amount.parse(held), held.long("open_calls")?.toInt() ?: 0, Amount.parse(p.reqObj("debt")), state,
                options?.takeIf { it.isNotEmpty() } ?: ManagedAiAPI.TOPUP_OPTIONS_USD_CENTS,
                subs.any { it in setOf("active", "trialing", "past_due") }, o.string("mode") == "test",
            )
        }
    }
}

data class ManagedAiCheckout(val id: String, val checkoutUrl: String?)

enum class TopupState { CREATED, CHECKOUT_OPEN, PAID_PENDING, CREDITED, EXPIRED, UNKNOWN }

data class ManagedAiTopup(val id: String, val amountCents: Int, val state: TopupState) {
    companion object {
        fun parse(o: JsonObject) = ManagedAiTopup(
            o.req("topupId"), o.long("amountCents")?.toInt() ?: throw ManagedAiFailure(ManagedAiFailure.Kind.MALFORMED),
            when (o.string("state")) { "created" -> TopupState.CREATED; "checkout_open" -> TopupState.CHECKOUT_OPEN; "paid_pending" -> TopupState.PAID_PENDING; "credited" -> TopupState.CREDITED; "expired" -> TopupState.EXPIRED; else -> TopupState.UNKNOWN },
        )
    }
}

data class CloudSetup(val id: String, val state: String, val aiState: String, val workspaceState: String, val workspaceRef: String?, val lastError: String?) {
    /** Credit is usable; the workspace may still be provisioning or blocked. */
    val creditReady: Boolean get() = aiState == "done"
    val settled: Boolean get() = state == "ready" || state == "credit_ready_workspace_blocked"
    companion object {
        fun parse(o: JsonObject): CloudSetup {
            val ai = o.reqObj("ai"); val ws = o.reqObj("workspace")
            return CloudSetup(o.req("attemptId"), o.req("state"), ai.req("state"), ws.req("state"), ws.string("ref"), o.string("lastError"))
        }
    }
}
