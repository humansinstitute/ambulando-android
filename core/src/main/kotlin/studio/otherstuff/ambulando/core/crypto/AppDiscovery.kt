package studio.otherstuff.ambulando.core.crypto

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.transport.TowerAPI
import java.util.UUID

data class WorkspaceOffer(val id: String, val revision: Long, val definition: AppDefinition)
data class Offers(val available: List<WorkspaceOffer>, val curate: Boolean, val configured: Boolean)

class WorkspaceOffers(private val api: TowerAPI, private val workspace: String, private val app: String) {
    private val root = TowerAPI.base(workspace) + "/org-data"
    private val key = "ambulando_app_offers_v1"
    private val records = "/types/$key/records"
    private val schema = Json.parseToJsonElement("""{"key":"ambulando_app_offers_v1","label":"App offers","access":{"read":"members","write":"admins"},"fields":[{"key":"definition","label":"Definition","type":"text","required":true}]}""").jsonObject

    private suspend fun get(path: String, query: List<Pair<String,String>> = emptyList()) =
        Json.parseToJsonElement(api.client.request(path=root+path,appNpub=app,query=query).decodeToString()).jsonObject

    suspend fun load(): Offers {
        val catalogue = get("/catalogue")
        val matches = catalogue.getValue("types").jsonArray.map { it.jsonObject }.filter { it["key"] == JsonPrimitive(key) }
        val type = matches.singleOrNull()
        val caps = (type ?: catalogue).getValue("capabilities").jsonObject
        val curate = caps["write"] == JsonPrimitive(true) && caps["schema"] == JsonPrimitive(true)
        if (matches.isEmpty()) return Offers(emptyList(),curate,false)
        require(type != null && type["workspace_id"] == JsonPrimitive(workspace) && caps["read"] == JsonPrimitive(true))
        require(type["access"] == schema["access"] && type["fields"] == schema["fields"])
        val result = mutableListOf<WorkspaceOffer>()
        var cursor = ""
        do {
            val page = get(records, listOf("limit" to "100") + if (cursor.isEmpty()) emptyList() else listOf("cursor" to cursor))
            for (value in page.getValue("records").jsonArray) {
                val row = value.jsonObject
                require(row["workspace_id"] == JsonPrimitive(workspace) && row["type_key"] == JsonPrimitive(key))
                val raw = row.getValue("values").jsonObject.getValue("definition").jsonPrimitive
                require(raw.isString && raw.content.length <= 10000)
                val definition = Json.decodeFromString<AppDefinition>(raw.content)
                definition.validate()
                val id = row.getValue("id").jsonPrimitive.content
                require(UUID.fromString(id).toString() == id && result.none { it.definition.id == definition.id })
                result.add(WorkspaceOffer(id,row.getValue("revision").jsonPrimitive.long,definition))
            }
            if (!page.getValue("has_more").jsonPrimitive.boolean) break
            val next = page.getValue("next_cursor").jsonPrimitive.content
            require(next > cursor && next == result.last().id)
            cursor = next
        } while (true)
        return Offers(result,curate,true)
    }

    suspend fun change(previous: WorkspaceOffer?, replacement: AppDefinition?) {
        val guard = studio.otherstuff.ambulando.core.wsenc.EncryptedWorkspaceGuard
        require(guard.isResolved(api.client.origin.url,workspace) && !guard.isEncrypted(api.client.origin.url,workspace))
        val current = load()
        require(current.curate && (previous == null || previous in current.available))
        val body = buildJsonObject {
            previous?.let { put("expected_revision",it.revision) }
            replacement?.let {
                it.validate()
                val raw = appsJson.encodeToString(it)
                require(raw.length <= 10000)
                putJsonObject("values") { put("definition",raw) }
            }
        }
        if (!current.configured && replacement != null) {
            api.client.request("POST","$root/types",appNpub=app,jsonBody=schema.toString().toByteArray())
            require(load().let { it.configured && it.curate })
        }
        val method = when { replacement == null -> "DELETE"; previous == null -> "POST"; else -> "PATCH" }
        require(previous != null || replacement != null)
        api.client.request(method,root+records+(previous?.let { "/${it.id}" } ?: ""),appNpub=app,jsonBody=body.toString().toByteArray())
    }
}

@Serializable
data class AppRelease(val definition: AppDefinition, val commit: String, val path: String, val sha256: String, val platforms: List<String>) {
    val url get() = "https://raw.githubusercontent.com/" + definition.ref.substringBeforeLast('/') + "/$commit/$path"
    fun verify(bytes: ByteArray): String {
        require(definition.permissions.isEmpty() && path.endsWith(".html"))
        require(bytes.size in 1..524288 && Sha256Hex.of(bytes) == sha256)
        val html=bytes.decodeToString(throwOnInvalidSequence=true)
        require('\u0000' !in html && Regex("""(?is)<!doctype html>\s*<html>.*</html>\s*""").matches(html))
        val allowed=Regex("^(/?)(html|head|title|body|main|section|article|p|h[1-6]|strong|em|ul|ol|li|div|span|pre|code|br|hr)>",RegexOption.IGNORE_CASE)
        val stack=ArrayDeque<String>()
        html.drop(15).splitToSequence('<').drop(1).forEach {
            val match=requireNotNull(allowed.find(it))
            val tag=match.groupValues[2].lowercase()
            if (match.groupValues[1]=="/") require(stack.removeLastOrNull()==tag)
            else if (tag!="br" && tag!="hr") stack.addLast(tag)
        }
        require(stack.isEmpty())
        return html
    }
}

@Serializable
private data class Directory(val schema: Int, val releases: List<AppRelease>)

fun approvedApps(bytes: ByteArray, pin: String): List<AppRelease> {
    require(Sha256Hex.of(bytes) == pin)
    val doc = Json.decodeFromString<Directory>(bytes.decodeToString(throwOnInvalidSequence=true))
    require(doc.schema == 1 && doc.releases.distinctBy { it.definition.id to it.definition.version }.size == doc.releases.size)
    doc.releases.forEach {
        it.definition.validate()
        require(it.definition.kind == "github" && it.commit.matches(Regex("[a-f0-9]{40}")) && it.sha256.matches(Regex("[a-f0-9]{64}")))
        require(it.path.split('/').all { part -> part.matches(Regex("[A-Za-z0-9_-][A-Za-z0-9_.-]*")) })
        require(it.platforms.none(String::isBlank))
    }
    return doc.releases.filter { "android" in it.platforms }
}

/** Share only source metadata. Personal WApp identifiers and private aliases/packages are owner-bound. */
fun AppDefinition.canOffer(workspace: String, verifiedWorkspaceSource: Boolean, approved: List<AppRelease>): Boolean =
    when (kind) {
        "builtin" -> true
        "web" -> !java.net.URI(ref).host.lowercase().trimEnd('.').endsWith(".ambulando")
        "github" -> approved.any { it.definition == this } && permissions.isEmpty()
        "file", "napplet" -> ref.startsWith("$workspace/") && verifiedWorkspaceSource
        else -> false
    }
