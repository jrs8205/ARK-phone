package org.jarsi.arkphone.ui.incall

import androidx.annotation.StringRes
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.IconToggleButtonColors
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.jarsi.arkphone.R

internal val PictureVeil = Color(0xAD000000)
private val ink = Color(0xFF111318)

internal data class CallColor(@StringRes val name: Int, val background: Color, val content: Color)

internal val callColors = mapOf(
    "meri" to CallColor(R.string.look_meri, Color(0xFF00497D), Color.White),
    "metsa" to CallColor(R.string.look_metsa, Color(0xFF153D29), Color.White),
    "liuske" to CallColor(R.string.look_liuske, Color(0xFF263141), Color.White),
    "luumu" to CallColor(R.string.look_luumu, Color(0xFF513C65), Color.White),
    "taivas" to CallColor(R.string.look_taivas, Color(0xFFD0E4FF), ink),
    "minttu" to CallColor(R.string.look_minttu, Color(0xFFC0F8CD), ink),
    "hiekka" to CallColor(R.string.look_hiekka, Color(0xFFFFE0AC), ink),
    "laventeli" to CallColor(R.string.look_laventeli, Color(0xFFEFDAFF), ink),
)

internal fun darkBars(colors: ColorScheme) = colors.onSurface.luminance() < 0.18f

/** Opaque greys keep disabled Hold legible even over a bright picture. */
internal fun lookToggleColors(colors: ColorScheme): IconToggleButtonColors {
    val darkBackground = colors.onSurface == Color.White
    return IconToggleButtonColors(
        containerColor = colors.primaryContainer, contentColor = colors.onPrimaryContainer,
        checkedContainerColor = colors.primary, checkedContentColor = colors.onPrimary,
        disabledContainerColor = if (darkBackground) Color(0xFF333333) else Color(0xFFE0E0E0),
        disabledContentColor = if (darkBackground) Color(0xFFA8A8A8) else Color(0xFF595959),
    )
}

/** Keep the default surface from the theme. Opaque keys and toggles have
 * their own pairs even on a dynamic palette or over a high-detail picture. */
internal fun callScheme(base: ColorScheme, id: String?, picture: Boolean): ColorScheme {
    val swatch = id?.let(callColors::get)
    val back = if (picture) ink else swatch?.background ?: return base
    val text = if (picture) Color.White else swatch!!.content
    val key = if (text == Color.White) Color(0xFF263141) else Color(0xFFD0E4FF)
    return base.copy(
        surface = back, onSurface = text, onSurfaceVariant = text, surfaceContainerHigh = key,
        primaryContainer = key, onPrimaryContainer = text, primary = text, onPrimary = key,
    )
}
