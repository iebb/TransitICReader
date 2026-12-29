package ad.neko.cardbal.android.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

// Neutral surfaces with one accent, so the card faces carry the colour. The scheme is fixed
// rather than taken from the wallpaper, which can clash with the cards.
private val LightScheme = lightColorScheme(
    primary = Color(0xFF006A67),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD3EBE9),
    onPrimaryContainer = Color(0xFF00302E),
    secondary = Color(0xFF55595E),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFDDE9E8),
    onSecondaryContainer = Color(0xFF10302E),
    tertiary = Color(0xFF3D5A80),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFDCE6F3),
    onTertiaryContainer = Color(0xFF13273F),
    background = Color(0xFFF3F3F6),
    onBackground = Color(0xFF17181A),
    surface = Color(0xFFF3F3F6),
    onSurface = Color(0xFF17181A),
    surfaceVariant = Color(0xFFE4E5E9),
    onSurfaceVariant = Color(0xFF5B5E64),
    surfaceTint = Color(0xFF006A67),
    outline = Color(0xFF787B81),
    outlineVariant = Color(0xFFDADBE0),
    surfaceBright = Color.White,
    surfaceDim = Color(0xFFDDDEE2),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color.White,
    surfaceContainer = Color(0xFFFAFAFC),
    surfaceContainerHigh = Color(0xFFEAEAEE),
    surfaceContainerHighest = Color(0xFFE4E4E9),
)

private val DarkScheme = darkColorScheme(
    primary = Color(0xFF6FD6D0),
    onPrimary = Color(0xFF003735),
    primaryContainer = Color(0xFF124543),
    onPrimaryContainer = Color(0xFFC4F2EF),
    secondary = Color(0xFFC3C7CC),
    onSecondary = Color(0xFF2B2F33),
    secondaryContainer = Color(0xFF2A403F),
    onSecondaryContainer = Color(0xFFD3EBE9),
    tertiary = Color(0xFFABC7EB),
    onTertiary = Color(0xFF13304F),
    tertiaryContainer = Color(0xFF2B4666),
    onTertiaryContainer = Color(0xFFDCE6F3),
    background = Color(0xFF0E0F10),
    onBackground = Color(0xFFECEDEF),
    surface = Color(0xFF0E0F10),
    onSurface = Color(0xFFECEDEF),
    surfaceVariant = Color(0xFF33353A),
    onSurfaceVariant = Color(0xFFABAEB5),
    surfaceTint = Color(0xFF6FD6D0),
    outline = Color(0xFF85888F),
    outlineVariant = Color(0xFF34363B),
    surfaceBright = Color(0xFF3A3C40),
    surfaceDim = Color(0xFF0E0F10),
    surfaceContainerLowest = Color(0xFF08090A),
    surfaceContainerLow = Color(0xFF1B1C1F),
    surfaceContainer = Color(0xFF17181A),
    surfaceContainerHigh = Color(0xFF26282B),
    surfaceContainerHighest = Color(0xFF303236),
)

private val CardBalShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(24.dp),
)

/** The device's own font, with weight kept for titles. */
private val CardBalTypography = Typography().let { base ->
    base.copy(
        headlineLarge = base.headlineLarge.copy(fontWeight = FontWeight.Bold),
        headlineMedium = base.headlineMedium.copy(fontWeight = FontWeight.Bold),
        headlineSmall = base.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
        titleLarge = base.titleLarge.copy(fontWeight = FontWeight.SemiBold),
    )
}

@Composable
fun CardBalTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkScheme else LightScheme,
        typography = CardBalTypography,
        shapes = CardBalShapes,
        content = content,
    )
}
