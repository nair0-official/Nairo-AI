package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val NairoDarkColorScheme = darkColorScheme(
    primary = NairoCyan,
    onPrimary = NairoObsidian,
    primaryContainer = NairoCyanDeep,
    onPrimaryContainer = NairoCyan,
    secondary = NairoIndigo,
    onSecondary = Color.White,
    secondaryContainer = NairoIndigoDeep,
    onSecondaryContainer = NairoIndigo,
    tertiary = NairoEmerald,
    onTertiary = NairoObsidian,
    tertiaryContainer = NairoEmeraldDeep,
    onTertiaryContainer = NairoEmerald,
    background = NairoObsidian,
    onBackground = NairoTextPrimary,
    surface = NairoSurface,
    onSurface = NairoTextPrimary,
    surfaceVariant = NairoSurfaceElevated,
    onSurfaceVariant = NairoTextSecondary,
    surfaceContainerHigh = NairoSurfaceHighest,
    outline = NairoBorder,
    error = NairoCoral,
    onError = Color.White,
    errorContainer = NairoCoralDeep,
    onErrorContainer = NairoCoral
)

@Composable
fun NairoTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = NairoDarkColorScheme,
        typography = NairoTypography,
        content = content
    )
}
