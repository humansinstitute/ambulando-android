package studio.otherstuff.ambulando.app.fips.bundled

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONObject
import studio.otherstuff.ambulando.app.BuildConfig

/** Bounded categorical records only. Callers cannot supply strings or identifiers. */
internal object FipsDiagnostics {
    enum class Stage { SERVICE_CREATE, START_REQUEST, UNDERLAY_WIFI, UNDERLAY_CELLULAR, UNDERLAY_OTHER,
        UNDERLAY_MISSING, LISTENER_PROTECT_OK, LISTENER_PROTECT_FAILED, LISTENER_BIND_OK,
        TRAVERSAL_SOCKET_REQUEST, TRAVERSAL_PROTECT_OK, TRAVERSAL_PROTECT_FAILED, TRAVERSAL_BIND_OK, TRAVERSAL_BIND_FAILED, TRAVERSAL_SOCKET_OK, TRAVERSAL_SOCKET_REFUSED,
        TUN_ESTABLISHED, NODE_RUNNING, START_FAILED, STOPPED, VPN_REVOKED,
        DISCOVERY_REQUEST, DISCOVERY_SCHEDULED, DISCOVERY_REJECTED, MESH_AUTHENTICATED, MESH_TIMEOUT }
    private val counters = mutableMapOf<Stage, Long>()
    private val events = ArrayDeque<Pair<Long, Stage>>()
    private val started = android.os.SystemClock.elapsedRealtime()
    @Synchronized fun record(stage: Stage) {
        counters[stage] = (counters[stage] ?: 0L).let { if (it == Long.MAX_VALUE) it else it + 1 }
        if (events.size == 96) events.removeFirst()
        events.addLast((android.os.SystemClock.elapsedRealtime() - started) to stage)
    }
    @Synchronized fun local(): JSONObject = JSONObject().apply {
        put("counters", JSONObject().apply { counters.forEach { (stage, n) -> put(stage.name, n) } })
        put("recentStages", org.json.JSONArray().apply { events.forEach { (ms, stage) -> put(JSONObject().put("elapsedMs", ms).put("stage", stage.name)) } })
    }
    fun report(context: Context, shared: Boolean): String {
        val native = runCatching { JSONObject(FipsNative.nativeDiagnostics()) }.getOrElse {
            JSONObject().put("state", "native_unavailable")
        }
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm.activeNetwork?.let(cm::getNetworkCapabilities)
        return JSONObject().apply {
            put("schema", "ambulando-fips-diagnostics-v1")
            put("versionCode", BuildConfig.VERSION_CODE); put("versionName", BuildConfig.VERSION_NAME)
            put("debuggable", context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0)
            put("signingCertificateSha256", runCatching {
                val info = context.packageManager.getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES)
                val certificate = info.signingInfo?.apkContentsSigners?.singleOrNull()?.toByteArray()
                certificate?.let { bytes -> java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) } }
            }.getOrNull() ?: "unavailable")
            put("androidApi", android.os.Build.VERSION.SDK_INT)
            put("route", if (shared) "shared_nostr_browser" else "bundled")
            put("activeNetworkIsVpn", caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ?: JSONObject.NULL)
            put("android", local()); put("native", native)
            put("privacy", "No keys, tokens, content, addresses, workspace or peer identifiers. Process-local bounded observations; export after Verify fails, before stopping FIPS.")
        }.toString(2)
    }
    fun share(context: Context, report: String) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "Ambulando FIPS diagnostics")
            .putExtra(Intent.EXTRA_TEXT, report)
        context.startActivity(Intent.createChooser(send, "Export FIPS diagnostics").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
