package studio.otherstuff.ambulando.app.browser

import org.junit.Assert.*
import org.junit.Test

class SiteLaunchTest {
    @Test fun shortcutKeepsExactAddressOnlyForVerifiedAlias() {
        val address = "https://garden.ambulando:443/a%2Fb?q=x%20y#today"
        assertEquals(address, siteLaunchUrl("garden.ambulando", address))
        assertNull(siteLaunchUrl("other.ambulando", address))
        assertEquals("https://garden.ambulando/", siteLaunchUrl("garden.ambulando", null))
    }

    @Test fun invalidShortcutNeverFallsBackToRoot() {
        for (address in listOf("bad url", "http://garden.ambulando", "https://user@garden.ambulando",
            "https://garden.ambulando:444", "https://garden.ambulando.example")) {
            assertNull(siteLaunchUrl("garden.ambulando", address))
        }
    }

    @Test fun fullBrowserRetainsUnrelatedTabsWhenReplacingViewer() {
        val tabs = (1..12).toList()
        for (selected in listOf(1, 12)) {
            assertNull(evictionCandidate(tabs, 12, listOf(12)) { it == selected })
            assertNull(evictionCandidate(tabs, 12, listOf(11, 12)) { it == selected })
        }
        assertEquals(2, evictionCandidate(tabs, 12, emptyList()) { it == 1 })
        assertNull(evictionCandidate(tabs.dropLast(1), 12, emptyList()) { it == 1 })
    }
}
