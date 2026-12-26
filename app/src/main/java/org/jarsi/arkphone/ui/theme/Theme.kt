package org.jarsi.arkphone.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.jarsi.arkphone.ui.components.LocalSearchEngine
import org.jarsi.arkphone.data.SettingsCache
import org.jarsi.arkphone.telecom.CallRouter
import org.jarsi.arkphone.telecom.CallRoutes
import kotlin.math.roundToInt

/** Fixed call-action colors, independent of the theme, like in stock dialers. */
val CallGreen = Color(0xFF188038)
// First same-hue sRGB step to reach 3:1 on Material's dark high card (#2B2930).
internal val CallIconGreen = Color(0xFF19843A)

internal val WhatsAppDarkContainer = Color(0xFF153D29)
internal val WhatsAppOnDarkContainer = Color(0xFFC0F8CD)
internal val WhatsAppLightContainer = Color(0xFFDCF9E2)
internal val WhatsAppOnLightContainer = Color(0xFF075C2C)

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

private val ArkBlue = Color(0xFF1E8FE0)

/** Move toward white or black along the same sRGB hue until the icon reaches 3:1. */
internal fun arkCallIconTint(surface: Color): Color {
    val background = surface.luminance() + 0.05f
    val original = ArkBlue.luminance() + 0.05f
    if (original >= 3 * background || background >= 3 * original) return ArkBlue
    // At 0.18 relative luminance, white and black have nearly equal contrast.
    val lighten = background < 0.18f + 0.05f
    val destination = if (lighten) 255 else 0
    fun shade(step: Int): Color {
        fun channel(value: Int) = value + ((destination - value) * step / 255f).roundToInt()
        return Color(channel(30), channel(143), channel(224))
    }
    var low = 1
    var high = 255
    while (low < high) {
        val mid = (low + high) / 2
        val luminance = shade(mid).luminance() + 0.05f
        val enough = if (lighten) luminance >= 3 * background else background >= 3 * luminance
        if (enough) high = mid else low = mid + 1
    }
    return shade(low)
}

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

internal val LocalCallRoutes = compositionLocalOf<CallRoutes?> { null }

/** Restart the cold route flow even after a pause without a stop, so the mic grant is read again. */
@Composable
internal fun ArkPhoneTheme(
    callRouter: CallRouter,
    settingsCache: SettingsCache? = null,
    content: @Composable () -> Unit,
) {
    val initial = remember(callRouter) { callRouter.currentRoutes }
    val routes by callRouter.routes.collectAsStateWithLifecycle(
        initialValue = initial,
        minActiveState = Lifecycle.State.RESUMED,
    )
    val engine = settingsCache?.loadedSettings?.collectAsStateWithLifecycle(initialValue = null)?.value?.searchEngine
    CompositionLocalProvider(LocalCallRoutes provides routes, LocalSearchEngine provides engine) {
        ArkPhoneTheme(content)
    }
}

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
