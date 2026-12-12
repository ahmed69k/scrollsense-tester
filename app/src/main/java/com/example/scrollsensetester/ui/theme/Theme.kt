package com.example.scrollsensetester.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

// Same structure as ScrollSense's theme, in blue. No dynamic colour, so the brand always shows.
private val DarkColorScheme = darkColorScheme(
    primary = Blue300,
    onPrimary = Blue950,
    primaryContainer = Color(0xFF1E3A6E),
    onPrimaryContainer = Blue100,
    secondary = Sky300,
    onSecondary = Color(0xFF082F49),
    secondaryContainer = Color(0xFF0C3A5C),
    onSecondaryContainer = Color(0xFFE0F2FE),
    background = Night950,
    onBackground = Night100,
    surface = Night900,
    onSurface = Night100,
    surfaceVariant = Night850,
    onSurfaceVariant = Night400,
    surfaceContainer = Night900,
    surfaceContainerLow = Night900,
    surfaceContainerHigh = Night850,
    outline = Night700,
    outlineVariant = Color(0x29FFFFFF),
    error = HarmRedDark,
    onError = Color(0xFF4C0519)
)

private val LightColorScheme = lightColorScheme(
    primary = Blue600,
    onPrimary = Color.White,
    primaryContainer = Blue100,
    onPrimaryContainer = Blue900,
    secondary = Sky600,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE0F2FE),
    onSecondaryContainer = Color(0xFF0C4A6E),
    background = Mist50,
    onBackground = Mist900,
    surface = Color.White,
    onSurface = Mist900,
    surfaceVariant = Mist100,
    onSurfaceVariant = Mist600,
    surfaceContainer = Color.White,
    surfaceContainerLow = Color.White,
    surfaceContainerHigh = Mist100,
    outline = Mist200,
    outlineVariant = Color(0x1F172554),
    error = HarmRedLight,
    onError = Color.White
)

@Immutable
data class FeatureColors(
    val harm: Color,
    val brandGradient: List<Color>
)

private val DarkFeatureColors = FeatureColors(harm = HarmRedDark, brandGradient = listOf(Blue400, Blue600))
private val LightFeatureColors = FeatureColors(harm = HarmRedLight, brandGradient = listOf(Blue400, Blue600))

val LocalFeatureColors = staticCompositionLocalOf { LightFeatureColors }

/** Shortcut: `AppColors.harm` etc. */
object AppColors {
    val current: FeatureColors
        @Composable @ReadOnlyComposable get() = LocalFeatureColors.current
    val harm: Color @Composable @ReadOnlyComposable get() = current.harm
}

@Composable
fun ScrollSenseTesterTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme
    val features = if (darkTheme) DarkFeatureColors else LightFeatureColors

    CompositionLocalProvider(LocalFeatureColors provides features) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = Typography,
            content = content
        )
    }
}
