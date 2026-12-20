package studio.otherstuff.ambulando.core.crypto

import kotlinx.serialization.Serializable
import kotlinx.serialization.Required
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import studio.otherstuff.ambulando.core.browser.WebContentPolicy

internal const val APPS = "ambulando_apps_v1"
internal val appsJson = Json { encodeDefaults = true }

fun appAddress(input: String): String {
    val text = input.trim()
    require(WebContentPolicy.launchURL(text) != null && '\\' !in text)
    val url = text.toHttpUrl()
    val host = requireNotNull(java.net.URI(text).host)
    if (host.matches(Regex("[0-9.]+"))) require(host.split('.').size==4 && host.split('.').all { it.toIntOrNull() in 0..255 && it.toInt().toString()==it })
    val sensitive = Regex("token|pass(word)?|secret|signature|credential|api[_-]?key|^key$|^sig$|^auth$|^code$",RegexOption.IGNORE_CASE)
    require(url.queryParameterNames.none { sensitive.containsMatchIn(it) })
    require(!Regex("nsec1|token=|secret=|signature=|password=",RegexOption.IGNORE_CASE)
        .containsMatchIn(java.net.URLDecoder.decode(text,"UTF-8")))
    return url.toString()
}

private fun label(value: String) = value.isNotBlank() && value.none { it.code < 32 }

@Serializable
data class AppDefinition(
    val kind: String, val ref: String, val name: String, @Required val description: String = "",
    @Required val thumbnail_url: String? = null, @Required val version: String? = null, @Required val publisher: String? = null,
    @Required val permissions: List<String> = emptyList(), @Required val id: String = "$kind:$ref",
) {
    val editableDestination get() = kind == "web" || kind == "nsite"
    fun validate() {
        require(kind in setOf("web","nsite","builtin","file","napplet","wapp","github"))
        require(id == "$kind:$ref" && label(ref) && label(name))
        val uuid = "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"
        when (kind) {
            "builtin" -> require(ref in setOf("goals","workspace-report","daily-metrics"))
            "file" -> require(Regex("$uuid/$uuid").matches(ref))
            "napplet","wapp" -> require(Regex("$uuid/[a-zA-Z0-9._-]+").matches(ref))
        }
        if (editableDestination) require(appAddress(ref) == ref)
        thumbnail_url?.let { require(appAddress(it) == it) }
        require(listOfNotNull(version,publisher).all(::label))
        require(permissions.all(::label) && permissions.distinct() == permissions)
        if (kind == "github") {
            require(Regex("[a-z0-9][a-z0-9._-]*(/[a-z0-9][a-z0-9._-]*){2}").matches(ref))
            require(publisher == ref.substringBefore('/') && Regex("(0|[1-9][0-9]*)([.](0|[1-9][0-9]*)){2}").matches(version.orEmpty()))
        }
    }
}

@Serializable
data class AppEntry(
    val definition: AppDefinition, @Required val overrides: JsonObject = JsonObject(emptyMap()),
    @Required val state: String = "active", @Required val order: Long = 0,
) {
    val id get() = definition.id
    val name get() = overrides["name"]?.jsonPrimitive?.content ?: definition.name
    val description get() = overrides["description"]?.jsonPrimitive?.content ?: definition.description
    val thumbnail get() = if ("thumbnail_url" in overrides) overrides["thumbnail_url"]?.jsonPrimitive?.contentOrNull else definition.thumbnail_url
    val destination get() = overrides["destination"]?.jsonPrimitive?.content ?: definition.ref
    fun validate() {
        definition.validate()
        require(order in 0..9007199254740991L && state in setOf("active","archived","removed"))
        overrides.forEach { (k,v) ->
            if (k == "thumbnail_url" && v == JsonNull) return@forEach
            require(v is JsonPrimitive && v.isString)
            when (k) {
                "name" -> require(label(v.content))
                "description" -> Unit
                "destination" -> require(definition.editableDestination && appAddress(v.content) == v.content)
                "thumbnail_url" -> require(appAddress(v.content) == v.content)
                else -> throw IllegalArgumentException()
            }
        }
    }
}

data class AppMigration(val entries: List<AppEntry>, val review: List<AppEntry>)

fun migrateApps(current: List<AppEntry>, explicit: List<AppEntry>): AppMigration {
    val entries = current.associateByTo(linkedMapOf()) { it.id }
    val review = mutableListOf<AppEntry>()
    for ((id,group) in explicit.groupBy { it.id }) {
        val old = entries[id]
        if (old?.state == "removed") continue
        val candidate = old ?: group.first()
        if (group.any { it != candidate } || runCatching { candidate.validate() }.isFailure) review.addAll(group)
        else entries[id] = candidate
    }
    return AppMigration(entries.values.toList(),review)
}

/** Local decision for an exact version of a legacy listing. Its content never leaves the device. */
fun AppEntry.legacyFingerprint(): String =
    studio.otherstuff.ambulando.core.nostr.Sha256Hex.of(appsJson.encodeToString(this).toByteArray())

fun reviewLegacyApps(
    current: List<AppEntry>, explicit: List<AppEntry>, uncertain: List<AppEntry>, resolved: Set<String>,
): AppMigration {
    val known = current.associateBy { it.id }
    val pending = (explicit + uncertain).filter {
        known[it.id]?.state != "removed" && it.legacyFingerprint() !in resolved
    }
    val ambiguous = uncertain.mapTo(mutableSetOf()) { it.id }
    val (review, automatic) = pending.partition { it.id in ambiguous }
    val migration = migrateApps(current, automatic)
    return AppMigration(migration.entries, (migration.review + review.filter { it != known[it.id] }).distinct())
}
