package studio.otherstuff.ambulando.core.transport

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import studio.otherstuff.ambulando.core.crypto.IdentityError
import studio.otherstuff.ambulando.core.crypto.NIP98
import studio.otherstuff.ambulando.core.nostr.EventSigner
import java.net.URI

/** Tower failures. Compared by value; they carry no stack trace (they are expected outcomes, not bugs). */
sealed class TowerError(message: String) : Exception(message, null, false, false) {
    data object UnsafeOrigin : TowerError("Use an HTTPS origin without credentials, path, query or fragment.")
    data object FipsNotSupported : TowerError(
        "FIPS requires a canonical peer_npub.fips endpoint and an approved shared Nostr Browser VPN grant with enrolled durable certificates. No other transport was used.",
    )
    data object UnsafePath : TowerError("Refused a request outside the Tower API.")
    data class Http(val status: Int, val code: String?, val stage: String?) : TowerError(
        "Tower returned HTTP $status" + (stage?.let { " during $it" } ?: "") + (code?.let { " (${TowerClient.summary(it)})" } ?: "") + ".",
    )
    data class Malformed(val what: String) : TowerError("Tower returned an unexpected $what response.")
    data class ListLimitReached(val what: String) : TowerError(
        "Tower returned a full page of $what without a continuation cursor; the list may be incomplete.",
    )
    data class Descriptor(val reason: String) : TowerError("nStack descriptor rejected: $reason.")
}

/**
 * Validated HTTPS or canonical peer-bound FIPS origin. FIPS carries its explicit port and requires the shared native
 * VPN grant at the transport layer. No request falls back across a transport boundary.
 */
class TowerOrigin(value: String) {
    /** Lower-case host. */
    val host: String

    /** Explicit non-default port, or null for 443. */
    val port: Int?

    /** `https://host[:port]` without a trailing slash. */
    val url: String
    val isFips: Boolean

    init {
        val trimmed = value.trim()
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: throw TowerError.UnsafeOrigin
        val rawHost = uri.host
        if (rawHost.isNullOrEmpty()) throw TowerError.UnsafeOrigin
        isFips = try { FipsUrlPolicy.endpoint(trimmed) != null }
        catch (e: TowerError) { throw e }
        catch (_: IllegalArgumentException) { throw TowerError.UnsafeOrigin }
        if (isFips) {
            val peer = rawHost.removeSuffix(".fips")
            if (uri.scheme != "http" || studio.otherstuff.ambulando.core.nostr.NostrKeys.publicKeyHex(peer)?.let { studio.otherstuff.ambulando.core.nostr.NostrKeys.npub(it) } != peer || (uri.port != -1 && uri.port !in 1..65535)) throw TowerError.FipsNotSupported
        }
        val path = uri.rawPath ?: ""
        if ((!isFips && uri.scheme?.lowercase() != "https") || uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
            !(path.isEmpty() || path == "/")
        ) throw TowerError.UnsafeOrigin
        host = rawHost.lowercase()
        port = if (isFips) uri.port.takeIf { it >= 0 } ?: 80 else uri.port.takeIf { it >= 0 && it != 443 }
        // Keep installed FIPS boundary identities (including explicit :80). HttpUrl
        // canonicalizes the actual request URL below, omitting the default HTTP port.
        url = (if (isFips) "http://" else "https://") + host + (port?.let { ":$it" } ?: "")
        if (url.toHttpUrlOrNull() == null) throw TowerError.UnsafeOrigin
    }

