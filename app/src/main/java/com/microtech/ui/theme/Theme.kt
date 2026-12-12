package com.microtech.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColorScheme = lightColorScheme(
    primary = InstrumentTeal,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE3F4ED),
    onPrimaryContainer = Color(0xFF00201A),
    inversePrimary = InstrumentTealLight,
    secondary = Color(0xFF4C635C),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFCFE9DF),
    onSecondaryContainer = Color(0xFF092019),
    tertiary = SignalAmber,
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFFE4C2),
    onTertiaryContainer = Color(0xFF261900),
    error = AlertRed,
    onError = Color.White,
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    background = LightBackground,
    onBackground = LightInk,
    surface = LightSurface,
    onSurface = LightInk,
    surfaceVariant = LightSurfaceVariant,
    onSurfaceVariant = LightMutedInk,
    surfaceTint = InstrumentTeal,
    surfaceDim = LightSurfaceDim,
    surfaceBright = LightSurfaceBright,
    surfaceContainerLowest = LightSurfaceContainerLowest,
    surfaceContainerLow = LightSurfaceContainerLow,
    surfaceContainer = LightSurfaceContainer,
    surfaceContainerHigh = LightSurfaceContainerHigh,
    surfaceContainerHighest = LightSurfaceContainerHighest,
    inverseSurface = LightInverseSurface,
    inverseOnSurface = LightInverseOnSurface,
    outline = LightOutline,
    outlineVariant = LightOutlineVariant,
    scrim = Color.Black,
)

private val DarkColorScheme = darkColorScheme(
    primary = InstrumentTealLight,
    onPrimary = Color(0xFF00382F),
    primaryContainer = Color(0xFF203D35),
    onPrimaryContainer = Color(0xFF78F8DC),
    inversePrimary = InstrumentTeal,
    secondary = Color(0xFFB4CCC2),
    onSecondary = Color(0xFF20352F),
    secondaryContainer = Color(0xFF364B45),
    onSecondaryContainer = Color(0xFFCFE9DF),
    tertiary = SignalAmberDark,
    onTertiary = Color(0xFF412D00),
    tertiaryContainer = Color(0xFF493625),
    onTertiaryContainer = Color(0xFFFFDEA3),
    error = AlertRedDark,
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    background = DarkBackground,
    onBackground = DarkInk,
    surface = DarkSurface,
    onSurface = DarkInk,
    surfaceVariant = DarkSurfaceVariant,
    onSurfaceVariant = DarkMutedInk,
    surfaceTint = InstrumentTealLight,
    surfaceDim = DarkSurfaceDim,
    surfaceBright = DarkSurfaceBright,
    surfaceContainerLowest = DarkSurfaceContainerLowest,
    surfaceContainerLow = DarkSurfaceContainerLow,
    surfaceContainer = DarkSurfaceContainer,
    surfaceContainerHigh = DarkSurfaceContainerHigh,
    surfaceContainerHighest = DarkSurfaceContainerHighest,
    inverseSurface = DarkInverseSurface,
    inverseOnSurface = DarkInverseOnSurface,
    outline = DarkOutline,
    outlineVariant = DarkOutlineVariant,
    scrim = Color.Black,
)

@Composable
fun MicroTechTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme,
        typography = Typography,
        shapes = InstrumentShapes,
        content = content,
    )
}
