package studio.otherstuff.ambulando.app.browser

import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineStart
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.core.browser.*
import studio.otherstuff.ambulando.core.nostr.*

/** Run writeGrant and readGrantAfterProcessRestart in separate instrumentation processes on a disposable device. */
@org.junit.FixMethodOrder(org.junit.runners.MethodSorters.NAME_ASCENDING)
@RunWith(AndroidJUnit4::class)
class BrowserConsentRestartTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val secret = ByteArray(32) { 1 }
    private val own = NostrKeys.publicKeyHex(secret)
    private val account = "browser-restart-fixture"
    private val grant = NIP07Grant("https://sample.example", own, "encrypt")
    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline) {
            var done = false
            instrumentation.runOnMainSync { done = condition() }
            if (done) return
            Thread.sleep(50)
        }
        error("Restart fixture timed out")
    }
    private fun open(consent: BrowserConsentPersistence): BrowserModel {
        lateinit var browser: BrowserModel
        instrumentation.runOnMainSync {
            browser = BrowserModel(instrumentation.targetContext)
            browser.configure(false, emptyMap(), { own }, { NostrKeys.sign(it, secret) }, NIP07SitePersistence {},
                cipher = { _, _, _, _ -> "fixture-result" }, grants = consent.load(), persistGrants = consent::save)
            browser.samplePage = "https://sample.example/" to "<title>READY</title>"
            browser.open("https://sample.example/")
        }
        waitFor { browser.selected?.title == "READY" }
        instrumentation.runOnMainSync { browser.selected!!.webView.evaluateJavascript("nostr.nip44.encrypt('$own','fixture').then(x=>document.title=x).catch(()=>document.title='DENIED')", null) }
        return browser
    }
    @Test fun aWriteGrant() {
        val consent = BrowserConsentPersistence(instrumentation.targetContext, account)
        consent.save(emptySet())
        val browser = open(consent)
        try {
            waitFor { browser.prompt?.kind is NIP07Prompt.Kind.Cipher }
            instrumentation.runOnMainSync { browser.answer(browser.prompt!!, NIP07Decision.Allow(true)) }
            waitFor { browser.selected?.title == "fixture-result" }
            assertEquals(setOf(grant), consent.load())
            assertTrue(BrowserConsentPersistence(instrumentation.targetContext, "$account-other").load().isEmpty())
        } finally { instrumentation.runOnMainSync { browser.closeAll() } }
    }
    @Test fun bReadGrantAfterProcessRestart() {
        val consent = BrowserConsentPersistence(instrumentation.targetContext, account)
        // This method can also run alone after writeGrant; no in-memory broker carries over.
        assertEquals(setOf(grant), consent.load())
        val browser = open(consent)
        try {
            waitFor { browser.selected?.title == "fixture-result" }
            instrumentation.runOnMainSync { assertNull(browser.prompt); browser.revoke(grant) }
            assertTrue(BrowserConsentPersistence(instrumentation.targetContext, account).load().isEmpty())
        } finally { instrumentation.runOnMainSync { browser.closeAll() }; consent.save(emptySet()) }
    }

    private fun privateSession(write: Boolean) = kotlinx.coroutines.runBlocking {
        val context = instrumentation.targetContext
        val disk = BrowserConsentPersistence(context, "$account-private")
        if (write) disk.save(emptySet())
        val site = SiteManifest(1, "Garden", "garden.ambulando", emptyList())
        val scope = "a".repeat(64)
        val page = NIP07Context(java.util.UUID.randomUUID(), 1, "https://garden.ambulando", site, scope)
        val broker = NIP07Broker(false, publicKey = { own }, signer = { NostrKeys.sign(it, secret) },
            grants = disk.load(), persistGrants = disk::save)
        val connect = async(start = CoroutineStart.UNDISPATCHED) {
            broker.handle("getPublicKey", null, page) { true }
        }
        if (write) broker.resolve(requireNotNull(broker.current).id, NIP07Decision.Allow(true))
        else assertNull(broker.current)
        assertTrue(connect.await() is NIP07Result.Success)
        assertTrue(BrowserConsentPersistence(context, "$account-other").load().isEmpty())
        val sign = async(start = CoroutineStart.UNDISPATCHED) {
            val event = kotlinx.serialization.json.Json.parseToJsonElement("""{"kind":1,"tags":[],"content":"fixture"}""")
            broker.handle("signEvent", event, page) { true }
        }
        if (write) {
            broker.resolve(requireNotNull(broker.current).id, NIP07Decision.Allow(false, NIP07Decision.Window.WEEK))
            assertTrue(sign.await() is NIP07Result.Success)
            assertTrue(broker.remaining(scope) > 0)
        } else {
            assertEquals(0L, broker.remaining(scope))
            assertNotNull(broker.current)
            broker.revokeInstallation(scope)
            assertTrue(sign.await() is NIP07Result.Failure)
            assertTrue(disk.load().isEmpty())
        }
    }

    @Test fun cPrivateWrite() = privateSession(true)
    @Test fun dPrivateRestart() = privateSession(false)

    @Test fun failedCommitCannotRestoreRevokedGrant() {
        val context = instrumentation.targetContext
        val name = "$account-failure"
        val store = BrowserConsentPersistence(context, name)
        val first = grant.copy(scope = "a".repeat(64))
        val other = grant.copy(scope = "b".repeat(64))
        store.save(setOf(first, other))
        try {
            val failing = BrowserConsentPersistence(context, name) { false }
            assertTrue(runCatching { failing.save(setOf(other)) }.isFailure)
            assertEquals(setOf(other), BrowserConsentPersistence(context, name).load())
            store.save(setOf(other))
            assertEquals(setOf(other), store.load())
        } finally { store.save(emptySet()) }
    }

    @Test fun renewOnlyVerifiedUpdateAndPersistRevocation() {
        val context = instrumentation.targetContext
        val name = "$account-update"
        fun store() = BrowserConsentPersistence(context, name)
        val manifest = SiteManifest(1, "Garden", "garden.ambulando", emptyList())
        val old = studio.otherstuff.ambulando.core.workspaces.InstalledSite(
            "b", "f", "c", "s", 1, "d", 10, manifest, "install", NostrKeys.npub(own))
        val next = old.copy(revision = 2, digest = "updated")
        val saved = NIP07Grant("https://garden.ambulando", own, "sign:1", old.approvalScope)
        fun reopen() = NIP07Broker(false, publicKey = { own }, signer = { error("unexpected") },
            grants = store().load(), persistGrants = store()::save)
        store().save(setOf(saved))
        try {
            for (invalid in listOf(next.copy(versionAuthor = null), next.copy(versionAuthor = "other"),
                next.copy(manifest = manifest.copy(origins = listOf("https://other.example"))))) {
                assertTrue(runCatching { reopen().renewInstallation(old, invalid) }.exceptionOrNull() is IllegalArgumentException)
                assertEquals(setOf(saved), reopen().grants)
            }
            reopen().renewInstallation(old, next)
            assertEquals(setOf(saved.copy(scope = next.approvalScope)), reopen().grants)
            reopen().revokeInstallation(next.approvalScope)
            assertTrue(reopen().grants.isEmpty())
        } finally { store().save(emptySet()) }
    }
}
