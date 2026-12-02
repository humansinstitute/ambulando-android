package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.coroutines.CancellationException
import studio.otherstuff.ambulando.core.transport.TowerAPI
import studio.otherstuff.ambulando.core.transport.parseJsonObjectOrNull
import studio.otherstuff.ambulando.core.transport.string
import studio.otherstuff.ambulando.core.workspaces.WorkspaceBoundary
import java.util.concurrent.atomic.AtomicReference

/** Where a runtime keeps the last resolved routes, so a restart while offline does not forget a generic workspace. */
interface AppDataRouteStore {
    suspend fun load(): String?
    suspend fun save(value: String)
}

/**
 * Per-boundary, per-family capability negotiation. A family is [AppDataRoute.GENERIC] only when
 *
 * 1. this Tower's public descriptor advertises App Data v5 ([CAPABILITY]) - so a Tower that does not (Home) is never sent
 *    a v5 request, not even a probe; and
 * 2. `GET .../capabilities` for this identity, workspace and application reports the family's table bound active and verified,
 *    actor-keyed and owner-only (404 `not_installed` means typed).
 *
 * Typed is only ever a definite answer on first contact (no capability on a readable descriptor, `not_installed`, a valid manifest
 * without the family's table). A family that was generic is never returned to typed: refusal, removal, drift or an unverified
 * binding make it [AppDataRoute.HELD]. A transport failure keeps whatever was known; with nothing known the runtime's write gate waits. Every lookup also checks the workspace and application against this runtime's boundary, so a capability
 * resolved for one workspace can never route another's requests.
 */
