package studio.otherstuff.ambulando.app

import android.media.MediaDataSource
import android.media.MediaPlayer
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.*
import studio.otherstuff.ambulando.core.appdata.WorkspaceTransfers
import studio.otherstuff.ambulando.core.appdata.TransferWindow
import studio.otherstuff.ambulando.core.transport.FileRecord
import java.io.IOException

private class PlaybackSource(private val window:TransferWindow):MediaDataSource() {
    private val lifetime=Job()
    override fun getSize()=window.size
    @Synchronized override fun readAt(position:Long,buffer:ByteArray,offset:Int,size:Int):Int =
        try { runBlocking(lifetime+Dispatchers.IO) { window.read(position,buffer,offset,size) } }
        catch(_:Exception) { throw IOException("Media unavailable") }
    override fun close()=lifetime.cancel()
}

@Composable internal fun TransferPlayback(client:WorkspaceTransfers,file:FileRecord) {
    var open by remember(client,file) { mutableStateOf(false) }
    if(!open) {
        TextButton(onClick={open=true}) { Text("Stream media") }
        return
    }
    key(client,file) {
        val player=remember { MediaPlayer() }
        var source by remember { mutableStateOf<PlaybackSource?>(null) }
        var ready by remember { mutableStateOf(false) }
        var failed by remember { mutableStateOf(false) }
        var playing by remember { mutableStateOf(false) }
        var position by remember { mutableFloatStateOf(0f) }
        var dragging by remember { mutableStateOf(false) }
        DisposableEffect(player) {
            onDispose { source?.close(); player.release() }
        }
        LaunchedEffect(player) {
            try {
                val stream=PlaybackSource(withContext(Dispatchers.IO) { client.media(file) })
                source=stream
                player.setOnErrorListener { _,_,_ -> failed=true; true }
                player.setOnPreparedListener { ready=true; it.start(); playing=true }
                player.setOnCompletionListener { playing=false }
                player.setDataSource(stream)
                player.prepareAsync()
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) { failed=true }
        }
        LaunchedEffect(ready,playing,failed) {
            while(ready && playing && !failed) {
                if(!dragging) position=player.currentPosition.toFloat()/player.duration.coerceAtLeast(1)
                delay(400)
            }
        }
        Column {
            if(file.contentType?.startsWith("video/")==true) AndroidView(factory={ context ->
                SurfaceView(context).apply {
                    holder.addCallback(object:SurfaceHolder.Callback {
                        override fun surfaceCreated(holder:SurfaceHolder) { if(open) player.setDisplay(holder) }
                        override fun surfaceChanged(holder:SurfaceHolder,format:Int,width:Int,height:Int) {}
                        override fun surfaceDestroyed(holder:SurfaceHolder) { runCatching { player.setDisplay(null) } }
                    })
                }
            },modifier=Modifier.fillMaxWidth().aspectRatio(16f/9))
            when {
                failed -> Text("Playback unavailable. Check access and connection.")
                !ready -> Text("Opening media…")
                else -> {
                    Slider(position,{dragging=true;position=it},onValueChangeFinished={
                        player.seekTo((player.duration*position).toInt())
                        dragging=false
                    })
                    TextButton(onClick={
                        if(playing) player.pause() else player.start()
                        playing=!playing
                    }) { Text(if(playing) "Pause" else "Play") }
                }
            }
            TextButton(onClick={open=false}) { Text("Close player") }
        }
    }
}
