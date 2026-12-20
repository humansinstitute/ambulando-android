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
}
