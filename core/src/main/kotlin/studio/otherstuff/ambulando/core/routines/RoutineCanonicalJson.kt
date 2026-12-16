package studio.otherstuff.ambulando.core.routines

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import studio.otherstuff.ambulando.core.nostr.Sha256Hex
import studio.otherstuff.ambulando.core.transport.TowerJson

/**
 * Deterministic canonical JSON encoding shared across NStack (`nativeCanonicalJson`), Mac (`routineJSON`),
 * CLI, and Android for Routine v6 `definition_sha256`, `permissions_sha256`, and `result_sha256` verification.
 *
 * Keys are sorted lexicographically by UTF-16 code unit order; array order is preserved; forward slashes are
 * not escaped.
 */
object RoutineCanonicalJson {
    fun encode(element: JsonElement): String = buildString { appendCanonical(element) }

    fun encode(rawJson: String): String {
        val parsed = TowerJson.parseToJsonElement(rawJson)
        return encode(parsed)
    }

    fun sha256(element: JsonElement): String = Sha256Hex.of(encode(element).encodeToByteArray())

    fun parseObjectOrNull(rawJson: String?): JsonObject? {
        if (rawJson.isNullOrBlank()) return null
        return runCatching { TowerJson.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
    }

    private fun StringBuilder.appendCanonical(element: JsonElement) {
        when (element) {
            is JsonNull -> append("null")
            is JsonPrimitive -> {
                if (element.isString) appendQuoted(element.content)
                else append(element.content)
            }
            is JsonArray -> {
                append('[')
                element.forEachIndexed { index, item ->
                    if (index > 0) append(',')
                    appendCanonical(item)
                }
                append(']')
            }
            is JsonObject -> {
                append('{')
                element.entries.sortedBy { it.key }.forEachIndexed { index, (k, v) ->
                    if (index > 0) append(',')
                    appendQuoted(k)
                    append(':')
                    appendCanonical(v)
                }
                append('}')
            }
        }
    }

    private fun StringBuilder.appendQuoted(value: String) {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        append("\\u")
                        append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        append(ch)
                    }
                }
            }
        }
        append('"')
    }
}
