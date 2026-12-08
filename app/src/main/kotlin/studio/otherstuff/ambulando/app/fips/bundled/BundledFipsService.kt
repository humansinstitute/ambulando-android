package studio.otherstuff.ambulando.app.fips.bundled

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.ParcelFileDescriptor
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import studio.otherstuff.ambulando.app.MainActivity
import studio.otherstuff.ambulando.app.R

/** App-only mesh routes. Never binds the process or captures other apps' traffic. */
class BundledFipsService : VpnService() {
    private val worker = Executors.newSingleThreadExecutor()
    private val fence = FipsStartFence()
    private var tun: ParcelFileDescriptor? = null
    @Volatile private var stopped = false
    override fun onCreate() {
        super.onCreate()
        FipsDiagnostics.record(FipsDiagnostics.Stage.SERVICE_CREATE)
        status = "Starting FIPS…"
        startForeground(7931, notification("Starting FIPS…"))
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        FipsDiagnostics.record(FipsDiagnostics.Stage.START_REQUEST)
        if (intent?.action == "stop") fence.invalidate { FipsSharedRuntime.stop() }
        worker.execute {
            if (intent?.action == "stop") shutdown() else try { start() }
            catch (_: Throwable) { FipsDiagnostics.record(FipsDiagnostics.Stage.START_FAILED); status = "FIPS could not start. Check your internet connection and retry."; shutdown() }
        }
        return START_NOT_STICKY
    }
    private fun start() {
        if (stopped || !fence.active()) return
        if (tun != null) {
            if (FipsSharedRuntime.refresh() != null) return
            FipsSharedRuntime.stop()
            FipsNative.nativeStop()
            tun?.close(); tun = null
        }
        val cm = getSystemService(ConnectivityManager::class.java)
        fun usable(n: android.net.Network) = cm.getNetworkCapabilities(n)?.let {
            it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        } == true
        val underlay = cm.activeNetwork?.takeIf(::usable)
            ?: cm.allNetworks.filter(::usable).sortedByDescending {
                cm.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
            }.firstOrNull() ?: run { FipsDiagnostics.record(FipsDiagnostics.Stage.UNDERLAY_MISSING); error("No internet underlay") }
        val capabilities = cm.getNetworkCapabilities(underlay)
        FipsDiagnostics.record(when {
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> FipsDiagnostics.Stage.UNDERLAY_WIFI
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> FipsDiagnostics.Stage.UNDERLAY_CELLULAR
            else -> FipsDiagnostics.Stage.UNDERLAY_OTHER
        })
        val directory = File(noBackupFilesDir, "fips").apply { mkdirs() }
        val meta = JSONObject(FipsNative.nativePrepare(File(directory, "fips.machine.key").path, File(directory, "control.sock").path, this, underlay.networkHandle))
        check(fence.active())
        val ipv6 = meta.getString("ipv6")
        val started = JSONObject(FipsNative.nativeStartNode())
        check(started.optBoolean("ok"))
        val sockets = started.getJSONArray("transportSockets")
        check(sockets.length() > 0)
        for (i in 0 until sockets.length()) {
            val socketFd = sockets.getJSONObject(i).getInt("fd")
            val protected = protect(socketFd)
            FipsDiagnostics.record(if (protected) FipsDiagnostics.Stage.LISTENER_PROTECT_OK else FipsDiagnostics.Stage.LISTENER_PROTECT_FAILED)
            check(protected)
            // Bind the actual kernel socket to the selected physical network;
            // duplicating the descriptor does not transfer native ownership.
            ParcelFileDescriptor.fromFd(socketFd).use { underlay.bindSocket(it.fileDescriptor) }
            FipsDiagnostics.record(FipsDiagnostics.Stage.LISTENER_BIND_OK)
        }
        val descriptor = Builder().setSession("Ambulando FIPS").addAllowedApplication(packageName)
            .addAddress(ipv6, 128).addRoute("fd00::", 8)
            // Peer lookup uses the private resolver directly. Public DNS and IPv4
            // stay on Android's ordinary network, including its Private DNS policy.
            .allowFamily(android.system.OsConstants.AF_INET)
            .setUnderlyingNetworks(arrayOf(underlay)).setMtu(1280).setBlocking(true).establish()
            ?: error("VPN permission unavailable")
        FipsDiagnostics.record(FipsDiagnostics.Stage.TUN_ESTABLISHED)
        tun = descriptor
        check(fence.active())
        val fd = ParcelFileDescriptor.dup(descriptor.fileDescriptor).detachFd()
        check(JSONObject(FipsNative.nativeRunNode(fd, underlay.networkHandle)).optString("state") == "running")
        check(fence.publish {
            FipsDiagnostics.record(FipsDiagnostics.Stage.NODE_RUNNING)
            FipsSharedRuntime.start(this, ipv6, underlay)
            status = "FIPS transport started. NStack access still requires endpoint approval and service verification."
            getSystemService(NotificationManager::class.java).notify(7931, notification("FIPS active for Ambulando"))
        })
    }
    /** Called synchronously before each native STUN/punch socket sends a packet. */
    @androidx.annotation.Keep
    fun prepareTransportSocket(fd: Int, networkHandle: Long): Boolean = runCatching {
        FipsDiagnostics.record(FipsDiagnostics.Stage.TRAVERSAL_SOCKET_REQUEST)
        check(!stopped && fence.active() && networkHandle != 0L)
        val protected = protect(fd)
        FipsDiagnostics.record(if (protected) FipsDiagnostics.Stage.TRAVERSAL_PROTECT_OK else FipsDiagnostics.Stage.TRAVERSAL_PROTECT_FAILED)
        check(protected)
        try {
            ParcelFileDescriptor.fromFd(fd).use {
                android.net.Network.fromNetworkHandle(networkHandle).bindSocket(it.fileDescriptor)
            }
            FipsDiagnostics.record(FipsDiagnostics.Stage.TRAVERSAL_BIND_OK)
        } catch (error: Exception) {
            FipsDiagnostics.record(FipsDiagnostics.Stage.TRAVERSAL_BIND_FAILED)
            throw error
        }
        (!stopped && fence.active()).also {
            FipsDiagnostics.record(if (it) FipsDiagnostics.Stage.TRAVERSAL_SOCKET_OK else FipsDiagnostics.Stage.TRAVERSAL_SOCKET_REFUSED)
        }
    }.getOrElse { FipsDiagnostics.record(FipsDiagnostics.Stage.TRAVERSAL_SOCKET_REFUSED); false }

