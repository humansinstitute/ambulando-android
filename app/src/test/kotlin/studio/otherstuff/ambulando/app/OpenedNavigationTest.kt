package studio.otherstuff.ambulando.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.otherstuff.ambulando.app.ui.onboarding.OpenedNavigation

/** A finished setup leaves the Add workspace screen exactly once; nothing else may count as a completion. */
@RunWith(RobolectricTestRunner::class)
class OpenedNavigationTest {
    @get:Rule val compose = createComposeRule()

    @Test fun eachCompletedOpeningLeavesOnceAndEarlierOpeningsOrRecompositionNever() {
        var opens by mutableIntStateOf(3) // Openings that finished before this screen appeared.
        var unrelated by mutableStateOf(0)
        var done = 0
        compose.setContent { unrelated.let { OpenedNavigation(opens) { done++ } } }
        compose.runOnIdle { assertEquals(0, done) }
        compose.runOnIdle { unrelated++ }
        compose.runOnIdle { assertEquals("Recomposition is not a completion", 0, done) }
        compose.runOnIdle { opens++ }
        compose.runOnIdle { assertEquals(1, done) }
        compose.runOnIdle { unrelated++ }
        compose.runOnIdle { assertEquals("One opening leaves once", 1, done) }
        compose.runOnIdle { opens++ }
        compose.runOnIdle { assertEquals(2, done) }
    }

    @Test fun aScreenShownAgainAfterAnOpeningDoesNotLeaveByItself() {
        var opens by mutableIntStateOf(0)
        var shown by mutableStateOf(true)
        var done = 0
        compose.setContent { if (shown) OpenedNavigation(opens) { done++ } }
        compose.runOnIdle { opens++ }
        compose.runOnIdle { assertEquals(1, done) }
        compose.runOnIdle { shown = false }
        compose.runOnIdle { shown = true }
        compose.runOnIdle { assertEquals("Reopening Add workspace must not dismiss it", 1, done) }
    }
}
