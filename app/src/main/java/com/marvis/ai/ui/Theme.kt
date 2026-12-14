package com.marvis.ai.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** Pure OLED black with charcoal surfaces and a glowing cyan accent. Marvis is always dark, whatever the phone's setting. */
val MarvisBgTop = Color(0xFF000000)
val MarvisBgBottom = Color(0xFF020609)
val MarvisSurface = Color(0xFF070B10)
val MarvisAccent = Color(0xFF2EE6D6)
val MarvisTextDim = Color(0xFF9FB0BC)          // 8:1 contrast on black

@Composable
fun MarvisTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = darkColorScheme(
        primary = MarvisAccent, onPrimary = Color.Black,
        secondary = Color(0xFF7CC7FF), onSecondary = Color.Black,
        background = MarvisBgTop, onBackground = Color(0xFFE8F1F4),
        surface = MarvisSurface, onSurface = Color(0xFFE8F1F4),
        surfaceVariant = Color(0xFF0D141C), onSurfaceVariant = Color(0xFFB4C2CC),
        outline = Color(0xFF4F6678), outlineVariant = Color(0xFF1B2832),
        error = Color(0xFFFF6B81), onError = Color.Black,
    ),
    content = content)
