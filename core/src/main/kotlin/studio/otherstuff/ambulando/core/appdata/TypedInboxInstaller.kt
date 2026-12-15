package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import studio.otherstuff.ambulando.core.transport.TowerClient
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
        if (status !in 200..299 || o == null || !o.isAmbulandoDiscovery()) return TypedInboxState.Unavailable(o?.string("code") ?: "http_$status")
        val version = o.string("storage_manifest_version")?.toLongOrNull()
        val sha = o.string("storage_manifest_sha256")
        if (version == null || sha == null) return TypedInboxState.Unavailable("malformed_capabilities")
        return when (val r = pkg.resolve(version, sha, successors)) {
            is TypedInboxPackage.Resolution.Current -> verifiedCurrent(r.profile, version, sha)
            is TypedInboxPackage.Resolution.Install -> TypedInboxState.NeedsApproval(r.profile)
            TypedInboxPackage.Resolution.Unsupported -> TypedInboxState.Unsupported(version, sha)
        }
    }

    /** The profile is approved; the Inbox tables must also be present, active and verified when read with that profile. */
    private suspend fun verifiedCurrent(profile: TypedInboxPackage.Profile, storage: Long, sha: String): TypedInboxState {
        val (status, o) = capabilities(profile.version)
        if (status !in 200..299 || o == null) return TypedInboxState.Unavailable(o?.string("code") ?: "http_$status")
        val ok = o.matchesTypedProfile(profile.version, profile.sha256, storage, sha, pkg.tables)
        return if (ok) TypedInboxState.Ready(profile.version) else TypedInboxState.Unavailable("inbox_tables_unverified")
    }

    companion object { const val PROFILE_HEADER = "x-nstack-app-data-manifest-version" }
}

internal fun JsonObject.isAmbulandoDiscovery() =
    this["contract"] == JsonPrimitive("app-data-v5") && this["app_slug"] == JsonPrimitive("ambulando") &&
        this["storage_manifest_version"] == string("storage_manifest_version")?.toLongOrNull()?.let { JsonPrimitive(it.toString()) } &&
        (this["storage_manifest_sha256"] as? JsonPrimitive)?.isString == true

internal fun JsonObject.matchesTypedProfile(read: Long, digest: String, storage: Long, sha: String, required: List<String>): Boolean {
    val expected = JsonPrimitive(read.toString())
    val profile = this["read_profile"] as? JsonObject ?: return false
    val tables = this["tables"] as? JsonArray ?: return false
    return isAmbulandoDiscovery() && this["ready"] == JsonPrimitive(true) &&
        this["manifest_version"] == expected && this["manifest_sha256"] == JsonPrimitive(digest) &&
        this["storage_manifest_version"] == JsonPrimitive(storage.toString()) && this["storage_manifest_sha256"] == JsonPrimitive(sha) &&
        profile["version"] == expected && profile["verified"] == JsonPrimitive(true) &&
        required.all { name ->
            val table = tables.singleOrNull { (it as? JsonObject)?.get("name") == JsonPrimitive(name) } as? JsonObject
            val binding = table?.get("binding") as? JsonObject
            binding?.get("state") == JsonPrimitive("active") && binding["verified"] == JsonPrimitive(true)
        }
}