    companion object {
        /**
         * The only two non-Tower paths a signed request may name: managed-app activation against the HTTPS Autopilot origin the
         * person typed and confirmed (catalog read, then processing of one saved install intent). Exact matches, never a prefix.
         */
        val AUTOPILOT_ACTIVATION_PATHS = setOf("/api/wapps/activation-catalog", "/api/wapps/install-intents/process")
        /** Pinned generic Autopilot pipeline run invocation path (never a prefix or arbitrary shell route). */
        val AUTOPILOT_PIPELINE_RUN_PATH = Regex("^/api/pipelines/definitions/[A-Za-z0-9._-]{1,128}/runs$")
        /**
         * The same invocation in a named owner's pipeline space, for a delegated signer acting for that owner
         * (`/api/owners/:ownerNpub/pipelines/definitions/:id/runs`). Exact shape only; callers pin the owner.
         */
        val AUTOPILOT_OWNER_PIPELINE_RUN_PATH =
            Regex("^/api/owners/npub1[023456789acdefghjklmnpqrstuvwxyz]{58}/pipelines/definitions/[A-Za-z0-9._-]{1,128}/runs$")
        /**
         * The only NStack App Data v5 routes a client may sign: row read/write, table query, sync, atomic batch and bounded source snapshots for one
         * workspace and application. Installation preview/approval is a separate exact-boundary owner flow. Raw registration and manifest management stay refused.
         */
        val CORE_WORKSPACE_PATH = Regex("^/api/v5/workspaces(?:/[0-9A-Fa-f]{8}(?:-[0-9A-Fa-f]{4}){3}-[0-9A-Fa-f]{12}(?:/(?:capabilities|installations|authority|authority-change))?)?$")
        val TYPED_MANIFEST_APPROVAL_PATH = Regex(
            "^/api/v5/workspaces/[0-9A-Fa-f]{8}(?:-[0-9A-Fa-f]{4}){3}-[0-9A-Fa-f]{12}/apps/npub1[023456789acdefghjklmnpqrstuvwxyz]+/manifest(?:s|/approve)?$",
        )
        val APP_DATA_PATH = Regex(
            "^/api/v5/workspaces/[0-9A-Fa-f]{8}(?:-[0-9A-Fa-f]{4}){3}-[0-9A-Fa-f]{12}/apps/npub1[023456789acdefghjklmnpqrstuvwxyz]+/" +
                "(?:sync|batch|capabilities|installation(?:/preview)?|sources/[a-z][a-z0-9_]{0,62}/snapshot|tables/[a-z][a-z0-9_]*/(?:query|rows/[A-Za-z0-9._:-]{1,128}))$",
        )
    }

    /** Absolute URL for an exact API path plus optional query items (encoded once, here). */
    /**
     * @param typedManifestBase the exact App Data base of ONE workspace and application (`/api/v5/workspaces/{id}/apps/{npub}`);
     * with it, exactly `{base}/manifest` and `{base}/manifest/approve` plus staged inventory are admitted. Null for every general client. Only the
     * explicit owner review of a reviewed manifest (TypedInboxApproval, TypedChiefOfStaffApproval) builds a client with it; registration, any other
     * app, any other workspace and any other path stay refused.
     */
    fun url(path: String, query: List<Pair<String, String>> = emptyList(), typedManifestBase: String? = null): String {
        val allowed = path.startsWith("/api/v4/") ||
            APP_DATA_PATH.matches(path) || CORE_WORKSPACE_PATH.matches(path) || (typedManifestBase != null && (path == "$typedManifestBase/manifests" || path == "$typedManifestBase/manifest" || path == "$typedManifestBase/manifest/approve") && TYPED_MANIFEST_APPROVAL_PATH.matches(path)) ||
            path == "/.well-known/nstack.json" ||
            path in AUTOPILOT_ACTIVATION_PATHS ||
            AUTOPILOT_PIPELINE_RUN_PATH.matches(path) ||
            AUTOPILOT_OWNER_PIPELINE_RUN_PATH.matches(path)
        if (!allowed || path.contains("..") || path.contains("?") ||
            path.contains("#")
        ) throw TowerError.UnsafePath
        val builder = HttpUrl.Builder().scheme(if (isFips) "http" else "https").host(host).port(port ?: 443)
        runCatching { builder.encodedPath(path) }.getOrElse { throw TowerError.UnsafePath }
        for ((name, value) in query) builder.addQueryParameter(name, value)
        val result = runCatching { builder.build() }.getOrNull() ?: throw TowerError.UnsafePath
        if (result.host != host || result.scheme != (if (isFips) "http" else "https")) throw TowerError.UnsafePath
        return result.toString()
    }

    override fun toString(): String = url
    override fun equals(other: Any?): Boolean = other is TowerOrigin && other.url == url
    override fun hashCode(): Int = url.hashCode()
}

/** One HTTP request as the transport sends it: the exact URL and body bytes that were signed. */
class HttpRequest(
    val method: String,
    val url: String,
    /** Header names as set; look up case-insensitively with [header]. */
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray? = null,
) {
    fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    fun withHeader(name: String, value: String): HttpRequest =
        HttpRequest(method, url, headers.filterKeys { !it.equals(name, ignoreCase = true) } + (name to value), body)

    override fun toString(): String = "HttpRequest($method $url)"
}

