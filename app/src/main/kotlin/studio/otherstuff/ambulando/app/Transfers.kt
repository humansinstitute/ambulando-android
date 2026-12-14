package studio.otherstuff.ambulando.app

import android.content.Context
import studio.otherstuff.ambulando.core.store.*
import studio.otherstuff.ambulando.core.chat.ComposerUpload
import studio.otherstuff.ambulando.app.ui.work.WriteStatusLine
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import studio.otherstuff.ambulando.core.appdata.TransferPanel

internal fun configureTransfers(context: Context, boundary: String, panel: TransferPanel) {
    val prefs=context.getSharedPreferences("transfers-$boundary",Context.MODE_PRIVATE)
    val network=context.getSystemService(ConnectivityManager::class.java)
    panel.started={ studio.otherstuff.ambulando.app.background.MultipartWorker.schedule(context.applicationContext,boundary) }
    panel.wifiOnly.value=prefs.getBoolean("wifi",false)
    panel.saveWifi={ prefs.edit().putBoolean("wifi",it).apply() }
    panel.onWifi={ network?.getNetworkCapabilities(network.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)==true }
    panel.paused={ prefs.getBoolean("pause-$it",false) }
    panel.savePause={ id,paused ->
        val edit=prefs.edit()
        if(paused) edit.putBoolean("pause-$id",true) else edit.remove("pause-$id")
        edit.apply()
    }
}

private fun progressLabel(bytes:Long,total:Long,speed:Long):String {
    fun mb(n:Long)="%.1f".format(n/1048576.0)
    return "${mb(bytes)} / ${mb(total)} MiB" +
        if(speed>0) " · ${mb(speed)} MiB/s · ${(total-bytes+speed-1)/speed}s left" else ""
}

@Composable internal fun TransferIndicator(model:AppModel, settings:Boolean=false) {
    val runtime=model.active ?: return
    val panel=runtime.largeTransfers?.panel ?: return
    val rows by panel.rows.collectAsState()
    val wifi by panel.wifiOnly.collectAsState()
    var open by remember(panel) { mutableStateOf(false) }
    val uploads by runtime.uploads.items.collectAsState()
    val writes by remember(runtime) {
        runtime.store.liveQuery({ it.table==StoreTable.WRITES && (it.workspaceId==null || it.workspaceId==runtime.workspace.id) }) {
            runtime.store.reader.workspaceWrites(runtime.connection.id,runtime.workspace.id)
                .filter { it.kind==WriteKind.FILE_UPLOAD && it.string("transfer_sha256")!=null }
        }
    }.collectAsState(emptyList())
    val pending=writes.filter { it.id !in rows }
    val chat=uploads.filter { it.id !in rows && it.sizeBytes>8_388_608 && it.markdown==null }
    val count=rows.size+pending.size+chat.size
    if(count==0 && !settings && !open) return
    val actions=rememberWriteActions(model)
    val summary=progressLabel(rows.values.sumOf { it.confirmed },rows.values.sumOf { it.total },rows.values.sumOf { it.speed })
    TextButton(onClick={open=true}) { Text(if(settings) "Transfers" else if(rows.isEmpty()) "Transfers ($count)" else "Transfers ($count) · $summary") }
    if(open) AlertDialog(onDismissRequest={open=false},title={Text("Transfers")},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Row { Checkbox(wifi,{panel.wifiOnly.value=it;panel.saveWifi(it)}); Text("Wi-Fi only for large transfers") }
            if(count==0) Text("No active transfers") else if(rows.isNotEmpty()) Text(summary)
            pending.forEach { item ->
                Text(item.string("display_name") ?: "File")
                WriteStatusLine(item,"Upload",actions)
            }
            chat.forEach { item ->
                Text(item.filename+" · "+uploadPhase(item.phase))
                Row {
                    if(item.retryable && item.phase is ComposerUpload.Phase.Failed) {
                        TextButton(onClick={runtime.uploads.retry(item.id)}) { Text("Retry") }
                    }
                    TextButton(onClick={runtime.uploads.remove(item.id)}) { Text("Cancel") }
                }
            }
            rows.forEach { (id,row) ->
                Text(row.name,style=MaterialTheme.typography.titleSmall)
                LinearProgressIndicator(progress={row.confirmed.toFloat()/row.total},modifier=Modifier.fillMaxWidth())
                Text(row.phase+" · "+progressLabel(row.confirmed,row.total,row.speed))
                Row {
                    val action=if(panel.paused(id)) "Resume" else "Pause"
                    TextButton(onClick={panel.command(id,action)}) { Text(action) }
                    TextButton(onClick={panel.command(id,"Cancel")}) { Text("Cancel") }
                }
            }
        }
    },confirmButton={TextButton(onClick={open=false}) {Text("Done")}})
}
