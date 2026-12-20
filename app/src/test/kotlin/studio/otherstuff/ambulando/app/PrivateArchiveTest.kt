package studio.otherstuff.ambulando.app

import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.app.browser.reviewChunks
import studio.otherstuff.ambulando.core.browser.SiteManifest

class PrivateArchiveTest {
    private val site = InstalledSite("boundary","file","channel",null,1,"old",1,
        SiteManifest(1,"Garden","garden.ambulando",emptyList()),"first")

    @Test fun build209RecordRetainsProfileAndConsentScope() {
        val raw = """{"boundary":"boundary","file":"file","channel":"channel","sourceScope":null,"revision":1,"digest":"old","size":1,"manifest":{"version":1,"name":"Garden","alias":"garden.ambulando","origins":[]},"installation":"first"}"""
        val saved = Json.decodeFromString<InstalledSite>(raw)
        assertEquals(site,saved)
        assertEquals(raw,Json.encodeToString(InstalledSite.serializer(),saved))
        assertEquals(studio.otherstuff.ambulando.core.browser.siteHash(raw.toByteArray()),saved.approvalScope)
        assertEquals("site-" + studio.otherstuff.ambulando.core.browser.siteHash("boundary/file/first".toByteArray()),saved.profile)
    }

    @Test fun updateKeepsProfileAndReinstallRotatesIt() {
        val saved = Json.decodeFromString<InstalledSite>(Json.encodeToString(InstalledSite.serializer(),site))
        assertEquals(site.profile,saved.copy(revision = 2).profile)
        assertNotEquals(site.profile,site.copy(installation = "second").profile)
    }

    @Test fun sameDigestRepairsArchiveAndKeepsItThroughMetadataFailure() = runBlocking {
        val root = Files.createTempDirectory("repair").toFile()
        try {
            val target = site.archive(root)
            target.writeText("corrupt")
            val verified = byteArrayOf(1)
            commitSiteArchive(root,site,site,verified,{},{})
            assertArrayEquals(verified,target.readBytes())
            try {
                commitSiteArchive(root,site.copy(revision=2),site,verified,{},{ error("write failed") })
                fail()
            } catch (_: IllegalStateException) {}
            assertEquals(target,root.listFiles()!!.single())
            assertArrayEquals(verified,target.readBytes())
        } finally { root.deleteRecursively() }
    }

    @Test fun interruptedReplacementRetainsOnlyPriorArchive() = runBlocking {
        val root = Files.createTempDirectory("archive").toFile()
        val next = site.copy(digest = "new",revision = 2)
        try {
            site.archive(root).writeText("previous")
            for (phase in 1..3) {
                var step = 0
                fun checkpoint() { if (++step == phase) throw CancellationException() }
                try {
                    commitSiteArchive(root,next,site,byteArrayOf(1),::checkpoint,::checkpoint)
                    fail()
                } catch (_: CancellationException) { assertEquals(phase,step) }
                assertEquals(site.archive(root),root.listFiles()!!.single())
                assertEquals("previous",site.archive(root).readText())
            }
            commitSiteArchive(root,next,site,byteArrayOf(1),{},{})
            assertEquals(next.archive(root),root.listFiles()!!.single())
        } finally { root.deleteRecursively() }
    }

    @Test fun failedOrCancelledViewerLaunchKeepsThePreviousVersion() = runBlocking {
        val root = Files.createTempDirectory("stage").toFile()
        val next = site.copy(digest = "new",revision = 2)
        try {
            site.archive(root).writeText("previous")
            var committed = false
            for (failure in listOf<Throwable>(IllegalStateException("did not load"),CancellationException())) {
                try {
                    commitSiteArchive(root,next,site,byteArrayOf(1),{},{ committed = true }) {
                        // The new archive is in place while its viewer loads; the old one is untouched.
                        assertArrayEquals(byteArrayOf(1),next.archive(root).readBytes())
                        assertEquals("previous",site.archive(root).readText())
                        throw failure
                    }
                    fail()
                } catch (e: Throwable) { assertSame(failure,e) }
                assertFalse(committed)
                assertEquals(site.archive(root),root.listFiles()!!.single())
                assertEquals("previous",site.archive(root).readText())
            }
            val order = mutableListOf<String>()
            commitSiteArchive(root,next,site,byteArrayOf(1),{ order += "validate" },{ order += "commit" }) { order += "stage" }
            assertEquals(listOf("validate","stage","validate","commit"),order)
            assertEquals(next.archive(root),root.listFiles()!!.single())
        } finally { root.deleteRecursively() }
    }

    @Test fun completeConsentTextHasBoundedUnicodeRows() {
        val text = ("a".repeat(1023) + "🌱").repeat(256)
        val rows = reviewChunks(text)
        assertTrue(rows.all { it.length <= 1024 && !it.last().isHighSurrogate() })
        assertEquals(text,rows.joinToString(""))
    }
}
