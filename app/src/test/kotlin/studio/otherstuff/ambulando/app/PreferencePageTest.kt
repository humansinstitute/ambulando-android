package studio.otherstuff.ambulando.app

import org.junit.Assert.assertEquals
import org.junit.Test

class PreferencePageTest {
    private fun search(query: String) = PreferencePage.entries.filter { it.matches(query) }

    @Test fun searchesAcrossGroupTitleAndControlNames() {
        assertEquals(listOf(PreferencePage.Credit), search("  BILLING personal "))
        assertEquals(listOf(PreferencePage.Connection), search("export diagnostics"))
        assertEquals(listOf(PreferencePage.Navigation), search("drawer agents"))
        assertEquals(listOf(PreferencePage.Notifications), search("sound"))
        assertEquals(listOf(PreferencePage.Appearance), search("dark theme"))
    }

    @Test fun blankRestoresIndexAndUnknownTermsReturnNoResults() {
        assertEquals(PreferencePage.entries.toList(), search("  "))
        assertEquals(emptyList<PreferencePage>(), search("unsupported xyz"))
    }
}
