package com.marvis.ai.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color

/** OLED dark, always, whatever the phone's setting. Amber-gold accent. Contrast on the background: text 17:1, secondary 8:1, accent 11:1. */
val MarvisBgTop = Color(0xFF05070A)
val MarvisBgBottom = Color(0xFF05070A)
val MarvisSurface = Color(0xFF0D1015)
val MarvisAccent = Color(0xFFFFB300)
val MarvisAccentDeep = Color(0xFFFF6F00)
val MarvisText = Color(0xFFF2F2F2)
val MarvisTextDim = Color(0xFFA0A0A0)

private val MarvisColors = darkColorScheme(
    primary = MarvisAccent, onPrimary = MarvisBgTop,
    secondary = MarvisAccentDeep, onSecondary = MarvisBgTop,
    background = MarvisBgTop, onBackground = MarvisText,
    surface = MarvisSurface, onSurface = Color(0xFFE6E6E6),
    surfaceVariant = Color(0xFF151A21), onSurfaceVariant = MarvisTextDim,
    outline = Color(0xFF5A6470), outlineVariant = Color(0xFF232A33),
    error = Color(0xFFFF6B6B), onError = MarvisBgTop,
    surfaceContainer = MarvisSurface, surfaceContainerHigh = Color(0xFF151A21), surfaceContainerHighest = Color(0xFF1B212A),
)

/**
 * Compose's default text colour is BLACK unless something provides a content colour; that is what made labels invisible
 * on the dark background. The theme now wraps everything in a Surface that provides onBackground, so even a bare Text()
 * is light on dark.
 */
@Composable
fun MarvisTheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = MarvisColors) {
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background, contentColor = MaterialTheme.colorScheme.onBackground) {
        content()
    }
}
