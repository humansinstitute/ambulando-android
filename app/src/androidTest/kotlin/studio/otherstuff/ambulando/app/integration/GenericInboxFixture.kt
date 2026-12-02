package studio.otherstuff.ambulando.app.integration

import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.appdata.*
import studio.otherstuff.ambulando.core.sample.*
import studio.otherstuff.ambulando.core.support.FakeAppDataTower
import studio.otherstuff.ambulando.core.transport.*
import java.net.URI

/** Device-only, ephemeral signed transport. Never forwards traffic to a real host. */
internal class GenericInboxFixture(val sources: SampleTower, private val signer: String) : HttpTransport {
    val data = FakeAppDataTower(SampleIds.STUDIO, SampleIds.APP, inboxProfile2 = true, origin = sources.origin.url)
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
