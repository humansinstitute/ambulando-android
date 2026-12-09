package studio.otherstuff.ambulando.core.workspaces

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.jsonObject
import studio.otherstuff.ambulando.core.store.StoreStateKeys
import studio.otherstuff.ambulando.core.transport.HttpRequest

/**
 * The last time the server confirmed (by listing the exact workspace and application for this account) that access is
 * intact, remembered in the boundary's own store partition so a cold start can open from it instead of blocking on a
 * full revalidation. It is a local convenience only: it never grants authority (the server enforces every request), it is
 * bound to the exact account and boundary that earned it, it lapses after [LIFETIME_MILLIS] without a fresh confirmation,
 * and any revocation signal (workspace no longer listed, access-removed event, 401/403 on the background re-check) clears it.
 */
object AccessConfirmation {
    const val LIFETIME_MILLIS: Long = 7L * 24 * 60 * 60 * 1000
    /** Tolerated clock skew into the future; a stamp further ahead than this is treated as untrustworthy. */
    private const val SKEW_MILLIS: Long = 5 * 60 * 1000

    fun encode(boundaryId: String, signerNpub: String, confirmedAt: Long): String =
        JsonObject(mapOf("boundary" to JsonPrimitive(boundaryId), "npub" to JsonPrimitive(signerNpub), "at" to JsonPrimitive(confirmedAt))).toString()

    fun isFresh(raw: String?, boundaryId: String, signerNpub: String, now: Long): Boolean {
        if (raw.isNullOrBlank()) return false
        val o = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return false
        if ((o["boundary"] as? JsonPrimitive)?.contentOrNull != boundaryId) return false
        if ((o["npub"] as? JsonPrimitive)?.contentOrNull != signerNpub) return false
        val at = (o["at"] as? JsonPrimitive)?.longOrNull ?: return false
        return at <= now + SKEW_MILLIS && now - at < LIFETIME_MILLIS
    }

    fun key(workspaceId: String): String = StoreStateKeys.accessConfirmed(workspaceId)

    /** Requests that change nothing: GET/HEAD and table keyset queries (POST `…/tables/<t>/query`). */
    fun isRead(request: HttpRequest): Boolean {
        val method = request.method.uppercase()
        if (method == "GET" || method == "HEAD") return true
        if (method != "POST") return false
        val path = request.url.substringBefore('?').substringBefore('#')
        return Regex(".*/tables/[^/]+/query$").matches(path)
    }
}
