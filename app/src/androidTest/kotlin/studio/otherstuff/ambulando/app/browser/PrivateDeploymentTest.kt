package studio.otherstuff.ambulando.app.browser

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import studio.otherstuff.ambulando.app.InstalledSite
import studio.otherstuff.ambulando.core.browser.*
import studio.otherstuff.ambulando.core.crypto.*
import studio.otherstuff.ambulando.core.nostr.*

/** Optional authorized package in debug cache only. No requests leave this fixture. */
class PrivateDeploymentTest {
    @Test fun adminDeployment() = deploy("once")
    @Test fun rememberTypes() = deploy("type")
    @Test fun temporaryApproval() = deploy("hour")
    @Test fun dailyApproval() = deploy("day")
    @Test fun weeklyApproval() = deploy("week")

    private fun deploy(mode: String) = runBlocking {
        val device = InstrumentationRegistry.getInstrumentation()
        val context = device.targetContext
        val input = File(context.cacheDir,"deployment.zip")
        assumeTrue(input.exists())
        val bytes = input.readBytes()
        val hash = InstrumentationRegistry.getArguments().getString("digest")!!
        val pkg = PrivateSite.verify(bytes,input.length(),hash)
        val dir = File(context.cacheDir,UUID.randomUUID().toString()).apply { mkdirs() }
        val site = InstalledSite(dir.name,"file","channel",null,1,hash,input.length(),pkg.manifest)
        input.copyTo(site.archive(dir))
        val vault = object: VaultSecretStore {
            private var key: ByteArray? = null
            override fun read() = key?.copyOf()
            override fun write(data: ByteArray) { key = data.copyOf() }
        }
        val identity = IdentityService(File(dir,"vault.json"),vault)
        identity.importIdentity("nsec1vl029mgpspedva04g90vltkh6fvh240zqtv9k0t9af8935ke9laqsnlfe5","4821")
        val own = identity.publicKeyHex()
        val actor = NostrKeys.npub(own)
        val history = java.util.concurrent.CopyOnWriteArrayList<String>()
        var registered = false
        var policy = false
        fun serve(manifest: SiteManifest, request: SiteRequest, active: () -> Boolean): SiteResponse {
            check(active())
            val checked = SiteFetch.build(manifest,request)
            val auth = checked.header("Authorization")!!.removePrefix("Nostr ")
            val event = Json.decodeFromString<NostrEvent>(Base64.getDecoder().decode(auth).decodeToString())
            check(event.kind == 27235 && event.pubkey == own && SignatureVerifier.verify(event))
            check(listOf("u",request.url) in event.tags && listOf("method",request.method) in event.tags)
            val body = request.body?.let { Base64.getDecoder().decode(it) }
            if (body != null) check(listOf("payload",siteHash(body)) in event.tags)
            val path = checked.url.pathSegments
            val workspace = path[path.indexOf("workspaces")+1]
            val app = path[path.indexOf("apps")+1]
            val source = checked.header("x-flightdeck-pg-app-npub")
            val who = """{"workspace_id":"$workspace","app_npub":"$source"}"""
            val action = path.last()
            history.add(request.method + " " + action)
            var status = 200
            val result = when (action) {
                "me" -> """{"identity":$who,"actor":{"npub":"$actor"},"permissions":["workspace.manage"]}"""
                "registration" -> {
                    if (body != null) {
                        check(body.decodeToString().contains("app_rows.private_only"))
                        registered = true
                    }
                    """{"identity":$who,"registration":{"installed":$registered,"app_npub":"$app","enabled":true,"app_name":"${manifest.name}","capabilities":["app_rows.private_only"]}}"""
                }
                "status" -> if (!policy) {
                    status = 404
                    """{"code":"policy_not_found"}"""
                } else """{"version":1,"available":true,"append_only":false}"""
                "policy" -> {
                    check(registered && body!!.decodeToString().contains("\"append_only\":false"))
                    policy = true
                    """{"version":1}"""
                }
                "query" -> {
                    check(policy)
                    """{"version":1,"has_more":false,"rows":[]}"""
                }
                else -> error("Unexpected request")
            }
            return SiteResponse(request.id,status,mapOf("Content-Type" to "application/json"),Base64.getEncoder().encodeToString(result.toByteArray()))
        }
        lateinit var browser: BrowserModel
        device.runOnMainSync {
            browser = BrowserModel(context)
            browser.siteTransport = ::serve
            browser.configure(false,emptyMap(),{ own },{ identity.sign(it) },NIP07SitePersistence {},
                cipher = { account,peer,text,decrypt -> identity.nip44(account,peer,text,decrypt) })
            browser.updateSites(listOf(site),dir)
            browser.launchSite(site)
        }
        try {
            var state = ""
            var prompts = 0
            val kinds = mutableListOf<String>()
            val decision = NIP07Decision.Allow(mode == "type", NIP07Decision.Window.entries.find { it.name.lowercase() == mode })
            for (i in 1..450) {
                Thread.sleep(100)
                device.runOnMainSync {
                    browser.prompt?.let {
                        prompts++
                        kinds.add(when (val kind = it.kind) {
                            NIP07Prompt.Kind.Connect -> "connect"
                            is NIP07Prompt.Kind.Sign -> "sign:${kind.event.kind}"
                            is NIP07Prompt.Kind.Cipher -> if (kind.decrypt) "decrypt" else "encrypt"
                        })
                        browser.answer(it, decision)
                    }
                    browser.selected?.webView?.evaluateJavascript("""
                      (()=>{if(document.querySelector('#open')?.onclick && !window.started){
                        window.started=true;document.querySelector('#open').click()
                      }
                      const deploy=document.querySelector('#setup button');
                      if(deploy && !window.deployed){window.deployed=true;deploy.click()}
                      return [document.title,typeof window.nostr,document.querySelector('#error')?.innerText,document.querySelector('#setup')?.innerText]})()
                    """.trimIndent()) { state = it }
                }
                if ("POST query" in history) break
            }
            android.util.Log.i("DeploymentEvidence", "$mode prompts=$prompts kinds=$kinds requests=$history")
            assertTrue("state=$state requests=$history prompts=$prompts", "POST query" in history && policy)
            when (mode) {
                "once" -> assertTrue(prompts > history.size)
                "type" -> assertEquals(kinds.distinct(), kinds)
                "hour", "day", "week" -> assertEquals(1, prompts)
            }
            device.runOnMainSync {
                browser.selected!!.webView.evaluateJavascript("""
                    (async()=>{
                      const sealed=await nostr.nip44.encrypt('$own','round trip');
                      const plain=await nostr.nip44.decrypt('$own',sealed);
                      if(plain==='round trip') document.title='Self encryption verified';
                    })()
                """.trimIndent(),null)
            }
            var cipherApprovals = 0
            var complete = false
            for (i in 1..200) {
                Thread.sleep(50)
                device.runOnMainSync {
                    browser.prompt?.let {
                        if (it.kind is NIP07Prompt.Kind.Cipher) cipherApprovals++
                        browser.answer(it,NIP07Decision.Allow(false))
                    }
                    complete = browser.selected?.title == "Self encryption verified"
                }
                if (complete) break
            }
            assertTrue(complete)
            assertEquals(if (decision.window != null) 0 else 2,cipherApprovals)
            device.runOnMainSync {
                val tab = browser.selected!!
                assertTrue(browser.go(site.manifest.alias,tab))
                assertTrue(browser.handleLink("https://${site.manifest.alias}"))
                assertSame(tab,browser.selected)
                browser.updateLocked(true)
                assertFalse(tab in browser.tabs)
            }
        } finally {
            device.runOnMainSync { browser.closeAll() }
            dir.deleteRecursively()
        }
    }
}