    private fun shutdown() {
        fence.invalidate { FipsSharedRuntime.stop() }
        if (stopped) return
        stopped = true
        FipsDiagnostics.record(FipsDiagnostics.Stage.STOPPED)
        if (!status.contains("revoked") && !status.contains("could not start")) status = "Bundled FIPS is stopped."
        runCatching { FipsNative.nativeStop() }
        runCatching { tun?.close() }; tun = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
    override fun onRevoke() {
        FipsDiagnostics.record(FipsDiagnostics.Stage.VPN_REVOKED)
        fence.invalidate { FipsSharedRuntime.stop() }
        status = "FIPS VPN permission was revoked. Start again to reconnect."
        worker.execute { shutdown() }
        super.onRevoke()
    }
    override fun onDestroy() {
        fence.invalidate { FipsSharedRuntime.stop() }
        worker.execute { shutdown() }
        worker.shutdown()
        super.onDestroy()
    }
    private fun notification(detail: String): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("bundled_fips", "FIPS connection", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, BundledFipsService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "bundled_fips").setContentTitle("Ambulando FIPS")
            .setContentText(detail).setSmallIcon(R.drawable.ic_notification).setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop FIPS", stop).build()).setOngoing(true).build()
    }
    companion object {
        @Volatile var status: String = "Bundled FIPS is stopped."; private set
        internal fun isStarting(): Boolean = status == "Starting FIPS…"
    }
}
