package studio.otherstuff.ambulando.core.workspaces

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.browser.PrivateSite
import studio.otherstuff.ambulando.core.browser.siteHash
import studio.otherstuff.ambulando.core.transport.FileRecord

class PrivateSitePolicyTest {
    private val workspace = "11111111-1111-4111-8111-111111111111"
    private val fileId = "22222222-2222-4222-8222-222222222222"
    private val channel = "33333333-3333-4333-8333-333333333333"
    private val manifestJson = """{"version":1,"name":"Tracker","alias":"tracker.ambulando","origins":["https://api.example.org"]}"""

    private fun pkg(html: String, manifest: String = manifestJson) = ByteArrayOutputStream().apply {
        ZipOutputStream(this).use { zip ->
            for ((name, text) in listOf("index.html" to html, "nsite.json" to manifest)) {
                zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray()); zip.closeEntry()
            }
        }
    }.toByteArray()

    private fun installed(bytes: ByteArray, revision: Long, installation: String? = "install-1"): InstalledSite {
        val site = PrivateSite.verify(bytes, bytes.size.toLong(), siteHash(bytes))
        return InstalledSite("boundary", fileId, channel, "scope", revision, siteHash(bytes), bytes.size.toLong(), site.manifest, installation)
    }

    private fun file(name: String, type: String?, revision: Long = 1, sha: String? = null) =
        FileRecord(workspace, fileId, "scope", channel, null, "object", name, contentType = type, sizeBytes = 1,
            sha256 = sha, rowVersion = revision, createdAt = "", updatedAt = "")

    @Test fun nsiteExtensionSelectsInstallerWhateverTheRecordedType() {
        for (type in listOf(null, "application/octet-stream", "application/zip", "APPLICATION/OCTET-STREAM; charset=binary")) {
            assertTrue(NSitePackage.declared("Tracker.NSITE", type))
            assertFalse(NSitePackage.legacy("Tracker.NSITE", type))
            assertTrue(file("tracker.nsite", type).isPrivatePackageCandidate())
        }
        assertTrue(NSitePackage.declared("tracker", NSitePackage.MIME))
        // Ordinary and legacy ZIPs stay ordinary archives until the package parse succeeds.
        assertFalse(NSitePackage.declared("photos.zip", "application/zip"))
        assertTrue(NSitePackage.legacy("photos.zip", null))
        assertTrue(NSitePackage.legacy("download", "application/zip"))
        assertFalse(NSitePackage.candidate("notes.txt", "text/plain"))
        assertFalse(NSitePackage.candidate("tracker.nsite.txt", "application/octet-stream"))
    }

    @Test fun ordinaryZipFailsThePackageParse() {
        val ordinary = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zip -> zip.putNextEntry(ZipEntry("photo.jpg")); zip.write(ByteArray(10)); zip.closeEntry() }
        }.toByteArray()
        assertThrows(Exception::class.java) { PrivateSite.verify(ordinary, ordinary.size.toLong(), siteHash(ordinary)) }
    }

    /** Tracker-like 6 → 7: same manifest, changed HTML, new digest. */
    @Test fun trackerSixToSevenWithUnchangedManifestIsAnUpdate() {
        val six = pkg("<html>Tracker six</html>")
        val seven = pkg("<html>Tracker seven</html>")
        assertNotEquals(siteHash(six), siteHash(seven))
        val v6 = installed(six, 6)
        val v7 = installed(seven, 7)
        assertEquals(v6.manifest, v7.manifest)
        assertEquals(v6.profile, v7.profile)
        assertNotEquals(v6.approvalScope, v7.approvalScope)
        assertEquals(SiteChange.INSTALL, siteChange(null, v6, null))
        val high = null.advance(v6)
        assertEquals(SiteChange.UPDATE, siteChange(v6, v7, high))
        assertEquals(SiteHighWater(7, v7.digest), high.advance(v7))
        assertEquals(high.advance(v7), high.advance(v7).advance(v6))
        // A local corruption of the identical revision is repaired with identical bytes only.
        assertEquals(SiteChange.REPAIR, siteChange(v7, v7, high.advance(v7)))
    }

    @Test fun refusesRollbackSubstitutionAndIdentityChanges() {
        val six = installed(pkg("<html>six</html>"), 6)
        val seven = installed(pkg("<html>seven</html>"), 7)
        val forged = installed(pkg("<html>forged</html>"), 7)
        val high = SiteHighWater(7, seven.digest)
        assertThrows(SiteChangeRefused::class.java) { siteChange(seven, six, high) }
        assertThrows(SiteChangeRefused::class.java) { siteChange(seven, forged, high) }
        // The high-water mark survives uninstallation: no fresh install of an older or substituted revision.
        assertThrows(SiteChangeRefused::class.java) { siteChange(null, six, high) }
        assertThrows(SiteChangeRefused::class.java) { siteChange(null, forged, high) }
        assertEquals(SiteChange.INSTALL, siteChange(null, seven.copy(installation = "fresh"), high))
        val eight = installed(pkg("<html>eight</html>"), 8)
        assertThrows(SiteChangeRefused::class.java) { siteChange(seven, eight.copy(channel = "other"), high) }
        assertThrows(SiteChangeRefused::class.java) { siteChange(seven, eight.copy(sourceScope = "other"), high) }
        assertThrows(SiteChangeRefused::class.java) { siteChange(seven, eight.copy(installation = "other"), high) }
        assertThrows(SiteChangeRefused::class.java) { siteChange(seven, eight.copy(file = "other"), high) }
        val renamed = installed(pkg("<html>eight</html>", manifestJson.replace("tracker.ambulando", "other.ambulando")), 8)
        assertThrows(SiteChangeRefused::class.java) { siteChange(seven, renamed, high) }
        assertEquals(SiteChange.UPDATE, siteChange(seven, eight, high))
    }

    @Test fun olderSourceRevisionNamesBothRevisions() {
        refuseOlderRevision(2, 2)
        refuseOlderRevision(3, 2)
        val refused = assertThrows(SiteChangeRefused::class.java) { refuseOlderRevision(1, 2) }
        assertEquals("Revision 1 is older than trusted revision 2.", refused.message)
    }

    @Test fun freshnessUsesTheLocalFileRow() {
        val six = installed(pkg("<html>six</html>"), 6)
        assertEquals(SiteFreshness.Unknown, six.freshness(null))
        assertEquals(SiteFreshness.Current, six.freshness(file("tracker.nsite", null, 6, six.digest)))
        assertEquals(SiteFreshness.UpdateAvailable(7), six.freshness(file("tracker.nsite", null, 7, "f".repeat(64))))
        assertEquals(SiteFreshness.Refused(6), six.freshness(file("tracker.nsite", null, 6, "f".repeat(64))))
        assertEquals(SiteFreshness.Refused(5), six.freshness(file("tracker.nsite", null, 5, six.digest)))
    }
}
