package studio.otherstuff.ambulando.app.fips

import android.content.Context
import studio.otherstuff.ambulando.core.transport.*

/** An explicit, persisted per-origin choice. Failure never changes providers or transports. */
class FipsTransport(private val context: Context, identityNpub: () -> String? = { null }) : HttpTransport, EventStreamTransport, AutoCloseable {
    private val shared = SharedFipsTransport(context)
    private val bundled = SharedFipsTransport(context, bundled = true, identityNpub = identityNpub)
    private val preferences = context.getSharedPreferences("fips_routes", Context.MODE_PRIVATE)
    private val preferenceChanged = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, origin ->
        if (origin != null) releaseOrigin(origin)
    }
    init { preferences.registerOnSharedPreferenceChangeListener(preferenceChanged) }
    override fun close() { preferences.unregisterOnSharedPreferenceChangeListener(preferenceChanged); shared.close(); bundled.close() }
    private fun transport(url: String): SharedFipsTransport {
        val endpoint = FipsUrlPolicy.endpoint(url) ?: return shared
        return if (FipsRouteSelection.shared(context, endpoint.origin)) shared else bundled
    }
    override suspend fun send(request: HttpRequest) = transport(request.url).send(request)
    override suspend fun open(request: HttpRequest) = transport(request.url).open(request)
    fun selectConsentOrigin(origin: String) { shared.selectConsentOrigin(origin); bundled.selectConsentOrigin(origin) }
    fun releaseOrigin(origin: String) { shared.releaseOrigin(origin); bundled.releaseOrigin(origin) }
    fun releaseAll() { shared.releaseAll(); bundled.releaseAll(); studio.otherstuff.ambulando.app.fips.bundled.FipsSharedAccess.policy.revokeAll() }
}
object FipsRouteSelection {
    private fun preferences(context: Context) = context.getSharedPreferences("fips_routes", Context.MODE_PRIVATE)
    fun shared(context: Context, origin: String) = preferences(context).getBoolean(origin, false)
    fun preserveExisting(context: Context, origins: List<String>) {
        val saved = preferences(context)
        if (saved.getBoolean("legacy_shared_migrated", false)) return
        val edits = saved.edit()
        for (origin in origins) if (!saved.contains(origin) && runCatching { TowerOrigin(origin).isFips }.getOrDefault(false))
            edits.putBoolean(origin, true)
        edits.putBoolean("legacy_shared_migrated", true).commit()
    }
    fun select(context: Context, origin: String, shared: Boolean) {
        val canonical = TowerOrigin(origin)
        if (canonical.isFips) preferences(context).edit().putBoolean(canonical.toString(), shared).commit()
    }
}
