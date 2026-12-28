package org.jarsi.arkphone.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.jarsi.arkphone.data.MessageTemplate

/** The unnamed template already uses its first non-blank line as the title. */
internal val MessageTemplate.previewText: String?
    get() = when {
        text.isBlank() || text.trim() == title.trim() -> null
        name.isNotBlank() -> text
        else -> text.lineSequence().dropWhile(String::isBlank).drop(1)
            .joinToString("\n").takeUnless(String::isBlank)
    }

internal data class TemplateCardColors(val container: Color, val title: Color, val preview: Color)

internal fun templateCardColors(scheme: ColorScheme): TemplateCardColors {
    val surface = scheme.surfaceContainerHigh
    val background = surface.luminance() + 0.05f
    fun readable(color: Color): Boolean {
        val foreground = color.luminance() + 0.05f
        return maxOf(foreground, background) >= 7f * minOf(foreground, background)
    }
    val title = when {
        readable(scheme.onSurface) -> scheme.onSurface
        readable(Color.Black) -> Color.Black
        readable(Color.White) -> Color.White
        // No text color can reach 7:1 on a mid-tone surface.
        else -> return TemplateCardColors(Color(0xFF263141), Color.White, Color(0xFFC3C6CF))
    }
    val variant = scheme.onSurfaceVariant
    val preview = if (readable(variant)) variant else {
        (1..9).asSequence().map { lerp(variant, title, it / 10f) }.firstOrNull(::readable) ?: title
    }
    return TemplateCardColors(surface, title, preview)
}

@Composable
internal fun MessageTemplateCard(
    title: String,
    preview: String? = null,
    enabled: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val colors = remember(scheme) { templateCardColors(scheme) }
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        shape = MaterialTheme.shapes.large,
        color = colors.container,
        contentColor = colors.preview,
    ) {
        Row(
            Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium,
                    color = if (enabled) colors.title else colors.preview,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (preview != null) {
                    Text(preview, style = MaterialTheme.typography.bodyMedium, color = colors.preview,
                        maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
            }
            trailing?.invoke()
        }
    }
}
