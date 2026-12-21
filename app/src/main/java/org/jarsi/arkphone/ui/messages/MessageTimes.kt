package org.jarsi.arkphone.ui.messages

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.text.format.DateFormat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Immutable formatting inputs, shared by all visible rows on a screen. */
internal class MessageTimes(
    nowMillis: Long,
    private val zone: ZoneId,
    locale: Locale,
    timePattern: String,
    datePattern: String,
    yearPattern: String,
) {
    private val today = local(nowMillis).toLocalDate()
    private val clock = DateTimeFormatter.ofPattern(timePattern, locale)
    private val date = DateTimeFormatter.ofPattern(datePattern, locale)
    private val withYear = DateTimeFormatter.ofPattern(yearPattern, locale)

    private fun local(millis: Long) = Instant.ofEpochMilli(millis).atZone(zone)

    fun time(millis: Long): String = clock.format(local(millis))

    fun listLabel(millis: Long): String {
        val timestamp = local(millis)
        return when {
            timestamp.toLocalDate() == today -> clock.format(timestamp)
            timestamp.year == today.year -> date.format(timestamp)
            else -> withYear.format(timestamp)
        }
    }
}

private fun Context.messageTimes(locale: Locale): MessageTimes {
    val clock = DateFormat.getTimeFormat(this) as? SimpleDateFormat
    return MessageTimes(
        System.currentTimeMillis(),
        ZoneId.systemDefault(),
        locale,
        clock?.toPattern() ?: DateFormat.getBestDateTimePattern(locale, if (DateFormat.is24HourFormat(this)) "Hm" else "hm"),
        DateFormat.getBestDateTimePattern(locale, "MMMd"),
        DateFormat.getBestDateTimePattern(locale, "yMMMd"),
    )
}

@Composable
internal fun rememberMessageTimes(): MessageTimes {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    var times by remember(context, locale) { mutableStateOf(context.messageTimes(locale)) }
    LifecycleResumeEffect(context, locale) {
        times = context.messageTimes(locale)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                times = context.messageTimes(locale)
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        onPauseOrDispose { context.unregisterReceiver(receiver) }
    }
    return times
}
