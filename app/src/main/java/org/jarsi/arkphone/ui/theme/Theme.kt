package org.jarsi.arkphone.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import kotlin.math.roundToInt

/** Fixed call-action colors, independent of the theme, like in stock dialers. */
val CallGreen = Color(0xFF188038)
// First same-hue sRGB step to reach 3:1 on Material's dark high card (#2B2930).
internal val CallIconGreen = Color(0xFF19843A)

/** Dynamic palettes vary. Keep the button green whenever the actual surface permits it. */
internal fun callIconTint(surface: Color): Color {
    val background = surface.luminance() + 0.05f
    val original = CallGreen.luminance() + 0.05f
    if (original >= 3 * background || background >= 3 * original) return CallGreen
    fun lighter(green: Int): Color = when (green) {
        132 -> CallIconGreen
        else -> Color((green * 24f / 128).roundToInt(), green, (green * 56f / 128).roundToInt())
    }
    // Increase value at fixed hue and saturation, minimizing the change in 8-bit steps.
    var low = 129
    var high = 255
    while (low < high) {
        val mid = (low + high) / 2
        if (lighter(mid).luminance() + 0.05f >= 3 * background) high = mid else low = mid + 1
    }
    return lighter(low)
}

val CallDeclineRed = Color(0xFFD32F2F)

/** Fallback scheme for devices without dynamic color (API 26-30). */
internal val ArkDarkColorScheme = darkColorScheme(
    primary = Color(0xFF9ECAFF),
    onPrimary = Color(0xFF003258),
    primaryContainer = Color(0xFF00497D),
    onPrimaryContainer = Color(0xFFD0E4FF),
    secondary = Color(0xFFBBC7DB),
    onSecondary = Color(0xFF263141),
    background = Color(0xFF111318),
    onBackground = Color(0xFFE1E2E8),
    surface = Color(0xFF111318),
    onSurface = Color(0xFFE1E2E8),
    surfaceVariant = Color(0xFF43474E),
    onSurfaceVariant = Color(0xFFC3C6CF),
)

@Composable
fun ArkPhoneTheme(content: @Composable () -> Unit) {
    val sdkInt = Build.VERSION.SDK_INT
    val darkTheme = useDarkTheme(systemDark = isSystemInDarkTheme(), sdkInt = sdkInt)
    val context = LocalContext.current
    val colorScheme = when {
        isDynamicColorAvailable(sdkInt) && darkTheme -> dynamicDarkColorScheme(context)
        isDynamicColorAvailable(sdkInt) -> dynamicLightColorScheme(context)
        else -> ArkDarkColorScheme
    }
    MaterialTheme(colorScheme = colorScheme, typography = ArkTypography, content = content)
}
