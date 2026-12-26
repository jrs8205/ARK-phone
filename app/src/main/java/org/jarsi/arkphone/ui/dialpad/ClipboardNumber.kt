package org.jarsi.arkphone.ui.dialpad

import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.Build
import android.view.textclassifier.TextClassifier
import android.widget.Toast
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import org.jarsi.arkphone.R
import org.jarsi.arkphone.ui.components.rememberHaptics

internal data class NumberClipInfo(val timestamp: Long, val plain: Boolean, val sensitive: Boolean, val phone: Boolean?)

internal interface NumberClipboard {
    val needsClassification: Boolean
    fun describe(): NumberClipInfo?
    fun read(timestamp: Long): NumberClipText?
}

internal class NumberClipText(private val text: String, private val phones: List<IntRange> = emptyList()) {
    fun number(): String? {
        if (phones.size > 1) return null
        val span = phones.singleOrNull() ?: return wholeNumber(text)
        if (span.isEmpty() || span.first < 0 || span.last >= text.length) return null
        // A date or reference outside the link can itself look like a prefix.
        // Keep a leading plus and formatting when all digits belong to the link.
        if (text.indices.none { it !in span && text[it].isDigit() }) {
            wholeNumber(text)?.let { return it }
        }
        return wholeNumber(text.substring(span))
    }

    private fun wholeNumber(value: String): String? {
        val raw = value.trim()
        if (" /" in raw || "/ " in raw) return null
        if (raw.any { it == '\n' || it == '\r' || it == '\t' }) return null
        if (raw.any { !it.isDigit() && it != '+' && !it.isDialSeparator() }) return null
        val number = filterPhoneInput(raw)
        val digits = number.removePrefix("+")
        return number.takeIf { digits.length in 3..15 && digits.all(Char::isDigit) }
    }
}

/** Only the last consumed system timestamp survives a tab change. */
internal class ClipboardOffers {
    private var consumed: Long? = null

    private fun candidate(source: NumberClipboard) = source.describe()?.takeIf {
        it.timestamp != consumed && it.plain && !it.sensitive && (!source.needsClassification || it.phone == true)
    }

    fun offer(source: NumberClipboard, empty: Boolean): Long? {
        if (!empty) return null
        val info = candidate(source) ?: return null
        if (!source.needsClassification && source.read(info.timestamp)?.number() == null) return null
        return info.timestamp
    }

    fun dismiss(timestamp: Long) { consumed = timestamp }

    fun use(source: NumberClipboard, timestamp: Long): String? {
        if (candidate(source)?.timestamp != timestamp) return null
        dismiss(timestamp)
        return source.read(timestamp)?.number()
    }
}

private class SystemNumberClipboard(val manager: ClipboardManager) : NumberClipboard {
    override val needsClassification = Build.VERSION.SDK_INT >= 31

    private fun ClipDescription.info() = NumberClipInfo(
        timestamp, hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN),
        extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true,
        if (Build.VERSION.SDK_INT >= 31 && classificationStatus == ClipDescription.CLASSIFICATION_COMPLETE) {
            getConfidenceScore(TextClassifier.TYPE_PHONE) > 0f
        } else null,
    )

    override fun describe() = runCatching { manager.primaryClipDescription?.info() }.getOrNull()

    override fun read(timestamp: Long): NumberClipText? = runCatching {
        val clip = manager.primaryClip ?: return null
        val info = clip.description.info()
        if (info.timestamp != timestamp || !info.plain || info.sensitive || clip.itemCount != 1) return null
        val item = clip.getItemAt(0)
        val text = item.text?.toString() ?: return null
        val phones = if (Build.VERSION.SDK_INT >= 31) {
            item.textLinks?.links.orEmpty()
                .filter { it.getConfidenceScore(TextClassifier.TYPE_PHONE) > 0f }
                .map { it.start until it.end }
        } else emptyList()
        NumberClipText(text, phones)
    }.getOrNull()
}

@Composable
internal fun ClipboardSuggestion(viewModel: DialpadViewModel) {
    val context = LocalContext.current
    val focused = LocalWindowInfo.current.isWindowFocused
    if (!focused || viewModel.field.text.isNotEmpty()) return
    val source = remember(context) { SystemNumberClipboard(context.getSystemService(ClipboardManager::class.java)) }
    val offers = viewModel.clipboardOffers
    var timestamp by remember(source) { mutableStateOf<Long?>(null) }
    LifecycleResumeEffect(source) {
        val listener = ClipboardManager.OnPrimaryClipChangedListener {
            timestamp = offers.offer(source, viewModel.field.text.isEmpty())
        }
        source.manager.addPrimaryClipChangedListener(listener)
        listener.onPrimaryClipChanged()
        onPauseOrDispose {
            source.manager.removePrimaryClipChangedListener(listener)
            timestamp = null
        }
    }
    val id = timestamp ?: return
    ClipboardButtons(
        onPaste = {
            if (viewModel.field.text.isEmpty() && timestamp == id) {
                val number = offers.use(source, id)
                timestamp = null
                if (number != null) viewModel.setNumber(number)
                else Toast.makeText(context, R.string.clipboard_no_number, Toast.LENGTH_SHORT).show()
            }
        },
        onDismiss = {
            offers.dismiss(id)
            timestamp = null
        },
    )
}

@Composable
internal fun ClipboardButtons(onPaste: () -> Unit, onDismiss: () -> Unit) {
    val haptics = rememberHaptics()
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(
            onClick = { haptics.click(); onPaste() },
            modifier = Modifier.weight(1f, fill = false).heightIn(min = 48.dp),
        ) {
            Text(stringResource(R.string.clipboard_paste_number), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        IconButton(onClick = { haptics.click(); onDismiss() }, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Filled.Close, stringResource(R.string.clipboard_dismiss))
        }
    }
}
