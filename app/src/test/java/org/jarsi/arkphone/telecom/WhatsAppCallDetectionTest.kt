package org.jarsi.arkphone.telecom

import android.app.Application
import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class WhatsAppCallDetectionTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    private fun notification(
        category: String? = Notification.CATEGORY_CALL,
        title: String? = "Jarsi",
        text: String? = null,
        callType: Int? = 1,
        fullScreen: Boolean = false,
        chronometer: Boolean = false,
    ): Notification {
        val builder = Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.sym_call_incoming)
            .setContentTitle(title)
            .setUsesChronometer(chronometer)
        text?.let { builder.setContentText(it) }
        category?.let { builder.setCategory(it) }
        callType?.let { builder.extras.putInt("android.callType", it) }
        if (fullScreen) {
            builder.setFullScreenIntent(
                PendingIntent.getActivity(
                    context, 0, Intent(), PendingIntent.FLAG_IMMUTABLE,
                ),
                true,
            )
        }
        return builder.build().also { built ->
            callType?.let { built.extras.putInt("android.callType", it) }
        }
    }

    @Test
    fun recognizesAnIncomingWhatsAppCallAndItsCaller() {
        val call = whatsAppIncomingCall("com.whatsapp", notification())
        assertEquals("Jarsi", call?.callerName)
    }

    @Test
    fun otherPackagesAreIgnored() {
        assertNull(whatsAppIncomingCall("org.telegram.messenger", notification()))
    }

    @Test
    fun nonCallNotificationsAreIgnored() {
        assertNull(whatsAppIncomingCall("com.whatsapp", notification(category = null)))
    }

    @Test
    fun ongoingCallsAreIgnored() {
        assertNull(whatsAppIncomingCall("com.whatsapp", notification(callType = 2)))
    }

    @Test
    fun legacyFormatNeedsAFullScreenIntent() {
        assertNull(whatsAppIncomingCall("com.whatsapp", notification(callType = null)))
        val call = whatsAppIncomingCall(
            "com.whatsapp",
            notification(callType = null, fullScreen = true),
        )
        assertEquals("Jarsi", call?.callerName)
    }

    @Test
    fun plainRingingNotificationIsRecognizedByItsTag() {
        val call = whatsAppIncomingCall(
            "com.whatsapp",
            notification(callType = null),
            tag = "ringing_call_notification:abc@s.whatsapp.net",
        )
        assertEquals("Jarsi", call?.callerName)
    }

    @Test
    fun unrelatedTagsDoNotMarkACallIncoming() {
        assertNull(
            whatsAppIncomingCall(
                "com.whatsapp",
                notification(callType = null),
                tag = "call_notification_group",
            ),
        )
    }

    @Test
    fun ongoingCallTypeWinsOverARingingTag() {
        assertNull(
            whatsAppIncomingCall(
                "com.whatsapp",
                notification(callType = 2),
                tag = "ringing_call_notification",
            ),
        )
    }

    @Test
    fun aWholeNumberInCallPersonWinsOverTheTitle() {
        val number = "+358 40 1960771"
        val marks = "\u061c\u200b\u200c\u200d\u200e\u200f\u202a\u202b\u202c\u202d\u202e" +
            "\u2060\u2066\u2067\u2068\u2069\ufeff"
        for (value in listOf(number, " \u2066$number\u2069 ", "$marks $number $marks")) {
            val notification = notification(title = "Other", text = "Video call").apply {
                extras.putParcelable("android.callPerson", Person.Builder().setName(value).build())
            }
            assertEquals(WhatsAppCall(null, number, isVideo = true), whatsAppCaller(notification))
        }
    }

    @Test
    fun aRealPersonNameIncludingJoinersStaysIntactEvenWithANumericTitle() {
        val name = "Sam\u200d Lee 1234567"
        val notification = notification(title = "+358 40 1960771").apply {
            extras.putParcelable("android.callPerson", Person.Builder().setName(name).build())
        }
        assertEquals(WhatsAppCall(name), whatsAppCaller(notification))
    }

    @Test
    fun titlesAndExtractedNamesNeedAWholeNumberWithSevenActualDigits() {
        val number = "1 (23) 45-67"
        assertEquals(WhatsAppCall(null, number), whatsAppCaller(notification(title = " \u200e$number\u200f ")))
        for (name in listOf("123456", "12-34-5", "1     2", "Team 1234567", "1234567 ext", "*1234567#")) {
            assertEquals(WhatsAppCall(name), whatsAppCaller(notification(title = name)))
            assertEquals(WhatsAppCall(name), whatsAppCaller(notification(title = null, text = "Call from $name")))
        }
    }

    @Test
    fun directionalMarksDoNotTurnTheReceivingAccountIntoTheCaller() {
        val call = whatsAppCaller(notification(
            title = "\u200e[ +358 45 76387898 ]\u200f",
            text = "Incoming voice call from \u2066+358 40 1960771\u2069",
        ))
        assertEquals(WhatsAppCall(null, "+358 40 1960771"), call)
        assertNull(whatsAppCaller(notification(title = null, text = "Call 12-34-5")).callerNumber)
    }

    @Test
    fun accountTitleYieldsTheCallerNumberFromTheText() {
        val call = whatsAppIncomingCall(
            "com.whatsapp",
            notification(
                title = "[ +358 45 76387898 ]",
                text = "Äänipuhelu henkilöltä +358 44 5552841",
                callType = null,
            ),
            tag = "0045E9B0ringing_call3c30ab12",
        )
        assertNull(call?.callerName)
        assertEquals("+358 44 5552841", call?.callerNumber)
    }

    @Test
    fun accountTitleYieldsTheCallerNameFromTheText() {
        val call = whatsAppIncomingCall(
            "com.whatsapp",
            notification(
                title = "[ +358 45 76387898 ]",
                text = "Videopuhelu henkilöltä Matti Meikäläinen",
                callType = null,
            ),
            tag = "ringing_call",
        )
        assertEquals("Matti Meikäläinen", call?.callerName)
        assertNull(call?.callerNumber)
    }

    @Test
    fun englishCallerTextIsRecognizedToo() {
        val call = whatsAppIncomingCall(
            "com.whatsapp",
            notification(title = "[ +358 45 76387898 ]", text = "Incoming voice call from Bob"),
        )
        assertEquals("Bob", call?.callerName)
    }

    @Test
    fun accountTitleWithoutACallerInTheTextMeansAnUnknownCaller() {
        val call = whatsAppIncomingCall(
            "com.whatsapp",
            notification(title = "[ +358 45 76387898 ]", text = null),
        )
        assertEquals(true, call != null)
        assertNull(call?.callerName)
        assertNull(call?.callerNumber)
    }

    @Test
    fun blankTitleMeansAnUnknownCaller() {
        val call = whatsAppIncomingCall("com.whatsapp.w4b", notification(title = " "))
        assertEquals(null, call?.callerName)
        assertEquals(true, call != null)
    }

    @Test
    fun ringingTagClassifiesAsRinging() {
        assertEquals(
            WhatsAppCallNotificationKind.RINGING,
            classifyWhatsAppCallNotification(
                "com.whatsapp",
                notification(callType = null),
                "0045E9B0ringing_call3c30ab12",
            ),
        )
    }

    @Test
    fun missedCallSummaryIsNotALiveCall() {
        assertNull(
            classifyWhatsAppCallNotification(
                "com.whatsapp",
                notification(callType = null),
                "missed_calls3c30ab122598758f",
            ),
        )
    }

    @Test
    fun aChronometerMarksAnOngoingCall() {
        assertEquals(
            WhatsAppCallNotificationKind.ONGOING,
            classifyWhatsAppCallNotification(
                "com.whatsapp",
                notification(callType = null, chronometer = true),
                null,
            ),
        )
    }

    @Test
    fun aPlainUpdateWithoutCallSignalsIsNeutral() {
        // The lock screen's bigText refresh and the answer-time "connecting"
        // update share this shape — it must classify as neither kind.
        assertNull(
            classifyWhatsAppCallNotification("com.whatsapp", notification(callType = null), null),
        )
        assertNull(
            classifyWhatsAppCallNotification(
                "com.whatsapp",
                notification(callType = null),
                "0099call_in_progress",
            ),
        )
    }

    @Test
    fun callStyleTypesClassifyDirectly() {
        assertEquals(
            WhatsAppCallNotificationKind.RINGING,
            classifyWhatsAppCallNotification("com.whatsapp", notification(callType = 1), null),
        )
        assertEquals(
            WhatsAppCallNotificationKind.ONGOING,
            classifyWhatsAppCallNotification("com.whatsapp", notification(callType = 2), null),
        )
    }

    @Test
    fun otherPackagesAndCategoriesDoNotClassify() {
        assertNull(
            classifyWhatsAppCallNotification(
                "org.telegram.messenger",
                notification(),
                "ringing_call",
            ),
        )
        assertNull(
            classifyWhatsAppCallNotification(
                "com.whatsapp",
                notification(category = null),
                "ringing_call",
            ),
        )
    }

    @Test
    fun videoCallTextMarksTheCallAsVideo() {
        val call = whatsAppCaller(
            notification(
                title = "[ +358 45 76387898 ]",
                text = "Videopuhelu henkilöltä Matti Meikäläinen",
            ),
        )
        assertEquals(true, call.isVideo)
        assertEquals("Matti Meikäläinen", call.callerName)
    }

    @Test
    fun voiceCallIsNotVideo() {
        val call = whatsAppCaller(notification(text = "Äänipuhelu henkilöltä Jarsi"))
        assertEquals(false, call.isVideo)
        assertEquals("Jarsi", call.callerName)
    }
}
