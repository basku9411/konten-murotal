package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val KangbasDarkColorScheme =
  darkColorScheme(
    primary = EmeraldPrimary,
    onPrimary = ObsidianBg,
    secondary = EmeraldDark,
    background = ObsidianBg,
    onBackground = TextPrimary,
    surface = ObsidianSurface,
    onSurface = TextPrimary,
    surfaceVariant = ObsidianCard,
    onSurfaceVariant = TextSecondary,
  )

@Composable
fun MyApplicationTheme(
  content: @Composable () -> Unit,
) {
  MaterialTheme(
    colorScheme = KangbasDarkColorScheme,
    typography = Typography,
    content = content,
  )
}
