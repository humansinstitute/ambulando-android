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
        startForeground(7931, notification("Starting FIPS…"))
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") fence.invalidate { FipsSharedRuntime.stop() }
        worker.execute {
            if (intent?.action == "stop") shutdown() else try { start() }
            catch (_: Throwable) { status = "FIPS could not start. Check your internet connection and retry."; shutdown() }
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
        val underlay = cm.allNetworks.firstOrNull { n -> cm.getNetworkCapabilities(n)?.let {
            it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        } == true } ?: error("No internet underlay")
        val directory = File(noBackupFilesDir, "fips").apply { mkdirs() }
        val meta = JSONObject(FipsNative.nativePrepare(File(directory, "fips.machine.key").path, File(directory, "control.sock").path))
        check(fence.active())
        val ipv6 = meta.getString("ipv6")
        val descriptor = Builder().setSession("Ambulando FIPS").addAllowedApplication(packageName)
            .addAddress(ipv6, 128).addAddress("10.1.1.2", 32)
            .addRoute("fd00::", 8).addRoute("10.1.1.1", 32).addDnsServer("10.1.1.1")
            .setUnderlyingNetworks(arrayOf(underlay)).setMtu(1280).setBlocking(true).establish()
            ?: error("VPN permission unavailable")
        tun = descriptor
        check(fence.active())
        val started = JSONObject(FipsNative.nativeStartNode())
        check(started.optBoolean("ok"))
        val sockets = started.getJSONArray("transportSockets")
        check(sockets.length() > 0)
        for (i in 0 until sockets.length()) check(protect(sockets.getJSONObject(i).getInt("fd")))
        val fd = ParcelFileDescriptor.dup(descriptor.fileDescriptor).detachFd()
        check(JSONObject(FipsNative.nativeRunNode(fd, underlay.networkHandle)).optString("state") == "running")
        check(fence.publish {
            FipsSharedRuntime.start(this, ipv6, underlay)
            status = "Bundled FIPS running. Confirm the exact host to approve access."
            getSystemService(NotificationManager::class.java).notify(7931, notification("FIPS active for Ambulando"))
        })
    }
    private fun shutdown() {
        fence.invalidate { FipsSharedRuntime.stop() }
        if (stopped) return
        stopped = true
        runCatching { FipsNative.nativeStop() }
        runCatching { tun?.close() }; tun = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
    override fun onRevoke() {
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
    companion object { @Volatile var status: String = "Bundled FIPS is stopped."; private set }
}
