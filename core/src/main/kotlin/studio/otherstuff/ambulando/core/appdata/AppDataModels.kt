package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import studio.otherstuff.ambulando.core.transport.isUUID
import studio.otherstuff.ambulando.core.transport.string
import java.math.BigInteger
import java.security.MessageDigest

/**
 * The families Android reads and writes through NStack App Data v5 when (and only when) a workspace advertises them.
 * Every other family stays on typed record sync. The table names and shapes come from the schema worker's declarations
 * (`ambulando/sol` `src/app-data`, manifest version [MANIFEST_VERSION]); Android never invents a table shape.
 */
enum class AppDataFamily(val wire: String, val table: String) {
    PERSONAL_PIN("personal_pin", "personal_pins"),
    RESOURCE_VIEW_STATE("resource_view_state", "resource_view_states"),
    SCOPE_ORDER("scope_order", "scope_orders");

    companion object {
        /** The generated release manifest these codecs were written against. */
        const val MANIFEST_VERSION = 1
        const val MANIFEST_CHECKSUM = "5571898cfd7702a28d141b05bc02e5a0fdf07e7d5797ea2767b42f7b94e23e65"

        fun forTable(table: String?): AppDataFamily? = entries.firstOrNull { it.table == table }
    }
}

/** Which transport serves a family in one workspace. Typed is the default and the only route Home ever uses. */
enum class AppDataRoute {
    TYPED, GENERIC,
    /**
     * Was (or may be) generic and can no longer be confirmed: refused, removed, drifted or unverified. Neither route is used:
     * reads and writes of the family wait (retryable), and typed is never a fallback for a family that has been generic.
     */
    HELD,
}

/** A malformed or contract-violating generic row. Never retried: the same bytes would fail again. */
class AppDataFormatError(val code: String, detail: String = "") : Exception(if (detail.isEmpty()) code else "$code: $detail", null, false, false)

/**
 * One v5 row: server-derived system fields plus the family's own columns. `row_version` and bigint columns travel as
 * decimal strings and are held exactly; [rowVersion] is the safe-integer projection the typed records use.
 */
class AppDataRow(val raw: JsonObject) {
    val id: String = raw.string("id") ?: throw AppDataFormatError("bad_row", "id")
    val workspaceId: String? = raw.string("workspace_id")?.lowercase()
    val createdByActorId: String? = raw.string("created_by_actor_id")?.lowercase()
    val deletedAt: String? = raw.string("deleted_at")
    val updatedAt: String = raw.string("updated_at") ?: ""
    val createdAt: String = raw.string("created_at") ?: ""
    val rowVersionText: String = versionText(raw["row_version"])
    val rowVersion: Long get() = versionNumber(rowVersionText)
    val tombstone: Boolean get() = deletedAt != null

    companion object {
        private val DECIMAL = Regex("^[1-9][0-9]*$")
        private val MAX_SAFE = BigInteger.valueOf(9_007_199_254_740_991L)

        private fun versionText(value: JsonElement?): String {
            val p = value as? JsonPrimitive ?: throw AppDataFormatError("bad_row_version")
            return p.content.takeIf { DECIMAL.matches(it) } ?: throw AppDataFormatError("bad_row_version", p.content.take(24))
        }

        /** Typed rows hold a safe integer; a version the projection cannot hold exactly is refused, never rounded. */
        fun versionNumber(text: String): Long {
            val big = text.toBigIntegerOrNull() ?: throw AppDataFormatError("bad_row_version")
            if (big > MAX_SAFE) throw AppDataFormatError("bad_row_version", "beyond 2^53")
            return big.toLong()
        }
    }
}

/** One planned row write: everything needed to send it again byte for byte (CAS and receipt replay need the same body). */
data class AppDataPlan(
    val op: Op,
    val family: AppDataFamily,
    val key: String,
    /** Decimal text; "0" for an insert. */
    val expectedRowVersion: String,
    val data: JsonObject,
    val mutationId: String,
) {
    enum class Op(val wire: String) { INSERT("insert"), UPDATE("update"), DELETE("delete") }

    fun toJson(): JsonObject = JsonObject(linkedMapOf(
        "op" to JsonPrimitive(op.wire), "family" to JsonPrimitive(family.wire), "key" to JsonPrimitive(key),
        "expected" to JsonPrimitive(expectedRowVersion), "data" to data, "mutation_id" to JsonPrimitive(mutationId),
    ))

    companion object {
        fun fromJson(o: JsonObject?): AppDataPlan? {
            o ?: return null
            val op = Op.entries.firstOrNull { it.wire == o.string("op") } ?: return null
            val family = AppDataFamily.entries.firstOrNull { it.wire == o.string("family") } ?: return null
            val key = o.string("key") ?: return null
            val expected = o.string("expected") ?: return null
            val mutation = o.string("mutation_id") ?: return null
            if (!AppDataKeys.SAFE_ID.matches(key) || !AppDataKeys.SAFE_ID.matches(mutation) || !AppDataKeys.VERSION.matches(expected)) return null
            return AppDataPlan(op, family, key, expected, o["data"] as? JsonObject ?: JsonObject(emptyMap()), mutation)
        }
    }
}

/** What a row write came to. A conflict carries the current visible row (when readable) so the caller can re-plan once. */
sealed class AppDataMutation {
    /** Committed now or replayed from the receipt. [row] is null when the replayed row is no longer readable. */
    data class Committed(val row: AppDataRow?, val replayed: Boolean) : AppDataMutation()
    data class Conflict(val currentRowVersion: String, val current: AppDataRow?, val failedIndex: Int? = null) : AppDataMutation()
    data class Failed(val status: Int, val code: String?, val kind: FailureKind) : AppDataMutation() {
        /** A request that may be sent again unchanged (never for 4xx other than 429: those need a person or a new plan). */
        val retryable: Boolean get() = kind == FailureKind.TRANSIENT || kind == FailureKind.RATE_LIMITED
    }
}

