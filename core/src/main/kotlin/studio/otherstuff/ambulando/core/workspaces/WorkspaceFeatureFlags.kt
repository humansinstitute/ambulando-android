package studio.otherstuff.ambulando.core.workspaces

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import studio.otherstuff.ambulando.core.transport.WorkspaceRecord
import studio.otherstuff.ambulando.core.transport.obj

/**
 * Per-workspace feature flags, kept where the web keeps them: the workspace's `metadata.feature_flags` object
 * (sol `workspace-feature-flags.js`). A flag is on only when it is exactly `true`; anything else, or no record, is off.
 */
object WorkspaceFeatureFlags {
    /** Shows the Canvas card on Deck. Off until a workspace admin turns it on. */
    const val CANVAS = "canvas"

    fun flags(metadata: JsonObject?): JsonObject = metadata?.obj("feature_flags") ?: JsonObject(emptyMap())

    fun isEnabled(metadata: JsonObject?, flag: String): Boolean = (flags(metadata)[flag] as? JsonPrimitive)?.let { !it.isString && it.booleanOrNull == true } == true

    /** [metadata] with [flag] set, every other metadata key and flag kept. */
    fun with(metadata: JsonObject?, flag: String, enabled: Boolean): JsonObject {
        val current: Map<String, JsonElement> = metadata ?: emptyMap()
        return JsonObject(current + ("feature_flags" to JsonObject(flags(metadata) + (flag to JsonPrimitive(enabled)))))
    }
}

/** The workspace's `metadata` as Tower sent it, if any. */
val WorkspaceRecord.metadata: JsonObject? get() = raw.obj("metadata")

fun WorkspaceRecord.featureEnabled(flag: String): Boolean = WorkspaceFeatureFlags.isEnabled(metadata, flag)