class HttpResponse(val status: Int, val body: ByteArray, val headers: Map<String, String> = emptyMap()) {
    fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
}

/**
 * Minimal transport seam: production uses [OkHttpTransport]; tests inject a recorder. Implementations never follow
 * redirects (a 3xx is returned as the response), keep no cookies and no cache.
 */
interface HttpTransport {
    suspend fun send(request: HttpRequest): HttpResponse
}

/** Status and body of a signed request, for callers that classify failures themselves. */
class Exchange(val status: Int, val body: ByteArray)

/** Signed Tower API client. Each request gets a fresh NIP-98 event over the exact URL and body bytes sent. */
class TowerClient(val origin: TowerOrigin, val transport: HttpTransport, val signer: EventSigner?, private val typedManifestBase: String? = null) {
    /** Fence both sides of suspending signing and HTTP, including the last response of a discovery. */
    fun guardedBy(current: suspend () -> Boolean): TowerClient {
        suspend fun checkCurrent() {
            currentCoroutineContext().ensureActive()
            if (!current()) throw kotlinx.coroutines.CancellationException("Workspace changed")
        }
        val guarded = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                checkCurrent()
                return transport.send(request).also { checkCurrent() }
            }
        }
        return TowerClient(origin, guarded, signer?.let { delegate ->
            EventSigner { template ->
                checkCurrent()
                delegate.sign(template).also { checkCurrent() }
            }
        }, typedManifestBase)
    }

    companion object {
        const val APP_NPUB_HEADER = "x-flightdeck-pg-app-npub"
        const val DESCRIPTOR_PATH = "/.well-known/nstack.json"

        /** One-line, length-bounded form of a Tower error code for messages. */
        fun summary(detail: String): String {
            val spaced = detail.map { c ->
                val type = Character.getType(c)
                if (type == Character.CONTROL.toInt() || type == Character.FORMAT.toInt()) ' ' else c
            }.joinToString("")
            val line = spaced.split(' ').filter { it.isNotEmpty() }.joinToString(" ")
            return if (line.length > 80) line.take(80) + "…" else line
        }

        fun stage(path: String): String? = when {
            path == DESCRIPTOR_PATH -> "service discovery"
            path.endsWith("/flightdeck-pg/workspaces") -> "workspace discovery"
            path.endsWith("/scopes") -> "scope list"
            path.endsWith("/channels") -> "channel list"
            path.endsWith("/messages") -> "messages"
            path.endsWith("/threads") || path.contains("/threads/") -> "threads"
            path.endsWith("/members") -> "member directory"
            path.endsWith("/scope-order") -> "scope order"
            else -> null
        }

        const val LIST_PAGE_LIMIT = 200
    }

    /** Exact public descriptor or nonce-bound installation proof; never sends identity credentials. */
    suspend fun getPublic(path: String, query: List<Pair<String, String>> = emptyList()): ByteArray {
        if (!(path == DESCRIPTOR_PATH && query.isEmpty()) &&
            !(path == INSTANCE_PROOF_PATH && query.size == 1 && query.single().first == "nonce" &&
                query.single().second.matches(Regex("[0-9a-f]{64}")))) throw TowerError.UnsafePath
        val request = HttpRequest("GET", origin.url(path, query), mapOf("Accept" to "application/json"))
        return perform(request, path)
    }

    suspend fun request(
        method: String = "GET", path: String, query: List<Pair<String, String>> = emptyList(), appNpub: String? = null,
        jsonBody: ByteArray? = null,
    ): ByteArray = perform(signedRequest(method, path, query, appNpub, jsonBody), path)

    /**
     * Signed request that returns any HTTP status with its body, for callers that classify failures themselves
     * (the outbox). Every call signs a fresh NIP-98 event over exactly [jsonBody].
     */
    suspend fun exchange(
        method: String, path: String, appNpub: String?, jsonBody: ByteArray?, query: List<Pair<String, String>> = emptyList(),
        extraHeaders: Map<String, String> = emptyMap(),
    ): Exchange {
        val request = extraHeaders.entries.fold(signedRequest(method, path, query, appNpub, jsonBody)) { r, (k, v) -> r.withHeader(k, v) }
        currentCoroutineContext().ensureActive()
        val response = transport.send(request)
        currentCoroutineContext().ensureActive()
        return Exchange(response.status, response.body)
    }

    /** A signed request that the caller sends itself (the event stream). Same NIP-98 rules as [request]. */
    suspend fun signed(method: String, path: String, query: List<Pair<String, String>>, appNpub: String?, jsonBody: ByteArray?): HttpRequest =
        signedRequest(method, path, query, appNpub, jsonBody)

    private suspend fun signedRequest(
        method: String, path: String, query: List<Pair<String, String>>, appNpub: String?, jsonBody: ByteArray?,
    ): HttpRequest {
        val signer = signer ?: throw IdentityError.Locked
        currentCoroutineContext().ensureActive()
        if (typedManifestBase != null && path == "$typedManifestBase/manifests") {
            require(method == "GET" && query == listOf("status" to "staged") && jsonBody == null)
        }
        if (!method.equals("GET", true) && !method.equals("HEAD", true)) {
            // Before the first write into a workspace, read its encryption state (a GET, so this cannot recurse).
            workspaceOf(path)?.let { studio.otherstuff.ambulando.core.wsenc.WorkspaceEncryption.ensureKnown(this, it) }
        }
        studio.otherstuff.ambulando.core.wsenc.EncryptedWorkspaceGuard.check(origin.url, method, path, jsonBody)
        val url = origin.url(path, query, typedManifestBase)
        val headers = LinkedHashMap<String, String>()
        headers["Authorization"] = NIP98.authorization(url, method, jsonBody, signer)
        headers["Accept"] = "application/json"
        if (appNpub != null) headers[APP_NPUB_HEADER] = appNpub
        if (jsonBody != null) headers["Content-Type"] = "application/json"
        return HttpRequest(method.uppercase(), url, headers, jsonBody)
    }

    private fun workspaceOf(path: String): String? =
        Regex("^/api/v[45]/(?:flightdeck-pg/)?workspaces/([0-9A-Fa-f]{8}(?:-[0-9A-Fa-f]{4}){3}-[0-9A-Fa-f]{12})(?:/(.*))?$").matchEntire(path)
            ?.takeIf { it.groupValues[2].let { rest -> !Regex("^sync-encryption/invites/[^/]+/redeem$").matches(rest) } }?.groupValues?.get(1)

    private suspend fun perform(request: HttpRequest, path: String): ByteArray {
        currentCoroutineContext().ensureActive()
        val response = transport.send(request)
        currentCoroutineContext().ensureActive()
        if (response.status !in 200..299) {
            val failure = parseJsonObjectOrNull(response.body)
            throw TowerError.Http(response.status, failure?.string("code") ?: failure?.string("error"), stage(path) ?: DiagnosticsRedactor.endpoint(request.method, request.url))
        }
        return response.body
    }

    /**
     * Reads every page of a list route. Tower list routes cap `limit` at 200 and some return `next_cursor: null`
     * always, so a full page without a cursor is reported, not silently truncated.
     */
    suspend fun list(path: String, appNpub: String?, key: String): List<JsonObject> {
        val rows = ArrayList<JsonObject>()
        var cursor: String? = null
        val seen = HashSet<String>()
        var pages = 0
        do {
            if (++pages > 100) throw TowerError.ListLimitReached(key)
            val query = mutableListOf("limit" to LIST_PAGE_LIMIT.toString())
            cursor?.let { query.add("cursor" to it) }
            val data = request(path = path, query = query, appNpub = appNpub)
            val o = parseJsonObject(data, key)
            if (o.bool("partial") == true || o.bool("complete") == false) throw TowerError.Malformed("$key incomplete page")
            val page = o.objects(key) ?: throw TowerError.Malformed(key)
            rows.addAll(page)
            cursor = o.string("next_cursor")
            if (cursor != null) {
                if (page.isEmpty()) throw TowerError.Malformed("$key cursor")
                if (cursor.isEmpty() || !seen.add(cursor)) throw TowerError.Malformed("$key cursor")
            } else if (o.bool("has_more") == true || page.size >= LIST_PAGE_LIMIT) {
                throw TowerError.ListLimitReached(key)
            }
        } while (cursor != null)
        return rows
    }
}
