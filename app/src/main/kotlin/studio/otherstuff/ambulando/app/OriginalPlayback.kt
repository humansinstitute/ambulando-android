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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay

/** Private original bytes never pass through an intent, WebView, shareable path or third-party decoder. */
internal class OriginalSource(private val data: ByteArray) : MediaDataSource() {
    override fun getSize() = data.size.toLong()
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (size == 0) return 0
        if (position < 0 || position >= data.size) return -1
        val first = position.toInt()
        val count = minOf(size, data.size - first)
        data.copyInto(buffer, offset, first, first + count)
        return count
    }
    override fun close() = Unit
}

private fun timestamp(ms: Int) = "%d:%02d".format(ms / 60000, ms / 1000 % 60)

@Composable internal fun OriginalPlayback(data: ByteArray, onStarted: () -> Unit = {}, onFailed: () -> Unit = {}, close: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val player = remember { MediaPlayer() }
    var failed by remember { mutableStateOf(false) }
    var prepared by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    var position by remember { mutableFloatStateOf(0f) }
    var duration by remember { mutableIntStateOf(0) }
    var dragging by remember { mutableStateOf(false) }
    var ratio by remember { mutableFloatStateOf(16f / 9) }
    var screenHolder by remember { mutableStateOf<SurfaceHolder?>(null) }
    var started by remember { mutableStateOf(false) }
    fun pause() {
        if (prepared && playing && !failed) runCatching { player.pause() }
        playing = false
    }
    DisposableEffect(player, lifecycle) {
        val observer = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_PAUSE) pause() }
        lifecycle.addObserver(observer)
        player.setOnErrorListener { _, _, _ -> failed = true; playing = false; onFailed(); true }
        player.setOnCompletionListener { playing = false; position = duration.toFloat() }
        player.setOnPreparedListener {
            prepared = true
            duration = it.duration.coerceAtLeast(1)
            if (it.videoHeight > 0 && it.videoWidth > 0) ratio = it.videoWidth.toFloat() / it.videoHeight
        }
        runCatching {
            player.setDataSource(OriginalSource(data))
            player.prepareAsync()
        }.onFailure { failed = true; onFailed() }
        onDispose {
            lifecycle.removeObserver(observer)
            player.release()
        }
    }
    LaunchedEffect(screenHolder, prepared, failed) {
        if (!failed && prepared && screenHolder != null && !started && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            started = true
            player.start()
            onStarted()
            playing = true
        }
    }
    LaunchedEffect(playing) {
        while (playing && !failed) {
            if (!dragging) position = player.currentPosition.toFloat()
            delay(250)
        }
    }
    if (failed) Text("This video cannot be played on this device.")
    else {
        AndroidView(factory = { context ->
            SurfaceView(context).apply {
                this.holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(h: SurfaceHolder) {
                        player.setDisplay(h)
                        screenHolder = h
                    }
                    override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
                    override fun surfaceDestroyed(h: SurfaceHolder) {
                        runCatching { player.setDisplay(null) }
                        screenHolder = null
                    }
                })
            }
        }, modifier = Modifier.fillMaxWidth().aspectRatio(ratio))
        if (prepared) {
            Slider(position, { dragging = true; position = it }, valueRange = 0f..duration.toFloat(),
                onValueChangeFinished = {
                    player.seekTo(position.toLong(), MediaPlayer.SEEK_CLOSEST)
                    dragging = false
                })
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Button(onClick = {
                    if (playing) pause() else {
                        if (position >= duration) player.seekTo(0)
                        player.start()
                        playing = true
                    }
                }) { Text(if (playing) "Pause" else "Play") }
                Text(timestamp(position.toInt()) + " / " + timestamp(duration))
            }
        } else Text("Opening video…")
    }
    TextButton(onClick = close) { Text("Close player") }
}