enum class FailureKind {
    /** 404 `unavailable`: missing, denied, revoked and foreign rows are deliberately indistinguishable. */
    UNAVAILABLE,
    /** 401, 403: the signature or the permission was refused. */
    DENIED,
    /** 402: hosting exhausted; writes are blocked until the owner resolves it. Reads still work. */
    PAYMENT_REQUIRED,
    /** 413: the row, page or snapshot is over a documented bound. */
    TOO_LARGE,
    /** 429 (also the snapshot quota): slow down, retry later. */
    RATE_LIMITED,
    /** 422 `constraint_violation`: the generic database refused the values; a retry cannot help. */
    CONSTRAINT,
    /** 409 that is not a CAS conflict (reused mutation id, cursor mismatch, manifest not active, binding unavailable). */
    REFUSED,
    /** 5xx, including 503 `app_data_unavailable`. */
    TRANSIENT,
    /** Anything else, notably 400. */
    INVALID,
}

/** What `GET .../capabilities` says about one table. */
data class AppDataTableStatus(val name: String, val profile: String?, val keyScope: String, val policyMode: String?, val bindingState: String, val bindingVerified: Boolean) {
    val usable: Boolean get() = bindingState == "active" && bindingVerified
}

/** The server's own statement of what this workspace serves (`app-data-v5` capabilities route). */
data class AppDataServerCapabilities(
    val manifestVersion: String, val manifestSha256: String?, val ready: Boolean, val tables: Map<String, AppDataTableStatus>,
    val snapshotMaxRows: Long?, val snapshotMaxBytes: Long?, val features: Set<String>,
)

/** One page of a keyset query. */
data class AppDataPage(val rows: List<AppDataRow>, val after: String?, val hasMore: Boolean)

/** One entry of a sync page: the logical table, the journal id (`<actor>/<id>` for actor-keyed rows) and the row image. */
data class AppDataChange(val table: String, val journalId: String, val operation: String?, val row: AppDataRow) {
    val family: AppDataFamily? get() = AppDataFamily.forTable(table)
}

/** A sync result. `phase` is `snapshot` for a first pass and `delta` for a continuation. */
sealed class AppDataSyncPage {
    data class Rows(val phase: String?, val changes: List<AppDataChange>, val hasMore: Boolean, val cursor: String?) : AppDataSyncPage()
    /** `access_changed` or `reset_required`: drop what was cached from generic rows for this workspace and start a snapshot. */
    data class Reset(val accessRevision: String?) : AppDataSyncPage()
}

/** The refusals and bounds the client never works around silently. */
sealed class AppDataError(message: String) : Exception(message, null, false, false) {
    /** The snapshot would exceed 2,000 rows or 8 MB (413). Nothing is trimmed; the caller reads the tables by keyset instead. */
    data class SnapshotTooLarge(val maxRows: Long? = null, val maxBytes: Long? = null, val observedRows: Long? = null, val reason: String? = null) :
        AppDataError("The App Data snapshot is over its bound${maxRows?.let { " ($it rows)" } ?: ""}; reading tables page by page instead.")
    data class Http(val failure: AppDataMutation.Failed) : AppDataError("App Data returned HTTP ${failure.status}${failure.code?.let { " ($it)" } ?: ""}.")
    data class Malformed(val what: String) : AppDataError("App Data returned an unexpected $what response.")
    /** Which transport serves the personal families could not be established yet (offline, 429/5xx/503); nothing is sent until it is. */
    data object Unresolved : AppDataError("This workspace's App Data routes could not be confirmed yet; try again shortly.")
    data object TooManyPages : AppDataError("App Data kept returning pages; the list may be incomplete.")
}

/** Row keys and the identifier rules shared by every generic request. */
object AppDataKeys {
    val SAFE_ID = Regex("^[A-Za-z0-9._:-]{1,128}$")
    val VERSION = Regex("^(0|[1-9][0-9]{0,18})$")
    private val NPUB = Regex("^npub1[023456789acdefghjklmnpqrstuvwxyz]+$")

    fun isAppNpub(value: String): Boolean = NPUB.matches(value)

    /**
     * Deterministic, uuid-shaped row key for a natural key: sha-256 of the compact JSON array `[family, ...parts]`, the
     * first 16 bytes, with the same version/variant nibbles the schema worker's `derivedRowId` sets. Byte-identical to
     * that function (checked against its fixtures), so every client creating the same row for the same actor converges
     * on one CAS conflict instead of a duplicate. The tables are actor-keyed, so equal keys of two actors never collide.
     */
    fun derivedRowId(family: AppDataFamily, vararg parts: String): String {
        val canonical = JsonArray(listOf<JsonElement>(JsonPrimitive(family.wire)) + parts.map { JsonPrimitive(it) }).toString()
        val b = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8)).copyOf(16)
        b[6] = ((b[6].toInt() and 0x0f) or 0x50).toByte()
        // The reference sets the high nibble of byte 8 to '89ab'[byte8 & 3] and keeps its low nibble.
        b[8] = (((8 + (b[8].toInt() and 3)) shl 4) or (b[8].toInt() and 0x0f)).toByte()
        val hex = b.joinToString("") { "%02x".format(it) }
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20)}"
    }

    fun requireUuid(value: String?, label: String): String =
        value?.takeIf { isUUID(it) }?.lowercase() ?: throw AppDataFormatError("bad_uuid", label)
}
