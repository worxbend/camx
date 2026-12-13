package dev.camx.remote.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val Champagne = Color(0xFFC9A36A)
private val ChampagneDeep = Color(0xFFA88450)
val Bronze = Color(0xFF7D5D34)
val OnChampagne = Color(0xFF1E160A)
val LensCenter = Color(0xFF16171A)
val StopRed = Color(0xFFD7392E)
val Amber = Color(0xFFC98A1B)
const val DISABLED_ALPHA = 0.45f
// Dark stop stays above 5:1 contrast against OnChampagne across the full GradientButton surface.
val ChampagneGradient = Brush.linearGradient(listOf(Champagne, ChampagneDeep))

private val Light = lightColorScheme(
    primary = Bronze,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFF3E6D2),
    onPrimaryContainer = Color(0xFF3A2A12),
    secondary = Color(0xFF6E6558),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFECE6DC),
    onSecondaryContainer = Color(0xFF2A251E),
    background = Color(0xFFF7F5F1),
    onBackground = Color(0xFF1D1B18),
    surface = Color(0xFFF7F5F1),
    onSurface = Color(0xFF1D1B18),
    surfaceVariant = Color(0xFFE7E2DA),
    onSurfaceVariant = Color(0xFF5E5850),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF2EFEA),
    surfaceContainer = Color(0xFFEDE9E3),
    surfaceContainerHigh = Color(0xFFE7E3DC),
    surfaceContainerHighest = Color(0xFFE1DCD4),
    outline = Color(0xFF8F887E),
    outlineVariant = Color(0xFFD6D0C6),
    error = Color(0xFFB3261E),
)

private val Dark = darkColorScheme(
    primary = Champagne,
    onPrimary = Color(0xFF2B1F0C),
    primaryContainer = Color(0xFF4A3A22),
    onPrimaryContainer = Color(0xFFF3E6D2),
    secondary = Color(0xFFCFC5B6),
    onSecondary = Color(0xFF353026),
    secondaryContainer = Color(0xFF34312C),
    onSecondaryContainer = Color(0xFFECE6DC),
    background = Color(0xFF111214),
    onBackground = Color(0xFFECE8E2),
    surface = Color(0xFF111214),
    onSurface = Color(0xFFECE8E2),
    surfaceVariant = Color(0xFF2E3034),
    onSurfaceVariant = Color(0xFFB9B2A8),
    surfaceContainerLowest = Color(0xFF0C0D0E),
    surfaceContainerLow = Color(0xFF18191B),
    surfaceContainer = Color(0xFF1D1E21),
    surfaceContainerHigh = Color(0xFF25272A),
    surfaceContainerHighest = Color(0xFF2E3034),
    outline = Color(0xFF7F7A72),
    outlineVariant = Color(0xFF3C3E42),
    error = Color(0xFFF2B8B5),
)

private val CamxShapes = Shapes(
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

private val base = Typography()
private val CamxType = base.copy(
    displaySmall = base.displaySmall.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.5).sp),
    headlineMedium = base.headlineMedium.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.25).sp),
    titleLarge = base.titleLarge.copy(fontWeight = FontWeight.SemiBold),
    labelLarge = base.labelLarge.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.2.sp),
)

/** Precomputed tabular-figure styles so live numeric readouts do not jitter or allocate on recomposition. */
val NumericHeadlineStyle: TextStyle = CamxType.headlineMedium.copy(fontFeatureSettings = "tnum")
val NumericTitleSmallStyle: TextStyle = CamxType.titleSmall.copy(fontFeatureSettings = "tnum")
val NumericLabelSmallStyle: TextStyle = CamxType.labelSmall.copy(fontFeatureSettings = "tnum")

@Composable
fun CamxTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) Dark else Light,
        shapes = CamxShapes,
        typography = CamxType,
        content = content,
    )
}
