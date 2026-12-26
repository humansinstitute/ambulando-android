package studio.otherstuff.ambulando.app.web

import android.webkit.WebView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SandboxedHtmlTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun quickDataUsesDocumentPort() {
        val context = instrumentation.targetContext
        val store = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader,
            arrayOf(QuickDataBridge.Store::class.java)) { _, method, args ->
            check(method.name == "get" && args.single() == "title")
            org.json.JSONObject().put("version", 1).put("data", "Cover")
        } as QuickDataBridge.Store
        fun script(name: String) = context.assets.open(name).bufferedReader().use { it.readText() }
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val port = QuickDataPort(QuickDataBridge(store, "alice"), executor, { executor.shutdownNow() },
            script("quick-data-bootstrap.js"), script("quick-data.js"))
        val html = """<script>window.ambulando.data.get("title").then(v => document.title = v)
            .catch(e => document.title = e.message)</script>"""
        lateinit var view: WebView
        instrumentation.runOnMainSync { view = createSandboxedHtmlView(context, html, quickData = port).getOrThrow() }
        try {
            var title = ""
            val end = System.currentTimeMillis() + 17000
            while (System.currentTimeMillis() < end && title != "Cover") {
                instrumentation.runOnMainSync { title = view.title.orEmpty() }
                Thread.sleep(100)
            }
            assertEquals("Cover", title)
        } finally {
            instrumentation.runOnMainSync { port.close(); view.destroy() }
        }
    }

    @Test fun artefactScriptRunsButCannotFetchOrSign() {
        val html = """
            <p id="x">artefact</p>
            <script>
              const nostr = typeof window.nostr;
              fetch('https://example.com/').then(() => { document.title = 'ran|reached|' + nostr; })
                .catch(() => { document.title = 'ran|blocked|' + nostr; });
            </script>
        """.trimIndent()
        lateinit var view: WebView
        instrumentation.runOnMainSync { view = createSandboxedHtmlView(instrumentation.targetContext, html).getOrThrow() }
        var title = ""
        val end = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < end && !title.startsWith("ran|")) {
            instrumentation.runOnMainSync { title = view.title.orEmpty() }
            Thread.sleep(100)
        }
        assertEquals("ran|blocked|undefined", title)
        instrumentation.runOnMainSync { view.destroy() }
    }
}
