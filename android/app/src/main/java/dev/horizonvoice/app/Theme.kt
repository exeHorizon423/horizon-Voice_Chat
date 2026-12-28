package dev.horizonvoice.app

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val Navy = Color(0xFF0B1E2D)
val Panel = Color(0xFF12304A)
val Teal = Color(0xFF2EC4B6)
val Danger = Color(0xFFDC2626)
val Good = Color(0xFF22C55E)
val Muted = Color(0xFF9FB3C8)

@Composable
fun HorizonTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Teal,
            onPrimary = Navy,
            secondary = Teal,
            background = Navy,
            onBackground = Color.White,
            surface = Panel,
            onSurface = Color.White,
            error = Danger,
        ),
        content = content,
    )
}
