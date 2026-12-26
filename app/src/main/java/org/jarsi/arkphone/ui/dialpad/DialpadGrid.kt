package org.jarsi.arkphone.ui.dialpad

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.jarsi.arkphone.R
import org.jarsi.arkphone.ui.components.rememberHaptics

private val dialpadRows = listOf(
    listOf('1' to "", '2' to "ABC", '3' to "DEF"),
    listOf('4' to "GHI", '5' to "JKL", '6' to "MNO"),
    listOf('7' to "PQRS", '8' to "TUV", '9' to "WXYZ"),
    listOf('*' to "", '0' to "+", '#' to ""),
)

@Composable
fun DialpadGrid(
    onKey: (Char) -> Unit,
    onVoicemail: () -> Unit = {},
    onSpeedDial: (Int) -> Unit = {},
    compact: Boolean = false,
    alignWithActions: Boolean = false,
) {
    val haptics = rememberHaptics()
    Column(verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 12.dp)) {
        dialpadRows.forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                row.forEach { (digit, letters) ->
                    DialpadKey(
                        digit = digit,
                        alignWithActions = alignWithActions,
                        letters = letters,
                        size = if (compact) 52.dp else 72.dp,
                        onKey = { key ->
                            haptics.keyTap()
                            onKey(key)
                        },
                        onLongPress = when (digit) {
                            '0' -> {
                                {
                                    haptics.longPress()
                                    onKey('+')
                                }
                            }
                            '1' -> {
                                {
                                    haptics.longPress()
                                    onVoicemail()
                                }
                            }
                            in '2'..'9' -> {
                                {
                                    haptics.longPress()
                                    onSpeedDial(digit.digitToInt())
                                }
                            }
                            // A no-op (not null) so combinedClickable consumes the long-press
                            // gesture instead of falling through to a plain click on release.
                            else -> {
                                {}
                            }
                        },
                        onLongPressLabel = when (digit) {
                            '0' -> stringResource(R.string.dialpad_long_press_plus)
                            '1' -> stringResource(R.string.dialpad_long_press_voicemail)
                            in '2'..'9' -> stringResource(R.string.dialpad_long_press_speed_dial)
                            else -> null
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun DialpadKey(
    digit: Char,
    alignWithActions: Boolean,
    letters: String,
    size: Dp,
    onKey: (Char) -> Unit,
    onLongPress: () -> Unit,
    onLongPressLabel: String? = null,
) {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier
            .then(if (alignWithActions) Modifier.width(72.dp).wrapContentWidth() else Modifier)
            .size(size)
            .clip(CircleShape)
            .combinedClickable(
                onClick = { onKey(digit) },
                onLongClick = onLongPress,
                onLongClickLabel = onLongPressLabel,
            ),
    ) {
        Box(contentAlignment = Alignment.Center) {
            val density = LocalDensity.current
            val keyDensity = if (alignWithActions) Density(density.density, density.fontScale.coerceAtMost(1.05f)) else density
            CompositionLocalProvider(LocalDensity provides keyDensity) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(text = digit.toString(), style = MaterialTheme.typography.headlineSmall)
                    if (letters.isNotEmpty()) {
                        Text(
                            text = letters,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}
