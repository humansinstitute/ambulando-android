package studio.otherstuff.ambulando.app.browser

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.junit4.createComposeRule
import studio.otherstuff.ambulando.app.ui.theme.AmbulandoTheme
import studio.otherstuff.ambulando.app.InstalledSite
import studio.otherstuff.ambulando.core.browser.*

class PrivateIsolationTest {
    @get:Rule val compose = createComposeRule()
    private val device = InstrumentationRegistry.getInstrumentation()
    private fun await(condition: () -> Boolean) {
        repeat(200) {
            var done = false
            device.runOnMainSync { done = condition() }
            if (done) return
            Thread.sleep(50)
        }
        error("Timed out waiting for private page")
    }

    @Test fun largeConsentCanReachLastTag() {
        val site = SiteManifest(1,"Garden","garden.ambulando",emptyList())
        val context = NIP07Context(UUID.randomUUID(),1,"https://garden.ambulando",site)
        val event = studio.otherstuff.ambulando.core.nostr.NostrEventTemplate(
            1,List(2000) { listOf("t",it.toString()) },"a".repeat(256 * 1024))
        val prompt = NIP07Prompt(UUID.randomUUID(),context,NIP07Prompt.Kind.Sign(event),null)
        compose.setContent { AmbulandoTheme { NostrApprovalSheet(prompt) {} } }
        compose.waitUntil(10000) {
            runCatching { compose.onNodeWithTag("nostr.content").fetchSemanticsNode() }.isSuccess
        }
        compose.onNodeWithText("Content").assertExists()
        compose.onNodeWithText("Tags (2000)").assertDoesNotExist()
        compose.onNodeWithTag("nostr.content").performScrollToIndex(1 + 256)
        compose.onNodeWithText("Tags (2000)").assertExists()
        compose.onNodeWithText("""["t","0"]""").assertExists()
        compose.onNodeWithText("""["t","1999"]""").assertDoesNotExist()
        compose.onNodeWithTag("nostr.content").performScrollToIndex(1 + 256 + 2000)
        compose.onNodeWithText("""["t","1999"]""").assertExists()
        compose.onNodeWithTag("nostr.always").assertDoesNotExist()
    }

