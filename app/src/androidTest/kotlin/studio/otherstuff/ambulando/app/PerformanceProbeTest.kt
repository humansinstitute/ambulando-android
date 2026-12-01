package studio.otherstuff.ambulando.app

import android.content.Intent
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import android.view.FrameMetrics
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Window
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.app.ui.shell.AppSection
import studio.otherstuff.ambulando.core.sample.SampleIds
import studio.otherstuff.ambulando.core.store.messageCount
import studio.otherstuff.ambulando.core.store.upsertMessages
import studio.otherstuff.ambulando.core.store.upsertThreads
import studio.otherstuff.ambulando.core.transport.MessageRecord
import studio.otherstuff.ambulando.core.transport.ThreadRecord
import java.util.Collections
import java.util.UUID

/**
 * Repeatable device measurement of four interactions on disposable sample data: cached thread opening, channel switching,
 * scrolling a long rich thread, and typing while a sync burst writes to the store. Frame durations come from the window's
 * FrameMetrics; open/switch times are wall time until the first row is in the semantics tree (polled, so ±1 frame).
 * Results are logged under the `PerfProbe` tag. Runs only with the instrumentation argument `perfProbe=true`.
 */
@RunWith(AndroidJUnit4::class)
class PerformanceProbeTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val repeats = 5

    private class Frames(window: Window) {
        val totals: MutableList<Double> = Collections.synchronizedList(ArrayList())
        private val thread = android.os.HandlerThread("perf-frames").apply { start() }
        private val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            if (metrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 0L) totals.add(metrics.getMetric(FrameMetrics.TOTAL_DURATION) / 1e6)
        }
        init { window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper)) }
        fun stop(window: Window) { window.removeOnFrameMetricsAvailableListener(listener); thread.quitSafely() }
    }

    private fun summary(values: List<Double>): String {
        if (values.isEmpty()) return "n=0"
        val s = values.sorted()
        fun p(q: Double) = s[((s.size - 1) * q).toInt()]
        return "n=${s.size} p50=${"%.1f".format(p(0.5))} p90=${"%.1f".format(p(0.9))} p99=${"%.1f".format(p(0.99))} max=${"%.1f".format(s.last())} " +
            "over16ms=${s.count { it > 16.7 }} over33ms=${s.count { it > 33.4 }}"
    }

    private fun imageId(i: Int) = UUID.nameUUIDFromBytes("perf-image-$i".toByteArray()).toString()

    private fun rich(i: Int) = (if (i % 7 == 0) "Screenshot $i\n\n![screenshot $i](storage://${imageId(i)})\n\n" else "") + when (i % 4) {
        0 -> "## Release note $i\nThis update covers **sync**, _drafts_ and `pending sends`. See [the plan](https://example.com/$i).\n- keep reading position\n- keep reactions\n- [x] verified offline"
        1 -> "> Quoted context $i from the earlier discussion.\n\nReply with a table:\n\n| Area | State |\n| --- | --- |\n| Chat | ok |\n| Docs | review |"
        2 -> "```kotlin\nfun probe$i(x: Int) = x * $i\nval list = listOf(1, 2, 3)\n```\nFollowing the code, a paragraph with **bold** text and a [link](https://example.com)."
        else -> "Plain reply $i with a longer sentence that wraps over two or three lines on a phone so the layout is realistic for a busy thread."
    }

    private fun swipe(fromY: Float, toY: Float, x: Float, durationMs: Long) {
        val automation = instrumentation.uiAutomation
        val down = SystemClock.uptimeMillis()
        fun event(action: Int, t: Long, y: Float) = MotionEvent.obtain(down, t, action, x, y, 0).also { it.source = android.view.InputDevice.SOURCE_TOUCHSCREEN }
        automation.injectInputEvent(event(MotionEvent.ACTION_DOWN, down, fromY), true)
        val steps = (durationMs / 8).toInt().coerceAtLeast(2)
        for (i in 1..steps) {
            SystemClock.sleep(8)
            automation.injectInputEvent(event(MotionEvent.ACTION_MOVE, SystemClock.uptimeMillis(), fromY + (toY - fromY) * i / steps), true)
        }
        automation.injectInputEvent(event(MotionEvent.ACTION_UP, SystemClock.uptimeMillis(), toY), true)
    }

    @Test fun measureInteractions() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("perfProbe") == "true")
        val label = InstrumentationRegistry.getArguments().getString("perfLabel") ?: "run"
        val context = instrumentation.targetContext
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)
            .putExtra(AppEnvironment.SAMPLE_EXTRA, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)).use { scenario ->
            val app = context.applicationContext as AmbulandoApplication
            compose.waitUntil(30_000) { app.activeModel?.workspaces?.any { it.id == SampleIds.STUDIO } == true }
            val model = app.activeModel!!
            compose.runOnIdle { model.entries.forEach { model.setWorkspaceEnabled(it, true) } }
            compose.waitUntil(30_000) { model.enabledEntries.size == 2 && model.enabledEntries.all { it.runtime?.canSend == true } }
            compose.runOnIdle { model.selectWorkspace(model.workspaces.first { it.id == SampleIds.STUDIO }) }
            compose.waitUntil(30_000) { model.channels.any { it.id == SampleIds.GENERAL } }
            compose.runOnIdle { model.refresh(force = true) }
            compose.waitUntil(30_000) { runBlocking { model.store.reader.messageCount(model.workspace!!.id) > 0 } }
            val w = model.workspace!!.id
            val me = model.connection!!.signerNpub
            val channel = SampleIds.GENERAL
            val other = SampleIds.DESIGN
            val thread = UUID.nameUUIDFromBytes("perf-thread".toByteArray()).toString()
            val root = UUID.nameUUIDFromBytes("perf-root".toByteArray()).toString()
            model.sampleTower!!.offline = true
            runBlocking {
                model.store.writer.upsertThreads(w, listOf(ThreadRecord(w, thread, channel, root, "Performance probe thread", updatedAt = "2026-11-30T23:59:59Z", raw = buildJsonObject { put("id", thread) })))
                model.store.writer.upsertMessages((0 until 300).map { n ->
                    val id = if (n == 0) root else UUID.nameUUIDFromBytes("perf-message-$n".toByteArray()).toString()
                    val at = "2026-11-30T%02d:%02d:%02dZ".format(20 + n / 3600, (n / 60) % 60, n % 60)
                    val body = if (n == 0) "Performance probe thread" else rich(n)
                    MessageRecord(w, id, channel, thread, root, body, if (n % 3 == 0) me else "synthetic-peer-${n % 5}",
                        senderLabel = if (n % 3 == 0) "Sample Explorer" else "Synthetic Colleague ${n % 5}", createdAt = at, updatedAt = at, rowVersion = 1,
                        raw = buildJsonObject { put("id", id); put("body", body) })
                })
            }
            // Stored images for every seventh message: one 1600x1200 PNG written under each object id in the file cache.
            val png = run {
                val bitmap = android.graphics.Bitmap.createBitmap(1600, 1200, android.graphics.Bitmap.Config.ARGB_8888)
                val canvas = android.graphics.Canvas(bitmap)
                val paint = android.graphics.Paint()
                for (band in 0 until 24) { paint.color = android.graphics.Color.rgb(band * 10, 120, 255 - band * 10); canvas.drawRect(0f, band * 50f, 1600f, band * 50f + 50f, paint) }
                java.io.ByteArrayOutputStream().also { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it); bitmap.recycle() }.toByteArray()
            }
            val fileCache = model.fileCache()
            for (n in 1 until 300) if (n % 7 == 0) fileCache.storeAttachment(w, imageId(n), png)
            val window = run { var win: Window? = null; scenario.onActivity { win = it.window }; win!! }
            val rowTag = "chat.inbox.row.$thread"
            fun firstMessageShown() = compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher("message row") {
                it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.TestTag)?.startsWith("chat.message.") == true
            }).fetchSemanticsNodes().isNotEmpty()

            // 1. Cached thread opening: Chat list row tap → first message row present.
            compose.runOnIdle { model.selectContext(SampleIds.SCOPE_AMBULANDO, channel); model.section = AppSection.CHAT }
            compose.waitUntil(30_000) { compose.onAllNodesWithTag("chat.inbox.rows").fetchSemanticsNodes().isNotEmpty() }
            val opens = ArrayList<Double>()
            repeat(repeats + 1) { pass ->
                compose.onNodeWithTag("chat.inbox.rows").performScrollToNode(hasTestTag(rowTag))
                compose.waitForIdle()
                val began = SystemClock.elapsedRealtimeNanos()
                compose.onNodeWithTag(rowTag).performClick()
                compose.waitUntil(15_000) { firstMessageShown() }
                val ms = (SystemClock.elapsedRealtimeNanos() - began) / 1e6
                if (pass > 0) opens += ms // the first open warms code paths
                compose.waitForIdle()
                androidx.test.espresso.Espresso.pressBack()
                compose.waitUntil(15_000) { compose.onAllNodesWithTag("chat.inbox.rows").fetchSemanticsNodes().isNotEmpty() }
            }
            Log.i("PerfProbe", "$label cachedThreadOpenMs ${summary(opens)} samples=${opens.map { "%.0f".format(it) }}")

            // 2. Channel switching inside Chat: context change → that channel's conversation list present.
            val switches = ArrayList<Double>()
            repeat(repeats * 2 + 1) { pass ->
                val target = if (pass % 2 == 0) other else channel
                val began = SystemClock.elapsedRealtimeNanos()
                compose.runOnIdle { model.selectContext(SampleIds.SCOPE_AMBULANDO, target) }
                compose.waitUntil(15_000) { model.context.channelId == target && compose.onAllNodesWithTag("chat.inbox.rows").fetchSemanticsNodes().isNotEmpty() }
                compose.waitForIdle()
                val ms = (SystemClock.elapsedRealtimeNanos() - began) / 1e6
                if (pass > 0) switches += ms
            }
            Log.i("PerfProbe", "$label channelSwitchMs ${summary(switches)} samples=${switches.map { "%.0f".format(it) }}")

            // 3. Long rich thread scrolling: load 300 messages, then fling up and down with real-time touch input.
            compose.runOnIdle { model.selectContext(SampleIds.SCOPE_AMBULANDO, channel) }
            compose.waitUntil(15_000) { compose.onAllNodesWithTag(rowTag).fetchSemanticsNodes().isNotEmpty() || runCatching { compose.onNodeWithTag("chat.inbox.rows").performScrollToNode(hasTestTag(rowTag)) }.isSuccess }
            compose.onNodeWithTag(rowTag).performClick()
            compose.waitUntil(15_000) { firstMessageShown() }
            repeat(6) {
                if (compose.onAllNodesWithTag("chat.loadEarlier").fetchSemanticsNodes().isNotEmpty()) {
                    compose.onNodeWithTag("chat.messages").performScrollToNode(hasTestTag("chat.loadEarlier"))
                    compose.onNodeWithTag("chat.loadEarlier").performClick()
                    compose.waitForIdle()
                }
            }
            compose.onNodeWithTag("chat.messages").performScrollToNode(hasTestTag("chat.message.${UUID.nameUUIDFromBytes("perf-message-299".toByteArray())}"))
            compose.waitForIdle()
            val bounds = compose.onNodeWithTag("chat.messages").fetchSemanticsNode().boundsInWindow
            val x = bounds.center.x; val top = bounds.top + bounds.height * 0.2f; val bottom = bounds.top + bounds.height * 0.8f
            val scrollFrames = Frames(window)
            repeat(12) { swipe(top, bottom, x, 120); SystemClock.sleep(350) }
            repeat(12) { swipe(bottom, top, x, 120); SystemClock.sleep(350) }
            SystemClock.sleep(500)
            scrollFrames.stop(window)
            Log.i("PerfProbe", "$label richScrollFrameMs ${summary(scrollFrames.totals.toList())}")

            // 4. Typing: first with no sync activity (the control), then while another channel receives 25 messages every 100 ms.
            compose.onNodeWithTag("chat.composer").performClick()
            compose.waitForIdle()
            // Per keystroke: inject one key, then wait until the composer's text shows it (polled, so ±1 frame).
            fun composerLength() = compose.onNodeWithTag("chat.composer").fetchSemanticsNode().config
                .getOrNull(androidx.compose.ui.semantics.SemanticsProperties.EditableText)?.text?.length ?: 0
            fun type(text: String): Triple<List<Double>, Double, List<Double>> {
                val frames = Frames(window)
                val latencies = ArrayList<Double>()
                val began = SystemClock.elapsedRealtimeNanos()
                for (ch in text) {
                    val events = android.view.KeyCharacterMap.load(android.view.KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(charArrayOf(ch)) ?: continue
                    val expected = composerLength() + 1
                    val sent = SystemClock.elapsedRealtimeNanos()
                    for (e in events) instrumentation.uiAutomation.injectInputEvent(KeyEvent.changeTimeRepeat(e, SystemClock.uptimeMillis(), 0), false)
                    compose.waitUntil(10_000) { composerLength() >= expected }
                    latencies += (SystemClock.elapsedRealtimeNanos() - sent) / 1e6
                    SystemClock.sleep(40)
                }
                val ms = (SystemClock.elapsedRealtimeNanos() - began) / 1e6
                frames.stop(window)
                return Triple(frames.totals.toList(), ms, latencies)
            }
            val quiet = "typing with no sync activity is the control for the burst "
            val (quietFrames, quietMs, quietKeys) = type(quiet)
            Log.i("PerfProbe", "$label typingQuiet frameMs ${summary(quietFrames)} totalMs=${"%.0f".format(quietMs)}")
            Log.i("PerfProbe", "$label keyLatencyQuietMs ${summary(quietKeys)}")
            val burstScope = CoroutineScope(Dispatchers.Default)
            var burstBatches = 0
            val burst = burstScope.launch {
                var round = 0
                while (isActive) {
                    model.store.writer.upsertMessages((0 until 25).map { i ->
                        val id = UUID.nameUUIDFromBytes("perf-burst-$label-$round-$i".toByteArray()).toString()
                        val at = "2026-12-01T00:%02d:%02dZ".format((round / 60) % 60, round % 60)
                        MessageRecord(w, id, other, null, null, "Burst $round/$i", "synthetic-peer-1", createdAt = at, updatedAt = at, rowVersion = 1, raw = buildJsonObject { put("id", id) })
                    })
                    round++; burstBatches = round
                    delay(100)
                }
            }
            SystemClock.sleep(300)
            val text = "typing while sync bursts arrive keeps every key responsive ok"
            val (typingFrames, typedMs, burstKeys) = type(text)
            burst.cancel()
            Log.i("PerfProbe", "$label typingDuringBurst frameMs ${summary(typingFrames)} totalMs=${"%.0f".format(typedMs)} burstBatches=$burstBatches")
            Log.i("PerfProbe", "$label keyLatencyBurstMs ${summary(burstKeys)}")
        }
    }
}
