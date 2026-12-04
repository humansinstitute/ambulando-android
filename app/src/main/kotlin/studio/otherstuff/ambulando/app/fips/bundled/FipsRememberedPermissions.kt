package studio.otherstuff.ambulando.app.fips.bundled

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Permission to mint a fresh live lease, never a saved Network, grant, key or signing permission. */
internal class FipsRememberedPermissions(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("fips_endpoint_permissions", Context.MODE_PRIVATE)
    data class Permission(val packageName: String, val certificate: String, val identityNpub: String,
                          val endpoint: String, val peerNpub: String, val purpose: String = "nstack") {
        fun matches(caller: FipsSharedCaller, target: FipsSharedEndpoint) =
            packageName == caller.packageName && certificate == caller.certificate && identityNpub == caller.identityNpub &&
                endpoint == target.endpoint && peerNpub == target.peerNpub && purpose == "nstack"
    }
    @Synchronized fun all(): List<Permission> = runCatching {
        val array = JSONArray(preferences.getString("permissions", "[]"))
        (0 until array.length()).map { index -> array.getJSONObject(index).let {
            Permission(it.getString("package"), it.getString("certificate"), it.getString("identity"),
                it.getString("endpoint"), it.getString("peer"), it.getString("purpose"))
        } }.filter {
            it.purpose == "nstack" && Regex("[a-f0-9]{64}").matches(it.certificate) &&
                validIdentity(it.identityNpub) &&
                runCatching { FipsSharedEndpoint.parse(it.endpoint, it.peerNpub) }.isSuccess
        }
    }.getOrDefault(emptyList())
    fun allows(caller: FipsSharedCaller, endpoint: FipsSharedEndpoint) = all().any { it.matches(caller, endpoint) }
    @Synchronized fun remember(caller: FipsSharedCaller, endpoint: FipsSharedEndpoint) {
        require(validIdentity(caller.identityNpub))
        require(Regex("[a-f0-9]{64}").matches(caller.certificate))
        val permission = Permission(caller.packageName, caller.certificate, caller.identityNpub, endpoint.endpoint, endpoint.peerNpub)
        save((all().filterNot { it == permission } + permission).takeLast(64))
    }
    @Synchronized fun revoke(permission: Permission) { save(all().filterNot { it == permission }) }
    private fun validIdentity(npub: String) = runCatching { FipsSharedEndpoint.parse("http://$npub.fips:1", npub) }.isSuccess
    private fun save(values: List<Permission>) {
        val array = JSONArray()
        values.forEach { p -> array.put(JSONObject().put("package", p.packageName).put("certificate", p.certificate)
            .put("identity", p.identityNpub).put("endpoint", p.endpoint).put("peer", p.peerNpub).put("purpose", p.purpose)) }
        check(preferences.edit().putString("permissions", array.toString()).commit()) { "Could not save endpoint permission" }
    }
}
