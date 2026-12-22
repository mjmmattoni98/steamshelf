package dev.steamshelf.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import dev.steamshelf.R

// Direction C: near-black background, coral accent. Category colours live with the covers (ui/shelf).
/** The accent as a fill, the same in both themes; text in light mode uses the darker `primary`. */
internal val Coral = Color(0xFFFF7A45)

/** Space Grotesk, the web's display face for headings and big figures. One variable font file for every weight. */
@OptIn(ExperimentalTextApi::class)
internal val DisplayFont = FontFamily(
    listOf(FontWeight.SemiBold, FontWeight.Bold).map { weight ->
        Font(R.font.space_grotesk, weight, variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight)))
    },
)

private val DarkColors = darkColorScheme(
    primary = Coral,
    onPrimary = Color(0xFF2B0E00),
    primaryContainer = Color(0xFF5C2611),
    onPrimaryContainer = Color(0xFFFFDBCD),
    secondary = Color(0xFFFFB59A),
    onSecondary = Color(0xFF3A1406),
    secondaryContainer = Color(0xFF3B2A23),
    onSecondaryContainer = Color(0xFFFFDBCD),
    tertiary = Color(0xFF7CC6F2),
    onTertiary = Color(0xFF00344F),
    background = Color(0xFF0C0D10),
    onBackground = Color(0xFFE9EAEE),
    surface = Color(0xFF0C0D10),
    onSurface = Color(0xFFE9EAEE),
    surfaceVariant = Color(0xFF23252B),
    onSurfaceVariant = Color(0xFFA6AAB4),
    surfaceContainerLowest = Color(0xFF08090B),
    surfaceContainerLow = Color(0xFF14151A),
    surfaceContainer = Color(0xFF18191F),
    surfaceContainerHigh = Color(0xFF1F2128),
    surfaceContainerHighest = Color(0xFF282A32),
    outline = Color(0xFF5E626C),
    outlineVariant = Color(0xFF2D3038),
)

private val LightColors = lightColorScheme(
    primary = Color(0xFFB4431A),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFDBCD),
    onPrimaryContainer = Color(0xFF390C00),
    secondary = Color(0xFF77574A),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFFFDBCD),
    onSecondaryContainer = Color(0xFF2C160C),
    tertiary = Color(0xFF1A6FA3),
    background = Color(0xFFF8F7F5),
    onBackground = Color(0xFF1B1B1F),
    surface = Color(0xFFF8F7F5),
    onSurface = Color(0xFF1B1B1F),
    surfaceVariant = Color(0xFFE6E3E0),
    onSurfaceVariant = Color(0xFF4A4746),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF2F0EE),
    surfaceContainer = Color(0xFFECEAE7),
    surfaceContainerHigh = Color(0xFFE6E4E1),
    surfaceContainerHighest = Color(0xFFE0DEDB),
    outline = Color(0xFF7A7672),
    outlineVariant = Color(0xFFCBC6C2),
)

val LocalDarkTheme = staticCompositionLocalOf { true }

@Composable
fun SteamShelfTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalDarkTheme provides darkTheme) {
        MaterialTheme(colorScheme = if (darkTheme) DarkColors else LightColors, content = content)
    }
}
