package studio.otherstuff.ambulando.app.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** WCAG contrast of the visual-foundations tokens against the surfaces they are used on (see docs/visual-foundations.md). */
class AmbContrastTest {
    private fun ratio(a: Color, b: Color): Double {
        val (hi, lo) = listOf(a.luminance(), b.luminance()).sortedDescending()
        return (hi + 0.05) / (lo + 0.05)
    }

    private fun check(name: String, fg: Color, bg: Color, min: Double) =
        assertTrue("$name ${"%.2f".format(ratio(fg, bg))} < $min", ratio(fg, bg) >= min)

    private fun text(c: AmbColors, appearance: String) {
        for ((surfaceName, surface) in listOf("page" to c.background, "card" to c.card, "briefing" to c.briefingSurface)) {
            check("$appearance foreground/$surfaceName", c.foreground, surface, 7.0)
            check("$appearance secondary/$surfaceName", c.secondaryForeground, surface, 7.0)
            check("$appearance muted/$surfaceName", c.mutedForeground, surface, 4.5)
            if (surfaceName != "briefing") check("$appearance faint/$surfaceName", c.faint, surface, 4.5)
            check("$appearance primaryText/$surfaceName", c.primaryText, surface, 4.5)
            check("$appearance link/$surfaceName", c.link, surface, 4.5)
            for (state in listOf(c.destructive, c.success, c.warning, c.info)) check("$appearance state/$surfaceName", state, surface, 4.5)
        }
        check("$appearance muted/chrome", c.mutedForeground, c.sidebar, 4.5)
        check("$appearance primaryButton label", c.primaryForeground, c.primaryButton, 4.5)
        // Muted text is for page, card and chrome; on filled or selected surfaces the call site uses secondaryForeground.
        for ((fillName, fill) in listOf("muted fill" to c.muted, "selected" to c.selectedFill, "accent" to c.accent)) check("$appearance secondary/$fillName", c.secondaryForeground, fill, 7.0)
        check("$appearance ink/selected", c.foreground, c.selectedFill, 7.0)
        check("$appearance primaryText/accent", c.primaryText, c.accent, 4.5)
        check("$appearance link/accent", c.link, c.accent, 4.5)
        check("$appearance monogram", c.monogramForeground, c.monogram, 7.0)
        check("$appearance foreground/raised", c.foreground, c.raised, 7.0)
        check("$appearance accent glyph/page (3:1 non-text)", c.primary, c.background, 3.0)
        check("$appearance state fills", c.destructive, c.destructiveBackground, 4.5)
        check("$appearance success fill", c.success, c.successBackground, 4.5)
        check("$appearance warning fill", c.warning, c.warningBackground, 4.5)
        check("$appearance info fill", c.info, c.infoBackground, 4.5)
    }

    @Test fun lightTextAndControlsClearAA() = text(AmbLight, "light")
    @Test fun darkTextAndControlsClearAA() = text(AmbDark, "dark")

    @Test fun fourTextLevelsStayOrdered() {
        for (c in listOf(AmbLight, AmbDark)) {
            val page = c.background
            assertTrue(ratio(c.foreground, page) > ratio(c.secondaryForeground, page))
            assertTrue(ratio(c.secondaryForeground, page) > ratio(c.mutedForeground, page))
            assertTrue(ratio(c.mutedForeground, page) > ratio(c.faint, page))
        }
    }

    @Test fun hitTargetAndSpacingScale() {
        assertEquals(48f, Amb.touchTarget.value, 0f)
        assertEquals(listOf(2f, 4f, 8f, 12f, 16f, 24f, 32f), with(Amb.Space) { listOf(xxs, xs, s, m, l, xl, xxl) }.map { it.value })
    }
}
