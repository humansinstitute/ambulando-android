package studio.otherstuff.ambulando.core.appdata

import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerJson
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.transport.bool
import studio.otherstuff.ambulando.core.transport.jsonBody
import studio.otherstuff.ambulando.core.transport.jsonObjectOf
import studio.otherstuff.ambulando.core.transport.parseJsonObjectOrNull
import studio.otherstuff.ambulando.core.transport.string
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** What the workspace manager reads before approving: exactly what the manifest adds, keeps and permits. Built only from the bundled profile. */
data class TypedInboxReviewSummary(
    val version: Long, val sha256: String, val baseVersion: Long, val baseSha256: String,
    val addedTables: List<String>, val preservedTables: List<String>,
    val verbs: Map<String, String>, val ownerPermissions: Set<String>, val chiefOfStaffPermissions: Set<String>,
)

/** The exact staged manifest the manager is about to approve, already compared (by checksum) with the bundled one. */
data class TypedInboxReview(val profile: TypedInboxPackage.Profile, val alreadyApproved: Boolean)

class TypedInboxApprovalException(val code: String) : Exception(code, null, false, false)

fun TypedInboxPackage.summary(profile: TypedInboxPackage.Profile): TypedInboxReviewSummary {
    val manifest = TowerJson.parseToJsonElement(profile.manifestJson).jsonObject
    val tables = manifest.getValue("tables").jsonObject.keys
    val verbs = manifest["verbs"]?.jsonObject?.mapValues { (it.value as JsonPrimitive).content }.orEmpty().filterKeys { it.startsWith("ambulando.inbox_") }
    return TypedInboxReviewSummary(profile.version, profile.sha256, profile.base.version, profile.base.sha256 ?: "", this.tables.sorted(), (tables - this.tables.toSet()).sorted(), verbs, ownerPermissions, chiefOfStaffPermissions)
}

/**
 * The one explicit manager operation that installs the reviewed Inbox manifest on a typed workspace: stage it (idempotent; Tower
 * returns the checksum it holds), compare that checksum with the bundled digest, and only then approve exactly that version. It is
 * the only place a client with `typedManifestApproval` is built, it can reach nothing but the workspace's manifest and approval
 * routes, and nothing in the app calls it except the manager's own confirmation. Tower enforces `workspace.manage`; a staged
 * version is immutable, so approval cannot bind to content other than the digest shown.
 */
class TypedInboxApproval(origin: TowerOrigin, transport: HttpTransport, signer: EventSigner?, private val workspaceId: String, private val appNpub: String, private val pkg: TypedInboxPackage) {
    private val base = "/api/v5/workspaces/${workspaceId.lowercase()}/apps/$appNpub"
    // Admits only this workspace's and this application's manifest and approval routes.
    private val client = TowerClient(origin, transport, signer, typedManifestBase = base)

    suspend fun stage(profile: TypedInboxPackage.Profile): TypedInboxReview {
        require(pkg.profiles.any { it.version == profile.version && it.sha256 == profile.sha256 }) { "not the bundled profile" }
        val body = jsonObjectOf("expected_manifest_version" to profile.base.version, "manifest" to TowerJson.parseToJsonElement(profile.manifestJson))
        val r = client.exchange("PUT", "$base/manifest", null, jsonBody(body))
        val o = parseJsonObjectOrNull(r.body)
        if (r.status !in 200..299) throw TypedInboxApprovalException(o?.string("code") ?: "http_${r.status}")
        if (o?.string("checksum") != profile.sha256 || (o["manifest_version"] as? JsonPrimitive)?.content?.toLongOrNull() != profile.version) throw TypedInboxApprovalException("staged_manifest_mismatch")
        return TypedInboxReview(profile, o.bool("approved") == true)
    }

    /** Approves exactly the version [review] proved staged, then reads the installation back. */
    suspend fun approve(review: TypedInboxReview): TypedInboxState {
        if (!review.alreadyApproved) {
            val r = client.exchange("POST", "$base/manifest/approve", null, jsonBody(jsonObjectOf("manifest_version" to review.profile.version)))
            val o = parseJsonObjectOrNull(r.body)
            if (r.status !in 200..299) throw TypedInboxApprovalException(o?.string("code") ?: "http_${r.status}")
            if (o?.string("checksum") != review.profile.sha256 || o.bool("approved") != true) throw TypedInboxApprovalException("approved_manifest_mismatch")
        }
        // Nothing may be written to the Inbox until the installation reads back as exactly the approved profile.
        val state = TypedInboxInstaller(TowerClient(client.origin, client.transport, client.signer), workspaceId, appNpub, pkg).state()
        if (state != TypedInboxState.Ready(review.profile.version)) throw TypedInboxApprovalException("approved_readback_mismatch")
        return state
    }
}
