package com.rawcam.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * RawCam identity: near-black ink, a single restrained gold accent, warm neutral
 * text. Deliberately flat — no gradients, no elevation theatre. The palette is
 * the only decoration; everything else is typography and spacing.
 */
object RawCamColors {
    val Ink = Color(0xFF0B0B0D)
    val InkRaised = Color(0xFF141417)
    val InkLine = Color(0xFF24242A)
    val Gold = Color(0xFFC9A227)
    val GoldBright = Color(0xFFE7C55C)
    val TextPrimary = Color(0xFFF2F1EC)
    val TextSecondary = Color(0xFF9B9A94)
    val Good = Color(0xFF5FB37A)
    val Warn = Color(0xFFD9A441)
    val Bad = Color(0xFFD2604F)
}

private val RawCamDark = darkColorScheme(
    primary = RawCamColors.Gold,
    onPrimary = RawCamColors.Ink,
    secondary = RawCamColors.GoldBright,
    background = RawCamColors.Ink,
    onBackground = RawCamColors.TextPrimary,
    surface = RawCamColors.InkRaised,
    onSurface = RawCamColors.TextPrimary,
    surfaceVariant = RawCamColors.InkRaised,
    onSurfaceVariant = RawCamColors.TextSecondary,
    outline = RawCamColors.InkLine,
    error = RawCamColors.Bad
)

@Composable
fun RawCamTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    // RawCam is dark-only for now: the preview is the hero and a light chrome
    // around a video surface washes out the image.
    MaterialTheme(colorScheme = RawCamDark, content = content)
}
