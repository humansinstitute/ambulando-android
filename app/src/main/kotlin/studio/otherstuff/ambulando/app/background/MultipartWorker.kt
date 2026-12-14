package studio.otherstuff.ambulando.app.background

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.work.*
import kotlinx.coroutines.*
import studio.otherstuff.ambulando.app.AmbulandoApplication
import studio.otherstuff.ambulando.app.R

/** Holds a data-sync foreground window around the originating runtime's existing write gate.
 * A cold process has no interactive signer. Its durable queue resumes on the next unlock. */
class MultipartWorker(context:Context,params:WorkerParameters):CoroutineWorker(context,params) {
    override suspend fun doWork():Result {
        val model=(applicationContext as? AmbulandoApplication)?.activeModel ?: return Result.success()
        if(model.environment.isSample) return Result.success()
        val boundary=inputData.getString("boundary") ?: return Result.failure()
        val runtime=model.runtimeMap[boundary] ?: return Result.success()
        val panel=runtime.largeTransfers?.panel ?: return Result.success()
        if(panel.rows.value.isEmpty()) return Result.success()
        val manager=applicationContext.getSystemService(NotificationManager::class.java)
        val channel="large-transfers"
        manager.createNotificationChannel(NotificationChannel(channel,"Transfers",NotificationManager.IMPORTANCE_LOW))
        val notificationId=boundary.hashCode().and(0x3fffffff)+100
        var last=-1
        while(model.runtimeMap[boundary]===runtime) {
            val rows=panel.rows.value.values
            if(rows.isEmpty()) break
            if(rows.all { it.phase=="Paused" || it.phase=="Waiting for Wi-Fi" }) return Result.retry()
            val percent=(100L*rows.sumOf { it.confirmed }/rows.sumOf { it.total }.coerceAtLeast(1)).toInt()
            if(percent!=last) {
                val notification=NotificationCompat.Builder(applicationContext,channel)
                    .setSmallIcon(R.drawable.ic_notification).setContentTitle("Ambulando transfers")
                    .setOnlyAlertOnce(true).setOngoing(true).setProgress(100,percent,false)
                    .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).build()
                try {
                    setForeground(ForegroundInfo(notificationId,notification,ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC))
                } catch(_:IllegalStateException) { return Result.retry() }
                last=percent
            }
            delay(1500)
        }
        return Result.success()
    }

    companion object {
        fun schedule(context:Context,boundary:String) {
            val work=OneTimeWorkRequestBuilder<MultipartWorker>()
                .setInputData(workDataOf("boundary" to boundary))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("transfers-$boundary",ExistingWorkPolicy.KEEP,work)
        }
    }
}
