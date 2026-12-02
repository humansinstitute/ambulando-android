package studio.otherstuff.ambulando.app.integration

import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.appdata.*
import studio.otherstuff.ambulando.core.sample.*
import studio.otherstuff.ambulando.core.support.FakeAppDataTower
import studio.otherstuff.ambulando.core.transport.*
import java.net.URI

/** Device-only, ephemeral signed transport. Never forwards traffic to a real host. */
internal class GenericInboxFixture(val sources: SampleTower, private val signer: String, val fileSnapshots: Boolean = false) : HttpTransport {
    companion object {
        val draft3 = InboxProfiles.Identity("3", "835d0fa72e64f168213251594d6dfe12c0a6b0e94b7f4a9290cda34617adadbc")
        val fileSelection = SourceSnapshots.Selection("file_revisions", "3", draft3.checksum, "ambulando-file-revisions", 1,
            "04e5accc75afd9e7fcf88a8277ef3a3f97e0a2f5f0fc482d8f4e857c2d663b19")
        val draftInstallation = InboxInstallation(listOf(InboxProfiles.Pair(draft3, draft3)), listOf(fileSelection))
        const val TOMBSTONE_REVISION = 9007199254740993L
    }
    var snapshotsWithheld = false
    var childRevision = TOMBSTONE_REVISION
    var childDeleted = true
    val captures = java.util.concurrent.atomic.AtomicInteger()
    fun activity(file: JsonObject) = Math.addExact(file["row_version"]!!.jsonPrimitive.long, childRevision).toString()
    val data = FakeAppDataTower(SampleIds.STUDIO, SampleIds.APP, inboxProfile2 = true, origin = sources.origin.url, inboxIdentity = if (fileSnapshots) draft3 else InboxProfiles.profile2)
    val requests = java.util.concurrent.CopyOnWriteArrayList<HttpRequest>()
    val signatureFailures = java.util.concurrent.CopyOnWriteArrayList<String>()
    val typedWrites = java.util.concurrent.CopyOnWriteArrayList<String>()
    init {
        for (row in sources.work.viewStates()) {
            val type = ViewStateRecord.ResourceType.from(row.string("resource_type")) ?: continue
            if (type == ViewStateRecord.ResourceType.FILE) continue
            val resource = row.string("resource_id")!!
            data.seed("resource_view_states", AppDataCodecs.newViewStateKey(type, resource), buildJsonObject {
                for (name in listOf("resource_type", "resource_id", "scope_id", "channel_id")) put(name, row[name]!!)
                // Already read: actual navigation must still clear a later explicit unread override.
                put("viewed_activity_version", row["activity_version"]!!.jsonPrimitive.content)
                put("inbox_version", 0); put("inbox_dismissed_activity_version", JsonNull); put("inbox_unread_activity_version", JsonNull)
            })
        }
        if (fileSnapshots) for (file in sources.work.files()) {
            data.seed("file_resource_view_states", AppDataCodecs.newViewStateKey(ViewStateRecord.ResourceType.FILE, file.string("id")!!), buildJsonObject {
                put("resource_type", "file"); put("resource_id", file["id"]!!); put("scope_id", file["scope_id"]!!); put("channel_id", file["channel_id"]!!)
                put("viewed_activity_version", activity(file)); put("inbox_version", 0)
                put("inbox_dismissed_activity_version", JsonNull); put("inbox_unread_activity_version", JsonNull)
            })
        }
    }
    override suspend fun send(request: HttpRequest): HttpResponse {
        requests.add(request)
        val path = URI(request.url).path
        if (path == "/.well-known/nstack.json") {
            val original = sources.send(request)
            val descriptor = Json.parseToJsonElement(original.body.decodeToString()).jsonObject
            val services = descriptor["services"]!!.jsonArray.map { raw ->
                val service = raw.jsonObject
                if (service.string("kind") != "tower") raw else JsonObject(service + ("capabilities" to JsonArray((service["capabilities"] as? JsonArray ?: JsonArray(emptyList())) + JsonPrimitive("app-data.v5"))))
            }
            return HttpResponse(200, JsonObject(descriptor + ("services" to JsonArray(services))).toString().toByteArray())
        }
        if (path.startsWith("/api/v5/")) {
            val auth = sources.auth.verify(request)
            if (auth !is SampleAuth.Result.Valid || auth.npub != signer) {
                signatureFailures.add("invalid synthetic request signature")
                return HttpResponse(401, "{\"code\":\"unauthorized\"}".toByteArray())
            }
            if (fileSnapshots && path.endsWith("/sources/file_revisions/snapshot")) {
                if (snapshotsWithheld) return HttpResponse(409, "{\"code\":\"retention_incomplete\"}".toByteArray())
                check(request.header(AppDataApi.PROFILE_HEADER) == "3")
                val parent = Json.parseToJsonElement(request.body!!.decodeToString()).jsonObject.string("parent_id")
                val file = sources.work.files().singleOrNull { it.string("id") == parent }
                    ?: return HttpResponse(404, "{\"code\":\"unavailable\"}".toByteArray())
                captures.incrementAndGet()
                val body = buildJsonObject {
                    put("head", "fixture-head-$parent-$childRevision"); put("after", JsonNull); put("complete", true)
                    put("completeness", "complete_retained"); put("recovery", "full_recapture")
                    put("rows", buildJsonArray {
                        add(buildJsonObject { put("source_role", "parent"); put("source_id", parent); put("parent_id", parent); put("revision", file["row_version"]!!.jsonPrimitive.content); put("deleted", false) })
                        add(buildJsonObject { put("source_role", "child"); put("source_id", parent); put("parent_id", parent); put("revision", childRevision.toString()); put("deleted", childDeleted) })
                    })
                }
                return HttpResponse(200, body.toString().toByteArray())
            }
            return data.send(request)
        }
        if (path.contains("/resource-view-states") && request.method != "GET") {
            typedWrites.add(path)
            return HttpResponse(418, "{\"code\":\"typed_inbox_forbidden\"}".toByteArray())
        }
        return sources.send(request)
    }
    fun state(resource: String): JsonObject = data.rowsOf("resource_view_states").single { it.data.string("resource_id") == resource }.data
    fun fileState(resource: String): JsonObject = data.rowsOf("file_resource_view_states").single { it.data.string("resource_id") == resource }.data
    fun mutations(): List<HttpRequest> = requests.filter { URI(it.url).path.startsWith("/api/v5/") && it.url.contains("/rows/") && it.method != "GET" }
}
