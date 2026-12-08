package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.JsonObject
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.bool
import studio.otherstuff.ambulando.core.transport.objects
import studio.otherstuff.ambulando.core.transport.parseJsonObjectOrNull
import studio.otherstuff.ambulando.core.transport.string

/** Where a typed workspace stands for the Chief of Staff tables, from its own App Data installation only. */
sealed interface TypedChiefOfStaffState {
    /** The Chief of Staff tables are installed and verified; rows are read with [profileVersion]. */
    data class Ready(val profileVersion: Long) : TypedChiefOfStaffState
    /** The installed manifest is the reviewed base (Inbox version 3): the workspace manager may review and approve [profile]. */
    data class NeedsApproval(val profile: TypedChiefOfStaffPackage.Profile) : TypedChiefOfStaffState
    /** Ambulando App Data is not installed on this workspace, or it has not reached the Inbox version this profile extends. */
    data object NotInstalled : TypedChiefOfStaffState
    /** An installed manifest this build has no reviewed extension for; never guessed or downgraded. */
    data class Unsupported(val version: Long, val sha256: String) : TypedChiefOfStaffState
    /** Not a member, the app is not enabled, or the server refused: nothing is concluded. */
    data class Unavailable(val code: String) : TypedChiefOfStaffState
}

/**
 * Reads a typed workspace's App Data installation (read-only `capabilities`). It never stages, registers or approves a manifest;
 * approval of the exact reviewed manifest is the workspace owner's explicit in-app confirmation through [TypedChiefOfStaffApproval]
 * (docs/chief-of-staff-tables.md). Other members only see that the owner must review.
 * Until the profile is Ready the Chief of Staff screens keep reading the Files, so nothing changes for a workspace that has not approved.
 */
class TypedChiefOfStaffInstaller(
    private val client: TowerClient,
    private val workspaceId: String,
    private val appNpub: String,
    private val pkg: TypedChiefOfStaffPackage,
) {
    private val base = "/api/v5/workspaces/${workspaceId.lowercase()}/apps/$appNpub"

    private suspend fun capabilities(profileVersion: Long?): Pair<Int, JsonObject?> {
        val r = client.exchange("GET", "$base/capabilities", null, null, extraHeaders = profileVersion?.let { mapOf(TypedInboxInstaller.PROFILE_HEADER to it.toString()) } ?: emptyMap())
        return r.status to parseJsonObjectOrNull(r.body)
    }

    suspend fun state(): TypedChiefOfStaffState {
        val (status, o) = capabilities(null)
        if (status == 404 && o?.string("code") == "not_installed") return TypedChiefOfStaffState.NotInstalled
        if (status !in 200..299 || o == null || o.string("contract") != "app-data-v5") return TypedChiefOfStaffState.Unavailable(o?.string("code") ?: "http_$status")
        val version = o.string("storage_manifest_version")?.toLongOrNull()
        val sha = o.string("storage_manifest_sha256")
        if (version == null || sha == null) return TypedChiefOfStaffState.Unavailable("malformed_capabilities")
        return when (val r = pkg.resolve(version, sha)) {
            is TypedChiefOfStaffPackage.Resolution.Current -> verifiedCurrent(r.profile)
            is TypedChiefOfStaffPackage.Resolution.Install -> TypedChiefOfStaffState.NeedsApproval(r.profile)
            TypedChiefOfStaffPackage.Resolution.Unsupported -> TypedChiefOfStaffState.Unsupported(version, sha)
        }
    }

    /** The profile is approved; its tables must also be present, active and verified when read with that profile. */
    private suspend fun verifiedCurrent(profile: TypedChiefOfStaffPackage.Profile): TypedChiefOfStaffState {
        val (status, o) = capabilities(profile.version)
        if (status !in 200..299 || o == null) return TypedChiefOfStaffState.Unavailable(o?.string("code") ?: "http_$status")
        val tables = o.objects("tables").orEmpty().associateBy { it.string("name") }
        val ok = o.bool("ready") == true && pkg.tables.all { name ->
            val t = tables[name]
            t != null && (t["binding"] as? JsonObject)?.let { it.string("state") == "active" && it.bool("verified") == true } == true
        }
        return if (ok) TypedChiefOfStaffState.Ready(profile.version) else TypedChiefOfStaffState.Unavailable("chief_of_staff_tables_unverified")
    }
}