    @Test fun persistentProfilesConsentAndRevocation() {
        val context = device.targetContext
        val root = File(context.cacheDir,UUID.randomUUID().toString()).apply { mkdirs() }
        val archive = File(root,"fixture.zip")
        ZipOutputStream(archive.outputStream()).use {
            it.putNextEntry(ZipEntry("nsite.json"))
            it.write("""{"version":1,"name":"Garden","alias":"garden.ambulando","origins":[]}""".toByteArray())
            it.closeEntry()
            it.putNextEntry(ZipEntry("index.html"))
            it.write("""<script>
                document.title=localStorage.getItem('value') || 'empty';
                localStorage.setItem('value','saved');
            </script>""".toByteArray())
            it.closeEntry()
        }
        val site = InstalledSite(root.name,"same","channel",null,1,siteHash(archive.readBytes()),archive.length(),
            SiteManifest(1,"Garden","garden.ambulando",emptyList()))
        val other = site.copy(boundary = root.name+"2")
        archive.copyTo(site.archive(root))
        archive.copyTo(other.archive(root))
        val saved = NIP07Grant("https://garden.ambulando", "01".repeat(32), "encrypt", site.approvalScope)
        val unrelated = saved.copy(scope = other.approvalScope)
        lateinit var browser: BrowserModel
        device.runOnMainSync {
            browser = BrowserModel(context)
            browser.configure(false,emptyMap(),{"01".repeat(32)},{error("No signing")},NIP07SitePersistence {},
                grants = setOf(saved, unrelated))
        }
        fun open(item: InstalledSite, title: String) {
            device.runOnMainSync {
                browser.updateSites(listOf(item),root)
                browser.launchSite(item)
            }
            await { browser.selected?.title == title }
        }
        fun js(script: String) = device.runOnMainSync { browser.selected!!.webView.evaluateJavascript(script,null) }
        try {
            open(site,"empty")
            js("fetch('https://example.org/').catch(()=>document.title='blocked')")
            await { browser.selected?.title == "blocked" }
            js("""(()=>{const a=document.createElement('a');
                a.href=URL.createObjectURL(new Blob(['backup']));
                a.download='backup.txt';a.click();URL.revokeObjectURL(a.href)})()""")
            await { browser.download != null }
            device.runOnMainSync {
                val download = requireNotNull(browser.download)
                assertEquals("backup",download.file!!.readText())
                browser.cancelFileRequests()
            }
            compose.setContent { AmbulandoTheme { BrowserScreen(browser) } }
            compose.onNodeWithText("Remembered encrypt").assertDoesNotExist()
            compose.onNodeWithTag("nostr.revoke").assertDoesNotExist()
            compose.onNodeWithTag("browser.menu").performClick()
            compose.onNodeWithText("Revoke permissions").performScrollTo().performClick()
            await { browser.operationGrants == setOf(unrelated) }
            js("""(()=>{const input=document.createElement('input');input.type='file';
                document.body.appendChild(input);document.onclick=e=>{
                  if(e.target!==input) input.click()
                };document.title='ready'})()""")
            await { browser.selected?.title == "ready" }
            fun tapPage() = compose.onNodeWithTag("browser.page").performTouchInput { click() }
            tapPage()
            await { browser.fileSelection != null }
            compose.onNodeWithText("Choose files once").assertExists()
            compose.onNodeWithText("Cancel").performClick()
            await { browser.fileSelection == null }
            tapPage()
            await { browser.fileSelection != null }
            compose.onNodeWithText("Choose files once").performClick()
            compose.waitUntil(10000) {
                device.uiAutomation.rootInActiveWindow?.packageName?.toString()?.contains("documentsui") == true
            }
            device.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            await { browser.fileSelection == null }
            js("document.title=String(confirm('Proceed?'))")
            await { browser.dialog != null }
            device.runOnMainSync {
                assertEquals("https://garden.ambulando",browser.dialog!!.origin)
                browser.dialog!!.reply(false)
                browser.dialog = null
            }
            await { browser.selected?.title == "false" }
            js("nostr.getPublicKey().catch(()=>document.title='denied')")
            await { browser.prompt != null }
            device.runOnMainSync { browser.answer(browser.prompt!!,NIP07Decision.Deny(false)) }
            await { browser.selected?.title == "denied" }
            assertNotEquals(site.approvalScope, other.approvalScope)
            assertNotEquals(site.approvalScope, site.copy(boundary = site.boundary + "-other").approvalScope)
            assertNotEquals(site.approvalScope, site.copy(revision = site.revision + 1).approvalScope)
            assertNotEquals(site.approvalScope, site.copy(installation = "new").approvalScope)
            for ((tag, remaining) in listOf("hour" to "60 min", "day" to "1 d 0 h 0 min", "week" to "7 d 0 h 0 min")) {
                js("nostr.getPublicKey().then(()=>document.title='allowed')")
                await { browser.prompt != null }
                compose.onNodeWithTag("nostr.$tag").performScrollTo().performClick()
                await { browser.selected?.title == "allowed" }
                compose.onNodeWithText("All key requests · $remaining").assertDoesNotExist()
                compose.onNodeWithTag("browser.menu").performClick()
                compose.onNodeWithText("Revoke page camera, microphone and location").assertExists()
                compose.onNodeWithText("Revoke permissions").assertExists()
                compose.onNodeWithTag("nostr.revoke").performScrollTo().performClick()
                compose.onNodeWithTag("browser.menu").performClick()
                compose.onNodeWithTag("nostr.revoke").assertDoesNotExist()
                androidx.test.espresso.Espresso.pressBack()
                js("nostr.getPublicKey().catch(()=>document.title='revoked')")
                await { browser.prompt != null }
                device.runOnMainSync { browser.answer(browser.prompt!!,NIP07Decision.Deny(false)) }
                await { browser.selected?.title == "revoked" }
            }
            val gate = java.util.concurrent.CountDownLatch(1)
            val entered = java.util.concurrent.atomic.AtomicInteger()
            browser.siteTransport = { _, request, _ ->
                entered.incrementAndGet()
                check(gate.await(10,java.util.concurrent.TimeUnit.SECONDS))
                SiteResponse(request.id,200,emptyMap(),"")
            }
            try {
                js("""privateHTTPS.onmessage=e=>{
                    const r=JSON.parse(e.data);
                    if(r.error) document.title='rejected'+r.id
                };
                for(let id=1;id<=5;id++) privateHTTPS.postMessage(JSON.stringify({
                    id,url:'https://example.org/',method:'GET',headers:{},body:null
                }))""")
                await { entered.get() == 4 && browser.selected?.title == "rejected5" }
            } finally { gate.countDown() }
            js("""privateHTTPS.postMessage('{"id":99,"url":"'+'x'.repeat(12000001)+'"}')""")
            await { browser.selected?.title == "rejected99" }
            open(other,"empty")
            open(site,"saved")
            device.runOnMainSync {
                browser.updateSites(emptyList(),root)
                assertTrue(browser.tabs.none { it.site != null })
            }
            val fresh = site.copy(installation = UUID.randomUUID().toString())
            archive.copyTo(fresh.archive(root))
            open(fresh,"empty")
        } finally {
            device.runOnMainSync { browser.closeAll() }
            root.deleteRecursively()
        }
    }
}
