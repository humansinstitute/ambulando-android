package studio.otherstuff.ambulando.app.browser

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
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
        lateinit var browser: BrowserModel
        device.runOnMainSync {
            browser = BrowserModel(context)
            browser.configure(false,emptyMap(),{"01".repeat(32)},{error("No signing")},NIP07SitePersistence {})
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
            compose.waitForIdle()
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
            open(other,"empty")
            open(site,"saved")
            device.runOnMainSync {
                browser.updateSites(emptyList(),root)
                assertTrue(browser.tabs.none { it.site != null })
            }
        } finally {
            device.runOnMainSync { browser.closeAll() }
            root.deleteRecursively()
        }
    }
}
