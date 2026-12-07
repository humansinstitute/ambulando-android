package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import studio.otherstuff.ambulando.core.transport.flexibleLong

/**
 * Local installation evidence is written when a connection is verified and is otherwise frozen. When the live installation is
 * exactly a newer bundled profile (the owner approved it here or on another device) and the backend still satisfies what that
 * profile requires, the evidence advances to it. Anything else, including a capability failure or an equal/older profile,
 * leaves the evidence untouched; this never approves, installs or downgrades anything.
 */
object CoreEvidenceRefresh {
    /** @return the evidence in force after the check: [advancedTo] (also passed to [persist]) or [current]. */
    suspend fun advance(
        current: JsonObject,
        installed: CoreAppPackage?,
        advancedTo: JsonObject,
        requireCapabilities: suspend (CoreAppPackage) -> Unit,
        persist: suspend (JsonObject) -> Unit,
    ): JsonObject {
        if (installed == null) return current
        if ((flexibleLong(current["manifest_version"]) ?: 0L) >= installed.version) return current
        try { requireCapabilities(installed) }
        catch (e: kotlin.coroutines.cancellation.CancellationException) { throw e }
        catch (e: Exception) { return current }
        persist(advancedTo)
        return advancedTo
    }
}
