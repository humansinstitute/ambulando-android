package studio.otherstuff.ambulando.app

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.otherstuff.ambulando.core.surfaces.*
import studio.otherstuff.ambulando.core.transport.FileVersionRecord
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(AndroidJUnit4::class)
class ScreeningRoomDeviceTest {
    @get:Rule val compose = createComposeRule()

    // Synthetic 15 s orange frame, H.264, 144x80. No private channel data or network.
    @Test fun openProjectPlaySubmittedRevisionSwitchCutAndFilm() {
        val bytes = InstrumentationRegistry.getInstrumentation().context.assets.open("screening-orange.mp4").use { it.readBytes() }
        val entry = ScreeningEntry("demo", "channel", "Studio", "Review", 1)
        val project = ScreeningProject("Two films", null, listOf(
            ScreeningVideo("first", "v1", "Sunrise", "Check opening"),
            ScreeningVideo("second", "v2", "Sunset", "Check ending"),
        ))
        val played = CopyOnWriteArrayList<String>()
        compose.setContent {
            MaterialTheme {
                var open by remember { mutableStateOf(false) }
                if (!open) ScreeningIndex(listOf(entry), {}) { open = true }
                else ScreeningDetail(entry, { open = false }, { project }, { film ->
                    listOf(2L,1L).map { FileVersionRecord("v$it", film.fileId, it, "object", bytes.size.toLong(), "video/mp4",
                        "fixture", null, null, null, "2026-10-01") }
                }, { _, revision -> played.add(revision); bytes })
            }
        }
        compose.onNodeWithTag("screening.project").performClick()
        compose.onNodeWithText("V1 · Submitted").assertIsSelected()
        compose.onNodeWithTag("screening.play").performScrollTo().performClick()
        compose.waitUntil(30000) { compose.onAllNodesWithText("Pause").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Pause").performScrollTo().performClick()
        compose.onNodeWithText("V2 · Latest").performScrollTo().performClick()
        compose.onNodeWithTag("screening.play").performScrollTo().performClick()
        compose.waitUntil(30000) { played.size == 2 }
        assertEquals(listOf("v1", "v2"), played.toList())
        compose.onNodeWithTag("screening.films").performScrollTo().performClick()
        compose.onNodeWithText("2   Sunset").performClick()
        compose.onNodeWithText("V2 · Submitted").assertIsSelected()
        compose.onNodeWithText("Check ending").assertExists()
    }
}