class AppDataCapabilities(
    val boundary: WorkspaceBoundary,
    private val store: AppDataRouteStore? = null,
    private val now: () -> Long = System::currentTimeMillis,
    private val ttlMillis: Long = 10 * 60_000,
) {
    /** Why a family is on its route; for diagnostics and tests, never for control flow. */
    data class Decision(val route: AppDataRoute, val reason: String)

    private data class State(val decisions: Map<AppDataFamily, Decision>, val resolvedAt: Long, val loaded: Boolean)

    private val state = AtomicReference(State(emptyMap(), 0, false))

    /** The route for [family] in this workspace and application; typed unless both match the boundary and it resolved generic. */
    fun route(family: AppDataFamily, workspaceId: String, appNpub: String): AppDataRoute {
        if (!workspaceId.equals(boundary.workspaceId, ignoreCase = true) || appNpub != boundary.appNpub) return AppDataRoute.TYPED
        return state.get().decisions[family]?.route ?: AppDataRoute.TYPED
    }

    fun decision(family: AppDataFamily): Decision? = state.get().decisions[family]

    /** Forget everything (identity change, disconnect): the next lookup is typed until a resolve succeeds. */
    fun reset() { state.set(State(emptyMap(), 0, false)) }

    /** Loads the persisted routes once, so an offline start keeps using the route the workspace last resolved to. */
    suspend fun restore() {
        val saved = store?.load() ?: return
        if (state.get().loaded) return
        val parsed = parse(saved) ?: return
        state.updateAndGet { if (it.loaded || it.decisions.isNotEmpty()) it else State(parsed, 0, true) }
    }

    /**
     * Resolves the routes for this boundary. Does nothing while the previous resolution is fresh unless [force]. Never
     * throws for an ordinary failure; a cancellation propagates.
     */
    suspend fun resolve(api: TowerAPI, force: Boolean = false) {
        restore()
        val current = state.get()
        if (!force && current.decisions.isNotEmpty() && current.resolvedAt != 0L && now() - current.resolvedAt < ttlMillis) return
        val previous = current.decisions
        val advertised = try {
            api.descriptor().tower?.capabilities?.contains(CAPABILITY) == true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Offline, unreadable, malformed or rejected (TowerError.Descriptor): says nothing about this workspace's families.
            // Only a successfully parsed descriptor without the capability is a definite "not advertised".
            return unresolved(previous)
        }
        val next = LinkedHashMap<AppDataFamily, Decision>()
        if (!advertised) {
            // A readable descriptor without the capability is definite: typed on first contact (Home), but a family that was
            // generic is held, never returned to typed.
            for (family in AppDataFamily.entries) next[family] = typedOrHeld(family, previous, "not advertised")
        } else {
            val status = try {
                AppDataApi(api.client, boundary.workspaceId, boundary.appNpub).capabilities()
            } catch (e: CancellationException) {
                throw e
            } catch (e: AppDataError.Http) {
                // 429, 5xx (503 is transient or unsafe configuration, never "not installed"), 401/403 and the neutral 404
                // `unavailable` are not a statement that the workspace has no generic families. First contact: unresolved
                // (writes wait). Known routes: a generic family is held on a refusal, kept on a transient failure.
                val refusal = e.failure.kind == FailureKind.UNAVAILABLE || e.failure.kind == FailureKind.DENIED
                if (previous.isEmpty()) throw AppDataError.Unresolved
                if (!refusal) return
                for (family in AppDataFamily.entries) next[family] = held(family, previous, "refused (${e.failure.status})")
                return commit(next)
            } catch (_: AppDataError.Malformed) {
                return unresolved(previous)
            } catch (_: Exception) {
                return unresolved(previous) // Offline: keep what is known.
            }
            for (family in AppDataFamily.entries) next[family] = decide(family, status, previous)
        }
        commit(next)
    }

    private suspend fun commit(next: Map<AppDataFamily, Decision>) {
        state.set(State(next, now(), true))
        store?.let { runCatching { it.save(serialize(next)) } }
    }

    /**
     * Resolution could not complete. With an earlier answer that answer stays; with none, throws so the runtime keeps its
     * write gate closed instead of sending personal writes through the typed route on a guess.
     */
    private fun unresolved(previous: Map<AppDataFamily, Decision>) {
        if (previous.isEmpty()) throw AppDataError.Unresolved
    }

    private fun wasGeneric(family: AppDataFamily, previous: Map<AppDataFamily, Decision>) =
        previous[family]?.route.let { it == AppDataRoute.GENERIC || it == AppDataRoute.HELD }

    /** A family that is (or was) generic is held; anything else keeps what it had. Never turns generic into typed. */
    private fun held(family: AppDataFamily, previous: Map<AppDataFamily, Decision>, reason: String): Decision =
        if (wasGeneric(family, previous)) Decision(AppDataRoute.HELD, reason) else previous[family] ?: Decision(AppDataRoute.TYPED, reason)

    /** A definite "not generic here": typed for a family that never was generic, held for one that was. */
    private fun typedOrHeld(family: AppDataFamily, previous: Map<AppDataFamily, Decision>, reason: String): Decision =
        if (wasGeneric(family, previous)) Decision(AppDataRoute.HELD, reason) else Decision(AppDataRoute.TYPED, reason)

    /**
     * One family. Typed only when the server definitely says so: no approved manifest (`not_installed`) or a valid manifest
     * that does not contain the family's table. A table that is present but not active, not verified or differently shaped is
     * drift and holds the family; a family that was generic is never returned to typed.
     */
    private fun decide(family: AppDataFamily, status: AppDataServerCapabilities?, previous: Map<AppDataFamily, Decision>): Decision {
        status ?: return typedOrHeld(family, previous, "not installed")
        val table = status.tables[family.table] ?: return typedOrHeld(family, previous, "table not in manifest")
        return when {
            !table.usable -> Decision(AppDataRoute.HELD, "binding ${table.bindingState}${if (table.bindingVerified) "" else " (unverified)"}")
            table.keyScope != "actor" || table.policyMode != "owner_only" -> Decision(AppDataRoute.HELD, "table shape differs (${table.keyScope}/${table.policyMode})")
            else -> Decision(AppDataRoute.GENERIC, "manifest ${status.manifestVersion}")
        }
    }

    companion object {
        /** The `services[kind=tower].capabilities` entry a Tower adds when it serves App Data v5. */
        const val CAPABILITY = "app-data.v5"

        internal fun serialize(decisions: Map<AppDataFamily, Decision>): String =
            JsonObject(decisions.entries.associate { (f, d) -> f.wire to JsonPrimitive(d.route.name) }).toString()

        /** Read-only cache routing for offline UI holds; never establishes write authority. */
        fun persistedRoute(text: String?, family: AppDataFamily): AppDataRoute? = text?.let { parse(it)?.get(family)?.route }

        internal fun parse(text: String): Map<AppDataFamily, Decision>? {
            val o: JsonObject = parseJsonObjectOrNull(text.toByteArray()) ?: return null
            val out = LinkedHashMap<AppDataFamily, Decision>()
            for (family in AppDataFamily.entries) {
                val route = AppDataRoute.entries.firstOrNull { it.name == o.string(family.wire) } ?: continue
                out[family] = Decision(route, "last resolved")
            }
            return out.takeIf { it.isNotEmpty() }
        }
    }
}
