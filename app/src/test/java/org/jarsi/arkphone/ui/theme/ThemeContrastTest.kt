package org.jarsi.arkphone.ui.theme

import android.content.Context
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import org.jarsi.arkphone.ui.incall.*
import androidx.test.core.app.ApplicationProvider
import org.jarsi.arkphone.ui.components.templateCardColors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * WCAG 2.1 contrast requirements for the static dark scheme (API 26-30).
 * AAA: normal text >= 7:1, large text >= 4.5:1; non-text UI >= 3:1.
 * The host dynamic schemes cover Android defaults, not every OEM wallpaper.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ThemeContrastTest {

    private fun Color.relativeLuminance(): Double {
        fun channel(c: Float): Double {
            val v = c.toDouble()
            return if (v <= 0.03928) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(red) + 0.7152 * channel(green) + 0.0722 * channel(blue)
    }

    private fun contrast(a: Color, b: Color): Double {
        val lighter = max(a.relativeLuminance(), b.relativeLuminance())
        val darker = min(a.relativeLuminance(), b.relativeLuminance())
        return (lighter + 0.05) / (darker + 0.05)
    }

    private fun assertContrastAtLeast(expected: Double, foreground: Color, background: Color, label: String) {
        val ratio = contrast(foreground, background)
        assertTrue(
            "$label contrast %.2f is below required %.1f".format(ratio, expected),
            ratio >= expected,
        )
    }

    private val scheme = ArkDarkColorScheme

    @Test fun defaultCallScreenKeepsAllThemeColours() {
        for (base in listOf(scheme, lightColorScheme(), darkColorScheme())) {
            org.junit.Assert.assertSame(base, callScheme(base, null, false))
        }
    }

    @Test
    fun callContentControlsAndBarsStayLegibleEvenOnWhitePictures() {
        assertEquals(Color(0xAD000000), PictureVeil)
        assertEquals(org.jarsi.arkphone.looks.lookColors, callColors.keys)
        for (base in listOf(scheme, lightColorScheme(), darkColorScheme())) {
            for (id in callColors.keys + listOf(null)) for (photo in listOf(false, true)) {
                val colors = callScheme(base, id, photo)
                val back = if (photo) PictureVeil.compositeOver(Color.White) else colors.surface
                val darkText = id in listOf("taivas", "minttu", "hiekka", "laventeli")
                if (photo || id != null) {
                    assertEquals(if (!photo && darkText) Color(0xFF111318) else Color.White, colors.onSurface)
                    val toggles = lookToggleColors(colors)
                    val disabled = toggles.disabledContentColor
                    val fill = toggles.disabledContainerColor
                    assertEquals(1f, fill.alpha)
                    assertEquals(1f, disabled.alpha)
                    assertTrue(disabled != toggles.contentColor && fill != toggles.containerColor)
                    assertContrastAtLeast(4.5, disabled, fill, "disabled Hold $id")
                    assertContrastAtLeast(4.5, colors.onSurface, back, "disabled Hold outline $id")
                }
                assertContrastAtLeast(if (photo) 7.8 else 4.5, colors.onSurface, back, "caller and DTMF $id")
                assertContrastAtLeast(4.5, if (darkBars(colors)) Color.Black else Color.White, back, "system icons")
                assertContrastAtLeast(4.5, colors.onSurface, colors.surfaceContainerHigh, "keypad")
                assertContrastAtLeast(4.5, colors.onSurfaceVariant, colors.surfaceContainerHigh, "letters")
                assertContrastAtLeast(4.5, colors.onPrimaryContainer, colors.primaryContainer, "avatar and toggle")
                assertContrastAtLeast(4.5, colors.onPrimary, colors.primary, "selected")
                assertContrastAtLeast(4.5, Color.White, CallGreen, "answer")
                assertContrastAtLeast(4.5, Color.White, CallDeclineRed, "decline or end")
            }
        }
    }

    @Test
    fun bodyTextMeetsAaa() {
        assertContrastAtLeast(7.0, scheme.onSurface, scheme.surface, "onSurface/surface")
        assertContrastAtLeast(7.0, scheme.onSurfaceVariant, scheme.surface, "onSurfaceVariant/surface")
        assertContrastAtLeast(7.0, scheme.onBackground, scheme.background, "onBackground/background")
    }

    @Test
    @Config(sdk = [31, 35])
    fun templateTextMeetsAaaOnTheActualCardIncludingLowContrastPalettes() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val palettes = listOf(scheme, lightColorScheme(), darkColorScheme(),
            dynamicDarkColorScheme(context), dynamicLightColorScheme(context))
        val muted = Color(0xFF888888)
        val stressed = (0..255).map {
            scheme.copy(surfaceContainerHigh = Color(it, it, it), onSurface = muted, onSurfaceVariant = muted)
        }
        for (palette in palettes + stressed) {
            val card = templateCardColors(palette)
            assertContrastAtLeast(7.0, card.title, card.container, "template title")
            assertContrastAtLeast(7.0, card.preview, card.container, "template preview")
            if (contrast(palette.onSurfaceVariant, palette.surfaceContainerHigh) >= 7.0) {
                assertEquals(palette.onSurfaceVariant, card.preview)
            }
        }
    }

    @Test
    fun dialpadFieldAndKeysMeetAaa() {
        assertContrastAtLeast(7.0, scheme.onSurface, scheme.surfaceContainerHigh, "onSurface/surfaceContainerHigh")
        assertContrastAtLeast(
            7.0,
            scheme.onSurfaceVariant,
            scheme.surfaceContainerHigh,
            "onSurfaceVariant/surfaceContainerHigh",
        )
    }

    @Test
    fun dialpadFieldBorderIsVisibleOnBothBackgrounds() {
        assertContrastAtLeast(3.0, scheme.outline, scheme.surface, "outline/surface")
        assertContrastAtLeast(3.0, scheme.outline, scheme.surfaceContainerHigh, "outline/surfaceContainerHigh")
    }

    @Test
    fun fixedCallActionColorsCarryWhiteIconsClearly() {
        assertContrastAtLeast(4.5, Color.White, CallGreen, "white/CallGreen")
        assertContrastAtLeast(4.5, Color.White, CallDeclineRed, "white/CallDeclineRed")
    }

    @Test
    fun buttonsAndBadgesMeetAaaForLargeElements() {
        assertContrastAtLeast(4.5, scheme.onPrimary, scheme.primary, "onPrimary/primary")
        assertContrastAtLeast(4.5, scheme.onPrimaryContainer, scheme.primaryContainer, "onPrimaryContainer/primaryContainer")
        assertContrastAtLeast(7.0, scheme.error, scheme.surface, "error/surface")
        assertContrastAtLeast(4.5, scheme.onSecondary, scheme.secondary, "onSecondary/secondary")
        assertContrastAtLeast(
            4.5,
            scheme.onSecondaryContainer,
            scheme.secondaryContainer,
            "onSecondaryContainer/secondaryContainer",
        )
    }

    @Test
    fun handsetTintsMeetContrastOnSurfaceAndCardWithoutChangingButtonGreen() {
        assertEquals(Color(0xFF188038), CallGreen)
        assertEquals(Color(0xFF19843A), CallIconGreen)
        for (scheme in listOf(ArkDarkColorScheme, lightColorScheme(), darkColorScheme())) {
            for (background in listOf(scheme.surface, scheme.surfaceContainerHigh)) {
                val actual = callIconTint(background)
                assertContrastAtLeast(3.0, actual, background, "handset")
                if (contrast(CallGreen, background) >= 3) assertEquals(CallGreen, actual)
            }
        }
        val card = ArkDarkColorScheme.surfaceContainerHigh
        assertTrue(contrast(Color(0xFF198339), card) < 3)
        assertEquals(CallIconGreen, callIconTint(card))
        for (gray in 0..255) {
            val background = Color(gray, gray, gray)
            val actual = callIconTint(background)
            if (contrast(CallGreen, background) >= 3) assertEquals(CallGreen, actual)
            if (gray <= 75 || gray >= 210) assertContrastAtLeast(3.0, actual, background, "gray $gray")
        }
    }

    @Test
    fun arkBlueKeepsItsHueAndMeetsContrastOnLightAndDarkCards() {
        val blue = Color(0xFF1E8FE0)
        val light = Color(0xFFE6E7EF)
        assertTrue(contrast(blue, light) < 3)
        assertTrue(arkCallIconTint(light).blue < blue.blue)
        assertEquals(blue, arkCallIconTint(ArkDarkColorScheme.surfaceContainerHigh))
        val backgrounds = listOf(light, lightColorScheme().surfaceContainerHigh, darkColorScheme().surfaceContainerHigh)
        for (background in backgrounds + (0..255).map { Color(it, it, it) }) {
            val tint = arkCallIconTint(background)
            assertContrastAtLeast(3.0, tint, background, "ARK icon on $background")
            if (contrast(blue, background) >= 3) assertEquals(blue, tint)
            assertTrue(tint.blue > tint.green && tint.green > tint.red)
            assertEquals((143f - 30) / (224 - 30), (tint.green - tint.red) / (tint.blue - tint.red), 0.02f)
        }
    }

    @Test
    @Config(sdk = [31, 35])
    fun dynamicSystemLightAndDarkHandsetsMeetContrastOnTopBarsAndCards() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        for (scheme in listOf(dynamicLightColorScheme(context), dynamicDarkColorScheme(context))) {
            for (background in listOf(scheme.surface, scheme.surfaceContainerHigh)) {
                val actual = callIconTint(background)
                assertContrastAtLeast(3.0, arkCallIconTint(background), background, "dynamic ARK icon")
                assertContrastAtLeast(3.0, actual, background, "dynamic handset on $background")
                if (contrast(CallGreen, background) >= 3) assertEquals(CallGreen, actual)
            }
        }
    }
}
