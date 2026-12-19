package studio.otherstuff.ambulando.app.web

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import studio.otherstuff.ambulando.core.browser.NappletNetwork

class NappletInternetDialogTest {
    @get:Rule val compose = createComposeRule()

    @Test fun explicitConsentTimedChoicesAndRevocation() {
        val prefs = InstrumentationRegistry.getInstrumentation().targetContext
            .getSharedPreferences("test-network-dialog", 0)
        prefs.edit().clear().commit()
        val access = NappletInternet(prefs, "account|workspace|app") { true }
        compose.setContent { access.Dialog("test") }
        fun review() = compose.runOnIdle { access.review() }
        fun click(label: String) = compose.onNodeWithText(label).performClick()
        val first = review()
        assertSame(first, review())
        compose.onNodeWithText("Yes forever").assertIsSelected()
        assertTrue(prefs.all.isEmpty())
        click("Cancel")
        compose.waitForIdle()
        assertTrue(prefs.all.isEmpty())
        for ((label, duration) in listOf("Yes forever" to Long.MAX_VALUE,
            "Yes 1 day" to NappletNetwork.DAY, "Yes 7 days" to 7 * NappletNetwork.DAY, "No" to -1L)) {
            val start = System.currentTimeMillis()
            review()
            click(label)
            click("Confirm")
            compose.waitForIdle()
            val stored = prefs.getLong("account|workspace|app", 0)
            if (duration in 1 until Long.MAX_VALUE) {
                assertTrue(stored - duration in start..System.currentTimeMillis())
            } else assertEquals(duration, stored)
        }
        compose.runOnIdle { access.close() }
    }
}
