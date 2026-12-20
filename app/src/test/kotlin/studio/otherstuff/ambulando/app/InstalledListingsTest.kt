package studio.otherstuff.ambulando.app

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.crypto.*

class InstalledListingsTest {
    private val workspace = "12345678-1234-1234-1234-123456789012"
    private val site = AppDefinition("file","$workspace/$workspace","Private site","test.ambulando")
    private val runtime = AppDefinition("napplet","$workspace/notes","Notes")
    private val sources = listOf(
        LaunchApp(site,"apps.private",review=true,installed=true) {},
        LaunchApp(runtime,"runtime.app.notes",review=true,installed=true) {},
        LaunchApp(AppDefinition("file","$workspace/00000000-0000-0000-0000-000000000000","Link"),"apps.private.link",review=true) {},
    )

    @Test fun privateViewerWinsOnlyForMatchingWorkspaceAndFile() {
        val ordinary = LaunchApp(site.copy(name="tracker.zip"),"apps.generic") {}
        val other = LaunchApp(AppDefinition("file","00000000-0000-0000-0000-000000000000/$workspace","Other"),"apps.generic") {}
        val files = listOf(ordinary,other)
        assertEquals(files,preferredFiles(files,emptyList()))
        for (viewer in listOf(sources.first(), LaunchApp(site,"apps.private.link") {})) {
            assertEquals(listOf(viewer,other),preferredFiles(files,listOf(viewer)))
        }
    }

    @Test fun relaunchAfterMigrationPreservesPersonalDecisions() {
        val previous = listOf(AppEntry(AppDefinition("builtin","goals","Goals")))
        val candidates = (sources + sources).map { AppEntry(it.definition) }
        fun reopen(saved: List<AppEntry>, decisions: Set<String> = emptySet()): List<AppEntry> {
            val restored = Json.decodeFromString<List<AppEntry>>(Json.encodeToString(saved))
            val migration = reviewLegacyApps(restored,emptyList(),candidates,decisions)
            assertEquals(saved,migration.entries)
            return installedListings(restored,migration.review,sources)
        }
        val alias = AppEntry(AppDefinition("nsite","https://test.ambulando/sub/page?x=2#part","Saved"))
        for (state in listOf("active","archived","removed")) {
            val saved = alias.copy(state=state)
            assertEquals(saved,savedSite(previous+saved,site))
            assertEquals(listOf(AppEntry(runtime)),reopen(previous+saved))
        }
        val installed = reopen(previous)
        assertEquals(listOf(AppEntry(site),AppEntry(runtime)),installed)
        assertEquals(installed,reopen(previous))
        assertTrue(reopen(previous,installed.map { it.legacyFingerprint() }.toSet()).isEmpty())
        for (state in listOf("active","archived","removed")) {
            val edited = installed.map { it.copy(state=state,overrides=buildJsonObject { put("name","My app") }) }
            assertTrue(reopen(previous+edited).isEmpty())
        }
    }

    @Test fun firstConsentAddsOneFileCardShowingTheAlias() {
        val goals = AppEntry(AppDefinition("builtin","goals","Goals"),order=3)
        val added = requireNotNull(withSiteCard(listOf(goals),site))
        assertEquals(listOf(goals,AppEntry(site,order=4)),added)
        assertEquals("test.ambulando",added.last().description)
        assertNull(withSiteCard(added,site))
        // An explicit reinstall restores a removed or archived card without losing its customisation.
        for (state in listOf("removed","archived")) {
            val custom = AppEntry(site,buildJsonObject { put("name","My tracker") },state,7)
            assertEquals(listOf(custom.copy(state="active")),withSiteCard(listOf(custom),site))
        }
    }

    @Test fun legacyAliasCardsStayInTheSharedLibraryAndAreShadowedLocally() {
        val alias = AppEntry(AppDefinition("nsite","https://test.ambulando/","test.ambulando"),
            buildJsonObject { put("thumbnail_url","https://example.org/t.png") },"active",5)
        // Consent adds the File card with the alias card's look and position; the alias entry is untouched.
        val installed = requireNotNull(withSiteCard(listOf(alias),site))
        assertEquals(listOf(alias,migratedSiteCard(alias,site,"active")),installed)
        val card = installed.last()
        assertEquals(site,card.definition)
        assertEquals(5,card.order)
        assertEquals("test.ambulando",card.name)
        assertEquals("https://example.org/t.png",card.thumbnail)
        assertNull(withSiteCard(installed,site))
        installed.forEach { it.validate() }
        // Only this workspace's File card for the alias hides the alias card here, installed or not.
        assertEquals(setOf(alias.id),shadowedAliases(installed,workspace))
        assertTrue(shadowedAliases(installed,"another-workspace").isEmpty())
        assertTrue(shadowedAliases(listOf(alias),workspace).isEmpty())
        assertTrue(shadowedAliases(listOf(alias,card.copy(state="removed")),workspace).isEmpty())
        // Deep links, publisher claims and destination overrides are never shadowed or borrowed.
        val deep = AppEntry(AppDefinition("nsite","https://test.ambulando/notes","Notes"))
        val claimed = AppEntry(AppDefinition("nsite","https://test.ambulando/","Claimed",publisher="someone"))
        val pathOverride = alias.copy(overrides=buildJsonObject { put("destination","https://test.ambulando/day") })
        for (other in listOf(deep,claimed,pathOverride)) {
            assertTrue(shadowedAliases(listOf(other,AppEntry(site)),workspace).isEmpty())
            assertEquals(listOf(other,AppEntry(site,order=other.order+1)),withSiteCard(listOf(other),site))
        }
    }
}
