package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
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

/** What the workspace owner reads before approving: exactly what the manifest adds, keeps and permits. Built only from the bundled profile. */
data class TypedChiefOfStaffReviewSummary(
    val version: Long, val sha256: String, val baseVersion: Long, val baseSha256: String,
    val addedTables: List<String>, val preservedTables: List<String>,
    val ownerPermissions: Set<String>, val chiefOfStaffPermissions: Set<String>,
    /** `table.column` entries this profile adds to tables an earlier bundled profile already created (empty for the first profile). */
    val addedColumns: List<String> = emptyList(),
)

/** The exact staged manifest the owner is about to approve, already compared (by checksum) with the bundled one. */
data class TypedChiefOfStaffReview(val profile: TypedChiefOfStaffPackage.Profile, val alreadyApproved: Boolean)

class TypedChiefOfStaffApprovalException(val code: String) : Exception(code, null, false, false)

fun TypedChiefOfStaffPackage.summary(profile: TypedChiefOfStaffPackage.Profile): TypedChiefOfStaffReviewSummary {
    val manifestTables = TowerJson.parseToJsonElement(profile.manifestJson).jsonObject.getValue("tables").jsonObject
    val installed = manifestTables.keys
    val earlier = baseProfileOf(profile)?.let { TowerJson.parseToJsonElement(it.manifestJson).jsonObject.getValue("tables").jsonObject }
    // A profile over another profile of this package adds only what that profile does not already have.
    val added = if (earlier == null) tables.sorted() else (tables.toSet() - earlier.keys).sorted()
    val columns = earlier?.let { before ->
        manifestTables.flatMap { (table, definition) ->
            val old = before[table]?.jsonObject?.getValue("columns")?.jsonObject?.keys ?: return@flatMap emptyList()
            definition.jsonObject.getValue("columns").jsonObject.keys.filter { it !in old }.map { "$table.$it" }
        }.sorted()
    }.orEmpty()
    return TypedChiefOfStaffReviewSummary(profile.version, profile.sha256, profile.base.version, profile.base.sha256 ?: "", added, (installed - added.toSet()).sorted(), ownerPermissions, chiefOfStaffPermissions, columns)
}

/**
 * The one explicit owner operation that installs the reviewed Chief of Staff table manifest (version 4) on a typed workspace, the same
 * staged-then-approve flow as [TypedInboxApproval]: read the installation and require it to be exactly the bundled base (Inbox
 * version 3 with its pinned digest; anything else fails closed), stage the manifest (idempotent; Tower returns the checksum it holds),
 * compare that checksum with the bundled digest, and only then approve exactly that version. Nothing but the manager's own
 * confirmation calls it. Tower enforces `workspace.manage`; a staged version is immutable, so approval cannot bind to other content.
 */
class TypedChiefOfStaffApproval(origin: TowerOrigin, transport: HttpTransport, signer: EventSigner?, private val workspaceId: String, private val appNpub: String, private val pkg: TypedChiefOfStaffPackage) {
    private val base = "/api/v5/workspaces/${workspaceId.lowercase()}/apps/$appNpub"
    // Admits only this workspace's and this application's manifest and approval routes.
    private val client = TowerClient(origin, transport, signer, typedManifestBase = base)
    private fun installer() = TypedChiefOfStaffInstaller(TowerClient(client.origin, client.transport, client.signer), workspaceId, appNpub, pkg)

    suspend fun stage(profile: TypedChiefOfStaffPackage.Profile): TypedChiefOfStaffReview {
        require(pkg.profiles.any { it.version == profile.version && it.sha256 == profile.sha256 }) { "not the bundled profile" }
        // Fail closed unless the workspace holds exactly the reviewed base (or already holds this profile).
        when (val state = installer().state()) {
            is TypedChiefOfStaffState.NeedsApproval -> if (state.profile.version != profile.version || state.profile.sha256 != profile.sha256) throw TypedChiefOfStaffApprovalException("base_mismatch")
            // Ready on this profile (a replay) or on the exact bundled profile it extends (version 4 under version 5).
            is TypedChiefOfStaffState.Ready -> {
                val replay = state.storageVersion == profile.version && state.storageSha == profile.sha256
                val base = state.storageVersion == profile.base.version && state.storageSha == profile.base.sha256 && pkg.baseProfileOf(profile) != null
                if (!replay && !base) throw TypedChiefOfStaffApprovalException("base_mismatch")
            }
            else -> throw TypedChiefOfStaffApprovalException("base_mismatch")
        }
        val body = jsonObjectOf("expected_manifest_version" to profile.base.version, "manifest" to TowerJson.parseToJsonElement(profile.manifestJson))
        val r = client.exchange("PUT", "$base/manifest", null, jsonBody(body))
        val o = parseJsonObjectOrNull(r.body)
        if (r.status !in 200..299) throw TypedChiefOfStaffApprovalException(o?.string("code") ?: "http_${r.status}")
        if (o?.string("checksum") != profile.sha256 || (o["manifest_version"] as? JsonPrimitive)?.content?.toLongOrNull() != profile.version) throw TypedChiefOfStaffApprovalException("staged_manifest_mismatch")
        return TypedChiefOfStaffReview(profile, o.bool("approved") == true)
    }

    /**
     * Approves exactly the version [review] proved staged, then reads the installation back. A state other than Ready means the
     * approval is in place but the tables are not yet verified; nothing reads them until they are.
     */
    suspend fun approve(review: TypedChiefOfStaffReview): TypedChiefOfStaffState {
        if (!review.alreadyApproved) {
            val r = client.exchange("POST", "$base/manifest/approve", null, jsonBody(jsonObjectOf("manifest_version" to review.profile.version)))
            val o = parseJsonObjectOrNull(r.body)
            if (r.status !in 200..299) throw TypedChiefOfStaffApprovalException(o?.string("code") ?: "http_${r.status}")
            if (o?.string("checksum") != review.profile.sha256 || o.bool("approved") != true) throw TypedChiefOfStaffApprovalException("approved_manifest_mismatch")
        }
        val state = installer().state()
        if (state is TypedChiefOfStaffState.NeedsApproval || state is TypedChiefOfStaffState.Unsupported || state is TypedChiefOfStaffState.NotInstalled) throw TypedChiefOfStaffApprovalException("approved_readback_mismatch")
        return state
    }
}
