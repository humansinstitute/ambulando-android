package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerJson
import studio.otherstuff.ambulando.core.transport.bool
import studio.otherstuff.ambulando.core.transport.jsonBody
import studio.otherstuff.ambulando.core.transport.jsonObjectOf
import studio.otherstuff.ambulando.core.transport.objects
import studio.otherstuff.ambulando.core.transport.parseJsonObjectOrNull
import studio.otherstuff.ambulando.core.transport.string

/** Where a typed workspace stands for the Personal Inbox, from its own App Data installation only. */
sealed interface TypedInboxState {
    /** The Inbox tables are installed and verified; rows are read with [profileVersion]. */
    data class Ready(val profileVersion: Long) : TypedInboxState
    /** The installed manifest is the reviewed base: the workspace manager may review and approve [profile]. */
    data class NeedsApproval(val profile: TypedInboxPackage.Profile) : TypedInboxState
    /** Ambulando App Data is not installed on this workspace. */
    data object NotInstalled : TypedInboxState
    /** An installed manifest this build has no reviewed extension for; never guessed or downgraded. */
    data class Unsupported(val version: Long, val sha256: String) : TypedInboxState
    /** Not a member, the app is not enabled, or the server refused: nothing is concluded. */
    data class Unavailable(val code: String) : TypedInboxState
}

/**
 * Reads a typed workspace's App Data installation (read-only `capabilities`). It never stages, registers or approves a manifest:
 * the client's transport deliberately refuses those routes, and approval of the exact reviewed manifest is an explicit
 * workspace-manager operation outside the app (docs/typed-personal-inbox.md).
 */
class TypedInboxInstaller(
    private val client: TowerClient,
    private val workspaceId: String,
    private val appNpub: String,
    private val pkg: TypedInboxPackage,
    private val successors: Map<AppSchemaInstallationStatus, AppSchemaInstallationStatus> = emptyMap(),
) {
    private val base = "/api/v5/workspaces/${workspaceId.lowercase()}/apps/$appNpub"

    private suspend fun capabilities(profileVersion: Long?): Pair<Int, JsonObject?> {
        val r = client.exchange("GET", "$base/capabilities", null, null, extraHeaders = profileVersion?.let { mapOf(PROFILE_HEADER to it.toString()) } ?: emptyMap())
        return r.status to parseJsonObjectOrNull(r.body)
    }

    suspend fun state(): TypedInboxState {
        val (status, o) = capabilities(null)
        if (status == 404 && o?.string("code") == "not_installed") return TypedInboxState.NotInstalled
        if (status !in 200..299 || o == null || o.string("contract") != "app-data-v5") return TypedInboxState.Unavailable(o?.string("code") ?: "http_$status")
        val version = o.string("storage_manifest_version")?.toLongOrNull()
        val sha = o.string("storage_manifest_sha256")
        if (version == null || sha == null) return TypedInboxState.Unavailable("malformed_capabilities")
        return when (val r = pkg.resolve(version, sha, successors)) {
            is TypedInboxPackage.Resolution.Current -> verifiedCurrent(r.profile)
            is TypedInboxPackage.Resolution.Install -> TypedInboxState.NeedsApproval(r.profile)
            TypedInboxPackage.Resolution.Unsupported -> TypedInboxState.Unsupported(version, sha)
        }
    }

    /** The profile is approved; the Inbox tables must also be present, active and verified when read with that profile. */
    private suspend fun verifiedCurrent(profile: TypedInboxPackage.Profile): TypedInboxState {
        val (status, o) = capabilities(profile.version)
        if (status !in 200..299 || o == null) return TypedInboxState.Unavailable(o?.string("code") ?: "http_$status")
        val tables = o.objects("tables").orEmpty().associateBy { it.string("name") }
        val ok = o.bool("ready") == true && pkg.tables.all { name ->
            val t = tables[name]
            t != null && (t["binding"] as? JsonObject)?.let { it.string("state") == "active" && it.bool("verified") == true } == true
        }
        return if (ok) TypedInboxState.Ready(profile.version) else TypedInboxState.Unavailable("inbox_tables_unverified")
    }

        companion object { const val PROFILE_HEADER = "x-nstack-app-data-manifest-version" }
}
