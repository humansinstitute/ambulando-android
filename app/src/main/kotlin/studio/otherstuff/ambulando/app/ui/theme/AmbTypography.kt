package studio.otherstuff.ambulando.app.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import studio.otherstuff.ambulando.app.R

/** Geist for interface and reading text (SIL OFL 1.1, `assets/notices/GEIST_OFL.txt`). Italics are synthesised. */
val Geist = FontFamily(
    Font(R.font.geist_regular, FontWeight.Normal),
    Font(R.font.geist_medium, FontWeight.Medium),
    Font(R.font.geist_semibold, FontWeight.SemiBold),
    Font(R.font.geist_bold, FontWeight.Bold),
)

/** Geist Mono for technical strings: code, ids, keys, URLs. */
val GeistMono = FontFamily(
    Font(R.font.geist_mono_regular, FontWeight.Normal),
    Font(R.font.geist_mono_medium, FontWeight.Medium),
    Font(R.font.geist_mono_bold, FontWeight.Bold),
)

private fun TextStyle.geist(weight: FontWeight? = null) =
    copy(fontFamily = Geist, fontFeatureSettings = "tnum", fontWeight = weight ?: fontWeight)

/** Material text styles in Geist with tabular figures; headlines are semibold. Sizes stay in `sp`, so the system font scale applies. */
val AmbTypography: Typography = Typography().let { m ->
    m.copy(
        displayLarge = m.displayLarge.geist(), displayMedium = m.displayMedium.geist(), displaySmall = m.displaySmall.geist(),
        headlineLarge = m.headlineLarge.geist(FontWeight.SemiBold), headlineMedium = m.headlineMedium.geist(FontWeight.SemiBold),
        headlineSmall = m.headlineSmall.geist(FontWeight.SemiBold),
        titleLarge = m.titleLarge.geist(), titleMedium = m.titleMedium.geist(), titleSmall = m.titleSmall.geist(),
        bodyLarge = m.bodyLarge.geist(), bodyMedium = m.bodyMedium.geist(), bodySmall = m.bodySmall.geist(),
        labelLarge = m.labelLarge.geist(), labelMedium = m.labelMedium.geist(), labelSmall = m.labelSmall.geist(),
    )
}
