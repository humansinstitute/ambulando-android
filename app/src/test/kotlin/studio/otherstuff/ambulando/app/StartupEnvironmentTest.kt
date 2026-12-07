package studio.otherstuff.ambulando.app

import android.content.Intent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class StartupEnvironmentTest {
    @Test fun productionAlwaysStartsHomeEvenWithExternalRestoreExtra() {
        val environment = AppEnvironment.Production(RuntimeEnvironment.getApplication())
        assertFalse(environment.restoresNavigation(null))
        assertFalse(environment.restoresNavigation(Intent().putExtra(AppEnvironment.RESTORE_NAVIGATION_EXTRA, true)))
    }
    @Test fun legacyRestorationIsExplicitAndSampleOnly() {
        val environment = AppEnvironment.Sample(RuntimeEnvironment.getApplication())
        assertFalse(environment.restoresNavigation(null))
        assertTrue(environment.restoresNavigation(Intent().putExtra(AppEnvironment.RESTORE_NAVIGATION_EXTRA, true)))
    }
}
