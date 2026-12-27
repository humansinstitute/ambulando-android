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
            "Channel members with Routine read/write can save drafts and versions. Execution requires an enrolled device and explicit assignment by an authorised channel custodian."

        val bundled: RoutinesSchema? by lazy {
            val source = RoutinesSchema::class.java.classLoader?.getResourceAsStream(RESOURCE_PATH)
                ?.bufferedReader()?.use { it.readText() } ?: return@lazy null
            val cos = TypedChiefOfStaffPackage.bundled()
            val v5 = cos.profiles.maxBy { it.version }
            reviewed(cos, v5.version, v5.sha256, VERSION, SHA256, source, CHANNEL_PERMISSIONS)
        }

        val stepData: RoutinesSchema? by lazy {
            val agents = studio.otherstuff.ambulando.core.agentconfig.AgentConfigProfile.bundled ?: return@lazy null
            fun resource(name: String) = RoutinesSchema::class.java.classLoader!!
                .getResourceAsStream("app-schema/$name.json")?.bufferedReader()?.use { it.readText() }
            val source = resource("ambulando-routine-step-data-v8") ?: return@lazy null
            val sha = "7f490205ddfcfd5a486dda6809de9a965a705f5113cb68ea0e4beefcdaf8dc09"
            require(AppSchemaManifestDigest.of(source) == sha)
            val previous = TowerJson.parseToJsonElement(resource("ambulando-agents-v7") ?: return@lazy null)
                .jsonObject.getValue("manifest").jsonObject
            val target = TowerJson.parseToJsonElement(source).jsonObject
            val kept = previous.getValue("tables").jsonObject
            val tables = target.getValue("tables").jsonObject
            require(target["version"] == JsonPrimitive(8) && tables.keys - kept.keys == setOf("routine_step_data"))
            require(tables.entries.containsAll(kept.entries))
            require(target - "tables" - "version" == previous - "tables" - "version")
            val review = NStackSchemaReview(NStackSchemaKind.STEP_DATA, 8, sha, agents.version, agents.sha256,
                listOf("routine_step_data"), kept.keys.sorted(), emptySet(), emptySet(),
                channelPermissions = "Routine readers can read saved step data. Routine writers can add it. Ordinary Routines work without this update")
            RoutinesSchema(review, source, previous.toString())
        }

        const val QUICK_SHA = "ccc7be8e9782ec933a4e047f4276626a487ac36366bdb63eec60b44a1e974597"
        const val LOCAL_SHA = "71223ccae120e5396ac7a42fcb0f9c9d863a4805621a41bad23ea9c0d0dc775a"

        val quickData: RoutinesSchema? by lazy {
            val release = RoutinesSchema::class.java.classLoader!!
                .getResourceAsStream("app-schema/release-11.json")?.bufferedReader()?.use {
                    TowerJson.parseToJsonElement(it.readText()).jsonObject
                } ?: return@lazy null
            val target = release.getValue("manifest").jsonObject
            require(AppSchemaManifestDigest.of(target.toString()) == QUICK_SHA)
            val adds = listOf("quick_data_values", "quick_data_responses")
            val kept = JsonObject(target.getValue("tables").jsonObject - adds)
            val verbs = JsonObject(target.getValue("verbs").jsonObject -
                listOf("ambulando.quick_data_read", "ambulando.quick_data_write"))
            val previous = JsonObject(target + mapOf("version" to JsonPrimitive(10), "tables" to kept, "verbs" to verbs))
            require(AppSchemaManifestDigest.of(previous.toString()) == LOCAL_SHA)
            val review = NStackSchemaReview(NStackSchemaKind.QUICK_DATA, 11, QUICK_SHA, 10, LOCAL_SHA,
                adds, kept.keys.sorted(), emptySet(), emptySet(),
                channelPermissions = "Channel readers can see responses. Writers can edit shared values and their own responses. Update older clients before approval to preserve access to Routines.")
            RoutinesSchema(review, target.toString(), previous.toString())
        }

        const val HISTORY_SHA = "5ff384cad77cb3b36f48e786c79576457493bc6c93c8e97f73e742b4abac41eb"

        val quickHistory: RoutinesSchema? by lazy {
            val base = quickData ?: return@lazy null
            val release = RoutinesSchema::class.java.classLoader!!
                .getResourceAsStream("app-schema/release-12.json")?.bufferedReader()?.use {
                    TowerJson.parseToJsonElement(it.readText()).jsonObject
                } ?: return@lazy null
            val target = release.getValue("manifest").jsonObject
            require(AppSchemaManifestDigest.of(target.toString()) == HISTORY_SHA)
            val previous = TowerJson.parseToJsonElement(base.manifest).jsonObject
            val tables = previous.getValue("tables").jsonObject.mapValues { (name, table) ->
                if (name in base.review.adds) JsonObject(table.jsonObject + ("revision_history" to JsonPrimitive(true)))
                else table
            }
            require(target == JsonObject(previous + mapOf("version" to JsonPrimitive(12), "tables" to JsonObject(tables))))
            val review = NStackSchemaReview(NStackSchemaKind.QUICK_DATA, 12, HISTORY_SHA, 11, QUICK_SHA,
                emptyList(), tables.keys.sorted(), emptySet(), emptySet(),
                channelPermissions = "Keep revision history for shared Quick Data values and participant responses. Channel permissions stay unchanged. Update older clients before approval.")
            RoutinesSchema(review, target.toString(), base.manifest)
        }

        val approvals: RoutinesSchema? by lazy {
            val base = stepData ?: return@lazy null
            val release = RoutinesSchema::class.java.classLoader!!
                .getResourceAsStream("app-schema/release-9.json")?.bufferedReader()?.use {
                    TowerJson.parseToJsonElement(it.readText()).jsonObject
                } ?: return@lazy null
            val sha = "3e9873ce354fb553d1c301665ec2d81e663a3fddb7ed1b9e2ef3022932b970b3"
            require(release["manifest_version"] == JsonPrimitive(9) && release["manifest_sha256"] == JsonPrimitive(sha))
            require(release["install_from"] == JsonArray(listOf(jsonObjectOf(
                "manifest_version" to base.review.version, "manifest_sha256" to base.review.sha256))))
            val target = release.getValue("manifest").jsonObject
            require(AppSchemaManifestDigest.of(target.toString()) == sha)
            val previous = TowerJson.parseToJsonElement(base.manifest).jsonObject
            val kept = previous.getValue("tables").jsonObject
            val tables = target.getValue("tables").jsonObject
            require(target["version"] == JsonPrimitive(9) && tables.keys - kept.keys == setOf("agent_remote_events"))
            require(tables.entries.containsAll(kept.entries))
            require(target - "tables" - "version" == previous - "tables" - "version")
            val review = NStackSchemaReview(NStackSchemaKind.APPROVALS, 9, sha, base.review.version, base.review.sha256,
                listOf("agent_remote_events"), kept.keys.sorted(), emptySet(), emptySet(),
                channelPermissions = "The workspace owner reviews immutable proposals in Agents. Installing this table does not approve a proposal or run an agent. Proposal details are stored on NStack.")
            RoutinesSchema(review, target.toString(), base.manifest)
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
                },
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
