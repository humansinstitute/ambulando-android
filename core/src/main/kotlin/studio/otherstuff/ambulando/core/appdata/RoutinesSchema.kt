package studio.otherstuff.ambulando.core.appdata

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.transport.*

/** Only a release-reviewed package may supply these inputs. Never derive a pin from a server reply. */
class RoutinesSchema private constructor(
    val review: NStackSchemaReview,
    private val manifest: String,
    private val baseManifest: String,
) {
    companion object {
        const val VERSION = 6L
        const val SHA256 = "687eda7ca74f4dc323fb5510400b199b7c4d39afc58ce043bd33050fa91e724c"
        private const val RESOURCE_PATH = "app-schema/ambulando-routines-v6.json"
        private const val CHANNEL_PERMISSIONS =
            "Channel members with Routine read/write can author drafts and proposals; only separate authorised human reviewers granted channel routine_assignments can approve versions; execution requires separate device enrollment and assignment."

        val bundled: RoutinesSchema? by lazy {
            val source = RoutinesSchema::class.java.classLoader?.getResourceAsStream(RESOURCE_PATH)
                ?.bufferedReader()?.use { it.readText() } ?: return@lazy null
            val cos = TypedChiefOfStaffPackage.bundled()
            val v5 = cos.profiles.maxBy { it.version }
            reviewed(cos, v5.version, v5.sha256, VERSION, SHA256, source, CHANNEL_PERMISSIONS)
        }

        internal fun reviewed(
            cos: TypedChiefOfStaffPackage, baseVersion: Long, baseSha: String,
            version: Long, sha: String, source: String, permissions: String,
        ): RoutinesSchema {
            val base = cos.profiles.maxBy { it.version }
            require(base.version == baseVersion && base.sha256 == baseSha && version == baseVersion + 1)
            require(AppSchemaManifestDigest.of(base.manifestJson) == baseSha && AppSchemaManifestDigest.of(source) == sha)
            val canonical = AppSchemaManifestDigest.canonical(source)
            val target = TowerJson.parseToJsonElement(canonical).jsonObject
            val previous = TowerJson.parseToJsonElement(base.manifestJson).jsonObject
            require(target["version"] == JsonPrimitive(version) && permissions.isNotBlank())
            require(target["app_slug"] == previous["app_slug"] && target["legacy_read_version"] == previous["legacy_read_version"])
            require(target.getValue("verbs").jsonObject.entries.containsAll(previous.getValue("verbs").jsonObject.entries))
            val tables = target.getValue("tables").jsonObject
            val kept = previous.getValue("tables").jsonObject
            require(tables.entries.containsAll(kept.entries))
            val adds = (tables.keys - kept.keys).sorted()
            require(adds.any { tables.getValue(it).jsonObject["policy"]?.jsonObject?.get("approval") is JsonObject })
            val review = NStackSchemaReview(NStackSchemaKind.ROUTINES, version, sha, baseVersion, baseSha,
                adds, kept.keys.sorted(), emptySet(), emptySet(), channelPermissions = permissions)
            return RoutinesSchema(review, canonical, base.manifestJson)
        }
    }

    /** An explicit retry starts with readback. Never replay a write on a timeout or a malformed reply. */
    internal suspend fun confirm(client: TowerClient, workspace: String, app: String, current: suspend () -> Boolean) {
        val base = "/api/v5/workspaces/${workspace.lowercase()}/apps/$app"
        val r = review
        fun verify(ok: Boolean, code: String) { if (!ok) throw NStackSchemaException(code) }
        suspend fun request(method: String, route: String, body: JsonObject? = null, read: String? = null): JsonObject {
            currentCoroutineContext().ensureActive()
            verify(current(), "base_mismatch")
            val query = if (route == "manifests") listOf("status" to "staged") else emptyList()
            val headers = read?.let { mapOf(TypedInboxInstaller.PROFILE_HEADER to it) }.orEmpty()
            val reply = client.exchange(method, "$base/$route", null, body?.let { jsonBody(it) }, query, headers)
            val obj = parseJsonObjectOrNull(reply.body)
            if (reply.status !in 200..299 || obj == null) throw NStackSchemaException(obj?.string("code") ?: "http_${reply.status}")
            return obj
        }
        suspend fun installed(): Boolean {
            val discovery = request("GET", "capabilities")
            val active = discovery.string("storage_manifest_version")?.toLongOrNull()
            if (discovery["contract"] == JsonPrimitive("app-data-v5") && discovery["app_slug"] == JsonPrimitive("ambulando") &&
                active != null && active > r.version) throw NStackSchemaException("schema_superseded")
            val done = discovery["storage_manifest_version"] == JsonPrimitive(r.version.toString())
            val version = JsonPrimitive((if (done) r.version else r.baseVersion).toString())
            val sha = JsonPrimitive(if (done) r.sha256 else r.baseSha256)
            verify(discovery["contract"] == JsonPrimitive("app-data-v5") &&
                discovery["app_slug"] == JsonPrimitive("ambulando") && discovery["storage_manifest_version"] == version && discovery["storage_manifest_sha256"] == sha, "base_mismatch")
            val o = request("GET", "capabilities", read = version.content)
            val profile = o["read_profile"] as? JsonObject
            verify(o["contract"] == JsonPrimitive("app-data-v5") && o["app_slug"] == JsonPrimitive("ambulando") && o["storage_manifest_version"] == version &&
                o["storage_manifest_sha256"] == sha && o["manifest_version"] == version && o["manifest_sha256"] == sha &&
                profile?.get("verified") == JsonPrimitive(true) && profile["version"] == version, "base_mismatch")
            val expected = TowerJson.parseToJsonElement(if (done) manifest else baseManifest).jsonObject.getValue("tables").jsonObject.keys
            val tables = o["tables"] as? JsonArray ?: throw NStackSchemaException("approved_readback_mismatch")
            verify(o["ready"] == JsonPrimitive(true) && tables.size == expected.size &&
                tables.map { it.jsonObject.string("name") }.toSet() == expected && tables.all {
                    val binding = it.jsonObject["binding"] as? JsonObject
                    binding?.get("verified") == JsonPrimitive(true) && binding["state"] == JsonPrimitive("active")
                } && (!done || (o["features"] as? JsonArray)?.contains(JsonPrimitive("channel_approval_v1")) == true),
                "approved_readback_mismatch")
            return done
        }
        suspend fun staged(): Boolean {
            val o = request("GET", "manifests")
            // A second stage or continuation already proves drift. Never traverse or approve it.
            val present = o["all_head"] == JsonPrimitive(r.version)
            val head = if (present) r.version else r.baseVersion
            // Tower selects latest then approved with UNION ALL, including equal heads.
            val hashes = listOf(if (present) r.sha256 else r.baseSha256, r.baseSha256)
            val snapshot = toJsonElement(listOf(workspace.lowercase(), app, r.baseVersion, head, hashes))
            val rows = if (present) listOf(jsonObjectOf("manifest_version" to r.version, "checksum" to r.sha256)) else emptyList()
            verify(o["approved_head"] == JsonPrimitive(r.baseVersion) && o["all_head"] == JsonPrimitive(head) &&
                o["snapshot"] == JsonPrimitive(Sha256Hex.of(snapshot.toString())) && o["next_after_version"] == JsonNull &&
                o["staged"] == JsonArray(rows), "staged_manifest_mismatch")
            return present
        }
        fun exact(o: JsonObject, approved: Boolean) {
            verify(o["manifest_version"] == JsonPrimitive(r.version) && o["checksum"] == JsonPrimitive(r.sha256) &&
                o["approved"] == JsonPrimitive(approved), if (approved) "approved_manifest_mismatch" else "staged_manifest_mismatch")
        }
        if (installed()) return
        if (!staged()) {
            exact(request("PUT", "manifest", jsonObjectOf("expected_manifest_version" to r.baseVersion,
                "manifest" to TowerJson.parseToJsonElement(manifest))), false)
        }
        if (installed()) return
        verify(staged(), "staged_manifest_mismatch")
        exact(request("POST", "manifest/approve", jsonObjectOf("manifest_version" to r.version,
            "manifest_sha256" to r.sha256)), true)
        verify(installed(), "schema_pending")
    }
}
