package app.nasaqdeck.android.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val NasaqObsidian = Color(0xFF090F1A)
val NasaqSurface = Color(0xFF111B2E)
val NasaqSurfaceAlt = Color(0xFF182640)
val NasaqTeal = Color(0xFF14B8A6)
val NasaqGold = Color(0xFFE8C988)
val NasaqText = Color(0xFFF1F5F9)
val NasaqMuted = Color(0xFF94A3B8)

private val NasaqColorScheme = darkColorScheme(
    primary = NasaqTeal,
    onPrimary = Color(0xFF042F2E),
    secondary = NasaqGold,
    onSecondary = Color(0xFF1E1B0C),
    background = NasaqObsidian,
    onBackground = NasaqText,
    surface = NasaqSurface,
    onSurface = NasaqText,
    surfaceVariant = NasaqSurfaceAlt,
    onSurfaceVariant = NasaqMuted
)

@Composable
fun NasaqDeckTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = NasaqColorScheme,
        content = content
    )
}
